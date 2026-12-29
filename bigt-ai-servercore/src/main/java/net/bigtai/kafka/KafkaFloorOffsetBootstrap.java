package net.bigtai.kafka;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.TopicPartitionInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.KafkaFloorOffsetMarker;
import net.bigtai.store.KafkaFloorOffsetMarker.Marker;

/**
 * Startup Kafka consumer-group offset bootstrap aligned to the persisted
 * DB/snapshot floor (R9, §5.3).
 *
 * <p>Kafka is a bounded transport (3-day default retention), not the archive. A
 * node that prunes or snapshot-imports above a floor must not replay records
 * below that floor into a pruned store. {@link KafkaFloorOffsetMarker} records,
 * per partition, the greatest Kafka offset at or below the floor. Before the
 * consumer group starts, this helper reads the validated marker, compares each
 * partition's committed consumer-group offset with the floor target
 * ({@code floorOffset + 1}, the next record to consume) and:</p>
 * <ul>
 *   <li>initializes a brand-new group (no committed offset) at the floor target
 *       instead of {@code auto.offset.reset=earliest};</li>
 *   <li>advances an existing group's committed offset that is below the floor
 *       target to the floor target and logs a prominent reset;</li>
 *   <li>refuses startup (returns {@link Status#REFUSED}) when policy forbids
 *       resetting, or when an offset below the floor target cannot be reset;</li>
 *   <li>leaves the existing {@code auto.offset.reset=earliest} behavior and
 *       chainlength replay guard in place when no validated floor mapping is
 *       available (missing floor, unbound marker, or an admin error); the
 *       deterministic {@link KafkaFloorReplayGuard} and
 *       {@link KafkaFloorOffsetMarker#decide} still suppress pre-floor records,
 *       so the fallback is safe rather than silently replaying into pruned
 *       state.</li>
 * </ul>
 *
 * <p>The helper is deliberately free of static Kafka client construction: the
 * {@link OffsetAdmin} and {@link PositionSeeker} seams can be faked, so the
 * reset/refusal/log behavior is unit-testable without a broker. Consumer
 * positions that are actually assigned can be seeked through the optional
 * {@link PositionSeeker}; in the Kafka Streams handler the durable group
 * offset rewrite through {@link OffsetAdmin} is authoritative.</p>
 */
public final class KafkaFloorOffsetBootstrap {

    private static final Logger log = LoggerFactory.getLogger(KafkaFloorOffsetBootstrap.class);

    public static final String RESET_LOG_PREFIX = "KAFKA FLOOR OFFSET RESET";
    public static final String REFUSAL_LOG_PREFIX = "KAFKA FLOOR OFFSET REFUSAL";

    private KafkaFloorOffsetBootstrap() {
    }

    /** Startup policy when a committed offset is below the floor mapping. */
    public enum Policy {
        /** Advance the committed offset to the floor target (default). */
        RESET_TO_FLOOR,
        /** Refuse to start when any consumed partition's committed offset is below the floor target. */
        REFUSE_IF_BELOW_FLOOR,
        /** Do not touch consumer offsets; rely on the chainlength/offset ingest guards. */
        UNBOUND_FALLBACK
    }

    public enum Status {
        /** No authoritative floor/marker mapping is available; client defaults apply. */
        NO_FLOOR_MAPPING,
        /** Policy UNBOUND_FALLBACK: no offset changes. */
        FALLBACK_UNCHANGED,
        /** Mapping validated and all offsets already at/above the floor target. */
        NO_CHANGE,
        /** At least one group offset was initialized or advanced to the floor target. */
        RESET,
        /** Startup must be refused (policy or reset failure). */
        REFUSED,
        /** Dry-run: at least one offset would be initialized/reset (no writes). */
        DRY_RUN_WOULD_CHANGE,
        /** Admin plumbing failed; startup continues with replay-guard fallback. */
        ADMIN_ERROR
    }

    public enum ActionKind {
        ALREADY_AT_OR_ABOVE_FLOOR,
        INITIALIZED_NEW_GROUP_AT_FLOOR,
        RESET_COMMITTED_BELOW_FLOOR,
        REFUSED_BELOW_FLOOR,
        RESET_FAILED,
        MISSING_PARTITION_BINDING,
        WOULD_RESET_TO_FLOOR,
        WOULD_REFUSE_BELOW_FLOOR
    }

    /** One partition's bootstrap decision/outcome. */
    public record PartitionAction(int partition, int mappingPartition, Long committedOffset,
            Long floorOffset, Long targetOffset, ActionKind action) {
    }

    /** Bootstrap result with actions and the prominent log messages emitted. */
    public record Result(Status status, String reason,
            List<PartitionAction> actions, List<String> messages) {
        public Result {
            actions = actions == null ? List.of() : List.copyOf(actions);
            messages = messages == null ? List.of() : List.copyOf(messages);
        }

        public boolean refused() {
            return status == Status.REFUSED;
        }

        public boolean changedOffsets() {
            return status == Status.RESET;
        }
    }

    /** Admin seam: topic partitions, committed group offsets and offset rewrites. */
    public interface OffsetAdmin {
        /** Topic partitions currently present on the broker. */
        Set<Integer> partitions(String topic) throws Exception;

        /** Committed offsets for {@code groupId} (missing entries = uncommitted). */
        Map<Integer, Long> committedOffsets(String groupId, String topic,
                Set<Integer> partitions) throws Exception;

        /** Overwrites the committed offset for one partition (next offset to consume). */
        void setCommittedOffset(String groupId, String topic, int partition, long nextOffset)
                throws Exception;
    }

    /** Optional seam for seeking an already-assigned consumer position. */
    public interface PositionSeeker {
        void seek(int partition, long nextOffset) throws Exception;
    }

    /** Factory seam so callers/tests can supply a fake admin. */
    @FunctionalInterface
    public interface OffsetAdminFactory {
        OffsetAdmin create(String bootstrapServers, String topic);
    }

    /**
     * Runs the startup bootstrap against an already validated marker read from
     * {@code store}. Never throws; admin failures are reported as
     * {@link Status#ADMIN_ERROR} so a broker hiccup does not wedge boot (the
     * ingest guards still suppress pre-floor replay).
     */
    public static Result bootstrap(BlockStoreInterface store, String topic, String groupId,
            OffsetAdmin admin, PositionSeeker seeker, Policy policy) {
        return bootstrap(store, topic, groupId, admin, seeker, policy, false);
    }

    /**
     * As {@link #bootstrap(BlockStoreInterface, String, String, OffsetAdmin,
     * PositionSeeker, Policy)} but with an explicit dry-run mode: committed
     * offsets are read and the would-be resets/refusals are logged, while no
     * consumer-group offset is written and no seeker is invoked.
     */
    public static Result bootstrap(BlockStoreInterface store, String topic, String groupId,
            OffsetAdmin admin, PositionSeeker seeker, Policy policy, boolean dryRun) {
        if (store == null || topic == null || topic.isBlank() || admin == null) {
            return new Result(Status.NO_FLOOR_MAPPING,
                    "missing store/topic/admin for Kafka floor offset bootstrap",
                    List.of(), List.of());
        }
        Policy effectivePolicy = policy == null ? Policy.RESET_TO_FLOOR : policy;
        Marker marker;
        try {
            marker = KafkaFloorOffsetMarker.loadValidated(store).orElse(null);
        } catch (Exception e) {
            log.warn("Kafka floor offset bootstrap could not read floor marker: {}", e.toString());
            return new Result(Status.NO_FLOOR_MAPPING,
                    "floor marker unreadable: " + e, List.of(), List.of());
        }
        if (marker == null || !marker.isBound()) {
            log.warn("Kafka floor offset bootstrap: no validated floor offset mapping for topic {} "
                    + "group {}; keeping auto.offset.reset=earliest with chainlength replay guard",
                    topic, groupId);
            return new Result(Status.NO_FLOOR_MAPPING,
                    "no validated floor offset mapping",
                    List.of(), List.of());
        }
        if (effectivePolicy == Policy.UNBOUND_FALLBACK) {
            log.info("Kafka floor offset bootstrap: policy UNBOUND_FALLBACK, leaving offsets for "
                    + "topic {} group {} unchanged", topic, groupId);
            return new Result(Status.FALLBACK_UNCHANGED, "policy " + effectivePolicy,
                    List.of(), List.of());
        }

        List<String> messages = new ArrayList<>();
        List<PartitionAction> actions = new ArrayList<>();
        Set<Integer> topicPartitions = new TreeSet<>();
        boolean describedOk = false;
        try {
            Set<Integer> described = admin.partitions(topic);
            if (described != null) {
                for (Integer p : described) {
                    if (p != null && p >= 0) {
                        topicPartitions.add(p);
                    }
                }
            }
            describedOk = true;
        } catch (Exception e) {
            // Cannot enumerate topic partitions: fall back to marker partitions only.
            log.debug("Kafka floor offset bootstrap describe failed for {}: {}", topic, e.toString());
        }
        if (!describedOk) {
            topicPartitions.addAll(marker.partitionOffsets().keySet());
        }

        Map<Integer, Long> committed;
        try {
            committed = admin.committedOffsets(groupId, topic, topicPartitions);
        } catch (Exception e) {
            String msg = "Kafka floor offset bootstrap admin error listing committed offsets for "
                    + topic + "/" + groupId + ": " + e
                    + "; continuing with replay-guard fallback";
            log.warn(msg);
            messages.add(msg);
            return new Result(Status.ADMIN_ERROR, e.toString(), List.of(), messages);
        }
        if (committed == null) {
            committed = Map.of();
        }

        boolean anyReset = false;
        boolean anyDryRunChange = false;
        boolean anyRefused = false;
        String refusalReason = null;
        for (Integer partition : topicPartitions) {
            Long floorOffset = marker.partitionOffsets().get(partition);
            Long committedOffset = committed.get(partition);
            if (floorOffset == null) {
                // Topic partition with no recorded floor offset: leave the
                // committed offset alone; chainlength guard suppresses replays.
                actions.add(new PartitionAction(partition, partition, committedOffset, null, null,
                        ActionKind.MISSING_PARTITION_BINDING));
                String msg = "Kafka floor offset bootstrap: partition " + partition
                        + " has no floor offset mapping (topic " + topic + "); "
                        + "leaving committed offset " + committedOffset + " for replay guard";
                log.warn(msg);
                messages.add(msg);
                continue;
            }
            long target = floorOffset == Long.MAX_VALUE ? Long.MAX_VALUE : floorOffset + 1L;
            if (committedOffset != null && committedOffset >= target) {
                actions.add(new PartitionAction(partition, partition, committedOffset,
                        floorOffset, target, ActionKind.ALREADY_AT_OR_ABOVE_FLOOR));
                continue;
            }
            boolean newGroup = committedOffset == null;
            if (dryRun) {
                boolean wouldRefuse = effectivePolicy == Policy.REFUSE_IF_BELOW_FLOOR
                        && !newGroup;
                ActionKind kind = wouldRefuse
                        ? ActionKind.WOULD_REFUSE_BELOW_FLOOR
                        : ActionKind.WOULD_RESET_TO_FLOOR;
                actions.add(new PartitionAction(partition, partition, committedOffset,
                        floorOffset, target, kind));
                anyDryRunChange = true;
                String prefix = wouldRefuse ? REFUSAL_LOG_PREFIX : RESET_LOG_PREFIX;
                String msg = prefix + " [DRY-RUN]: partition " + partition + " "
                        + (newGroup ? "new group would initialize at " : "committed offset "
                                + committedOffset + " is below floor target, would reset to ")
                        + target + " (floorOffset=" + floorOffset + ", group=" + groupId
                        + ", topic=" + topic + ")";
                log.warn(msg);
                messages.add(msg);
                continue;
            }
            if (effectivePolicy == Policy.REFUSE_IF_BELOW_FLOOR && !newGroup) {
                actions.add(new PartitionAction(partition, partition, committedOffset,
                        floorOffset, target, ActionKind.REFUSED_BELOW_FLOOR));
                String msg = REFUSAL_LOG_PREFIX + ": partition " + partition + " committed offset "
                        + committedOffset + " is below floor target " + target
                        + " (floorOffset=" + floorOffset + ", group=" + groupId
                        + ", topic=" + topic + "); refusing startup (full/snapshot sync required)";
                log.error(msg);
                messages.add(msg);
                anyRefused = true;
                refusalReason = msg;
                continue;
            }
            try {
                admin.setCommittedOffset(groupId, topic, partition, target);
                if (seeker != null) {
                    seeker.seek(partition, target);
                }
                anyReset = true;
                ActionKind kind = newGroup ? ActionKind.INITIALIZED_NEW_GROUP_AT_FLOOR
                        : ActionKind.RESET_COMMITTED_BELOW_FLOOR;
                actions.add(new PartitionAction(partition, partition, committedOffset,
                        floorOffset, target, kind));
                String msg = RESET_LOG_PREFIX + ": partition " + partition + " "
                        + (newGroup ? "new group initialized" : "committed offset " + committedOffset
                                + " was below floor target")
                        + " -> " + target + " (floorOffset=" + floorOffset + ", group=" + groupId
                        + ", topic=" + topic + ")";
                log.warn(msg);
                messages.add(msg);
            } catch (Exception e) {
                anyRefused = true;
                actions.add(new PartitionAction(partition, partition, committedOffset,
                        floorOffset, target, ActionKind.RESET_FAILED));
                String msg = REFUSAL_LOG_PREFIX + ": partition " + partition
                        + " committed offset " + committedOffset + " is below floor target "
                        + target + " and reset failed: " + e
                        + "; refusing startup (full/snapshot sync required)";
                log.error(msg);
                messages.add(msg);
                if (refusalReason == null) {
                    refusalReason = msg;
                }
            }
        }
        if (anyRefused) {
            return new Result(Status.REFUSED, refusalReason, actions, messages);
        }
        if (anyReset) {
            return new Result(Status.RESET, "floor offsets applied", actions, messages);
        }
        if (anyDryRunChange) {
            return new Result(Status.DRY_RUN_WOULD_CHANGE,
                    "dry-run: offsets would be aligned to the floor", actions, messages);
        }
        return new Result(Status.NO_CHANGE, "all committed offsets at/above floor", actions,
                messages);
    }

    /**
     * Production {@link OffsetAdmin} backed by {@code AdminClient}. The client is
     * created lazily and closed by {@link #close()}.
     */
    public static final class AdminClientOffsetAdmin implements OffsetAdmin, AutoCloseable {
        private final AdminClient admin;
        private final String topic;

        public AdminClientOffsetAdmin(String bootstrapServers, String topic) {
            if (bootstrapServers == null || bootstrapServers.isBlank()) {
                throw new IllegalArgumentException("bootstrapServers is required");
            }
            if (topic == null || topic.isBlank()) {
                throw new IllegalArgumentException("topic is required");
            }
            java.util.Properties cfg = new java.util.Properties();
            cfg.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
            cfg.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000);
            cfg.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 5000);
            this.admin = AdminClient.create(cfg);
            this.topic = topic;
        }

        @Override
        public Set<Integer> partitions(String topicName) throws Exception {
            TopicDescription desc = admin.describeTopics(List.of(topicName))
                    .allTopicNames().get().get(topicName);
            if (desc == null) {
                return Set.of();
            }
            Set<Integer> out = new TreeSet<>();
            for (TopicPartitionInfo info : desc.partitions()) {
                out.add(info.partition());
            }
            return out;
        }

        @Override
        public Map<Integer, Long> committedOffsets(String groupId, String topicName,
                Set<Integer> partitions) throws Exception {
            Map<TopicPartition, OffsetAndMetadata> offsets = admin.listConsumerGroupOffsets(groupId)
                    .partitionsToOffsetAndMetadata().get();
            Map<Integer, Long> out = new TreeMap<>();
            if (offsets == null) {
                return out;
            }
            for (Map.Entry<TopicPartition, OffsetAndMetadata> e : offsets.entrySet()) {
                if (e.getKey().topic().equals(topicName) && e.getValue() != null
                        && e.getValue().offset() >= 0L) {
                    out.put(e.getKey().partition(), e.getValue().offset());
                }
            }
            return out;
        }

        @Override
        public void setCommittedOffset(String groupId, String topicName, int partition,
                long nextOffset) throws Exception {
            Map<TopicPartition, OffsetAndMetadata> update = Collections.singletonMap(
                    new TopicPartition(topicName, partition), new OffsetAndMetadata(nextOffset));
            admin.alterConsumerGroupOffsets(groupId, update).all().get();
        }

        @Override
        public void close() {
            admin.close(java.time.Duration.ofSeconds(5));
        }
    }
}
