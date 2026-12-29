package net.bigtai.kafka;

import net.bigtai.core.Sha256Hash;
import net.bigtai.server.service.BlockService;

import org.apache.kafka.streams.kstream.KStream;
import org.apache.kafka.streams.processor.api.Processor;
import org.apache.kafka.streams.processor.api.ProcessorContext;
import org.apache.kafka.streams.processor.api.Record;
import org.apache.kafka.streams.processor.api.RecordMetadata;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Iterator;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;

/**
 * Consumes blocks from Kafka with an out-of-order retry buffer.
 *
 * <p>
 * Blocks can arrive before their predecessors (Kafka and gossip race, or a
 * peer publishes a child first). The first ingest attempt of such a block
 * fails with MissingPredecessor — silently dropping it (and committing the
 * offset) permanently lost it for this node while peers stored it, diverging
 * confirmed lengths. Failed attempts are re-queued and replayed every few
 * seconds until they store or expire.
 */
@Service
public class BlockStreamHandler extends AbstractStreamHandler {

    private static final Logger log = LoggerFactory.getLogger(BlockStreamHandler.class);

    /** Max buffered out-of-order blocks. Oldest entries are dropped beyond this. */
    private static final int RETRY_CAPACITY = 5_000;
    /** Max total bytes buffered in the retry queue (oldest entries dropped beyond this). */
    static final long RETRY_MAX_BYTES =
            Long.getLong("kafka.blockRetryMaxBytes", 256L * 1024L * 1024L);
    private final long retryMaxBytes;
    /** Give up on a block after this many failed attempts. */
    private static final int MAX_ATTEMPTS = 30;

    @Autowired
    BlockService blockService;

    /**
     * Node-local observer of consumed Kafka positions used to bind the
     * partition/offset corresponding to a completed floor (R9). Optional so
     * hermetic unit tests can run without a tracker; when absent the marker
     * stays unbound and ingest falls back to the chainlength replay guard.
     */
    @Autowired(required = false)
    net.bigtai.store.KafkaFloorOffsetTracker floorOffsetTracker;

    /** Node-local store used by the startup floor-offset bootstrap (optional in tests). */
    @Autowired(required = false)
    net.bigtai.server.service.StoreService storeService;

    /**
     * Optional Spring-provided admin seam. When absent, the bootstrap only
     * creates an {@code AdminClient} in explicitly enabled config modes; the
     * default ({@code DISABLED}) creates no client and leaves offsets alone.
     */
    @Autowired(required = false)
    KafkaFloorOffsetBootstrap.OffsetAdmin floorOffsetBootstrapAdmin;

    private volatile KafkaFloorOffsetBootstrap.Policy bootstrapPolicy =
            KafkaFloorOffsetBootstrap.Policy.RESET_TO_FLOOR;

    // Test seams for the startup bootstrap (no real broker required).
    net.bigtai.store.BlockStoreInterface bootstrapStore;
    KafkaFloorOffsetBootstrap.OffsetAdmin bootstrapAdmin;
    KafkaFloorOffsetBootstrap.OffsetAdminFactory bootstrapAdminFactory;
    KafkaFloorOffsetBootstrap.PositionSeeker bootstrapSeeker;
    /** Test seam: derive a block's reward chainlength without real serialization. */
    java.util.function.ToLongFunction<byte[]> chainlengthObserverParser;

    /** Test seam: inject bootstrap fakes/policy directly. */
    void setBootstrapSeams(net.bigtai.store.BlockStoreInterface store,
            KafkaFloorOffsetBootstrap.OffsetAdmin admin,
            KafkaFloorOffsetBootstrap.PositionSeeker seeker,
            KafkaFloorOffsetBootstrap.Policy policy) {
        this.bootstrapStore = store;
        this.bootstrapAdmin = admin;
        this.bootstrapSeeker = seeker;
        this.bootstrapPolicy = policy == null
                ? KafkaFloorOffsetBootstrap.Policy.RESET_TO_FLOOR : policy;
    }

    /** Test seam: inject an admin factory (records client creation/close). */
    void setBootstrapAdminFactory(KafkaFloorOffsetBootstrap.OffsetAdminFactory factory) {
        this.bootstrapAdminFactory = factory;
    }

    private final ConcurrentLinkedQueue<RetryEntry> retryQueue = new ConcurrentLinkedQueue<>();
    private final java.util.concurrent.atomic.AtomicLong retryBytes =
            new java.util.concurrent.atomic.AtomicLong();
    private volatile boolean replayThreadStarted;

    public BlockStreamHandler() {
        this(RETRY_MAX_BYTES);
    }

    /** Test seam: a smaller byte budget keeps the bound check cheap to exercise. */
    BlockStreamHandler(long retryMaxBytes) {
        this.retryMaxBytes = retryMaxBytes;
    }

    /** Package-private view of a buffered record's preserved Kafka position. */
    record RetryPosition(String keyHex, int partition, long offset) {
    }

    /** Positions currently buffered (tests/diagnostics). */
    java.util.List<RetryPosition> retryPositions() {
        java.util.List<RetryPosition> out = new java.util.ArrayList<>();
        for (RetryEntry e : retryQueue) {
            out.add(new RetryPosition(e.keyHex, e.partition, e.offset));
        }
        return out;
    }

    /** Test seam: install the floor-offset tracker without Spring. */
    void setFloorOffsetTracker(net.bigtai.store.KafkaFloorOffsetTracker tracker) {
        this.floorOffsetTracker = tracker;
    }

    /** Buffered failed ingest with its attempt counter. */
    private static final class RetryEntry {
        final String keyHex;
        final byte[] key;
        final byte[] bytes;
        final int partition;
        final long offset;
        int attempts;

        RetryEntry(String keyHex, byte[] key, byte[] bytes, int partition, long offset) {
            this.keyHex = keyHex;
            this.key = key;
            this.bytes = bytes;
            this.partition = partition;
            this.offset = offset;
        }
    }

    @Override
    protected String topic() {
        return kafkaConfiguration.getBlockTopic();
    }

    /**
     * R9 startup Kafka offset bootstrap: before the block consumer group starts,
     * align its committed offsets with the persisted floor marker so a new or
     * lagging group cannot replay pre-floor records into a pruned store.
     */
    @Override
    protected boolean beforeStreamStart(java.util.Properties props, String bootstrapServers,
            String applicationId) {
        return bootstrapFloorOffsets(bootstrapServers, applicationId);
    }

    boolean bootstrapFloorOffsets(String bootstrapServers, String applicationId) {
        net.bigtai.store.BlockStoreInterface store = bootstrapStore;
        boolean ownedStore = false;
        AutoCloseable ownedAdmin = null;
        try {
            if (store == null) {
                if (storeService == null) {
                    return true;
                }
                store = storeService.getStore();
                ownedStore = true;
            }
            boolean explicitSeams = bootstrapAdmin != null || bootstrapSeeker != null;
            KafkaConfiguration.FloorOffsetBootstrapMode mode =
                    kafkaConfiguration == null ? KafkaConfiguration.FloorOffsetBootstrapMode.DISABLED
                            : kafkaConfiguration.getFloorOffsetBootstrapMode();
            boolean dryRun = false;
            KafkaFloorOffsetBootstrap.Policy policy = bootstrapPolicy;
            if (!explicitSeams) {
                if (mode == KafkaConfiguration.FloorOffsetBootstrapMode.DISABLED) {
                    // Default when no bootstrap admin/client is configured: no
                    // AdminClient is created and auto.offset.reset=earliest
                    // plus the deterministic replay guards stay in effect.
                    log.debug("{}: Kafka floor offset bootstrap disabled by default (mode=DISABLED)",
                            getClass().getSimpleName());
                    return true;
                }
                dryRun = mode == KafkaConfiguration.FloorOffsetBootstrapMode.DRY_RUN;
                policy = kafkaConfiguration.getFloorOffsetBootstrapPolicy();
                if (policy == null) {
                    policy = KafkaFloorOffsetBootstrap.Policy.RESET_TO_FLOOR;
                }
            }
            KafkaFloorOffsetBootstrap.OffsetAdmin admin = bootstrapAdmin != null
                    ? bootstrapAdmin : floorOffsetBootstrapAdmin;
            if (admin == null && bootstrapAdminFactory != null) {
                admin = bootstrapAdminFactory.create(bootstrapServers, topic());
                if (admin instanceof AutoCloseable closeable) {
                    ownedAdmin = closeable;
                }
            }
            if (admin == null && !explicitSeams) {
                if (bootstrapServers == null || bootstrapServers.isBlank()) {
                    log.debug("{}: Kafka floor offset bootstrap skipped: no bootstrap servers configured",
                            getClass().getSimpleName());
                    return true;
                }
                KafkaFloorOffsetBootstrap.AdminClientOffsetAdmin created =
                        new KafkaFloorOffsetBootstrap.AdminClientOffsetAdmin(
                                bootstrapServers, topic());
                ownedAdmin = created;
                admin = created;
            }
            if (admin == null) {
                return true;
            }
            KafkaFloorOffsetBootstrap.Result result = KafkaFloorOffsetBootstrap.bootstrap(
                    store, topic(), applicationId, admin, bootstrapSeeker, policy, dryRun);
            if (result.refused()) {
                if (!dryRun) {
                    log.error("{}: aborting block-stream start: {}", getClass().getSimpleName(),
                            result.reason());
                    return false;
                }
                log.error("{}: [DRY-RUN] block-stream start would be refused: {}",
                        getClass().getSimpleName(), result.reason());
                return true;
            }
            if (dryRun && result.status()
                    == KafkaFloorOffsetBootstrap.Status.DRY_RUN_WOULD_CHANGE) {
                log.warn("{}: [DRY-RUN] Kafka floor offset bootstrap would apply {} action(s)",
                        getClass().getSimpleName(), result.actions().size());
                return true;
            }
            if (result.changedOffsets()) {
                log.warn("{}: applied {} Kafka floor offset bootstrap action(s)",
                        getClass().getSimpleName(), result.actions().size());
            }
            return true;
        } catch (Exception e) {
            // Broker/admin unavailable: keep auto.offset.reset=earliest and rely
            // on the deterministic chainlength/offset replay guards.
            log.warn("{}: Kafka floor offset bootstrap skipped: {}",
                    getClass().getSimpleName(), e.toString());
            return true;
        } finally {
            if (ownedAdmin != null) {
                try {
                    ownedAdmin.close();
                } catch (Exception ignore) {
                    // best effort
                }
            }
            if (ownedStore && store != null) {
                try {
                    store.close();
                } catch (Exception ignore) {
                    // best effort
                }
            }
        }
    }

    @Override
    protected void process(KStream<String, byte[]> stream) {
        // Use the Processor API (not foreach) so the source record's
        // partition/offset is available to the R9 floor-offset marker check.
        stream.process(() -> new Processor<String, byte[], Void, Void>() {
            private ProcessorContext<Void, Void> context;

            @Override
            public void init(ProcessorContext<Void, Void> context) {
                this.context = context;
            }

            @Override
            public void process(Record<String, byte[]> record) {
                int partition = -1;
                long offset = -1L;
                try {
                    if (context != null) {
                        RecordMetadata metadata = context.recordMetadata().orElse(null);
                        if (metadata != null) {
                            partition = metadata.partition();
                            offset = metadata.offset();
                        }
                    }
                } catch (Exception ignore) {
                    // metadata unavailable: ingest falls back to the replay guard
                }
                handleRecord(record.key(), record.value(), partition, offset);
            }
        });
        startReplayLoop();
    }

    /**
     * Records the consumed record's Kafka position (partition, offset) and
     * block chainlength so a later floor completion can bind the deterministic
     * offset mapping. Never throws; parse failures simply skip the observation
     * and leave the marker unbound.
     */
    private void observePosition(byte[] bytes, int partition, long offset) {
        net.bigtai.store.KafkaFloorOffsetTracker tracker = this.floorOffsetTracker;
        if (tracker == null || partition < 0 || offset < 0L || bytes == null) {
            return;
        }
        try {
            long chainlength;
            java.util.function.ToLongFunction<byte[]> parser = chainlengthObserverParser;
            if (parser != null) {
                chainlength = parser.applyAsLong(bytes);
            } else {
                net.bigtai.core.Block block =
                        networkParameters.getDefaultSerializer().makeBlock(bytes);
                chainlength = block.getLastMiningRewardBlock();
            }
            tracker.record(partition, offset, chainlength);
        } catch (Throwable ignore) {
            // unparseable/unsupported record: leave unbound rather than guess
        }
    }

    void handleRecord(String key, byte[] bytes, int partition, long offset) {
        if (foreignChainRecord(key))
            return;
        if (!recordWithinBound(bytes)) {
            log.warn("Kafka block record dropped: payload out of bounds ({})",
                    bytes == null ? -1 : bytes.length);
            return;
        }
        observePosition(bytes, partition, offset);
        try {
            String payloadKey = recordKey(key);
            if (!blockService.addConnectedFromKafka(payloadKey.getBytes(), bytes, partition, offset)
                    .isPresent()) {
                enqueueRetry(payloadKey, bytes, partition, offset);
            }
        } catch (Throwable e) {
            // PER-RECORD ISOLATION: a DB outage mid-ingest (postgres
            // stop/restart, attackvector §29) must NEVER kill the stream
            // thread. An uncaught exception here terminated the consumer
            // permanently (pre-watchdog) or crash-looped it on the same
            // committed offset (post-watchdog). Route the record to the
            // retry buffer instead — it replays every 10s, so the block is
            // ingested once the DB is back, no thread dies, no offset is
            // lost.
            if (bytes != null) {
                enqueueRetry(recordKey(key), bytes, partition, offset);
            }
            log.warn("Kafka block ingest failed (isolating record, retry buffer): {}", e.toString());
        }
    }

    private void enqueueRetry(String key, byte[] bytes) {
        enqueueRetry(key, bytes, -1, -1L);
    }

    private void enqueueRetry(String key, byte[] bytes, int partition, long offset) {
        // Preserve the source partition/offset through the retry buffer so a
        // replay still binds the same floor mapping (R9).
        observePosition(bytes, partition, offset);
        if (key == null || !recordWithinBound(bytes)) {
            log.warn("retry buffer: refusing out-of-bounds block record ({})",
                    bytes == null ? -1 : bytes.length);
            return;
        }
        if (bytes.length > retryMaxBytes) {
            log.warn("retry buffer: block record {} exceeds byte budget {}", bytes.length,
                    retryMaxBytes);
            return;
        }
        // The producer key is sha256(bytes), not the block hash retryBytesFor() is
        // asked for.
        String hashHex = key;
        try {
            hashHex = networkParameters.getDefaultSerializer().makeBlock(bytes).getHashAsString();
        } catch (Exception e) {
            // unparseable bytes keep the producer key; the replay drops them after
            // MAX_ATTEMPTS
        }
        retryQueue.add(new RetryEntry(hashHex, key.getBytes(), bytes, partition, offset));
        retryBytes.addAndGet(bytes.length);
        while (retryQueue.size() > RETRY_CAPACITY || retryBytes.get() > retryMaxBytes) {
            RetryEntry dropped = retryQueue.poll();
            if (dropped == null) {
                break;
            }
            retryBytes.addAndGet(-dropped.bytes.length);
            log.warn("retry buffer overflow: dropping block {} (oldest, {} bytes)",
                    dropped.keyHex, dropped.bytes.length);
        }
    }

    /** Test/diagnostic accessors for the bounded retry queue. */
    public int retryQueueSize() {
        return retryQueue.size();
    }

    public long retryQueueBytes() {
        return retryBytes.get();
    }

    /** Periodically replays failed ingests; runs until the handler dies. */
    private void startReplayLoop() {
        if (replayThreadStarted) {
            return;
        }
        replayThreadStarted = true;
        Thread t = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(TimeUnit.SECONDS.toMillis(10));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                int attempted = 0;
                Iterator<RetryEntry> it = retryQueue.iterator();
                while (it.hasNext() && attempted < 500) {
                    RetryEntry entry = it.next();
                    attempted++;
                    entry.attempts++;
                    observePosition(entry.bytes, entry.partition, entry.offset);
                    if (blockService.addConnectedFromKafka(entry.key, entry.bytes,
                            entry.partition, entry.offset).isPresent()) {
                        it.remove();
                        retryBytes.addAndGet(-entry.bytes.length);
                    } else if (entry.attempts >= MAX_ATTEMPTS) {
                        // Give up LOUDLY: the block was received but could
                        // never be stored locally. Peers still hold their
                        // copies (broadcast is mesh-wide), so sync can fetch
                        // it later — but silently keeping a dead entry in the
                        // buffer hid permanent ingest failures until now.
                        it.remove();
                        retryBytes.addAndGet(-entry.bytes.length);
                        log.warn("retry buffer: block {} dropped after {} failed attempts",
                                entry.keyHex, entry.attempts);
                    }
                }
                if (!retryQueue.isEmpty()) {
                    log.info("Block retry buffer: {} pending", retryQueue.size());
                }
            }
        }, "block-retry-replay");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Raw bytes of buffered failed ingests whose hash is wanted. Lets
     * {@code SyncBlockService} self-recover blocks this node's own consumer
     * failed to store before declaring them unservable by any peer.
     *
     * @param wanted hex block hashes to look up
     * @return matching key-hex → serialized block bytes (entries stay buffered)
     */
    public java.util.Map<String, byte[]> retryBytesFor(Set<Sha256Hash> wanted) {
        java.util.Map<String, byte[]> out = new java.util.HashMap<>();
        if (wanted == null || wanted.isEmpty()) {
            return out;
        }
        Set<String> hexWanted = new java.util.HashSet<>();
        for (Sha256Hash h : wanted) {
            hexWanted.add(h.toString());
        }
        for (RetryEntry e : retryQueue) {
            if (hexWanted.contains(e.keyHex)) {
                out.put(e.keyHex, e.bytes);
            }
        }
        return out;
    }
}
