/*******************************************************************************
	 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
/*
 * Copyright 2012 Google Inc.
 * Copyright 2014 Andreas Schildbach
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.bigtangle.wallet;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;

import jakarta.annotation.Nullable;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.WireFormat;

import net.bigtangle.crypto.KeyCrypter;
import net.bigtangle.crypto.KeyCrypterScrypt;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.wallet.Protos.Wallet.EncryptionType;

/**
 * Serialize and de-serialize a wallet to a byte stream containing a
 * <a href="https://developers.google.com/protocol-buffers/docs/overview">protocol buffer</a>.
 *
 * <p>This restores the protobuf wallet file format that was previously removed from the library (the format is
 * defined by <tt>wallet.proto</tt>). Keys are stored as {@link Protos.Key} entries and may be ECKeys or PQKeys;
 * deterministic/HD chains are not managed by this wallet model and are ignored on read.
 */
public class WalletProtobufSerializer {
    /** Current version used for serializing wallets. A version higher than this is considered from the future. */
    public static final int CURRENT_WALLET_VERSION = Protos.Wallet.getDefaultInstance().getVersion();
    // 1 MB
    private static final int WALLET_SIZE_LIMIT = 1024 * 1024;

    public interface WalletFactory {
        Wallet create(NetworkParameters params, KeyChainGroup keyChainGroup);
    }

    private final WalletFactory factory;
    private KeyChainFactory keyChainFactory;

    public WalletProtobufSerializer() {
        this(new WalletFactory() {
            @Override
            public Wallet create(NetworkParameters params, KeyChainGroup keyChainGroup) {
                return new Wallet(params, keyChainGroup);
            }
        });
    }

    public WalletProtobufSerializer(WalletFactory factory) {
        this.factory = factory;
        this.keyChainFactory = new DefaultKeyChainFactory();
    }

    public void setKeyChainFactory(KeyChainFactory keyChainFactory) {
        this.keyChainFactory = keyChainFactory;
    }

    /**
     * Formats the given wallet to the given output stream in protocol buffer format.
     */
    public void writeWallet(Wallet wallet, OutputStream output) throws IOException {
        Protos.Wallet walletProto = walletToProto(wallet);
        walletProto.writeTo(output);
    }

    /**
     * Converts the given wallet to the object representation of the protocol buffers.
     */
    public Protos.Wallet walletToProto(Wallet wallet) {
        Protos.Wallet.Builder walletBuilder = Protos.Wallet.newBuilder();
        walletBuilder.setNetworkIdentifier(wallet.getParams().getId());
        walletBuilder.setVersion(wallet.getVersion());

        for (byte[] keyBytes : wallet.serializeKeyChainGroupToProtobuf()) {
            try {
                walletBuilder.addKey(Protos.Key.parseFrom(keyBytes));
            } catch (IOException e) {
                throw new IllegalStateException("Could not serialize wallet key", e);
            }
        }

        // Populate the scrypt parameters.
        KeyCrypter keyCrypter = wallet.getKeyCrypter();
        if (keyCrypter == null) {
            walletBuilder.setEncryptionType(EncryptionType.UNENCRYPTED);
        } else {
            if (keyCrypter instanceof KeyCrypterScrypt) {
                walletBuilder.setEncryptionType(EncryptionType.ENCRYPTED_SCRYPT_AES);
                KeyCrypterScrypt scrypt = (KeyCrypterScrypt) keyCrypter;
                net.bigtangle.crypto.ScryptParameters p = scrypt.getScryptParameters();
                Protos.ScryptParameters.Builder spb = Protos.ScryptParameters.newBuilder();
                if (p.getSalt() != null) {
                    spb.setSalt(com.google.protobuf.ByteString.copyFrom(p.getSalt()));
                }
                if (p.getN() > 0) {
                    spb.setN(p.getN());
                }
                if (p.getR() > 0) {
                    spb.setR(p.getR());
                }
                if (p.getP() > 0) {
                    spb.setP(p.getP());
                }
                walletBuilder.setEncryptionParameters(spb);
            } else {
                // Some other form of encryption that we do not know how to persist.
                throw new RuntimeException("The wallet has encryption of type '" + keyCrypter
                        .getUnderstoodEncryptionType()
                        + "' but this WalletProtobufSerializer does not know how to persist this.");
            }
        }

        return walletBuilder.build();
    }

    public Wallet readWallet(InputStream input) throws UnreadableWalletException {
        return readWallet(input, false);
    }

    /**
     * Loads wallet data from the given protocol buffer and inserts it into a fresh Wallet object.
     *
     * @param forceReset if true, transaction replay is not configured (transactions are not stored in this format).
     */
    public Wallet readWallet(InputStream input, boolean forceReset) throws UnreadableWalletException {
        try {
            Protos.Wallet walletProto = parseToProto(input);
            final String paramsID = walletProto.getNetworkIdentifier();
            NetworkParameters params = NetworkParameters.fromID(paramsID);
            if (params == null) {
                throw new UnreadableWalletException("Unknown network parameters ID " + paramsID);
            }
            return readWallet(params, walletProto);
        } catch (IOException e) {
            throw new UnreadableWalletException("Could not parse input stream to protobuf", e);
        } catch (IllegalStateException e) {
            throw new UnreadableWalletException("Could not parse input stream to protobuf", e);
        } catch (IllegalArgumentException e) {
            throw new UnreadableWalletException("Could not parse input stream to protobuf", e);
        }
    }

    public Wallet readWallet(NetworkParameters params, Protos.Wallet walletProto) throws UnreadableWalletException {
        if (walletProto.getVersion() > CURRENT_WALLET_VERSION) {
            throw new UnreadableWalletException.FutureVersion();
        }

        List<byte[]> keys = new ArrayList<byte[]>(walletProto.getKeyCount());
        for (Protos.Key key : walletProto.getKeyList()) {
            keys.add(key.toByteArray());
        }

        KeyChainGroup keyChainGroup;
        if (walletProto.hasEncryptionParameters()) {
            Protos.ScryptParameters encryptionParameters = walletProto.getEncryptionParameters();
            final KeyCrypterScrypt keyCrypter = new KeyCrypterScrypt(new net.bigtangle.crypto.ScryptParameters(
                    encryptionParameters.getSalt().toByteArray(), (int) encryptionParameters.getN(),
                    (int) encryptionParameters.getR(), (int) encryptionParameters.getP()));
            keyChainGroup = KeyChainGroup.fromProtobufEncrypted(params, keys, keyCrypter, keyChainFactory);
        } else {
            keyChainGroup = KeyChainGroup.fromProtobufUnencrypted(params, keys, keyChainFactory);
        }
        Wallet wallet = factory.create(params, keyChainGroup);
        if (walletProto.hasVersion()) {
            wallet.setVersion(walletProto.getVersion());
        }
        return wallet;
    }

    /**
     * Returns the loaded protocol buffer from the given byte stream.
     */
    public static Protos.Wallet parseToProto(InputStream input) throws IOException {
        CodedInputStream codedInput = CodedInputStream.newInstance(input);
        codedInput.setSizeLimit(WALLET_SIZE_LIMIT);
        return Protos.Wallet.parseFrom(codedInput);
    }

    /**
     * Cheap test to see if input stream is a wallet. This checks for the network identifier as the first field.
     */
    public static boolean isWallet(InputStream is) {
        try {
            final CodedInputStream cis = CodedInputStream.newInstance(is);
            final int tag = cis.readTag();
            final int field = WireFormat.getTagFieldNumber(tag);
            if (field != 1) {
                return false;
            }
            final String network = cis.readString();
            return NetworkParameters.fromID(network) != null;
        } catch (IOException x) {
            return false;
        }
    }
}
