package net.bigtai.bridge.lightclient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;

import net.bigtai.core.Block;
import net.bigtai.core.BlockMerkleProof;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;

/**
 * Self-contained proof that a specific transaction is in a block whose hash is
 * committed by a checkpoint confirmed-block root. Used for L1 burn-in-anchor
 * inclusion without trusting the anchor producer.
 */
public final class BridgeBlockProof {

    private static final int FORMAT_VERSION = 1;
    private static final int MAX_BLOCK_BYTES = 48 * 1024 * 1024;
    private static final int MAX_PROOF_BYTES = 1 << 20;

    private final byte[] blockBytes;
    private final int transactionIndex;
    private final BlockMerkleProof transactionProof;
    private final MerkleProof blockProof;

    public BridgeBlockProof(byte[] blockBytes, int transactionIndex,
            BlockMerkleProof transactionProof, MerkleProof blockProof) {
        if (blockBytes == null || blockBytes.length == 0 || blockBytes.length > MAX_BLOCK_BYTES) {
            throw new IllegalArgumentException("invalid proof block bytes");
        }
        if (transactionIndex < 0 || transactionProof == null || blockProof == null) {
            throw new IllegalArgumentException("invalid block proof");
        }
        this.blockBytes = blockBytes.clone();
        this.transactionIndex = transactionIndex;
        this.transactionProof = transactionProof;
        this.blockProof = blockProof;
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

    public VerifiedBlock verify(NetworkParameters params, Sha256Hash confirmedRoot) {
        try {
            if (params == null || confirmedRoot == null) {
                return null;
            }
            Block block = params.getDefaultSerializer().makeBlock(blockBytes);
            if (block == null || block.getBlockType() != net.bigtai.core.BlockType.BLOCKTYPE_CROSSTANGLE
                    || block.getTransactions() == null || block.getTransactions().size() != 1
                    || transactionIndex != 0) {
                // C1/H2: proofs may only certify a single-message CROSSTANGLE
                // block; a TRANSFER block carrying burn-looking data never
                // destroys value and cannot authorize a vault release.
                return null;
            }
            Transaction candidate = block.getTransactions().get(0);
            if (candidate == null || candidate.bitcoinSerialize().length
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
            return new VerifiedBlock(block, blockHash, tx);
        } catch (Exception e) {
            return null;
        }
    }

    public byte[] toByteArray() {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeInt(FORMAT_VERSION);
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
            throw new IllegalStateException("cannot encode bridge block proof", e);
        }
    }

    public static BridgeBlockProof parse(byte[] raw) throws IOException {
        if (raw == null || raw.length == 0) {
            throw new IOException("missing bridge block proof");
        }
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw));
        int version = in.readInt();
        if (version != FORMAT_VERSION) {
            throw new IOException("unsupported bridge block proof version " + version);
        }
        int blockLen = checkedLength(in.readInt(), in.available(), MAX_BLOCK_BYTES);
        byte[] blockBytes = readFixed(in, blockLen);
        int txIndex = in.readInt();
        int txProofLen = checkedLength(in.readInt(), in.available(), MAX_PROOF_BYTES);
        BlockMerkleProof txProof = BlockMerkleProof.parse(readFixed(in, txProofLen));
        int proofLen = checkedLength(in.readInt(), in.available(), MAX_PROOF_BYTES);
        MerkleProof proof = MerkleProof.parse(readFixed(in, proofLen));
        if (in.available() != 0) {
            throw new IOException("trailing bytes in bridge block proof");
        }
        try {
            return new BridgeBlockProof(blockBytes, txIndex, txProof, proof);
        } catch (IllegalArgumentException e) {
            throw new IOException("malformed bridge block proof", e);
        }
    }

    private static int checkedLength(int length, int available, int cap) throws IOException {
        if (length < 0 || length > cap || length > available) {
            throw new IOException("invalid bridge block proof length " + length);
        }
        return length;
    }

    private static byte[] readFixed(DataInputStream in, int len) throws IOException {
        if (len < 0 || len > in.available()) {
            throw new IOException("truncated bridge block proof");
        }
        byte[] bytes = new byte[len];
        in.readFully(bytes);
        return bytes;
    }

    public static final class VerifiedBlock {
        private final Block block;
        private final Sha256Hash blockHash;
        private final Transaction transaction;

        VerifiedBlock(Block block, Sha256Hash blockHash, Transaction transaction) {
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

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof BridgeBlockProof)) {
            return false;
        }
        BridgeBlockProof that = (BridgeBlockProof) other;
        return transactionIndex == that.transactionIndex
                && java.util.Arrays.equals(blockBytes, that.blockBytes)
                && java.util.Arrays.equals(transactionProof.toByteArray(),
                        that.transactionProof.toByteArray())
                && java.util.Arrays.equals(blockProof.toByteArray(), that.blockProof.toByteArray());
    }

    @Override
    public int hashCode() {
        int result = java.util.Arrays.hashCode(blockBytes);
        result = 31 * result + transactionIndex;
        result = 31 * result + java.util.Arrays.hashCode(transactionProof.toByteArray());
        result = 31 * result + java.util.Arrays.hashCode(blockProof.toByteArray());
        return result;
    }
}
