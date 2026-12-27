package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeValidatorSetCommitment;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.server.service.BridgeLightClientCommitments;
import net.bigtai.server.service.StakeService;

/**
 * The shared active-set derivation caps the validator set at the 1,024-seat
 * consensus maximum, so a chain with more than 1,024 eligible deposits still
 * produces a bridge boundary commitment and advances finality. Extra deposits
 * wait deterministically and the next one activates when a place opens.
 */
public class ActiveValidatorCapDbTest {

    private static final String DB = "bigtangle_active_cap";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private TestParams params;
    private PostgreSQLFullBlockStore store;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } finally {
            maintenance.close();
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void moreThanSixtyFourDepositsStillCommitAndQueueTheRest() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block anchor = beacon(genesis, 1);
        store.put(genesis);
        store.put(anchor);
        BranchFactTestSupport.materializeSummary(anchor, store);

        int max = net.bigtai.core.StakeWeights.MAX_ACTIVE_VALIDATORS;
        List<StakeRecord> all = new ArrayList<>();
        for (int i = 0; i < max + 1; i++) {
            byte[] pubkey = new byte[32];
            pubkey[0] = (byte) (i >>> 8);
            pubkey[1] = (byte) i;
            for (int j = 2; j < pubkey.length; j++) {
                pubkey[j] = (byte) (i * 31 + j);
            }
            StakeRecord record = new StakeRecord(pubkey, StakeService.MIN_STAKE,
                    java.util.Arrays.copyOf(pubkey, 20));
            record.setBlockHash(null);
            record.setTxHash(GenesisValidatorSeeds.seedMarker(pubkey));
            record.setActivatedEpoch(0);
            store.saveStakeDeposit(record);
            all.add(record);
        }

        List<StakeRecord> active = store.getActiveStakeDeposits(0);
        List<StakeRecord> onAnchor = store.getActiveStakeDepositsOnAncestry(0, anchor.getHash());
        assertEquals(max, active.size(), "the active set must be capped at the consensus maximum");
        assertEquals(max, onAnchor.size(), "the ancestry derivation must use the same cap");
        Set<String> activeKeys = keys(active);
        assertEquals(activeKeys, keys(onAnchor), "both shared derivations return the same set");

        List<StakeRecord> waiters = new ArrayList<>();
        for (StakeRecord record : all) {
            if (!activeKeys.contains(Utils.HEX.encode(record.getPubkey()))) {
                waiters.add(record);
            }
        }
        assertEquals(1, waiters.size(), "exactly one deposit waits outside the active set");
        StakeRecord waiter = waiters.get(0);

        Sha256Hash commitment = BridgeLightClientCommitments.validatorSetHashForBoundary(
                store, 0, anchor.getHash(), 1L);
        assertNotNull(commitment,
                "F2: a 65-deposit chain must still derive its epoch-boundary commitment");
        assertEquals(BridgeValidatorSetCommitment.hashStakeRecords(onAnchor), commitment);

        // A place opens: the queued donor replaces the exiting validator.
        StakeRecord exiting = active.get(0);
        String exitingKey = Utils.HEX.encode(exiting.getPubkey());
        store.updateStakeExit(exiting.getPubkey(), 100L);
        List<StakeRecord> afterExit = store.getActiveStakeDeposits(0);
        assertEquals(max, afterExit.size());
        assertFalse(keys(afterExit).contains(exitingKey), "the exited validator is out");
        assertTrue(keys(afterExit).contains(Utils.HEX.encode(waiter.getPubkey())),
                "the next queued validator activates when a place opens");

        // A reorg restores the same set deterministically.
        store.clearStakeExit(exiting.getPubkey());
        assertEquals(activeKeys, keys(store.getActiveStakeDeposits(0)),
                "a reorg restores the original active set");
    }

    private static Set<String> keys(List<StakeRecord> records) {
        Set<String> keys = new HashSet<>();
        for (StakeRecord record : records) {
            keys.add(Utils.HEX.encode(record.getPubkey()));
        }
        return keys;
    }

    private Block beacon(Block parent, long chainlength) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }
}
