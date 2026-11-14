package net.bigtangle.l1.order.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtangle.core.SecurityEntitlement;
import net.bigtangle.core.SecuritySnapshot;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.Utils;
import net.bigtangle.params.TestParams;
import net.bigtangle.store.OrderPostgreSQLFullBlockStore;

/** PostgreSQL integration for the security snapshot/entitlement projection. */
public class SecuritySnapshotStoreDbTest {

    private static final String SCRATCH_DB = "bigtangle_security_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private OrderPostgreSQLFullBlockStore store;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base + "postgres");
        try (Statement s = maintenance.createStatement()) {
            s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
            s.execute("CREATE DATABASE " + SCRATCH_DB);
        } catch (SQLException e) {
            // leftovers are acceptable
        }
        maintenance.close();
        Connection conn;
        try {
            conn = DriverManager.getConnection(base + SCRATCH_DB, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open scratch database " + SCRATCH_DB + ": " + e.getMessage());
            return;
        }
        store = new OrderPostgreSQLFullBlockStore(TestParams.get(), conn);
        store.create();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void snapshotAndEntitlementsRoundTrip() throws Exception {
        String actionId = "action-1";
        SecuritySnapshot snapshot = new SecuritySnapshot();
        snapshot.setActionId(actionId);
        snapshot.setTokenId("token-1");
        snapshot.setRecordChainlength(10);
        snapshot.setBlockHash(Sha256Hash.of("block".getBytes()));
        snapshot.setHolderCount(2);
        snapshot.setTotalAmount(BigInteger.valueOf(30));
        snapshot.setMerkleRoot(Utils.HEX.encode(Sha256Hash.of("root".getBytes()).getBytes()));
        snapshot.setCreatedTime(1);
        store.insertSecuritySnapshot(snapshot);

        SecuritySnapshot loaded = store.getSecuritySnapshot(actionId);
        assertNotNull(loaded);
        assertEquals(snapshot.getTotalAmount(), loaded.getTotalAmount());
        assertEquals(snapshot.getMerkleRoot(), loaded.getMerkleRoot());

        SecurityEntitlement a = new SecurityEntitlement();
        a.setActionId(actionId);
        a.setAddressHash("aa");
        a.setAddress("addr-a");
        a.setAmount(BigInteger.TEN);
        a.setProof("[]");
        SecurityEntitlement b = new SecurityEntitlement();
        b.setActionId(actionId);
        b.setAddressHash("bb");
        b.setAddress("addr-b");
        b.setAmount(BigInteger.valueOf(20));
        b.setProof("[]");
        store.insertSecurityEntitlements(List.of(a, b));

        List<SecurityEntitlement> loadedList = store.getSecurityEntitlements(actionId);
        assertEquals(2, loadedList.size());
        assertFalse(store.getSecurityEntitlement(actionId, "aa").isClaimed());

        store.markSecurityEntitlementClaimed(actionId, "aa", snapshot.getBlockHash(), snapshot.getBlockHash());
        SecurityEntitlement claimed = store.getSecurityEntitlement(actionId, "aa");
        assertTrue(claimed.isClaimed());
        assertEquals(snapshot.getBlockHash(), claimed.getClaimBlockHash());

        store.unmarkSecurityEntitlementClaimed(actionId, "aa");
        assertFalse(store.getSecurityEntitlement(actionId, "aa").isClaimed());
    }

    private Connection openOrSkip(String url) {
        try {
            return DriverManager.getConnection(url, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open PostgreSQL at " + url + ": " + e.getMessage());
            return null;
        }
    }
}
