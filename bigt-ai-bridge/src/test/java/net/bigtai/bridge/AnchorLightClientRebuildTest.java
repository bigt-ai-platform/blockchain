package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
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
import java.util.TreeSet;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import net.bigtai.bridge.lightclient.BridgeCheckpointCertificate;
import net.bigtai.bridge.lightclient.BridgeLightClientState;
import net.bigtai.bridge.lightclient.BridgeLightClientStore;
import net.bigtai.bridge.lightclient.BridgeProofService;
import net.bigtai.bridge.lightclient.ValidatorSetSnapshot;
import net.bigtai.core.Address;
import net.bigtai.core.BitcoinSerializer;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.data.VaultRecord;
import net.bigtai.server.service.BlockSaveService;
import net.bigtai.server.service.CacheBlockPrototypeService;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * C2 (latest review): light-client anchors must be posted straight to L0 and
 * rebuilt from fresh L0 state on every pass. An attacker's fee-free L1
 * self-anchor (whose certificate chain starts at a checkpoint L0 rejects) must
 * not consume the burn conflict key, and an HTTP 200 that drops the anchor
 * must leave the burn eligible for retry.
 */
class AnchorLightClientRebuildTest {

    private static final String TOKEN_HEX =
            "abababababababababababababababababababababababababababababababab";
    private static final String VAULT_REF =
            "1111111111111111111111111111111111111111111111111111111111111111:0";
    private static final AtomicInteger SEQ = new AtomicInteger();

    private static final class FakeStore {
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Set<Sha256Hash> confirmed = new HashSet<>();
        final Map<String, byte[]> pos = new HashMap<>();
        final Map<Long, TXReward> rewards = new HashMap<>();
        final List<StakeRecord> active = new ArrayList<>();
        final List<Sha256Hash> intervalBlocks = new ArrayList<>();
        TestParams params;

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                    (proxy, method, args) -> {
                        String name = method.getName();
                        switch (name) {
                            case "get":
                                return blocks.get(args[0]);
                            case "getPosState":
                                return pos.get(args[0] + "\u0000" + args[1]);
                            case "savePosState": {
                                byte[] value = (byte[]) args[2];
                                pos.put(args[0] + "\u0000" + args[1],
                                        value == null ? null
                                                : java.util.Arrays.copyOf(value, value.length));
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
                                    if (key.substring(0, sep).equals(service)
                                            && key.substring(sep + 1).startsWith(prefix)) {
                                        out.put(key.substring(sep + 1), entry.getValue());
                                    }
                                }
                                return out;
                            }
                            case "isBlockConfirmed":
                                return confirmed.contains(args[0]);
                            case "getBlocksInChainlengthInterval":
                                return new ArrayList<>(intervalBlocks);
                            case "getRewardConfirmedAtHeight":
                                return rewards.get(args[0]);
                            case "getActiveStakeDepositsOnAncestryAtPosition":
                                return active;
                            case "getAnchorsByChainId":
                                return new ArrayList<AnchorRecord>();
                            case "getAllAnchors":
                                return new ArrayList<AnchorRecord>();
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
    }

    /**
     * Legacy self-anchor save side effect: stores the block and records it as
     * the L1 branch conflict winner. New light-client code never calls this;
     * keeping the side effect lets the regression tests fail on the old path
     * that saved a self-anchor and then reposted it forever.
     */
    private static final class FakeBlockSaveService extends BlockSaveService {
        final List<Block> saved = new ArrayList<>();
        private final FakeStore fake;

        FakeBlockSaveService(FakeStore fake) {
            this.fake = fake;
        }

        @Override
        public void saveBlockPermissive(Block block, BlockStoreInterface store) throws Exception {
            saved.add(block);
            fake.blocks.put(block.getHash(), block);
            fake.confirmed.add(block.getHash());
            Transaction tx = block.getTransactions().get(0);
            LayerAnchor anchor = LayerAnchor.parseCanonical(tx.getData());
            StringBuilder summary = new StringBuilder("B|1\n");
            for (String key : L1CrosstangleHandler
                    .layerAnchorConflictKeys(anchor.toByteArray())) {
                summary.append("W|")
                        .append(Sha256Hash.of(key.getBytes(StandardCharsets.UTF_8)))
                        .append('|').append(block.getHash()).append('\n');
            }
            summary.append("A|").append(block.getHash()).append('\n');
            fake.pos.put(ReferenceVerdicts.OUTCOME_SERVICE + "\u0000sum|"
                            + Utils.HEX.encode(anchor.getL1RewardHeadHash().getBytes()),
                    ReferenceVerdicts.frameSummary(summary.toString()));
        }
    }

    private static final class FakeCacheBlockService extends CacheBlockService {
        TXReward maxReward;

        @Override
        public TXReward getMaxConfirmedReward(BlockStoreInterface store) {
            return maxReward;
        }
    }

    private static final class FakeBlockPrototype extends CacheBlockPrototypeService {
        private final NetworkParameters params;
        private int nonce;

        FakeBlockPrototype(NetworkParameters params) {
            this.params = params;
        }

        @Override
        public Block getBlockPrototype(BlockStoreInterface store) {
            nonce++;
            return Block.setBlock7(params,
                    Sha256Hash.of(("c2-prev-" + nonce).getBytes()),
                    Sha256Hash.of(("c2-branch-" + nonce).getBytes()),
                    BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        }
    }

    private static final class L0Endpoint implements AutoCloseable {
        final HttpServer server;
        final AtomicInteger stateRequests = new AtomicInteger();
        final AtomicInteger anchorPosts = new AtomicInteger();
        final List<byte[]> postedBodies = new CopyOnWriteArrayList<>();

        L0Endpoint(BridgeLightClientState state) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            byte[] statesBytes = BridgeLightClientStore.encodeStateList(List.of(state));
            server.createContext("/getBridgeStates", exchange -> {
                stateRequests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                byte[] response = Json.jsonmapper().writeValueAsBytes(Map.of(
                        "dataHex", Utils.HEX.encode(statesBytes)));
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            // No anchor has confirmed on this simulated L0, so a burn is not
            // VERIFIED and must be rebuilt on the next pass.
            server.createContext("/getAnchors", exchange -> {
                exchange.getRequestBody().readAllBytes();
                byte[] response = Json.jsonmapper().writeValueAsBytes(List.of());
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            server.createContext("/batchBlock", exchange -> {
                anchorPosts.incrementAndGet();
                postedBodies.add(exchange.getRequestBody().readAllBytes());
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

    private record Scenario(TestParams params, String chainId, ValidatorSetSnapshot set,
            PQKey validator, Block cp0Block, Block cp1Block, Block cp2Block, Block cp3Block,
            Block cp4Block, Block tipBlock, Block burnBlock, LayerAnchor.AnchorBurn burn,
            Sha256Hash root2, Sha256Hash root3, FakeStore fake, BlockStoreInterface store,
            TXReward tipReward, FakeBlockSaveService saver) {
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

    private static Block boundaryBlock(NetworkParameters params, long chainlength,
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

    private static byte[] confirmDelta(List<Sha256Hash> references) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeInt(1);
        out.write(new byte[32]); // NO_PARENT
        out.writeInt(references.size());
        for (Sha256Hash reference : references) {
            out.write(reference.getBytes());
        }
        out.flush();
        return baos.toByteArray();
    }

    private static TXReward reward(Sha256Hash hash, long chainlength) {
        TXReward r = new TXReward();
        r.setBlockHash(hash);
        r.setChainLength(chainlength);
        return r;
    }

    private static Scenario scenario() throws Exception {
        String tag = "c2-" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        params.setSlotsPerEpoch(32L);
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        String chainId = params.getChainId();
        Block cp0Block = boundaryBlock(params, 0L, Sha256Hash.ZERO_HASH, tag + "-cp0");
        Block cp1Block = boundaryBlock(params, 32L, cp0Block.getHash(), tag + "-cp1");
        Block cp2Block = boundaryBlock(params, 64L, cp1Block.getHash(), tag + "-cp2");
        Block cp3Block = boundaryBlock(params, 96L, cp2Block.getHash(), tag + "-cp3");
        Block cp4Block = boundaryBlock(params, 128L, cp3Block.getHash(), tag + "-cp4");
        Block tipBlock = boundaryBlock(params, 129L, cp4Block.getHash(), tag + "-tip");
        Block burnBlock = Block.setBlock7(params,
                Sha256Hash.of((tag + "-burn-prev").getBytes()),
                Sha256Hash.of((tag + "-burn-branch").getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        String recipient = Address.fromHash160(params, PQKey.createNew().getPubKeyHash())
                .toBase58();
        LayerAnchor.AnchorBurn burn = new LayerAnchor.AnchorBurn(VAULT_REF, recipient, 1000L,
                TOKEN_HEX);
        Transaction burnTx = new Transaction(params);
        burnTx.setDataClassName(BridgeBurnInfo.DATA_CLASS);
        burnTx.setData(new BridgeBurnInfo(chainId, VAULT_REF, recipient, 1000L, TOKEN_HEX)
                .toBytes());
        // A real burn destroys an input; L0's burn-inclusion check rejects a
        // data-only transaction that could not have destroyed value.
        burnTx.addInput(TransactionInput.fromScriptBytes(params, burnTx, new byte[0]));
        burnBlock.addTransaction(burnTx);
        burnBlock.invalidateTransactionHashes();
        Sha256Hash cp0 = cp0Block.getHash();
        Sha256Hash cp1 = cp1Block.getHash();
        Sha256Hash cp2 = cp2Block.getHash();
        Sha256Hash cp3 = cp3Block.getHash();
        Sha256Hash cp4 = cp4Block.getHash();
        Sha256Hash root1 = MerkleProof.computeRoot(List.of(cp1));
        Sha256Hash root2 = MerkleProof.computeRoot(List.of(cp2));
        Sha256Hash root3 = MerkleProof.computeRoot(new ArrayList<>(
                new TreeSet<>(List.of(burnBlock.getHash(), cp3))));
        Sha256Hash root4 = MerkleProof.computeRoot(List.of(cp4));
        params.setBridgeBootstrapStates(Map.of(chainId,
                "0:" + cp0 + ":" + Utils.HEX.encode(set.toByteArray())));
        BridgeCheckpointCertificate c01 = cert(chainId, 0, cp0, 1, cp1, root1, set, validator);
        BridgeCheckpointCertificate c12 = cert(chainId, 1, cp1, 2, cp2, root2, set, validator);
        BridgeCheckpointCertificate c23 = cert(chainId, 2, cp2, 3, cp3, root3, set, validator);
        BridgeCheckpointCertificate c34 = cert(chainId, 3, cp3, 4, cp4, root4, set, validator);
        FakeStore fake = new FakeStore();
        fake.params = params;
        for (BridgeCheckpointCertificate c : List.of(c01, c12, c23, c34)) {
            String key = "link_" + chainId + ":"
                    + c.getPreviousEpoch() + ":" + c.getPreviousCheckpointHash() + ":"
                    + c.getEpoch() + ":" + c.getBlockHash();
            fake.pos.put(BridgeProofService.CERTIFICATE_SERVICE + "\u0000" + key,
                    c.toByteArray());
        }
        for (Block block : List.of(cp0Block, cp1Block, cp2Block, cp3Block, cp4Block, tipBlock,
                burnBlock)) {
            fake.blocks.put(block.getHash(), block);
            fake.confirmed.add(block.getHash());
        }
        fake.intervalBlocks.add(burnBlock.getHash());
        fake.rewards.put(0L, reward(cp0, 0L));
        fake.rewards.put(32L, reward(cp1, 32L));
        fake.rewards.put(64L, reward(cp2, 64L));
        fake.rewards.put(96L, reward(cp3, 96L));
        fake.rewards.put(128L, reward(cp4, 128L));
        // The burn is in the confirmed-reference set of the epoch-3 boundary.
        fake.pos.put("bridge_confirm\u0000c|"
                        + Utils.HEX.encode(cp3Block.getHash().getBytes()),
                confirmDelta(List.of(burnBlock.getHash())));
        String fold = "V|2\nH|" + tipBlock.getHash() + "|129|4|4|1\nG|1\n";
        fake.pos.put("ancckpt\u0000fold_" + Utils.HEX.encode(tipBlock.getHash().getBytes()),
                fold.getBytes(StandardCharsets.UTF_8));
        fake.active.add(new StakeRecord(validator.getPubKey(), BigInteger.TEN, new byte[32]));
        FakeBlockSaveService saver = new FakeBlockSaveService(fake);
        return new Scenario(params, chainId, set, validator, cp0Block, cp1Block, cp2Block,
                cp3Block, cp4Block, tipBlock, burnBlock, burn, root2, root3, fake,
                fake.proxy(), reward(tipBlock.getHash(), 129L), saver);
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

    private static Block blockFrom(NetworkParameters params, byte[] body) throws Exception {
        return Block.setBlock5(params, body, 0, new BitcoinSerializer(params, false),
                body.length);
    }

    private static LayerAnchor anchorFrom(NetworkParameters params, byte[] body)
            throws Exception {
        Block block = blockFrom(params, body);
        return LayerAnchor.parseCanonical(block.getTransactions().get(0).getData());
    }

    private static BridgeLightClientState honestState(Scenario s) {
        return new BridgeLightClientState(s.chainId(), 2, s.cp2Block().getHash(),
                s.root2(), s.set());
    }

    @Test
    void hostileL1SelfAnchorDoesNotReplaceTheHonestL0AnchorOrBurn() throws Exception {
        Scenario s = scenario();
        // Attacker self-anchor on L1: same burn conflict key, certificate
        // chain starting at a checkpoint L0 does not trust.
        LayerAnchor hostile = new LayerAnchor(s.chainId(), s.chainId() + ":96",
                s.cp3Block().getHash(), 96, s.root3(), null,
                MerkleProof.buildProofFor(List.of(s.cp3Block().getHash()),
                        s.cp3Block().getHash()), null);
        hostile.setCheckpointEpoch(3);
        hostile.setCertificates(List.of(
                cert(s.chainId(), 0, Sha256Hash.of("hostile-start".getBytes()), 3,
                        s.cp3Block().getHash(), s.root3(), s.set(), s.validator())));
        hostile.setBurns(List.of(s.burn()));
        Block hostileBlock = Block.setBlock7(s.params(),
                Sha256Hash.of("hostile-prev".getBytes()),
                Sha256Hash.of("hostile-branch".getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction hostileTx = new Transaction(s.params());
        hostileTx.setDataClassName("LayerAnchor");
        hostileTx.setData(hostile.toByteArray());
        hostileBlock.addTransaction(hostileTx);
        hostileBlock.invalidateTransactionHashes();
        s.fake().blocks.put(hostileBlock.getHash(), hostileBlock);
        s.fake().confirmed.add(hostileBlock.getHash());
        StringBuilder summary = new StringBuilder("B|1\n");
        for (String key : L1CrosstangleHandler.layerAnchorConflictKeys(hostile.toByteArray())) {
            summary.append("W|")
                    .append(Sha256Hash.of(key.getBytes(StandardCharsets.UTF_8)))
                    .append('|').append(hostileBlock.getHash()).append('\n');
        }
        summary.append("A|").append(hostileBlock.getHash()).append('\n');
        s.fake().pos.put(ReferenceVerdicts.OUTCOME_SERVICE + "\u0000sum|"
                        + Utils.HEX.encode(hostile.getL1RewardHeadHash().getBytes()),
                ReferenceVerdicts.frameSummary(summary.toString()));

        try (L0Endpoint endpoint = new L0Endpoint(honestState(s))) {
            AnchorService service = service(s, List.of(endpoint.base()));
            service.postAnchor(s.store());

            assertTrue(s.saver().saved.isEmpty(),
                    "a light-client anchor must not be saved on L1");
            assertEquals(1, endpoint.postedBodies.size(),
                    "the honest producer must post exactly one anchor to L0");
            Block posted = blockFrom(s.params(), endpoint.postedBodies.get(0));
            assertNotEquals(hostileBlock.getHash(), posted.getHash(),
                    "C2: the hostile L1 self-anchor must not be reposted to L0");
            LayerAnchor postedAnchor = LayerAnchor.parseCanonical(
                    posted.getTransactions().get(0).getData());
            assertEquals(3L, postedAnchor.getCheckpointEpoch());
            assertEquals(1, postedAnchor.getBurns().size(),
                    "the honest anchor still carries the waiting burn");
            assertEquals(VAULT_REF, postedAnchor.getBurns().get(0).getVaultRef());
            assertEquals(1000L, postedAnchor.getBurns().get(0).getAmount());
            assertEquals(TOKEN_HEX, postedAnchor.getBurns().get(0).getTokenIdHex());
            assertEquals(1, new HashSet<>(postedAnchor.getBurns()).size(),
                    "the burn is released exactly once per anchor");
        }
    }

    @Test
    void droppedAnchorAfterHttp200StaysEligibleAndIsRebuiltFresh() throws Exception {
        Scenario s = scenario();
        try (L0Endpoint endpoint = new L0Endpoint(honestState(s))) {
            AnchorService service = service(s, List.of(endpoint.base()));
            service.postAnchor(s.store());
            service.postAnchor(s.store());

            assertTrue(s.saver().saved.isEmpty(),
                    "a light-client anchor must not be saved on L1");
            assertEquals(2, endpoint.postedBodies.size(),
                    "an HTTP 200 that dropped the anchor must not stop the retry");
            Block first = blockFrom(s.params(), endpoint.postedBodies.get(0));
            Block second = blockFrom(s.params(), endpoint.postedBodies.get(1));
            assertNotEquals(first.getHash(), second.getHash(),
                    "C2: the retry must rebuild a fresh anchor from L0 state, not repost "
                            + "the dropped block");
            for (byte[] body : endpoint.postedBodies) {
                LayerAnchor anchor = anchorFrom(s.params(), body);
                assertEquals(1, anchor.getBurns().size(),
                        "the burn stays eligible until L0 proves it VERIFIED");
                assertEquals(VAULT_REF, anchor.getBurns().get(0).getVaultRef());
            }
            assertTrue(!s.fake().pos.containsKey("anchor_post_pending\u0000" + s.chainId()),
                    "HTTP 200 must not write or rely on a pending self-anchor marker");
        }
    }

    @Test
    void lyingEndpointPlusHonestEndpointStillDeliversTheHonestAnchor() throws Exception {
        Scenario s = scenario();
        BridgeLightClientState lyingState = new BridgeLightClientState(s.chainId(), 5000,
                Sha256Hash.of("lying-checkpoint".getBytes()),
                Sha256Hash.of("lying-root".getBytes()), s.set());
        try (L0Endpoint lying = new L0Endpoint(lyingState);
                L0Endpoint honest = new L0Endpoint(honestState(s))) {
            AnchorService service = service(s, List.of(lying.base(), honest.base()));
            service.postAnchor(s.store());

            assertTrue(s.saver().saved.isEmpty(),
                    "a light-client anchor must not be saved on L1");
            assertEquals(1, honest.postedBodies.size(),
                    "the honest endpoint must receive the anchor even when the lying endpoint "
                            + "answered 200 and dropped it");
            LayerAnchor posted = anchorFrom(s.params(), honest.postedBodies.get(0));
            assertEquals(1, posted.getBurns().size());
            assertEquals(VAULT_REF, posted.getBurns().get(0).getVaultRef());
            assertTrue(lying.postedBodies.size() >= 1,
                    "every endpoint is attempted independently");
        }
    }

    /**
     * C2 acceptance (item 6 of the 2026-12-26 review): the rebuilt anchor that
     * L0 accepts carries the burn exactly once, releases the L0 vault once and
     * a repeat release is rejected. The hostile L1 self-anchor confirmed on L1
     * (same burn conflict key) must not be accepted by L0 and must not replace
     * the rebuilt anchor.
     */
    @Test
    void rebuiltAnchorIsAcceptedByL0AndReleasesTheVaultExactlyOnce() throws Exception {
        Scenario s = scenario();
        LayerAnchor hostile = new LayerAnchor(s.chainId(), s.chainId() + ":96",
                s.cp3Block().getHash(), 96, s.root3(), null,
                MerkleProof.buildProofFor(List.of(s.cp3Block().getHash()),
                        s.cp3Block().getHash()), null);
        hostile.setCheckpointEpoch(3);
        hostile.setCertificates(List.of(
                cert(s.chainId(), 0, Sha256Hash.of("hostile-start-2".getBytes()), 3,
                        s.cp3Block().getHash(), s.root3(), s.set(), s.validator())));
        hostile.setBurns(List.of(s.burn()));
        Block hostileBlock = Block.setBlock7(s.params(),
                Sha256Hash.of("hostile-prev-2".getBytes()),
                Sha256Hash.of("hostile-branch-2".getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction hostileTx = new Transaction(s.params());
        hostileTx.setDataClassName("LayerAnchor");
        hostileTx.setData(hostile.toByteArray());
        hostileBlock.addTransaction(hostileTx);
        hostileBlock.invalidateTransactionHashes();
        s.fake().blocks.put(hostileBlock.getHash(), hostileBlock);
        s.fake().confirmed.add(hostileBlock.getHash());
        StringBuilder summary = new StringBuilder("B|1\n");
        for (String key : L1CrosstangleHandler.layerAnchorConflictKeys(hostile.toByteArray())) {
            summary.append("W|")
                    .append(Sha256Hash.of(key.getBytes(StandardCharsets.UTF_8)))
                    .append('|').append(hostileBlock.getHash()).append('\n');
        }
        summary.append("A|").append(hostileBlock.getHash()).append('\n');
        s.fake().pos.put(ReferenceVerdicts.OUTCOME_SERVICE + "\u0000sum|"
                        + Utils.HEX.encode(hostile.getL1RewardHeadHash().getBytes()),
                ReferenceVerdicts.frameSummary(summary.toString()));

        Block posted;
        LayerAnchor postedAnchor;
        try (L0Endpoint endpoint = new L0Endpoint(honestState(s))) {
            service(s, List.of(endpoint.base())).postAnchor(s.store());
            assertEquals(1, endpoint.postedBodies.size());
            posted = blockFrom(s.params(), endpoint.postedBodies.get(0));
            postedAnchor = LayerAnchor.parseCanonical(
                    posted.getTransactions().get(0).getData());
            assertNotEquals(hostileBlock.getHash(), posted.getHash(),
                    "the hostile L1 self-anchor must not be the anchor sent to L0");
        }

        // L0 validation: hostile anchor is invalid; the rebuilt anchor is
        // accepted and saved as an anchor record.
        TestBridgeStore l0Store = new TestBridgeStore();
        l0Store.params = s.params();
        AnchorService l0AnchorService = new AnchorService();
        set(l0AnchorService, "networkParameters", s.params());
        set(l0AnchorService, "anchorConfiguration", new AnchorConfiguration());
        BridgeLightClientState boot = new BridgeLightClientState(s.chainId(), 0,
                s.cp0Block().getHash(), Sha256Hash.ZERO_HASH, s.set());
        List<BridgeLightClientState> branchStates = List.of(boot, honestState(s));
        assertThrows(Exception.class, () -> l0AnchorService.validateAndSaveAnchor(
                hostile, hostileBlock.getHash(), branchStates, l0Store.proxy()),
                "C2: L0 must reject the hostile anchor that failed certificate validation");
        l0AnchorService.validateAndSaveAnchor(postedAnchor, posted.getHash(), branchStates,
                l0Store.proxy());
        AnchorRecord record = l0Store.anchors.get(posted.getHash());
        assertTrue(record != null, "L0 must save the rebuilt anchor record");
        record.setConfirmed(true);

        // The L0 vault for the burn's canonical vaultRef.
        String[] vaultParts = VAULT_REF.split(":");
        VaultRecord vault = new VaultRecord(s.chainId(),
                Sha256Hash.of("c2-vault-source".getBytes()), 0,
                Sha256Hash.wrap(vaultParts[0]), 1000L, TOKEN_HEX, "owner", false);
        l0Store.vaults.add(vault);
        l0Store.confirmedBlocks.add(Sha256Hash.wrap(vaultParts[0]));

        // Release once.
        byte[] vaultSeed = new byte[32];
        vaultSeed[0] = 7;
        PQKey vaultKey = PQKey.fromMLDSA(vaultSeed);
        BridgeConfiguration bridgeConfig = new BridgeConfiguration();
        bridgeConfig.setActive(true);
        bridgeConfig.setVaultPubKeyHex(Utils.HEX.encode(vaultKey.getPublicKeyBytes()));
        bridgeConfig.setVaultPriKeyHex(Utils.HEX.encode(vaultSeed));
        bridgeConfig.setRequireFinality(false);
        LocalReleaseSaver saver = new LocalReleaseSaver(l0Store);
        BridgeService bridge = new BridgeService();
        set(bridge, "bridgeConfiguration", bridgeConfig);
        set(bridge, "networkParameters", s.params());
        set(bridge, "anchorConfiguration", new AnchorConfiguration());
        set(bridge, "blockSaveService", saver);
        set(bridge, "cacheBlockPrototypeService", new LocalReleaseProto(s.params()));
        bridge.processPegOut(record, l0Store.proxy());
        assertEquals(1, saver.saved.size(),
                "C2: the rebuilt anchor must release the burned vault once");
        Block releaseBlock = saver.saved.get(0);
        l0Store.confirmedBlocks.add(releaseBlock.getHash());
        bridge.restoreVaultsForBlock(releaseBlock, l0Store.proxy());
        assertTrue(l0Store.vaults.get(0).isSpent(),
                "L0 must mark the vault spent when its release block confirms");

        // Repeat release is rejected/eaten: no second release block is built.
        bridge.processPegOut(record, l0Store.proxy());
        assertEquals(1, saver.saved.size(),
                "C2: a repeat release of the same burned vault must not create a second block");
    }

    private static final class LocalReleaseSaver extends BlockSaveService {
        final List<Block> saved = new ArrayList<>();
        final TestBridgeStore fake;

        LocalReleaseSaver(TestBridgeStore fake) {
            this.fake = fake;
        }

        @Override
        public void saveBlockPermissive(Block block, BlockStoreInterface store) {
            saved.add(block);
            fake.blocks.put(block.getHash(), block);
        }

        @Override
        public void broadcastBlock(Block block) {
        }
    }

    private static final class LocalReleaseProto extends CacheBlockPrototypeService {
        private final NetworkParameters params;

        LocalReleaseProto(NetworkParameters params) {
            this.params = params;
        }

        @Override
        public Block getBlockPrototype(BlockStoreInterface store) {
            return Block.setBlock7(params,
                    Sha256Hash.of(("release-prev-" + System.nanoTime()).getBytes()),
                    Sha256Hash.of(("release-branch-" + System.nanoTime()).getBytes()),
                    BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
