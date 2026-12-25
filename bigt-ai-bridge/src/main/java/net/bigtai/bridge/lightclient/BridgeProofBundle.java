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

import net.bigtai.core.Block;
import net.bigtai.core.BlockMerkleProof;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;

/**
 * Self-contained L0 lock inclusion proof: a certificate chain advancing the
 * receiver's light-client state to a finalized checkpoint, plus the lock block
 * and two inclusion proofs (block in the checkpoint confirmed-root, lock
 * transaction in the block). No trusted endpoint is consulted.
 */
public final class BridgeProofBundle {

    private static final int FORMAT_VERSION = 1;
    private static final int MAX_CERTIFICATES = 256;
    private static final int MAX_CERTIFICATE_BYTES = 1 << 20;
    private static final int MAX_BLOCK_BYTES = 48 * 1024 * 1024;
    private static final int MAX_PROOF_BYTES = 1 << 20;

    private final String sourceChainId;
    private final long checkpointEpoch;
    private final Sha256Hash checkpointHash;
    private final Sha256Hash confirmedRoot;
    private final List<BridgeCheckpointCertificate> certificates;
    private final byte[] blockBytes;
    private final int transactionIndex;
    private final BlockMerkleProof transactionProof;
    private final MerkleProof blockProof;

    public BridgeProofBundle(String sourceChainId, long checkpointEpoch,
            Sha256Hash checkpointHash, Sha256Hash confirmedRoot,
            List<BridgeCheckpointCertificate> certificates, byte[] blockBytes,
            int transactionIndex, BlockMerkleProof transactionProof,
            MerkleProof blockProof) {
        if (sourceChainId == null || sourceChainId.isEmpty()) {
            throw new IllegalArgumentException("sourceChainId is required");
        }
        if (checkpointEpoch < 0 || checkpointHash == null || confirmedRoot == null) {
            throw new IllegalArgumentException("invalid bridge checkpoint");
        }
        if (blockBytes == null || blockBytes.length == 0 || blockBytes.length > MAX_BLOCK_BYTES) {
            throw new IllegalArgumentException("invalid lock block bytes");
        }
        if (transactionIndex < 0 || transactionProof == null || blockProof == null) {
            throw new IllegalArgumentException("invalid inclusion proof");
        }
        if (certificates != null && certificates.size() > MAX_CERTIFICATES) {
            throw new IllegalArgumentException("too many bridge certificates");
        }
        this.sourceChainId = sourceChainId;
        this.checkpointEpoch = checkpointEpoch;
        this.checkpointHash = checkpointHash;
        this.confirmedRoot = confirmedRoot;
        this.certificates = certificates == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(certificates));
        this.blockBytes = blockBytes.clone();
        this.transactionIndex = transactionIndex;
        this.transactionProof = transactionProof;
        this.blockProof = blockProof;
    }

    public String getSourceChainId() {
        return sourceChainId;
    }

    public long getCheckpointEpoch() {
        return checkpointEpoch;
    }

    public Sha256Hash getCheckpointHash() {
        return checkpointHash;
    }

    public Sha256Hash getConfirmedRoot() {
        return confirmedRoot;
    }

    public List<BridgeCheckpointCertificate> getCertificates() {
        return certificates;
    }

    public byte[] getBlockBytes() {
        return blockBytes.clone();
    }

    public int getTransactionIndex() {
        return transactionIndex;
    }

    public BlockMerkleProof getTransactionProof() {
        return transactionProof;
    }

    public MerkleProof getBlockProof() {
        return blockProof;
    }

    /**
     * Parses the embedded lock block and verifies both inclusion proofs against
     * the checkpoint and the parsed block. Returns null when any check fails.
     */
    public VerifiedLock verifyBlock(NetworkParameters params) {
        return verifyBlockInternal(params, true, false);
    }

    /**
     * Verifies a LayerAnchor block inclusion proof. L0 consensus deliberately
     * exempts LayerAnchor transactions from the source-message cap (they carry
     * their own certificate and burn-proof budget up to MAX_TX_BYTES), so the
     * lock/burn size cap must not be applied to an anchor inclusion proof.
     */
    public VerifiedLock verifyAnchorBlock(NetworkParameters params) {
        return verifyBlockInternal(params, false, true);
    }

    private VerifiedLock verifyBlockInternal(NetworkParameters params,
            boolean enforceSourceMessageCap, boolean requireLayerAnchor) {
        try {
            Block block = params.getDefaultSerializer().makeBlock(blockBytes);
            if (block == null || block.getBlockType() != net.bigtai.core.BlockType.BLOCKTYPE_CROSSTANGLE
                    || block.getTransactions() == null || block.getTransactions().size() != 1
                    || transactionIndex != 0) {
                // C1/H2: a lock proof must certify the sole message of a
                // CROSSTANGLE block. A lock hidden in a TRANSFER block is not a
                // vault deposit recorded by L0 consensus.
                return null;
            }
            Transaction sole = block.getTransactions().get(0);
            if (sole == null) {
                return null;
            }
            if (requireLayerAnchor && !"LayerAnchor".equals(sole.getDataClassName())) {
                return null;
            }
            if (enforceSourceMessageCap
                    && sole.bitcoinSerialize().length
                            > BridgeProofService.MAX_SOURCE_MESSAGE_BYTES) {
                return null;
            }
            Sha256Hash computedRoot = block.computedMerkleRoot();
            if (computedRoot == null || !computedRoot.equals(block.getMerkleRoot())) {
                return null;
            }
            Transaction tx = block.getTransactions().get(transactionIndex);
            if (!transactionProof.verify(tx.getWitnessHash(), computedRoot)) {
                return null;
            }
            Sha256Hash blockHash = block.getHash();
            if (blockHash == null || !blockProof.verify(blockHash, confirmedRoot)) {
                return null;
            }
            return new VerifiedLock(block, blockHash, tx);
        } catch (Exception e) {
            return null;
        }
    }

    public byte[] toByteArray() {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeInt(FORMAT_VERSION);
            writeString(out, sourceChainId);
            out.writeLong(checkpointEpoch);
            out.write(checkpointHash.getBytes());
            out.write(confirmedRoot.getBytes());
            out.writeInt(certificates.size());
            for (BridgeCheckpointCertificate cert : certificates) {
                byte[] certBytes = cert.toByteArray();
                if (certBytes.length > MAX_CERTIFICATE_BYTES) {
                    throw new IOException("certificate too large");
                }
                out.writeInt(certBytes.length);
                out.write(certBytes);
            }
            out.writeInt(blockBytes.length);
            out.write(blockBytes);
            out.writeInt(transactionIndex);
            byte[] txProof = transactionProof.toByteArray();
            out.writeInt(txProof.length);
            out.write(txProof);
            byte[] proof = blockProof.toByteArray();
            out.writeInt(proof.length);
            out.write(proof);
            out.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("cannot encode bridge proof bundle", e);
        }
    }

    public static BridgeProofBundle parse(byte[] raw) throws IOException {
        if (raw == null || raw.length == 0) {
            throw new IOException("missing bridge proof bundle");
        }
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw));
        int version = in.readInt();
        if (version != FORMAT_VERSION) {
            throw new IOException("unsupported bridge proof bundle version " + version);
        }
        String chainId = readString(in, 512);
        long epoch = in.readLong();
        byte[] checkpoint = readFixed(in, Sha256Hash.LENGTH);
        byte[] root = readFixed(in, Sha256Hash.LENGTH);
        int certCount = checkedLength(in.readInt(), in.available(), MAX_CERTIFICATES);
        List<BridgeCheckpointCertificate> certs = new ArrayList<>(certCount);
        for (int i = 0; i < certCount; i++) {
            int len = checkedLength(in.readInt(), in.available(), MAX_CERTIFICATE_BYTES);
            byte[] certBytes = readFixed(in, len);
            certs.add(BridgeCheckpointCertificate.parse(certBytes));
        }
        int blockLen = checkedLength(in.readInt(), in.available(), MAX_BLOCK_BYTES);
        byte[] blockBytes = readFixed(in, blockLen);
        int txIndex = in.readInt();
        int txProofLen = checkedLength(in.readInt(), in.available(), MAX_PROOF_BYTES);
        BlockMerkleProof txProof = BlockMerkleProof.parse(readFixed(in, txProofLen));
        int blockProofLen = checkedLength(in.readInt(), in.available(), MAX_PROOF_BYTES);
        MerkleProof blockProof = MerkleProof.parse(readFixed(in, blockProofLen));
        if (in.available() != 0) {
            throw new IOException("trailing bytes in bridge proof bundle");
        }
        try {
            return new BridgeProofBundle(chainId, epoch, Sha256Hash.wrap(checkpoint),
                    Sha256Hash.wrap(root), certs, blockBytes, txIndex, txProof, blockProof);
        } catch (IllegalArgumentException e) {
            throw new IOException("malformed bridge proof bundle", e);
        }
    }

    private static int checkedLength(int length, int available, int cap) throws IOException {
        if (length < 0 || length > cap || length > available) {
            throw new IOException("invalid bridge proof field length " + length);
        }
        return length;
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in, int max) throws IOException {
        int len = checkedLength(in.readInt(), in.available(), max);
        if (len <= 0) {
            throw new IOException("empty bridge string");
        }
        return new String(readFixed(in, len), StandardCharsets.UTF_8);
    }

    private static byte[] readFixed(DataInputStream in, int len) throws IOException {
        if (len < 0 || len > in.available()) {
            throw new IOException("truncated bridge proof");
        }
        byte[] bytes = new byte[len];
        in.readFully(bytes);
        return bytes;
    }

    public static final class VerifiedLock {
        private final Block block;
        private final Sha256Hash blockHash;
        private final Transaction transaction;

        VerifiedLock(Block block, Sha256Hash blockHash, Transaction transaction) {
            this.block = block;
            this.blockHash = blockHash;
            this.transaction = transaction;
        }

        public Block getBlock() {
            return block;
        }

        public Sha256Hash getBlockHash() {
            return blockHash;
        }

        public Transaction getTransaction() {
            return transaction;
        }
    }
}
