package net.bigtai.store;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.AncestryFold;
import net.bigtai.server.service.SlotService;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;

/**
 * A.7 canonical {@code fee} singleton computation at checkpoint C.
 *
 * <p>The value is the {@link BigInteger} sum of the canonical per-block fee
 * surplus over every block on {@code ancestry(C)} at chainlength
 * {@code <= C.cl}. It is never copied from the node-local {@code pos_state}
 * {@code fee} rows, which are cumulative admission-time counters that can
 * include unconfirmed blocks and reorged branches. {@link #canonicalFeeAtC}
 * walks the committed ancestry, reads every block body and evaluates
 * {@link SlotService#computeFeeSurplus(Block, BlockStoreInterface,
 * NetworkParameters, long)} at the block's canonical reward position (its own
 * chainlength for a beacon, or the earliest confirming beacon chainlength for
 * a confirmed non-beacon block).</p>
 *
 * <p>The rule deliberately fails closed (returns a defer reason) when a
 * required block body or UTXO input is not readable, or when a verified
 * snapshot floor exists. A verified floor's membership image stores only the
 * leaf hash for a {@code fee} leaf; it does not retain the raw baseline
 * value, so the canonical cumulative fee can never be reconstructed across a
 * floor without an additional stored baseline record. No value is fabricated
 * in any of those cases.</p>
 */
public final class SnapshotFeeAccounting {

    private SnapshotFeeAccounting() {
    }

    /** Result of the canonical fee computation: either a value or a defer reason. */
    public record Result(BigInteger value, String deferReason) {
        public boolean deferred() {
            return deferReason != null;
        }

        public static Result of(BigInteger value) {
            return new Result(value == null ? BigInteger.ZERO : value, null);
        }

        public static Result defer(String reason) {
            return new Result(null, reason == null || reason.isEmpty()
                    ? "canonical-fee-surplus-unavailable" : reason);
        }
    }

    /** A.7 canonical fee surplus value at C, or a deterministic defer reason. */
    public static Result canonicalFeeAtC(BlockStoreInterface store, NetworkParameters params,
            Sha256Hash checkpoint, SnapshotStateCollector.CheckpointContext cp) {
        if (store == null || params == null || checkpoint == null || cp == null) {
            return Result.defer("missing-fee-computation-inputs");
        }
        // A verified floor image has no raw fee baseline value. Documented
        // fail-closed rule: the cumulative value cannot be computed across it.
        try {
            SnapshotFloor floor = new SnapfloorState(store).loadFloor();
            if (floor != null && (floor.flags & SnapshotFloor.FLAG_VERIFIED) != 0) {
                return Result.defer("verified-floor-fee-baseline-unavailable");
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (BlockStoreException e) {
            return Result.defer("snapfloor-unreadable:" + e.getMessage());
        } catch (RuntimeException e) {
            return Result.defer("snapfloor-unreadable:" + e.getMessage());
        }

        AncestryFold fold;
        try {
            fold = AncestryFold.walk(checkpoint, cp.chainlength(), store, params);
        } catch (TransientCheckException e) {
            return Result.defer("ancestry-unavailable:" + e.getMessage());
        } catch (BlockStoreException e) {
            return Result.defer("ancestry-unavailable:" + e.getMessage());
        } catch (RuntimeException e) {
            return Result.defer("ancestry-unavailable:" + e.getMessage());
        }

        // Collect every block on ancestry(C) at <= C.cl and its canonical
        // reward position. Beacons use their own chainlength; confirmed blocks
        // use the earliest confirming beacon chainlength (fold.confirmedBlocks).
        Map<Sha256Hash, Long> positions = new HashMap<>();
        for (AncestryFold.Beacon beacon : fold.beacons()) {
            if (beacon == null || beacon.hash() == null) {
                continue;
            }
            if (beacon.chainlength() <= cp.chainlength()) {
                positions.merge(beacon.hash(), beacon.chainlength(), Math::min);
            }
        }
        for (Map.Entry<Sha256Hash, Long> e : fold.confirmedBlocks().entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            if (e.getValue() <= cp.chainlength()) {
                positions.merge(e.getKey(), e.getValue(), Math::min);
            }
        }
        List<Map.Entry<Sha256Hash, Long>> ordered = new ArrayList<>(positions.entrySet());
        ordered.sort(Comparator
                .comparingLong((Map.Entry<Sha256Hash, Long> e) -> e.getValue())
                .thenComparing(e -> e.getKey().toString()));

        BigInteger total = BigInteger.ZERO;
        for (Map.Entry<Sha256Hash, Long> e : ordered) {
            Sha256Hash hash = e.getKey();
            long position = e.getValue();
            Block block;
            try {
                block = store.get(hash);
            } catch (BlockStoreException ex) {
                return Result.defer("fee-block-unreadable:" + hash + ":" + ex.getMessage());
            }
            if (block == null) {
                return Result.defer("fee-block-body-missing:" + hash);
            }
            BigInteger contribution;
            try {
                contribution = SlotService.computeFeeSurplus(block, store, params, position);
            } catch (BlockStoreException ex) {
                return Result.defer("fee-surplus-unavailable:" + hash + ":" + ex.getMessage());
            } catch (Exception ex) {
                return Result.defer("fee-surplus-unavailable:" + hash + ":" + ex.getMessage());
            }
            if (contribution != null && contribution.signum() > 0) {
                total = total.add(contribution);
            }
        }
        return Result.of(total);
    }

    /** Canonical encoded fee leaf value ({@code BigInteger.toByteArray()}, zero is {0x00}). */
    public static byte[] encode(BigInteger value) {
        return (value == null ? BigInteger.ZERO : value).toByteArray();
    }
}
