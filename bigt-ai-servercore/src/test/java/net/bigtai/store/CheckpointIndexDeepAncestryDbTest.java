package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.AncestryCheckpointIndex;
import net.bigtai.server.service.AncestryFold;
import net.bigtai.server.service.BranchFacts;
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceBaseCheck;

/**
 * 2026-12-18 review C6: a mature chain beyond {@link AncestryFold#MAX_ANCESTRY_WALK}
 * must resolve through the durable checkpoint index instead of deferring.
 *
 * <p>Uses the real PostgreSQL store and the real active-set/reference readers,
 * not a mock or a helper. The chain is longer than one walk budget and carries
 * a checkpoint at {@code CHECKPOINT_STRIDE * 4}; the active-set reader is
 * anchored above it and the reference ancestry reader starts more than one
 * budget above a checkpoint outcome summary.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class CheckpointIndexDeepAncestryDbTest {

    private static final String DB = "bigtangle_checkpoint_deep_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final long DEEP_DEPTH = AncestryFold.MAX_ANCESTRY_WALK + 1104L;
    private static final long ACTIVE_CHECKPOINT = AncestryCheckpointIndex.CHECKPOINT_STRIDE * 4L;
    private static final long REFERENCE_CHECKPOINT = AncestryCheckpointIndex.CHECKPOINT_STRIDE;

    private TestParams params;
    private PostgreSQLFullBlockStore store;
    private Block tip;
    private Block onBranchStake;
    private Block offBranchStake;
    private PQKey onBranchKey;
    private PQKey offBranchKey;
    private final List<Block> tailBeacons = new ArrayList<>();
    private boolean available;

    @BeforeAll
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance;
        try {
            maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException e) {
            available = false;
            Assumptions.abort("no local PostgreSQL available - skipping");
            return;
        }
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        available = true;
        params = new TestParams();
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        buildChain();
    }

    @AfterAll
    public void tearDown() {
        if (store != null) {
            store.close();
        }
    }

    private void buildChain() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        onBranchKey = PQKey.createNew();
        offBranchKey = PQKey.createNew();
        onBranchStake = BranchFactTestSupport.stakeBlock(params, genesis, onBranchKey,
                StakeService.MIN_STAKE, 1);
        offBranchStake = BranchFactTestSupport.stakeBlock(params, genesis, offBranchKey,
                StakeService.MIN_STAKE, 1);
        store.put(onBranchStake);
        store.put(offBranchStake);

        Block parent = genesis;
        Block referenceCheckpointBeacon = null;
        Block activeCheckpointBeacon = null;
        for (long i = 1; i <= DEEP_DEPTH; i++) {
            Set<Sha256Hash> refs = i == 1 ? Set.of(onBranchStake.getHash()) : Set.of();
            Block next = BranchFactTestSupport.beacon(params, parent, parent.getHash(), i, refs);
            store.put(next);
            if (i == 1) {
                BranchFactTestSupport.materializeSummary(next, store);
            }
            if (i == REFERENCE_CHECKPOINT) {
                referenceCheckpointBeacon = next;
                BranchFactTestSupport.materializeSummary(next, store);
            }
            if (i == ACTIVE_CHECKPOINT) {
                activeCheckpointBeacon = next;
            }
            if (i > ACTIVE_CHECKPOINT) {
                tailBeacons.add(next);
            }
            parent = next;
        }
        tip = parent;
        assertNotNull(referenceCheckpointBeacon);
        assertNotNull(activeCheckpointBeacon);

        // Record the two checkpoints through the same durable writer the
        // confirmation path calls. The reference checkpoint stores its outcome
        // summary; the active-set checkpoint intentionally does not, so the
        // reference reader must walk across it to the older summary.
        AncestryCheckpointIndex.recordConfirmedBeacon(referenceCheckpointBeacon,
                REFERENCE_CHECKPOINT, -1L, params.getSlotsPerEpoch(), store);
        AncestryCheckpointIndex.recordConfirmedBeacon(activeCheckpointBeacon,
                ACTIVE_CHECKPOINT, -1L, params.getSlotsPerEpoch(), store);
        assertNotNull(AncestryCheckpointIndex.load(store, activeCheckpointBeacon.getHash()),
                "the checkpoint snapshot must be durable");
        // Exercise the checkpoint outcome-summary lookup, not the ordinary
        // per-beacon summary row: the reference reader must stop at the
        // checkpoint's durable cumulative summary.
        String referenceSummary = "sum|" + Utils.HEX.encode(referenceCheckpointBeacon.getHash().getBytes());
        store.deletePosState(ReferenceVerdicts.OUTCOME_SERVICE, referenceSummary);
        assertNotNull(AncestryCheckpointIndex.outcomeSummary(store, referenceCheckpointBeacon.getHash()),
                "the checkpoint must carry its cumulative outcome summary");

        // Record durable branch facts for the tail segment (the 1104 beacons
        // above the active checkpoint) so the fact-chain reader resolves the
        // chain beyond the walk cap through the same checkpoint snapshot.
        for (Block b : tailBeacons) {
            BranchFacts.recordRawBeaconFactPublic(b, store, params);
        }

        // A branch-member deposit (referenced at chainlength 1) and a local
        // deposit whose block is on no ancestry at all. The active-set walker
        // must include the first and exclude the second through the checkpoint
        // snapshot instead of throwing at the 4096-step cap.
        StakeRecord onBranch = new StakeRecord(onBranchKey.getPubKey(), StakeService.MIN_STAKE,
                onBranchKey.getPubKeyHash());
        onBranch.setBlockHash(onBranchStake.getHash());
        onBranch.setActivatedEpoch(0L);
        onBranch.setWithdrawableEpoch(-1L);
        store.saveStakeDeposit(onBranch);
        StakeRecord offBranch = new StakeRecord(offBranchKey.getPubKey(), StakeService.MIN_STAKE,
                offBranchKey.getPubKeyHash());
        offBranch.setBlockHash(offBranchStake.getHash());
        offBranch.setActivatedEpoch(0L);
        offBranch.setWithdrawableEpoch(-1L);
        store.saveStakeDeposit(offBranch);
    }

    @Test
    public void activeSetReaderResolvesBeyondTheWalkCapThroughTheCheckpoint() throws Exception {
        assertTrue(available);
        assertTrue(DEEP_DEPTH > AncestryFold.MAX_ANCESTRY_WALK);
        long epoch = 100L;
        List<StakeRecord> active = store.getActiveStakeDepositsOnAncestry(epoch, tip.getHash());
        assertNotNull(active);
        List<String> pubkeys = new ArrayList<>();
        for (StakeRecord r : active) {
            pubkeys.add(Utils.HEX.encode(r.getPubkey()));
        }
        assertTrue(pubkeys.contains(Utils.HEX.encode(onBranchKey.getPubKey())),
                "a deposit confirmed on the deep branch must remain in the active set");
        assertFalse(pubkeys.contains(Utils.HEX.encode(offBranchKey.getPubKey())),
                "an off-branch local deposit must not enter the active set");
    }

    @Test
    public void referenceAncestryReaderResolvesBeyondTheWalkCapThroughTheCheckpointSummary()
            throws Exception {
        assertTrue(available);
        // The tip is more than one 4096-beacon walk budget above the checkpoint
        // at REFERENCE_CHECKPOINT, whose cumulative outcome summary is stored
        // only in the durable checkpoint index.
        ReferenceVerdicts.BranchRecorded recorded = ReferenceVerdicts.recordedOnBranchForValidation(
                store, tip.getHash());
        assertNotNull(recorded);
        assertNotNull(recorded.accepted());
        assertNotNull(recorded.vetoed());
        assertFalse(recorded.isAccepted(Sha256Hash.ZERO_HASH));
        // Also exercise the real validation-mode accepted-reference reader.
        Set<Sha256Hash> accepted = ReferenceVerdicts.acceptedReferencesOnBranchForValidation(
                store, tip.getHash(), Set.of(Sha256Hash.of("declared".getBytes())),
                new ServiceBaseCheck(null, params, null, null));
        assertNotNull(accepted);
    }

    @Test
    public void factChainAncestryResolvesBeyondTheWalkCapThroughTheCheckpoint() throws Exception {
        assertTrue(available);
        AncestryFold fold = AncestryFold.walk(tip.getHash(), -1L, store, params);
        assertTrue(fold.isComplete(),
                "the fact-chain ancestry walk must complete beyond MAX_ANCESTRY_WALK through the checkpoint");
        assertNotNull(fold.positionOf(onBranchStake.getHash()),
                "the checkpoint prefix must preserve the confirmed branch deposit position");
        assertFalse(fold.positionOf(offBranchStake.getHash()) != null,
                "an off-branch local deposit must not appear in the ancestry");
    }
}
