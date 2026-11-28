package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.layer1.params.OrderMatchL1Params;
import net.bigtai.params.NetworkParameters;
import net.bigtai.store.DurableAdmissionStore.ActionAdmissionClaim;

/**
 * Durable publication ownership for L1 actions. A claim must always reflect a
 * persisted row (never an invented "newly acquired" owner), and a PUBLISHED
 * claim may only be retaken when its writing block is not confirmed.
 */
class ActionAdmissionDbTest {

    private static final String SCRATCH_DB = "bigtangle_action_admission_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final NetworkParameters PARAMS = new OrderMatchL1Params();

    private Connection conn;
    private OrderPostgreSQLFullBlockStore store;

    @BeforeEach
    void setUp() throws Exception {
        Connection maintenance = openOrSkip();
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + SCRATCH_DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
            s.execute("CREATE DATABASE " + SCRATCH_DB);
        }
        maintenance.close();
        conn = DriverManager.getConnection(jdbcUrl(), USER, PASSWORD);
        store = new OrderPostgreSQLFullBlockStore(PARAMS, conn);
        store.create();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (store != null) {
            store.close();
            store = null;
        }
        if (conn != null) {
            conn.close();
            conn = null;
        }
    }

    @Test
    void everyClaimAnswersWithThePersistedOwner() throws Exception {
        Sha256Hash tx = Sha256Hash.of("admission-claim".getBytes(StandardCharsets.UTF_8));

        ActionAdmissionClaim first = store.claimActionAdmission(tx, "MICRO");
        assertTrue(first.newlyAcquired());
        assertEquals("MICRO", first.owner());

        ActionAdmissionClaim second = store.claimActionAdmission(tx, "MICRO");
        assertFalse(second.newlyAcquired(), "a repeated claim must report the existing row, not a new one");
        assertEquals("MICRO", second.owner());

        store.releaseActionAdmission(tx, "MICRO");
        assertNull(store.getActionAdmissionOwner(tx));
        ActionAdmissionClaim afterRelease = store.claimActionAdmission(tx, "MICRO");
        assertTrue(afterRelease.newlyAcquired(), "a released claim can be acquired again");
        assertEquals("MICRO", afterRelease.owner());
    }

    @Test
    void anInvalidatedPublicationIsReclaimedAfterItsLease() throws Exception {
        Block block = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), 0, 0);
        store.put(block);
        store.updateBlockEvaluationSolid(block.getHash(), -1);

        Sha256Hash tx = Sha256Hash.of("stale-publish".getBytes(StandardCharsets.UTF_8));
        store.claimActionAdmission(tx, "MICRO");
        assertTrue(store.markActionPublished(tx, "MICRO", block.getHash()));
        assertEquals("PUBLISHED", store.getActionAdmissionOwner(tx));
        assertFalse(store.isActionPublishedConfirmed(tx));

        assertFalse(store.reclaimStalePublishedAction(tx, "MICRO", 60_000L),
                "the lease protects a publication that is still recent");
        assertEquals("PUBLISHED", store.getActionAdmissionOwner(tx));

        assertTrue(store.reclaimStalePublishedAction(tx, "MICRO", 0L),
                "a recorded invalidation older than the lease is retryable");
        assertEquals("MICRO", store.getActionAdmissionOwner(tx));
    }

    /**
     * A valid block waiting for a beacon must not be treated as dead just
     * because it is older than the lease: it can still confirm after a
     * replacement is published.
     */
    @Test
    void aStillEligibleUnconfirmedPublicationIsNeverReclaimed() throws Exception {
        Block block = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), 0, 0);
        store.put(block);
        store.updateBlockEvaluationSolid(block.getHash(), 2);
        store.updateBlockEvaluationChainlength(block.getHash(), -1);

        Sha256Hash tx = Sha256Hash.of("pending-publish".getBytes(StandardCharsets.UTF_8));
        store.claimActionAdmission(tx, "MICRO");
        assertTrue(store.markActionPublished(tx, "MICRO", block.getHash()));

        assertFalse(store.reclaimStalePublishedAction(tx, "MICRO", 0L),
                "not confirmed yet is not evidence that the action is dead");
        assertEquals("PUBLISHED", store.getActionAdmissionOwner(tx));
    }

    @Test
    void anUnconfirmedBlockMarksItsPublishedActionsDropped() throws Exception {
        Block block = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), 0, 0);
        Transaction tx = new Transaction(PARAMS);
        tx.setData("cancel".getBytes(StandardCharsets.UTF_8));
        block.addTransaction(tx);
        store.put(block);
        store.updateBlockEvaluationSolid(block.getHash(), 2);

        store.claimActionAdmission(tx.getHash(), "DURABLE");
        assertTrue(store.markActionPublished(tx.getHash(), "DURABLE", block.getHash()));

        assertEquals(1, store.invalidatePublishedActions(block),
                "the rollback marks the action published by the dropped block");
        assertEquals("DROPPED", store.getActionAdmissionOwner(tx.getHash()));
        assertTrue(store.reclaimStalePublishedAction(tx.getHash(), "MICRO", 0L),
                "a dropped action is immediately retryable (including inputless cancels)");
        assertEquals("MICRO", store.getActionAdmissionOwner(tx.getHash()));
    }

    @Test
    void unwindingAnOlderBlockDoesNotInvalidateANewerPublication() throws Exception {
        Transaction tx = new Transaction(PARAMS);
        tx.setData("cancel-newer".getBytes(StandardCharsets.UTF_8));
        Block older = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), 1, 1);
        older.addTransaction(tx);
        Block newer = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), 2, 2);
        newer.addTransaction(tx);
        store.put(older);
        store.put(newer);

        store.claimActionAdmission(tx.getHash(), "DURABLE");
        assertTrue(store.markActionPublished(tx.getHash(), "DURABLE", newer.getHash()));

        assertEquals(0, store.invalidatePublishedActions(older),
                "an older block cannot drop a claim published by a newer block");
        assertEquals("PUBLISHED", store.getActionAdmissionOwner(tx.getHash()));
        assertFalse(store.reclaimStalePublishedAction(tx.getHash(), "MICRO", 0L),
                "the newer publication is still owned even though it is unconfirmed");
    }

    @Test
    void aReAdoptedBlockRestoresItsDroppedClaim() throws Exception {
        Block block = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), 0, 0);
        Transaction tx = new Transaction(PARAMS);
        tx.setData("cancel-readopted".getBytes(StandardCharsets.UTF_8));
        block.addTransaction(tx);
        store.put(block);
        store.claimActionAdmission(tx.getHash(), "MICRO");
        assertTrue(store.markActionPublished(tx.getHash(), "MICRO", block.getHash()));
        assertEquals(1, store.invalidatePublishedActions(block));
        assertEquals("DROPPED", store.getActionAdmissionOwner(tx.getHash()));

        try (java.sql.PreparedStatement s = conn
                .prepareStatement("UPDATE blocks SET confirmed = true WHERE hash = ?")) {
            s.setBytes(1, block.getHash().getBytes());
            s.executeUpdate();
        }
        assertFalse(store.reclaimStalePublishedAction(tx.getHash(), "DURABLE", 0L),
                "a block re-adopted by the chain keeps ownership of its action");
        assertEquals("PUBLISHED", store.getActionAdmissionOwner(tx.getHash()));
        store.resetInvalidatedActionAdmission(tx.getHash());
        assertEquals("PUBLISHED", store.getActionAdmissionOwner(tx.getHash()),
                "reorg recovery must not delete a claim whose block is still live");
    }

    @Test
    void aLegacyNullBlockClaimAdoptsEvidenceFromItsTransactionStatus() throws Exception {
        Block block = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        store.put(block);
        try (java.sql.PreparedStatement s = conn
                .prepareStatement("UPDATE blocks SET confirmed = true WHERE hash = ?")) {
            s.setBytes(1, block.getHash().getBytes());
            s.executeUpdate();
        }

        Sha256Hash tx = Sha256Hash.of("legacy-adopt".getBytes(StandardCharsets.UTF_8));
        store.claimActionAdmission(tx, "DURABLE");
        assertTrue(store.markActionPublished(tx, "DURABLE", null));
        assertFalse(store.isActionPublishedConfirmed(tx));
        store.upsertTransactionStatus(new net.bigtai.server.data.TransactionStatusRecord(tx,
                net.bigtai.server.data.TransactionStatus.CONFIRMED, block.getHash(), 1L, null, 0L, 0L));

        assertTrue(store.adoptPublishedBlockFromStatus(tx),
                "the legacy claim adopts the publishing block from the status row");
        assertTrue(store.isActionPublishedConfirmed(tx),
                "the adopted block is confirmed, so the action is confirmed residue");
    }

    @Test
    void aConfirmedPublicationIsNeverReclaimed() throws Exception {
        Block block = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), 0, 0);
        store.put(block);
        try (java.sql.PreparedStatement s = conn
                .prepareStatement("UPDATE blocks SET confirmed = true WHERE hash = ?")) {
            s.setBytes(1, block.getHash().getBytes());
            s.executeUpdate();
        }

        Sha256Hash tx = Sha256Hash.of("confirmed-publish".getBytes(StandardCharsets.UTF_8));
        store.claimActionAdmission(tx, "DURABLE");
        assertTrue(store.markActionPublished(tx, "DURABLE", block.getHash()));
        assertTrue(store.isActionPublishedConfirmed(tx));

        assertFalse(store.reclaimStalePublishedAction(tx, "MICRO", 0L),
                "an action on the confirmed chain must never be re-admitted");
        assertEquals("PUBLISHED", store.getActionAdmissionOwner(tx));
    }

    @Test
    void aPublicationWithoutARecordedBlockIsNeverReclaimed() throws Exception {
        Sha256Hash tx = Sha256Hash.of("legacy-publish".getBytes(StandardCharsets.UTF_8));
        store.claimActionAdmission(tx, "MICRO");
        assertTrue(store.markActionPublished(tx, "MICRO", null));
        assertFalse(store.reclaimStalePublishedAction(tx, "MICRO", 0L),
                "without the publishing block we cannot prove the claim is dead");
        assertEquals("PUBLISHED", store.getActionAdmissionOwner(tx));
    }

    @Test
    void competingTransactionsCannotBothReserveOneOutpoint() throws Exception {
        Sha256Hash blockHash = Sha256Hash.of("reserve-block".getBytes(StandardCharsets.UTF_8));
        Sha256Hash fundingTx = Sha256Hash.of("reserve-funding".getBytes(StandardCharsets.UTF_8));
        String big = NetworkParameters.BIGT_AI_TOKENID_STRING;
        UTXO utxo = new UTXO(fundingTx, 0, new net.bigtai.core.Coin(java.math.BigInteger.TEN,
                net.bigtai.core.Utils.HEX.decode(big)), false, new net.bigtai.script.Script(new byte[] {}), "addr",
                blockHash, "", null, big, false, true, false, 1, 0, 0, null);
        store.addUnspentTransactionOutput(List.of(utxo));

        Sha256Hash first = Sha256Hash.of("spend-first".getBytes(StandardCharsets.UTF_8));
        Sha256Hash second = Sha256Hash.of("spend-second".getBytes(StandardCharsets.UTF_8));
        assertTrue(store.claimTransactionOutputSpendPending(utxo, first));

        // A separate connection represents the other admission caller (micro
        // vs durable, or two processes). It must see the committed owner.
        Connection other = DriverManager.getConnection(jdbcUrl(), USER, PASSWORD);
        try {
            OrderPostgreSQLFullBlockStore competing = new OrderPostgreSQLFullBlockStore(PARAMS, other);
            assertFalse(competing.claimTransactionOutputSpendPending(utxo, second),
                    "a second transaction must not acquire an already reserved outpoint");
            assertEquals(first, competing.getSpendPendingTxHash(utxo));
        } finally {
            other.close();
        }

        assertTrue(store.releaseTransactionOutputSpendPending(utxo, first));
        assertTrue(store.claimTransactionOutputSpendPending(utxo, second),
                "after the owner releases, the competing spend can proceed");
    }

    @Test
    void anInputlessLegacyClaimAdoptsItsSingletonBlock() throws Exception {
        // No inputs and no outputs: the only place the transaction hash exists
        // is the singleton block's merkle root, which the byte scan reads.
        Transaction tx = new Transaction(PARAMS);
        tx.setData("inputless-cancel".getBytes(StandardCharsets.UTF_8));
        Block block = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), 0, 0);
        block.addTransaction(tx);
        store.put(block);
        try (java.sql.PreparedStatement s = conn
                .prepareStatement("UPDATE blocks SET confirmed = true WHERE hash = ?")) {
            s.setBytes(1, block.getHash().getBytes());
            s.executeUpdate();
        }

        store.claimActionAdmission(tx.getHash(), "MICRO");
        assertTrue(store.markActionPublished(tx.getHash(), "MICRO", null));
        assertTrue(store.adoptPublishedBlockFromStatus(tx.getHash()),
                "the singleton block carrying the inputless action is found");
        assertTrue(store.isActionPublishedConfirmed(tx.getHash()));
    }

    @Test
    void databaseUpdatesAreIdempotentOnAnExistingSchema() throws Exception {
        // A live store already has the schema; a restart (or a second node
        // opening the same database) must be able to run the additive update
        // twice without failing or dropping the admission table.
        store.updateDatabse();
        store.updateDatabse();
        try (java.sql.PreparedStatement s = conn.prepareStatement(
                "SELECT 1 FROM information_schema.columns WHERE table_name = 'actionadmission' "
                        + "AND column_name = 'blockhash'")) {
            try (java.sql.ResultSet rs = s.executeQuery()) {
                assertTrue(rs.next(), "the additive blockhash column survives a rerun");
            }
        }
        Sha256Hash tx = Sha256Hash.of("rerun-schema".getBytes(StandardCharsets.UTF_8));
        assertTrue(store.claimActionAdmission(tx, "MICRO").newlyAcquired());
    }

    private static String jdbcUrl() {
        return "jdbc:postgresql://" + HOST + ":" + PORT + "/" + SCRATCH_DB;
    }

    private static Connection openOrSkip() {
        try {
            return DriverManager.getConnection("jdbc:postgresql://" + HOST + ":" + PORT + "/postgres", USER,
                    PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("no PostgreSQL at " + HOST + ":" + PORT + ": " + e.getMessage());
            throw new IllegalStateException(e);
        }
    }
}
