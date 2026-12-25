package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.response.GetBalancesResponse;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.service.BlockSaveService;
import net.bigtai.server.service.CacheBlockPrototypeService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * N3 (2026-12-25 review): the first decodable getBalances reply must not be
 * trusted when a lying endpoint hides a lock that an honest endpoint reports.
 * Candidates from every endpoint are merged, and the existing block/value/
 * destination proof checks still decide what mints.
 */
class BridgeBalanceEndpointMergeTest {

    private static final long AMOUNT = 50_000L;

    private static final class FakeBlockSaveService extends BlockSaveService {
        final List<Block> saved = new ArrayList<>();
        TestBridgeStore fake;

        @Override
        public void saveBlockPermissive(Block block, BlockStoreInterface store) {
            saved.add(block);
            if (fake != null) {
                fake.blocks.put(block.getHash(), block);
            }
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
                    Sha256Hash.of(("n3-issue-prev-" + (++nonce)).getBytes()),
                    Sha256Hash.of(("n3-issue-branch-" + nonce).getBytes()),
                    BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        }
    }

    private static final class L0Endpoint implements AutoCloseable {
        final HttpServer server;
        final AtomicInteger balanceRequests = new AtomicInteger();

        L0Endpoint(byte[] balancesJson, Block lockBlock) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/getBalances", exchange -> {
                balanceRequests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, balancesJson.length);
                exchange.getResponseBody().write(balancesJson);
                exchange.close();
            });
            server.createContext("/getBlockByHash", exchange -> {
                exchange.getRequestBody().readAllBytes();
                byte[] response = Json.jsonmapper().writeValueAsBytes(Map.of(
                        "dataHex", Utils.HEX.encode(lockBlock.bitcoinSerialize())));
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

    private record Fixture(TestParams params, TestBridgeStore fake, Address vaultAddress,
            Script vaultScript, Block lockBlock, Transaction lockTx, UTXO lockUtxo,
            byte[] lockBalancesJson, byte[] emptyBalancesJson, BridgeService service,
            FakeBlockSaveService saver) {
    }

    private static Fixture fixture() throws Exception {
        TestParams params = new TestParams();
        PQKey vaultKey = PQKey.createNew();
        PQKey issuanceKey = PQKey.createNew();
        params.setBridgeVaultScripts(Map.of());
        Address vaultAddress = Address.fromHash160(params, vaultKey.getPubKeyHash());
        Script vaultScript = ScriptBuilder.createOutputScript(vaultAddress);
        PQKey beneficiaryKey = PQKey.createNew();
        Address beneficiary = Address.fromHash160(params, beneficiaryKey.getPubKeyHash());

        Block genesis = UtilGeneseBlock.createGenesis(params);
        Transaction lockTx = new Transaction(params);
        lockTx.addInput(TransactionInput.fromScriptBytes(params, lockTx, new byte[0]));
        lockTx.addOutput(Coin.valueOf(AMOUNT, NetworkParameters.BIGT_AI_TOKENID), vaultAddress);
        lockTx.setDataClassName("PegInInfo");
        lockTx.setData(Json.jsonmapper().writeValueAsBytes(Map.of(
                "chainId", params.getChainId())));
        lockTx.setToAddressInSubtangle(beneficiary.getHash160());
        Block lockBlock = Block.createBlock(params, genesis, genesis);
        lockBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        lockBlock.addTransaction(lockTx);

        UTXO lockUtxo = new UTXO();
        lockUtxo.setBlockHash(lockBlock.getHash());
        lockUtxo.setHash(lockTx.getHash());
        lockUtxo.setIndex(0);
        lockUtxo.setValue(Coin.valueOf(AMOUNT, NetworkParameters.BIGT_AI_TOKENID));
        lockUtxo.setTokenid(Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID));
        lockUtxo.setAddress(vaultAddress.toBase58());
        lockUtxo.setScript(vaultScript);
        lockUtxo.setConfirmed(true);
        lockUtxo.setSpent(false);

        byte[] lockBalances = Json.jsonmapper().writeValueAsBytes(
                Map.of("outputs", List.of(lockUtxo)));
        byte[] emptyBalances = Json.jsonmapper().writeValueAsBytes(
                Map.of("outputs", List.of()));

        TestBridgeStore fake = new TestBridgeStore();
        fake.params = params;
        FakeBlockSaveService saver = new FakeBlockSaveService();
        saver.fake = fake;
        BridgeService service = new BridgeService();
        BridgeConfiguration bridgeConfig = new BridgeConfiguration();
        bridgeConfig.setActive(true);
        bridgeConfig.setRequireFinality(false);
        bridgeConfig.setAllowUnfinalizedIssuance(true);
        bridgeConfig.setTrustedL0Source(true);
        bridgeConfig.setVaultPubKeyHex(Utils.HEX.encode(vaultKey.getPublicKeyBytes()));
        bridgeConfig.setIssuancePubKeyHex(Utils.HEX.encode(issuanceKey.getPublicKeyBytes()));
        bridgeConfig.setIssuancePriKeyHex(issuanceKey.getPrivateKeySeedAsHex());
        AnchorConfiguration anchorConfig = new AnchorConfiguration();
        set(service, "bridgeConfiguration", bridgeConfig);
        set(service, "anchorConfiguration", anchorConfig);
        set(service, "networkParameters", params);
        set(service, "blockSaveService", saver);
        set(service, "cacheBlockPrototypeService", new FakeBlockPrototype(params));
        set(service, "jsonmapper", Json.jsonmapper());
        return new Fixture(params, fake, vaultAddress, vaultScript, lockBlock, lockTx,
                lockUtxo, lockBalances, emptyBalances, service, saver);
    }

    @Test
    void hidingFirstEndpointStillMintsOnceFromTheHonestEndpoint() throws Exception {
        Fixture f = fixture();
        GetBalancesResponse parsed = Json.jsonmapper().readValue(f.lockBalancesJson(), GetBalancesResponse.class);
        assertNotNull(parsed.getOutputs());
        assertEquals(1, parsed.getOutputs().size());
        assertEquals(f.lockUtxo().getBlockHash(), parsed.getOutputs().get(0).getBlockHash());
        try (L0Endpoint hiding = new L0Endpoint(f.emptyBalancesJson(), f.lockBlock());
                L0Endpoint honest = new L0Endpoint(f.lockBalancesJson(), f.lockBlock())) {
            AnchorConfiguration anchorConfig = anchorConfiguration(f.service());
            anchorConfig.setL0Urls(List.of(hiding.base(), honest.base()));

            f.service().processPegInFromL0(f.fake().proxy());

            assertEquals(1, f.saver().saved.size(),
                    "the lock hidden by the first endpoint must still mint exactly once");
            Block issued = f.saver().saved.get(0);
            assertEquals(1, issued.getTransactions().size());
            Transaction issuance = issued.getTransactions().get(0);
            assertEquals(L1CrosstangleHandler.ISSUE_WRAPPED_TOKEN_DATA_CLASS,
                    issuance.getDataClassName());
            assertNotNull(issuance.getData());
            assertTrue(hiding.balanceRequests.get() >= 1, "the hiding endpoint was queried");
            assertTrue(honest.balanceRequests.get() >= 1, "the honest endpoint was queried");
        }
    }

    @Test
    void onlyBadEndpointsMintNothing() throws Exception {
        Fixture f = fixture();
        try (L0Endpoint hiding = new L0Endpoint(f.emptyBalancesJson(), f.lockBlock())) {
            AnchorConfiguration anchorConfig = anchorConfiguration(f.service());
            anchorConfig.setL0Url(hiding.base());

            f.service().processPegInFromL0(f.fake().proxy());

            assertEquals(0, f.saver().saved.size(),
                    "a lock reported by no endpoint must not mint");
            assertTrue(hiding.balanceRequests.get() >= 1);
        }
    }

    private static AnchorConfiguration anchorConfiguration(BridgeService service) throws Exception {
        Field field = BridgeService.class.getDeclaredField("anchorConfiguration");
        field.setAccessible(true);
        return (AnchorConfiguration) field.get(service);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
