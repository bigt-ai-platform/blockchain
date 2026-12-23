package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.KeyValue;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TokenKeyValues;
import net.bigtai.core.TokenType;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.utils.Json;

/**
 * The bridge stablecoin guard must classify a token from the branch summary,
 * not from this node's local token-confirmed column.
 */
public class L1CrosstangleBranchReadDbTest {

    private static final String DB = "bigtangle_l1_crosstangle_branch_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;
    private Block genesis;
    private BridgeConfiguration bridge;
    private PQKey issuanceKey;
    private String tokenid;
    private Sha256Hash tokenBlockHash;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        params = new TestParams();
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        bridge = new BridgeConfiguration();
        byte[] seed = new byte[32];
        new SecureRandom().nextBytes(seed);
        issuanceKey = PQKey.fromMLDSA(seed);
        bridge.setIssuancePubKeyHex(Utils.HEX.encode(issuanceKey.getPublicKeyBytes()));
        tokenid = Utils.HEX.encode(Sha256Hash.of("bridge-stablecoin".getBytes(StandardCharsets.UTF_8)).getBytes());
        tokenBlockHash = Sha256Hash.of("bridge-stablecoin-issuance".getBytes(StandardCharsets.UTF_8));
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void locallyConfirmedTokenNotOnBranchDoesNotRejectBridgeTransaction() throws Exception {
        insertStablecoinToken(true);
        Block anchor = anchorWithReferences(List.of());
        SolidityState state = check(anchor);
        assertEquals(SolidityState.State.Success, state.getState(),
                "a token row confirmed only locally must not veto the bridge transaction");
    }

    @Test
    public void branchAcceptedTokenRejectsBridgeTransactionEvenWhenLocalFlagIsClear() throws Exception {
        insertStablecoinToken(false);
        Block anchor = anchorWithReferences(List.of(tokenBlockHash));
        SolidityState state = check(anchor);
        assertTrue(state.isFailState(),
                "a token accepted on the branch must reject the bridge transaction on every node");
    }

    private SolidityState check(Block anchor) throws Exception {
        L1CrosstangleHandler handler = new L1CrosstangleHandler(bridge, params);
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        block.setHeight(1L);
        block.addTransaction(issuanceTransaction());
        return handler.checkFull(SolidityContext.builder()
                .block(block).store(store).height(1L).chainlength(10L)
                .branchAnchor(anchor.getHash()).throwExceptions(false).build());
    }

    private Block anchorWithReferences(List<Sha256Hash> refs) throws Exception {
        Block anchor = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 10L, refs);
        store.put(anchor);
        BranchFactTestSupport.materializeSummary(anchor, store);
        return anchor;
    }

    private void insertStablecoinToken(boolean localConfirmed) throws Exception {
        TokenKeyValues values = new TokenKeyValues();
        KeyValue kv = new KeyValue();
        kv.setKey(StablecoinPolicySupport.ASSET_CLASS_KEY);
        kv.setValue(StablecoinPolicySupport.ASSET_CLASS_STABLECOIN);
        values.addKeyvalue(kv);
        store.insertToken(tokenBlockHash, localConfirmed, tokenid, 0L, BigInteger.valueOf(1_000_000),
                "BRIDGE-USD", null, null, 1, TokenType.currency.ordinal(), false,
                Sha256Hash.ZERO_HASH, values.toByteArray(), false, null, null, 2, "domain-prev");
    }

    private Transaction issuanceTransaction() throws Exception {
        Address beneficiary = Address.fromHash160(params,
                Utils.sha256hash160(PQKey.createNew().getPubKey()));
        Transaction tx = new Transaction(params);
        tx.setDataClassName(L1CrosstangleHandler.ISSUE_WRAPPED_TOKEN_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(Map.of(
                "chainId", params.getChainId(),
                "lockBlockHash", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                "lockIndex", 0,
                L1CrosstangleHandler.LOCK_AMOUNT_KEY, 1000L,
                L1CrosstangleHandler.LOCK_TOKEN_ID_KEY, tokenid,
                L1CrosstangleHandler.LOCK_BENEFICIARY_KEY, beneficiary.toBase58())));
        tx.addOutput(new Coin(BigInteger.valueOf(1000), Utils.HEX.decode(tokenid)), beneficiary);
        tx.setDataSignature(issuanceKey.sign(tx.getHash()).serialize());
        return tx;
    }

    private static Connection openOrSkip(String base) {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
            throw new IllegalStateException("unreachable");
        }
    }
}
