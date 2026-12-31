package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.StakeService;

/**
 * Phase 6b/6e equivalence gate: on a confirmed branch the fold-only read and a
 * node's local applied row must produce the SAME active set, and when the fold
 * cannot complete (pruned/unreadable ancestry) the durable confirmation ledger
 * must produce that same set. Two independent PostgreSQL stores pin it.
 *
 * <p>Store X applies the STAKE (has a local row); store Y never applies it (no
 * local row). Both record the branch confirmation, as a real confirming node
 * does. Test 1 gives the fold a complete ancestry; test 2 breaks the reward
 * ancestry so the fold defers and the ledger fallback runs.
 */
public class FoldLedgerEquivalenceTwoStoreDbTest {

    private static final String DB_X = "bigtangle_fold_eq_x";
    private static final String DB_Y = "bigtangle_fold_eq_y";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore storeX;
    private PostgreSQLFullBlockStore storeY;
    private StakeService stakeService;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            for (String db : new String[] { DB_X, DB_Y }) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        } finally {
            try {
                maintenance.close();
            } catch (SQLException e) {
                // best effort
            }
        }
        params = TestParams.get();
        storeX = newStore(base + DB_X);
        storeY = newStore(base + DB_Y);
        stakeService = new StakeService();
        set(stakeService, "networkParameters", params);
        set(stakeService, "serverConfiguration", null);
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (storeX != null) {
            storeX.close();
        }
        if (storeY != null) {
            storeY.close();
        }
    }

    @Test
    public void theFoldOnlyAndTheLocalRowAgreeOnAConfirmedBranch() throws Exception {
        Fixture f = fixture(true);
        List<StakeRecord> local = storeX.getActiveStakeDepositsOnAncestry(f.activeEpoch, f.confirming.getHash());
        List<StakeRecord> foldOnly = storeY.getActiveStakeDepositsOnAncestry(f.activeEpoch, f.confirming.getHash());
        assertSameSet(local, foldOnly, "fold-only");
    }

    @Test
    public void anUnreadableAncestryFallsBackToTheSameDurableLedgerAnswer() throws Exception {
        Fixture f = fixture(false);
        List<StakeRecord> local = storeX.getActiveStakeDepositsOnAncestry(f.activeEpoch, f.confirming.getHash());
        List<StakeRecord> fallback = storeY.getActiveStakeDepositsOnAncestry(f.activeEpoch, f.confirming.getHash());
        assertSameSet(local, fallback, "ledger fallback");
    }

    /**
     * N14 (2026-12-14 review): a local row naming a DIFFERENT branch's
     * generation must not hide the anchor's own confirmed STAKE. Before the
     * fix the ledger merge skipped every pubkey already in the local table, so
     * the anchor's validator vanished from the election set.
     */
    @Test
    public void aLocalRowOnAnotherBranchDoesNotHideTheAnchorsStake() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        putBoth(genesis, 0);
        Block parent = beacon(genesis, genesis.getHash(), 64L, Set.of());
        putBoth(parent, 64);
        PQKey key = PQKey.createNew();
        Block stakeA = stakeBlock(parent, key, 65L, StakeService.MIN_STAKE);
        Block stakeB = stakeBlock(parent, key, 66L, StakeService.MIN_STAKE.multiply(BigInteger.TWO));
        putBoth(stakeA, 65);
        putBoth(stakeB, 66);
        Block beaconB = beacon(parent, parent.getHash(), 100L, Set.of(stakeB.getHash()));
        putBoth(beaconB, 100);

        // This node applied branch A locally; the durable ledger records B's
        // confirmation (written by a node that did confirm B).
        stakeService.applyStakeBlock(stakeA, storeX);
        StakeService.recordStakeConfirmation(stakeB, beaconB, 100L, storeX);
        // A confirming node's applied activation fact for B, absent locally.
        storeX.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, stakeB.getHash().toString(),
                "3".getBytes(StandardCharsets.UTF_8));

        List<StakeRecord> active = storeX.getActiveStakeDepositsOnAncestry(3L, beaconB.getHash());
        StakeRecord found = active.stream()
                .filter(r -> r.getPubkey() != null
                        && Utils.HEX.encode(r.getPubkey()).equals(Utils.HEX.encode(key.getPubKey())))
                .findFirst().orElse(null);
        assertTrue(found != null, "the anchor's confirmed STAKE must be visible despite a local row");
        assertEquals(stakeB.getHash(), found.getBlockHash(), "the anchor's generation, not the local one");
        assertEquals(3L, found.getActivatedEpoch(), "the applied activation fact is used");
    }

    /**
     * C3 (latest review): a shortened/windowed {@code ancckpt/fold_*} row must
     * not answer the live active-set ancestry read. With the shortened fold
     * trusted, the reader stopped at the anchor with an empty confirmed set and
     * dropped the branch stake; with the shared live-checkpoint predicate it
     * walks the reward ancestry and keeps the confirmed stake.
     */
    @Test
    public void shortenedFoldDoesNotChangeActiveSetMembership() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        putBoth(genesis, 0);
        Block parent = beacon(genesis, genesis.getHash(), 64L, Set.of());
        putBoth(parent, 64);
        PQKey key = PQKey.createNew();
        Block stake = stakeBlock(parent, key, 65L);
        putBoth(stake, 65);
        Block confirming = beacon(parent, parent.getHash(), 100L, Set.of(stake.getHash()));
        putBoth(confirming, 100);
        // A side beacon not on the confirming beacon's reward ancestry makes a
        // branch-keyed confirmation row for stake resolve to "not on ancestry"
        // in the O(1) ledger probe, so the read falls through to the walk.
        Block side = beacon(parent, Sha256Hash.of("side-parent".getBytes()), 90L, Set.of());
        putBoth(side, 90);
        storeX.savePosState(StakeService.STAKE_CONFIRMATION_SERVICE,
                stake.getHash().toString() + ":" + side.getHash().toString(),
                "65".getBytes(StandardCharsets.UTF_8));

        stakeService.applyStakeBlock(stake, storeX);
        long activeEpoch = StakeService.stakeRecordFromBlock(stake, storeX, params)
                .getActivatedEpoch();
        storeX.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, stake.getHash().toString(),
                Long.toString(activeEpoch).getBytes(StandardCharsets.UTF_8));

        // Pre-seed the shortened fold that the old reader trusted.
        String shortened = "V|1\nH|" + confirming.getHash() + "|100|-1|-1|0\nW|1|1\n";
        storeX.savePosState("ancckpt", "fold_" + confirming.getHash(),
                shortened.getBytes(StandardCharsets.UTF_8));

        List<StakeRecord> active = storeX.getActiveStakeDepositsOnAncestry(activeEpoch,
                confirming.getHash());
        StakeRecord found = active.stream()
                .filter(r -> r.getPubkey() != null
                        && Utils.HEX.encode(r.getPubkey()).equals(Utils.HEX.encode(key.getPubKey())))
                .findFirst().orElse(null);
        assertTrue(found != null,
                "a shortened checkpoint must not drop a stake confirmed on the anchor ancestry");
        assertEquals(stake.getHash(), found.getBlockHash());

        // Legacy pre-fix shape: V|1 with no W| line and window-only beacons.
        String legacy = "V|1\nH|" + confirming.getHash() + "|100|-1|-1|0\n"
                + "B|" + confirming.getHash() + "|100|12|0\n";
        storeX.savePosState("ancckpt", "fold_" + confirming.getHash(),
                legacy.getBytes(StandardCharsets.UTF_8));
        List<StakeRecord> legacyActive = storeX.getActiveStakeDepositsOnAncestry(activeEpoch,
                confirming.getHash());
        StakeRecord legacyFound = legacyActive.stream()
                .filter(r -> r.getPubkey() != null
                        && Utils.HEX.encode(r.getPubkey()).equals(Utils.HEX.encode(key.getPubKey())))
                .findFirst().orElse(null);
        assertTrue(legacyFound != null,
                "an unproven legacy fold must not drop a stake on the anchor ancestry");
        assertEquals(stake.getHash(), legacyFound.getBlockHash());
    }

    private record Fixture(Block confirming, long activeEpoch) {
    }

    /**
     * Builds the same chain on both stores. {@code completeAncestry} controls
     * whether the confirming beacon's prevReward is the real deposit parent
     * (fold succeeds) or a missing hash (fold defers -> ledger).
     */
    private Fixture fixture(boolean completeAncestry) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        putBoth(genesis, 0);
        Block depositParent = beacon(genesis, genesis.getHash(), 64L, Set.of());
        putBoth(depositParent, 64);
        PQKey key = PQKey.createNew();
        Block stake = stakeBlock(depositParent, key, 65L);
        putBoth(stake, 65);
        Sha256Hash prevReward = completeAncestry ? depositParent.getHash()
                : Sha256Hash.of("missing-ancestor".getBytes());
        Block confirming = beacon(depositParent, prevReward, 100L, Set.of(stake.getHash()));
        putBoth(confirming, 100);

        // A real confirming node writes the branch-keyed confirmation. The
        // incomplete-ancestry fixture writes the durable ledger row directly:
        // confirmation activation derivation now correctly defers on missing
        // ancestry, while the read-side fallback under test remains valid.
        if (completeAncestry) {
            StakeService.recordStakeConfirmation(stake, confirming, 100L, storeX);
            StakeService.recordStakeConfirmation(stake, confirming, 100L, storeY);
        } else {
            byte[] position = "100".getBytes(StandardCharsets.UTF_8);
            String confirmationKey = stake.getHash().toString() + ":" + confirming.getHash();
            storeX.savePosState(StakeService.STAKE_CONFIRMATION_SERVICE, confirmationKey, position);
            storeY.savePosState(StakeService.STAKE_CONFIRMATION_SERVICE, confirmationKey, position);
        }
        // X applied the deposit; Y did not.
        stakeService.applyStakeBlock(stake, storeX);

        long activeEpoch = StakeService.stakeRecordFromBlock(stake, storeX, params).getActivatedEpoch();
        // S1: the activation fact is chain-derived (keyed by the STAKE block), so
        // a fold-only node must have it too before the deposit is visible.
        if (storeY.getPosState(StakeService.STAKE_ACTIVATION_SERVICE, stake.getHash().toString()) == null) {
            storeY.savePosState(StakeService.STAKE_ACTIVATION_SERVICE, stake.getHash().toString(),
                    Long.toString(activeEpoch).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
        return new Fixture(confirming, activeEpoch);
    }

    private void assertSameSet(List<StakeRecord> a, List<StakeRecord> b, String label) {
        Map<String, StakeRecord> byKey = new HashMap<>();
        for (StakeRecord r : a) {
            if (r.getPubkey() != null) {
                byKey.put(Utils.HEX.encode(r.getPubkey()), r);
            }
        }
        assertEquals(byKey.size(), b.size(), label + ": same number of validators");
        for (StakeRecord r : b) {
            StakeRecord other = byKey.get(Utils.HEX.encode(r.getPubkey()));
            assertTrue(other != null, label + ": set member missing on the other store");
            assertEquals(0, other.getAmount().compareTo(r.getAmount()),
                    label + ": same branch-derived weight");
            assertEquals(other.getActivatedEpoch(), r.getActivatedEpoch(),
                    label + ": same activation");
        }
    }

    private void putBoth(Block block, long chainlength) throws Exception {
        put(storeX, block, chainlength);
        put(storeY, block, chainlength);
    }

    private void put(PostgreSQLFullBlockStore store, Block block, long chainlength) throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        store.updateBlockEvaluationSolid(block.getHash(), 0);
        if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
            net.bigtai.server.service.BranchFactTestSupport.materializeSummary(block, store);
        }
    }

    private Block beacon(Block parent, Sha256Hash prevReward, long chainlength, Set<Sha256Hash> refs) {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevReward, new HashSet<>(refs), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block stakeBlock(Block parent, PQKey depositor, long height) throws Exception {
        return stakeBlock(parent, depositor, height, StakeService.MIN_STAKE);
    }

    private Block stakeBlock(Block parent, PQKey depositor, long height, BigInteger amount) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            byte[] pubkey = depositor.getPubKey();
            out.writeInt(pubkey.length);
            out.write(pubkey);
            out.writeInt(depositor.getPubKeyHash().length);
            out.write(depositor.getPubKeyHash());
            out.writeInt(0); // proofOfPossession length (absent in fixture)
            byte[] randaoCommitment = net.bigtai.server.service.RandaoService.proposerCommitment(depositor);
            out.writeInt(randaoCommitment == null ? 0 : randaoCommitment.length);
            if (randaoCommitment != null) {
                out.write(randaoCommitment);
            }
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new Coin(amount, NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private PostgreSQLFullBlockStore newStore(String url) throws Exception {
        PostgreSQLFullBlockStore store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(url, USER, PASSWORD));
        store.create();
        return store;
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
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
}
