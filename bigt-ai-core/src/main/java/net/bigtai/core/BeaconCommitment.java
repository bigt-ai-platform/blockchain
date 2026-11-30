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
        List<Transaction> transactions = block.getTransactions();
        if (transactions.isEmpty()) {
            throw new IllegalArgumentException("beacon commitment needs the RewardInfo transaction");
        }
        List<Sha256Hash> leaves = new ArrayList<>(transactions.size());
        boolean replaced = false;
        for (Transaction tx : transactions) {
            if (!replaced && SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
                leaves.add(slotDataTxHash(block.getParams(), sd));
                replaced = true;
            } else {
                leaves.add(tx.getHash());
            }
        }
        if (!replaced) {
            throw new IllegalArgumentException("beacon commitment needs a SlotData transaction in the block");
        }
        Sha256Hash headerHash = block.calculateHeaderHash(Block.merkleRootOf(leaves));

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
