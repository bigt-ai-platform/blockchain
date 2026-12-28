package net.bigtai.p2p.node;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Level;
import java.util.logging.Logger;

import net.bigtai.p2p.wire.AddrMessage;
import net.bigtai.p2p.wire.GetHeadersMessage;
import net.bigtai.p2p.wire.HeadersMessage;
import net.bigtai.p2p.wire.P2PServices;
import net.bigtai.p2p.wire.InventoryItem;
import net.bigtai.p2p.wire.InventoryMessage;
import net.bigtai.p2p.wire.NetAddress;
import net.bigtai.p2p.wire.NonceMessage;
import net.bigtai.p2p.wire.P2PCodec;
import net.bigtai.p2p.wire.P2PCommands;
import net.bigtai.p2p.wire.P2PHandshake;
import net.bigtai.p2p.wire.P2PMessage;
import net.bigtai.p2p.wire.P2PProtocolException;
import net.bigtai.p2p.wire.VersionMessage;
import net.bigtai.params.NetworkParameters;
import net.bigtai.state.SnapshotWireCodec;

/**
 * Bitcoin-style P2P node: one TCP port carries handshake, addr discovery,
 * inv/getdata and block/transaction/attestation relay.
 *
 * <p>No Kafka and no HTTP requester are referenced here. The listener adapts the
 * chain services; long work is the listener's responsibility.</p>
 */
public final class P2PNode {

    private static final Logger LOG = Logger.getLogger(P2PNode.class.getName());
    private static final int MAX_INV_PER_MESSAGE = 1000;
    private static final int MAX_ADDR_PER_MESSAGE = 1000;
    private static final int OUTBOX_CAPACITY = 20_000;
    private static final int KNOWN_INVENTORY_LIMIT = 200_000;
    private static final int ORPHAN_LIMIT = 5_000;
    /** 2026-12-23 review (orphan-pool cap): bytes and per-IP entries too, not just count. */
    private static final long ORPHAN_MAX_BYTES =
            Long.getLong("p2p.orphanMaxBytes", 32L << 20);
    private static final int ORPHAN_MAX_PER_IP =
            Integer.getInteger("p2p.orphanMaxPerIp", 512);
    private static final int ORPHAN_MAX_ATTEMPTS = 30;
    private static final long ORPHAN_MAX_AGE_MS = 10 * 60_000L;
    /** Inbound connection / handshake bounds so a single host cannot exhaust sockets/threads. */
    private static final int MAX_PEERS_PER_IP =
            Integer.getInteger("p2p.maxPeersPerIp", 64);
    private static final int MAX_INBOUND_HANDSHAKES =
            Integer.getInteger("p2p.maxInboundHandshakes", 128);
    private static final long CONNECT_TIMEOUT_MS = 5_000;
    private static final int HANDSHAKE_TIMEOUT_MS = 15_000;
    /** Retry backoff for an unreachable address: 30s, 1m, 2m ... capped at 30m. */
    private static final long RETRY_BASE_MS = 30_000;
    private static final long RETRY_MAX_MS = 30 * 60_000L;
    /** Consecutive failures after which a learned address is dropped entirely. */
    private static final int RETRY_DROP_AFTER = 8;

    private final P2PNodeConfig config;
    private final P2PListener listener;
    private final SnapshotTransport snapshotTransport;
    private final P2PHashCodec hashCodec;
    private final P2PCodec codec;
    private final long nonce = ThreadLocalRandom.current().nextLong();
    private volatile long services;
    private volatile boolean snapshotServing;
    private volatile int prunedBelow;
    private volatile long finalizedEpoch = 0;
    private volatile byte[] finalizedHash = new byte[32];
    private final AddrMan addrMan = new AddrMan();
    private final Set<Peer> peers = ConcurrentHashMap.newKeySet();
    /**
     * Addresses that we learned are ours (from a peer's {@code version.addr_recv})
     * or that turned out to be a self-connection. They are never dialed,
     * gossiped or re-added from an {@code addr} message.
     */
    private final Set<String> localAddresses = ConcurrentHashMap.newKeySet();
    /** Failed-connect backoff state, keyed like {@link AddrMan#key}. */
    private final Map<String, Attempt> attempts = new ConcurrentHashMap<>();
    private final Set<String> knownInventory = ConcurrentHashMap.newKeySet();
    private final Map<String, Orphan> orphanPool = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong orphanBytes =
            new java.util.concurrent.atomic.AtomicLong();
    private final Map<String, java.util.concurrent.atomic.AtomicInteger> orphanPerIp =
            new ConcurrentHashMap<>();
    private final AtomicInteger inboundHandshakes = new AtomicInteger();
    private final AtomicBoolean running = new AtomicBoolean();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2,
            runnable -> {
                Thread thread = new Thread(runnable, "p2p-scheduler");
                thread.setDaemon(true);
                return thread;
            });
    private final java.util.concurrent.ExecutorService workers =
            new java.util.concurrent.ThreadPoolExecutor(0, 256, 60L, TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(512), runnable -> {
                Thread thread = new Thread(runnable, "p2p-worker");
                thread.setDaemon(true);
                return thread;
            }, new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

    private volatile ServerSocket server;
    private volatile int boundPort = -1;

    public P2PNode(P2PNodeConfig config, P2PListener listener) {
        this(config, listener, P2PHashCodec.sha256d());
    }

    public P2PNode(P2PNodeConfig config, P2PListener listener, P2PHashCodec hashCodec) {
        this(config, listener, hashCodec, P2PServices.NODE_NETWORK, 0);
    }

    public P2PNode(P2PNodeConfig config, P2PListener listener, P2PHashCodec hashCodec,
            long services, int prunedBelow) {
        this(config, listener, hashCodec, services, prunedBelow, null);
    }

    public P2PNode(P2PNodeConfig config, P2PListener listener,
            SnapshotTransport snapshotTransport) {
        this(config, listener, P2PHashCodec.sha256d(), P2PServices.NODE_NETWORK, 0,
                snapshotTransport);
    }

    public P2PNode(P2PNodeConfig config, P2PListener listener, P2PHashCodec hashCodec,
            long services, int prunedBelow, SnapshotTransport snapshotTransport) {
        this.config = config;
        this.listener = listener;
        this.snapshotTransport = snapshotTransport;
        this.hashCodec = hashCodec;
        this.codec = new P2PCodec(config.magic(), config.maxMessageBytes());
        // NODE_SNAPSHOT is advertised only while snapshot serving is enabled and
        // a verified snapshot is indexed; never trust it from the base mask.
        this.services = withSnapshotBit(services, false);
        this.prunedBelow = Math.max(0, prunedBelow);
    }

    /** Updates the checkpoint advertised in {@code version} (call on finality). */
    public void setFinalizedCheckpoint(long epoch, byte[] hash) {
        this.finalizedEpoch = Math.max(0, epoch);
        this.finalizedHash = hash == null || hash.length != 32 ? new byte[32] : hash.clone();
    }

    public long services() {
        return services;
    }

    public boolean isSnapshotServing() {
        return snapshotServing;
    }

    public boolean hasSnapshotTransport() {
        return snapshotTransport != null;
    }

    /**
     * Sets (or clears) the NODE_SNAPSHOT service bit. The bit is only set when
     * a snapshot transport is installed and reports an indexed verified
     * snapshot; clearing/advancing re-dials peers so the version/service bit is
     * re-advertised (same behaviour as {@code prunedBelow}).
     */
    public void setSnapshotServing(boolean serving) {
        boolean effective = serving
                && snapshotTransport != null
                && snapshotTransport.servingSnapshot();
        if (this.snapshotServing == effective) {
            return;
        }
        this.snapshotServing = effective;
        updateChainState(services, prunedBelow);
    }

    private static long withSnapshotBit(long baseServices, boolean serving) {
        long without = baseServices & ~P2PServices.NODE_SNAPSHOT;
        return serving ? without | P2PServices.NODE_SNAPSHOT : without;
    }

    public int prunedBelow() {
        return prunedBelow;
    }

    /**
     * Updates the service bits and pruned floor advertised in {@code version}.
     * Connected peers learned our old state at handshake time, so drop those
     * connections and redial them to re-advertise the new floor. New inbound
     * peers also see it on their handshake. No-op when nothing changed.
     */
    public void updateChainState(long newServices, int newPrunedBelow) {
        int normalized = Math.max(0, newPrunedBelow);
        long normalizedServices = withSnapshotBit(newServices,
                snapshotServing && snapshotTransport != null);
        if (this.services == normalizedServices && this.prunedBelow == normalized) {
            return;
        }
        this.services = normalizedServices;
        this.prunedBelow = normalized;
        List<Peer> current = new ArrayList<>(peers);
        List<NetAddress> reconnect = new ArrayList<>();
        for (Peer peer : current) {
            if (peer.remoteAddress != null) {
                reconnect.add(peer.remoteAddress);
            }
            peer.close();
        }
        if (!running.get()) {
            return;
        }
        for (NetAddress address : reconnect) {
            if (localAddresses.contains(AddrMan.key(address))) {
                continue;
            }
            try {
                workers.execute(() -> connect(address));
            } catch (java.util.concurrent.RejectedExecutionException rejected) {
                LOG.fine(() -> "reconnect worker saturated for " + AddrMan.key(address));
            }
        }
        LOG.info(() -> "P2P chain state updated: services=" + normalizedServices
                + " prunedBelow=" + normalized + "; re-dialing " + reconnect.size() + " peer(s)");
    }

    /** Snapshot of every connected peer's advertised chain metadata. */
    public List<PeerStatus> peerStatuses() {
        List<PeerStatus> out = new ArrayList<>(peers.size());
        for (Peer peer : peers) {
            VersionMessage remote = peer.version;
            out.add(new PeerStatus(peer.remoteAddress, peer.inbound, remote.services(),
                    remote.prunedBelow(), remote.startHeight(), remote.finalizedEpoch(),
                    remote.finalizedHash()));
        }
        return out;
    }

    /**
     * Peers eligible to serve a sync starting at {@code fromHeight}: full peers,
     * or limited peers whose pruned floor is at/below the requested range, and
     * no peer whose finalized checkpoint conflicts with ours.
     */
    public List<PeerStatus> syncCandidates(long fromHeight, long localFinalizedEpoch,
            byte[] localFinalizedHash) {
        List<PeerStatus> out = new ArrayList<>();
        for (PeerStatus peer : peerStatuses()) {
            if (!P2PServices.canServe(peer.services(), peer.prunedBelow(), fromHeight)) {
                continue;
            }
            if (peer.finalizedEpoch() > 0 && localFinalizedEpoch > 0
                    && peer.finalizedEpoch() == localFinalizedEpoch
                    && !java.util.Arrays.equals(peer.finalizedHash(), localFinalizedHash)) {
                continue;
            }
            out.add(peer);
        }
        return out;
    }

    /** Broadcasts one {@code getdata} for the requested inventory to all peers. */
    public void requestData(List<InventoryItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        P2PMessage message = P2PMessage.getData(items);
        for (Peer peer : peers) {
            peer.send(message);
        }
    }

    /** Sends one {@code getdata} to a specific peer. */
    public void requestData(NetAddress address, List<InventoryItem> items) {
        if (items == null || items.isEmpty()) {
            return;
        }
        P2PMessage message = P2PMessage.getData(items);
        for (Peer peer : peers) {
            if (AddrMan.key(peer.remoteAddress).equals(AddrMan.key(address))) {
                peer.send(message);
                return;
            }
        }
    }

    /** Asks one connected peer for beacon headers after the locator. */
    public void requestHeaders(NetAddress address, List<byte[]> locator, byte[] stopHash,
            int max) {
        List<byte[]> locators = locator == null || locator.isEmpty()
                ? List.of(new byte[32]) : locator;
        GetHeadersMessage request = new GetHeadersMessage(P2PHandshake.PROTOCOL_VERSION,
                locators, stopHash == null ? new byte[32] : stopHash);
        P2PMessage message = P2PMessage.getHeaders(request);
        for (Peer peer : peers) {
            if (AddrMan.key(peer.remoteAddress).equals(AddrMan.key(address))) {
                peer.send(message);
                return;
            }
        }
    }

    /**
     * Sends one A.11/R26 snapshot frame to a connected peer. The payload is the
     * raw common-header frame (the P2P command is the snapshot command name).
     *
     * @return true when a connected peer matched {@code address}
     */
    public boolean sendSnapshotMessage(NetAddress address, String command, byte[] payload) {
        if (!P2PCommands.isSnapshotCommand(command)) {
            throw new IllegalArgumentException("not a snapshot command: " + command);
        }
        P2PMessage message = new P2PMessage(command, payload);
        for (Peer peer : peers) {
            if (AddrMan.key(peer.remoteAddress).equals(AddrMan.key(address))) {
                peer.send(message);
                return true;
            }
        }
        return false;
    }

    public record PeerStatus(NetAddress address, boolean inbound, long services,
            int prunedBelow, int startHeight, long finalizedEpoch, byte[] finalizedHash) {
        public PeerStatus {
            finalizedHash = finalizedHash == null ? new byte[32] : finalizedHash.clone();
        }

        @Override
        public byte[] finalizedHash() {
            return finalizedHash.clone();
        }
    }

    public synchronized void start() throws IOException {
        if (running.get()) {
            return;
        }
        server = new ServerSocket(config.port());
        boundPort = server.getLocalPort();
        running.set(true);
        scheduler.execute(this::acceptLoop);
        scheduler.scheduleWithFixedDelay(this::connectLoop, 0,
                config.connectIntervalMs(), TimeUnit.MILLISECONDS);
        scheduler.scheduleWithFixedDelay(this::pingLoop, config.pingIntervalMs(),
                config.pingIntervalMs(), TimeUnit.MILLISECONDS);
        LOG.info("P2P node listening on port " + boundPort);
    }

    public synchronized void stop() {
        if (!running.getAndSet(false)) {
            return;
        }
        ServerSocket current = server;
        if (current != null) {
            try {
                current.close();
            } catch (IOException ignored) {
            }
        }
        for (Peer peer : peers) {
            peer.close();
        }
        peers.clear();
        scheduler.shutdownNow();
        workers.shutdownNow();
        LOG.info("P2P node stopped");
    }

    public int port() {
        return boundPort;
    }

    public boolean isRunning() {
        return running.get();
    }

    public int peerCount() {
        return peers.size();
    }

    public AddrMan addrMan() {
        return addrMan;
    }

    public List<NetAddress> knownAddresses(int max) {
        return addrMan.entries(max);
    }

    public List<String> exportAddresses() {
        return addrMan.triedLines();
    }

    public int importAddresses(List<String> lines) {
        return addrMan.addLines(lines);
    }

    public NetAddress localAddress() {
        return NetAddress.fromHost("127.0.0.1", boundPort);
    }

    /** Connects without waiting for the periodic discovery loop (tests/bootstrap). */
    public void connect(NetAddress address) {
        if (!running.get()) {
            throw new IllegalStateException("node is not running");
        }
        if (isConnected(address)) {
            return;
        }
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(address.hostString(), address.port()),
                    (int) CONNECT_TIMEOUT_MS);
            establish(socket, address, false);
        } catch (IOException e) {
            closeQuietly(socket);
            onConnectFailure(address, e);
        }
    }

    /**
     * Backs off a failed address instead of redialing it every connect interval,
     * and permanently forgets self-connections. Without this, one poisoned
     * {@code addr} entry (for example an inbound connection's ephemeral source
     * port) produces an endless "connect ... failed" storm on every node.
     */
    private void onConnectFailure(NetAddress address, IOException error) {
        String key = AddrMan.key(address);
        if (isSelfConnection(error)) {
            localAddresses.add(key);
            addrMan.remove(address);
            attempts.remove(key);
            LOG.fine(() -> "forgot self address " + key);
            return;
        }
        Attempt attempt = attempts.computeIfAbsent(key, ignored -> new Attempt());
        attempt.failures++;
        if (attempt.failures >= RETRY_DROP_AFTER) {
            attempts.remove(key);
            addrMan.remove(address);
            LOG.fine(() -> "dropping unreachable peer " + key + " after "
                    + RETRY_DROP_AFTER + " attempts");
            return;
        }
        long delay = Math.min(RETRY_MAX_MS,
                RETRY_BASE_MS << Math.min(10, attempt.failures - 1));
        attempt.nextAttemptAt = System.currentTimeMillis() + delay;
        if (attempt.failures == 1) {
            LOG.log(Level.WARNING, "connect to " + key + " failed: " + error.getMessage());
        } else {
            LOG.log(Level.FINE, "connect to " + key + " still failing: " + error.getMessage());
        }
    }

    private static boolean isSelfConnection(IOException error) {
        return error instanceof P2PProtocolException
                && error.getMessage() != null
                && error.getMessage().contains("self-connection");
    }

    private boolean isDialable(NetAddress address, long now) {
        String key = AddrMan.key(address);
        if (localAddresses.contains(key)) {
            return false;
        }
        Attempt attempt = attempts.get(key);
        return attempt == null || attempt.nextAttemptAt <= now;
    }

    private void rememberLocalAddress(NetAddress address) {
        if (address != null && address.port() != 0 && address.hasIp()) {
            localAddresses.add(AddrMan.key(address));
        }
    }

    public void broadcastBlock(byte[] blockBytes) {
        announce(InventoryItem.TYPE_BLOCK, hashCodec.blockHash(blockBytes), null);
    }

    public void broadcastTransaction(byte[] transactionBytes) {
        announce(InventoryItem.TYPE_TX, hashCodec.transactionHash(transactionBytes), null);
    }

    public void broadcastAttestation(byte[] attestationBytes) {
        announce(InventoryItem.TYPE_ATTESTATION, hashCodec.attestationHash(attestationBytes), null);
    }

    private void announce(int type, byte[] hash, Peer except) {
        String key = inventoryKey(type, hash);
        knownInventory.add(key);
        P2PMessage inv = P2PMessage.inv(List.of(new InventoryItem(type, hash)));
        for (Peer peer : peers) {
            if (peer != except) {
                peer.send(inv);
            }
        }
    }

    private void acceptLoop() {
        while (running.get()) {
            try {
                Socket socket = server.accept();
                String ip = socket.getInetAddress() == null
                        ? "" : socket.getInetAddress().getHostAddress();
                if (peers.size() >= config.maxPeers()
                        || inboundHandshakes.get() >= MAX_INBOUND_HANDSHAKES
                        || peersFromIp(ip) >= MAX_PEERS_PER_IP) {
                    closeQuietly(socket);
                    continue;
                }
                inboundHandshakes.incrementAndGet();
                try {
                    workers.execute(() -> {
                        try {
                            establish(socket, remoteAddress(socket), true);
                        } catch (IOException e) {
                            closeQuietly(socket);
                            if (isSelfConnection(e)) {
                                LOG.fine("inbound self-connection rejected");
                            } else {
                                LOG.log(Level.WARNING, "inbound handshake failed: " + e.getMessage());
                            }
                        } finally {
                            inboundHandshakes.decrementAndGet();
                        }
                    });
                } catch (java.util.concurrent.RejectedExecutionException rejected) {
                    inboundHandshakes.decrementAndGet();
                    closeQuietly(socket);
                }
            } catch (IOException e) {
                if (running.get()) {
                    LOG.log(Level.WARNING, "accept failed: " + e.getMessage());
                }
            }
        }
    }

    private int peersFromIp(String ip) {
        int count = 0;
        for (Peer peer : peers) {
            if (peer.inbound && ip.equals(peer.remoteAddress.hostString())) {
                count++;
            }
        }
        return count;
    }

    private void connectLoop() {
        if (!running.get()) {
            return;
        }
        long now = System.currentTimeMillis();
        List<NetAddress> candidates = new ArrayList<>(config.seedAddresses());
        candidates.addAll(addrMan.entries(32));
        for (NetAddress address : candidates) {
            if (address.port() == 0) {
                continue;
            }
            if (isDialable(address, now) && !isConnected(address)) {
                try {
                    workers.execute(() -> connect(address));
                } catch (java.util.concurrent.RejectedExecutionException rejected) {
                    LOG.fine("connect worker saturated; retrying later");
                }
            }
        }
    }

    private void pingLoop() {
        if (!running.get()) {
            return;
        }
        long nonceValue = ThreadLocalRandom.current().nextLong();
        P2PMessage ping = P2PMessage.ping(nonceValue);
        for (Peer peer : peers) {
            peer.send(ping);
        }
    }

    private void establish(Socket socket, NetAddress remoteAddress, boolean inbound)
            throws IOException {
        socket.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
        P2PCodec connectionCodec = new P2PCodec(config.magic(), config.maxMessageBytes());
        // Advertise our real listening port (addr_from) so an inbound peer does
        // not have to guess it from the TCP source port, which is ephemeral.
        // addr_recv is the peer's address only when we dialed it.
        NetAddress ourListen = NetAddress.unspecifiedWithPort(boundPort);
        NetAddress addrRecv = inbound ? NetAddress.unspecified() : remoteAddress;
        VersionMessage ours = VersionMessage.defaults(config.startHeight(), nonce,
                config.userAgent(), config.genesisHash(), addrRecv, ourListen)
                .withChainState(config.startHeight(), prunedBelow, finalizedEpoch,
                        finalizedHash)
                .withServices(services)
                .withConsensusParameters(config.consensusDigest(),
                        config.consensusGroupDigests());
        VersionMessage remote = P2PHandshake.perform(connectionCodec,
                socket.getInputStream(), socket.getOutputStream(), ours, config.genesisHash());
        socket.setSoTimeout(0);

        NetAddress peerAddress = inbound ? inboundListenAddress(socket, remote) : remoteAddress;
        Peer peer = new Peer(socket, connectionCodec, remote, peerAddress, inbound);
        peers.add(peer);
        if (inbound) {
            if (peerAddress.port() != 0) {
                addrMan.add(peerAddress);
            }
        } else {
            addrMan.markTried(peerAddress);
            attempts.remove(AddrMan.key(peerAddress));
        }
        // A peer's addr_recv describes us: it dialed that address, or we dialed
        // it and it filled in the address it sees for us.
        rememberLocalAddress(remote.addrRecv());
        listener.onPeerConnected(peerAddress, inbound);
        peer.start();
        peer.send(P2PMessage.getaddr());
        LOG.fine(() -> "handshake complete with " + AddrMan.key(peerAddress)
                + " (" + (inbound ? "inbound" : "outbound") + ")");
    }

    /**
     * The listening address of a peer that connected to us. The TCP source port
     * is ephemeral, so prefer {@code version.addr_from} and fall back to the
     * chain's shared port. Returning port 0 means "unknown": the caller must not
     * put it in the address manager.
     */
    private NetAddress inboundListenAddress(Socket socket, VersionMessage remote) {
        int port = remote.addrFrom() == null ? 0 : remote.addrFrom().port();
        if (port == 0) {
            port = config.port() > 0 ? config.port() : 0;
        }
        if (port == 0) {
            return NetAddress.ofAddress(socket.getInetAddress(), 0);
        }
        return NetAddress.ofAddress(socket.getInetAddress(), port);
    }

    private void handle(Peer peer, P2PMessage message) throws IOException {
        if (P2PCommands.isSnapshotCommand(message.command())) {
            handleSnapshot(peer, message);
            return;
        }
        switch (message.command()) {
            case P2PCommands.PING ->
                    peer.send(P2PMessage.pong(NonceMessage.parse(message.payload())));
            case P2PCommands.PONG -> {
                // RTT bookkeeping hook; nothing to do in the baseline.
            }
            case P2PCommands.ADDR -> {
                AddrMessage addr = AddrMessage.parse(message.payload());
                String sourceGroup = AddrMan.group(peer.remoteAddress);
                for (AddrMessage.AddrEntry entry : addr.entries()) {
                    NetAddress learned = entry.address();
                    if (learned.port() == 0 || localAddresses.contains(AddrMan.key(learned))) {
                        continue;
                    }
                    addrMan.add(learned, sourceGroup);
                }
            }
            case P2PCommands.GETADDR -> peer.send(P2PMessage.addr(advertisedAddresses()));
            case P2PCommands.GETHEADERS -> {
                GetHeadersMessage request = GetHeadersMessage.parse(message.payload());
                byte[] locator = request.locatorHashes().get(0);
                byte[] stop = request.stopHash();
                peer.send(P2PMessage.headers(new HeadersMessage(
                        listener.beaconHeadersAfter(locator, stop, HeadersMessage.MAX_HEADERS))));
            }
            case P2PCommands.HEADERS ->
                    listener.onHeaders(HeadersMessage.parse(message.payload()).headers());
            case P2PCommands.INV -> handleInv(peer, InventoryMessage.parse(message.payload()));
            case P2PCommands.GETDATA -> handleGetData(peer, InventoryMessage.parse(message.payload()));
            case P2PCommands.BLOCK -> receive(peer, InventoryItem.TYPE_BLOCK, message.payload());
            case P2PCommands.TX -> receive(peer, InventoryItem.TYPE_TX, message.payload());
            case P2PCommands.ATTESTATION ->
                    receive(peer, InventoryItem.TYPE_ATTESTATION, message.payload());
            default -> LOG.fine(() -> "ignoring unknown command " + message.command());
        }
    }

    /**
     * Dispatches snapshot commands to the optional {@link SnapshotTransport}.
     * Without a transport, a request frame still receives a deterministic
     * {@code snaprej} code 5 (unavailable); response/reject frames are ignored
     * so two peers cannot bounce rejects forever.
     */
    private void handleSnapshot(Peer peer, P2PMessage message) {
        byte[] payload = message.payload();
        SnapshotTransport transport = this.snapshotTransport;
        if (transport == null) {
            if (SnapshotTransport.peekFrameKind(payload) == SnapshotWireCodec.FRAME_REQUEST) {
                peer.send(snapshotReject(payload, SnapshotWireCodec.CODE_UNAVAILABLE,
                        "snapshot serving unavailable"));
            }
            return;
        }
        try {
            SnapshotTransport.Request request = new SnapshotTransport.Request(
                    message.command(), peer.remoteAddress,
                    SnapshotTransport.peekRequestId(payload), payload);
            P2PMessage response = transport.handleSnapshot(request);
            if (response != null) {
                if (!P2PCommands.isSnapshotCommand(response.command())) {
                    LOG.fine(() -> "snapshot handler returned non-snapshot command "
                            + response.command());
                    return;
                }
                peer.send(response);
            }
        } catch (RuntimeException e) {
            LOG.log(Level.FINE, "snapshot handler failed for " + message.command() + ": "
                    + e.getMessage());
            if (SnapshotTransport.peekFrameKind(payload) == SnapshotWireCodec.FRAME_REQUEST) {
                peer.send(snapshotReject(payload, SnapshotWireCodec.CODE_MALFORMED,
                        "snapshot handler failed"));
            }
        }
    }

    private static P2PMessage snapshotReject(byte[] payload, int code, String detail) {
        long requestId = SnapshotTransport.peekRequestId(payload);
        if (requestId == 0) {
            requestId = 1;
        }
        byte[] snapshotId = SnapshotTransport.peekSnapshotId(payload);
        byte[] encoded;
        try {
            SnapshotWireCodec.Frame frame = new SnapshotWireCodec.Frame(
                    SnapshotWireCodec.Command.SNAPREJ, SnapshotWireCodec.FRAME_REJECT,
                    requestId, snapshotId, new SnapshotWireCodec.SnapRej(code, detail).encode());
            encoded = frame.encode();
        } catch (SnapshotWireCodec.SnapshotWireException e) {
            encoded = new SnapshotWireCodec.Frame(SnapshotWireCodec.Command.SNAPREJ,
                    SnapshotWireCodec.FRAME_REJECT, requestId, snapshotId,
                    new SnapshotWireCodec.SnapRej(SnapshotWireCodec.CODE_MALFORMED, "")
                            .encode()).encode();
        }
        return new P2PMessage(P2PCommands.SNAPREJ, encoded);
    }

    private AddrMessage advertisedAddresses() {
        List<AddrEntryBuilder> entries = new ArrayList<>();
        for (AddrMessage.AddrEntry entry : listener.addresses()) {
            entries.add(new AddrEntryBuilder(entry));
        }
        // Gossip only addresses we have actually connected to. An entry can be
        // bogus (a stale addr from an older build, a peer that moved); relaying
        // the new table would spread it through the whole mesh before it ages
        // out, so anti-entropy is limited to handshake-proven addresses.
        for (NetAddress address : addrMan.triedEntries(MAX_ADDR_PER_MESSAGE)) {
            if (localAddresses.contains(AddrMan.key(address))) {
                continue;
            }
            entries.add(new AddrEntryBuilder(new AddrMessage.AddrEntry(0, address)));
        }
        List<AddrMessage.AddrEntry> unique = new ArrayList<>();
        Set<String> seen = ConcurrentHashMap.newKeySet();
        for (AddrEntryBuilder builder : entries) {
            if (unique.size() >= MAX_ADDR_PER_MESSAGE) {
                break;
            }
            if (seen.add(AddrMan.key(builder.entry.address()))) {
                unique.add(builder.entry);
            }
        }
        return new AddrMessage(unique);
    }

    private record AddrEntryBuilder(AddrMessage.AddrEntry entry) {
    }

    private void handleInv(Peer peer, List<InventoryItem> items) {
        List<InventoryItem> wanted = new ArrayList<>();
        for (InventoryItem item : items) {
            String key = inventoryKey(item.type(), item.hash());
            if (knownInventory.contains(key)) {
                continue;
            }
            if (wanted.size() < MAX_INV_PER_MESSAGE) {
                wanted.add(item);
            }
        }
        if (!wanted.isEmpty()) {
            peer.send(P2PMessage.getData(wanted));
        }
    }

    private void handleGetData(Peer peer, List<InventoryItem> items) {
        for (InventoryItem item : items) {
            byte[] payload;
            try {
                payload = switch (item.type()) {
                    case InventoryItem.TYPE_BLOCK -> listener.blockByHash(item.hash());
                    case InventoryItem.TYPE_TX -> listener.transactionByHash(item.hash());
                    case InventoryItem.TYPE_ATTESTATION -> listener.attestationByHash(item.hash());
                    default -> null;
                };
            } catch (Exception e) {
                LOG.log(Level.FINE, "lookup for " + inventoryKey(item.type(), item.hash())
                        + " failed: " + e.getMessage());
                continue;
            }
            if (payload == null) {
                continue;
            }
            knownInventory.add(inventoryKey(item.type(), item.hash()));
            P2PMessage response = switch (item.type()) {
                case InventoryItem.TYPE_BLOCK -> P2PMessage.block(payload);
                case InventoryItem.TYPE_TX -> P2PMessage.tx(payload);
                case InventoryItem.TYPE_ATTESTATION -> P2PMessage.attestation(payload);
                default -> null;
            };
            if (response != null) {
                peer.send(response);
            }
        }
    }

    private void receive(Peer peer, int type, byte[] payload) {
        byte[] hash = switch (type) {
            case InventoryItem.TYPE_BLOCK -> hashCodec.blockHash(payload);
            case InventoryItem.TYPE_TX -> hashCodec.transactionHash(payload);
            case InventoryItem.TYPE_ATTESTATION -> hashCodec.attestationHash(payload);
            default -> null;
        };
        if (hash == null) {
            return;
        }
        String key = inventoryKey(type, hash);
        // 2026-12-23 review item 28: never poison the accepted-inventory set
        // with an oversized or listener-rejected payload. Otherwise one bad
        // payload permanently suppresses the later valid object and every
        // re-delivery is dropped as a duplicate.
        if (!payloadWithinCap(type, payload.length)) {
            LOG.log(Level.FINE, "dropping oversized " + key + " (" + payload.length + " bytes)");
            return;
        }
        // Fail closed above the operator-configured frame cap too: the codec
        // rejects such frames on read, but an in-process or replayed payload
        // must not bypass the configured bound either.
        if (config.maxMessageBytes() > 0 && payload.length > config.maxMessageBytes()) {
            LOG.log(Level.FINE, "dropping payload above configured cap " + key
                    + " (" + payload.length + " bytes)");
            return;
        }
        if (knownInventory.contains(key)) {
            return;
        }
        boolean accepted = true;
        try {
            switch (type) {
                case InventoryItem.TYPE_BLOCK -> accepted = listener.onBlock(hash, payload);
                case InventoryItem.TYPE_TX -> accepted = listener.onTransaction(hash, payload);
                case InventoryItem.TYPE_ATTESTATION -> accepted = listener.onAttestation(hash, payload);
                default -> {
                }
            }
        } catch (Exception e) {
            accepted = false;
            LOG.log(Level.WARNING, "listener rejected " + key + ": " + e.getMessage());
        }
        if (type == InventoryItem.TYPE_BLOCK) {
            if (accepted) {
                retryOrphans();
            } else {
                rememberOrphan(key, payload,
                        peer.remoteAddress == null ? "" : peer.remoteAddress.hostString());
            }
        }
        // Multi-hop relay: only an ACCEPTED object is propagated. Relaying a
        // rejected one made every peer re-validate bytes this node already
        // refused, so one sender could fan out arbitrary payloads.
        if (!accepted) {
            return;
        }
        if (knownInventory.size() > KNOWN_INVENTORY_LIMIT) {
            knownInventory.clear();
        }
        knownInventory.add(key);
        P2PMessage inv = P2PMessage.inv(List.of(new InventoryItem(type, hash)));
        for (Peer other : peers) {
            if (other != peer) {
                other.send(inv);
            }
        }
    }

    /**
     * Per-type payload cap applied before hashing/storing/relaying. Blocks are
     * the largest legitimate object: the consensus maximum is
     * {@link NetworkParameters#MAX_REWARD_BLOCK_SIZE} (the largest per-type
     * block limit, for beacons) plus the wire frame envelope allowance. The
     * old fixed 16 MiB cap was below the 20 MiB consensus block limit and
     * silently dropped valid 16-20 MiB blocks on the P2P path.
     */
    private static final int BLOCK_ENVELOPE_ALLOWANCE = P2PCodec.HEADER_SIZE;

    static int maxPayloadBytes(int type) {
        return switch (type) {
            case InventoryItem.TYPE_BLOCK ->
                    NetworkParameters.MAX_REWARD_BLOCK_SIZE + BLOCK_ENVELOPE_ALLOWANCE;
            case InventoryItem.TYPE_TX -> 4 << 20;
            case InventoryItem.TYPE_ATTESTATION -> 64 << 10;
            default -> 0;
        };
    }

    static boolean payloadWithinCap(int type, int length) {
        int cap = maxPayloadBytes(type);
        return cap == 0 || length <= cap;
    }

    private void rememberOrphan(String key, byte[] payload, String sourceIp) {
        if (payload == null || payload.length > ORPHAN_MAX_BYTES) {
            return;
        }
        String ip = sourceIp == null ? "" : sourceIp;
        synchronized (orphanPool) {
            if (orphanPool.containsKey(key)) {
                return;
            }
            while (orphanPool.size() >= ORPHAN_LIMIT
                    || orphanBytes.get() + payload.length > ORPHAN_MAX_BYTES
                    || orphanCountForIp(ip) >= ORPHAN_MAX_PER_IP) {
                boolean perIpFull = orphanCountForIp(ip) >= ORPHAN_MAX_PER_IP;
                String evict = oldestOrphanKey(perIpFull ? ip : null);
                if (evict == null) {
                    // Cannot make room for this payload; keep it out of the pool.
                    if (orphanPool.isEmpty() || orphanBytes.get() + payload.length > ORPHAN_MAX_BYTES) {
                        return;
                    }
                    break;
                }
                removeOrphan(evict);
            }
            Orphan orphan = new Orphan(payload, System.currentTimeMillis(), ip);
            if (orphanPool.putIfAbsent(key, orphan) == null) {
                orphanBytes.addAndGet(payload.length);
                orphanPerIp.computeIfAbsent(ip,
                        ignored -> new java.util.concurrent.atomic.AtomicInteger()).incrementAndGet();
            }
        }
    }

    private int orphanCountForIp(String ip) {
        java.util.concurrent.atomic.AtomicInteger c = orphanPerIp.get(ip);
        return c == null ? 0 : c.get();
    }

    private String oldestOrphanKey(String onlyIp) {
        String oldest = null;
        long oldestTime = Long.MAX_VALUE;
        for (Map.Entry<String, Orphan> entry : orphanPool.entrySet()) {
            if (onlyIp != null && !onlyIp.equals(entry.getValue().sourceIp)) {
                continue;
            }
            if (entry.getValue().receivedAt < oldestTime) {
                oldestTime = entry.getValue().receivedAt;
                oldest = entry.getKey();
            }
        }
        return oldest;
    }

    private void removeOrphan(String key) {
        Orphan removed = orphanPool.remove(key);
        if (removed != null) {
            orphanBytes.addAndGet(-removed.payload.length);
            orphanPerIp.computeIfPresent(removed.sourceIp,
                    (k, v) -> v.decrementAndGet() <= 0 ? null : v);
        }
    }

    /** Re-offer buffered blocks after a new block lands (Bitcoin's orphan pool). */
    private void retryOrphans() {
        if (orphanPool.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        for (Map.Entry<String, Orphan> entry : orphanPool.entrySet()) {
            String key = entry.getKey();
            Orphan orphan = entry.getValue();
            orphan.attempts++;
            if (orphan.attempts > ORPHAN_MAX_ATTEMPTS || now - orphan.receivedAt > ORPHAN_MAX_AGE_MS) {
                synchronized (orphanPool) {
                    if (orphanPool.get(key) == orphan) {
                        removeOrphan(key);
                    }
                }
                continue;
            }
            try {
                byte[] hash = hashCodec.blockHash(orphan.payload);
                if (listener.onBlock(hash, orphan.payload)) {
                    synchronized (orphanPool) {
                        if (orphanPool.get(key) == orphan) {
                            removeOrphan(key);
                        }
                    }
                }
            } catch (Exception e) {
                LOG.log(Level.FINE, "orphan retry failed: " + e.getMessage());
            }
        }
    }

    private static final class Orphan {
        private final byte[] payload;
        private final long receivedAt;
        private final String sourceIp;
        private int attempts;

        private Orphan(byte[] payload, long receivedAt, String sourceIp) {
            this.payload = payload;
            this.receivedAt = receivedAt;
            this.sourceIp = sourceIp;
        }
    }

    /** Connect-backoff state for one address. */
    private static final class Attempt {
        private int failures;
        private volatile long nextAttemptAt;
    }

    private static String inventoryKey(int type, byte[] hash) {
        return type + ":" + HexFormat.of().formatHex(hash);
    }

    private boolean isConnected(NetAddress address) {
        String key = AddrMan.key(address);
        for (Peer peer : peers) {
            if (AddrMan.key(peer.remoteAddress).equals(key)) {
                return true;
            }
        }
        return false;
    }

    private static NetAddress remoteAddress(Socket socket) {
        return NetAddress.ofAddress(socket.getInetAddress(), socket.getPort());
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
        }
    }

    private final class Peer {

        private final Socket socket;
        private final P2PCodec connectionCodec;
        private final VersionMessage version;
        private final NetAddress remoteAddress;
        private final boolean inbound;
        private final BlockingQueue<byte[]> outbox = new ArrayBlockingQueue<>(OUTBOX_CAPACITY);
        private final AtomicBoolean open = new AtomicBoolean(true);
        private final PeerRateLimiter rateLimiter = new PeerRateLimiter();

        private Peer(Socket socket, P2PCodec codec, VersionMessage version,
                NetAddress remoteAddress, boolean inbound) {
            this.socket = socket;
            this.connectionCodec = codec;
            this.version = version;
            this.remoteAddress = remoteAddress;
            this.inbound = inbound;
        }

        private void start() {
            Thread reader = new Thread(this::readLoop, "p2p-reader-" + socket.getPort());
            reader.setDaemon(true);
            reader.start();
            Thread writer = new Thread(this::writeLoop, "p2p-writer-" + socket.getPort());
            writer.setDaemon(true);
            writer.start();
        }

        private void send(P2PMessage message) {
            if (!open.get()) {
                return;
            }
            if (!outbox.offer(connectionCodec.encode(message))) {
                LOG.fine(() -> "outbox full for " + AddrMan.key(remoteAddress) + ", dropping "
                        + message.command());
            }
        }

        private void readLoop() {
            try {
                while (open.get()) {
                    P2PMessage message = connectionCodec.read(socket.getInputStream());
                    if (!rateLimiter.allow(message.command())) {
                        LOG.fine(() -> "rate limit: dropping " + message.command() + " from "
                                + AddrMan.key(remoteAddress));
                        continue;
                    }
                    handle(this, message);
                }
            } catch (P2PProtocolException e) {
                LOG.fine(() -> "protocol error from " + AddrMan.key(remoteAddress) + ": "
                        + e.getMessage());
            } catch (IOException e) {
                LOG.fine(() -> "connection closed: " + AddrMan.key(remoteAddress)
                        + " (" + e.getMessage() + ")");
            } finally {
                close();
            }
        }

        private void writeLoop() {
            try {
                while (open.get()) {
                    byte[] frame = outbox.take();
                    socket.getOutputStream().write(frame);
                    socket.getOutputStream().flush();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (IOException e) {
                LOG.fine(() -> "write failed to " + AddrMan.key(remoteAddress) + ": "
                        + e.getMessage());
            } finally {
                close();
            }
        }

        private void close() {
            if (open.getAndSet(false)) {
                peers.remove(this);
                closeQuietly(socket);
            }
        }
    }
}
