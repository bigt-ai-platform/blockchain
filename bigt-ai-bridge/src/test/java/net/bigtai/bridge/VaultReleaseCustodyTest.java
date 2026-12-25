package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.data.VaultRecord;
import net.bigtai.server.service.BlockSaveService;
import net.bigtai.server.service.CacheBlockPrototypeService;
import net.bigtai.store.BlockStoreInterface;

/**
 * C4 (2026-12-25 review): decentralized M-of-N vault custody. Independent
 * operators holding one key each sign the same deterministic release request;
 * any node with the vault public configuration can combine M partials.
 */
class VaultReleaseCustodyTest {

    private static final String CHAIN_ID = "L1";
    private static final String TOKEN_HEX = Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID);
    private static final long AMOUNT = 125_000L;

    private static final class FakeBlockSaveService extends BlockSaveService {
        final List<Block> saved = new ArrayList<>();
        int broadcasts;
        TestBridgeStore fake;

        @Override
        public void saveBlockPermissive(Block block, BlockStoreInterface store) {
            saved.add(block);
            if (fake != null) {
                fake.blocks.put(block.getHash(), block);
            }
        }

        @Override
        public void broadcastBlock(Block block) {
            broadcasts++;
        }
    }

    private static final class FakeBlockPrototype extends CacheBlockPrototypeService {
        private final NetworkParameters params;

        FakeBlockPrototype(NetworkParameters params) {
            this.params = params;
        }

        @Override
        public Block getBlockPrototype(BlockStoreInterface store) {
            return Block.setBlock7(params,
                    Sha256Hash.of(("c4-prev-" + System.nanoTime()).getBytes()),
                    Sha256Hash.of(("c4-branch-" + System.nanoTime()).getBytes()),
                    BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        }
    }

    private record Fixture(TestParams params, TestBridgeStore fake, BlockStoreInterface store,
            PQKey[] vaultKeys, Script redeemScript, Script vaultScript, int threshold,
            AnchorRecord anchor, LayerAnchor.AnchorBurn burn, VaultRecord vault,
            UTXO vaultOutput, String vaultRef) {
    }

    private static byte[] seed(int marker) {
        byte[] seed = new byte[32];
        seed[0] = (byte) marker;
        for (int i = 1; i < seed.length; i++) {
            seed[i] = (byte) (marker * 31 + i);
        }
        return seed;
    }

    private static Fixture fixture(int threshold) throws Exception {
        PQKey[] keys = new PQKey[] {
                PQKey.fromMLDSA(seed(11)),
                PQKey.fromMLDSA(seed(12)),
                PQKey.fromMLDSA(seed(13))
        };
        Script redeem = ScriptBuilder.createRedeemScript(threshold, List.of(keys));
        Script vaultScript = ScriptBuilder.createP2SHOutputScript(redeem);
        String scriptHex = Utils.HEX.encode(vaultScript.getProgram());
        TestParams params = new TestParams() {
            @Override
            public Map<String, String> getBridgeVaultScripts() {
                return Map.of(CHAIN_ID, scriptHex);
            }
        };
        Address vaultAddress = Address.fromP2SHScript(params, vaultScript);
        Address recipient = Address.fromHash160(params, PQKey.fromMLDSA(seed(99)).getPubKeyHash());

        Transaction pegInTx = new Transaction(params);
        pegInTx.addOutput(Coin.valueOf(AMOUNT, NetworkParameters.BIGT_AI_TOKENID), vaultAddress);
        Block pegInBlock = Block.setBlock7(params,
                Sha256Hash.of("c4-pegin-prev".getBytes()),
                Sha256Hash.of("c4-pegin-branch".getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        pegInBlock.addTransaction(pegInTx);
        pegInBlock.invalidateTransactionHashes();
        Sha256Hash pegInBlockHash = pegInBlock.getHash();
        Sha256Hash vaultTxHash = pegInTx.getHash();

        UTXO vaultOutput = new UTXO();
        vaultOutput.setBlockHash(pegInBlockHash);
        vaultOutput.setHash(vaultTxHash);
        vaultOutput.setIndex(0);
        vaultOutput.setValue(Coin.valueOf(AMOUNT, NetworkParameters.BIGT_AI_TOKENID));
        vaultOutput.setTokenid(TOKEN_HEX);
        vaultOutput.setAddress(vaultAddress.toBase58());
        vaultOutput.setScript(vaultScript);
        vaultOutput.setConfirmed(true);
        vaultOutput.setSpent(false);

        TestBridgeStore fake = new TestBridgeStore();
        fake.params = params;
        fake.blocks.put(pegInBlockHash, pegInBlock);
        fake.confirmedBlocks.add(pegInBlockHash);
        fake.outputs.put(pegInBlockHash + ":" + vaultTxHash + ":0", vaultOutput);
        VaultRecord vault = new VaultRecord(CHAIN_ID, Sha256Hash.of("c4-source".getBytes()),
                0, pegInBlockHash, AMOUNT, TOKEN_HEX, "owner", false);
        fake.vaults.add(vault);

        String vaultRef = VaultReleaseInfo.canonicalVaultRef(pegInBlockHash, 0L);
        LayerAnchor.AnchorBurn burn = new LayerAnchor.AnchorBurn(
                vaultRef, recipient.toBase58(), AMOUNT, TOKEN_HEX);
        AnchorRecord anchor = new AnchorRecord(CHAIN_ID, Sha256Hash.of("c4-head".getBytes()),
                9L, Sha256Hash.of("c4-root".getBytes()), "sig",
                Sha256Hash.of("c4-anchor-block".getBytes()), true);
        anchor.setBurnJson(AnchorBurnList.toJson(List.of(burn)));
        fake.anchors.put(anchor.getBlockHash(), anchor);
        return new Fixture(params, fake, fake.proxy(), keys, redeem, vaultScript,
                threshold, anchor, burn, vault, vaultOutput, vaultRef);
    }

    private static BridgeService service(Fixture f, boolean allowColocated, int... privateKeyIndexes)
            throws Exception {
        BridgeConfiguration config = new BridgeConfiguration();
        config.setActive(true);
        List<String> pubs = new ArrayList<>();
        for (PQKey key : f.vaultKeys()) {
            pubs.add(Utils.HEX.encode(key.getPublicKeyBytes()));
        }
        config.setVaultPubKeyHexList(pubs);
        config.setVaultM(f.threshold());
        List<String> pris = new ArrayList<>();
        for (int index : privateKeyIndexes) {
            pris.add(Utils.HEX.encode(seed(index == 0 ? 11 : index == 1 ? 12 : 13)));
        }
        config.setVaultPriKeyHexList(pris);
        config.setRequireFinality(false);
        config.setAllowColocatedVaultKeys(allowColocated);
        BridgeService service = new BridgeService();
        set(service, "bridgeConfiguration", config);
        set(service, "networkParameters", f.params());
        set(service, "anchorConfiguration", new AnchorConfiguration());
        FakeBlockSaveService saver = new FakeBlockSaveService();
        saver.fake = f.fake();
        set(service, "blockSaveService", saver);
        set(service, "cacheBlockPrototypeService", new FakeBlockPrototype(f.params()));
        return service;
    }

    private static BridgeConfiguration configOf(BridgeService service) throws Exception {
        Field field = BridgeService.class.getDeclaredField("bridgeConfiguration");
        field.setAccessible(true);
        return (BridgeConfiguration) field.get(service);
    }

    private static FakeBlockSaveService saverOf(BridgeService service) throws Exception {
        Field field = BridgeService.class.getDeclaredField("blockSaveService");
        field.setAccessible(true);
        return (FakeBlockSaveService) field.get(service);
    }

    /**
     * Wraps the store so the first pending-release read (a null result) pauses
     * briefly before the caller can write the pending marker. Correct per-vault
     * locking holds the lock during that pause, so only the first thread pauses;
     * without the lock many threads read null and build competing blocks.
     */
    private static BlockStoreInterface slowFirstPendingRead(BlockStoreInterface delegate) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                VaultReleaseCustodyTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    Object value;
                    try {
                        value = method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if ("getPosState".equals(method.getName()) && args != null && args.length == 2
                            && BridgeService.PENDING_RELEASE_SERVICE.equals(args[0])
                            && value == null) {
                        try {
                            Thread.sleep(30L);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw interrupted;
                        }
                    }
                    return value;
                });
    }

    @Test
    void threeIndependentOperatorsProduceOneDeterministicRelease() throws Exception {
        Fixture f = fixture(2);
        BridgeService coordinator = service(f, false);
        BridgeService op1 = service(f, false, 0);
        BridgeService op2 = service(f, false, 1);
        BridgeService op3 = service(f, false, 2);

        VaultReleaseRequest request = coordinator.buildVaultReleaseRequest(
                f.anchor(), f.burn(), f.store());
        assertNotNull(request.getTxDigest());
        assertTrue(request.structurallyValid());
        assertEquals(request.getTxDigest(), op1.buildVaultReleaseRequest(
                f.anchor(), f.burn(), f.store()).getTxDigest(),
                "every node must derive the same deterministic tx digest");
        assertEquals(request.getTxDigest(), op2.buildVaultReleaseRequest(
                f.anchor(), f.burn(), f.store()).getTxDigest());

        VaultReleasePartialSignature p1 = op1.signVaultReleaseRequest(request, f.store());
        VaultReleasePartialSignature p2 = op2.signVaultReleaseRequest(request, f.store());
        VaultReleasePartialSignature p3 = op3.signVaultReleaseRequest(request, f.store());
        assertNotEquals(p1.getOperatorPubkey(), p2.getOperatorPubkey());

        Transaction released = coordinator.combineVaultRelease(
                request, List.of(p1, p2), f.store());
        assertEquals(1, released.getInputs().size());
        assertEquals(1, released.getOutputs().size());
        assertEquals(java.math.BigInteger.valueOf(AMOUNT),
                released.getOutput(0).getValue().getValue());
        assertEquals(request.getVaultRef(),
                VaultReleaseInfo.fromBytes(released.getData()).getVaultRef());
        assertEquals(4, released.getInput(0).getScriptSig().getChunks().size(),
                "P2SH scriptSig must be OP_0 + 2 signatures + redeem script");
        // Any threshold subset is valid: the other two operators also complete.
        Transaction other = coordinator.combineVaultRelease(
                request, List.of(p2, p3), f.store());
        assertNotNull(other.getInput(0).getScriptSig());
        assertEquals(released.getInput(0).getOutpoint().getBlockHash(),
                other.getInput(0).getOutpoint().getBlockHash(),
                "competing combinations spend the same single vault output");

        // One operator alone cannot sign as another identity, and a node
        // holding no key cannot produce a partial at all.
        assertThrows(VaultReleaseException.class,
                () -> coordinator.signVaultReleaseRequest(request, f.store()));
    }

    @Test
    void oneNodeAloneCannotReachThreshold() throws Exception {
        Fixture f = fixture(2);
        BridgeService coordinator = service(f, false);
        BridgeService op1 = service(f, false, 0);
        VaultReleaseRequest request = coordinator.buildVaultReleaseRequest(
                f.anchor(), f.burn(), f.store());
        VaultReleasePartialSignature p1 = op1.signVaultReleaseRequest(request, f.store());
        assertThrows(VaultReleaseException.class,
                () -> coordinator.combineVaultRelease(request, List.of(p1), f.store()),
                "one partial must not satisfy a 2-of-3 vault");
        assertEquals(1, coordinator.acceptVaultReleasePartial(request, p1, f.store()));
        assertNull(coordinator.submitVaultReleasePartial(request, p1, f.store()),
                "a duplicate partial does not rewrite or reach the threshold");
        assertTrue(saverOf(coordinator).saved.isEmpty());
    }

    @Test
    void partialSignatureIsBoundToTheExactRequestDigestAndBurn() throws Exception {
        Fixture f = fixture(2);
        BridgeService coordinator = service(f, false);
        BridgeService op1 = service(f, false, 0);
        VaultReleaseRequest request = coordinator.buildVaultReleaseRequest(
                f.anchor(), f.burn(), f.store());
        VaultReleasePartialSignature partial = op1.signVaultReleaseRequest(request, f.store());

        VaultReleaseRequest tamperedDigest = new VaultReleaseRequest(
                request.getChainId(), request.getAnchorBlockHash(), request.getVaultRef(),
                request.getRecipient(), request.getAmount(), request.getTokenIdHex(),
                Sha256Hash.of("not-the-release".getBytes()).toString());
        assertThrows(Exception.class,
                () -> coordinator.acceptVaultReleasePartial(tamperedDigest, partial, f.store()));

        VaultReleaseRequest tamperedRecipient = new VaultReleaseRequest(
                request.getChainId(), request.getAnchorBlockHash(), request.getVaultRef(),
                Address.fromHash160(f.params(), PQKey.createNew().getPubKeyHash()).toBase58(),
                request.getAmount(), request.getTokenIdHex(), request.getTxDigest());
        assertThrows(VaultReleaseException.class,
                () -> op1.signVaultReleaseRequest(tamperedRecipient, f.store()),
                "a recipient not in the confirmed burn must not be signed");
        assertThrows(VaultReleaseException.class,
                () -> coordinator.buildVaultReleaseRequest(f.anchor(),
                        new LayerAnchor.AnchorBurn(f.vaultRef(), request.getRecipient(),
                                AMOUNT + 1, TOKEN_HEX), f.store()));
    }

    @Test
    void competingAnchorReleasesCannotReuseASignatureAndShareTheVaultOutpoint() throws Exception {
        Fixture f = fixture(2);
        BridgeService coordinator = service(f, false);
        BridgeService op1 = service(f, false, 0);
        VaultReleaseRequest first = coordinator.buildVaultReleaseRequest(
                f.anchor(), f.burn(), f.store());

        AnchorRecord secondAnchor = new AnchorRecord(CHAIN_ID,
                Sha256Hash.of("c4-head-2".getBytes()), 10L,
                Sha256Hash.of("c4-root-2".getBytes()), "sig2",
                Sha256Hash.of("c4-anchor-block-2".getBytes()), true);
        secondAnchor.setBurnJson(f.anchor().getBurnJson());
        f.fake().anchors.put(secondAnchor.getBlockHash(), secondAnchor);
        VaultReleaseRequest second = coordinator.buildVaultReleaseRequest(
                secondAnchor, f.burn(), f.store());
        assertNotEquals(first.getTxDigest(), second.getTxDigest(),
                "different anchor facts produce different deterministic digests");
        Transaction firstTx = coordinator.combineVaultRelease(first,
                List.of(op1.signVaultReleaseRequest(first, f.store()),
                        service(f, false, 1).signVaultReleaseRequest(first, f.store())),
                f.store());
        Transaction secondTx = coordinator.combineVaultRelease(second,
                List.of(service(f, false, 1).signVaultReleaseRequest(second, f.store()),
                        service(f, false, 2).signVaultReleaseRequest(second, f.store())),
                f.store());
        assertEquals(firstTx.getInput(0).getOutpoint(), secondTx.getInput(0).getOutpoint(),
                "both releases spend the same single vault UTXO, so at most one can confirm");
        VaultReleasePartialSignature firstPartial =
                op1.signVaultReleaseRequest(first, f.store());
        assertThrows(Exception.class, () -> coordinator.acceptVaultReleasePartial(
                second, firstPartial, f.store()),
                "a partial for one competing request cannot be replayed into another");
    }

    @Test
    void nonFinalOrUnconfirmedAnchorAndSpentVaultOutputAreRefused() throws Exception {
        Fixture f = fixture(2);
        BridgeService coordinator = service(f, false);
        BridgeService op1 = service(f, false, 0);
        VaultReleaseRequest request = coordinator.buildVaultReleaseRequest(
                f.anchor(), f.burn(), f.store());

        BridgeConfiguration finalityConfig = configOf(op1);
        finalityConfig.setRequireFinality(true);
        assertThrows(VaultReleaseException.class,
                () -> op1.signVaultReleaseRequest(request, f.store()),
                "an unfinalized anchor must not gather operator signatures");

        finalityConfig.setRequireFinality(false);
        f.anchor().setConfirmed(false);
        assertThrows(VaultReleaseException.class,
                () -> op1.signVaultReleaseRequest(request, f.store()),
                "an unconfirmed anchor must not be signed");
        f.anchor().setConfirmed(true);

        f.vaultOutput().setSpent(true);
        assertThrows(VaultReleaseException.class,
                () -> op1.signVaultReleaseRequest(request, f.store()),
                "an already spent vault output must not be signed again");
    }

    @Test
    void startupGuardRefusesThresholdKeysOnOneNodeUnlessDevOptOut() throws Exception {
        Fixture f = fixture(2);
        BridgeService nodeWithTwoKeys = service(f, false, 0, 1);
        IllegalStateException rejected = assertThrows(IllegalStateException.class,
                nodeWithTwoKeys::validateVaultConfiguration);
        assertTrue(rejected.getMessage().contains("must not be able to release alone"));

        assertDoesNotThrow(() -> service(f, false, 0).validateVaultConfiguration(),
                "one operator key per node is the intended C4 deployment");
        assertDoesNotThrow(() -> service(f, true, 0, 1).validateVaultConfiguration(),
                "single-node drills may explicitly opt out");
    }

    @Test
    void coordinatorCombinesStoredPartialsAndSubmitsAResponseBlock() throws Exception {
        Fixture f = fixture(2);
        BridgeService coordinator = service(f, false);
        BridgeService op1 = service(f, false, 0);
        BridgeService op2 = service(f, false, 1);
        VaultReleaseRequest request = coordinator.buildVaultReleaseRequest(
                f.anchor(), f.burn(), f.store());
        VaultReleasePartialSignature p1 = op1.signVaultReleaseRequest(request, f.store());
        VaultReleasePartialSignature p2 = op2.signVaultReleaseRequest(request, f.store());

        coordinator.processPegOut(f.anchor(), f.store());
        assertTrue(saverOf(coordinator).saved.isEmpty(),
                "one stored partial must not submit a release");
        assertEquals(1, coordinator.acceptVaultReleasePartial(request, p1, f.store()));
        assertNull(coordinator.submitVaultReleasePartial(request, p1, f.store()));
        assertTrue(saverOf(coordinator).saved.isEmpty());

        assertEquals(2, coordinator.acceptVaultReleasePartial(request, p2, f.store()));
        coordinator.processPegOut(f.anchor(), f.store());
        assertEquals(1, saverOf(coordinator).saved.size(),
                "the coordinator must submit once the 2-of-3 threshold is met");
        Block releaseBlock = saverOf(coordinator).saved.get(0);
        Transaction releaseTx = releaseBlock.getTransactions().get(0);
        assertEquals(VaultReleaseInfo.DATA_CLASS, releaseTx.getDataClassName());
        assertEquals(4, releaseTx.getInput(0).getScriptSig().getChunks().size());
        assertEquals(java.math.BigInteger.valueOf(AMOUNT),
                releaseTx.getOutput(0).getValue().getValue());
        assertFalse(f.vault().isSpent(),
                "the vault is only marked spent when the release block confirms");
        assertNotNull(f.store().getPosState(BridgeService.PENDING_RELEASE_SERVICE,
                CHAIN_ID + "|" + f.vault().getUtxoBlockHash() + "|"
                        + f.vault().getUtxoIndex()));
    }

    @Test
    void threeOfThreeWithAWithheldKeyCannotRelease() throws Exception {
        Fixture f = fixture(3);
        BridgeService coordinator = service(f, false);
        BridgeService op1 = service(f, false, 0);
        BridgeService op2 = service(f, false, 1);
        BridgeService op3 = service(f, false, 2);
        VaultReleaseRequest request = coordinator.buildVaultReleaseRequest(
                f.anchor(), f.burn(), f.store());
        VaultReleasePartialSignature p1 = op1.signVaultReleaseRequest(request, f.store());
        VaultReleasePartialSignature p2 = op2.signVaultReleaseRequest(request, f.store());
        assertThrows(VaultReleaseException.class,
                () -> coordinator.combineVaultRelease(request, List.of(p1, p2), f.store()),
                "3-of-3 cannot proceed while one operator withholds its key");
        VaultReleasePartialSignature p3 = op3.signVaultReleaseRequest(request, f.store());
        assertNotNull(coordinator.combineVaultRelease(request, List.of(p1, p2, p3), f.store()));
    }

    @Test
    void repeatedPartialSubmissionsAfterThresholdCreateOneLiveReleaseBlock() throws Exception {
        Fixture f = fixture(2);
        BridgeService coordinator = service(f, false);
        BridgeService op1 = service(f, false, 0);
        BridgeService op2 = service(f, false, 1);
        VaultReleaseRequest request = coordinator.buildVaultReleaseRequest(
                f.anchor(), f.burn(), f.store());
        VaultReleasePartialSignature p1 = op1.signVaultReleaseRequest(request, f.store());
        VaultReleasePartialSignature p2 = op2.signVaultReleaseRequest(request, f.store());
        assertEquals(1, coordinator.acceptVaultReleasePartial(request, p1, f.store()));
        assertEquals(2, coordinator.acceptVaultReleasePartial(request, p2, f.store()));

        Sha256Hash first = coordinator.submitVaultReleasePartial(request, p1, f.store());
        assertNotNull(first);
        assertEquals(1, saverOf(coordinator).saved.size());
        for (int i = 0; i < 100; i++) {
            Sha256Hash again = coordinator.submitVaultReleasePartial(request,
                    i % 2 == 0 ? p1 : p2, f.store());
            assertEquals(first, again,
                    "every repeated submission must reuse the live pending release");
        }
        assertEquals(1, saverOf(coordinator).saved.size(),
                "100 repeated submissions must create one live release block");
        assertEquals(100, saverOf(coordinator).broadcasts,
                "the live release is rebroadcast, never rebuilt or overwritten");

        // An obsolete pending release is still rebuilt by the same path.
        Block firstBlock = saverOf(coordinator).saved.get(0);
        f.fake().evaluations.put(firstBlock.getHash(),
                net.bigtai.core.BlockEvaluation.build(firstBlock.getHash(), 1L, 0L,
                        0L, 0L, -1L, false));
        Sha256Hash rebuilt = coordinator.submitVaultReleasePartial(request, p1, f.store());
        assertNotNull(rebuilt);
        assertEquals(2, saverOf(coordinator).saved.size(),
                "a terminally rejected pending release must be rebuilt");
        assertNotEquals(first, rebuilt);
    }

    @Test
    void oneHundredConcurrentPartialSubmissionsCreateOneLiveReleaseBlock() throws Exception {
        Fixture f = fixture(2);
        BridgeService coordinator = service(f, false);
        BridgeService op1 = service(f, false, 0);
        BridgeService op2 = service(f, false, 1);
        VaultReleaseRequest request = coordinator.buildVaultReleaseRequest(
                f.anchor(), f.burn(), f.store());
        VaultReleasePartialSignature p1 = op1.signVaultReleaseRequest(request, f.store());
        VaultReleasePartialSignature p2 = op2.signVaultReleaseRequest(request, f.store());
        assertEquals(1, coordinator.acceptVaultReleasePartial(request, p1, f.store()));
        assertEquals(2, coordinator.acceptVaultReleasePartial(request, p2, f.store()));

        int submissions = 100;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(16);
        BlockStoreInterface concurrentStore = slowFirstPendingRead(f.store());
        try {
            List<Future<Sha256Hash>> futures = new ArrayList<>();
            for (int i = 0; i < submissions; i++) {
                final boolean useSecond = (i % 2) == 1;
                futures.add(pool.submit(() -> {
                    start.await();
                    return coordinator.submitVaultReleasePartial(request,
                            useSecond ? p2 : p1, concurrentStore);
                }));
            }
            start.countDown();
            Set<Sha256Hash> hashes = new HashSet<>();
            for (Future<Sha256Hash> future : futures) {
                hashes.add(future.get(30, TimeUnit.SECONDS));
            }
            assertEquals(1, hashes.size(),
                    "all concurrent submissions must resolve to one release block hash");
            assertNotNull(hashes.iterator().next());
            assertEquals(1, saverOf(coordinator).saved.size(),
                    "F6: per-vault locking must build exactly one release block under contention");
            assertEquals(submissions - 1, saverOf(coordinator).broadcasts,
                    "every later submission rebroadcasts the same live release");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void hangingOperatorDoesNotBlockWhenOtherOperatorsRespond() throws Exception {
        Fixture f = fixture(2);
        BridgeService coordinator = service(f, false);
        BridgeService op1 = service(f, false, 0);
        BridgeService op2 = service(f, false, 1);
        CountDownLatch releaseHang = new CountDownLatch(1);
        com.sun.net.httpserver.HttpServer op1Server = null;
        com.sun.net.httpserver.HttpServer op2Server = null;
        com.sun.net.httpserver.HttpServer hangingServer = null;
        try {
            op1Server = signingServer(op1, f);
            op2Server = signingServer(op2, f);
            hangingServer = com.sun.net.httpserver.HttpServer.create(
                    new java.net.InetSocketAddress("127.0.0.1", 0), 0);
            hangingServer.createContext("/" + net.bigtai.params.ReqCmd.signVaultReleaseRequest.name(),
                    exchange -> {
                        exchange.getRequestBody().readAllBytes();
                        try {
                            releaseHang.await(30, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        byte[] body = new byte[0];
                        exchange.sendResponseHeaders(200, body.length);
                        exchange.getResponseBody().write(body);
                        exchange.close();
                    });
            hangingServer.setExecutor(Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "hanging-operator");
                t.setDaemon(true);
                return t;
            }));
            hangingServer.start();

            configOf(coordinator).setVaultOperatorUrls(List.of(
                    "http://127.0.0.1:" + op1Server.getAddress().getPort(),
                    "http://127.0.0.1:" + hangingServer.getAddress().getPort(),
                    "http://127.0.0.1:" + op2Server.getAddress().getPort()));
            long started = System.nanoTime();
            coordinator.processPegOut(f.anchor(), f.store());
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertEquals(1, saverOf(coordinator).saved.size(),
                    "R6: M responding operators must complete the release without the hanging one");
            assertTrue(elapsedMs < 4_000L,
                    "R6: operator collection must not wait for the hanging operator, elapsed="
                            + elapsedMs + "ms");
        } finally {
            releaseHang.countDown();
            for (com.sun.net.httpserver.HttpServer server
                    : new com.sun.net.httpserver.HttpServer[] { op1Server, op2Server, hangingServer }) {
                if (server != null) {
                    server.stop(0);
                }
            }
        }
    }

    private static com.sun.net.httpserver.HttpServer signingServer(BridgeService operator, Fixture f)
            throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/" + net.bigtai.params.ReqCmd.signVaultReleaseRequest.name(),
                exchange -> {
                    try {
                        byte[] body = exchange.getRequestBody().readAllBytes();
                        VaultReleaseRequest request = VaultReleaseRequest.fromBytes(body);
                        VaultReleasePartialSignature partial =
                                operator.signVaultReleaseRequest(request, f.store());
                        byte[] response = partial.toBytes();
                        exchange.sendResponseHeaders(200, response.length);
                        exchange.getResponseBody().write(response);
                    } catch (Exception failure) {
                        byte[] response = ("error:" + failure.getMessage()).getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(400, response.length);
                        exchange.getResponseBody().write(response);
                    } finally {
                        exchange.close();
                    }
                });
        server.setExecutor(Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "operator-signer");
            t.setDaemon(true);
            return t;
        }));
        server.start();
        return server;
    }

    @Test
    void requestAndPartialRoundTripOverTheWire() throws Exception {
        Fixture f = fixture(2);
        BridgeService coordinator = service(f, false);
        BridgeService op1 = service(f, false, 0);
        VaultReleaseRequest request = coordinator.buildVaultReleaseRequest(
                f.anchor(), f.burn(), f.store());
        VaultReleaseRequest decoded = VaultReleaseRequest.fromBytes(request.toBytes());
        assertEquals(request.key(), decoded.key());
        VaultReleasePartialSignature partial = op1.signVaultReleaseRequest(decoded, f.store());
        VaultReleasePartialSignature decodedPartial =
                VaultReleasePartialSignature.fromBytes(partial.toBytes());
        assertEquals(partial.getOperatorPubkey(), decodedPartial.getOperatorPubkey());
        assertEquals(partial.getSignature(), decodedPartial.getSignature());
        VaultReleasePartialSubmission submission =
                VaultReleasePartialSubmission.fromBytes(new VaultReleasePartialSubmission(
                        decoded, decodedPartial).toBytes());
        assertEquals(request.key(), submission.getRequest().key());
        assertEquals(partial.getSignature(), submission.getPartial().getSignature());
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }
}
