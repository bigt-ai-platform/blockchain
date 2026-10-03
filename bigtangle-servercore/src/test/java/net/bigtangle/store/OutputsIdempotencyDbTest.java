package net.bigtangle.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtangle.core.Address;
import net.bigtangle.core.Coin;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.UTXO;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.params.TestParams;
import net.bigtangle.script.ScriptBuilder;

/**
 * Regression for the prod duplication bug (2026-10-03 ORDER chain audit): a
 * block whose outputs get connected more than once — beacon solid=1 then
 * solid=2, MissingCalculation then Success, fork unconfirm/re-confirm, batch
 * re-ingest — must leave exactly one row per outpoint, on the batch path and on
 * the USE_PG_COPY path, and the one-time migration must remove pre-existing
 * copies before it builds the unique key.
 *
 * Runs against a scratch database ({@code bigtangle_outputs_it}) and is
 * skipped when no local PostgreSQL is reachable (maven.yml has no database
 * service); integration-test.yml and helper/docker-compose-base.yml provide
 * one.
 */
public class OutputsIdempotencyDbTest {

    private static final String SCRATCH_DB = "bigtangle_outputs_it";
    private static final String UNIQUE_INDEX = "outputs_hash_outputindex_blockhash_uniq";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final String INSERT_OUTPUT_ROW = "INSERT INTO outputs (hash, outputindex, coinvalue,"
            + " scriptbytes, toaddress, addresstargetable, coinbase, blockhash, tokenid, fromaddress,"
            + " memo, spent, confirmed, spendpending, time, spendpendingtime, minimumsign)"
            + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";

    private NetworkParameters params;
    private Connection conn;
    private PostgreSQLFullBlockStore store;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
            s.execute("CREATE DATABASE " + SCRATCH_DB);
        } catch (SQLException e) {
            // leftovers from a previous run are acceptable as long as we can use it
        }
        try {
            maintenance.close();
        } catch (SQLException e) {
            // best effort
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
    public void reconnectingTheSameOutpointKeepsOneRow() throws Exception {
        PQKey key = PQKey.createNew();
        UTXO utxo = utxo(key, txHash("batch"), 0);

        store.addUnspentTransactionOutput(new ArrayList<>(List.of(utxo)));
        store.addUnspentTransactionOutput(new ArrayList<>(List.of(utxo)));
        store.addUnspentTransactionOutput(new ArrayList<>(List.of(utxo, utxo)));

        assertEquals(1, countRows(utxo), "a re-connected block must not append copies of its outputs");
    }

    @Test
    public void copyModeReconnectKeepsOneRow() throws Exception {
        PQKey key = PQKey.createNew();
        UTXO utxo = utxo(key, txHash("copy"), 0);

        try (AutoCloseable copyMode = DatabaseFullBlockStoreBase.usePgCopyForBatch()) {
            store.addUnspentTransactionOutput(new ArrayList<>(List.of(utxo)));
        }
        try (AutoCloseable copyMode = DatabaseFullBlockStoreBase.usePgCopyForBatch()) {
            store.addUnspentTransactionOutput(new ArrayList<>(List.of(utxo)));
        }

        assertEquals(1, countRows(utxo), "COPY has no conflict clause of its own - the filter has to hold");
    }

    @Test
    public void migrationRemovesCopiesAndBuildsTheKey() throws Exception {
        PQKey key = PQKey.createNew();
        UTXO utxo = utxo(key, txHash("migration"), 0);
        // simulate a pre-fix database: no unique key, three copies of one outpoint
        try (Statement s = conn.createStatement()) {
            s.execute("DROP INDEX IF EXISTS " + UNIQUE_INDEX);
        }
        insertRawRow(utxo, false);
        insertRawRow(utxo, true);
        insertRawRow(utxo, false);
        assertEquals(3, countRows(utxo), "pre-fix databases carry copies of the same outpoint");

        store.ensureOutputsUniqueIndex();

        assertEquals(1, countRows(utxo), "the migration must collapse the copies");
        assertTrue(store.indexExists(UNIQUE_INDEX), "the unique key has to exist afterwards");
        assertTrue(spentSurvivor(utxo), "the consumed copy has to win so no spendable row is resurrected");
    }

    private Connection openOrSkip(String base) {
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

    private UTXO utxo(PQKey key, Sha256Hash txHash, long index) {
        Address address = Address.fromHash160(params, key.getPubKeyHash());
        UTXO utxo = new UTXO();
        utxo.setHash(txHash);
        utxo.setIndex(index);
        utxo.setValue(new Coin(BigInteger.valueOf(1_000_000L), NetworkParameters.BIGTANGLE_TOKENID));
        utxo.setCoinbase(false);
        utxo.setScript(ScriptBuilder.createOutputScript(address));
        utxo.setAddress(address.toBase58());
        utxo.setBlockHash(Sha256Hash.of(("block-" + txHash.toString()).getBytes(StandardCharsets.UTF_8)));
        utxo.setTokenid(NetworkParameters.BIGTANGLE_TOKENID_STRING);
        utxo.setConfirmed(true);
        utxo.setSpent(false);
        utxo.setMinimumsign(1);
        return utxo;
    }

    private Sha256Hash txHash(String label) {
        return Sha256Hash.of(label.getBytes(StandardCharsets.UTF_8));
    }

    private void insertRawRow(UTXO utxo, boolean spent) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(INSERT_OUTPUT_ROW)) {
            ps.setBytes(1, utxo.getTxHash().getBytes());
            ps.setLong(2, utxo.getIndex());
            ps.setBytes(3, utxo.getValue().getValue().toByteArray());
            ps.setBytes(4, utxo.getScript().getProgram());
            ps.setString(5, utxo.getAddress());
            ps.setNull(6, java.sql.Types.BIGINT);
            ps.setBoolean(7, utxo.isCoinbase());
            ps.setBytes(8, utxo.getBlockHash().getBytes());
            ps.setString(9, NetworkParameters.BIGTANGLE_TOKENID_STRING);
            ps.setString(10, utxo.getFromaddress());
            ps.setString(11, utxo.getMemo());
            ps.setBoolean(12, spent);
            ps.setBoolean(13, true);
            ps.setBoolean(14, false);
            ps.setLong(15, 0L);
            ps.setLong(16, 0L);
            ps.setLong(17, 1L);
            ps.executeUpdate();
        }
    }

    private long countRows(UTXO utxo) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT count(*) FROM outputs WHERE hash = ? AND outputindex = ? AND blockhash = ?")) {
            ps.setBytes(1, utxo.getTxHash().getBytes());
            ps.setLong(2, utxo.getIndex());
            ps.setBytes(3, utxo.getBlockHash().getBytes());
            try (ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private boolean spentSurvivor(UTXO utxo) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT spent FROM outputs WHERE hash = ? AND outputindex = ? AND blockhash = ?")) {
            ps.setBytes(1, utxo.getTxHash().getBytes());
            ps.setLong(2, utxo.getIndex());
            ps.setBytes(3, utxo.getBlockHash().getBytes());
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next(), "the surviving row is missing");
                return rs.getBoolean(1);
            }
        }
    }
}
