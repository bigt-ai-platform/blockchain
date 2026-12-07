package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.StakeService;

/**
 * STK-3 (review 2026-12-05): two stores with the SAME finalized chain but
 * different locally-applied withdrawable epochs must release the same set. The
 * release epoch comes from the branch EXIT/SLASH ledger, not the local row.
 */
public class WithdrawalBranchDeterminismDbTest {

    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");
    private static final String BASE = "jdbc:postgresql://" + HOST + ":" + PORT + "/";

    @Test
    public void differentLocalWithdrawableEpochsReleaseTheSameSet() throws Exception {
        NetworkParameters params = TestParams.get();
        long slots = params.getSlotsPerEpoch();
        long releaseEpoch = 4 * slots + StakeService.withdrawalDelayEpochs(slots) + 10;
        byte[] pubkey = new byte[33];
        pubkey[0] = 42;

        Released a = runStore("bigtangle_wd_det_a", params, pubkey, releaseEpoch, 100L);
        Released b = runStore("bigtangle_wd_det_b", params, pubkey, releaseEpoch, 3L);

        assertEquals(a.released, b.released, "the release verdict must not depend on the local row");
        assertEquals(true, a.released, "the branch exit makes the deposit releasable");
        assertNotNull(a.marker, "store A records the deterministic tranche");
        assertEquals(a.marker, b.marker, "both stores record the same release set");
    }

    private static final class Released {
        boolean released;
        String marker;
    }

    private Released runStore(String db, NetworkParameters params, byte[] pubkey, long releaseEpoch,
            long localWithdrawableEpoch) throws Exception {
        Connection maintenance = openOrSkip();
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + db);
            s.execute("CREATE DATABASE " + db);
        } finally {
            maintenance.close();
        }
        try (Connection conn = DriverManager.getConnection(BASE + db, USER, PASSWORD)) {
            PostgreSQLFullBlockStore store = new PostgreSQLFullBlockStore(params, conn);
            store.create();
            try {
                Block genesis = UtilGeneseBlock.createGenesis(params);
                store.put(genesis);
                Block anchor = Block.createBlock(params, genesis, genesis);
                anchor.setBlockType(BlockType.BLOCKTYPE_BEACON);
                Transaction rtx = new Transaction(params);
                rtx.setData(new RewardInfo(genesis.getHash(), new HashSet<>(), 4 * slots(params))
                        .toByteArray());
                anchor.addTransaction(rtx);
                store.put(anchor);
                insertTxReward(conn, anchor.getHash(), 4 * slots(params));

                StakeRecord row = new StakeRecord(pubkey, StakeService.MIN_STAKE, null);
                row.setActivatedEpoch(0);
                row.setWithdrawableEpoch(localWithdrawableEpoch);
                store.saveStakeDeposit(row);
                // The branch exit was confirmed by the anchor itself.
                store.savePosState(StakeService.EXIT_LEDGER_SERVICE,
                        net.bigtai.core.Utils.HEX.encode(pubkey) + ":" + anchor.getHash(),
                        ("0:" + StakeService.generationOf(row)).getBytes(StandardCharsets.UTF_8));

                StakeService service = new StakeService();
                set(service, "networkParameters", params);
                service.processWithdrawals(releaseEpoch, anchor.getHash(), store);

                Released out = new Released();
                out.released = store.getStakeDeposit(pubkey) == null;
                byte[] marker = store.getPosState(StakeService.WITHDRAW_SERVICE, "rel_" + releaseEpoch);
                out.marker = marker == null ? null : new String(marker, StandardCharsets.UTF_8);
                return out;
            } finally {
                store.close();
            }
        }
    }

    private static long slots(NetworkParameters params) {
        return params.getSlotsPerEpoch();
    }

    private static void insertTxReward(Connection conn, Sha256Hash hash, long chainlength) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO txreward (blockhash, confirmed, spent, prevblockhash, chainlength)"
                        + " VALUES (?, TRUE, FALSE, ?, ?)")) {
            ps.setBytes(1, hash.getBytes());
            ps.setBytes(2, Sha256Hash.ZERO_HASH.getBytes());
            ps.setLong(3, chainlength);
            ps.executeUpdate();
        }
    }

    private static Connection openOrSkip() {
        try {
            return DriverManager.getConnection(BASE + "postgres", USER, PASSWORD);
        } catch (SQLException first) {
            try {
                return DriverManager.getConnection(BASE + "info", USER, PASSWORD);
            } catch (SQLException second) {
                Assumptions.abort("no local PostgreSQL available - skipping");
                throw new IllegalStateException("unreachable");
            }
        }
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
