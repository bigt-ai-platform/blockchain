package net.bigtai.state;

import java.util.Arrays;

/**
 * R4 checkpoint selector: pure helper implementing the deterministic epoch
 * boundary and strictly-below-epoch checkpoint selection without ever
 * decoding a (possibly pruned) block body or reading a node-local checkpoint
 * map.
 *
 * <p>The caller supplies the retained {@code blocks.slot} header value (or
 * the verified floor metadata slot) and an ancestry finality provider that
 * returns the latest finalized checkpoint strictly below the requested epoch.
 * A missing retained slot (BEACON {@code -1}) or incomplete ancestry is a
 * defer, never a committed {@code -1}/{@code NONE}.</p>
 */
public final class SnapshotSelector {

    private SnapshotSelector() {
    }

    /** Thrown when retained state is missing/incomplete: callers retry (R5 defer). */
    public static final class DeferredSelectionException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public DeferredSelectionException(String message) {
            super(message);
        }
    }

    /** Thrown when a read result is invalid and must not be retried as defer. */
    public static final class InvalidSelectionException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public InvalidSelectionException(String message) {
            super(message);
        }
    }

    /**
     * Reward-ancestry witness that proves a checkpoint is the canonical
     * boundary of its logical epoch: a tip at or above the epoch boundary on
     * the checkpoint's reward ancestry ({@code chainlength > epoch * slots}).
     * Walking {@code epochBoundaryHash} from it must land on the checkpoint.
     */
    public record Witness(byte[] hash, long chainlength) {
        public Witness {
            if (hash == null || hash.length != 32) {
                throw new IllegalArgumentException("witness hash must be 32 bytes");
            }
            if (chainlength < 0) {
                throw new IllegalArgumentException("witness chainlength must be >= 0");
            }
            hash = hash.clone();
        }

        public byte[] hash() {
            return hash.clone();
        }
    }

    /** Finalized checkpoint anchor on the beacon's reward ancestry. */
    public record Anchor(byte[] checkpointHash, long chainlength, long slot, long epoch) {
        public Anchor {
            if (checkpointHash == null || checkpointHash.length != 32) {
                throw new IllegalArgumentException("checkpointHash must be 32 bytes");
            }
            checkpointHash = checkpointHash.clone();
        }
    }

    /** The selected checkpoint at a boundary beacon. */
    public record Selection(byte[] checkpointHash, long chainlength, long slot, long epoch,
            Witness witness) {
        public Selection {
            checkpointHash = checkpointHash.clone();
        }

        /** Selection without an ancestry witness (cannot carry a missed-slot epoch). */
        public Selection(byte[] checkpointHash, long chainlength, long slot, long epoch) {
            this(checkpointHash, chainlength, slot, epoch, null);
        }

        public byte[] checkpointHash() {
            return checkpointHash.clone();
        }
    }

    /** Ancestry finality reader (delegate to CasperService.finalityOnAncestry on a store). */
    public interface AncestryFinality {
        /**
         * Latest finalized checkpoint strictly below {@code maxExclusiveEpoch}
         * on the reward ancestry of {@code beaconHash} at {@code beaconChainlength},
         * or null before the first finalized epoch. Missing/unreadable state
         * must throw {@link DeferredSelectionException}.
         */
        Anchor finalizedBelow(byte[] beaconHash, long beaconChainlength, long slotsPerEpoch,
                long maxExclusiveEpoch);
    }

    /**
     * Epoch-start decision from the retained header slot only. Negative slot
     * (missing retained metadata) is a defer; never call
     * {@code SlotService.isEpochStartBeacon} which decodes a prunable body.
     */
    public static boolean isEpochStart(long retainedBeaconSlot, long slotsPerEpoch) {
        if (slotsPerEpoch <= 0) {
            throw new InvalidSelectionException("slotsPerEpoch must be positive");
        }
        if (retainedBeaconSlot < 0) {
            throw new DeferredSelectionException("missing retained beacon slot");
        }
        return retainedBeaconSlot % slotsPerEpoch == 0;
    }

    /**
     * R12 pure boundary-commitment rule: only an epoch-start beacon may carry
     * a non-zero {@code snapshotCommitment}; every other beacon must carry
     * ZERO_HASH. A missing retained slot (negative) is missing state and
     * throws {@link DeferredSelectionException} instead of classifying the
     * beacon as boundary/non-boundary.
     */
    public static boolean beaconCommitmentAllowed(long retainedBeaconSlot, long slotsPerEpoch,
            boolean nonZeroCommitment) {
        return isEpochStart(retainedBeaconSlot, slotsPerEpoch) || !nonZeroCommitment;
    }

    /**
     * Selects the committed checkpoint for a beacon: the latest finalized
     * checkpoint strictly below the beacon's chain epoch (inclusive upper
     * bound {@code epoch - 1}, matching
     * {@code SnapshotCommitmentService.defaultSelector}). Returns null when
     * the beacon is not an epoch-start boundary or before the first finalized
     * epoch (the boundary-beacon commitment is then ZERO_HASH).
     */
    public static Selection select(byte[] beaconHash, long beaconChainlength,
            long retainedBeaconSlot, long slotsPerEpoch, AncestryFinality finality) {
        if (!isEpochStart(retainedBeaconSlot, slotsPerEpoch)) {
            return null;
        }
        if (beaconChainlength < 0) {
            throw new DeferredSelectionException("missing beacon chainlength");
        }
        if (beaconHash == null || beaconHash.length != 32) {
            throw new DeferredSelectionException("beacon ancestry anchor is unavailable");
        }
        long epoch = beaconChainlength / slotsPerEpoch;
        if (epoch <= 0) {
            return null;
        }
        // finalizedBelow's bound is EXCLUSIVE: passing epoch selects the latest
        // finalized checkpoint with epoch <= epoch - 1.
        Anchor anchor = finality.finalizedBelow(beaconHash, beaconChainlength, slotsPerEpoch,
                epoch);
        if (anchor == null) {
            return null;
        }
        // Defensive re-check: the selected checkpoint must be strictly below
        // the beacon's own epoch and carry a retained slot.
        if (anchor.epoch() >= epoch) {
            throw new DeferredSelectionException("finalized anchor epoch " + anchor.epoch()
                    + " is not below beacon epoch " + epoch);
        }
        if (anchor.slot() < 0) {
            throw new DeferredSelectionException("checkpoint slot is not retained");
        }
        if (anchor.chainlength() < 0) {
            throw new DeferredSelectionException("checkpoint chainlength is not retained");
        }
        return new Selection(anchor.checkpointHash(), anchor.chainlength(), anchor.slot(),
                anchor.epoch(), new Witness(beaconHash, beaconChainlength));
    }

    /** R15 window start for the confirmed chainlength window at checkpoint C. */
    public static long confirmedWindowStart(long checkpointChainlength, long slotsPerEpoch) {
        return checkpointChainlength - confirmedWindow(checkpointChainlength, slotsPerEpoch);
    }

    public static long confirmedWindow(long checkpointChainlength, long slotsPerEpoch) {
        if (slotsPerEpoch <= 0) {
            throw new InvalidSelectionException("slotsPerEpoch must be positive");
        }
        return SnapshotConstants.FINALITY_WALK_STEPS
                + SnapshotConstants.ATTESTATION_LOOKBACK_EPOCHS * slotsPerEpoch
                + SnapshotConstants.PRUNE_KEEP_MARGIN;
    }

    public static long epochWindow() {
        return SnapshotConstants.W_EPOCH;
    }

    public static long slotWindow(long slotsPerEpoch) {
        if (slotsPerEpoch <= 0) {
            throw new InvalidSelectionException("slotsPerEpoch must be positive");
        }
        return SnapshotConstants.W_EPOCH * slotsPerEpoch;
    }

    /** Window position check for a confirmed-windowed row at checkpoint C. */
    public static boolean inConfirmedWindow(long position, long checkpointChainlength,
            long slotsPerEpoch) {
        return position >= confirmedWindowStart(checkpointChainlength, slotsPerEpoch)
                && position <= checkpointChainlength;
    }

    /** Window check for an epoch-keyed row at checkpoint C. */
    public static boolean inEpochWindow(long chainEpoch, long checkpointEpoch) {
        return chainEpoch >= checkpointEpoch - SnapshotConstants.W_EPOCH;
    }

    /** Window check for a slot-keyed row at checkpoint C. */
    public static boolean inSlotWindow(long slot, long checkpointSlot, long slotsPerEpoch) {
        long window = slotWindow(slotsPerEpoch);
        return slot >= checkpointSlot - window && slot <= checkpointSlot;
    }

    /** Unsigned equality helper used by tests. */
    public static boolean sameHash(byte[] a, byte[] b) {
        return Arrays.equals(a, b);
    }
}
