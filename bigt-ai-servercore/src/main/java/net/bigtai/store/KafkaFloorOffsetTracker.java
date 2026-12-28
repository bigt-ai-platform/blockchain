package net.bigtai.store;

import java.util.Collections;
import java.util.Map;
import java.util.TreeMap;

import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;

/**
 * Node-local observer of consumed Kafka block positions that can map a
 * committed floor back to per-partition Kafka offsets (R9, §5.3).
 *
 * <p>The block stream handler reports every consumed record's
 * {@code (partition, offset, chainlength)}. When a floor at chainlength
 * {@code F} completes, {@link #resolve(SnapshotFloor)} returns, per partition,
 * the greatest observed offset whose block chainlength is at or below
 * {@code F}. That is the inclusive pre-floor offset: records at or below it are
 * superseded replays and are skipped by
 * {@link KafkaFloorOffsetMarker#decide(BlockStoreInterface, int, long)}.</p>
 *
 * <p>Observations are an in-memory bounded cache, not consensus state. A
 * restarted node or a floor whose chainlength was never observed resolves to
 * {@link KafkaFloorOffsetMarker.OffsetBindings#UNBOUND}, so the marker stays
 * unbound and ingest retains the deterministic chainlength replay guard
 * instead of guessing an offset.</p>
 *
 * <p>The Spring bean installs itself as the process-wide resolver used by the
 * default {@link SnapfloorCoreJournal} constructor. Tests can inject a fake
 * resolver directly or call {@link #installShared(KafkaFloorOffsetTracker)}
 * / {@link #clearShared()} around a case.</p>
 */
@Component
public class KafkaFloorOffsetTracker implements KafkaFloorOffsetMarker.OffsetResolver {

    /** Bound on retained per-partition chainlength->offset observations. */
    public static final int MAX_OBSERVED_PER_PARTITION = 4096;
    /** Bound on tracked partitions (matches the marker map bound). */
    public static final int MAX_PARTITIONS = KafkaFloorOffsetMarker.MAX_PARTITIONS;

    private final Map<Integer, TreeMap<Long, Long>> observations = new TreeMap<>();

    private static volatile KafkaFloorOffsetTracker shared;

    /**
     * Reports that a record at {@code (partition, offset)} carried a block of
     * reward {@code chainlength}. Unknown chainlength ({@code < 0}) or an
     * unbound position is ignored.
     */
    public synchronized void record(int partition, long offset, long chainlength) {
        if (partition < 0 || offset < 0L || chainlength < 0L) {
            return;
        }
        if (!observations.containsKey(partition) && observations.size() >= MAX_PARTITIONS) {
            // Keep the cache bounded; an untracked partition falls back to the
            // chainlength replay guard rather than evicting a tracked one.
            return;
        }
        TreeMap<Long, Long> byChainlength =
                observations.computeIfAbsent(partition, p -> new TreeMap<>());
        Long previous = byChainlength.get(chainlength);
        if (previous == null || offset > previous) {
            byChainlength.put(chainlength, offset);
        }
        while (byChainlength.size() > MAX_OBSERVED_PER_PARTITION) {
            byChainlength.pollFirstEntry();
        }
    }

    /** Per-partition offsets corresponding to a floor at {@code floorChainlength}. */
    public synchronized KafkaFloorOffsetMarker.OffsetBindings resolveForChainlength(
            long floorChainlength) {
        if (floorChainlength < 0L) {
            return KafkaFloorOffsetMarker.OffsetBindings.UNBOUND;
        }
        TreeMap<Integer, Long> resolved = new TreeMap<>();
        for (Map.Entry<Integer, TreeMap<Long, Long>> e : observations.entrySet()) {
            Map.Entry<Long, Long> floorEntry = e.getValue().floorEntry(floorChainlength);
            if (floorEntry != null) {
                resolved.put(e.getKey(), floorEntry.getValue());
            }
        }
        if (resolved.isEmpty()) {
            return KafkaFloorOffsetMarker.OffsetBindings.UNBOUND;
        }
        return new KafkaFloorOffsetMarker.OffsetBindings(resolved);
    }

    @Override
    public KafkaFloorOffsetMarker.OffsetBindings resolve(SnapshotFloor floor)
            throws BlockStoreException {
        if (floor == null) {
            return KafkaFloorOffsetMarker.OffsetBindings.UNBOUND;
        }
        return resolveForChainlength(floor.checkpointChainlength);
    }

    /** Snapshot of tracked observations (diagnostics/tests). */
    public synchronized Map<Integer, Map<Long, Long>> observations() {
        TreeMap<Integer, Map<Long, Long>> copy = new TreeMap<>();
        for (Map.Entry<Integer, TreeMap<Long, Long>> e : observations.entrySet()) {
            copy.put(e.getKey(), Collections.unmodifiableMap(new TreeMap<>(e.getValue())));
        }
        return Collections.unmodifiableMap(copy);
    }

    /** Clears all observations (tests/restart simulation). */
    public synchronized void reset() {
        observations.clear();
    }

    @PostConstruct
    public void installShared() {
        shared = this;
    }

    @PreDestroy
    public void uninstallShared() {
        if (shared == this) {
            shared = null;
        }
    }

    /** Installs {@code tracker} as the node-wide resolver (tests/Spring lifecycle). */
    public static void installShared(KafkaFloorOffsetTracker tracker) {
        shared = tracker;
    }

    public static void clearShared() {
        shared = null;
    }

    /** The installed node resolver, or the explicit unbound fallback when absent. */
    public static KafkaFloorOffsetMarker.OffsetResolver sharedResolver() {
        KafkaFloorOffsetTracker current = shared;
        if (current != null) {
            return current;
        }
        return floor -> KafkaFloorOffsetMarker.OffsetBindings.UNBOUND;
    }
}
