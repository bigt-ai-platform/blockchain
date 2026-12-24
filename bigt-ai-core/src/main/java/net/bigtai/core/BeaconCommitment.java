package net.bigtai.core;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

import net.bigtai.params.NetworkParameters;

/**
 * C-9 (2026-11-30 review): the deterministic commitment a beacon proposer
 * signs. It covers the WHOLE beacon, not only the compact SlotData:
 *
 * <ul>
 *   <li>the block header hash computed with the SlotData proposer signature
 *       zeroed — so the header time, both parents, the reward chain position
 *       and every transaction (including the full SlotData: slot, epoch,
 *       proposer index, fee pool, parent hash, DAG root, attestation root and
 *       inclusions) are authenticated;</li>
 *   <li>{@code RewardInfo.prevRewardHash} and {@code RewardInfo.chainlength};</li>
 *   <li>SHA-256 of a canonical encoding of {@code RewardInfo} (sorted referenced
 *       block set, so the commitment is independent of HashSet iteration
 *       order).</li>
 * </ul>
 *
 * <p>
 * The old signature covered only {@code SlotData.getMessageHash()}, so a
 * relayer could rewrite the beacon time or the referenced block set and the
 * signature still verified.
 *
 * <p>
 * This is a fresh-genesis wire change: there is deliberately no fallback that
 * accepts the old message-hash signature.
 */
public final class BeaconCommitment {

    private static final byte[] ZERO_HASH_BYTES = new byte[32];

    private BeaconCommitment() {
    }

    /**
     * The commitment for {@code block}'s beacon, given its SlotData. The block
     * must carry exactly one SlotData transaction; the proposer signature on
     * {@code sd} is not part of the preimage (it is zeroed), so this can be
     * evaluated before signing.
     */
    public static Sha256Hash compute(Block block, SlotData sd) {
        if (block == null || sd == null) {
            throw new IllegalArgumentException("beacon commitment needs a block and its SlotData");
        }
        return computeWithSlotDataTxHash(block, slotDataTxHash(block.getParams(), sd));
    }

    /**
     * The beacon's single consensus identity, or {@code null} when the block
     * is not a beacon carrying a canonical SlotData and RewardInfo. It does not
     * consult the raw header hash or any separately re-serialized header: the
     * identity is the canonical commitment over decoded fields, with the
     * SlotData proposer signature zeroed.
     *
     * <p>The SlotData transaction hash is computed by canonicalizing the frame
     * structurally, independent of whether attester public keys are indexed
     * locally. Non-round-tripping bytes are rejected by the parser before an
     * identity is assigned, so they can never become a second identity.
     */
    public static Sha256Hash computeIdentity(Block block) {
        if (block == null) {
            return null;
        }
        Transaction slotTx = null;
        if (block.getTransactions() != null) {
            for (Transaction tx : block.getTransactions()) {
                if (tx != null && SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
                    slotTx = tx;
                    break;
                }
            }
        }
        if (slotTx == null) {
            // Legacy/pre-SlotData fixtures: still a canonical, domain-separated
            // identity over the block fields and transactions — never the raw
            // header hash fallback.
            return computeWithoutSlotData(block);
        }
        if (!SlotDataCodec.isCanonicalTransactionCarrier(block.getParams(), slotTx)) {
            // The identity normalizes the carrier transaction to the canonical
            // one built from the SlotData payload. A non-canonical carrier is
            // not a second encoding of the same beacon; fail closed.
            return null;
        }
        Sha256Hash zeroedHash = SlotDataCodec.transactionHashWithZeroProposerSignature(
                block.getParams(), slotTx.getData());
        if (zeroedHash == null) {
            return null;
        }
        try {
            Sha256Hash semantic = computeWithSlotDataTxHash(block, zeroedHash);
            Sha256Hash declaredRoot = block.declaredMerkleRoot();
            // A declared header root that does not match its body is a distinct
            // (invalid) encoding, never the same block fact as the valid body.
            if (declaredRoot != null && !declaredRoot.equals(block.computedMerkleRoot())) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                out.write("beacon-declared-root-mismatch".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
                out.write(declaredRoot.getBytes());
                out.write(semantic.getBytes());
                return Sha256Hash.of(out.toByteArray());
            }
            return semantic;
        } catch (Exception e) {
            return null;
        }
    }

    private static Sha256Hash computeWithoutSlotData(Block block) {
        try {
            List<Transaction> transactions = block.getTransactions();
            List<Sha256Hash> leaves = new ArrayList<>();
            if (transactions != null) {
                for (Transaction tx : transactions) {
                    if (tx != null) {
                        leaves.add(tx.getWitnessHash());
                    }
                }
            }
            Sha256Hash merkle = Block.merkleRootOf(leaves);
            Sha256Hash header = block.calculateBeaconHeaderHash(merkle);
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.write("beacon-no-slotdata".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            out.write(header.getBytes());
            out.flush();
            return Sha256Hash.of(baos.toByteArray());
        } catch (Exception e) {
            return null;
        }
    }

    private static Sha256Hash computeWithSlotDataTxHash(Block block, Sha256Hash slotTxHash) {
        List<Transaction> transactions = block.getTransactions();
        if (transactions == null || transactions.isEmpty()) {
            throw new IllegalArgumentException("beacon commitment needs the RewardInfo transaction");
        }
        List<Sha256Hash> leaves = new ArrayList<>(transactions.size());
        boolean replaced = false;
        for (Transaction tx : transactions) {
            if (!replaced && SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
                leaves.add(slotTxHash);
                replaced = true;
            } else {
                leaves.add(tx.getWitnessHash());
            }
        }
        if (!replaced) {
            throw new IllegalArgumentException("beacon commitment needs a SlotData transaction in the block");
        }
        Sha256Hash headerHash = block.calculateBeaconHeaderHash(Block.merkleRootOf(leaves));

        RewardInfo rewardInfo = new RewardInfo().parseChecked(transactions.get(0).getData());
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.write(headerHash.getBytes());
            Sha256Hash prev = rewardInfo.getPrevRewardHash();
            out.write(prev != null ? prev.getBytes() : ZERO_HASH_BYTES);
            out.writeLong(rewardInfo.getChainlength());
            out.write(sha256(canonicalRewardInfo(rewardInfo)));
            out.flush();
            return Sha256Hash.of(baos.toByteArray());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * The SlotData transaction hash with the proposer signature zeroed. Both
     * the producer (before signing) and every verifier derive it the same way
     * from the SlotData fields, never from the possibly-signed wire bytes.
     */
    private static Sha256Hash slotDataTxHash(NetworkParameters params, SlotData sd) {
        try {
            return SlotDataCodec.toTransaction(params, sd.copyWithoutProposerSignature()).getHash();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Canonical RewardInfo bytes: same fields as {@link RewardInfo#toByteArray()}
     * but the referenced block set is sorted, so two nodes encoding the same
     * RewardInfo always produce the same bytes.
     */
    public static byte[] canonicalRewardInfo(RewardInfo ri) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeLong(ri.getChainlength());
            Sha256Hash prev = ri.getPrevRewardHash();
            out.write(prev != null ? prev.getBytes() : ZERO_HASH_BYTES);
            TreeSet<Sha256Hash> blocks = new TreeSet<>();
            if (ri.getBlocks() != null) {
                blocks.addAll(ri.getBlocks());
            }
            out.writeInt(blocks.size());
            for (Sha256Hash h : blocks) {
                out.write(h.getBytes());
            }
            out.writeBoolean(ri.getOrdermatchingResult() != null);
            if (ri.getOrdermatchingResult() != null) {
                out.write(ri.getOrdermatchingResult().getBytes());
            }
            out.writeBoolean(ri.getContractResult() != null);
            if (ri.getContractResult() != null) {
                out.write(ri.getContractResult().getBytes());
            }
            out.writeBoolean(ri.getValidatorSetHash() != null);
            if (ri.getValidatorSetHash() != null) {
                out.write(ri.getValidatorSetHash().getBytes());
            }
            out.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static byte[] sha256(byte[] input) {
        try {
            return java.security.MessageDigest.getInstance("SHA-256").digest(input);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
