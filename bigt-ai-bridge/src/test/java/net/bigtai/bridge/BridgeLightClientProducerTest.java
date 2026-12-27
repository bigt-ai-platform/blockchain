package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import net.bigtai.bridge.lightclient.BridgeCheckpointCertificate;
import net.bigtai.bridge.lightclient.BridgeLightClientState;
import net.bigtai.bridge.lightclient.BridgeLightClientStore;
import net.bigtai.bridge.lightclient.BridgeLightClientUpdate;
import net.bigtai.bridge.lightclient.BridgeProofBundle;
import net.bigtai.bridge.lightclient.ValidatorSetSnapshot;
import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockMerkleProof;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.Coin;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.BlockSaveService;
import net.bigtai.server.service.CacheBlockPrototypeService;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * C1/C2 (2026-12-26 review) producer regressions for the light-client bridge:
 * a valid finalized proof must mint even when the endpoint reports the lock
 * unconfirmed, a confirmed claim without a valid proof must not mint, and the
 * update/mint producers must verify against the confirmed branch state rather
 * than an orphaned local light-client row.
 */
class BridgeLightClientProducerTest {

    private static final long AMOUNT = 777L;

    @AfterEach
    void clearSnapshotCache() throws Exception {
        Field cache = BridgeLightClientStore.class.getDeclaredField("SNAPSHOT_CACHE");
        cache.setAccessible(true);
        ((Map<?, ?>) cache.get(null)).clear();
    }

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
                    Sha256Hash.of(("lc-proto-prev-" + (++nonce)).getBytes()),
                    Sha256Hash.of(("lc-proto-branch-" + nonce).getBytes()),
                    BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        }
    }

    private static final class Fixture {
        TestParams params;
        TestBridgeStore fake;
        Block genesis;
        Block lockBlock;
        Transaction lockTx;
        UTXO lockUtxo;
        byte[] proofEnvelope;
        byte[] updateEnvelope;
        BridgeService service;
        FakeBlockSaveService saver;
        Address beneficiary;
    }

    private static Fixture fixture() throws Exception {
        Fixture f = new Fixture();
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        f.params = params;
        PQKey vaultKey = PQKey.createNew();
        PQKey beneficiaryKey = PQKey.createNew();
        Address vaultAddress = Address.fromHash160(params, vaultKey.getPubKeyHash());
        Script vaultScript = ScriptBuilder.createOutputScript(vaultAddress);
        params.setBridgeVaultScripts(Map.of(params.getChainId(),
                Utils.HEX.encode(vaultScript.getProgram())));
        Address beneficiary = Address.fromHash160(params, beneficiaryKey.getPubKeyHash());
        f.beneficiary = beneficiary;

        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash cp0 = Sha256Hash.of("lc-producer-cp0".getBytes());
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + cp0 + ":"
                + Utils.HEX.encode(set.toByteArray())));

        Block genesis = UtilGeneseBlock.createGenesis(params);
        f.genesis = genesis;
        Transaction lockTx = new Transaction(params);
        lockTx.addInput(TransactionInput.fromScriptBytes(params, lockTx, new byte[0]));
        lockTx.addOutput(Coin.valueOf(AMOUNT, NetworkParameters.BIGT_AI_TOKENID), vaultAddress);
        lockTx.setDataClassName("PegInInfo");
        lockTx.setData(Json.jsonmapper().writeValueAsBytes(Map.of(
                "chainId", params.getChainId())));
        lockTx.setToAddressInSubtangle(beneficiary.getHash160());
        f.lockTx = lockTx;
        Block lockBlock = Block.createBlock(params, genesis, genesis);
        lockBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        lockBlock.addTransaction(lockTx);
        f.lockBlock = lockBlock;

        UTXO utxo = new UTXO();
        utxo.setBlockHash(lockBlock.getHash());
        utxo.setHash(lockTx.getHash());
        utxo.setIndex(0);
        utxo.setValue(Coin.valueOf(AMOUNT, NetworkParameters.BIGT_AI_TOKENID));
        utxo.setTokenid(Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID));
        utxo.setAddress(vaultAddress.toBase58());
        utxo.setScript(vaultScript);
        utxo.setConfirmed(false);
        utxo.setSpent(false);
        f.lockUtxo = utxo;

        Sha256Hash cp1 = lockBlock.getHash();
        Sha256Hash root1 = MerkleProof.computeRoot(List.of(cp1));
        Sha256Hash cp2 = Sha256Hash.of("lc-producer-cp2".getBytes());
        Sha256Hash root2 = MerkleProof.computeRoot(List.of(cp2));
        MerkleProof blockProof = MerkleProof.buildProofFor(List.of(cp1), cp1);
        BlockMerkleProof txProof = BlockMerkleProof.build(List.of(lockTx.getWitnessHash()), 0);
        BridgeCheckpointCertificate c01 = cert("L0", 0, cp0, 1, cp1, root1, set, validator);
        BridgeCheckpointCertificate c12 = cert("L0", 1, cp1, 2, cp2, root2, set, validator);
        BridgeProofBundle bundle = new BridgeProofBundle("L0", 1, cp1, root1,
                List.of(c01, c12), lockBlock.bitcoinSerialize(), 0, txProof, blockProof);
        f.proofEnvelope = envelope(bundle.toByteArray());
        BridgeLightClientUpdate update = new BridgeLightClientUpdate("L0", 1, cp1, root1,
                List.of(c01, c12));
        f.updateEnvelope = envelope(update.toByteArray());

        TestBridgeStore fake = new TestBridgeStore();
        fake.params = params;
        fake.blocks.put(genesis.getHash(), genesis);
        fake.blocks.put(lockBlock.getHash(), lockBlock);
        TXReward tip = new TXReward();
        tip.setBlockHash(genesis.getHash());
        tip.setChainLength(0L);
        fake.maxReward = tip;
        f.fake = fake;

        FakeBlockSaveService saver = new FakeBlockSaveService();
        f.saver = saver;
        BridgeService service = new BridgeService();
        BridgeConfiguration bridgeConfig = new BridgeConfiguration();
        bridgeConfig.setActive(true);
        bridgeConfig.setVaultPubKeyHex(Utils.HEX.encode(vaultKey.getPublicKeyBytes()));
        set(service, "bridgeConfiguration", bridgeConfig);
        set(service, "anchorConfiguration", new AnchorConfiguration());
        set(service, "networkParameters", params);
        set(service, "blockSaveService", saver);
        set(service, "cacheBlockPrototypeService", new FakeBlockPrototype(params));
        set(service, "jsonmapper", Json.jsonmapper());
        f.service = service;
        return f;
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

    private static byte[] envelope(byte[] payload) throws Exception {
        return Json.jsonmapper().writeValueAsBytes(
                Map.of("dataHex", Utils.HEX.encode(payload)));
    }

    private static final class L0Endpoint implements AutoCloseable {
        final HttpServer server;
        final AtomicInteger balanceRequests = new AtomicInteger();
        final AtomicInteger proofRequests = new AtomicInteger();
        final AtomicInteger updateRequests = new AtomicInteger();

        L0Endpoint(UTXO lockUtxo, Block lockBlock, byte[] proofEnvelope,
                byte[] updateEnvelope) throws Exception {
            List<UTXO> outputs = lockUtxo == null ? List.of() : List.of(lockUtxo);
            byte[] balances = Json.jsonmapper().writeValueAsBytes(
                    Map.of("outputs", outputs));
            byte[] blockResponse = Json.jsonmapper().writeValueAsBytes(
                    Map.of("dataHex", Utils.HEX.encode(lockBlock.bitcoinSerialize())));
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/getBalances", exchange -> {
                balanceRequests.incrementAndGet();
                respond(exchange, balances);
            });
            server.createContext("/getBlockByHash", exchange -> respond(exchange, blockResponse));
            server.createContext("/getBridgeProof", exchange -> {
                proofRequests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                if (proofEnvelope == null) {
                    exchange.sendResponseHeaders(404, -1);
                    exchange.close();
                    return;
                }
                respond(exchange, proofEnvelope);
            });
            server.createContext("/getBridgeUpdate", exchange -> {
                updateRequests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                if (updateEnvelope == null) {
                    exchange.sendResponseHeaders(404, -1);
                    exchange.close();
                    return;
                }
                respond(exchange, updateEnvelope);
            });
            server.start();
        }

        private static void respond(com.sun.net.httpserver.HttpExchange exchange, byte[] body)
                throws java.io.IOException {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        }

        String base() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    private static UTXO copyUtxo(UTXO source, boolean confirmed, Coin value) {
        UTXO out = new UTXO();
        out.setBlockHash(source.getBlockHash());
        out.setHash(source.getTxHash());
        out.setIndex(source.getIndex());
        out.setValue(value);
        out.setTokenid(source.getTokenId());
        out.setAddress(source.getAddress());
        out.setScript(source.getScript());
        out.setConfirmed(confirmed);
        out.setSpent(source.isSpent());
        return out;
    }

    private static void pointServiceAt(Fixture f, String base) {
        AnchorConfiguration anchorConfig = new AnchorConfiguration();
        anchorConfig.setL0Urls(List.of(base));
        try {
            set(f.service, "anchorConfiguration", anchorConfig);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void seedOrphanedLocalState(Fixture f) throws Exception {
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(PQKey.createNew().getPubKey(),
                        BigInteger.TEN)));
        BridgeLightClientState orphan = new BridgeLightClientState("L0", 5000,
                Sha256Hash.of("orphaned-current".getBytes()),
                Sha256Hash.of("orphaned-root".getBytes()), set);
        BridgeLightClientStore.apply("L0", orphan, Sha256Hash.of("orphan-anchor".getBytes()),
                f.fake.proxy());
        assertEquals(5000, BridgeLightClientStore.current("L0", f.params,
                f.fake.proxy()).getEpoch());
    }

    @Test
    void endpointReportedUnconfirmedLockIsStillMintedWithValidProof() throws Exception {
        Fixture f = fixture();
        try (L0Endpoint endpoint = new L0Endpoint(f.lockUtxo, f.lockBlock, f.proofEnvelope,
                f.updateEnvelope)) {
            pointServiceAt(f, endpoint.base());

            f.service.processPegInFromL0(f.fake.proxy());

            assertEquals(1, f.saver.saved.size(),
                    "a confirmed=false endpoint hint must not suppress a valid proof's mint");
            Transaction issuance = f.saver.saved.get(0).getTransactions().get(0);
            assertEquals(L1CrosstangleHandler.ISSUE_WRAPPED_TOKEN_DATA_CLASS,
                    issuance.getDataClassName());
            assertTrue(endpoint.proofRequests.get() >= 1);
            assertTrue(validOnL1(f, f.saver.saved.get(0)),
                    "the emitted mint block must pass L1 consensus validation");
        }
    }

    @Test
    void confirmedClaimWithoutValidProofIsNotMinted() throws Exception {
        Fixture f = fixture();
        UTXO confirmed = copyUtxo(f.lockUtxo, true, f.lockUtxo.getValue());
        try (L0Endpoint endpoint = new L0Endpoint(confirmed, f.lockBlock, null,
                f.updateEnvelope)) {
            pointServiceAt(f, endpoint.base());

            f.service.processPegInFromL0(f.fake.proxy());

            assertEquals(0, f.saver.saved.size(),
                    "confirmed=true without a valid finalized proof must not mint");
            assertTrue(endpoint.proofRequests.get() >= 1,
                    "the producer must still attempt the proof check");
        }
    }

    @Test
    void lyingEndpointCannotSuppressAnHonestEndpointLock() throws Exception {
        Fixture f = fixture();
        UTXO unconfirmed = copyUtxo(f.lockUtxo, false, f.lockUtxo.getValue());
        try (L0Endpoint lying = new L0Endpoint(null, f.lockBlock, f.proofEnvelope,
                f.updateEnvelope);
                L0Endpoint honest = new L0Endpoint(unconfirmed, f.lockBlock, f.proofEnvelope,
                        f.updateEnvelope)) {
            AnchorConfiguration anchorConfig = new AnchorConfiguration();
            anchorConfig.setL0Urls(List.of(lying.base(), honest.base()));
            set(f.service, "anchorConfiguration", anchorConfig);

            f.service.processPegInFromL0(f.fake.proxy());

            assertEquals(1, f.saver.saved.size(),
                    "a lying endpoint reporting no lock must not suppress the honest lock, "
                            + "even when the honest endpoint reports confirmed=false");
            assertTrue(lying.balanceRequests.get() >= 1, "the lying endpoint was queried");
            assertTrue(honest.balanceRequests.get() >= 1, "the honest endpoint was queried");
        }
    }

    @Test
    void postLightClientUpdateUsesBranchStateWhenLocalCurrentIsOrphaned() throws Exception {
        Fixture f = fixture();
        seedOrphanedLocalState(f);
        try (L0Endpoint endpoint = new L0Endpoint(f.lockUtxo, f.lockBlock, f.proofEnvelope,
                f.updateEnvelope)) {
            pointServiceAt(f, endpoint.base());

            assertTrue(f.service.postLightClientUpdate(f.fake.proxy()),
                    "branch state at epoch 0 must allow the valid epoch 1 update to advance");
            assertEquals(1, f.saver.saved.size());
            Transaction updateTx = f.saver.saved.get(0).getTransactions().get(0);
            assertEquals(L1CrosstangleHandler.BRIDGE_UPDATE_DATA_CLASS,
                    updateTx.getDataClassName());
            assertTrue(validOnL1(f, f.saver.saved.get(0)),
                    "the emitted update block must pass L1 consensus validation");
        }
    }

    @Test
    void fetchVerifiedProofFallsBackToBranchStateWhenLocalCurrentIsOrphaned() throws Exception {
        Fixture f = fixture();
        seedOrphanedLocalState(f);
        try (L0Endpoint endpoint = new L0Endpoint(f.lockUtxo, f.lockBlock, f.proofEnvelope,
                f.updateEnvelope)) {
            pointServiceAt(f, endpoint.base());

            f.service.processPegInFromL0(f.fake.proxy());

            assertEquals(1, f.saver.saved.size(),
                    "an orphaned local current row must not block a branch-valid mint proof");
            assertTrue(validOnL1(f, f.saver.saved.get(0)),
                    "the emitted mint block must pass L1 consensus validation");
        }
    }

    private static boolean validOnL1(Fixture f, Block block) throws Exception {
        L1CrosstangleHandler handler = new L1CrosstangleHandler(new BridgeConfiguration(),
                f.params);
        SolidityState state = handler.checkFull(SolidityContext.builder()
                .block(block).store(f.fake.proxy()).branchAnchor(f.genesis.getHash())
                .throwExceptions(true).build());
        return !state.isFailState();
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = BridgeService.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
