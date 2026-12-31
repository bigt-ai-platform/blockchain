package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import net.bigtai.bridge.lightclient.BridgeCheckpointCertificate;
import net.bigtai.bridge.lightclient.BridgeLightClientState;
import net.bigtai.bridge.lightclient.BridgeLightClientStore;
import net.bigtai.bridge.lightclient.BridgeProofService;
import net.bigtai.bridge.lightclient.ValidatorSetSnapshot;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BitcoinSerializer;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.BlockSaveService;
import net.bigtai.server.service.CacheBlockPrototypeService;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * N3 (2026-12-25 review): L0 endpoints are untrusted availability relays. A
 * lying first endpoint must not stop anchor posting when a later endpoint
 * offers a state from which locally persisted certificates can advance.
 */
class AnchorL0StateFailoverTest {

    private static final class FakeBlockSaveService extends BlockSaveService {
        final List<Block> saved = new ArrayList<>();

        @Override
        public void saveBlockPermissive(Block block, BlockStoreInterface store) {
            saved.add(block);
        }
    }

    private static final class FakeBlockPrototype extends CacheBlockPrototypeService {
        private final TestParams params;
        private int nonce;

        FakeBlockPrototype(TestParams params) {
            this.params = params;
        }

        @Override
        public Block getBlockPrototype(BlockStoreInterface store) {
            return Block.setBlock7(params,
                    Sha256Hash.of(("n3-prev-" + (++nonce)).getBytes()),
                    Sha256Hash.of(("n3-branch-" + nonce).getBytes()),
                    BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        }
    }

    private static final class FakeCacheBlockService extends CacheBlockService {
        TXReward maxReward;

        @Override
        public TXReward getMaxConfirmedReward(BlockStoreInterface store) {
            return maxReward;
        }
    }

    private static final class L0Endpoint implements AutoCloseable {
        final HttpServer server;
        final AtomicInteger stateRequests = new AtomicInteger();
        final AtomicInteger anchorPosts = new AtomicInteger();
        final AtomicInteger remainingFailures = new AtomicInteger();
        final List<byte[]> postedBodies = new CopyOnWriteArrayList<>();

        L0Endpoint(BridgeLightClientState state) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            byte[] stateBytes = state == null ? null : BridgeLightClientStore.encode(state);
            server.createContext("/getBridgeState", exchange -> {
                stateRequests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                byte[] response = stateBytes == null
                        ? Json.jsonmapper().writeValueAsBytes(Map.of("errorcode", 500))
                        : Json.jsonmapper().writeValueAsBytes(Map.of(
                                "dataHex", Utils.HEX.encode(stateBytes)));
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            server.createContext("/batchBlock", exchange -> {
                anchorPosts.incrementAndGet();
                postedBodies.add(exchange.getRequestBody().readAllBytes());
                if (remainingFailures.get() > 0 && remainingFailures.getAndDecrement() > 0) {
                    exchange.sendResponseHeaders(500, 0);
                    exchange.close();
                    return;
                }
                byte[] response = "{}".getBytes();
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            server.start();
        }

        L0Endpoint(List<BridgeLightClientState> states) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            byte[] statesBytes = states == null ? null
                    : BridgeLightClientStore.encodeStateList(states);
            server.createContext("/getBridgeStates", exchange -> {
                stateRequests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                byte[] response = statesBytes == null
                        ? Json.jsonmapper().writeValueAsBytes(Map.of("errorcode", 404))
                        : Json.jsonmapper().writeValueAsBytes(Map.of(
                                "dataHex", Utils.HEX.encode(statesBytes)));
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            server.createContext("/batchBlock", exchange -> {
                anchorPosts.incrementAndGet();
                postedBodies.add(exchange.getRequestBody().readAllBytes());
                if (remainingFailures.get() > 0 && remainingFailures.getAndDecrement() > 0) {
                    exchange.sendResponseHeaders(500, 0);
                    exchange.close();
                    return;
                }
                byte[] response = "{}".getBytes();
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            server.start();
        }

        String base() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static BridgeCheckpointCertificate cert(String chainId, long prevEpoch,
            Sha256Hash prevCheckpoint, long epoch, Sha256Hash checkpoint, Sha256Hash root,
            ValidatorSetSnapshot set, PQKey signer) {
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(chainId, prevEpoch,
                prevCheckpoint, epoch, checkpoint, set.getHash(), root);
        return new BridgeCheckpointCertificate(chainId, prevEpoch, prevCheckpoint, epoch,
                checkpoint, set.getHash(), root, set,
                List.of(new BridgeCheckpointCertificate.Signature(signer.getPubKey(),
                        signer.sign(digest).serialize())));
    }

    private static LayerAnchor anchorFrom(NetworkParameters params, byte[] body)
            throws Exception {
        Block block = Block.setBlock5(params, body, 0,
                new BitcoinSerializer(params, false), body.length);
        return LayerAnchor.parseCanonical(block.getTransactions().get(0).getData());
    }

    private static Block boundaryBlock(TestParams params, long chainlength,
            Sha256Hash prevReward, String tag) {
        Block b = Block.setBlock7(params, Sha256Hash.of((tag + "-prev").getBytes()),
                Sha256Hash.of((tag + "-branch").getBytes()),
                BlockType.BLOCKTYPE_BEACON.name(), chainlength, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("RewardInfo");
        tx.setData(new RewardInfo(prevReward, new HashSet<>(), chainlength).toByteArray());
        b.addTransaction(tx);
        b.invalidateTransactionHashes();
        return b;
    }

    private static byte[] confirmDelta() throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeInt(1);
        out.write(new byte[32]); // NO_PARENT
        out.writeInt(0);
        out.flush();
        return baos.toByteArray();
    }

    private static BlockStoreInterface store(TestParams params, Map<Sha256Hash, Block> blocks,
            Map<String, byte[]> pos, Map<Long, TXReward> rewards, List<StakeRecord> active) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                AnchorL0StateFailoverTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    String name = method.getName();
                    switch (name) {
                        case "get":
                            return blocks.get(args[0]);
                        case "getPosState":
                            return pos.get(args[0] + "\u0000" + args[1]);
                        case "savePosState": {
                            byte[] value = (byte[]) args[2];
                            pos.put(args[0] + "\u0000" + args[1],
                                    value == null ? null : java.util.Arrays.copyOf(value, value.length));
                            return null;
                        }
                        case "deletePosState":
                            pos.remove(args[0] + "\u0000" + args[1]);
                            return null;
                        case "getPosStateByServicePrefix": {
                            String service = (String) args[0];
                            String prefix = (String) args[1];
                            Map<String, byte[]> out = new HashMap<>();
                            for (Map.Entry<String, byte[]> entry : pos.entrySet()) {
                                String key = entry.getKey();
                                int sep = key.indexOf('\u0000');
                                if (sep <= 0) {
                                    continue;
                                }
                                String svc = key.substring(0, sep);
                                String k = key.substring(sep + 1);
                                if (svc.equals(service) && k.startsWith(prefix)) {
                                    out.put(k, entry.getValue());
                                }
                            }
                            return out;
                        }
                        case "getRewardConfirmedAtHeight":
                            return rewards.get(args[0]);
                        case "getActiveStakeDepositsOnAncestryAtPosition":
                            return active;
                        case "getBlocksInChainlengthInterval":
                            return new ArrayList<Sha256Hash>();
                        case "getAllAnchors":
                            return new ArrayList<net.bigtai.server.data.AnchorRecord>();
                        case "getParams":
                            return params;
                        default:
                            if (method.getReturnType() == boolean.class) {
                                return false;
                            }
                            if (method.getReturnType() == long.class) {
                                return -1L;
                            }
                            if (method.getReturnType() == int.class) {
                                return 0;
                            }
                            return null;
                    }
                });
    }

    @Test
    void lyingFirstStateIsSkippedAndHonestSecondStateStillPostsTheAnchor() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        params.setSlotsPerEpoch(32L);
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        String chainId = params.getChainId();
        Block cp0Block = boundaryBlock(params, 0L, Sha256Hash.ZERO_HASH, "n3-cp0");
        Block cp1Block = boundaryBlock(params, 32L, cp0Block.getHash(), "n3-cp1");
        Block cp2Block = boundaryBlock(params, 64L, cp1Block.getHash(), "n3-cp2");
        Block tipBlock = boundaryBlock(params, 65L, cp2Block.getHash(), "n3-tip");
        // A checkpoint IS the reward block at that boundary chainlength.
        Sha256Hash cp0 = cp0Block.getHash();
        Sha256Hash cp1 = cp1Block.getHash();
        Sha256Hash cp2 = cp2Block.getHash();
        Sha256Hash cp3 = Sha256Hash.of("n3-cp3".getBytes());
        Sha256Hash r0 = Sha256Hash.ZERO_HASH;
        Sha256Hash r1 = MerkleProof.computeRoot(List.of(cp1));
        Sha256Hash r2 = MerkleProof.computeRoot(List.of(cp2));
        Sha256Hash r3 = MerkleProof.computeRoot(List.of(cp3));
        params.setBridgeBootstrapStates(Map.of(chainId,
                "0:" + cp0 + ":" + Utils.HEX.encode(set.toByteArray())));

        // Saved link certificates 0->1->2->3 let the honest candidate (0/cp0)
        // advance and finalize epoch 2 within the proof budget.
        BridgeCheckpointCertificate c01 = cert(chainId, 0, cp0, 1, cp1, r1, set, validator);
        BridgeCheckpointCertificate c12 = cert(chainId, 1, cp1, 2, cp2, r2, set, validator);
        BridgeCheckpointCertificate c23 = cert(chainId, 2, cp2, 3, cp3, r3, set, validator);
        Map<String, byte[]> pos = new HashMap<>();
        for (BridgeCheckpointCertificate c : List.of(c01, c12, c23)) {
            String key = "link_" + chainId + ":"
                    + c.getPreviousEpoch() + ":" + c.getPreviousCheckpointHash() + ":"
                    + c.getEpoch() + ":" + c.getBlockHash();
            pos.put(BridgeProofService.CERTIFICATE_SERVICE + "\u0000" + key, c.toByteArray());
        }

        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(cp0Block.getHash(), cp0Block);
        blocks.put(cp1Block.getHash(), cp1Block);
        blocks.put(cp2Block.getHash(), cp2Block);
        blocks.put(tipBlock.getHash(), tipBlock);
        Map<Long, TXReward> rewards = new HashMap<>();
        rewards.put(32L, reward(cp1Block.getHash(), 32L));
        rewards.put(64L, reward(cp2Block.getHash(), 64L));
        rewards.put(0L, reward(cp0Block.getHash(), 0L));
        // The delta row makes the epoch-2 confirmed-root derivation exact and
        // independent of a full reward-ancestry walk.
        pos.put("bridge_confirm\u0000c|" + Utils.HEX.encode(cp2Block.getHash().getBytes()),
                confirmDelta());
        // Durable ancestry checkpoint: tip block at chainlength 65 finalized
        // epoch 2 (boundary = cp2 at chainlength 64).
        String fold = "V|2\nH|" + tipBlock.getHash() + "|65|2|2|1\nG|1\n";
        pos.put("ancckpt\u0000fold_" + Utils.HEX.encode(tipBlock.getHash().getBytes()),
                fold.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        List<StakeRecord> active = List.of(new StakeRecord(validator.getPubKey(),
                BigInteger.TEN, new byte[32]));
        BlockStoreInterface store = store(params, blocks, pos, rewards, active);

        BridgeLightClientState lying = new BridgeLightClientState(chainId, 5000,
                Sha256Hash.of("lying-state".getBytes()),
                Sha256Hash.of("lying-root".getBytes()), set);
        BridgeLightClientState honest = new BridgeLightClientState(chainId, 0, cp0, r0, set);
        try (L0Endpoint bad = new L0Endpoint(lying);
                L0Endpoint good = new L0Endpoint(honest)) {
            AnchorConfiguration anchorConfig = new AnchorConfiguration();
            anchorConfig.setActive(true);
            anchorConfig.setL0Urls(List.of(bad.base(), good.base()));
            FakeCacheBlockService cache = new FakeCacheBlockService();
            cache.maxReward = reward(tipBlock.getHash(), 65L);
            FakeBlockSaveService saver = new FakeBlockSaveService();
            AnchorService service = new AnchorService();
            set(service, "anchorConfiguration", anchorConfig);
            set(service, "networkParameters", params);
            set(service, "cacheBlockService", cache);
            set(service, "blockSaveService", saver);
            set(service, "cacheBlockPrototypeService", new FakeBlockPrototype(params));

            service.postAnchor(store);

            assertTrue(saver.saved.isEmpty(),
                    "light-client anchors must be posted straight to L0, not saved on L1");
            assertEquals(1, good.postedBodies.size(),
                    "an unusable lying first state must not stop the honest state from posting");
            LayerAnchor anchor = anchorFrom(params, good.postedBodies.get(0));
            assertEquals(2L, anchor.getCheckpointEpoch());
            assertEquals(cp2Block.getHash(), anchor.getL1RewardHeadHash());
            assertEquals(3, anchor.getCertificates().size());
            assertEquals(c01.getEpoch(), anchor.getCertificates().get(0).getEpoch());
            assertTrue(bad.stateRequests.get() >= 1, "the lying endpoint was queried");
            assertTrue(good.stateRequests.get() >= 1, "the honest endpoint was queried");
            assertEquals(1, good.anchorPosts.get(),
                    "N3: every endpoint must receive the anchor independently; a lying first "
                            + "endpoint answering 200 {} must not swallow it");
            assertTrue(bad.anchorPosts.get() >= 1, "the lying first endpoint was also attempted");
        }
    }

    @Test
    void staleFirstStateStillOffersTheHonestStateAnchor() throws Exception {
        Scenario s = scenario();
        BridgeLightClientState stale = new BridgeLightClientState(s.chainId(), 0,
                s.cp0Block().getHash(), Sha256Hash.ZERO_HASH, s.set());
        BridgeLightClientState honest = new BridgeLightClientState(s.chainId(), 2,
                s.cp2Block().getHash(), s.root2(), s.set());
        try (L0Endpoint staleEndpoint = new L0Endpoint(stale);
                L0Endpoint honestEndpoint = new L0Endpoint(honest)) {
            AnchorService service = service(s,
                    List.of(staleEndpoint.base(), honestEndpoint.base()));

            service.postAnchor(s.store());

            assertEquals(2, honestEndpoint.postedBodies.size(),
                    "N3: a stale first state and the honest state each get an anchor plan");
            LayerAnchor first = anchorFrom(s.params(), honestEndpoint.postedBodies.get(0));
            LayerAnchor second = anchorFrom(s.params(), honestEndpoint.postedBodies.get(1));
            assertEquals(0L, first.getCertificates().get(0).getPreviousEpoch(),
                    "first anchor starts from the stale first state");
            assertEquals(2L, second.getCertificates().get(0).getPreviousEpoch(),
                    "second anchor starts from the honest newer state");
            assertEquals(3L, first.getCheckpointEpoch());
            assertEquals(3L, second.getCheckpointEpoch());
            assertEquals(2, honestEndpoint.anchorPosts.get(),
                    "both independently built anchors reached the honest endpoint");
        }
    }

    @Test
    void tooNewFirstStateStillOffersTheHonestStateAnchor() throws Exception {
        Scenario s = scenario();
        BridgeLightClientState tooNew = new BridgeLightClientState(s.chainId(), 3,
                s.cp3Block().getHash(), s.root3(), s.set());
        BridgeLightClientState honest = new BridgeLightClientState(s.chainId(), 2,
                s.cp2Block().getHash(), s.root2(), s.set());
        try (L0Endpoint newEndpoint = new L0Endpoint(tooNew);
                L0Endpoint honestEndpoint = new L0Endpoint(honest)) {
            AnchorService service = service(s,
                    List.of(newEndpoint.base(), honestEndpoint.base()));

            service.postAnchor(s.store());

            assertEquals(2, honestEndpoint.postedBodies.size(),
                    "N3: a real but too-new checkpoint and the honest state each get an anchor plan");
            LayerAnchor first = anchorFrom(s.params(), honestEndpoint.postedBodies.get(0));
            LayerAnchor second = anchorFrom(s.params(), honestEndpoint.postedBodies.get(1));
            assertEquals(3L, first.getCertificates().get(0).getPreviousEpoch(),
                    "first anchor starts from the too-new checkpoint");
            assertEquals(2L, second.getCertificates().get(0).getPreviousEpoch(),
                    "second anchor starts from the honest state L0 can extend");
            assertEquals(2, honestEndpoint.anchorPosts.get(),
                    "both independently built anchors reached the honest endpoint");
        }
    }

    @Test
    void honestEndpointStateListCreatesOneAnchorPerTargetCheckpoint() throws Exception {
        Scenario s = scenario();
        List<BridgeLightClientState> states = List.of(
                new BridgeLightClientState(s.chainId(), 4, s.cp3Block().getHash(),
                        Sha256Hash.of("n3-dedupe-cp4".getBytes()), s.set()),
                new BridgeLightClientState(s.chainId(), 3, s.cp3Block().getHash(),
                        s.root3(), s.set()),
                new BridgeLightClientState(s.chainId(), 2, s.cp2Block().getHash(),
                        s.root2(), s.set()),
                new BridgeLightClientState(s.chainId(), 1, s.cp1Block().getHash(),
                        MerkleProof.computeRoot(List.of(s.cp1Block().getHash())), s.set()));
        // Keep only states whose checkpoints exist in the locally persisted
        // certificate chain (the epoch-4 synthetic checkpoint is unusable).
        try (L0Endpoint honest = new L0Endpoint(states)) {
            AnchorService service = service(s, List.of(honest.base()));
            service.postAnchor(s.store());
            assertEquals(1, honest.postedBodies.size(),
                    "all historical states converge on one target checkpoint and must "
                            + "not create one anchor each");
            assertEquals(1, honest.anchorPosts.get());
        }
    }

    @Test
    void oversizedEndpointStateListIsIgnoredAndHonestEndpointStillPosts() throws Exception {
        Scenario s = scenario();
        List<BridgeLightClientState> oversized = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            oversized.add(new BridgeLightClientState(s.chainId(), i,
                    i == 0 ? s.cp0Block().getHash()
                            : Sha256Hash.of(("n3-oversize-" + i).getBytes()),
                    Sha256Hash.of(("n3-oversize-root-" + i).getBytes()), s.set()));
        }
        BridgeLightClientState honestState = new BridgeLightClientState(s.chainId(), 2,
                s.cp2Block().getHash(), s.root2(), s.set());
        try (L0Endpoint oversizedEndpoint = new L0Endpoint(oversized);
                L0Endpoint honest = new L0Endpoint(honestState)) {
            AnchorService service = service(s,
                    List.of(oversizedEndpoint.base(), honest.base()));
            service.postAnchor(s.store());
            assertEquals(1, honest.postedBodies.size(),
                    "an oversized state list from one endpoint must not consume the plan budget");
            assertEquals(1, honest.anchorPosts.get(),
                    "the honest endpoint still receives the anchor");
        }
    }

    private record Scenario(TestParams params, String chainId, ValidatorSetSnapshot set,
            PQKey validator, Block cp0Block, Block cp1Block, Block cp2Block, Block cp3Block,
            Sha256Hash root2, Sha256Hash root3, BlockStoreInterface store,
            TXReward tipReward, FakeBlockSaveService saver,
            Map<Sha256Hash, Block> blocks, Map<String, byte[]> pos) {
    }

    private static Scenario scenario() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        params.setSlotsPerEpoch(32L);
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        String chainId = params.getChainId();
        Block cp0Block = boundaryBlock(params, 0L, Sha256Hash.ZERO_HASH, "n3-sc-cp0");
        Block cp1Block = boundaryBlock(params, 32L, cp0Block.getHash(), "n3-sc-cp1");
        Block cp2Block = boundaryBlock(params, 64L, cp1Block.getHash(), "n3-sc-cp2");
        Block cp3Block = boundaryBlock(params, 96L, cp2Block.getHash(), "n3-sc-cp3");
        Block tipBlock = boundaryBlock(params, 97L, cp3Block.getHash(), "n3-sc-tip");
        Sha256Hash cp0 = cp0Block.getHash();
        Sha256Hash cp1 = cp1Block.getHash();
        Sha256Hash cp2 = cp2Block.getHash();
        Sha256Hash cp3 = cp3Block.getHash();
        Sha256Hash cp4 = Sha256Hash.of("n3-sc-cp4".getBytes());
        Sha256Hash root1 = MerkleProof.computeRoot(List.of(cp1));
        Sha256Hash root2 = MerkleProof.computeRoot(List.of(cp2));
        Sha256Hash root3 = MerkleProof.computeRoot(List.of(cp3));
        Sha256Hash root4 = MerkleProof.computeRoot(List.of(cp4));
        params.setBridgeBootstrapStates(Map.of(chainId,
                "0:" + cp0 + ":" + Utils.HEX.encode(set.toByteArray())));
        BridgeCheckpointCertificate c01 = cert(chainId, 0, cp0, 1, cp1, root1, set, validator);
        BridgeCheckpointCertificate c12 = cert(chainId, 1, cp1, 2, cp2, root2, set, validator);
        BridgeCheckpointCertificate c23 = cert(chainId, 2, cp2, 3, cp3, root3, set, validator);
        BridgeCheckpointCertificate c34 = cert(chainId, 3, cp3, 4, cp4, root4, set, validator);
        Map<String, byte[]> pos = new HashMap<>();
        for (BridgeCheckpointCertificate c : List.of(c01, c12, c23, c34)) {
            String key = "link_" + chainId + ":"
                    + c.getPreviousEpoch() + ":" + c.getPreviousCheckpointHash() + ":"
                    + c.getEpoch() + ":" + c.getBlockHash();
            pos.put(BridgeProofService.CERTIFICATE_SERVICE + "\u0000" + key, c.toByteArray());
        }
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(cp0Block.getHash(), cp0Block);
        blocks.put(cp1Block.getHash(), cp1Block);
        blocks.put(cp2Block.getHash(), cp2Block);
        blocks.put(cp3Block.getHash(), cp3Block);
        blocks.put(tipBlock.getHash(), tipBlock);
        Map<Long, TXReward> rewards = new HashMap<>();
        rewards.put(0L, reward(cp0Block.getHash(), 0L));
        rewards.put(32L, reward(cp1Block.getHash(), 32L));
        rewards.put(64L, reward(cp2Block.getHash(), 64L));
        rewards.put(96L, reward(cp3Block.getHash(), 96L));
        pos.put("bridge_confirm\u0000c|" + Utils.HEX.encode(cp3Block.getHash().getBytes()),
                confirmDelta());
        String fold = "V|2\nH|" + tipBlock.getHash() + "|97|3|3|1\nG|1\n";
        pos.put("ancckpt\u0000fold_" + Utils.HEX.encode(tipBlock.getHash().getBytes()),
                fold.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        List<StakeRecord> active = List.of(new StakeRecord(validator.getPubKey(),
                BigInteger.TEN, new byte[32]));
        BlockStoreInterface store = store(params, blocks, pos, rewards, active);
        FakeBlockSaveService saver = new FakeBlockSaveService();
        return new Scenario(params, chainId, set, validator, cp0Block, cp1Block, cp2Block,
                cp3Block, root2, root3, store, reward(tipBlock.getHash(), 97L), saver,
                blocks, pos);
    }

    private static AnchorService service(Scenario s, List<String> l0Urls) throws Exception {
        AnchorConfiguration anchorConfig = new AnchorConfiguration();
        anchorConfig.setActive(true);
        anchorConfig.setL0Urls(l0Urls);
        FakeCacheBlockService cache = new FakeCacheBlockService();
        cache.maxReward = s.tipReward();
        AnchorService service = new AnchorService();
        set(service, "anchorConfiguration", anchorConfig);
        set(service, "networkParameters", s.params());
        set(service, "cacheBlockService", cache);
        set(service, "blockSaveService", s.saver());
        set(service, "cacheBlockPrototypeService", new FakeBlockPrototype(s.params()));
        return service;
    }

    @Test
    void failedL0PostIsRebuiltFromFreshL0StateWithoutSavingOrPendingASelfAnchor()
            throws Exception {
        Scenario s = scenario();
        BridgeLightClientState honest = new BridgeLightClientState(s.chainId(), 2,
                s.cp2Block().getHash(), s.root2(), s.set());
        try (L0Endpoint endpoint = new L0Endpoint(honest)) {
            endpoint.remainingFailures.set(1);
            // A legacy pending row from an older build must be retired, never
            // reposted from local state.
            s.pos().put("anchor_post_pending\u0000" + s.chainId(),
                    Sha256Hash.of("legacy-self-anchor".getBytes())
                            .toString().getBytes(StandardCharsets.UTF_8));
            AnchorService service = service(s, List.of(endpoint.base()));
            service.postAnchor(s.store());
            assertTrue(s.saver().saved.isEmpty(),
                    "a light-client anchor must not be saved on L1");
            assertTrue(!s.pos().containsKey("anchor_post_pending\u0000" + s.chainId()),
                    "the legacy pending self-anchor row must be retired");
            assertEquals(1, endpoint.anchorPosts.get(), "the first L0 post was attempted");

            service.postAnchor(s.store());

            assertTrue(s.saver().saved.isEmpty(),
                    "the retry must still not save a self-anchor on L1");
            assertEquals(2, endpoint.anchorPosts.get(),
                    "the retry must rebuild and post an anchor from fresh L0 state");
            assertTrue(!java.util.Arrays.equals(endpoint.postedBodies.get(0),
                            endpoint.postedBodies.get(1)),
                    "the retry must build a fresh anchor block, not repost the failed one");
            assertTrue(!s.pos().containsKey("anchor_post_pending\u0000" + s.chainId()),
                    "no pending self-anchor row may be written in light-client mode");
        }
    }

    @Test
    void onlyLyingEndpointsPostNoAnchor() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        params.setSlotsPerEpoch(32L);
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        String chainId = params.getChainId();
        Sha256Hash cp0 = Sha256Hash.of("n3-only-cp0".getBytes());
        params.setBridgeBootstrapStates(Map.of(chainId,
                "0:" + cp0 + ":" + Utils.HEX.encode(set.toByteArray())));
        Map<String, byte[]> pos = new HashMap<>();
        Block cp0Block = boundaryBlock(params, 0L, Sha256Hash.ZERO_HASH, "n3-only-cp0");
        Block tipBlock = boundaryBlock(params, 32L, cp0Block.getHash(), "n3-only-tip");
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(cp0Block.getHash(), cp0Block);
        blocks.put(tipBlock.getHash(), tipBlock);
        Map<Long, TXReward> rewards = new HashMap<>();
        rewards.put(32L, reward(cp0Block.getHash(), 32L));
        rewards.put(0L, reward(cp0Block.getHash(), 0L));
        String fold = "V|2\nH|" + tipBlock.getHash() + "|32|1|1|1\nG|1\n";
        pos.put("ancckpt\u0000fold_" + Utils.HEX.encode(tipBlock.getHash().getBytes()),
                fold.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        BlockStoreInterface store = store(params, blocks, pos, rewards,
                List.of(new StakeRecord(validator.getPubKey(), BigInteger.TEN, new byte[32])));
        BridgeLightClientState lying = new BridgeLightClientState(chainId, 5000,
                Sha256Hash.of("only-lying".getBytes()), Sha256Hash.ZERO_HASH, set);
        try (L0Endpoint bad = new L0Endpoint(lying)) {
            AnchorConfiguration anchorConfig = new AnchorConfiguration();
            anchorConfig.setActive(true);
            anchorConfig.setL0Url(bad.base());
            FakeCacheBlockService cache = new FakeCacheBlockService();
            cache.maxReward = reward(tipBlock.getHash(), 32L);
            FakeBlockSaveService saver = new FakeBlockSaveService();
            AnchorService service = new AnchorService();
            set(service, "anchorConfiguration", anchorConfig);
            set(service, "networkParameters", params);
            set(service, "cacheBlockService", cache);
            set(service, "blockSaveService", saver);
            set(service, "cacheBlockPrototypeService", new FakeBlockPrototype(params));
            service.postAnchor(store);
            assertTrue(saver.saved.isEmpty(), "no self-anchor may be saved on L1");
            assertTrue(bad.postedBodies.isEmpty(),
                    "only unusable endpoint states must post no anchor");
        }
    }

    private static TXReward reward(Sha256Hash hash, long chainlength) {
        TXReward r = new TXReward();
        r.setBlockHash(hash);
        r.setChainLength(chainlength);
        return r;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
