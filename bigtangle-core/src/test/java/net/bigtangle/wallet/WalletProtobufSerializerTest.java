package net.bigtangle.wallet;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.ECKey;
import net.bigtangle.core.Key;
import net.bigtangle.core.PQKey;
import net.bigtangle.crypto.KeyCrypterScrypt;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.params.TestParams;

/**
 * Round-trip tests for the restored protobuf wallet serialization
 * (WalletProtobufSerializer / wallet.proto) on the modern ECKey+PQKey model.
 */
public class WalletProtobufSerializerTest {

    private final NetworkParameters params = TestParams.get();

    @Test
    public void testUnencryptedEcWalletRoundTrip() throws Exception {
        Wallet wallet = Wallet.fromKeys(params, ECKey.createNew());
        ECKey expected = (ECKey) wallet.walletKeysAll(null).get(0);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new WalletProtobufSerializer().writeWallet(wallet, out);

        Wallet restored = new WalletProtobufSerializer()
                .readWallet(new ByteArrayInputStream(out.toByteArray()), true);
        assertNotNull(restored);
        Key key = restored.walletKeysAll(null).get(0);
        assertTrue(key instanceof ECKey);
        assertEquals(expected.getPublicKeyAsHex(), key.getPublicKeyAsHex());
    }

    @Test
    public void testUnencryptedPqWalletRoundTrip() throws Exception {
        PQKey pqKey = PQKey.createNew();
        Wallet wallet = Wallet.fromKeys(params, pqKey);

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new WalletProtobufSerializer().writeWallet(wallet, out);

        Wallet restored = new WalletProtobufSerializer()
                .readWallet(new ByteArrayInputStream(out.toByteArray()), true);
        Key key = restored.walletKeysAll(null).get(0);
        assertTrue(key instanceof PQKey);
        assertEquals(pqKey.getPublicKeyAsHex(), key.getPublicKeyAsHex());
    }

    @Test
    public void testEncryptedEcWalletRoundTrip() throws Exception {
        Wallet wallet = Wallet.fromKeys(params, ECKey.createNew());
        ECKey expected = (ECKey) wallet.walletKeysAll(null).get(0);
        wallet.encrypt("correct horse battery staple");

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new WalletProtobufSerializer().writeWallet(wallet, out);

        Wallet restored = new WalletProtobufSerializer()
                .readWallet(new ByteArrayInputStream(out.toByteArray()), true);
        assertTrue(restored.isEncrypted());
        restored.decrypt("correct horse battery staple");
        ECKey actual = (ECKey) restored.walletKeysAll(null).get(0);
        assertEquals(expected.getPublicKeyAsHex(), actual.getPublicKeyAsHex());
    }

    @Test
    public void testMixedEcAndPqWalletRoundTrip() throws Exception {
        Wallet wallet = Wallet.fromKeys(params, ECKey.createNew());
        wallet.importKey(PQKey.createNew());
        int expectedCount = wallet.walletKeysAll(null).size();

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new WalletProtobufSerializer().writeWallet(wallet, out);

        Wallet restored = new WalletProtobufSerializer()
                .readWallet(new ByteArrayInputStream(out.toByteArray()), true);
        assertEquals(expectedCount, restored.walletKeysAll(null).size());
    }
}
