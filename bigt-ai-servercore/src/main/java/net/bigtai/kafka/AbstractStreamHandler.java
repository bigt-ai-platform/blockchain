package net.bigtai.kafka;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.ConsumerGroupDescription;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.streams.KafkaStreams;
import org.apache.kafka.streams.StreamsBuilder;
import org.apache.kafka.streams.StreamsConfig;
import org.apache.kafka.streams.errors.StreamsUncaughtExceptionHandler;
import org.apache.kafka.streams.kstream.KStream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import jakarta.annotation.PreDestroy;
import net.bigtai.p2p.DnsDiscoveryResolver;

public abstract class AbstractStreamHandler {

    @Autowired
    protected KafkaConfiguration kafkaConfiguration;

    @Autowired
    protected net.bigtai.params.NetworkParameters networkParameters;

    @Autowired
    protected KafkaSeedDiscovery seedDiscovery;

    @Autowired
    protected net.bigtai.server.config.ServerConfiguration serverConfiguration;

    @Autowired
    protected net.bigtai.server.config.ScheduleConfiguration scheduleConfiguration;

    protected KafkaStreams streams;
    private static final Logger log = LoggerFactory.getLogger(AbstractStreamHandler.class);

    private volatile boolean started;
    private final java.util.concurrent.atomic.AtomicBoolean startScheduled =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    /**
     * When the application-id collision check first saw a non-empty consumer
     * group (0 = currently empty). A member left over from this node's own
     * previous session leaves within the consumer session timeout; only a
     * genuinely shared app id keeps the group occupied longer, so the hard
     * collision error is reported only after {@link #COLLISION_GRACE_MS}.
     */
    private volatile long collisionFirstSeenMs;
    private static final long COLLISION_GRACE_MS = 120_000L;

    /**
     * Self-scheduling bootstrap: starts the retrying starter thread once the
     * context is fully up, gated by {@code server.runKafkaStream} and held off
     * while the one-time init sync runs. Deliberately independent of the shared
     * @Scheduled infrastructure, whose one-shot starter died with early-boot
     * failures and left nodes without consumers.
     *
     * <p>Triggered on {@code ApplicationReadyEvent} rather than
     * {@code @PostConstruct} so that {@code AbstractScheduleInitService}'s own
     * {@code @PostConstruct} (which opens the init-sync window) has ALWAYS run
     * before the first start attempt; a @PostConstruct here races it and the
     * consumer could start during the window.
     *
     * <p>The loop only ever CREATES a client when none exists or the previous
     * one reached a terminal state. A live client in CREATED/REBALANCING/
     * RUNNING heals itself — Kafka Streams re-joins its group autonomously.
     * Recreating a live client orphans the old one (close() does not reap a
     * member stuck in rebalance), and each orphan keeps churning the SAME
     * consumer group: observed as a permanent rebalance storm (~150 leaked
     * threads per handler per node) whose starving groups never delivered
     * attestations — hence zero finality — at ~100% CPU.
     */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    public void startWhenReady() {
        if (!serverConfiguration.getRunKafkaStream()) {
            return;
        }
        if (!startScheduled.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(() -> {
            int attempt = 0;
            while (attempt < 120 && !started) {
                // Hold off — WITHOUT spending the attempt budget — while the
                // one-time init sync runs. A consumer ingesting blocks into
                // chainblockqueue concurrently makes requestMissingReferenced
                // treat the not-yet-stored references as present and fetch
                // nothing, so every connect pass defers (socialeu2 cold start).
                if (initSyncInProgress()) {
                    try {
                        Thread.sleep(15000);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    continue;
                }
                attempt++;
                try {
                    if (streams == null || isTerminal(streams.state())) {
                        runStream();
                    }
                    // Wait on THIS client; a slow/REBALANCING client must be
                    // waited out, not replaced next round.
                    if (awaitRunning(600_000)) {
                        started = true;
                        return;
                    }
                } catch (Exception e) {
                    log.warn("stream start attempt {} failed: {}", attempt, e.getMessage());
                }
                try {
                    Thread.sleep(15000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }, "stream-starter-" + getClass().getSimpleName());
        t.setDaemon(true);
        t.start();
        // Post-ready watchdog: startWhenReady RETURNS once the client first
        // reaches RUNNING, so a consumer that dies LATER (e.g. a DB outage
        // mid-record throws out of the processor and kills the stream thread —
        // attackvector §29) is never restarted. This daemon loops for the life
        // of the bean and resurrects any terminal/dead client via the same
        // idempotent ensureStarted() path the scheduler uses.
        Thread w = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted()) {
                try {
                    Thread.sleep(15000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                try {
                    if (!isRunning()) {
                        if (initSyncInProgress()) {
                            // Init sync still running: do NOT (re)start consumers
                            // now; the watchdog's next tick starts them once the
                            // init-sync window closes.
                            continue;
                        }
                        log.warn("{} consumer not RUNNING (state={}) — restarting",
                                getClass().getSimpleName(), streams == null ? "null" : streams.state());
                        ensureStarted();
                    }
                } catch (Exception e) {
                    log.warn("{} watchdog restart failed: {}", getClass().getSimpleName(), e.getMessage());
                }
            }
        }, "stream-watchdog-" + getClass().getSimpleName());
        w.setDaemon(true);
        w.start();
    }

    private static boolean isTerminal(KafkaStreams.State s) {
        return s == KafkaStreams.State.ERROR || s == KafkaStreams.State.NOT_RUNNING
                || s == KafkaStreams.State.PENDING_SHUTDOWN;
    }

    /** Bounded wait for the current client to reach RUNNING; false on fatal states or timeout. */
    private boolean awaitRunning(long timeoutMs) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            KafkaStreams s = streams;
            if (s == null) return false;
            KafkaStreams.State st = s.state();
            if (st == KafkaStreams.State.RUNNING) return true;
            if (isTerminal(st)) return false;
            Thread.sleep(1000);
        }
        return false;
    }

    /**
     * Idempotent kick for external schedulers: starts a client ONLY when none
     * is alive. Schedulers calling {@link #runStream()} directly recreated a
     * healthy client every tick and caused the orphan/rebalance storm above.
     */
    public synchronized void ensureStarted() {
        if (initSyncInProgress()) {
            log.debug("{} stream start held off: init sync in progress", getClass().getSimpleName());
            return;
        }
        if (streams == null || isTerminal(streams.state())) {
            runStream();
        }
    }

    /**
     * True while the node's one-time init sync is running. Consumers must not
     * run then: they ingest blocks into {@code chainblockqueue} concurrently
     * with {@code requestMissingReferenced}, whose {@code queuedLocal} snapshot
     * then counts the freshly-queued (but not yet stored) referenced blocks as
     * present, so the walk materializes nothing and every connect pass defers —
     * the cold-start wedge. The hermetic init-sync test starts no Kafka consumer
     * and therefore never reproduced it.
     *
     * <p>Uses {@code ScheduleConfiguration#isInitSyncRunning()}, not
     * {@code isInitSync()}: the latter is a config flag left {@code true} on
     * modules with no init service, and gating on it would permanently disable
     * their consumers.
     */
    protected boolean initSyncInProgress() {
        return scheduleConfiguration != null && scheduleConfiguration.isInitSyncRunning();
    }

    protected abstract String topic();

    protected abstract void process(KStream<String, byte[]> stream);

    /**
     * Pre-start hook invoked after the Streams configuration is assembled and
     * before the client is created. Returning {@code false} aborts this start
     * attempt (the starter/watchdog retries later). Default: allow start.
     *
     * <p>{@code auto.offset.reset=earliest} stays configured: when no validated
     * floor mapping is available the deterministic chainlength/offset replay
     * guards suppress pre-floor records instead of the consumer failing to
     * start; when a mapping IS available the handler sets the group offsets at
     * or above the floor so {@code earliest} never replays pre-floor history.</p>
     */
    protected boolean beforeStreamStart(Properties props, String bootstrapServers,
            String applicationId) {
        return true;
    }

    /**
     * True when the record's key is stamped with a foreign chain id
     * ("chainId:payload-key", see KafkaMessageProducer.send). Such records are
     * skipped: one shared broker must never leak another chain's blocks/txs/
     * attestations into this node's consensus. Unprefixed keys (legacy
     * producers) are accepted.
     */
    protected boolean foreignChainRecord(String key) {
        // A null/unstamped key carries no chain identity and cannot be routed:
        // drop it. Accepting unprefixed keys let a record from another chain
        // (or a forged producer that omitted the stamp) bypass the isolation
        // check entirely. Without the null guard a null-keyed record also NPEs
        // the stream thread and permanently disables the consumer.
        if (key == null)
            return true;
        int i = key.indexOf(':');
        if (i <= 0)
            return true;
        return !networkParameters.getChainId().equals(key.substring(0, i));
    }

    /**
     * Maximum Kafka record payload accepted from a chain topic. Sized to the
     * largest legal block envelope; nothing on these topics can legitimately
     * exceed it, and an attacker must not be able to hand the consumer a
     * record that OOMs a node before validation.
     */
    protected static final int MAX_KAFKA_RECORD_BYTES =
            net.bigtai.params.NetworkParameters.MAX_REWARD_BLOCK_SIZE;

    protected static boolean recordWithinBound(byte[] bytes) {
        return bytes != null && bytes.length > 0 && bytes.length <= MAX_KAFKA_RECORD_BYTES;
    }

    /** The payload key without the chain-id stamp (null stays null). */
    protected String recordKey(String key) {
        if (key == null)
            return null;
        int i = key.indexOf(':');
        return i > 0 ? key.substring(i + 1) : key;
    }

    /**
     * True when another live node already owns this stream's consumer group.
     *
     * <p>The application id IS the consumer-group id. Two nodes resolving the
     * same id put all of them in one group; with single-partition chain topics
     * Kafka serves the partition to only one member and the rest starve for
     * blocks/attestations — the mesh then diverges and finality stalls, which
     * used to be invisible until heads had already forked. Detect it up front:
     * if the group already has an active member before this instance joins,
     * this is a misconfiguration (shared kafka.consumerIdSuffix / port).
     */
    private boolean applicationIdInUse(String appId, String bootstrap) {
        Properties cfg = new Properties();
        cfg.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        cfg.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000);
        cfg.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 5000);
        try (AdminClient admin = AdminClient.create(cfg)) {
            ConsumerGroupDescription d = admin.describeConsumerGroups(List.of(appId))
                    .describedGroups().get(appId).get();
            if (d.members().isEmpty()) {
                collisionFirstSeenMs = 0;
                return false;
            }
            long now = System.currentTimeMillis();
            if (collisionFirstSeenMs == 0) {
                collisionFirstSeenMs = now;
            }
            List<String> who = new ArrayList<>();
            d.members().forEach(m -> who.add(m.host() + "/" + m.clientId()));
            long heldMs = now - collisionFirstSeenMs;
            // A stale member from this node's own previous session (a restart)
            // leaves the group within the consumer session timeout. Only a truly
            // shared app id (another live node) keeps the group occupied, so the
            // hard error is reported only once the membership outlives the
            // grace window; before then retry quietly instead of spamming.
            if (heldMs > COLLISION_GRACE_MS) {
                log.error("KAFKA APP-ID COLLISION: consumer group '{}' has held {} active member(s) {} for {}s — "
                        + "another node shares this kafka.consumerIdSuffix/port. Every node MUST have a distinct "
                        + "CONSUMERIDSUFFIX (shared suffix = one consumer group = partition starvation, head "
                        + "divergence, zero finality). Starting this {} stream handler anyway; fix the "
                        + "deployment — expect starvation/divergence until then.",
                        appId, d.members().size(), who, heldMs / 1000L, getClass().getSimpleName());
                return false;
            }
            log.info("Kafka stream {} waiting for consumer group '{}' to release {} member(s) {} "
                    + "(previous session leaving); retrying", getClass().getSimpleName(), appId,
                    d.members().size(), who);
            return true;
        } catch (Exception e) {
            // Kafka unreachable, or the group does not exist yet (normal first
            // start): never block boot on the check itself.
            log.debug("app-id collision check skipped for {}: {}", appId, e.getMessage());
        }
        return false;
    }

    public synchronized void runStream() {
        String bs = kafkaConfiguration.getBootstrapServers();
        if (bs == null || bs.isEmpty()) {
            bs = discoverBootstrapServers();
        }
        if (bs == null || bs.isEmpty()) return;
        // Never replace a client that is alive: a live client heals itself, and
        // closing/recreating it on every scheduler tick is the orphan/rebalance
        // storm that starves the consumer group. Defensive against direct
        // runStream() callers that bypass ensureStarted().
        if (streams != null && !isTerminal(streams.state())) {
            log.debug("{} runStream called with a live client (state={}) — ignoring",
                    getClass().getSimpleName(), streams.state());
            return;
        }
        // Close any previous client FIRST: a terminal client can still hold
        // group membership until it is closed, and the collision check below
        // must not mistake this instance's own lingering members for a foreign
        // node (which would refuse every retry and wedge the handler). An
        // unclosed KafkaStreams also keeps its whole thread family (admin,
        // producer, coordinator, stream threads).
        if (streams != null) {
            try {
                streams.close(java.time.Duration.ofSeconds(10));
            } catch (Exception e) {
                log.debug("previous stream client close failed", e);
            }
        }
        // Fail fast on a colliding application id (see getApplicationId): two
        // nodes in ONE consumer group starve on the single-partition chain
        // topics and silently diverge. Refuse to start while another live
        // member owns this group id; the starter thread retries, so a node's
        // own crash-restart stale member clears within the session timeout.
        String applicationId = getApplicationId();
        if (applicationIdInUse(applicationId, bs)) {
            return;
        }
        log.info("Starting Kafka stream handler: {} topic={}", getClass().getSimpleName(), topic());
        Properties props = new Properties();
        props.put(StreamsConfig.APPLICATION_ID_CONFIG, applicationId);
        props.put(StreamsConfig.BOOTSTRAP_SERVERS_CONFIG, bs);
        props.put(StreamsConfig.DEFAULT_KEY_SERDE_CLASS_CONFIG,
                "org.apache.kafka.common.serialization.Serdes$StringSerde");
        props.put(StreamsConfig.DEFAULT_VALUE_SERDE_CLASS_CONFIG,
                "org.apache.kafka.common.serialization.Serdes$ByteArraySerde");
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        // Batch blocks are multi-MB (a full batch.txPerBlock of PQ-signed
        // transactions). The default 1 MB fetch limits silently drop them,
        // so peers never receive the block and the mesh forks permanently.
        props.put(ConsumerConfig.MAX_PARTITION_FETCH_BYTES_CONFIG,
                String.valueOf(KafkaMessageProducer.KAFKA_MAX_MESSAGE_BYTES));
        props.put(ConsumerConfig.FETCH_MAX_BYTES_CONFIG,
                String.valueOf(KafkaMessageProducer.KAFKA_MAX_MESSAGE_BYTES));
        props.put("consumer.max.partition.fetch.bytes",
                String.valueOf(KafkaMessageProducer.KAFKA_MAX_MESSAGE_BYTES));
        props.put("consumer.fetch.max.bytes",
                String.valueOf(KafkaMessageProducer.KAFKA_MAX_MESSAGE_BYTES));
        // WAN robustness: a fetch response may carry tens of MB of multi-MB
        // batch blocks. The consumer default request.timeout.ms (30 s) aborts
        // such a fetch on a high-latency link (observed: a new Asia node
        // HK<->EU got the block partition assigned but never processed a
        // single record — repeated DisconnectException, committed offset
        // frozen, while attestation/transaction topics with small records
        // kept working and a console consumer read the same offsets fine).
        // The client then reconnects and re-requests the SAME offset forever,
        // so the node only ever advances via the far slower requester sync.
        // Raise the client request timeout for every chain stream; the
        // broker-side limits are unchanged.
        props.put(ConsumerConfig.REQUEST_TIMEOUT_MS_CONFIG, "120000");
        props.put("consumer.request.timeout.ms", "120000");
        // A catch-up batch is up to max.poll.records multi-MB, PQ-signed blocks,
        // each verified before the next poll. 1000 of those easily outlives the
        // 5-minute default poll interval, and Kafka Streams kills the thread with
        // a task timeout ("maybeInitTaskTimeoutOrThrow") — after which this node
        // silently consumes nothing on that topic for the rest of its life
        // (observed on ordereu1/orderhk1: block stream dead since the 2026-10-27
        // s1001 outage, group lag climbing, chain surviving on P2P only).
        props.put("consumer.max.poll.interval.ms", "900000");
        props.put("consumer.max.poll.records", "25");

        // R9 floor-aligned consumer-group offset bootstrap runs after the
        // config is built and before any client is created. The default hook
        // is a no-op (auto.offset.reset=earliest + replay guard remain the
        // safe fallback); BlockStreamHandler overrides it to seek/reset the
        // block group to the persisted floor mapping and refuse on mismatch.
        if (!beforeStreamStart(props, bs, applicationId)) {
            log.warn("Kafka stream handler {} start aborted by pre-start hook",
                    getClass().getSimpleName());
            return;
        }

        StreamsBuilder builder = new StreamsBuilder();
        try {
            KStream<String, byte[]> stream = builder.stream(topic());
            process(stream);
        } catch (Exception e) {
            log.error("Failed to build stream topology", e);
            return;
        }

        streams = new KafkaStreams(builder.build(), props);
        // A task timeout or rebalance kills only the consumer thread; the old
        // Thread.UncaughtExceptionHandler just logged it, so the stream stayed
        // dead for the life of the JVM — the node kept serving reads while
        // consuming nothing on that topic (group lag climbing, chain surviving on
        // P2P). Replace the thread for recoverable errors instead.
        streams.setUncaughtExceptionHandler((StreamsUncaughtExceptionHandler) ex -> {
            StreamsUncaughtExceptionHandler.StreamThreadExceptionResponse response = streamFailureResponse(ex);
            if (response == StreamsUncaughtExceptionHandler.StreamThreadExceptionResponse.REPLACE_THREAD) {
                log.warn("Replacing the {} stream thread after a recoverable error: {}",
                        getClass().getSimpleName(), ex.toString());
            } else {
                log.error("Fatal {} stream error — shutting the client down: {}",
                        getClass().getSimpleName(), ex.toString());
            }
            return response;
        });
        streams.start();
        log.info("Kafka stream handler started: {}", getClass().getSimpleName());
    }

    /**
     * Whether a stream-thread failure is recoverable. A task timeout or a
     * rebalance only kills that thread, so replacing it resumes consumption;
     * anything else (deserialization, topology, config) would fail the same way
     * forever and must shut the client down instead.
     */
    static StreamsUncaughtExceptionHandler.StreamThreadExceptionResponse streamFailureResponse(Throwable ex) {
        Throwable cause = ex;
        while (cause != null) {
            if (cause instanceof org.apache.kafka.streams.errors.TaskMigratedException
                    || cause instanceof org.apache.kafka.common.errors.TimeoutException
                    || cause instanceof org.apache.kafka.common.errors.RebalanceInProgressException
                    || cause instanceof org.apache.kafka.common.errors.DisconnectException) {
                return StreamsUncaughtExceptionHandler.StreamThreadExceptionResponse.REPLACE_THREAD;
            }
            cause = cause.getCause();
        }
        return StreamsUncaughtExceptionHandler.StreamThreadExceptionResponse.SHUTDOWN_CLIENT;
    }

    private String discoverBootstrapServers() {
        // Delegates to the shared live registry (config + DNS + gossip adverts).
        String bs = seedDiscovery.bootstrapServers();
        if (bs == null) {
            String[] seeds = networkParameters.getDnsSeeds();
            if (seeds != null && seeds.length > 0 && !dnsWarned) {
                dnsWarned = true;
                log.info("No Kafka brokers discovered yet; DNS seeds will be retried by the discovery service");
            }
        }
        return bs;
    }

    private volatile boolean dnsWarned;

    @PreDestroy
    public void closeStream() {
        if (streams != null) {
            streams.close();
            log.info("Kafka stream handler closed: {}", getClass().getSimpleName());
        }
    }

    private String getApplicationId() {
        String suffix = kafkaConfiguration.getConsumerIdSuffix();
        // Broadcast semantics: EVERY validator must consume EVERY record. A
        // shared suffix across nodes puts them in one consumer group and the
        // partition is served to only ONE member — peers then starve for votes
        // and blocks (observed as permanent head divergence). Always append a
        // per-node identity (API port is unique per node).
        return applicationId(getClass(), suffix, serverConfiguration.getPort());
    }

    /**
     * Kafka Streams application id for one of this node's stream handlers.
     *
     * <p>The id is the consumer-group id: every member that shares it competes
     * for the topic partitions, so TWO NODES MUST NEVER RESOLVE THE SAME ID.
     * A duplicate id silently splits the group — with a single-partition chain
     * topic one member is served and the others starve for votes/blocks, which
     * shows up only later as permanent head divergence and zero finality (the
     * deployed L0 pair wedged exactly this way when both ran on the same API
     * port with the same default CONSUMERIDSUFFIX).
     *
     * <p>Uniqueness therefore requires EACH node to configure a distinct
     * {@code kafka.consumerIdSuffix} (CONSUMERIDSUFFIX) — the API port is NOT
     * a sufficient discriminator when nodes bind the same port on different
     * hosts. The prod deploy scripts derive it per host from the advertised
     * domain (eu1/eu2, socialeu1/socialeu2) and refuse to start with a
     * duplicate.
     */
    static String applicationId(Class<?> handler, String suffix, String port) {
        return handler.getCanonicalName() + "_" + suffix + "-node" + port;
    }

    public boolean isRunning() {
        return streams != null && KafkaStreams.State.RUNNING.equals(streams.state());
    }
}
