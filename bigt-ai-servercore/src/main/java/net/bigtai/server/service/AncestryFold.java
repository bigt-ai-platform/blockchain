package net.bigtai.server.service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * STK-N14 / LK-N7 (2026-12-13 review), Phase 6a: the read-only ancestry fold.
 *
 * <p>
 * Everything branch-derived must be a function of one anchor's own reward
 * ancestry, never of a table this node happened to write. This class performs
 * that walk once and exposes:
 *
 * <ul>
 * <li>the CONFIRMED set — every block referenced by an epoch-start beacon's
 * {@link RewardInfo#getBlocks()} at or below the read's position bound, with
 * its EARLIEST referencing chainlength (VAL-N13);</li>
 * <li>the ordered reward beacons and their positions/epochs.</li>
 * </ul>
 *
 * <p>
 * It deliberately reads no {@code stake_deposits}, {@code stake_bonds},
 * {@code stakeconf}, slash/exit ledger, leak delta or churn marker. A missing
 * referenced body is NOT a verdict: the walk only needs the beacon header, so
 * an unavailable BEACON is a missing dependency (defer). A referenced block
 * that is not stored is still a confirmed fact of this ancestry.
 *
 * <p>
 * Additive only in Phase 6a: no existing reader is switched to it yet.
 */
public final class AncestryFold {

    /** Same bound the existing ancestry readers use. */
    public static final int MAX_ANCESTRY_WALK = 4096;

    /** One reward-chain beacon on the folded ancestry, ascending by position. */
    public record Beacon(Sha256Hash hash, long chainlength, long epoch, boolean epochStart) {
    }

    /**
     * Branch-derived validator view (Phase 6b fills it; shaped here so the read
     * API is stable). {@code pubkey} is also the attester key.
     */
    public record BranchValidator(byte[] pubkey, byte[] withdrawalCredentials, BigInteger amount,
            long activatedEpoch, boolean slashed, long slashPosition, boolean exited, long exitPosition,
            Sha256Hash originStakeBlock) {
    }

    private final List<Beacon> beacons;
    private final Map<Sha256Hash, Long> confirmed;
    private final boolean complete;

    private AncestryFold(List<Beacon> beacons, Map<Sha256Hash, Long> confirmed, boolean complete) {
        this.beacons = List.copyOf(beacons);
        this.confirmed = Map.copyOf(confirmed);
        this.complete = complete;
    }

    /**
     * Walks {@code anchor}'s reward ancestry down to genesis (or the step cap).
     *
     * @param positionBound the highest chainlength whose references count for
     *                      this read; negative means no bound
     * @throws TransientCheckException when the ancestry itself is unreadable or
     *                                 incomplete (missing beacon, bad header,
     *                                 cycle, or the walk cap)
     */
    public static AncestryFold walk(Sha256Hash anchor, long positionBound, BlockStoreInterface store,
            NetworkParameters params) throws BlockStoreException {
        if (anchor == null) {
            throw new TransientCheckException("ancestry anchor is missing");
        }
        if (store == null) {
            throw new TransientCheckException("ancestry store is missing");
        }
        long slots = params != null ? params.getSlotsPerEpoch() : 0L;
        List<Beacon> beacons = new ArrayList<>();
        Map<Sha256Hash, Long> confirmed = new HashMap<>();
        Set<Sha256Hash> visited = new HashSet<>();
        Sha256Hash cursor = anchor;
        boolean complete = false;
        int steps = 0;
        while (cursor != null) {
            if (steps++ >= MAX_ANCESTRY_WALK) {
                break;
            }
            if (!visited.add(cursor)) {
                throw new TransientCheckException("ancestry cycle at " + cursor);
            }
            Block block = store.get(cursor);
            if (block == null) {
                // The ancestry cannot be judged without this header.
                throw new TransientCheckException("ancestry block is missing: " + cursor);
            }
            if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                complete = true;
                break;
            }
            if (block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                // A container between beacons: continue through the DAG parent.
                cursor = block.getPrevBlockHash();
                continue;
            }
            RewardInfo ri = rewardInfo(block, cursor);
            long chainlength = ri.getChainlength();
            if (chainlength < 0) {
                throw new TransientCheckException("reward position is missing at " + cursor);
            }
            if (positionBound < 0 || chainlength <= positionBound) {
                if (ri.getBlocks() != null) {
                    for (Sha256Hash referenced : ri.getBlocks()) {
                        if (referenced != null) {
                            // Earliest confirmation wins (VAL-N13): a later
                            // re-reference must not move the position.
                            confirmed.merge(referenced, chainlength, Math::min);
                        }
                    }
                }
                boolean epochStart = slots > 0
                        && SlotService.isEpochStartBeacon(block, ri, slots);
                beacons.add(new Beacon(cursor, chainlength,
                        slots > 0 ? chainlength / slots : 0L, epochStart));
            }
            cursor = ri.getPrevRewardHash();
        }
        if (!complete) {
            throw new TransientCheckException(
                    "ancestry walk from " + anchor + " did not reach genesis within " + MAX_ANCESTRY_WALK);
        }
        beacons.sort(Comparator.comparingLong(Beacon::chainlength));
        return new AncestryFold(beacons, confirmed, true);
    }

    private static RewardInfo rewardInfo(Block beacon, Sha256Hash hash) {
        if (beacon.getTransactions() == null || beacon.getTransactions().isEmpty()
                || beacon.getTransactions().get(0).getData() == null) {
            throw new TransientCheckException("reward header is missing at " + hash);
        }
        try {
            RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
            if (ri == null) {
                throw new TransientCheckException("reward header is unreadable at " + hash);
            }
            return ri;
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException("reward header is unreadable at " + hash, e);
        }
    }

    /** Reward beacons on this ancestry, ascending by chainlength. */
    public List<Beacon> beacons() {
        return beacons;
    }

    /** Confirmed block -> earliest referencing chainlength. */
    public Map<Sha256Hash, Long> confirmedBlocks() {
        return confirmed;
    }

    /** The earliest confirmation position of {@code block}, or null when not on this ancestry. */
    public Long positionOf(Sha256Hash block) {
        return confirmed.get(block);
    }

    /** True when the walk reached genesis; this implementation only returns complete folds. */
    public boolean isComplete() {
        return complete;
    }
}
