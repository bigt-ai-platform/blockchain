package net.bigtai.server.service;

import java.security.MessageDigest;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtai.core.Sha256Hash;
import net.bigtai.store.BlockStoreInterface;

/** Proposer-election seed: the last finalized checkpoint hash, else a deterministic epoch seed. */
@Service
public class RandaoService {

    /** pos_state key holding the last FINALIZED checkpoint block hash (election seed). */
    public static final String FINALIZED_SELECTION_SEED_KEY = "fseed";

    /**
     * pos_state key holding the epoch of the checkpoint that produced
     * {@link #FINALIZED_SELECTION_SEED_KEY}. {@code 0} (or absent) means finality
     * has never advanced past the genesis checkpoint, so the seed is still
     * node-local rather than a chain fact.
     */
    public static final String FINALIZED_SELECTION_EPOCH_KEY = "fsep";

    @Autowired
    private net.bigtai.params.NetworkParameters networkParameters;

    private long slotsPerEpoch() {
        return networkParameters != null ? networkParameters.getSlotsPerEpoch()
                : net.bigtai.server.service.SlotService.SLOTS_PER_EPOCH_DEFAULT;
    }

    /**
     * The seed used to elect the proposer for {@code slot}: the last FINALIZED
     * checkpoint's block hash ({@code randao/fseed}). Finality is shared by every
     * node, so the elected proposer is a chain fact independent of a node's local
     * tip. Before any finality it falls back to the deterministic seed of the
     * epoch two back.
     */
    public static byte[] selectionMixForSlot(long slot, long slotsPerEpoch, BlockStoreInterface store) {
        if (store != null) {
            try {
                byte[] seed = store.getPosState("randao", FINALIZED_SELECTION_SEED_KEY);
                if (seed != null && seed.length > 0) {
                    return seed;
                }
            } catch (Exception e) {
                // fall through to the deterministic seed
            }
        }
        long sourceEpoch = slotsPerEpoch > 0 ? slot / slotsPerEpoch - 2 : -2;
        return sha256(String.valueOf(sourceEpoch).getBytes());
    }

    public byte[] getSelectionMix(long slot, BlockStoreInterface store) {
        return selectionMixForSlot(slot, slotsPerEpoch(), store);
    }

    /** Epoch whose last beacon is the election boundary for {@code slot}. */
    public static long boundaryEpochForSlot(long slot, long slotsPerEpoch) {
        return slotsPerEpoch > 0 ? slot / slotsPerEpoch - 2 : -2L;
    }

    /** Longest ancestry walk accepted before falling back to the legacy seed. */
    private static final int MAX_BOUNDARY_WALK = 4 * 256;

    /**
     * C2 (behind {@link net.bigtai.server.service.base.L0ConsensusFixGate}): the
     * election seed for {@code slot} derived from the beacon's OWN ancestry.
     *
     * <p>The boundary is the last beacon at or below epoch
     * {@code slot/SLOTS_PER_EPOCH - 2} reached by walking
     * {@code prevRewardHash} back from {@code ancestryAnchor}. The seed is then
     * that beacon's hash — a chain fact every node that holds the block's
     * ancestry computes identically, independent of its local finalized tip, its
     * clock and its peer set.
     *
     * <p>Falls back to the legacy {@link #selectionMixForSlot} seed when the walk
     * cannot reach the boundary (cold start, pruned ancestry, boundary epoch
     * &lt; 0). Falling back keeps a node syncing instead of forking; it is also
     * why this must be activated together with C7 (boundary-keyed snapshots).
     */
    public static byte[] seedForAncestry(net.bigtai.core.Block ancestryAnchor, long slot, long slotsPerEpoch,
            BlockStoreInterface store) {
        Sha256Hash boundary = boundaryHashForAncestry(ancestryAnchor, slot, slotsPerEpoch, store);
        if (boundary == null) {
            return selectionMixForSlot(slot, slotsPerEpoch, store);
        }
        return boundary.getBytes();
    }

    /**
     * The boundary beacon for {@code slot} on {@code ancestryAnchor}'s ancestry,
     * or null when the walk cannot reach it (the caller then falls back to the
     * legacy seed/snapshot).
     */
    public static Sha256Hash boundaryHashForAncestry(net.bigtai.core.Block ancestryAnchor, long slot,
            long slotsPerEpoch, BlockStoreInterface store) {
        long boundaryEpoch = boundaryEpochForSlot(slot, slotsPerEpoch);
        if (boundaryEpoch < 0 || ancestryAnchor == null || store == null) {
            return null;
        }
        return boundaryHashAtEpoch(ancestryAnchor, boundaryEpoch, slotsPerEpoch, store);
    }

    /**
     * K6 (2026-11-29 review): the beacons that WRITE the election snapshot use
     * the key convention {@code validators_<beaconSlotEpoch - 1>}. The snapshot
     * consumed by a slot in epoch {@code E} is therefore written by a beacon in
     * epoch {@code E - 1}, i.e. one epoch LATER than
     * {@link #boundaryEpochForSlot}. The old reader resolved the
     * {@code E - 2} boundary, which could never name that writer, so every
     * boundary-keyed row was unreachable and both sides silently used the shared
     * legacy row.
     *
     * <p>
     * This resolves the newest beacon at or below {@code sourceEpoch + 1} on the
     * SAME ancestry the verifier walks, so the proposer and verifier load the
     * identical row.
     */
    public static Sha256Hash boundaryHashForSnapshot(net.bigtai.core.Block ancestryAnchor, long slot,
            long slotsPerEpoch, BlockStoreInterface store) {
        long sourceEpoch = boundaryEpochForSlot(slot, slotsPerEpoch);
        if (sourceEpoch < 0 || ancestryAnchor == null || store == null) {
            return null;
        }
        return boundaryHashAtEpoch(ancestryAnchor, sourceEpoch + 1, slotsPerEpoch, store);
    }

    /**
     * The newest beacon on {@code anchor}'s reward ancestry whose slot epoch is
     * at or below {@code boundaryEpoch}; null when the walk cannot get there.
     */
    private static Sha256Hash boundaryHashAtEpoch(net.bigtai.core.Block anchor, long boundaryEpoch,
            long slotsPerEpoch, BlockStoreInterface store) {
        net.bigtai.core.Block cursor = anchor;
        int steps = 0;
        while (cursor != null && steps++ < MAX_BOUNDARY_WALK) {
            net.bigtai.core.SlotData sd;
            try {
                sd = net.bigtai.core.SlotDataCodec.of(cursor);
            } catch (java.io.IOException e) {
                return null;
            }
            long epoch = sd == null || slotsPerEpoch <= 0 ? -1 : sd.getSlot() / slotsPerEpoch;
            if (epoch <= boundaryEpoch) {
                return cursor.getHash();
            }
            Sha256Hash prev = rewardPrevHash(cursor);
            if (prev == null || Sha256Hash.ZERO_HASH.equals(prev)) {
                return null;
            }
            try {
                cursor = store.get(prev);
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    private static Sha256Hash rewardPrevHash(net.bigtai.core.Block block) {
        if (block == null || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return null;
        }
        try {
            return new net.bigtai.core.RewardInfo()
                    .parseChecked(block.getTransactions().get(0).getData()).getPrevRewardHash();
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] sha256(byte[] input) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(input);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
