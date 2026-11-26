package net.bigtai.notify;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Utils;
import net.bigtai.notify.model.NotificationDelivery;
import net.bigtai.notify.model.NotificationSubscription;
import net.bigtai.notify.model.PaymentOutput;
import net.bigtai.notify.model.TxOutputs;
import net.bigtai.notify.model.TxRef;
import net.bigtai.notify.model.TxStatus;

public class NotificationStoreTest {

    private static final AtomicInteger DB_COUNTER = new AtomicInteger();

    private JdbcDataSource dataSource;
    private NotificationStore store;

    private static final byte[] BLOCK_FINAL = fill(0x01);
    private static final byte[] BLOCK_LATE = fill(0x02);
    private static final byte[] TX_FINAL = fill(0x11);
    private static final byte[] TX_LATE = fill(0x22);
    private static final byte[] TX_COINBASE = fill(0x33);

    @BeforeEach
    public void setUp() throws Exception {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:notify" + DB_COUNTER.incrementAndGet()
                + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        dataSource.setUser("sa");
        dataSource.setPassword("");
        try (Connection c = dataSource.getConnection(); Statement st = c.createStatement()) {
            st.execute("CREATE TABLE blocks (hash VARBINARY(32) PRIMARY KEY, chainlength BIGINT,"
                    + " confirmed BOOLEAN)");
            st.execute("CREATE TABLE outputs (hash VARBINARY(32), blockhash VARBINARY(32),"
                    + " outputindex BIGINT, coinvalue VARBINARY(32), tokenid VARCHAR(32),"
                    + " toaddress VARCHAR(255), confirmed BOOLEAN, coinbase BOOLEAN,"
                    + " memo VARCHAR(255))");
            st.execute("CREATE TABLE transactionstatus (txhash VARBINARY(32) PRIMARY KEY,"
                    + " status VARCHAR(20), blockhash VARBINARY(32), chainlength BIGINT,"
                    + " address VARCHAR(64), createdtime BIGINT, updatedtime BIGINT)");
            st.execute("CREATE TABLE pos_state (service VARCHAR(64), \"key\" VARCHAR(255),"
                    + " \"value\" VARBINARY(4096))");
            st.execute("CREATE TABLE txreward (blockhash VARBINARY(32), chainlength BIGINT)");
        }
        store = new NotificationStore(dataSource, true);
        store.createTables();

        insertBlock(BLOCK_FINAL, 10);
        insertBlock(BLOCK_LATE, 50);
        insertOutput(TX_FINAL, BLOCK_FINAL, 0, 100, "bc", "addrA", false, "order-42");
        insertOutput(TX_LATE, BLOCK_LATE, 0, 500, "bc", "addrA", false, null);
        insertOutput(TX_COINBASE, BLOCK_FINAL, 0, 999, "bc", "addrA", true, null);
        insertStatus(TX_FINAL, "IN_BLOCK", BLOCK_FINAL, 10);
    }

    @Test
    public void subscriptionCrudAndCursor() throws Exception {
        NotificationSubscription s = newSubscription("addrA");
        store.insertSubscription(s);

        assertNotNull(store.getSubscription(s.getId()));
        assertEquals(1, store.countActiveByAddress("addrA"));
        assertEquals(1, store.countActiveByPubkey("pubkey1"));
        assertEquals(1, store.activeSubscriptions(10).size());

        store.advanceCursor(s.getId(), 10, Utils.HEX.encode(TX_FINAL), 1234L);
        NotificationSubscription after = store.getSubscription(s.getId());
        assertEquals(10, after.getCursorChainLength());
        assertEquals(Utils.HEX.encode(TX_FINAL), after.getCursorHash());

        store.deactivate(s.getId());
        assertEquals(0, store.countActiveByAddress("addrA"));
        assertFalse(store.getSubscription(s.getId()).isActive());

        assertTrue(store.deleteByPubkey(s.getId(), "pubkey1"));
        assertNull(store.getSubscription(s.getId()));
    }

    @Test
    public void deliveryIsIdempotentAndClaimIsExclusive() throws Exception {
        NotificationSubscription s = newSubscription("addrA");
        store.insertSubscription(s);
        String tx = Utils.HEX.encode(TX_FINAL);

        assertTrue(store.enqueue(s.getId(), tx, "evt_1", "payment.finalized", "{}", 1000L));
        assertFalse(store.enqueue(s.getId(), tx, "evt_2", "payment.finalized", "{}", 1000L),
                "the unique (subscription, tx, event) key must suppress duplicates");

        List<NotificationDelivery> claimed = store.claimDue(10, 2000L, "w1");
        assertEquals(1, claimed.size());
        assertTrue(store.claimDue(10, 2000L, "w2").isEmpty(), "an already claimed row is not due");

        store.markRetry(claimed.get(0).getId(), 1, 3000L, "boom", false);
        assertTrue(store.claimDue(10, 2000L, "w1").isEmpty(), "backoff not elapsed");
        assertEquals(1, store.claimDue(10, 4000L, "w1").size());

        store.markDelivered(claimed.get(0).getId(), 5000L);
        assertTrue(store.claimDue(10, 6000L, "w1").isEmpty());
    }

    @Test
    public void addressQueryReturnsOnlyFinalizedNonCoinbase() throws Exception {
        List<TxRef> refs = store.findConfirmedPaymentTxs("addrA", "bc", 0, null, 40, 10);
        assertEquals(1, refs.size());
        assertEquals(Utils.HEX.encode(TX_FINAL), refs.get(0).txHash());
        assertEquals(10, refs.get(0).chainLength());

        // At a later finalized height both real payments appear; coinbase stays excluded.
        assertEquals(2, store.findConfirmedPaymentTxs("addrA", "bc", 0, null, 60, 10).size());

        // Cursor at (10, TX_FINAL) skips the already-notified payment but still
        // sees the later finalized payment TX_LATE.
        List<TxRef> afterCursor = store.findConfirmedPaymentTxs("addrA", null, 10,
                Utils.HEX.encode(TX_FINAL), 60, 10);
        assertEquals(1, afterCursor.size());
        assertEquals(Utils.HEX.encode(TX_LATE), afterCursor.get(0).txHash());

        List<PaymentOutput> outputs = store.findOutputsToAddress(Utils.HEX.encode(TX_FINAL),
                Utils.HEX.encode(BLOCK_FINAL), "addrA", "bc");
        assertEquals(1, outputs.size());
        assertEquals("100", outputs.get(0).amount());
        assertEquals("bc", outputs.get(0).tokenId());
        assertEquals("addrA", outputs.get(0).address());
        assertEquals("order-42", outputs.get(0).memo());
    }

    @Test
    public void finalizedOutputsAndStatusFallback() throws Exception {
        TxOutputs finalized = store.findFinalizedOutputs(Utils.HEX.encode(TX_FINAL), 40, "bc");
        assertNotNull(finalized);
        assertEquals(Utils.HEX.encode(BLOCK_FINAL), finalized.blockHash());
        assertEquals(10, finalized.chainLength());
        assertEquals(1, finalized.outputs().size());

        assertNull(store.findFinalizedOutputs(Utils.HEX.encode(TX_LATE), 40, "bc"),
                "a confirmed but not finalized block must not be reported");

        TxStatus status = store.findTransactionStatus(Utils.HEX.encode(TX_FINAL));
        assertNotNull(status);
        assertEquals(Utils.HEX.encode(BLOCK_FINAL), status.blockHash());
        assertEquals(10, status.chainLength());
        assertEquals("IN_BLOCK", status.status());
    }

    @Test
    public void nonceCannotBeReused() throws Exception {
        assertTrue(store.useNonce("nonce-12345678", 1L));
        assertFalse(store.useNonce("nonce-12345678", 2L));
        assertEquals(1, store.pruneNonces(2L));
    }

    private NotificationSubscription newSubscription(String address) {
        NotificationSubscription s = new NotificationSubscription();
        s.setId(NotificationStore.newId("sub_"));
        s.setAddress(address);
        s.setTokenId("bc");
        s.setCallbackUrl("https://8.8.8.8/hook");
        s.setEvent("payment.finalized");
        s.setFinality("FINALIZED");
        s.setActive(true);
        s.setConsecutiveFailures(0);
        s.setCreatedTime(1000L);
        s.setLastScannedTime(1000L);
        s.setCursorChainLength(0);
        s.setPubkey("pubkey1");
        return s;
    }

    private void insertBlock(byte[] hash, long chainLength) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO blocks (hash, chainlength, confirmed) VALUES (?, ?, TRUE)")) {
            ps.setBytes(1, hash);
            ps.setLong(2, chainLength);
            ps.executeUpdate();
        }
    }

    private void insertOutput(byte[] txHash, byte[] blockHash, long index, long value, String tokenId,
            String address, boolean coinbase, String memo) throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO outputs (hash, blockhash, outputindex, coinvalue, tokenid,"
                                + " toaddress, confirmed, coinbase, memo) VALUES (?, ?, ?, ?, ?, ?, TRUE, ?, ?)")) {
            ps.setBytes(1, txHash);
            ps.setBytes(2, blockHash);
            ps.setLong(3, index);
            ps.setBytes(4, BigInteger.valueOf(value).toByteArray());
            ps.setString(5, tokenId);
            ps.setString(6, address);
            ps.setBoolean(7, coinbase);
            ps.setString(8, memo);
            ps.executeUpdate();
        }
    }

    private void insertStatus(byte[] txHash, String status, byte[] blockHash, long chainLength)
            throws Exception {
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement(
                        "INSERT INTO transactionstatus (txhash, status, blockhash, chainlength,"
                                + " address, createdtime, updatedtime) VALUES (?, ?, ?, ?, ?, 1, 1)")) {
            ps.setBytes(1, txHash);
            ps.setString(2, status);
            ps.setBytes(3, blockHash);
            ps.setLong(4, chainLength);
            ps.setString(5, "addrA");
            ps.executeUpdate();
        }
    }

    private static byte[] fill(int value) {
        byte[] b = new byte[32];
        Arrays.fill(b, (byte) value);
        return b;
    }
}
