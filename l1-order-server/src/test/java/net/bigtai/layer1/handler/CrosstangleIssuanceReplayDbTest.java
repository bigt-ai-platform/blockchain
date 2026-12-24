package net.bigtai.layer1.handler;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Map;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.bridge.ChainIssuanceKey;
import net.bigtai.bridge.L1CrosstangleHandler;
import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.layer1.params.OrderMatchL1TestParams;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.OrderPostgreSQLFullBlockStore;
import net.bigtai.utils.Json;

/**
 * Carried-review audit: the bridge issuance replay guard must actually run in
 * the shared pre-confirm verdict ({@code ctx.confirmation() == false}) and a
 * single block may not mint the same L0 lock twice. On the pre-fix tree
 * {@code checkPreConfirm} returned true for every shared pre-confirm call, so a
 * second validly-signed issuance for the same lock was accepted and its confirm
 * overwrote the issued-lock row.
 */
public class CrosstangleIssuanceReplayDbTest {

    private static final String DB = "bigtangle_bridge_replay_test";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private OrderPostgreSQLFullBlockStore store;
    private PQKey issuer;
    private L1CrosstangleHandler handler;
    private Block genesis;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        if (maintenance == null) {
            Assumptions.assumeTrue(false, "PostgreSQL is not available");
        }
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
        params = new OrderMatchL1TestParams();
        store = new OrderPostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        issuer = PQKey.createNew();
        handler = ChainIssuanceKey.handler(Utils.HEX.encode(issuer.getPubKey()), params);
        genesis = UtilGeneseBlock.createGenesis(params);
    }

    private Connection openOrSkip(String base) {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException unavailable) {
            return null;
        }
    }

    private Transaction mint(PQKey signer, Address to) throws Exception {
        Transaction tx = new Transaction(params);
        tx.setDataClassName(L1CrosstangleHandler.ISSUE_WRAPPED_TOKEN_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(Map.of("chainId", params.getChainId(),
                "lockBlockHash", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "lockIndex", 0,
                L1CrosstangleHandler.LOCK_AMOUNT_KEY, 33_000_000L,
                L1CrosstangleHandler.LOCK_TOKEN_ID_KEY, Utils.HEX.encode(NetworkParameters.BIGT_AI_TOKENID),
                L1CrosstangleHandler.LOCK_BENEFICIARY_KEY, to.toBase58())));
        tx.addOutput(Coin.valueOf(33_000_000, NetworkParameters.BIGT_AI_TOKENID), to);
        tx.setDataSignature(signer.sign(tx.getHash()).serialize());
        return tx;
    }

    private Block blockWith(Transaction... txs) {
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        for (Transaction tx : txs) {
            b.addTransaction(tx);
        }
        return b;
    }

    @Test
    public void sharedPreConfirmRejectsAReplayedIssuanceAndConfirmCannotOverwriteIt() throws Exception {
        Address firstTo = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        Address replayTo = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        Transaction firstTx = mint(issuer, firstTo);
        Transaction replayTx = mint(issuer, replayTo);
        String lock = L1CrosstangleHandler.issuanceLock(firstTx);
        assertTrue(lock != null && lock.equals(L1CrosstangleHandler.issuanceLock(replayTx)),
                "both issuances must name the same L0 lock");
        Block first = blockWith(firstTx);
        Block replay = blockWith(replayTx);
        assertFalse(first.getHash().equals(replay.getHash()),
                "the replay must be a distinct block with the same lock");

        assertFalse(handler.checkFull(SolidityContext.builder().block(first).store(store).build())
                .isFailState());
        assertFalse(handler.checkFull(SolidityContext.builder().block(replay).store(store).build())
                .isFailState());

        // First issuance confirmed: chain-derived issued-lock row.
        store.savePosState("pos", "issuedlock_" + lock, first.getHash().getBytes());

        SolidityContext sharedPreConfirm = SolidityContext.builder()
                .block(replay).blockHash(replay.getHash()).chainlength(1)
                .confirmation(false).store(store).build();
        assertFalse(handler.checkPreConfirm(sharedPreConfirm),
                "the shared pre-confirm verdict must veto a replayed lock");

        SolidityContext directConfirm = SolidityContext.builder()
                .block(replay).blockHash(replay.getHash()).chainlength(1)
                .confirmation(true).store(store).build();
        assertThrows(Exception.class, () -> handler.confirm(directConfirm),
                "a direct confirm must never overwrite the recorded issuer for the lock");
        assertTrue(java.util.Arrays.equals(first.getHash().getBytes(),
                store.getPosState("pos", "issuedlock_" + lock)),
                "the first issuer remains the recorded owner of the lock");
    }

    @Test
    public void oneBlockCannotMintTheSameLockTwice() throws Exception {
        Address a = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        Address b = Address.fromHash160(params, PQKey.createNew().getPubKeyHash());
        Block block = blockWith(mint(issuer, a), mint(issuer, b));
        assertTrue(handler.checkFull(SolidityContext.builder().block(block).store(store).build())
                .isFailState(), "a block that mints the same L0 lock twice must fail checkFull");
        assertEquals("crosstangle-lock:" + L1CrosstangleHandler.issuanceLock(block.getTransactions().get(0)),
                handler.referenceConflictKey(block));
    }

    private static void assertEquals(String expected, String actual) {
        org.junit.jupiter.api.Assertions.assertEquals(expected, actual);
    }
}
