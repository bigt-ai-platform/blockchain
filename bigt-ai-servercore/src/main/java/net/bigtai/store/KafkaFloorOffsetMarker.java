package net.bigtai.store;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Optional;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;

/**
 * Node-local Kafka offset-to-floor bootstrap marker (R9, §5.3).
 *
 * <p>A snapshot/local floor is persisted with the Kafka partition/offset that
 * corresponds to that floor. The marker is stored as one row in the existing
 * Node-local {@code settings} table (never in a {@code pos_state} service and
 * never in the state root/snapshot), so adding it cannot change state coverage
 * or fail the unknown-{@code pos_state} coverage rule.</p>
 *
 * <p>Startup/ingest consult the marker to decide whether a Kafka record is
 * pre-floor (offset at or below the recorded floor offset: skip/drop without
 * touching a pruned store) or post-floor (offset above the recorded offset:
 * process normally). A missing, malformed, or floor-mismatched marker fails
 * closed to {@link Direction#FALLBACK_REPLAY_GUARD}, which preserves the
 * existing deterministic chainlength-based pre-floor suppression in
 * {@link net.bigtai.kafka.KafkaFloorReplayGuard}.</p>
 */
public final class KafkaFloorOffsetMarker {

    /** Node-local {@code settings.name}; must fit the varchar(32) column. */
    public static final String SETTING_NAME = "kafka_floor_offset_marker";

    private static final byte FORMAT_VERSION = 1;
    private static final int ENCODED_LENGTH = 1 + 32 + 8 + 4 + 8;

    public static final int UNBOUND_PARTITION = -1;
    public static final long UNBOUND_OFFSET = -1L;

    private KafkaFloorOffsetMarker() {
    }

    /** Outcome of consulting the marker for one Kafka record. */
    public enum Direction {
        /** Offset at or below the recorded floor offset: drop/commit without storing. */
        SKIP_PRE_FLOOR,
        /** Offset above the recorded floor offset: process through the normal ingress path. */
        PROCESS_POST_FLOOR,
        /** No usable marker: retain the existing chainlength pre-floor replay guard. */
        FALLBACK_REPLAY_GUARD
    }

    /**
     * Decision plus the validated marker (non-null only when the marker parsed
     * and matched the persisted {@code snapfloor/floor}; it may still be
     * non-null with {@link Direction#FALLBACK_REPLAY_GUARD} when the marker has
     * no bound offset or the partition differs).
     */
    public record Decision(Direction direction, Marker marker) {
        public Decision {
            if (direction == null) {
                direction = Direction.FALLBACK_REPLAY_GUARD;
            }
        }

        public static Decision fallback(Marker marker) {
            return new Decision(Direction.FALLBACK_REPLAY_GUARD, marker);
        }
    }

    /** The persisted floor identity plus its Kafka partition/offset binding. */
    public record Marker(byte[] floorCheckpointHash, long floorChainlength, int partition,
            long offset) {
        public Marker {
            if (floorCheckpointHash == null || floorCheckpointHash.length != 32) {
                throw new IllegalArgumentException("floorCheckpointHash must be 32 bytes");
            }
            if (floorChainlength < 0L) {
                throw new IllegalArgumentException("floorChainlength must be >= 0");
            }
            boolean unbound = partition == UNBOUND_PARTITION && offset == UNBOUND_OFFSET;
            boolean bound = partition >= 0 && offset >= 0L;
            if (!unbound && !bound) {
                throw new IllegalArgumentException(
                        "Kafka partition/offset must both be bound or both unbound");
            }
            floorCheckpointHash = floorCheckpointHash.clone();
        }

        public boolean isBound() {
            return partition >= 0 && offset >= 0L;
        }

        public byte[] encode() {
            ByteBuffer out = ByteBuffer.allocate(ENCODED_LENGTH);
            out.put(FORMAT_VERSION);
            out.put(floorCheckpointHash);
            out.putLong(floorChainlength);
            out.putInt(partition);
            out.putLong(offset);
            return out.array();
        }

        public static Marker decode(byte[] raw) {
            if (raw == null || raw.length != ENCODED_LENGTH) {
                throw new IllegalArgumentException("malformed Kafka floor marker length");
            }
            ByteBuffer in = ByteBuffer.wrap(raw);
            byte version = in.get();
            if (version != FORMAT_VERSION) {
                throw new IllegalArgumentException("unsupported Kafka floor marker version " + version);
            }
            byte[] hash = new byte[32];
            in.get(hash);
            long chainlength = in.getLong();
            int partition = in.getInt();
            long offset = in.getLong();
            if (in.hasRemaining()) {
                throw new IllegalArgumentException("trailing bytes in Kafka floor marker");
            }
            return new Marker(hash, chainlength, partition, offset);
        }

        public boolean sameBinding(Marker other) {
            return other != null && partition == other.partition && offset == other.offset
                    && floorChainlength == other.floorChainlength
                    && Arrays.equals(floorCheckpointHash, other.floorCheckpointHash);
        }
    }

    /** Optional resolver of the Kafka position corresponding to a committed floor. */
    @FunctionalInterface
    public interface OffsetResolver {
        OffsetBinding resolve(SnapshotFloor floor) throws BlockStoreException;
    }

    /** Partition/offset pair, both unbound when the caller has no Kafka position yet. */
    public record OffsetBinding(int partition, long offset) {
        public static final OffsetBinding UNBOUND =
                new OffsetBinding(UNBOUND_PARTITION, UNBOUND_OFFSET);

        public OffsetBinding {
            boolean unbound = partition == UNBOUND_PARTITION && offset == UNBOUND_OFFSET;
            boolean bound = partition >= 0 && offset >= 0L;
            if (!unbound && !bound) {
                throw new IllegalArgumentException(
                        "Kafka partition/offset must both be bound or both unbound");
            }
        }
    }

    // ------------------------------------------------------------------
    // write / read
    // ------------------------------------------------------------------

    /**
     * Records the marker for a committed floor. Idempotent for the same floor
     * and binding; never downgrades a valid higher floor; a different
     * checkpoint hash at the same chainlength is refused (floors advance
     * atomically only to a strictly higher verified floor). A malformed stored
     * marker is replaced by the authoritative new floor.
     *
     * @return true when the stored bytes changed
     */
    public static boolean recordFloor(BlockStoreInterface store, SnapshotFloor floor,
            int partition, long offset) throws BlockStoreException {
        if (store == null || floor == null) {
            throw new IllegalArgumentException("store and floor are required");
        }
        return recordFloor(store, floor.checkpointHash, floor.checkpointChainlength, partition,
                offset);
    }

    public static boolean recordFloor(BlockStoreInterface store, byte[] floorCheckpointHash,
            long floorChainlength, int partition, long offset) throws BlockStoreException {
        if (store == null) {
            throw new IllegalArgumentException("store is required");
        }
        Marker candidate = new Marker(floorCheckpointHash, floorChainlength, partition, offset);
        Optional<Marker> existing = tryLoad(store);
        if (existing.isPresent()) {
            Marker old = existing.get();
            if (old.floorChainlength > floorChainlength) {
                return false; // stale write: never downgrade the marker
            }
            if (old.floorChainlength == floorChainlength) {
                if (!Arrays.equals(old.floorCheckpointHash, candidate.floorCheckpointHash)) {
                    return false; // a different floor at the same height is not a valid advance
                }
                if (candidate.isBound() && old.isBound()
                        && old.partition == candidate.partition
                        && candidate.offset < old.offset) {
                    return false; // never rewind the bound offset for the same floor
                }
                if (!candidate.isBound() && old.isBound()) {
                    return false; // keep an existing offset binding on an idempotent re-commit
                }
                if (old.sameBinding(candidate)) {
                    return false;
                }
            }
        }
        store.saveSettingValue(SETTING_NAME, candidate.encode());
        return true;
    }

    /** Loads the marker; malformed stored bytes are treated as absent (fail closed). */
    public static Optional<Marker> load(BlockStoreInterface store) {
        return tryLoad(store);
    }

    private static Optional<Marker> tryLoad(BlockStoreInterface store) {
        if (store == null) {
            return Optional.empty();
        }
        try {
            byte[] raw = store.getSettingValue(SETTING_NAME);
            if (raw == null) {
                return Optional.empty();
            }
            return Optional.of(Marker.decode(raw));
        } catch (Exception malformedOrUnreadable) {
            return Optional.empty();
        }
    }

    /**
     * Validates a loaded marker against the authoritative persisted
     * {@code snapfloor/floor}. Returns null when there is no stored floor, the
     * floor is unreadable/corrupt, or the marker disagrees with it (fail
     * closed).
     */
    static Marker validatedAgainstFloor(BlockStoreInterface store, Marker marker) {
        if (marker == null) {
            return null;
        }
        try {
            SnapshotFloor floor = new SnapfloorState(store).loadFloor();
            if (floor == null) {
                return null;
            }
            if (floor.checkpointChainlength != marker.floorChainlength
                    || !Arrays.equals(floor.checkpointHash, marker.floorCheckpointHash)) {
                return null;
            }
            return marker;
        } catch (Exception corruptOrUnreadable) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // decision
    // ------------------------------------------------------------------

    /**
     * Decides how one Kafka record at {@code (partition, offset)} is handled.
     * Missing/malformed/unbound/floor-mismatched/partition-mismatched markers
     * fall back to the existing replay guard; never throws on store failures.
     */
    public static Decision decide(BlockStoreInterface store, int partition, long offset) {
        Marker marker = tryLoad(store).orElse(null);
        marker = validatedAgainstFloor(store, marker);
        if (marker == null || !marker.isBound()) {
            return Decision.fallback(marker);
        }
        if (partition < 0 || offset < 0L) {
            return Decision.fallback(marker);
        }
        if (marker.partition != partition) {
            return Decision.fallback(marker);
        }
        if (offset <= marker.offset) {
            return new Decision(Direction.SKIP_PRE_FLOOR, marker);
        }
        return new Decision(Direction.PROCESS_POST_FLOOR, marker);
    }
}
