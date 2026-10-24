package net.bigtangle.server.service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import net.bigtangle.core.AttestationData;
import net.bigtangle.core.Block;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.p2p.node.P2PHashCodec;
import net.bigtangle.p2p.node.P2PListener;
import net.bigtangle.p2p.node.P2PNode;
import net.bigtangle.p2p.node.P2PNodeConfig;
import net.bigtangle.p2p.wire.AddrMessage;
import net.bigtangle.p2p.wire.ChainMagic;
import net.bigtangle.p2p.wire.NetAddress;
import net.bigtangle.store.BlockStoreInterface;
import net.bigtangle.utils.Json;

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
    private volatile P2PNode node;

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
        byte[] genesisHash;
        try {
            genesisHash = UtilGeneseBlock.createGenesis(networkParameters).getHash().getBytes();
        } catch (Exception e) {
            log.error("P2P relay cannot derive the genesis hash — refusing to start", e);
            return;
        }
        P2PNodeConfig config = new P2PNodeConfig(port,
                ChainMagic.forChainId(networkParameters.getChainId()), seedList,
                userAgent, 0, maxPeers, maxMessageBytes, pingIntervalMs, connectIntervalMs,
                genesisHash);
        try {
            node = new P2PNode(config, new Listener(), new HashCodec());
            node.start();
            log.info("P2P relay listening on port {} (chain {}, genesis {})", node.port(),
                    networkParameters.getChainId(),
                    HexFormat.of().formatHex(genesisHash, 0, 8));
        } catch (IOException e) {
            log.error("P2P relay failed to start on port " + port, e);
            node = null;
        }
    }

    @PreDestroy
    public void stop() {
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
            remember(recentAttestations, key(Sha256Hash.hashTwice(bytes)), bytes);
            running.broadcastAttestation(bytes);
        } catch (Exception e) {
            log.debug("attestation announce failed: {}", e.getMessage());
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
                return blockServiceProvider.getObject().addConnectedFromGossip(block).isPresent();
            } catch (Exception e) {
                log.debug("p2p block apply failed: {}", e.getMessage());
                return false;
            }
        }

        @Override
        public void onTransaction(byte[] hash, byte[] bytes) {
            try {
                Transaction tx = networkParameters.getDefaultSerializer().makeTransaction(bytes);
                remember(recentTransactions, key(hash), bytes);
                mempoolServiceProvider.getObject().submitTransaction(tx);
            } catch (Exception e) {
                log.debug("p2p tx apply failed: {}", e.getMessage());
            }
        }

        @Override
        public void onAttestation(byte[] hash, byte[] bytes) {
            BlockStoreInterface store = null;
            try {
                remember(recentAttestations, key(hash), bytes);
                AttestationData attestation = Json.jsonmapper()
                        .readValue(bytes, AttestationData.class);
                store = storeService.getStore();
                casperServiceProvider.getObject().processVote(attestation, store);
            } catch (Exception e) {
                log.debug("p2p attestation apply failed: {}", e.getMessage());
            } finally {
                close(store);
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
