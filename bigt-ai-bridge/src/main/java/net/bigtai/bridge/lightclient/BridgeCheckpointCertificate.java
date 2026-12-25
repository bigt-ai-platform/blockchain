package net.bigtai.bridge.lightclient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.core.BridgeCheckpointDigest;

/**
 * A supermajority certificate transitioning one bridge light client from
 * checkpoint epoch E to epoch E + 1. The signed digest binds the source chain,
 * both checkpoints and the next validator set hash.
 */
public final class BridgeCheckpointCertificate {

    /** H2: a certificate can carry at most one valid signature per supported validator. */
    public static final int MAX_SIGNATURES = net.bigtai.core.BridgeValidatorSetCommitment.MAX_VALIDATORS;
    public static final int MAX_SIGNATURE_BYTES = 32 * 1024;
    private static final byte[] DOMAIN =
            "bigtai/bridge-checkpoint/v1".getBytes(StandardCharsets.US_ASCII);

    public static final class Signature {
        private final int validatorIndex;
        private final byte[] validatorPubkey;
        private final byte[] signature;

        public Signature(byte[] validatorPubkey, byte[] signature) {
            if (validatorPubkey == null || validatorPubkey.length == 0) {
                throw new IllegalArgumentException("validator pubkey is required");
            }
            if (signature == null || signature.length == 0) {
                throw new IllegalArgumentException("signature is required");
            }
            this.validatorIndex = -1;
            this.validatorPubkey = validatorPubkey.clone();
            this.signature = signature.clone();
        }

        /**
         * C3: compact certificate entry naming a signer by its index in the
         * trusted validator set, so certificates do not repeat every 2592-byte
         * public key on every epoch.
         */
        public Signature(int validatorIndex, byte[] signature) {
            if (validatorIndex < 0) {
                throw new IllegalArgumentException("validator index is required");
            }
            if (signature == null || signature.length == 0) {
                throw new IllegalArgumentException("signature is required");
            }
            this.validatorIndex = validatorIndex;
            this.validatorPubkey = null;
            this.signature = signature.clone();
        }

        private Signature(int validatorIndex, byte[] validatorPubkey, byte[] signature) {
            if (validatorIndex < 0 && (validatorPubkey == null || validatorPubkey.length == 0)) {
                throw new IllegalArgumentException("validator identity is required");
            }
            if (signature == null || signature.length == 0) {
                throw new IllegalArgumentException("signature is required");
            }
            this.validatorIndex = validatorIndex;
            this.validatorPubkey = validatorPubkey == null ? null : validatorPubkey.clone();
            this.signature = signature.clone();
        }

        public boolean hasValidatorIndex() {
            return validatorIndex >= 0;
        }

        public int getValidatorIndex() {
            return validatorIndex;
        }

        /** Null when this entry identifies its signer by index only. */
        public byte[] getValidatorPubkey() {
            return validatorPubkey == null ? null : validatorPubkey.clone();
        }

        public byte[] getSignature() {
            return signature.clone();
        }
    }

    private final String chainId;
    private final long previousEpoch;
    private final Sha256Hash previousCheckpointHash;
    private final long epoch;
    private final Sha256Hash blockHash;
    private final Sha256Hash nextValidatorSetHash;
    private final Sha256Hash confirmedBlocksRoot;
    private final ValidatorSetSnapshot nextValidatorSet;
    private final List<Signature> signatures;

    public BridgeCheckpointCertificate(String chainId, long previousEpoch,
            Sha256Hash previousCheckpointHash, long epoch, Sha256Hash blockHash,
            Sha256Hash nextValidatorSetHash, ValidatorSetSnapshot nextValidatorSet,
            List<Signature> signatures) {
        this(chainId, previousEpoch, previousCheckpointHash, epoch, blockHash,
                nextValidatorSetHash, Sha256Hash.ZERO_HASH, nextValidatorSet, signatures);
    }

    public BridgeCheckpointCertificate(String chainId, long previousEpoch,
            Sha256Hash previousCheckpointHash, long epoch, Sha256Hash blockHash,
            Sha256Hash nextValidatorSetHash, Sha256Hash confirmedBlocksRoot,
            ValidatorSetSnapshot nextValidatorSet, List<Signature> signatures) {
        if (chainId == null || chainId.isEmpty()) {
            throw new IllegalArgumentException("chainId is required");
        }
        if (previousEpoch < 0 || epoch <= previousEpoch) {
            throw new IllegalArgumentException("certificate must advance the source epoch");
        }
        if (previousCheckpointHash == null || blockHash == null || nextValidatorSetHash == null) {
            throw new IllegalArgumentException("checkpoint hashes are required");
        }
        // C3: nextValidatorSet may be omitted when the set is unchanged from
        // the trusted source state; the verifier then requires nextValidatorSetHash
        // to equal the trusted set hash.
        if (nextValidatorSet != null
                && !nextValidatorSet.getHash().equals(nextValidatorSetHash)) {
            throw new IllegalArgumentException("next validator set hash mismatch");
        }
        if (confirmedBlocksRoot == null) {
            confirmedBlocksRoot = Sha256Hash.ZERO_HASH;
        }
        if (signatures == null || signatures.isEmpty() || signatures.size() > MAX_SIGNATURES) {
            throw new IllegalArgumentException("invalid signature count");
        }
        this.chainId = chainId;
        this.previousEpoch = previousEpoch;
        this.previousCheckpointHash = previousCheckpointHash;
        this.epoch = epoch;
        this.blockHash = blockHash;
        this.nextValidatorSetHash = nextValidatorSetHash;
        this.confirmedBlocksRoot = confirmedBlocksRoot;
        this.nextValidatorSet = nextValidatorSet;
        this.signatures = Collections.unmodifiableList(new ArrayList<>(signatures));
    }

    public String getChainId() {
        return chainId;
    }

    public long getPreviousEpoch() {
        return previousEpoch;
    }

    public Sha256Hash getPreviousCheckpointHash() {
        return previousCheckpointHash;
    }

    public long getEpoch() {
        return epoch;
    }

    public Sha256Hash getBlockHash() {
        return blockHash;
    }

    public Sha256Hash getNextValidatorSetHash() {
        return nextValidatorSetHash;
    }

    public Sha256Hash getConfirmedBlocksRoot() {
        return confirmedBlocksRoot;
    }

    public ValidatorSetSnapshot getNextValidatorSet() {
        return nextValidatorSet;
    }

    public List<Signature> getSignatures() {
        return signatures;
    }

    /** Domain-separated digest signed by bridge validators for this transition. */
    public Sha256Hash signingDigest() {
        return BridgeCheckpointDigest.signingDigest(chainId, previousEpoch,
                previousCheckpointHash, epoch, blockHash, nextValidatorSetHash,
                confirmedBlocksRoot);
    }

    public BridgeCheckpointCertificate withSignature(Signature signature) {
        List<Signature> all = new ArrayList<>(signatures);
        all.add(signature);
        return new BridgeCheckpointCertificate(chainId, previousEpoch, previousCheckpointHash,
                epoch, blockHash, nextValidatorSetHash, confirmedBlocksRoot, nextValidatorSet, all);
    }

    public byte[] toByteArray() {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.write(DOMAIN);
            writeString(out, chainId);
            out.writeLong(previousEpoch);
            out.write(previousCheckpointHash.getBytes());
            out.writeLong(epoch);
            out.write(blockHash.getBytes());
            out.write(nextValidatorSetHash.getBytes());
            out.write(confirmedBlocksRoot.getBytes());
            if (nextValidatorSet == null) {
                out.writeInt(-1);
            } else {
                byte[] setBytes = nextValidatorSet.toByteArray();
                out.writeInt(setBytes.length);
                out.write(setBytes);
            }
            out.writeInt(signatures.size());
            for (Signature sig : signatures) {
                out.writeInt(sig.validatorIndex);
                if (sig.validatorIndex < 0) {
                    out.writeInt(sig.validatorPubkey.length);
                    out.write(sig.validatorPubkey);
                }
                out.writeInt(sig.signature.length);
                out.write(sig.signature);
            }
            out.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("cannot serialize bridge certificate", e);
        }
    }

    public static BridgeCheckpointCertificate parse(byte[] data) throws IOException {
        if (data == null) {
            throw new IOException("missing bridge certificate");
        }
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
        byte[] domain = new byte[DOMAIN.length];
        in.readFully(domain);
        if (!java.util.Arrays.equals(domain, DOMAIN)) {
            throw new IOException("unsupported bridge certificate domain");
        }
        String chainId = readString(in, 512);
        long previousEpoch = in.readLong();
        Sha256Hash previousHash = readHash(in);
        long epoch = in.readLong();
        Sha256Hash blockHash = readHash(in);
        Sha256Hash nextSetHash = readHash(in);
        Sha256Hash confirmedRoot = readHash(in);
        int setLen = in.readInt();
        ValidatorSetSnapshot nextSet = null;
        if (setLen != -1) {
            if (setLen <= 0 || setLen > 64 * 1024 * 1024) {
                throw new IOException("invalid validator set payload length");
            }
            byte[] setBytes = new byte[setLen];
            in.readFully(setBytes);
            nextSet = ValidatorSetSnapshot.parse(setBytes);
        }
        int count = in.readInt();
        if (count <= 0 || count > MAX_SIGNATURES) {
            throw new IOException("invalid certificate signature count");
        }
        List<Signature> sigs = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            int index = in.readInt();
            if (index < -1) {
                throw new IOException("invalid validator index " + index);
            }
            byte[] pubkey = null;
            if (index == -1) {
                int keyLen = in.readInt();
                if (keyLen <= 0 || keyLen > 64 * 1024) {
                    throw new IOException("invalid validator pubkey length");
                }
                pubkey = new byte[keyLen];
                in.readFully(pubkey);
            }
            int sigLen = in.readInt();
            if (sigLen <= 0 || sigLen > MAX_SIGNATURE_BYTES) {
                throw new IOException("invalid signature length");
            }
            byte[] sig = new byte[sigLen];
            in.readFully(sig);
            sigs.add(new Signature(index, pubkey, sig));
        }
        if (in.available() != 0) {
            throw new IOException("trailing bytes in bridge certificate");
        }
        try {
            return new BridgeCheckpointCertificate(chainId, previousEpoch, previousHash,
                    epoch, blockHash, nextSetHash, confirmedRoot, nextSet, sigs);
        } catch (IllegalArgumentException e) {
            throw new IOException("malformed bridge certificate", e);
        }
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in, int max) throws IOException {
        int len = in.readInt();
        if (len <= 0 || len > max) {
            throw new IOException("invalid string length");
        }
        byte[] bytes = new byte[len];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static Sha256Hash readHash(DataInputStream in) throws IOException {
        byte[] hash = new byte[32];
        in.readFully(hash);
        return Sha256Hash.wrap(hash);
    }

    @Override
    public boolean equals(Object other) {
        if (!(other instanceof BridgeCheckpointCertificate)) {
            return false;
        }
        BridgeCheckpointCertificate that = (BridgeCheckpointCertificate) other;
        if (previousEpoch != that.previousEpoch || epoch != that.epoch
                || !chainId.equals(that.chainId)
                || !previousCheckpointHash.equals(that.previousCheckpointHash)
                || !blockHash.equals(that.blockHash)
                || !nextValidatorSetHash.equals(that.nextValidatorSetHash)
                || !confirmedBlocksRoot.equals(that.confirmedBlocksRoot)
                || !java.util.Objects.equals(nextValidatorSet, that.nextValidatorSet)
                || signatures.size() != that.signatures.size()) {
            return false;
        }
        for (int i = 0; i < signatures.size(); i++) {
            Signature a = signatures.get(i);
            Signature b = that.signatures.get(i);
            if (a.validatorIndex != b.validatorIndex
                    || !java.util.Arrays.equals(a.validatorPubkey, b.validatorPubkey)
                    || !java.util.Arrays.equals(a.signature, b.signature)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int hashCode() {
        int result = java.util.Objects.hash(chainId, previousEpoch, previousCheckpointHash,
                epoch, blockHash, nextValidatorSetHash, confirmedBlocksRoot, nextValidatorSet);
        for (Signature sig : signatures) {
            result = 31 * result + sig.validatorIndex;
            result = 31 * result + java.util.Arrays.hashCode(sig.validatorPubkey);
            result = 31 * result + java.util.Arrays.hashCode(sig.signature);
        }
        return result;
    }
}
