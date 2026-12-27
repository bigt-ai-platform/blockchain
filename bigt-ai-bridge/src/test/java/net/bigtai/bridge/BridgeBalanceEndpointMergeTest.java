package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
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
        final AtomicInteger blockRequests = new AtomicInteger();

        L0Endpoint(byte[] balancesJson, Block lockBlock) throws Exception {
            this(balancesJson, lockBlock, false);
        }

        L0Endpoint(byte[] balancesJson, Block lockBlock, boolean arrayOnly) throws Exception {
            this(balancesJson, Json.jsonmapper().writeValueAsBytes(Map.of(
                    "dataHex", Utils.HEX.encode(lockBlock.bitcoinSerialize()))), arrayOnly);
        }

        L0Endpoint(byte[] balancesJson, byte[] blockResponseBody) throws Exception {
            this(balancesJson, blockResponseBody, false);
        }

        L0Endpoint(byte[] balancesJson, byte[] blockResponseBody, boolean arrayOnly)
                throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/getBalances", exchange -> {
                balanceRequests.incrementAndGet();
                byte[] request = exchange.getRequestBody().readAllBytes();
                byte[] response = balancesJson;
                if (arrayOnly && new String(request, java.nio.charset.StandardCharsets.UTF_8)
                        .trim().startsWith("{")) {
                    // Pre-paging L0: getBalances reads a JSON array and the
                    // object body fails inside the handler with errorcode 100.
                    response = Json.jsonmapper().writeValueAsBytes(
                            Map.of("errorcode", 100, "message", "internal server error"));
                }
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
                exchange.close();
            });
            server.createContext("/getBlockByHash", exchange -> {
                blockRequests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, blockResponseBody.length);
                exchange.getResponseBody().write(blockResponseBody);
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

    /** Review fix fixture: a paged endpoint honoring the stable output cursor. */
    private static final class PagedL0Endpoint implements AutoCloseable {
        final HttpServer server;
        final AtomicInteger balanceRequests = new AtomicInteger();
        final List<UTXO> outputs;
        final Block lockBlock;

        PagedL0Endpoint(List<UTXO> outputs, Block lockBlock) throws Exception {
            this.outputs = new ArrayList<>(outputs);
            this.lockBlock = lockBlock;
            this.outputs.sort(java.util.Comparator
                    .comparing((UTXO u) -> u.getTxHash() == null ? "" : u.getTxHash().toString())
                    .thenComparingLong(UTXO::getIndex));
            byte[] blockResponse = Json.jsonmapper().writeValueAsBytes(Map.of(
                    "dataHex", Utils.HEX.encode(lockBlock.bitcoinSerialize())));
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/getBalances", exchange -> {
                balanceRequests.incrementAndGet();
                byte[] requestBody = exchange.getRequestBody().readAllBytes();
                @SuppressWarnings("unchecked")
                Map<String, Object> request = Json.jsonmapper().readValue(requestBody, Map.class);
                String afterHash = request.get("afterTxHash") == null ? null
                        : request.get("afterTxHash").toString();
                long afterIndex = request.get("afterIndex") instanceof Number number
                        ? number.longValue() : 0L;
                int limit = request.get("limit") instanceof Number number
                        ? number.intValue() : BridgeService.BALANCE_PAGE_LIMIT;
                List<UTXO> filtered = new ArrayList<>();
                for (UTXO utxo : outputs) {
                    if (afterHash != null) {
                        int cmp = utxo.getTxHash().toString().compareTo(afterHash);
                        if (cmp < 0 || (cmp == 0 && utxo.getIndex() <= afterIndex)) {
                            continue;
                        }
                    }
                    filtered.add(utxo);
                }
                boolean hasMore = filtered.size() > limit;
                List<UTXO> page = hasMore ? new ArrayList<>(filtered.subList(0, limit)) : filtered;
                Map<String, Object> response = new HashMap<>();
                response.put("outputs", page);
                response.put("hasMore", hasMore);
                if (!page.isEmpty()) {
                    UTXO last = page.get(page.size() - 1);
                    response.put("nextTxHash", last.getTxHash().toString());
                    response.put("nextIndex", last.getIndex());
                }
                byte[] json = Json.jsonmapper().writeValueAsBytes(response);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, json.length);
                exchange.getResponseBody().write(json);
                exchange.close();
            });
            server.createContext("/getBlockByHash", exchange -> {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, blockResponse.length);
                exchange.getResponseBody().write(blockResponse);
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

    private static Sha256Hash hashBelow(String upperHex, int marker) {
        byte[] raw = new byte[32];
        // Fixed deterministic outpoint key: all leading bytes zero except the
        // last four, which are below any realistic lock tx hash prefix.
        raw[28] = (byte) (marker >>> 24);
        raw[29] = (byte) (marker >>> 16);
        raw[30] = (byte) (marker >>> 8);
        raw[31] = (byte) marker;
        Sha256Hash candidate = Sha256Hash.wrap(raw);
        if (candidate.toString().compareTo(upperHex) >= 0) {
            raw[0] = (byte) 0xff;
            // Not actually below; callers only use this helper with the
            // fixture's lock hash and assert the ordering precondition.
            candidate = Sha256Hash.wrap(raw);
        }
        return candidate;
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

    private static byte[] balancesJson(UTXO... outputs) throws Exception {
        return Json.jsonmapper().writeValueAsBytes(Map.of("outputs", List.of(outputs)));
    }

    /**
     * C1 (latest review): a lying first endpoint returning a large fabricated
     * balance flood with slow block replies must not consume the poll budget
     * before the honest endpoint's real lock is reached.
     */
    private static final class SlowFloodEndpoint implements AutoCloseable {
        final HttpServer server;
        final AtomicInteger balanceRequests = new AtomicInteger();
        final AtomicInteger blockRequests = new AtomicInteger();

        SlowFloodEndpoint(List<UTXO> outputs, Block block, long blockDelayMs)
                throws Exception {
            byte[] balances = Json.jsonmapper().writeValueAsBytes(
                    Map.of("outputs", outputs));
            byte[] blockResponse = Json.jsonmapper().writeValueAsBytes(Map.of(
                    "dataHex", Utils.HEX.encode(block.bitcoinSerialize())));
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/getBalances", exchange -> {
                balanceRequests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, balances.length);
                exchange.getResponseBody().write(balances);
                exchange.close();
            });
            server.createContext("/getBlockByHash", exchange -> {
                blockRequests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                if (blockDelayMs > 0) {
                    try {
                        Thread.sleep(blockDelayMs);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                }
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, blockResponse.length);
                exchange.getResponseBody().write(blockResponse);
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


    /** Hostile balance endpoint that never stops paging on its own. */
    private static final class AbusivePagedEndpoint implements AutoCloseable {
        enum Mode { EMPTY_HAS_MORE, REPEATED_CURSOR, BACKWARD_CURSOR }

        final HttpServer server;
        final AtomicInteger balanceRequests = new AtomicInteger();

        AbusivePagedEndpoint(Mode mode, UTXO decoy) throws Exception {
            byte[] decoyJson = Json.jsonmapper().writeValueAsBytes(Map.of());
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/getBalances", exchange -> {
                int requestNo = balanceRequests.incrementAndGet();
                exchange.getRequestBody().readAllBytes();
                if (requestNo > 20) {
                    exchange.sendResponseHeaders(500, -1);
                    exchange.close();
                    return;
                }
                Map<String, Object> response = new HashMap<>();
                if (mode == Mode.EMPTY_HAS_MORE) {
                    response.put("outputs", List.of());
                    response.put("hasMore", true);
                    response.put("nextTxHash",
                            Sha256Hash.of(("empty-" + requestNo).getBytes()).toString());
                    response.put("nextIndex", 0L);
                } else {
                    response.put("outputs", List.of(decoy));
                    response.put("hasMore", true);
                    if (mode == Mode.REPEATED_CURSOR) {
                        response.put("nextTxHash", "f".repeat(64));
                        response.put("nextIndex", 1L);
                    } else {
                        response.put("nextTxHash", requestNo == 1 ? "f".repeat(64) : "0".repeat(63) + "1");
                        response.put("nextIndex", requestNo == 1 ? 5L : 1L);
                    }
                }
                byte[] json = Json.jsonmapper().writeValueAsBytes(response);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, json.length);
                exchange.getResponseBody().write(json);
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

    @Test
    void legacyArrayOnlyL0FallsBackFromPagedBodyAndMints() throws Exception {
        Fixture f = fixture();
        try (L0Endpoint legacy = new L0Endpoint(f.lockBalancesJson(), f.lockBlock(), true)) {
            AnchorConfiguration anchorConfig = anchorConfiguration(f.service());
            anchorConfig.setL0Url(legacy.base());

            f.service().processPegInFromL0(f.fake().proxy());

            assertEquals(1, f.saver().saved.size(),
                    "a legacy L0 that rejects the paged body must still mint on the array request");
            assertEquals(2, legacy.balanceRequests.get(),
                    "one rejected paged request followed by one legacy array request");
        }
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
    void firstReplyWithFalseConfirmedFlagDoesNotHideTheConfirmedLock() throws Exception {
        Fixture f = fixture();
        UTXO unconfirmed = copyUtxo(f.lockUtxo(), false, f.lockUtxo().getValue());
        byte[] lyingBalances = balancesJson(unconfirmed);
        try (L0Endpoint lying = new L0Endpoint(lyingBalances, f.lockBlock());
                L0Endpoint honest = new L0Endpoint(f.lockBalancesJson(), f.lockBlock())) {
            AnchorConfiguration anchorConfig = anchorConfiguration(f.service());
            anchorConfig.setL0Urls(List.of(lying.base(), honest.base()));

            f.service().processPegInFromL0(f.fake().proxy());

            assertEquals(1, f.saver().saved.size(),
                    "a lying first confirmed=false reply must not shadow the honest lock");
            assertTrue(lying.balanceRequests.get() >= 1);
            assertTrue(honest.balanceRequests.get() >= 1);
        }
    }

    @Test
    void firstReplyWithWrongValueDoesNotHideTheHonestLock() throws Exception {
        Fixture f = fixture();
        UTXO wrongValue = copyUtxo(f.lockUtxo(), true,
                Coin.valueOf(AMOUNT * 2, NetworkParameters.BIGT_AI_TOKENID));
        byte[] lyingBalances = balancesJson(wrongValue);
        try (L0Endpoint lying = new L0Endpoint(lyingBalances, f.lockBlock());
                L0Endpoint honest = new L0Endpoint(f.lockBalancesJson(), f.lockBlock())) {
            AnchorConfiguration anchorConfig = anchorConfiguration(f.service());
            anchorConfig.setL0Urls(List.of(lying.base(), honest.base()));

            f.service().processPegInFromL0(f.fake().proxy());

            assertEquals(1, f.saver().saved.size(),
                    "a lying first wrong-value reply must not shadow the honest lock");
            assertTrue(lying.balanceRequests.get() >= 1);
            assertTrue(honest.balanceRequests.get() >= 1);
        }
    }

    @Test
    void wrongBlockFromFirstEndpointDoesNotHideTheHonestBlock() throws Exception {
        Fixture f = fixture();
        Block wrongBlock = UtilGeneseBlock.createGenesis(f.params());
        if (wrongBlock.getHash().equals(f.lockBlock().getHash())) {
            wrongBlock = Block.createBlock(f.params(), wrongBlock, wrongBlock);
            wrongBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        }
        byte[] wrongBlockResponse = Json.jsonmapper().writeValueAsBytes(Map.of(
                "dataHex", Utils.HEX.encode(wrongBlock.bitcoinSerialize())));
        try (L0Endpoint lying = new L0Endpoint(f.lockBalancesJson(), wrongBlockResponse);
                L0Endpoint honest = new L0Endpoint(f.lockBalancesJson(), f.lockBlock())) {
            AnchorConfiguration anchorConfig = anchorConfiguration(f.service());
            anchorConfig.setL0Urls(List.of(lying.base(), honest.base()));

            f.service().processPegInFromL0(f.fake().proxy());

            assertEquals(1, f.saver().saved.size(),
                    "a wrong block from the first endpoint must not hide the honest block");
            assertTrue(lying.blockRequests.get() >= 1, "the lying block endpoint was queried");
            assertTrue(honest.blockRequests.get() >= 1, "the honest block endpoint was queried");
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

    @Test
    void lyingEndpointFakeFloodDoesNotStarveTheHonestLock() throws Exception {
        Fixture f = fixture();
        List<UTXO> fakes = new ArrayList<>();
        for (int i = 0; i < BridgeService.MAX_BALANCE_OUTPUTS_PER_ENDPOINT; i++) {
            UTXO fake = copyUtxo(f.lockUtxo(), true, f.lockUtxo().getValue());
            fake.setHash(Sha256Hash.of(("flood-tx-" + i).getBytes()));
            fake.setBlockHash(Sha256Hash.of(("flood-block-" + i).getBytes()));
            fake.setIndex(0);
            fakes.add(fake);
        }
        try (SlowFloodEndpoint lying = new SlowFloodEndpoint(fakes, f.lockBlock(), 15L);
                L0Endpoint honest = new L0Endpoint(f.lockBalancesJson(), f.lockBlock())) {
            AnchorConfiguration anchorConfig = anchorConfiguration(f.service());
            anchorConfig.setL0Urls(List.of(lying.base(), honest.base()));

            assertTimeoutPreemptively(java.time.Duration.ofSeconds(8), () -> {
                try {
                    f.service().processPegInFromL0(f.fake().proxy());
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, "the honest lock must be reached without waiting behind the fabricated flood");

            assertEquals(1, f.saver().saved.size(),
                    "the honest lock must mint exactly once despite the lying flood");
            assertTrue(honest.balanceRequests.get() >= 1,
                    "the honest endpoint must be queried");
        }
    }

    @Test
    void balanceCapResumesPastThousandOutputsOnTheNextPoll() throws Exception {
        Fixture f = fixture();
        List<UTXO> rows = new ArrayList<>();
        int decoys = BridgeService.MAX_BALANCE_OUTPUTS_PER_ENDPOINT;
        String lockHash = f.lockTx().getHash().toString();
        for (int i = 0; i < decoys; i++) {
            Sha256Hash decoyHash = hashBelow(lockHash, i + 1);
            assertTrue(decoyHash.toString().compareTo(lockHash) < 0,
                    "test fixture requires decoys ordered before the lock output");
            UTXO decoy = copyUtxo(f.lockUtxo(), false, f.lockUtxo().getValue());
            decoy.setHash(decoyHash);
            decoy.setBlockHash(Sha256Hash.of(("decoy-block-" + i).getBytes()));
            decoy.setIndex(0);
            rows.add(decoy);
        }
        rows.add(f.lockUtxo());
        try (PagedL0Endpoint endpoint = new PagedL0Endpoint(rows, f.lockBlock())) {
            AnchorConfiguration anchorConfig = anchorConfiguration(f.service());
            anchorConfig.setL0Url(endpoint.base());

            f.service().processPegInFromL0(f.fake().proxy());
            assertEquals(0, f.saver().saved.size(),
                    "the first poll sees only the bounded 1000-output window; the honest lock is after it");
            assertNotNull(f.fake().posState.get(BridgeService.BALANCE_CURSOR_SERVICE
                    + "\u0000" + f.params().getChainId() + "|"
                    + Sha256Hash.of(endpoint.base().getBytes())),
                    "the poll must persist a stable resume cursor");

            f.service().processPegInFromL0(f.fake().proxy());
            assertEquals(1, f.saver().saved.size(),
                    "the next poll resumes past the cap and mints the hidden honest lock exactly once");
            assertTrue(endpoint.balanceRequests.get() >= 6,
                    "five bounded pages in poll one plus the resumed page");
        }
    }

    @FunctionalInterface
    private interface BalanceResponder {
        Map<String, Object> respond(int requestNumber, Map<String, Object> request);
    }

    private static Map<String, Object> pageResponse(List<UTXO> outputs, boolean hasMore,
            String nextTxHash, Long nextIndex) {
        Map<String, Object> response = new HashMap<>();
        response.put("outputs", outputs);
        response.put("hasMore", hasMore);
        if (nextTxHash != null) {
            response.put("nextTxHash", nextTxHash);
        }
        if (nextIndex != null) {
            response.put("nextIndex", nextIndex);
        }
        return response;
    }

    private static final class ScriptedBalanceEndpoint implements AutoCloseable {
        final HttpServer server;
        final AtomicInteger balanceRequests = new AtomicInteger();

        ScriptedBalanceEndpoint(BalanceResponder responder, byte[] blockResponse)
                throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/getBalances", exchange -> {
                byte[] body = exchange.getRequestBody().readAllBytes();
                @SuppressWarnings("unchecked")
                Map<String, Object> request = Json.jsonmapper().readValue(body, Map.class);
                Map<String, Object> response = responder.respond(
                        balanceRequests.incrementAndGet(), request);
                byte[] json = Json.jsonmapper().writeValueAsBytes(response);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, json.length);
                exchange.getResponseBody().write(json);
                exchange.close();
            });
            server.createContext("/getBlockByHash", exchange -> {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, blockResponse.length);
                exchange.getResponseBody().write(blockResponse);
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

    private static void assertBadPagerMintsOnce(BalanceResponder responder, String label)
            throws Exception {
        Fixture f = fixture();
        byte[] blockResponse = Json.jsonmapper().writeValueAsBytes(Map.of(
                "dataHex", Utils.HEX.encode(f.lockBlock().bitcoinSerialize())));
        try (ScriptedBalanceEndpoint bad = new ScriptedBalanceEndpoint(responder, blockResponse);
                L0Endpoint honest = new L0Endpoint(f.lockBalancesJson(), f.lockBlock())) {
            AnchorConfiguration anchorConfig = anchorConfiguration(f.service());
            anchorConfig.setL0Urls(List.of(bad.base(), honest.base()));
            assertTimeoutPreemptively(java.time.Duration.ofSeconds(5), () -> {
                try {
                    f.service().processPegInFromL0(f.fake().proxy());
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            }, label + " must stop paging within the poll budget");
            assertEquals(1, f.saver().saved.size(),
                    label + ": the honest lock must mint exactly once");
            assertTrue(bad.balanceRequests.get() <= 4,
                    label + ": stop on the non-advancing page instead of paging on (requests="
                            + bad.balanceRequests.get() + ")");
            assertTrue(honest.balanceRequests.get() >= 1,
                    label + ": the honest endpoint must be queried");
        }
    }

    @Test
    void emptyPageWithHasMoreStopsAndHonestLockMintsOnce() throws Exception {
        String cursor = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        assertBadPagerMintsOnce(
                (requestNumber, request) -> pageResponse(List.of(), true, cursor, 0L),
                "empty page with hasMore=true");
    }

    @Test
    void repeatedCursorStopsAndHonestLockMintsOnce() throws Exception {
        String cursor = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
        assertBadPagerMintsOnce((requestNumber, request) -> {
            Object afterHash = request.get("afterTxHash");
            Object afterIndex = request.get("afterIndex");
            Long index = afterIndex instanceof Number number ? number.longValue() : 0L;
            List<UTXO> page = java.util.Collections.singletonList(null);
            if (afterHash instanceof String same) {
                return pageResponse(page, true, same, index);
            }
            return pageResponse(page, true, cursor, 0L);
        }, "repeated cursor");
    }

    @Test
    void backwardCursorStopsAndHonestLockMintsOnce() throws Exception {
        String high = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
        String low = "0000000000000000000000000000000000000000000000000000000000000000";
        assertBadPagerMintsOnce((requestNumber, request) ->
                requestNumber == 1
                        ? pageResponse(java.util.Collections.singletonList(null), true, high, 9L)
                        : pageResponse(java.util.Collections.singletonList(null), true, low, 0L),
                "backward cursor");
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
    @Test
    void hostileEmptyPageWithHasMoreDoesNotSpinAndHonestLockMintsOnce() throws Exception {
        assertAbusivePaginationEndsAndHonestLockMintsOnce(
                AbusivePagedEndpoint.Mode.EMPTY_HAS_MORE);
    }

    @Test
    void repeatedCursorDoesNotSpinAndHonestLockMintsOnce() throws Exception {
        assertAbusivePaginationEndsAndHonestLockMintsOnce(
                AbusivePagedEndpoint.Mode.REPEATED_CURSOR);
    }

    @Test
    void backwardCursorDoesNotSpinAndHonestLockMintsOnce() throws Exception {
        assertAbusivePaginationEndsAndHonestLockMintsOnce(
                AbusivePagedEndpoint.Mode.BACKWARD_CURSOR);
    }

    private void assertAbusivePaginationEndsAndHonestLockMintsOnce(
            AbusivePagedEndpoint.Mode mode) throws Exception {
        Fixture f = fixture();
        UTXO decoy = copyUtxo(f.lockUtxo(), false, f.lockUtxo().getValue());
        decoy.setHash(Sha256Hash.of(("decoy-" + mode).getBytes()));
        decoy.setBlockHash(Sha256Hash.of(("decoy-block-" + mode).getBytes()));
        decoy.setIndex(0);
        try (AbusivePagedEndpoint abusive = new AbusivePagedEndpoint(mode, decoy);
                L0Endpoint honest = new L0Endpoint(f.lockBalancesJson(), f.lockBlock())) {
            AnchorConfiguration anchorConfig = anchorConfiguration(f.service());
            anchorConfig.setL0Urls(List.of(abusive.base(), honest.base()));

            f.service().processPegInFromL0(f.fake().proxy());

            assertEquals(1, f.saver().saved.size(),
                    "the honest lock must mint exactly once despite the hostile paging ("
                            + mode + ")");
            assertTrue(abusive.balanceRequests.get()
                            <= BridgeService.MAX_BALANCE_PAGES_PER_ENDPOINT + 1,
                    "abusive paging must stop at the page bound, got "
                            + abusive.balanceRequests.get() + " (" + mode + ")");
            assertTrue(honest.balanceRequests.get() >= 1,
                    "the honest endpoint must be queried after the abusive one (" + mode + ")");
        }
    }

}
