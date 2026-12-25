package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import net.bigtai.bridge.lightclient.ValidatorSetSnapshot;
import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.ReqCmd;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * F7: burn exclusion from later anchors must not trust an unverified L0
 * "confirmed" claim or an unconfirmed local anchor row. A burn that is wrongly
 * excluded disappears from every later anchor.
 */
class BurnAnchorInclusionTest {

    private static final String TOKEN_HEX =
            "abababababababababababababababababababababababababababababababab";
    private static final String VAULT_REF =
            "1111111111111111111111111111111111111111111111111111111111111111:0";

    private static final class FakeStore {
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Set<Sha256Hash> confirmed = new HashSet<>();
        final List<AnchorRecord> anchors = new ArrayList<>();

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "get":
                                return blocks.get(args[0]);
                            case "isBlockConfirmed":
                                return confirmed.contains(args[0]);
                            case "getBlocksInChainlengthInterval":
                                return new ArrayList<>(blocks.keySet());
                            case "getAllAnchors":
                                return new ArrayList<>(anchors);
                            case "getCurrentTimeMillis":
                                return System.currentTimeMillis();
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

    private static String newRecipient(NetworkParameters params) {
        return Address.fromHash160(params, PQKey.createNew().getPubKeyHash()).toBase58();
    }

    private static Block burnBlock(NetworkParameters params, String tag) throws Exception {
        return burnBlock(params, tag, newRecipient(params));
    }

    private static Block burnBlock(NetworkParameters params, String tag, String recipient)
            throws Exception {
        Block block = Block.setBlock7(params,
                Sha256Hash.of((tag + "-prev").getBytes()),
                Sha256Hash.of((tag + "-branch").getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(BridgeBurnInfo.DATA_CLASS);
        tx.setData(new BridgeBurnInfo(params.getChainId(), VAULT_REF, recipient, 1000L,
                TOKEN_HEX).toBytes());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private static List<LayerAnchor.AnchorBurn> collect(AnchorService service,
            BlockStoreInterface store) throws Exception {
        java.lang.reflect.Method collect = AnchorService.class
                .getDeclaredMethod("collectConfirmedBurns", BlockStoreInterface.class, long.class);
        collect.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<LayerAnchor.AnchorBurn> burns =
                (List<LayerAnchor.AnchorBurn>) collect.invoke(service, store, 10L);
        return burns;
    }

    private static AnchorRecord recordWithBurn(NetworkParameters params, Sha256Hash anchorBlock,
            String tag, boolean confirmed) throws Exception {
        return recordWithBurn(params, anchorBlock, tag, confirmed, newRecipient(params));
    }

    private static AnchorRecord recordWithBurn(NetworkParameters params, Sha256Hash anchorBlock,
            String tag, boolean confirmed, String recipient) throws Exception {
        AnchorRecord record = new AnchorRecord(params.getChainId(),
                Sha256Hash.of((tag + "-head").getBytes()), 10L,
                Sha256Hash.of((tag + "-root").getBytes()), "sig", anchorBlock, confirmed);
        record.setBurnJson(AnchorBurnList.toJson(List.of(
                new LayerAnchor.AnchorBurn(VAULT_REF, recipient, 1000L, TOKEN_HEX))));
        return record;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Test
    void unconfirmedLocalAnchorRowDoesNotHideItsBurn() throws Exception {
        NetworkParameters params = new TestParams();
        FakeStore fake = new FakeStore();
        Block burn = burnBlock(params, "unconfirmed-local");
        fake.blocks.put(burn.getHash(), burn);
        fake.confirmed.add(burn.getHash());
        // Local self-anchor whose L0 post failed / was never confirmed.
        fake.anchors.add(recordWithBurn(params,
                Sha256Hash.of("local-anchor-block".getBytes()), "unconfirmed-local-row",
                false));

        AnchorService service = new AnchorService();
        AnchorConfiguration config = new AnchorConfiguration();
        set(service, "networkParameters", params);
        set(service, "anchorConfiguration", config);

        List<LayerAnchor.AnchorBurn> burns = collect(service, fake.proxy());
        assertEquals(1, burns.size(),
                "an unconfirmed local anchor row must not exclude its burn from a later anchor");
        assertEquals(VAULT_REF, burns.get(0).getVaultRef());
    }

    @Test
    void unverifiedL0ConfirmedClaimHoldsBackItsBurnThenOffersItAlone() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        byte[] pubkey = new byte[32];
        pubkey[0] = 1;
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(pubkey, BigInteger.ONE)));
        params.setBridgeBootstrapStates(Map.of("L0",
                "0:" + Sha256Hash.of("l0-genesis".getBytes()) + ":"
                        + Utils.HEX.encode(set.toByteArray())));

        FakeStore fake = new FakeStore();
        String recipient = newRecipient(params);
        Block burn = burnBlock(params, "false-l0-claim", recipient);
        fake.blocks.put(burn.getHash(), burn);
        fake.confirmed.add(burn.getHash());

        Sha256Hash claimedAnchorBlock = Sha256Hash.of("claimed-l0-anchor".getBytes());
        AnchorRecord claim = recordWithBurn(params, claimedAnchorBlock, "false-l0-claim",
                true, recipient);
        byte[] anchorsJson = Json.jsonmapper().writeValueAsBytes(List.of(claim));

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try {
            server.createContext("/" + ReqCmd.getAnchors.name(), exchange -> {
                exchange.getRequestBody().readAllBytes();
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, anchorsJson.length);
                exchange.getResponseBody().write(anchorsJson);
                exchange.close();
            });
            // The inclusion-proof endpoint refuses: the "confirmed" claim is unverified.
            server.createContext("/" + ReqCmd.getBridgeProof.name(), exchange -> {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(404, -1);
                exchange.close();
            });
            server.start();
            String base = "http://127.0.0.1:" + server.getAddress().getPort();

            AnchorService service = new AnchorService();
            AnchorConfiguration config = new AnchorConfiguration();
            config.setL0Urls(List.of(base));
            set(service, "networkParameters", params);
            set(service, "anchorConfiguration", config);

            for (int attempt = 1; attempt <= 3; attempt++) {
                List<LayerAnchor.AnchorBurn> held = collect(service, fake.proxy());
                assertEquals(0, held.size(),
                        "a proof fetch failure is UNKNOWN, not 'not settled': the burn must be "
                                + "held back instead of re-embedded (attempt " + attempt + ")");
            }
            List<LayerAnchor.AnchorBurn> solo = collect(service, fake.proxy());
            assertEquals(1, solo.size(),
                    "after bounded UNKNOWN retries the burn is offered alone at a later height");
            assertEquals(VAULT_REF, solo.get(0).getVaultRef());
        } finally {
            server.stop(0);
        }
    }
}
