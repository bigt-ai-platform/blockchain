package net.bigtai.store;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;

/**
 * Node-local Kafka offset-to-floor bootstrap marker (R9, §5.3).
 *
 * <p>A snapshot/local floor is persisted with the Kafka partition/offset
 * positions that correspond to that floor. The marker is stored as one row in
 * the existing Node-local {@code settings} table (never in a {@code pos_state}
 * service and never in the state root/snapshot), so adding it cannot change
 * state coverage or fail the unknown-{@code pos_state} coverage rule.</p>
 *
 * <p>The marker holds a bounded per-partition map: partition {@code p} maps to
 * the greatest Kafka offset on {@code p} at or below the floor, and records at
 * {@code offset <= floorOffset[p]} are pre-floor. Kafka chain topics are
 * normally single-partition, but the marker must still be correct if a topic is
 * partitioned or re-partitioned; a partition with no recorded binding falls
 * back to the deterministic chainlength replay guard.</p>
 *
 * <p>Encoding is canonical and idempotent (v2: version, 32-byte floor hash,
 * chainlength, count, then strictly ascending {@code (u32 partition, u64
 * offset)} pairs). Legacy v1 rows (single partition/offset) are accepted on
 * decode and migrated to v2 on the next write. A missing, malformed,
 * unbound, floor-mismatched or partition-unmapped marker fails closed to
 * {@link Direction#FALLBACK_REPLAY_GUARD}, which preserves the existing
 * deterministic chainlength-based pre-floor suppression in
 * {@link net.bigtai.kafka.KafkaFloorReplayGuard}.</p>
 */
public final class KafkaFloorOffsetMarker {

    /** Node-local {@code settings.name}; must fit the varchar(32) column. */
    public static final String SETTING_NAME = "kafka_floor_offset_marker";

    private static final byte FORMAT_VERSION_V1 = 1;
    private static final byte FORMAT_VERSION = 2;
    /** Bounded marker map: at most this many Kafka partitions are tracked. */
    public static final int MAX_PARTITIONS = 64;

    private static final int V1_ENCODED_LENGTH = 1 + 32 + 8 + 4 + 8;
    private static final int V2_HEADER_LENGTH = 1 + 32 + 8 + 2;
    private static final int V2_ENTRY_LENGTH = 4 + 8;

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
        /** No usable marker/binding: retain the existing chainlength pre-floor replay guard. */
        FALLBACK_REPLAY_GUARD
    }

    /**
     * Decision plus the validated marker (non-null only when the marker parsed
     * and matched the persisted {@code snapfloor/floor}; it may still be
     * non-null with {@link Direction#FALLBACK_REPLAY_GUARD} when the marker has
     * no bound offset for the partition).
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

    /** Per-partition floor offsets (empty = unbound). Canonically ordered. */
    public record OffsetBindings(Map<Integer, Long> offsets) {
        public static final OffsetBindings UNBOUND = new OffsetBindings(Map.of());

        public OffsetBindings {
            if (offsets == null) {
                offsets = Map.of();
            }
            if (offsets.size() > MAX_PARTITIONS) {
                throw new IllegalArgumentException(
                        "Kafka offset bindings exceed " + MAX_PARTITIONS + " partitions");
            }
            TreeMap<Integer, Long> sorted = new TreeMap<>();
            for (Map.Entry<Integer, Long> e : offsets.entrySet()) {
                Integer partition = e.getKey();
                Long offset = e.getValue();
                if (partition == null || partition < 0) {
                    throw new IllegalArgumentException("Kafka partition must be >= 0");
                }
                if (offset == null || offset < 0L) {
                    throw new IllegalArgumentException("Kafka offset must be >= 0");
                }
                sorted.put(partition, offset);
            }
            offsets = Collections.unmodifiableMap(sorted);
        }

        public static OffsetBindings of(int partition, long offset) {
            return new OffsetBindings(Map.of(partition, offset));
        }

        public boolean isBound() {
            return !offsets.isEmpty();
        }

        public boolean isEmpty() {
            return offsets.isEmpty();
        }

        public Long offsetFor(int partition) {
            return offsets.get(partition);
        }
    }

    /** Single-partition convenience retained for source compatibility. */
    public static OffsetBindings binding(int partition, long offset) {
        boolean unbound = partition == UNBOUND_PARTITION && offset == UNBOUND_OFFSET;
        if (unbound) {
            return OffsetBindings.UNBOUND;
        }
        return OffsetBindings.of(partition, offset);
    }

    /** The persisted floor identity plus its per-partition Kafka offset bindings. */
    public record Marker(byte[] floorCheckpointHash, long floorChainlength,
            Map<Integer, Long> partitionOffsets) {
        public Marker {
            if (floorCheckpointHash == null || floorCheckpointHash.length != 32) {
                throw new IllegalArgumentException("floorCheckpointHash must be 32 bytes");
            }
            if (floorChainlength < 0L) {
                throw new IllegalArgumentException("floorChainlength must be >= 0");
            }
            partitionOffsets = new OffsetBindings(partitionOffsets).offsets();
            floorCheckpointHash = floorCheckpointHash.clone();
        }

        /** Single-partition constructor (unbound when partition/offset are both -1). */
        public Marker(byte[] floorCheckpointHash, long floorChainlength, int partition,
                long offset) {
            this(floorCheckpointHash, floorChainlength,
                    partition == UNBOUND_PARTITION && offset == UNBOUND_OFFSET
                            ? Map.of()
                            : Map.of(validatedPartition(partition), validatedOffset(offset)));
        }

        private static Integer validatedPartition(int partition) {
            if (partition < 0) {
                throw new IllegalArgumentException(
                        "Kafka partition must be >= 0 (or both partition and offset unbound)");
            }
            return partition;
        }

        private static Long validatedOffset(long offset) {
            if (offset < 0L) {
                throw new IllegalArgumentException(
                        "Kafka offset must be >= 0 (or both partition and offset unbound)");
            }
            return offset;
        }

        public boolean isBound() {
            return !partitionOffsets.isEmpty();
        }

        public int partitionCount() {
            return partitionOffsets.size();
        }

        public Long offsetFor(int partition) {
            return partitionOffsets.get(partition);
        }

        public int partition() {
            return partitionOffsets.size() == 1
                    ? partitionOffsets.keySet().iterator().next() : UNBOUND_PARTITION;
        }

        public long offset() {
            return partitionOffsets.size() == 1
                    ? partitionOffsets.values().iterator().next() : UNBOUND_OFFSET;
        }

        public OffsetBindings bindings() {
            return new OffsetBindings(partitionOffsets);
        }

        public byte[] encode() {
            ByteBuffer out = ByteBuffer.allocate(
                    V2_HEADER_LENGTH + partitionOffsets.size() * V2_ENTRY_LENGTH);
            out.put(FORMAT_VERSION);
            out.put(floorCheckpointHash);
            out.putLong(floorChainlength);
            out.putShort((short) partitionOffsets.size());
            for (Map.Entry<Integer, Long> e : partitionOffsets.entrySet()) {
                out.putInt(e.getKey());
                out.putLong(e.getValue());
            }
            return out.array();
        }

        public static Marker decode(byte[] raw) {
            if (raw == null || raw.length == 0) {
                throw new IllegalArgumentException("malformed Kafka floor marker: empty");
            }
            byte version = raw[0];
            if (version == FORMAT_VERSION_V1) {
                return decodeV1(raw);
            }
            if (version == FORMAT_VERSION) {
                return decodeV2(raw);
            }
            throw new IllegalArgumentException("unsupported Kafka floor marker version " + version);
        }

        private static Marker decodeV1(byte[] raw) {
            if (raw.length != V1_ENCODED_LENGTH) {
                throw new IllegalArgumentException("malformed Kafka floor marker length");
            }
            ByteBuffer in = ByteBuffer.wrap(raw);
            in.get(); // version
            byte[] hash = new byte[32];
            in.get(hash);
            long chainlength = in.getLong();
            int partition = in.getInt();
            long offset = in.getLong();
            if (in.hasRemaining()) {
                throw new IllegalArgumentException("trailing bytes in Kafka floor marker");
            }
            if (partition == UNBOUND_PARTITION && offset == UNBOUND_OFFSET) {
                return new Marker(hash, chainlength, Map.of());
            }
            if (partition < 0 || offset < 0L) {
                throw new IllegalArgumentException(
                        "Kafka partition/offset must both be bound or both unbound");
            }
            return new Marker(hash, chainlength, Map.of(partition, offset));
        }

        private static Marker decodeV2(byte[] raw) {
            if (raw.length < V2_HEADER_LENGTH) {
                throw new IllegalArgumentException("malformed Kafka floor marker length");
            }
            ByteBuffer in = ByteBuffer.wrap(raw);
            in.get(); // version
            byte[] hash = new byte[32];
            in.get(hash);
            long chainlength = in.getLong();
            int count = Short.toUnsignedInt(in.getShort());
            if (count > MAX_PARTITIONS) {
                throw new IllegalArgumentException(
                        "Kafka floor marker has too many partitions: " + count);
            }
            if (raw.length != V2_HEADER_LENGTH + count * V2_ENTRY_LENGTH) {
                throw new IllegalArgumentException("malformed Kafka floor marker length");
            }
            TreeMap<Integer, Long> offsets = new TreeMap<>();
            int previous = -1;
            for (int i = 0; i < count; i++) {
                int partition = in.getInt();
                long offset = in.getLong();
                if (partition < 0 || offset < 0L) {
                    throw new IllegalArgumentException(
                            "Kafka partition/offset must be non-negative");
                }
                if (partition <= previous) {
                    throw new IllegalArgumentException(
                            "Kafka floor marker partitions must be strictly ascending");
                }
                previous = partition;
                offsets.put(partition, offset);
            }
            if (in.hasRemaining()) {
                throw new IllegalArgumentException("trailing bytes in Kafka floor marker");
            }
            return new Marker(hash, chainlength, offsets);
        }

        public boolean sameFloor(Marker other) {
            return other != null && floorChainlength == other.floorChainlength
                    && Arrays.equals(floorCheckpointHash, other.floorCheckpointHash);
        }

        public boolean sameBinding(Marker other) {
            return other != null && sameFloor(other)
                    && partitionOffsets.equals(other.partitionOffsets);
        }
    }

    /** Optional resolver of the Kafka positions corresponding to a committed floor. */
    @FunctionalInterface
    public interface OffsetResolver {
        OffsetBindings resolve(SnapshotFloor floor) throws BlockStoreException;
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
     * <p>For the same floor, candidate partitions are merged with the stored
     * map: existing partitions with a higher offset are never rewound and an
     * unbound candidate never erases an existing binding. A strictly higher
     * floor replaces the whole map (old-floor offsets are not carried over).</p>
     *
     * @return true when the stored bytes changed
     */
    public static boolean recordFloor(BlockStoreInterface store, SnapshotFloor floor,
            int partition, long offset) throws BlockStoreException {
        if (store == null || floor == null) {
            throw new IllegalArgumentException("store and floor are required");
        }
        return recordFloor(store, floor.checkpointHash, floor.checkpointChainlength,
                binding(partition, offset));
    }

    public static boolean recordFloor(BlockStoreInterface store, SnapshotFloor floor,
            OffsetBindings bindings) throws BlockStoreException {
        if (store == null || floor == null) {
            throw new IllegalArgumentException("store and floor are required");
        }
        return recordFloor(store, floor.checkpointHash, floor.checkpointChainlength, bindings);
    }

    public static boolean recordFloor(BlockStoreInterface store, byte[] floorCheckpointHash,
            long floorChainlength, int partition, long offset) throws BlockStoreException {
        return recordFloor(store, floorCheckpointHash, floorChainlength,
                binding(partition, offset));
    }

    public static boolean recordFloor(BlockStoreInterface store, byte[] floorCheckpointHash,
            long floorChainlength, OffsetBindings bindings) throws BlockStoreException {
        if (store == null) {
            throw new IllegalArgumentException("store is required");
        }
        OffsetBindings candidateBindings = bindings == null ? OffsetBindings.UNBOUND : bindings;
        Marker candidate = new Marker(floorCheckpointHash, floorChainlength,
                candidateBindings.offsets());
        Marker toWrite = candidate;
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
                TreeMap<Integer, Long> merged = new TreeMap<>(old.partitionOffsets);
                for (Map.Entry<Integer, Long> e : candidate.partitionOffsets.entrySet()) {
                    Long previous = merged.get(e.getKey());
                    if (previous == null || e.getValue() > previous) {
                        merged.put(e.getKey(), e.getValue());
                    }
                }
                if (merged.equals(old.partitionOffsets)) {
                    // Idempotent / no-rewind / unbound-cannot-erase. Still
                    // migrate a legacy v1 row to the canonical v2 encoding.
                    byte[] raw = null;
                    try {
                        raw = store.getSettingValue(SETTING_NAME);
                    } catch (Exception ignore) {
                        // treat as needing rewrite
                    }
                    if (raw != null && raw.length > 0 && raw[0] == FORMAT_VERSION) {
                        return false;
                    }
                    toWrite = new Marker(candidate.floorCheckpointHash, floorChainlength,
                            old.partitionOffsets);
                } else {
                    toWrite = new Marker(candidate.floorCheckpointHash, floorChainlength, merged);
                }
            }
        }
        if (existing.isPresent()) {
            try {
                byte[] current = store.getSettingValue(SETTING_NAME);
                if (current != null && Arrays.equals(current, toWrite.encode())) {
                    return false;
                }
            } catch (Exception ignore) {
                // fall through and overwrite
            }
        }
        store.saveSettingValue(SETTING_NAME, toWrite.encode());
        return true;
    }

    /** Loads the marker; malformed stored bytes are treated as absent (fail closed). */
    public static Optional<Marker> load(BlockStoreInterface store) {
        return tryLoad(store);
    }

    /**
     * Loads the marker and validates it against the authoritative persisted
     * {@code snapfloor/floor}. Empty when absent, malformed, unreadable, no
     * floor is stored, or the marker disagrees with the floor.
     */
    public static Optional<Marker> loadValidated(BlockStoreInterface store) {
        return Optional.ofNullable(validatedAgainstFloor(store, tryLoad(store).orElse(null)));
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
     * Missing/malformed/unbound/floor-mismatched markers and partitions with no
     * recorded binding fall back to the existing replay guard; never throws on
     * store failures.
     */
    public static Decision decide(BlockStoreInterface store, int partition, long offset) {
        Marker marker = loadValidated(store).orElse(null);
        if (marker == null || !marker.isBound()) {
            return Decision.fallback(marker);
        }
        if (partition < 0 || offset < 0L) {
            return Decision.fallback(marker);
        }
        Long floorOffset = marker.offsetFor(partition);
        if (floorOffset == null) {
            return Decision.fallback(marker);
        }
        if (offset <= floorOffset) {
            return new Decision(Direction.SKIP_PRE_FLOOR, marker);
        }
        return new Decision(Direction.PROCESS_POST_FLOOR, marker);
    }
}
