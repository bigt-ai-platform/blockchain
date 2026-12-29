package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.TestParams;
import net.bigtai.state.SnapshotRecords.StagedRow;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateRows;

/**
 * DB-optional coverage of snapshot import table-domain decoding and swapping.
 * Skipped cleanly when no local PostgreSQL is reachable.
 */
class SnapshotImportTableSwapDbTest {

    private static final String SCRATCH_DB = "bigtangle_snapshot_import_table_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private Connection conn;
    private PostgreSQLFullBlockStore store;
    private PostgreSQLSnapshotImportStore importStore;
    private int baselineBlocks;
    private int baselineOutputs;

    @BeforeEach
    void setUp() throws Exception {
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
            } catch (SQLException ignored) {
                // best effort
            }
        }
        try {
            conn = DriverManager.getConnection(base + SCRATCH_DB, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open scratch database " + SCRATCH_DB + ": " + e.getMessage());
        }
        store = new PostgreSQLFullBlockStore(TestParams.get(), conn);
        store.create();
        // The contract table lives in l1-order-server's ContractStoreBase; create
        // its exact DDL here so this servercore test can exercise the domain.
        try (Statement s = conn.createStatement()) {
            s.execute("CREATE TABLE contractevent ("
                    + " blockhash BYTEA NOT NULL,"
                    + " collectinghash BYTEA NOT NULL,"
                    + " contracttokenid TEXT NOT NULL,"
                    + " targetcoinvalue BYTEA,"
                    + " targettokenid TEXT,"
                    + " beneficiaryaddress varchar(255) NOT NULL,"
                    + " confirmed boolean NOT NULL,"
                    + " spent boolean NOT NULL,"
                    + " spenderblockhash BYTEA,"
                    + " CONSTRAINT contractevent_pk PRIMARY KEY (blockhash, collectinghash))");
        }
        importStore = new PostgreSQLSnapshotImportStore(store);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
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

    // ------------------------------------------------------------------
    // Encoding helpers
    // ------------------------------------------------------------------

    private static byte[] hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 31 + i + 7);
        }
        return out;
    }

    private static byte[] pubkey(int seed) {
        byte[] out = new byte[48];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 13 + i + 1);
        }
        return out;
    }

    private static StateRows.Column col(String name, StateRows.Kind kind, boolean nullable) {
        return new StateRows.Column(name, kind, nullable);
    }

    private static StagedRow keyedRow(String domain,
            List<StateRows.Column> keyColumns, List<Object> keyValues,
            List<StateRows.Column> includedColumns, List<Object> includedValues) {
        byte[] key = StateRows.encodeKey(keyColumns, keyValues);
        byte[] value = StateRows.encodeValue(includedColumns, includedValues);
        return new StagedRow(domain, key, value);
    }

    private static StagedRow rowHashRow(String domain,
            List<StateRows.Column> includedColumns, List<Object> includedValues) {
        byte[] value = StateRows.encodeValue(includedColumns, includedValues);
        byte[] key = StateRows.rowHash(includedColumns, includedValues);
        return new StagedRow(domain, key, value);
    }

    // ------------------------------------------------------------------
    // Representative staged rows
    // ------------------------------------------------------------------

    private static StagedRow blocksRow(byte[] blockHash) {
        List<StateRows.Column> keys = List.of(col("hash", StateRows.Kind.BYTES, false));
        List<StateRows.Column> inc = List.of(
                col("height", StateRows.Kind.I64, false),
                col("prevblockhash", StateRows.Kind.BYTES, false),
                col("prevbranchblockhash", StateRows.Kind.BYTES, false),
                col("blocktype", StateRows.Kind.TEXT, false),
                col("chainlength", StateRows.Kind.I64, false),
                col("confirmingbeacon", StateRows.Kind.BYTES, true),
                col("slot", StateRows.Kind.I64, false));
        return keyedRow("blocks", keys, List.of(blockHash), inc, Arrays.asList(
                5L, hash(2), hash(3), "BLOCKTYPE_BEACON", 5L, hash(4), 10L));
    }

    private static StagedRow outputsRow(byte[] hash, long outputIndex, byte[] blockHash,
            boolean spent) {
        List<StateRows.Column> keys = List.of(
                col("hash", StateRows.Kind.BYTES, false),
                col("outputindex", StateRows.Kind.I64, false),
                col("blockhash", StateRows.Kind.BYTES, false));
        List<StateRows.Column> inc = List.of(
                col("coinvalue", StateRows.Kind.BYTES, false),
                col("scriptbytes", StateRows.Kind.BYTES, false),
                col("toaddress", StateRows.Kind.TEXT, true),
                col("addresstargetable", StateRows.Kind.I64, true),
                col("coinbase", StateRows.Kind.BOOL, true),
                col("tokenid", StateRows.Kind.TEXT, true),
                col("fromaddress", StateRows.Kind.TEXT, true),
                col("memo", StateRows.Kind.TEXT, true),
                col("minimumsign", StateRows.Kind.I64, false),
                col("time", StateRows.Kind.I64, true),
                col("spent", StateRows.Kind.BOOL, false),
                col("spenderblockhash", StateRows.Kind.BYTES, true));
        return keyedRow("outputs", keys, List.of(hash, outputIndex, blockHash), inc,
                Arrays.asList(new byte[] {1, 2}, new byte[] {3}, "addr", null, false,
                        "tok", "from", null, 1L, 123L, spent,
                        spent ? hash(6) : null));
    }

    private static StagedRow ordersRow(byte[] blockHash, byte[] collectingHash,
            BigInteger offerCoinValue, boolean spent) {
        List<StateRows.Column> keys = List.of(
                col("blockhash", StateRows.Kind.BYTES, false),
                col("collectinghash", StateRows.Kind.BYTES, false));
        List<StateRows.Column> inc = List.of(
                col("offercoinvalue", StateRows.Kind.BIGINT, false),
                col("offertokenid", StateRows.Kind.TEXT, true),
                col("targetcoinvalue", StateRows.Kind.BIGINT, true),
                col("targettokenid", StateRows.Kind.TEXT, true),
                col("side", StateRows.Kind.TEXT, true),
                col("beneficiaryaddress", StateRows.Kind.TEXT, true),
                col("beneficiarypubkey", StateRows.Kind.BYTES, true),
                col("validToTime", StateRows.Kind.I64, true),
                col("validFromTime", StateRows.Kind.I64, true),
                col("orderbasetoken", StateRows.Kind.TEXT, true),
                col("tokendecimals", StateRows.Kind.I32, true),
                col("price", StateRows.Kind.BIGINT, true),
                col("spent", StateRows.Kind.BOOL, false),
                col("spenderblockhash", StateRows.Kind.BYTES, true));
        return keyedRow("orders", keys, List.of(blockHash, collectingHash), inc, Arrays.asList(
                offerCoinValue, "offtok", BigInteger.valueOf(2000), "tok2", "buy",
                "baddr", hash(9), 999L, 1L, "base", 8, BigInteger.valueOf(500),
                spent, spent ? hash(10) : null));
    }

    private static StagedRow contractEventRow(byte[] blockHash, byte[] collectingHash) {
        List<StateRows.Column> keys = List.of(
                col("blockhash", StateRows.Kind.BYTES, false),
                col("collectinghash", StateRows.Kind.BYTES, false));
        List<StateRows.Column> inc = List.of(
                col("contracttokenid", StateRows.Kind.TEXT, false),
                col("targetcoinvalue", StateRows.Kind.BYTES, true),
                col("targettokenid", StateRows.Kind.TEXT, true),
                col("beneficiaryaddress", StateRows.Kind.TEXT, false),
                col("spent", StateRows.Kind.BOOL, false),
                col("spenderblockhash", StateRows.Kind.BYTES, true));
        return keyedRow("contractevent", keys, List.of(blockHash, collectingHash), inc,
                Arrays.asList("ct", new byte[] {7}, "tt", "baddr", true, hash(12)));
    }

    private static StagedRow userdataRow(byte[] blockHash) {
        List<StateRows.Column> inc = List.of(
                col("blockhash", StateRows.Kind.BYTES, false),
                col("dataclassname", StateRows.Kind.TEXT, false),
                col("data", StateRows.Kind.BYTES, false),
                col("pubKey", StateRows.Kind.TEXT, true),
                col("blocktype", StateRows.Kind.I64, true));
        return rowHashRow("userdata", inc, Arrays.asList(blockHash, "cls",
                new byte[] {9, 8}, "pub", 42L));
    }

    private static StagedRow stakeDepositsRow(byte[] pubkey) {
        List<StateRows.Column> keys = List.of(col("pubkey", StateRows.Kind.BYTES, false));
        List<StateRows.Column> inc = List.of(
                col("amount", StateRows.Kind.I64, false),
                col("withdrawal_credentials", StateRows.Kind.BYTES, true),
                col("activated_epoch", StateRows.Kind.I64, true),
                col("slashed", StateRows.Kind.BOOL, true),
                col("exiting", StateRows.Kind.BOOL, true),
                col("withdrawable_epoch", StateRows.Kind.I64, true),
                col("blockhash", StateRows.Kind.BYTES, true),
                col("txhash", StateRows.Kind.BYTES, true),
                col("refund_lock", StateRows.Kind.BOOL, true),
                col("randao_commitment", StateRows.Kind.BYTES, true));
        return keyedRow("stake_deposits", keys, List.of(pubkey), inc, Arrays.asList(
                100L, new byte[] {1}, 5L, false, false, -1L, hash(14), hash(15),
                false, null));
    }

    private static StagedRow posStateRow(String key, byte[] value) {
        byte[] keyBytes = new StateCodec.Writer().str(key).toBytes();
        StateCodec.Writer valueWriter = new StateCodec.Writer();
        if (value == null) {
            valueWriter.u8(0);
        } else {
            valueWriter.u8(1).bytes(value);
        }
        return new StagedRow("pos_state:demo", keyBytes, valueWriter.toBytes());
    }

    // ------------------------------------------------------------------
    // Live-row helpers
    // ------------------------------------------------------------------

    private void insertLiveBlock(byte[] blockHash, long height) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO blocks (hash, height, block, prevblockhash, prevbranchblockhash,"
                        + " blocktype, chainlength, chainlengthlastupdate, confirmed, solid,"
                        + " inserttime, confirmingbeacon, slot)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, blockHash);
            ps.setLong(2, height);
            ps.setBytes(3, new byte[] {1});
            ps.setBytes(4, hash(90));
            ps.setBytes(5, hash(91));
            ps.setString(6, "BLOCKTYPE_BLOCK");
            ps.setLong(7, height);
            ps.setLong(8, 0L);
            ps.setBoolean(9, true);
            ps.setLong(10, 2L);
            ps.setLong(11, 0L);
            ps.setBytes(12, null);
            ps.setLong(13, -1L);
            ps.executeUpdate();
        }
    }

    private void insertLiveOutput(byte[] txHash, byte[] blockHash) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO outputs (blockhash, hash, outputindex, coinvalue, scriptbytes,"
                        + " toaddress, addresstargetable, coinbase, tokenid, fromaddress, memo,"
                        + " minimumsign, time, spent, spenderblockhash, confirmed, spendpending)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, blockHash);
            ps.setBytes(2, txHash);
            ps.setLong(3, 0L);
            ps.setBytes(4, new byte[] {1});
            ps.setBytes(5, new byte[] {2});
            ps.setString(6, "stale");
            ps.setNull(7, java.sql.Types.BIGINT);
            ps.setBoolean(8, false);
            ps.setString(9, "stale");
            ps.setString(10, null);
            ps.setString(11, null);
            ps.setLong(12, 1L);
            ps.setNull(13, java.sql.Types.BIGINT);
            ps.setBoolean(14, false);
            ps.setNull(15, java.sql.Types.VARBINARY);
            ps.setBoolean(16, true);
            ps.setBoolean(17, false);
            ps.executeUpdate();
        }
    }

    private int count(String table) throws SQLException {
        try (Statement s = conn.createStatement();
                ResultSet rs = s.executeQuery("SELECT COUNT(*) FROM " + table)) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private boolean exists(String table, String column, byte[] value) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT 1 FROM " + table + " WHERE " + column + " = ?")) {
            ps.setBytes(1, value);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        }
    }

    private void writeOldMarkerAndInsertSentinels(byte[] sentinelBlock, byte[] sentinelOutput)
            throws Exception {
        baselineBlocks = count("blocks");
        baselineOutputs = count("outputs");
        insertLiveBlock(sentinelBlock, 1L);
        insertLiveOutput(sentinelOutput, sentinelBlock);
        importStore.writeAppliedMarker(hash(200), hash(201), 111L);
    }

    private void assertOldMarkerAndSentinelsUntouched(byte[] sentinelBlock,
            byte[] sentinelOutput, byte[] stagedOutput) throws Exception {
        SnapshotImportStore.AppliedMarker marker = importStore.readAppliedMarker();
        assertNotNull(marker);
        assertTrue(marker.matches(hash(200), hash(201), 111L),
                "applied marker must not change on refused swap");
        assertTrue(exists("blocks", "hash", sentinelBlock),
                "failed swap must not delete/mutate live blocks rows");
        assertTrue(exists("outputs", "hash", sentinelOutput),
                "failed swap must not delete/mutate live outputs rows");
        assertFalse(exists("outputs", "hash", stagedOutput),
                "failed swap must not insert staged rows");
        assertEquals(baselineBlocks + 1, count("blocks"));
        assertEquals(baselineOutputs + 1, count("outputs"));
    }

    // ------------------------------------------------------------------
    // Positive coverage
    // ------------------------------------------------------------------

    @Test
    void swapTableDomainsReplacesLiveRowsAndIsIdempotent() throws Exception {
        byte[] sid = hash(1);
        byte[] checkpoint = hash(2);
        byte[] blockHash = hash(3);
        byte[] outputHash = hash(4);
        byte[] orderBlock = hash(5);
        byte[] orderCollecting = hash(6);
        byte[] contractBlock = hash(7);
        byte[] contractCollecting = hash(8);
        byte[] userdataBlock = hash(9);
        byte[] depositPubkey = pubkey(10);
        BigInteger offerCoinValue = BigInteger.valueOf(123456789L);

        // Live rows that must be replaced by the swap.
        insertLiveBlock(hash(50), 1L);
        insertLiveOutput(hash(51), hash(50));
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO orders (blockhash, collectinghash, offercoinvalue, spent, confirmed)"
                        + " VALUES (?, ?, ?, ?, ?)")) {
            ps.setBytes(1, hash(52));
            ps.setBytes(2, hash(53));
            ps.setLong(3, 1L);
            ps.setBoolean(4, false);
            ps.setBoolean(5, true);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO contractevent (blockhash, collectinghash, contracttokenid,"
                        + " beneficiaryaddress, confirmed, spent)"
                        + " VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setBytes(1, hash(54));
            ps.setBytes(2, hash(55));
            ps.setString(3, "stale");
            ps.setString(4, "stale");
            ps.setBoolean(5, true);
            ps.setBoolean(6, false);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO userdata (blockhash, dataclassname, data) VALUES (?, ?, ?)")) {
            ps.setBytes(1, hash(56));
            ps.setString(2, "stale");
            ps.setBytes(3, new byte[] {1});
            ps.executeUpdate();
        }
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO stake_deposits (pubkey, amount, pubkey_md5) VALUES (?, ?, ?)")) {
            byte[] stalePubkey = pubkey(57);
            ps.setBytes(1, stalePubkey);
            ps.setLong(2, 1L);
            ps.setObject(3, UUID.nameUUIDFromBytes(stalePubkey));
            ps.executeUpdate();
        }
        importStore.writeAppliedMarker(hash(200), hash(201), 111L);

        List<StagedRow> rows = List.of(
                blocksRow(blockHash),
                outputsRow(outputHash, 0L, blockHash, true),
                ordersRow(orderBlock, orderCollecting, offerCoinValue, false),
                contractEventRow(contractBlock, contractCollecting),
                userdataRow(userdataBlock),
                stakeDepositsRow(depositPubkey),
                posStateRow("k1", new byte[] {1, 2, 3}));

        importStore.stage(sid, rows);
        importStore.swapStaged(sid, checkpoint, 5000L);

        // blocks: decoded manifest columns match and excluded flags are materialised.
        assertEquals(1, count("blocks"));
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT height, prevblockhash, prevbranchblockhash, blocktype, chainlength,"
                        + " confirmingbeacon, slot, block, chainlengthlastupdate, confirmed,"
                        + " solid, inserttime FROM blocks WHERE hash = ?")) {
            ps.setBytes(1, blockHash);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(5L, rs.getLong(1));
                assertArrayEquals(hash(2), rs.getBytes(2));
                assertArrayEquals(hash(3), rs.getBytes(3));
                assertEquals("BLOCKTYPE_BEACON", rs.getString(4));
                assertEquals(5L, rs.getLong(5));
                assertArrayEquals(hash(4), rs.getBytes(6));
                assertEquals(10L, rs.getLong(7));
                assertEquals(0, rs.getBytes(8).length);
                assertEquals(0L, rs.getLong(9));
                assertTrue(rs.getBoolean(10));
                assertEquals(2L, rs.getLong(11));
                assertEquals(0L, rs.getLong(12));
            }
        }

        // outputs.
        assertEquals(1, count("outputs"));
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT outputindex, blockhash, coinvalue, scriptbytes, toaddress,"
                        + " addresstargetable, coinbase, tokenid, fromaddress, memo,"
                        + " minimumsign, time, spent, spenderblockhash, confirmed,"
                        + " spendpending, spendpendingtime FROM outputs WHERE hash = ?")) {
            ps.setBytes(1, outputHash);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(0L, rs.getLong(1));
                assertArrayEquals(blockHash, rs.getBytes(2));
                assertArrayEquals(new byte[] {1, 2}, rs.getBytes(3));
                assertArrayEquals(new byte[] {3}, rs.getBytes(4));
                assertEquals("addr", rs.getString(5));
                rs.getLong(6);
                assertTrue(rs.wasNull());
                assertFalse(rs.getBoolean(7));
                assertEquals("tok", rs.getString(8));
                assertEquals("from", rs.getString(9));
                rs.getString(10);
                assertTrue(rs.wasNull());
                assertEquals(1L, rs.getLong(11));
                assertEquals(123L, rs.getLong(12));
                assertTrue(rs.getBoolean(13));
                assertArrayEquals(hash(6), rs.getBytes(14));
                assertTrue(rs.getBoolean(15));
                assertFalse(rs.getBoolean(16));
                rs.getLong(17);
                assertTrue(rs.wasNull());
            }
        }

        // orders (money columns decoded as BigInteger; confirmed local flag true).
        assertEquals(1, count("orders"));
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT offercoinvalue, offertokenid, targetcoinvalue, targettokenid, side,"
                        + " beneficiaryaddress, beneficiarypubkey, validToTime, validFromTime,"
                        + " orderbasetoken, tokendecimals, price, spent, spenderblockhash,"
                        + " confirmed FROM orders WHERE blockhash = ? AND collectinghash = ?")) {
            ps.setBytes(1, orderBlock);
            ps.setBytes(2, orderCollecting);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals(offerCoinValue, rs.getBigDecimal(1).toBigIntegerExact());
                assertEquals("offtok", rs.getString(2));
                assertEquals(BigInteger.valueOf(2000),
                        rs.getBigDecimal(3).toBigIntegerExact());
                assertEquals("tok2", rs.getString(4));
                assertEquals("buy", rs.getString(5));
                assertEquals("baddr", rs.getString(6));
                assertArrayEquals(hash(9), rs.getBytes(7));
                assertEquals(999L, rs.getLong(8));
                assertEquals(1L, rs.getLong(9));
                assertEquals("base", rs.getString(10));
                assertEquals(8, rs.getInt(11));
                assertEquals(BigInteger.valueOf(500),
                        rs.getBigDecimal(12).toBigIntegerExact());
                assertFalse(rs.getBoolean(13));
                rs.getBytes(14);
                assertTrue(rs.wasNull());
                assertTrue(rs.getBoolean(15));
            }
        }

        // contractevent.
        assertEquals(1, count("contractevent"));
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT contracttokenid, targetcoinvalue, targettokenid, beneficiaryaddress,"
                        + " spent, spenderblockhash, confirmed FROM contractevent"
                        + " WHERE blockhash = ? AND collectinghash = ?")) {
            ps.setBytes(1, contractBlock);
            ps.setBytes(2, contractCollecting);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertEquals("ct", rs.getString(1));
                assertArrayEquals(new byte[] {7}, rs.getBytes(2));
                assertEquals("tt", rs.getString(3));
                assertEquals("baddr", rs.getString(4));
                assertTrue(rs.getBoolean(5));
                assertArrayEquals(hash(12), rs.getBytes(6));
                assertTrue(rs.getBoolean(7));
            }
        }

        // userdata (ROW_HASH domain; serial id assigned by database default).
        assertEquals(1, count("userdata"));
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, dataclassname, data, pubKey, blocktype FROM userdata"
                        + " WHERE blockhash = ?")) {
            ps.setBytes(1, userdataBlock);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertTrue(rs.getLong(1) > 0);
                assertEquals("cls", rs.getString(2));
                assertArrayEquals(new byte[] {9, 8}, rs.getBytes(3));
                assertEquals("pub", rs.getString(4));
                assertEquals(42L, rs.getLong(5));
            }
        }

        // stake_deposits (pubkey key; derived pubkey_md5; serial id default).
        assertEquals(1, count("stake_deposits"));
        try (PreparedStatement ps = conn.prepareStatement(
                "SELECT id, amount, withdrawal_credentials, activated_epoch, slashed, exiting,"
                        + " withdrawable_epoch, blockhash, txhash, refund_lock,"
                        + " randao_commitment, pubkey_md5 FROM stake_deposits WHERE pubkey = ?")) {
            ps.setBytes(1, depositPubkey);
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                assertTrue(rs.getLong(1) > 0);
                assertEquals(100L, rs.getLong(2));
                assertArrayEquals(new byte[] {1}, rs.getBytes(3));
                assertEquals(5L, rs.getLong(4));
                assertFalse(rs.getBoolean(5));
                assertFalse(rs.getBoolean(6));
                assertEquals(-1L, rs.getLong(7));
                assertArrayEquals(hash(14), rs.getBytes(8));
                assertArrayEquals(hash(15), rs.getBytes(9));
                assertFalse(rs.getBoolean(10));
                rs.getBytes(11);
                assertTrue(rs.wasNull());
                assertEquals(UUID.nameUUIDFromBytes(depositPubkey).toString(),
                        rs.getString(12));
            }
        }

        // pos_state service row still handled natively.
        assertArrayEquals(new byte[] {1, 2, 3}, store.getPosState("demo", "k1"));
        SnapshotImportStore.AppliedMarker marker = importStore.readAppliedMarker();
        assertNotNull(marker);
        assertTrue(marker.matches(sid, checkpoint, 5000L));

        // Idempotent rerun of the same snapshot leaves the live tables identical.
        importStore.swapStaged(sid, checkpoint, 5000L);
        assertEquals(1, count("blocks"));
        assertEquals(1, count("outputs"));
        assertEquals(1, count("orders"));
        assertEquals(1, count("contractevent"));
        assertEquals(1, count("userdata"));
        assertEquals(1, count("stake_deposits"));
        assertTrue(exists("blocks", "hash", blockHash));
        assertTrue(exists("outputs", "hash", outputHash));
        assertArrayEquals(new byte[] {1, 2, 3}, store.getPosState("demo", "k1"));
        assertTrue(importStore.readAppliedMarker().matches(sid, checkpoint, 5000L));
    }

    // ------------------------------------------------------------------
    // Fail-closed negatives
    // ------------------------------------------------------------------

    @Test
    void unknownDomainFailsClosedWithoutLiveWritesOrMarkerChange() throws Exception {
        byte[] sentinelBlock = hash(60);
        byte[] sentinelOutput = hash(61);
        byte[] stagedOutput = hash(62);
        writeOldMarkerAndInsertSentinels(sentinelBlock, sentinelOutput);

        byte[] sid = hash(63);
        importStore.stage(sid, Arrays.asList(
                outputsRow(stagedOutput, 0L, sentinelBlock, false),
                new StagedRow("zz_not_a_table", new byte[] {1}, new byte[] {2})));

        assertThrows(BlockStoreException.class,
                () -> importStore.swapStaged(sid, hash(64), 222L));
        assertOldMarkerAndSentinelsUntouched(sentinelBlock, sentinelOutput, stagedOutput);
    }

    @Test
    void trailingBytesFailClosedWithoutLiveWritesOrMarkerChange() throws Exception {
        byte[] sentinelBlock = hash(70);
        byte[] sentinelOutput = hash(71);
        byte[] stagedOutput = hash(72);
        writeOldMarkerAndInsertSentinels(sentinelBlock, sentinelOutput);

        StagedRow validUserdata = userdataRow(hash(73));
        byte[] trailingValue = Arrays.copyOf(validUserdata.leafValue,
                validUserdata.leafValue.length + 1);
        StagedRow malformed = new StagedRow("userdata", validUserdata.leafKey, trailingValue);

        byte[] sid = hash(74);
        importStore.stage(sid, Arrays.asList(
                blocksRow(hash(75)),
                outputsRow(stagedOutput, 0L, sentinelBlock, false),
                malformed));
        assertThrows(BlockStoreException.class,
                () -> importStore.swapStaged(sid, hash(76), 333L));
        assertOldMarkerAndSentinelsUntouched(sentinelBlock, sentinelOutput, stagedOutput);
    }

    @Test
    void malformedCanonicalValueFailsClosedWithoutLiveWritesOrMarkerChange() throws Exception {
        byte[] sentinelBlock = hash(80);
        byte[] sentinelOutput = hash(81);
        byte[] stagedOutput = hash(82);
        writeOldMarkerAndInsertSentinels(sentinelBlock, sentinelOutput);

        // orders.offercoinvalue is a non-null BIGINT value: {0x00,0x01} is a
        // non-canonical two's-complement encoding of 1.
        byte[] orderKey = new StateCodec.Writer().raw(hash(83)).raw(hash(84)).toBytes();
        byte[] malformedValue = new StateCodec.Writer()
                .u32(2).raw(new byte[] {0, 1}).toBytes();
        StagedRow malformed = new StagedRow("orders", orderKey, malformedValue);

        byte[] sid = hash(85);
        importStore.stage(sid, Arrays.asList(
                blocksRow(hash(86)),
                outputsRow(stagedOutput, 0L, sentinelBlock, false),
                malformed));
        assertThrows(BlockStoreException.class,
                () -> importStore.swapStaged(sid, hash(87), 444L));
        assertOldMarkerAndSentinelsUntouched(sentinelBlock, sentinelOutput, stagedOutput);
    }

    @Test
    void malformedRowHashKeyFailsClosedWithoutLiveWritesOrMarkerChange() throws Exception {
        byte[] sentinelBlock = hash(90);
        byte[] sentinelOutput = hash(91);
        byte[] stagedOutput = hash(92);
        writeOldMarkerAndInsertSentinels(sentinelBlock, sentinelOutput);

        StagedRow validUserdata = userdataRow(hash(93));
        StagedRow malformed = new StagedRow("userdata", hash(94), validUserdata.leafValue);

        byte[] sid = hash(95);
        importStore.stage(sid, Arrays.asList(
                blocksRow(hash(96)),
                outputsRow(stagedOutput, 0L, sentinelBlock, false),
                malformed));
        assertThrows(BlockStoreException.class,
                () -> importStore.swapStaged(sid, hash(97), 555L));
        assertOldMarkerAndSentinelsUntouched(sentinelBlock, sentinelOutput, stagedOutput);
    }

    @Test
    void notNullExcludedColumnWithoutRuleFailsClosedWithoutLiveWritesOrMarkerChange()
            throws Exception {
        byte[] sentinelBlock = hash(100);
        byte[] sentinelOutput = hash(101);
        byte[] stagedOutput = hash(102);
        writeOldMarkerAndInsertSentinels(sentinelBlock, sentinelOutput);

        // An extra NOT NULL physical column with no manifest/rule accounting.
        try (Statement s = conn.createStatement()) {
            s.execute("ALTER TABLE userdata ADD COLUMN surprise bigint NOT NULL");
        }

        byte[] sid = hash(103);
        importStore.stage(sid, Arrays.asList(
                blocksRow(hash(104)),
                outputsRow(stagedOutput, 0L, sentinelBlock, false),
                userdataRow(hash(105))));
        assertThrows(BlockStoreException.class,
                () -> importStore.swapStaged(sid, hash(106), 666L));
        assertOldMarkerAndSentinelsUntouched(sentinelBlock, sentinelOutput, stagedOutput);
        assertEquals(0, count("userdata"));
    }
}
