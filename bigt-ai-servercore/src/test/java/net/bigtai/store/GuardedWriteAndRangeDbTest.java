package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PayMultiSign;
import net.bigtai.core.PayMultiSignAddress;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * CX-2 / CX-4 (2026-12-17 review): local write-path safety.
 *
 * <ul>
 *   <li>CX-2: the proposal thread parks a conflict by writing a negative
 *       chainlength/solid. A concurrent reorg can confirm the same row first;
 *       the guarded write must then be a no-op instead of corrupting the
 *       confirmed row.</li>
 *   <li>CX-4: the public range-sync endpoint must reject an oversized or
 *       malformed request rather than dump the chain or return a silent
 *       partial result.</li>
 * </ul>
 */
public class GuardedWriteAndRangeDbTest {

    private static final String SCRATCH_DB = "bigtangle_guarded_write_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private Connection conn;
    private PostgreSQLFullBlockStore store;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + SCRATCH_DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
            s.execute("CREATE DATABASE " + SCRATCH_DB);
        } finally {
            try {
                maintenance.close();
            } catch (SQLException e) {
                // best effort
            }
        }
        try {
            conn = DriverManager.getConnection(base + SCRATCH_DB, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open scratch database " + SCRATCH_DB + ": " + e.getMessage());
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params, conn);
        store.create();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void aConfirmedRowIsNotOverwrittenByAProposalConflictWrite() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        block.setTime(genesis.getTimeSeconds() + 1);
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), 42);
        store.updateBlockEvaluationSolid(block.getHash(), 2);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);

        store.updateBlockEvaluationChainlengthIfUnconfirmed(block.getHash(), -2);
        store.updateBlockEvaluationSolidIfUnconfirmed(block.getHash(), -1);

        var eval = store.getBlockEvaluationsByhashs(block.getHash());
        assertEquals(42L, eval.getChainlength(), "a confirmed row keeps its chainlength");
        assertEquals(2L, eval.getSolid(), "a confirmed row keeps its solid");
    }

    @Test
    public void anUnconfirmedRowAcceptsAProposalConflictWrite() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        block.setTime(genesis.getTimeSeconds() + 1);
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), 42);
        store.updateBlockEvaluationSolid(block.getHash(), 0);

        store.updateBlockEvaluationChainlengthIfUnconfirmed(block.getHash(), -2);
        store.updateBlockEvaluationSolidIfUnconfirmed(block.getHash(), -1);

        var eval = store.getBlockEvaluationsByhashs(block.getHash());
        assertEquals(-2L, eval.getChainlength());
        assertEquals(-1L, eval.getSolid());
    }

    @Test
    public void anOversizedRangeIsRejectedInsteadOfDumped() {
        assertThrows(BlockStoreException.class,
                () -> store.blocksFromChainLength(0, DatabaseFullBlockStoreBase.MAX_CHAINLENGTH_RANGE + 1));
        assertThrows(BlockStoreException.class, () -> store.blocksFromChainLength(10, 5));
    }

    /**
     * CX-1 (2026-12-17 review): a caller-controlled pubkey must be a bound
     * parameter, not SQL. A stacked/tautology payload returns zero rows instead
     * of the whole table (or a syntax error).
     */
    @Test
    public void aSqlPayloadInAPubkeyReturnsNoRows() throws Exception {
        PayMultiSign order = new PayMultiSign();
        order.setOrderid("cx1-order");
        order.setTokenid("cx1-token");
        order.setToaddress("cx1-address");
        order.setBlockhash(Sha256Hash.of("cx1-block".getBytes()).getBytes());
        order.setAmount(java.math.BigInteger.valueOf(1000));
        order.setMinsignnumber(1);
        order.setOutputHashHex("cx1-output");
        order.setOutputindex(0);
        store.insertPayPayMultiSign(order);
        PayMultiSignAddress signer = new PayMultiSignAddress();
        signer.setOrderid("cx1-order");
        signer.setPubKey("cx1-legit-key");
        signer.setSign(0);
        signer.setSignIndex(0);
        store.insertPayMultiSignAddress(signer);

        assertEquals(1, store.getPayMultiSignList(java.util.List.of("cx1-legit-key")).size(),
                "precondition: the bound lookup finds the real row");
        assertEquals(0, store.getPayMultiSignList(
                java.util.List.of("x') OR 1=1 --")).size(),
                "CX-1: a SQL payload must be treated as a literal pubkey");
    }

    private static Connection openOrSkip(String base) {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException first) {
            try {
                return DriverManager.getConnection(base + "info", USER, PASSWORD);
            } catch (SQLException second) {
                Assumptions.abort("no local PostgreSQL available - skipping");
                throw new IllegalStateException("unreachable");
            }
        }
    }
}
