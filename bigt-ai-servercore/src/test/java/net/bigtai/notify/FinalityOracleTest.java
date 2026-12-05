package net.bigtai.notify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Utils;
import net.bigtai.notify.model.FinalizedCheckpoint;

public class FinalityOracleTest {

    private static final AtomicInteger DB_COUNTER = new AtomicInteger();

    private JdbcDataSource dataSource;

    private static final byte[] BLOCK_A = fill(0x0a);
    private static final byte[] BLOCK_B = fill(0x0b);
    private static final byte[] BLOCK_C = fill(0x0c);

    @BeforeEach
    public void setUp() throws Exception {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:finality" + DB_COUNTER.incrementAndGet()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE pos_state (service VARCHAR(64), \"key\" VARCHAR(255),"
                    + " \"value\" VARBINARY(4096))");
            st.execute("CREATE TABLE txreward (blockhash VARBINARY(32), chainlength BIGINT,"
                    + " confirmed BOOLEAN)");
            st.execute("CREATE TABLE blocks (hash VARBINARY(32), chainlength BIGINT,"
                    + " confirmed BOOLEAN)");
        }
    }

    @Test
    public void picksHighestFinalizedEpochAndItsRewardChainLength() throws Exception {
        checkpoint(1, BLOCK_A, false);
        checkpoint(2, BLOCK_B, true);
        reward(BLOCK_B, 100);

        FinalizedCheckpoint checkpoint = new FinalityOracle(dataSource, 0).current();
        assertEquals(2, checkpoint.epoch());
        assertEquals(Utils.HEX.encode(BLOCK_B), checkpoint.blockHash());
        assertEquals(100, checkpoint.chainLength());
    }

    @Test
    public void fallsBackToBlocksWhenTxRewardRowIsMissing() throws Exception {
        checkpoint(3, BLOCK_C, true);
        block(BLOCK_C, 120);

        FinalizedCheckpoint checkpoint = new FinalityOracle(dataSource, 0).current();
        assertEquals(3, checkpoint.epoch());
        assertEquals(120, checkpoint.chainLength());
    }

    @Test
    public void waitsWhenNoFinalizedCheckpointExists() throws Exception {
        checkpoint(1, BLOCK_A, true);
        checkpoint(2, BLOCK_B, false);
        // No chainlength for BLOCK_A -> fail closed.
        assertNull(new FinalityOracle(dataSource, 0).current());
    }

    private void checkpoint(long epoch, byte[] blockHash, boolean finalized) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO pos_state (service, \"key\", \"value\") VALUES ('casper', ?, ?)")) {
            ps.setString(1, "ckpt_" + epoch);
            ps.setBytes(2, (Utils.HEX.encode(blockHash) + ",true," + finalized)
                    .getBytes(StandardCharsets.UTF_8));
            ps.executeUpdate();
        }
    }

    private void reward(byte[] blockHash, long chainLength) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO txreward (blockhash, chainlength, confirmed) VALUES (?, ?, TRUE)")) {
            ps.setBytes(1, blockHash);
            ps.setLong(2, chainLength);
            ps.executeUpdate();
        }
    }

    private void block(byte[] blockHash, long chainLength) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO blocks (hash, chainlength, confirmed) VALUES (?, ?, TRUE)")) {
            ps.setBytes(1, blockHash);
            ps.setLong(2, chainLength);
            ps.executeUpdate();
        }
    }

    private static byte[] fill(int value) {
        byte[] b = new byte[32];
        Arrays.fill(b, (byte) value);
        return b;
    }
}
