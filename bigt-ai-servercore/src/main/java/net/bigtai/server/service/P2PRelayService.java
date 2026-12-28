package net.bigtai.server.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.TXReward;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.Utils;
import net.bigtai.core.ValidatorPubkeyIndex;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.p2p.node.P2PHashCodec;
import net.bigtai.p2p.node.P2PListener;
import net.bigtai.p2p.node.P2PNode;
import net.bigtai.p2p.node.P2PNodeConfig;
import net.bigtai.p2p.wire.AddrMessage;
import net.bigtai.p2p.wire.ChainMagic;
import net.bigtai.p2p.wire.HeadersMessage;
import net.bigtai.p2p.wire.InventoryItem;
import net.bigtai.p2p.wire.P2PServices;
import net.bigtai.p2p.wire.VersionMessage;
import net.bigtai.p2p.wire.NetAddress;
import net.bigtai.server.service.schedule.BlockPruneService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * Adapts the chain services to the transport-neutral {@link P2PNode}: serves
 * blocks/txs/attestations on {@code getdata}, applies inbound objects through
 * the same service paths as Kafka/gossip, and announces locally-produced ones.
 *
 * <p>This is the Bitcoin-style transport. Kafka remains available as an optional
 * accelerator; this service never requires it and does nothing unless
 * {@code p2p.enabled=true}.</p>
 */
@Service
public class P2PRelayService {

    private static final Logger log = LoggerFactory.getLogger(P2PRelayService.class);
    private static final int RECENT_CACHE_LIMIT = 20_000;

    @Value("${p2p.enabled:false}")
    private boolean enabled;
    @Value("${p2p.port:0}")
    private int port;
    @Value("${p2p.seeds:}")
    private String seeds;
    @Value("${p2p.maxPeers:64}")
    private int maxPeers;
    @Value("${p2p.maxMessageBytes:33554432}")
    private int maxMessageBytes;
    @Value("${p2p.pingIntervalMs:120000}")
    private long pingIntervalMs;
    @Value("${p2p.connectIntervalMs:30000}")
    private long connectIntervalMs;
    @Value("${p2p.userAgent:bigtangle}")
    private String userAgent;
    /** Optional addrman persistence file (empty = in-memory only). */
    @Value("${p2p.addrFile:}")
    private String addrFile;
    /** Re-announce a locally signed vote until it is embedded in a beacon. */
    @Value("${p2p.reannounceMs:30000}")
    private long reannounceMs;
    @Value("${p2p.reannounceMaxMs:600000}")
    private long reannounceMaxMs;
    /** Beacon-first DAG sync driven over the P2P port (HTTP sync still runs). */
    @Value("${p2p.syncEnabled:true}")
    private boolean syncEnabled;
    @Value("${p2p.syncIntervalMs:5000}")
    private long syncIntervalMs;
    @Value("${p2p.syncPeers:2}")
    private int syncPeers;
    @Value("${p2p.syncScan:400}")
    private int syncScan;
    @Value("${p2p.syncRequestTtlMs:30000}")
    private long syncRequestTtlMs;
    /**
     * Per-peer fixed-window snapshot request budget. Over-budget requests are
     * answered with {@code snaprej} code 6 (rate-limited); frame caps come from
     * {@link net.bigtai.state.SnapshotWireCodec} (24 MiB + envelope for
     * snapchnk, 24 MiB + 16 KiB for a single-leaf proof page).
     */
    @Value("${p2p.snapshotRateLimitPerSecondPerPeer:60}")
    private int snapshotRateLimitPerSecondPerPeer;

    @Autowired
    private NetworkParameters networkParameters;
    @Autowired
    private StoreService storeService;
    @Autowired
    private ObjectProvider<BlockService> blockServiceProvider;
    @Autowired
    private ObjectProvider<MempoolService> mempoolServiceProvider;
    @Autowired
    private ObjectProvider<CasperService> casperServiceProvider;

    private final Map<String, byte[]> recentTransactions = new ConcurrentHashMap<>();
    private final Map<String, byte[]> recentAttestations = new ConcurrentHashMap<>();
    private final Map<String, PendingVote> pendingVotes = new ConcurrentHashMap<>();
    private final Map<String, Long> seenVotes = new ConcurrentHashMap<>();
    /**
     * Item 6 (2026-12-19 review): the dedupe set was unbounded. A vote hash
     * stays only long enough to absorb redelivery; entries older than the TTL
     * are evicted, and an overflow clears the set (a re-processed duplicate is
     * harmless: applying a vote is idempotent).
     */
    private static final int MAX_SEEN_VOTES = 100_000;
    private static final long SEEN_VOTE_TTL_MS = 30 * 60_000L;
    private final Map<String, Long> requestedBlocks = new ConcurrentHashMap<>();
    private final Map<String, Long> lastHeaderRequest = new ConcurrentHashMap<>();
    private final BlockingQueue<HeadersMessage.HeaderEntry> headerQueue =
            new LinkedBlockingQueue<>(5000);
    private final BlockingQueue<byte[]> appliedBlocks = new LinkedBlockingQueue<>(5000);
    private volatile P2PNode node;
    private volatile SnapshotServingSource snapshotSource;
    private volatile SnapshotVoteCollector snapshotVoteCollector;
    private volatile SnapshotP2PHandler snapshotHandler;
    private volatile SnapshotLiveReadiness snapshotReadiness;
    private volatile byte[] genesisHash = new byte[32];
    private volatile ScheduledExecutorService reannouncer;
    private volatile ScheduledExecutorService syncExecutor;

    @PostConstruct
    public void start() {
        if (!enabled) {
            log.info("P2P relay disabled (p2p.enabled=false)");
            return;
        }
        if (port <= 0) {
            log.warn("P2P relay enabled but p2p.port is not set — not starting");
            return;
        }
        List<String> seedList = new ArrayList<>();
        if (seeds != null && !seeds.isBlank()) {
            for (String seed : seeds.split(",")) {
                if (!seed.isBlank()) {
                    seedList.add(seed.trim());
                }
            }
        }
        byte[] genesis;
        try {
            genesis = UtilGeneseBlock.createGenesis(networkParameters).getHash().getBytes();
        } catch (Exception e) {
            log.error("P2P relay cannot derive the genesis hash — refusing to start", e);
            return;
        }
        this.genesisHash = genesis;
        int prunedBelow = loadPrunedBelow();
        long services = servicesFor(prunedBelow);
        byte[] consensusDigest = networkParameters.consensusDigest();
        Map<String, byte[]> consensusGroups = networkParameters.consensusParameterGroupDigests();
        P2PNodeConfig config = new P2PNodeConfig(port,
                ChainMagic.forChainId(networkParameters.getChainId()), seedList,
                userAgent, 0, maxPeers, maxMessageBytes, pingIntervalMs, connectIntervalMs,
                genesis, consensusDigest, consensusGroups);
        try {
            SnapshotP2PHandler snapshots = new SnapshotP2PHandler(snapshotSource,
                    snapshotVoteCollector, Math.max(0, snapshotRateLimitPerSecondPerPeer),
                    System::currentTimeMillis);
            snapshots.setReadiness(snapshotReadiness);
            node = new P2PNode(config, new Listener(), new HashCodec(), services, prunedBelow,
                    snapshots);
            node.start();
            this.snapshotHandler = snapshots;
            if (snapshots.servingSnapshot()) {
                node.setSnapshotServing(true);
            }
            loadAddresses();
            refreshCheckpoint();
            reannouncer = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "p2p-vote-reannounce");
                thread.setDaemon(true);
                return thread;
            });
            reannouncer.scheduleWithFixedDelay(this::reannounceLoop, reannounceMs,
                    reannounceMs, TimeUnit.MILLISECONDS);
            if (addrFile != null && !addrFile.isBlank()) {
                reannouncer.scheduleWithFixedDelay(this::persistAddresses, 300_000, 300_000,
                        TimeUnit.MILLISECONDS);
            }
            if (syncEnabled) {
                syncExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, "p2p-dag-sync");
                    thread.setDaemon(true);
                    return thread;
                });
                syncExecutor.scheduleWithFixedDelay(this::syncTick, syncIntervalMs,
                        syncIntervalMs, TimeUnit.MILLISECONDS);
            }
            log.info("P2P relay listening on port {} (chain {}, genesis {})", node.port(),
                    networkParameters.getChainId(),
                    HexFormat.of().formatHex(genesis, 0, 8));
        } catch (IOException e) {
            log.error("P2P relay failed to start on port " + port, e);
            node = null;
        }
    }

    @PreDestroy
    public void stop() {
        persistAddresses();
        ScheduledExecutorService scheduler = reannouncer;
        if (scheduler != null) {
            scheduler.shutdownNow();
            reannouncer = null;
        }
        ScheduledExecutorService sync = syncExecutor;
        if (sync != null) {
            sync.shutdownNow();
            syncExecutor = null;
        }
        P2PNode running = node;
        if (running != null) {
            running.stop();
            node = null;
        }
    }

    public boolean isRunning() {
        return node != null && node.isRunning();
    }

    public int port() {
        return node != null ? node.port() : -1;
    }

    /**
     * Installs (or clears) the verified snapshot serving source and vote
     * collector. NODE_SNAPSHOT is advertised only while a source is installed;
     * clearing the source withdraws the bit and re-dials peers.
     */
    public void installSnapshotSource(SnapshotServingSource source,
            SnapshotVoteCollector voteCollector) {
        this.snapshotSource = source;
        this.snapshotVoteCollector = voteCollector;
        SnapshotP2PHandler handler = snapshotHandler;
        if (handler != null) {
            handler.setSource(source);
            handler.setVoteCollector(voteCollector);
            handler.setReadiness(snapshotReadiness);
        }
        if (voteCollector != null) {
            voteCollector.setReadiness(snapshotReadiness);
        }
        P2PNode running = node;
        if (running != null) {
            running.setSnapshotServing(source != null && handler != null
                    && handler.servingSnapshot());
        }
    }

    public SnapshotP2PHandler snapshotHandler() {
        return snapshotHandler;
    }

    /**
     * Installs the live snapshot readiness gate on the P2P handler and the
     * vote collector. Additive: a null gate disables the check.
     */
    public void setSnapshotReadiness(SnapshotLiveReadiness readiness) {
        this.snapshotReadiness = readiness;
        SnapshotP2PHandler handler = snapshotHandler;
        if (handler != null) {
            handler.setReadiness(readiness);
        }
        SnapshotVoteCollector votes = snapshotVoteCollector;
        if (votes != null) {
            votes.setReadiness(readiness);
        }
    }

    /**
     * Sets or clears the advertised {@code NODE_SNAPSHOT} service bit. The
     * P2PNode still withholds the bit unless the installed handler reports a
     * servable verified snapshot.
     */
    public void setSnapshotServing(boolean serving) {
        P2PNode running = node;
        if (running != null) {
            running.setSnapshotServing(serving);
        }
    }

    /** True while the node advertises {@code NODE_SNAPSHOT}. */
    public boolean isSnapshotServing() {
        P2PNode running = node;
        return running != null && running.isSnapshotServing();
    }

    public void announceBlock(Block block) {
        P2PNode running = node;
        if (running != null && block != null) {
            running.broadcastBlock(block.bitcoinSerialize());
        }
    }

    public void announceTransaction(Transaction tx) {
        P2PNode running = node;
        if (running == null || tx == null) {
            return;
        }
        byte[] bytes = tx.bitcoinSerialize();
        remember(recentTransactions, key(Sha256Hash.hashTwice(bytes)), bytes);
        running.broadcastTransaction(bytes);
    }

    public void announceAttestation(AttestationData attestation) {
        P2PNode running = node;
        if (running == null || attestation == null) {
            return;
        }
        try {
            byte[] bytes = Json.jsonmapper().writeValueAsBytes(attestation);
            String hash = key(Sha256Hash.hashTwice(bytes));
            remember(recentAttestations, hash, bytes);
            pendingVotes.put(hash, new PendingVote(bytes, attestation,
                    System.currentTimeMillis()));
            running.broadcastAttestation(bytes);
        } catch (Exception e) {
            log.debug("attestation announce failed: {}", e.getMessage());
        }
    }

    private record PendingVote(byte[] bytes, AttestationData attestation, long firstSeen) {
    }

    /**
     * A signed vote cannot be re-signed, so keep announcing it until it appears
     * in a confirmed beacon (inclusion is the source of truth), bounded by
     * {@code p2p.reannounceMaxMs}.
     */
    private void reannounceLoop() {
        P2PNode running = node;
        if (running == null || pendingVotes.isEmpty()) {
            return;
        }
        BlockStoreInterface store = null;
        try {
            store = storeService.getStore();
            Map<String, AttestationData> included = CasperService.includedAttestations(
                    store, networkParameters.getSlotsPerEpoch());
            long now = System.currentTimeMillis();
            for (Map.Entry<String, PendingVote> entry : pendingVotes.entrySet()) {
                PendingVote pending = entry.getValue();
                if (now - pending.firstSeen() > reannounceMaxMs
                        || isIncluded(included, pending.attestation())) {
                    pendingVotes.remove(entry.getKey(), pending);
                    continue;
                }
                running.broadcastAttestation(pending.bytes());
            }
        } catch (Exception e) {
            log.debug("vote re-announce failed: {}", e.getMessage());
        } finally {
            close(store);
        }
    }

    private static boolean isIncluded(Map<String, AttestationData> included,
            AttestationData vote) {
        for (AttestationData attestation : included.values()) {
            if (java.util.Arrays.equals(attestation.getValidatorPubkey(),
                    vote.getValidatorPubkey())
                    && attestation.getTargetEpoch() == vote.getTargetEpoch()) {
                return true;
            }
        }
        return false;
    }

    private void refreshCheckpoint() {
        P2PNode running = node;
        if (running == null) {
            return;
        }
        BlockStoreInterface store = null;
        try {
            store = storeService.getStore();
            CasperService.Checkpoint finalized = casperServiceProvider.getObject()
                    .getLastFinalizedCheckpoint(store);
            if (finalized != null) {
                running.setFinalizedCheckpoint(finalized.getEpoch(),
                        finalized.getBlockHash() == null ? new byte[32]
                                : finalized.getBlockHash().getBytes());
            }
            int floor = toAdvertisedPrunedBelow(BlockPruneService.prunedChainLength(store));
            running.updateChainState(servicesFor(floor), floor);
        } catch (Exception e) {
            log.debug("finalized checkpoint refresh failed: {}", e.getMessage());
        } finally {
            close(store);
        }
    }

    /**
     * The persisted prune floor is the only source of {@code prunedBelow}.
     * A floor of 1 (nothing pruned; genesis is kept) means full history.
     */
    static int toAdvertisedPrunedBelow(long persistedFloor) {
        return persistedFloor <= 1 ? 0 : (int) Math.min(Integer.MAX_VALUE, persistedFloor);
    }

    static long servicesFor(int prunedBelow) {
        return prunedBelow > 0 ? P2PServices.NODE_NETWORK_LIMITED : P2PServices.NODE_NETWORK;
    }

    private int loadPrunedBelow() {
        BlockStoreInterface store = null;
        try {
            store = storeService.getStore();
            return toAdvertisedPrunedBelow(BlockPruneService.prunedChainLength(store));
        } catch (Exception e) {
            log.debug("pruned floor read failed: {}", e.getMessage());
            return 0;
        } finally {
            close(store);
        }
    }

    private static void remember(Map<String, byte[]> cache, String key, byte[] bytes) {
        if (cache.size() > RECENT_CACHE_LIMIT) {
            cache.clear();
        }
        cache.put(key, bytes);
    }

    private static String key(byte[] hash) {
        return HexFormat.of().formatHex(hash);
    }

    private void loadAddresses() {
        P2PNode running = node;
        if (running == null || addrFile == null || addrFile.isBlank()) {
            return;
        }
        try {
            if (Files.exists(Path.of(addrFile))) {
                int added = running.importAddresses(Files.readAllLines(Path.of(addrFile)));
                log.info("P2P addrman restored {} address(es) from {}", added, addrFile);
            }
        } catch (Exception e) {
            log.debug("addrman load failed: {}", e.getMessage());
        }
    }

    private void persistAddresses() {
        P2PNode running = node;
        if (running == null || addrFile == null || addrFile.isBlank()) {
            return;
        }
        try {
            Path target = Path.of(addrFile);
            if (target.getParent() != null) {
                Files.createDirectories(target.getParent());
            }
            Path temp = Path.of(target + ".tmp");
            Files.write(temp, running.exportAddresses());
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception e) {
            log.debug("addrman persist failed: {}", e.getMessage());
        }
    }

    /**
     * Beacon-first DAG sync: ask eligible peers for beacon headers from our tip,
     * fetch the beacon blocks, then expand every referenced block (tx inputs,
     * reward references and DAG parents) with {@code getdata}. The HTTP sync in
     * {@link SyncBlockService} stays as the fallback until P7.
     */
    private void syncTick() {
        P2PNode running = node;
        if (running == null) {
            return;
        }
        BlockStoreInterface store = null;
        try {
            store = storeService.getStore();
            int floor = toAdvertisedPrunedBelow(BlockPruneService.prunedChainLength(store));
            running.updateChainState(servicesFor(floor), floor);
            TXReward tip = store.getMaxConfirmedReward();
            long localLength = tip == null ? -1 : tip.getChainLength();
            byte[] locator = tip == null ? genesisHash : tip.getBlockHash().getBytes();
            CasperService.Checkpoint finalized = casperServiceProvider.getObject()
                    .getLastFinalizedCheckpoint(store);
            long finalizedEpoch = finalized == null ? 0 : finalized.getEpoch();
            byte[] finalizedHash = finalized == null || finalized.getBlockHash() == null
                    ? new byte[32] : finalized.getBlockHash().getBytes();

            requestHeadersFromPeers(running, localLength, locator, finalizedEpoch, finalizedHash);

            List<InventoryItem> wanted = new ArrayList<>();
            HeadersMessage.HeaderEntry header;
            while ((header = headerQueue.poll()) != null) {
                requestIfMissing(store, wanted, header.hash());
                requestIfMissing(store, wanted, header.prevHash());
            }
            byte[] applied;
            while ((applied = appliedBlocks.poll()) != null) {
                Block block = store.get(Sha256Hash.wrap(applied));
                if (block != null) {
                    requestReferences(store, block, wanted);
                }
            }
            if (tip != null) {
                scanTipReferences(store, tip, wanted);
            }
            if (!wanted.isEmpty()) {
                running.requestData(wanted);
            }
        } catch (Exception e) {
            log.debug("DAG sync tick failed: {}", e.getMessage());
        } finally {
            close(store);
        }
    }

    private void requestHeadersFromPeers(P2PNode running, long localLength, byte[] locator,
            long finalizedEpoch, byte[] finalizedHash) {
        List<P2PNode.PeerStatus> candidates = running.syncCandidates(
                Math.max(0, localLength), finalizedEpoch, finalizedHash);
        long now = System.currentTimeMillis();
        int sent = 0;
        for (P2PNode.PeerStatus peer : candidates) {
            // Ask every candidate, even when its advertised start height looks
            // caught up. P2PNodeConfig.startHeight is fixed at startup and is
            // currently advertised as 0, so a gated request never fires on a
            // node that already has a tip — exactly the case that needs
            // backfill. The locator makes an up-to-date reply empty and
            // lastHeaderRequest throttles this to one request per peer per
            // 2*syncInterval.
            String key = peerKey(peer);
            Long last = lastHeaderRequest.get(key);
            if (last != null && now - last < syncIntervalMs * 2) {
                continue;
            }
            running.requestHeaders(peer.address(), List.of(locator), new byte[32], 2000);
            lastHeaderRequest.put(key, now);
            if (++sent >= syncPeers) {
                break;
            }
        }
    }

    private void requestIfMissing(BlockStoreInterface store, List<InventoryItem> wanted,
            byte[] hash) {
        if (hash == null || VersionMessage.isZero(hash)) {
            return;
        }
        try {
            if (store.get(Sha256Hash.wrap(hash)) == null) {
                requestBlock(wanted, hash);
            }
        } catch (Exception e) {
            log.debug("block presence check failed: {}", e.getMessage());
        }
    }

    private void scanTipReferences(BlockStoreInterface store, TXReward tip,
            List<InventoryItem> wanted) {
        Sha256Hash cursor = tip.getBlockHash();
        int scanned = 0;
        while (cursor != null && scanned++ < syncScan) {
            try {
                Block block = store.get(cursor);
                if (block == null) {
                    break;
                }
                requestReferences(store, block, wanted);
                cursor = block.getPrevBlockHash();
            } catch (Exception e) {
                log.debug("tip reference scan failed: {}", e.getMessage());
                break;
            }
        }
    }

    private void requestReferences(BlockStoreInterface store, Block block,
            List<InventoryItem> wanted) {
        for (Sha256Hash reference : requiredBlocks(block)) {
            try {
                if (store.get(reference) == null) {
                    requestBlock(wanted, reference.getBytes());
                }
            } catch (Exception e) {
                log.debug("reference presence check failed: {}", e.getMessage());
            }
        }
    }

    private void requestBlock(List<InventoryItem> wanted, byte[] hash) {
        String key = HexFormat.of().formatHex(hash);
        long now = System.currentTimeMillis();
        Long last = requestedBlocks.get(key);
        if (last != null && now - last < syncRequestTtlMs) {
            return;
        }
        requestedBlocks.put(key, now);
        if (requestedBlocks.size() > 50_000) {
            requestedBlocks.clear();
        }
        wanted.add(new InventoryItem(InventoryItem.TYPE_BLOCK, hash));
    }

    /** DAG edges of one block: tx input blocks, beacon refs and DAG parents. */
    private static Set<Sha256Hash> requiredBlocks(Block block) {
        Set<Sha256Hash> refs = new HashSet<>();
        add(refs, block.getPrevBlockHash());
        add(refs, block.getPrevBranchBlockHash());
        List<Transaction> transactions = block.getTransactions();
        for (int i = 0; i < transactions.size(); i++) {
            Transaction tx = transactions.get(i);
            if (!tx.isCoinBase()) {
                for (TransactionInput input : tx.getInputs()) {
                    add(refs, input.getOutpoint().getBlockHash());
                }
            }
            if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON && i == 0) {
                try {
                    RewardInfo reward = new RewardInfo().parseChecked(tx.getData());
                    add(refs, reward.getPrevRewardHash());
                    if (reward.getBlocks() != null) {
                        refs.addAll(reward.getBlocks());
                    }
                } catch (Exception e) {
                    // A malformed beacon will fail verification; do not expand.
                }
            }
        }
        return refs;
    }

    private static void add(Set<Sha256Hash> refs, Sha256Hash hash) {
        if (hash != null && !Sha256Hash.ZERO_HASH.equals(hash)) {
            refs.add(hash);
        }
    }

    private static String peerKey(P2PNode.PeerStatus peer) {
        return peer.address().hostString() + ":" + peer.address().port();
    }

    /**
     * 2026-12-20 item 18: the signed content of a vote. Includes the signature
     * so a forged copy (same message hash) cannot suppress or replace the real
     * one, and every byte/JSON variant of one vote maps to the same key.
     */
    static String signedVoteKey(AttestationData att) {
        if (att == null || att.getMessageHash() == null || !att.withinByteBounds()) {
            return null;
        }
        byte[] signature = att.getSignature();
        // Hash the signature instead of embedding it in hex: an oversized
        // signature must not create an oversized dedupe key, while a forged
        // copy still hashes to a different key.
        return att.getMessageHash().toString() + ":"
                + net.bigtai.core.Sha256Hash.of(signature == null ? new byte[0] : signature);
    }

    private final class Listener implements P2PListener {

        @Override
        public byte[] blockByHash(byte[] hash) {
            BlockStoreInterface store = null;
            try {
                store = storeService.getStore();
                Block block = blockServiceProvider.getObject()
                        .getBlock(Sha256Hash.wrap(hash), store);
                return block == null ? null : block.bitcoinSerialize();
            } catch (Exception e) {
                log.debug("p2p block lookup failed: {}", e.getMessage());
                return null;
            } finally {
                close(store);
            }
        }

        @Override
        public byte[] transactionByHash(byte[] hash) {
            return recentTransactions.get(key(hash));
        }

        @Override
        public byte[] attestationByHash(byte[] hash) {
            return recentAttestations.get(key(hash));
        }

        @Override
        public boolean onBlock(byte[] hash, byte[] bytes) {
            try {
                Block block = networkParameters.getDefaultSerializer().makeBlock(bytes);
                boolean accepted = blockServiceProvider.getObject()
                        .addConnectedFromGossip(block).isPresent();
                if (accepted) {
                    appliedBlocks.offer(hash);
                    refreshCheckpoint();
                }
                return accepted;
            } catch (Exception e) {
                log.debug("p2p block apply failed: {}", e.getMessage());
                return false;
            }
        }

        @Override
        public boolean onTransaction(byte[] hash, byte[] bytes) {
            try {
                Transaction tx = networkParameters.getDefaultSerializer().makeTransaction(bytes);
                mempoolServiceProvider.getObject().submitTransaction(tx);
                // Item 6 (2026-12-19 review): remember only an ACCEPTED object.
                // Caching before validation advertised and re-served bytes this
                // node had refused.
                remember(recentTransactions, key(hash), bytes);
                return true;
            } catch (Exception e) {
                log.debug("p2p tx apply failed: {}", e.getMessage());
                return false;
            }
        }

        @Override
        public boolean onAttestation(byte[] hash, byte[] bytes) {
            BlockStoreInterface store = null;
            String voteKey = null;
            try {
                // Item 6: parse BEFORE caching. The old order remembered every
                // delivery, including malformed and foreign votes.
                AttestationData attestation = Json.jsonmapper()
                        .readValue(bytes, AttestationData.class);

                // CHEAP CHECKS BEFORE ML-DSA VERIFICATION (~ms per signature):
                // known validator, epoch window, not already seen.
                //
                // 2026-12-20 review item 18: dedup on the SIGNED CONTENT, not the
                // raw JSON/frame bytes. Every byte variant of one vote used to be
                // a new object, and a forged copy could be cached/relayed. The
                // message hash alone is not enough (a forged copy shares it), so
                // include the signature bytes exactly like AttestationStreamHandler.
                if (attestation.getMessageHash() == null) {
                    return false;
                }
                voteKey = signedVoteKey(attestation);
                if (voteKey == null) {
                    return false;
                }
                if (seenVotes.putIfAbsent(voteKey, System.currentTimeMillis()) != null) {
                    return false;
                }
                evictSeenVotes(System.currentTimeMillis());
                store = storeService.getStore();
                // processVote now reports acceptance: a garbage/unauthenticated
                // vote used to be cached and relayed as if it were valid.
                // No node-local membership, schedule or chain-tip window gate
                // here: a relay whose stake/tip view lags must not drop a valid
                // vote that a peer will accept; processVote owns the balanced
                // schedule and chain-context validation.
                if (!casperServiceProvider.getObject().processVote(attestation, store)) {
                    seenVotes.remove(voteKey);
                    return false;
                }
                remember(recentAttestations, key(hash), bytes);
                refreshCheckpoint();
                return true;
            } catch (Exception e) {
                if (voteKey != null) {
                    seenVotes.remove(voteKey);
                }
                log.debug("p2p attestation apply failed: {}", e.getMessage());
                return false;
            } finally {
                close(store);
            }
        }

        /** Item 6: bound the vote dedupe set by age, and clear it if it still overflows. */
        private void evictSeenVotes(long now) {
            if (seenVotes.size() <= MAX_SEEN_VOTES) {
                return;
            }
            seenVotes.entrySet().removeIf(e -> now - e.getValue() > SEEN_VOTE_TTL_MS);
            if (seenVotes.size() > MAX_SEEN_VOTES) {
                seenVotes.clear();
            }
        }

        @Override
        public List<HeadersMessage.HeaderEntry> beaconHeadersAfter(byte[] locator, byte[] stop,
                int max) {
            BlockStoreInterface store = null;
            try {
                store = storeService.getStore();
                TXReward tip = store.getMaxConfirmedReward();
                if (tip == null) {
                    return List.of();
                }
                List<HeadersMessage.HeaderEntry> out = new ArrayList<>();
                Sha256Hash cursor = tip.getBlockHash();
                while (cursor != null && out.size() < max) {
                    if (java.util.Arrays.equals(cursor.getBytes(), locator)) {
                        break;
                    }
                    Block block = store.get(cursor);
                    if (block == null) {
                        break;
                    }
                    out.add(new HeadersMessage.HeaderEntry(block.getHash().getBytes(),
                            block.getPrevBlockHash().getBytes(), block.getHeight(),
                            block.getBlockType().ordinal()));
                    if (java.util.Arrays.equals(block.getHash().getBytes(), stop)) {
                        break;
                    }
                    cursor = block.getPrevBlockHash();
                }
                Collections.reverse(out);
                return out;
            } catch (Exception e) {
                log.debug("beacon header lookup failed: {}", e.getMessage());
                return List.of();
            } finally {
                close(store);
            }
        }

        @Override
        public void onHeaders(List<HeadersMessage.HeaderEntry> headers) {
            for (HeadersMessage.HeaderEntry header : headers) {
                if (!headerQueue.offer(header)) {
                    log.debug("beacon header queue full; dropping {}", header.height());
                }
            }
        }

        @Override
        public List<AddrMessage.AddrEntry> addresses() {
            return List.of();
        }

        @Override
        public void onPeerConnected(NetAddress address, boolean inbound) {
            log.info("P2P peer {}:{} ({})", address.hostString(), address.port(),
                    inbound ? "inbound" : "outbound");
        }
    }

    private static void close(BlockStoreInterface store) {
        if (store != null) {
            try {
                store.close();
            } catch (Exception ignored) {
            }
        }
    }

    private final class HashCodec implements P2PHashCodec {

        @Override
        public byte[] blockHash(byte[] blockBytes) {
            try {
                return networkParameters.getDefaultSerializer().makeBlock(blockBytes)
                        .getHash().getBytes();
            } catch (Exception e) {
                return Sha256Hash.hashTwice(blockBytes);
            }
        }

        @Override
        public byte[] transactionHash(byte[] transactionBytes) {
            try {
                return networkParameters.getDefaultSerializer().makeTransaction(transactionBytes)
                        .getHash().getBytes();
            } catch (Exception e) {
                return Sha256Hash.hashTwice(transactionBytes);
            }
        }
    }

}
