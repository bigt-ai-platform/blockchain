package net.bigtai.server.service;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.p2p.DnsDiscoveryResolver;
import net.bigtai.p2p.NodeRecord;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ServerConfiguration;

@Service
public class GossipProtocol implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(GossipProtocol.class);

    @Value("${gossip.port:9093}")
    private int gossipPort;

    /** Optional comma-separated list of gossip peers (host:port).  Lets a
     *  private/test network form a block-propagation mesh without a DNS seed
     *  server (DNS seeds are unreachable inside a Docker bridge network). */
    @Value("${gossip.peers:}")
    private String gossipPeers;

    private static final int MAGIC = 0x42474C31;
    static final int MSG_BLOCK = 1;
    static final int MSG_TRANSACTION = 2;
    /** Advertises this node's Kafka bootstrap endpoints so peers can discover brokers without DNS. */
    static final int MSG_KAFKA_ADVERT = 3;
    /** Per-peer outbound frame queue cap. Frames are dropped (best-effort gossip)
     *  when a slow peer cannot keep up, instead of blocking the submit path. */
    private static final int GOSSIP_QUEUE_CAPACITY = 100_000;
    /** Max frames coalesced into a single socket write before one flush. */
    private static final int GOSSIP_BATCH_MAX = 512;
    /** Bound on blocking reads per frame: a dead/half-open peer must not pin
     *  its reader thread forever (peers reconnect within one discovery cycle,
     *  so a timed-out idle connection is simply re-established). */
    private static final int GOSSIP_READ_TIMEOUT_MS = 120_000;
    /**
     * Hard cap on one gossip frame (M11). The p2p port is unauthenticated, so a
     * peer that announces a ~1 GB frame used to make the reader allocate it
     * before any validation and OOM the node. Bound it at the largest frame the
     * protocol can legitimately carry (a reward block including its reference
     * list).
     */
    private static final int GOSSIP_MAX_FRAME_BYTES = net.bigtai.params.NetworkParameters.MAX_REWARD_BLOCK_SIZE;
    /** Per-message frame caps and an aggregate in-flight byte budget (R-1). */
    private static final int GOSSIP_MAX_ADVERT_BYTES = Integer.getInteger("gossip.maxAdvertBytes", 16 * 1024);
    private static final int GOSSIP_MAX_TRANSACTION_BYTES = Integer.getInteger("gossip.maxTransactionBytes",
            NetworkParameters.MAX_DEFAULT_BLOCK_SIZE);
    private static final long GOSSIP_MAX_INFLIGHT_FRAME_BYTES =
            Long.getLong("gossip.maxInflightFrameBytes", 128L * 1024 * 1024);

    @Autowired
    private NetworkParameters networkParameters;

    @Autowired
    private ServerConfiguration serverConfiguration;

    @Autowired
    private BlockService blockService;

    @Autowired
    private net.bigtai.server.service.MempoolService mempoolService;

    @Autowired
    private net.bigtai.kafka.KafkaSeedDiscovery kafkaSeedDiscovery;

    @Autowired
    private net.bigtai.kafka.KafkaConfiguration kafkaConfiguration;

    private final ExecutorService listenerPool = Executors.newCachedThreadPool();
    private final ExecutorService connectPool = Executors.newCachedThreadPool();
    private final ExecutorService senderPool = Executors.newCachedThreadPool();
    private final Map<String, Socket> peers = new ConcurrentHashMap<>();
    private final Map<String, BlockingQueue<byte[]>> sendQueues = new ConcurrentHashMap<>();
    private volatile boolean running;

    private volatile long maxInflightFrameBytes = GOSSIP_MAX_INFLIGHT_FRAME_BYTES;
    private final java.util.concurrent.atomic.AtomicLong inflightFrameBytes =
            new java.util.concurrent.atomic.AtomicLong();

    /** Largest legal frame for a message type, or {@code -1} for an unknown type. */
    static int maxFrameBytesFor(int type) {
        return switch (type) {
            case MSG_BLOCK -> GOSSIP_MAX_FRAME_BYTES;
            case MSG_TRANSACTION -> Math.min(GOSSIP_MAX_FRAME_BYTES, GOSSIP_MAX_TRANSACTION_BYTES);
            // An advert is a short JSON list; cap it long before the JSON
            // parser sees a single byte of an unauthenticated payload.
            case MSG_KAFKA_ADVERT -> GOSSIP_MAX_ADVERT_BYTES;
            default -> -1;
        };
    }

    static boolean frameLengthAllowed(int type, int len) {
        int max = maxFrameBytesFor(type);
        return max > 0 && len > 0 && len <= max;
    }

    void setMaxInflightFrameBytes(long max) {
        this.maxInflightFrameBytes = max;
    }

    long inflightFrameBytes() {
        return inflightFrameBytes.get();
    }

    /**
     * Reserve {@code len} bytes of the aggregate in-flight frame budget before
     * the reader allocates the frame body. Every connection shares the same
     * budget, so 256 peers announcing a maximum-size frame cannot turn into
     * gigabytes of unauthenticated heap.
     */
    boolean acquireFrameBudget(int len) {
        if (len <= 0) {
            return true;
        }
        long cap = maxInflightFrameBytes;
        while (true) {
            long current = inflightFrameBytes.get();
            if (len > cap - current) {
                return false;
            }
            if (inflightFrameBytes.compareAndSet(current, current + len)) {
                return true;
            }
        }
    }

    void releaseFrameBudget(int len) {
        if (len <= 0) {
            return;
        }
        long after = inflightFrameBytes.addAndGet(-len);
        if (after < 0) {
            // Defensive: never let a double release make the budget negative.
            inflightFrameBytes.set(0);
        }
    }

    @PostConstruct
    public void start() {
        running = true;
        listenerPool.submit(this::listenLoop);
        connectPool.submit(this::discoveryLoop);
        log.info("GossipProtocol started on port {}", gossipPort);
    }

    /** 2026-12-23 review item 14: connection caps and a frame deadline. */
    private static final int GOSSIP_MAX_CONNECTIONS =
            Integer.getInteger("gossip.maxConnections", 256);
    private static final int GOSSIP_MAX_CONNECTIONS_PER_IP =
            Integer.getInteger("gossip.maxConnectionsPerIp", 16);
    private static final long GOSSIP_FRAME_DEADLINE_MS =
            Long.getLong("gossip.frameDeadlineMs", 5_000L);
    private final java.util.concurrent.atomic.AtomicInteger activeConnections =
            new java.util.concurrent.atomic.AtomicInteger();
    private final java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicInteger>
            connectionsPerIp = new java.util.concurrent.ConcurrentHashMap<>();

    private void listenLoop() {
        while (running) {
            try (ServerSocket server = new ServerSocket(gossipPort)) {
                while (running) {
                    Socket sock;
                    try {
                        sock = server.accept();
                    } catch (Exception acceptError) {
                        if (!running) {
                            break;
                        }
                        // 2026-12-23 review item 14: one accept error used to
                        // end the listener for the life of the process.
                        log.warn("Gossip accept error: {}; continuing", acceptError.getMessage());
                        if (server.isClosed()) {
                            break;
                        }
                        try {
                            Thread.sleep(100L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        continue;
                    }
                    String ip = sock.getInetAddress() != null
                            ? sock.getInetAddress().getHostAddress() : "?";
                    if (!tryAcquireConnection(ip)) {
                        log.warn("Gossip connection cap reached for {} (total={})", ip,
                                activeConnections.get());
                        try {
                            sock.close();
                        } catch (Exception ignore) {
                        }
                        continue;
                    }
                    // Unique key per CONNECTION (ip:ephemeralPort): bare IPs
                    // collide when several peers share one address (e.g. four
                    // nodes on 127.0.0.1), and each collision used to orphan the
                    // previous connection's reader AND sender threads.
                    String addr = ip + ":" + sock.getPort();
                    registerPeer(addr, sock);
                    listenerPool.submit(() -> handleConnection(sock, ip));
                }
            } catch (Exception e) {
                if (!running) {
                    return;
                }
                log.warn("Gossip listen error: {}; restarting listener", e.getMessage());
                try {
                    Thread.sleep(500L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
    }

    private boolean tryAcquireConnection(String ip) {
        if (activeConnections.incrementAndGet() > GOSSIP_MAX_CONNECTIONS) {
            activeConnections.decrementAndGet();
            return false;
        }
        java.util.concurrent.atomic.AtomicInteger perIp =
                connectionsPerIp.computeIfAbsent(ip, k -> new java.util.concurrent.atomic.AtomicInteger());
        if (perIp.incrementAndGet() > GOSSIP_MAX_CONNECTIONS_PER_IP) {
            perIp.decrementAndGet();
            activeConnections.decrementAndGet();
            return false;
        }
        return true;
    }

    private void releaseConnection(String ip) {
        activeConnections.decrementAndGet();
        connectionsPerIp.computeIfPresent(ip, (k, v) -> v.decrementAndGet() <= 0 ? null : v);
    }

    private void handleConnection(Socket sock) {
        handleConnection(sock, null);
    }

    private void handleConnection(Socket sock, String countedIp) {
        try (DataInputStream in = new DataInputStream(sock.getInputStream())) {
            sock.setSoTimeout(GOSSIP_READ_TIMEOUT_MS);
            while (running && !sock.isClosed()) {
                int magic = in.readInt();
                if (magic != MAGIC) continue;
                int type = in.readInt();
                int len = in.readInt();
                int maxFrame = maxFrameBytesFor(type);
                if (!frameLengthAllowed(type, len)) {
                    // Unauthenticated peer announced an impossible frame: drop the
                    // connection instead of allocating what it asked for.
                    log.warn("Gossip frame rejected: type={} len={} (max={}) from {}", type, len,
                            maxFrame, sock.getRemoteSocketAddress());
                    return;
                }
                if (!acquireFrameBudget(len)) {
                    log.warn("Gossip in-flight frame budget exhausted: type={} len={} (budget={}) from {}",
                            type, len, maxInflightFrameBytes, sock.getRemoteSocketAddress());
                    return;
                }
                try {
                    byte[] data = new byte[len];
                    if (!readFrameWithinDeadline(in, data)) {
                        log.warn("Gossip frame body missed the deadline from {}",
                                sock.getRemoteSocketAddress());
                        return;
                    }
                    dispatch(type, data);
                } finally {
                    releaseFrameBudget(len);
                }
            }
        } catch (Exception e) {
            // connection closed
        } finally {
            if (countedIp != null) {
                releaseConnection(countedIp);
            }
        }
    }

    /** Reads exactly {@code data.length} bytes, dropping a slow-drip frame. */
    private boolean readFrameWithinDeadline(DataInputStream in, byte[] data) throws java.io.IOException {
        int offset = 0;
        long deadline = System.currentTimeMillis() + GOSSIP_FRAME_DEADLINE_MS;
        while (offset < data.length) {
            if (System.currentTimeMillis() > deadline) {
                return false;
            }
            int read = in.read(data, offset, Math.min(data.length - offset, 8192));
            if (read < 0) {
                return false;
            }
            offset += read;
        }
        return true;
    }

    private void dispatch(int type, byte[] data) {
        try {
            switch (type) {
                case MSG_BLOCK -> {
                    Block block = networkParameters.getDefaultSerializer().makeBlock(data);
                    blockService.addConnectedFromGossip(block);
                }
                case MSG_TRANSACTION -> {
                    Transaction tx = networkParameters.getDefaultSerializer().makeTransaction(data);
                    mempoolService.submitTransaction(tx);
                }
                case MSG_KAFKA_ADVERT -> {
                    if (data.length > GOSSIP_MAX_ADVERT_BYTES) {
                        return; // defence in depth: never hand an oversized advert to JSON
                    }
                    // Merge the peer's broker endpoints into our live bootstrap
                    // set — decentralised discovery without DNS.
                    @SuppressWarnings("unchecked")
                    java.util.Map<String, Object> adv = net.bigtai.utils.Json.jsonmapper()
                            .readValue(data, java.util.Map.class);
                    Object brokers = adv.get("brokers");
                    if (brokers instanceof List<?> list && !list.isEmpty()) {
                        kafkaSeedDiscovery.addGossipAdvertised(list.toArray(new String[0]));
                        log.debug("learned Kafka brokers from advert: {}", brokers);
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Gossip dispatch error: {}", e.getMessage());
        }
    }

    private void discoveryLoop() {
        long lastAdvert = 0;
        while (running) {
            try {
                discoverPeers();
                // Re-advertise our Kafka endpoints periodically so peers keep
                // a fresh broker set even after restarts or link flaps.
                if (System.currentTimeMillis() - lastAdvert > 60_000) {
                    advertiseKafka();
                    lastAdvert = System.currentTimeMillis();
                }
                Thread.sleep(30000);
            } catch (InterruptedException e) { Thread.currentThread().interrupt(); break; }
            catch (Exception e) { log.debug("Discovery error: {}", e.getMessage()); }
        }
    }

    /** Broadcast this node's Kafka bootstrap endpoints (config or discovered). */
    private void advertiseKafka() {
        String bs = kafkaSeedDiscovery != null ? kafkaSeedDiscovery.bootstrapServers() : null;
        if (bs == null || bs.isEmpty()) return;
        try {
            byte[] payload = net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(
                    java.util.Map.of("brokers", java.util.List.of(bs.split(","))));
            broadcast(MSG_KAFKA_ADVERT, payload);
        } catch (Exception e) {
            log.debug("kafka advert failed: {}", e.getMessage());
        }
    }

    private void discoverPeers() {
        connectExplicitPeers();
        String[] seeds = networkParameters.getDnsSeeds();
        if (seeds == null) return;
        for (String seed : seeds) {
            try {
                List<NodeRecord> records = DnsDiscoveryResolver.resolve(seed);
                for (NodeRecord r : records) {
                    String host = r.getHost();
                    if (!peers.containsKey(host) && !host.equals(getSelfHost())) {
                        connectPool.submit(() -> connectTo(host));
                    }
                }
            } catch (Exception e) {
                log.debug("DNS resolve failed: {}", e.getMessage());
            }
        }
    }

    /** Connect to the explicitly configured gossip peers (used when no DNS seed
     *  server is reachable, e.g. a Docker bridge network). */
    private void connectExplicitPeers() {
        if (gossipPeers == null || gossipPeers.trim().isEmpty()) return;
        for (String p : gossipPeers.split(",")) {
            String hp = p.trim();
            if (hp.isEmpty() || peers.containsKey(hp)) continue;
            String host = hp;
            int port = gossipPort;
            int colon = hp.lastIndexOf(':');
            if (colon > 0) {
                try {
                    host = hp.substring(0, colon);
                    port = Integer.parseInt(hp.substring(colon + 1));
                } catch (NumberFormatException ignore) { }
            }
            if (host.equals(getSelfHost())) continue;
            try {
                // Skip our own address even when referenced by DNS name.
                if (java.net.InetAddress.getByName(host).getHostAddress().equals(getSelfHost())) continue;
            } catch (Exception ignore) { }
            final String targetHost = host;
            final int targetPort = port;
            connectPool.submit(() -> connectTo(targetHost, targetPort));
        }
    }

    private void connectTo(String host) {
        connectTo(host, gossipPort);
    }

    private void connectTo(String host, int port) {
        try {
            Socket sock = new Socket(host, port);
            // Same key scheme as the configured-peer skip check: host:port.
            // Keying by bare host collided on shared addresses (localhost).
            registerPeer(host + ":" + port, sock);
            listenerPool.submit(() -> handleConnection(sock));
            log.info("Connected to gossip peer: {}:{}", host, port);
        } catch (Exception e) {
            log.debug("Failed to connect to {}:{} - {}", host, port, e.getMessage());
        }
    }

    /** Registers a peer socket and starts its dedicated async sender thread.
     *  Broadcasts only enqueue frames here; all socket I/O happens on the
     *  sender, so the submit path never blocks on a slow peer. */
    private void registerPeer(String key, Socket sock) {
        BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(GOSSIP_QUEUE_CAPACITY);
        Socket prev = peers.put(key, sock);
        sendQueues.put(key, queue);
        // A replaced registration must CLOSE the old socket: its reader and
        // sender threads only exit when the socket breaks. Without this every
        // reconnect leaked two blocked threads until process death.
        if (prev != null && prev != sock) {
            try { prev.close(); } catch (Exception ignore) { }
        }
        senderPool.submit(() -> senderLoop(key, sock, queue));
    }

    /** Single-writer drain loop per peer: coalesces up to GOSSIP_BATCH_MAX
     *  frames into one write + one flush, and removes the peer on failure. */
    private void senderLoop(String key, Socket sock, BlockingQueue<byte[]> queue) {
        try (DataOutputStream out = new DataOutputStream(sock.getOutputStream())) {
            while (running && !sock.isClosed()) {
                byte[] frame = queue.poll(1, TimeUnit.SECONDS);
                if (frame == null) {
                    continue;
                }
                out.write(frame);
                int sent = 1;
                while (sent < GOSSIP_BATCH_MAX) {
                    frame = queue.poll();
                    if (frame == null) {
                        break;
                    }
                    out.write(frame);
                    sent++;
                }
                out.flush();
            }
        } catch (Exception e) {
            log.debug("Gossip send to {} failed: {}", key, e.getMessage());
        } finally {
            // Conditional removal: a newer registration under the same key
            // must survive this connection's teardown.
            peers.remove(key, sock);
            sendQueues.remove(key, queue);
            try { sock.close(); } catch (Exception ignore) { }
        }
    }

    public void broadcastBlock(Block block) {
        byte[] data = block.bitcoinSerialize();
        broadcast(MSG_BLOCK, data);
    }

    public void broadcastTransaction(Transaction tx) {
        broadcast(MSG_TRANSACTION, tx.bitcoinSerialize());
    }

    private void broadcast(int type, byte[] data) {
        byte[] frame = frame(type, data);
        for (Map.Entry<String, BlockingQueue<byte[]>> e : sendQueues.entrySet()) {
            if (!e.getValue().offer(frame)) {
                log.debug("Gossip queue full for {}: dropping frame", e.getKey());
            }
        }
    }

    private byte[] frame(int type, byte[] data) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(12 + data.length);
        try (DataOutputStream dos = new DataOutputStream(baos)) {
            dos.writeInt(MAGIC);
            dos.writeInt(type);
            dos.writeInt(data.length);
            dos.write(data);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
        return baos.toByteArray();
    }

    private String getSelfHost() {
        try {
            return java.net.InetAddress.getLocalHost().getHostAddress();
        } catch (Exception e) {
            return "127.0.0.1";
        }
    }

    public boolean hasPeers() {
        return !peers.isEmpty();
    }

    @Override
    public void destroy() {
        running = false;
        for (Socket s : peers.values()) {
            try { s.close(); } catch (Exception e) {}
        }
        peers.clear();
        sendQueues.clear();
        listenerPool.shutdownNow();
        connectPool.shutdownNow();
        senderPool.shutdownNow();
    }
}
