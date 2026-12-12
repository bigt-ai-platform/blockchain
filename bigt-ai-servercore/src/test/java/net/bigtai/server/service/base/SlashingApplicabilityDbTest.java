package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.StakeService;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * 2026-12-20 review item 3: slashing applicability must come from the
 * BRANCH-KEYED active set at the offence epoch, not this node's current stake
 * rows.
 *
 * <p>The old rule required {@code !isSlashed() && !isExiting()} on the local
 * row. That made a second container for an already-applied offence Invalid on
 * every node (the head froze), and let a validator avoid every slash by
 * confirming its EXIT first. Slashed/exited flags that were applied AFTER the
 * offence epoch's boundary do not change whether the validator was active then.
 */
public class SlashingApplicabilityDbTest {

    private static final String DB = "bigtangle_slash_applicability_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private PostgreSQLFullBlockStore store;
    private NetworkParameters params;
    private Block genesis;
    private byte[] pubkey = new byte[] { 9, 8, 7, 6 };

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD)) {
            try (Statement s = maintenance.createStatement()) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + DB);
                s.execute("CREATE DATABASE " + DB);
            }
        } catch (SQLException e) {
            Assumptions.assumeTrue(false, "PostgreSQL not reachable: " + e.getMessage());
            return;
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        StakeRecord record = new StakeRecord(pubkey, BigInteger.valueOf(1_000_000), null);
        record.setActivatedEpoch(0);
        store.saveStakeDeposit(record);
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void aValidatorSlashedAfterTheOffenceEpochIsStillApplicable() throws Exception {
        // X1 applied and flipped the local row after epoch 5's boundary.
        store.setStakeLifecycleState(pubkey, true, false, -1);

        assertTrue(ServiceBaseCheck.slashAppliesToActiveValidator(store, genesis.getHash(), pubkey, 5L),
                "a slash applied later on this node must not make a second container invalid");
    }

    @Test
    public void aValidatorThatExitedAfterTheOffenceEpochIsStillApplicable() throws Exception {
        // EXIT confirmed at the tip, long after epoch 5.
        store.setStakeLifecycleState(pubkey, false, true, 100L);

        assertTrue(ServiceBaseCheck.slashAppliesToActiveValidator(store, genesis.getHash(), pubkey, 5L),
                "exit-first must not make the validator un-slashable for an earlier offence");
    }

    /**
     * 2026-12-21 review item 6: an EXIT confirmed inside the offence epoch but
     * after the offence used to remove the validator from the active set, so
     * "exit first, never be slashed" worked. Applicability is judged at the
     * offence position, before that exit.
     */
    @Test
    public void anExitInsideTheOffenceEpochDoesNotEraseIt() throws Exception {
        long slots = params.getSlotsPerEpoch();
        long offenceEpoch = 5L;
        Block anchor = beacon(genesis, (offenceEpoch + 1) * slots);
        store.put(anchor);
        StakeService.recordExitConfirmedAt(pubkey, offenceEpoch * slots + 10L, anchor.getHash(), store);

        assertTrue(ServiceBaseCheck.slashAppliesToActiveValidator(store, anchor.getHash(), pubkey, offenceEpoch),
                "an exit later in the same epoch must not make the offence un-slashable");
    }

    private Block beacon(Block parent, long chainlength) {
        Block block = Block.setBlock7(params, parent.getHash(), parent.getHash(),
                net.bigtai.core.BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        net.bigtai.core.Transaction tx = new net.bigtai.core.Transaction(params);
        tx.setData(new net.bigtai.core.RewardInfo(parent.getHash(),
                new java.util.HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        return block;
    }

    @Test
    public void anEpochBeforeActivationIsNotApplicable() throws Exception {
        assertFalse(ServiceBaseCheck.slashAppliesToActiveValidator(store, genesis.getHash(), pubkey, -1L));
        assertFalse(ServiceBaseCheck.slashAppliesToActiveValidator(store, genesis.getHash(),
                new byte[] { 1, 1, 1 }, 5L),
                "a key that never staked is not applicable");
    }
}
