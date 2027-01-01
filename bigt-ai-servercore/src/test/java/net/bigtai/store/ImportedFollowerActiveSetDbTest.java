package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;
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
import net.bigtai.core.StakeBond;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.AncestryCheckpointIndex;
import net.bigtai.server.service.BranchFactTestSupport;
import net.bigtai.server.service.StakeService;
import net.bigtai.state.SnapshotSelector;

/**
 * V-5 (2027-01-01 consensus reset review), committed by W-6 (follow-up review):
 * real-PostgreSQL experiment for the snapshot-imported follower active-set read
 * behind
 * {@code ServiceBaseCheck.validatorsForEpoch} ->
 * {@code SlotService.activeStakeDepositsAtAnchor} ->
 * {@code getActiveStakeDepositsOnAncestry}.
 *
 * <p>A snapshot-imported store (windowed blocks/txreward/brfact with pruned
 * block bodies, full-state stakeconf, verified snapshot floor at C) is compared
 * with a full-history node on the same synthetic reward chain for a deposit
 * confirmed below the floor. The three row states from plan §16.34/V-5 are
 * covered: (1) stakeconf present, confirming beacon row absent (below the
 * snapshot window); (2) stakeconf present, reward rows present, bodies absent
 * (within the window); (3) stakeconf absent (both within and below the
 * window).</p>
 *
 * <p>DB-optional: skipped cleanly when no local PostgreSQL is reachable.</p>
 */
class ImportedFollowerActiveSetDbTest {

    private static final String DB_IMPORTED = "bigtangle_follower_active_import_it";
    private static final String DB_FULL = "bigtangle_follower_active_full_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final long FLOOR_CL = 10_000L;
    private static final long ANCHOR_CL = FLOOR_CL + 16L;

    private TestParams params;
    private long slots;
    private long windowStart;
    private long outsideCl;
    private long withinCl;
    private long currentEpoch;

    private Connection connImported;
    private Connection connFull;
    private PostgreSQLFullBlockStore importedStore;
    private PostgreSQLFullBlockStore fullStore;

    private Block genesis;
    private Block stake;
    private Block confirming;
    private Block floorBeacon;
    private Block anchor;
    private PQKey validatorKey;
    private Sha256Hash stakeHash;

    @BeforeEach
    void setUp() throws Exception {
        params = TestParams.get();
        slots = params.getSlotsPerEpoch();
        windowStart = SnapshotSelector.confirmedWindowStart(FLOOR_CL, slots);
        outsideCl = Math.max(1L, windowStart - 100L);
        withinCl = FLOOR_CL - 100L;
        assertTrue(withinCl >= windowStart, "precondition: withinCl is inside the snapshot window");
        currentEpoch = ANCHOR_CL / slots;

        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = openOrSkip(base); Statement s = maintenance.createStatement()) {
            for (String db : List.of(DB_IMPORTED, DB_FULL)) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + db);
                s.execute("CREATE DATABASE " + db);
            }
        }
        connImported = DriverManager.getConnection(base + DB_IMPORTED, USER, PASSWORD);
        connFull = DriverManager.getConnection(base + DB_FULL, USER, PASSWORD);
        importedStore = new PostgreSQLFullBlockStore(params, connImported);
        fullStore = new PostgreSQLFullBlockStore(params, connFull);
        importedStore.create();
        fullStore.create();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (importedStore != null) {
            importedStore.close();
        }
        if (fullStore != null) {
            fullStore.close();
        }
        if (connImported != null) {
            connImported.close();
        }
        if (connFull != null) {
            connFull.close();
        }
    }

    // ------------------------------------------------------------------
    // Case 1: stakeconf present, confirming beacon row absent
    // ------------------------------------------------------------------

    @Test
    void case1ConfirmingBeaconRowAbsentStallsTheImportedFollower() throws Exception {
        buildChain(outsideCl);
        seedFullHistory(fullStore, outsideCl);
        seedImported(importedStore, connImported, outsideCl,
                false, false, false, true);

        List<StakeRecord> full = fullStore.getActiveStakeDepositsOnAncestry(currentEpoch,
                anchor.getHash());
        assertContainsValidator(full, "full-history node includes the deposit");

        assertThrows(TransientCheckException.class,
                () -> importedStore.getActiveStakeDepositsOnAncestry(currentEpoch, anchor.getHash()),
                "a stakeconf row naming a missing confirming beacon must defer, not truncate");
    }

    // ------------------------------------------------------------------
    // Case 2: stakeconf present, reward rows present, bodies absent
    // ------------------------------------------------------------------

    @Test
    void case2RewardRowsPresentBodiesAbsentMatchesFullHistory() throws Exception {
        buildChain(withinCl);
        seedFullHistory(fullStore, withinCl);
        seedImported(importedStore, connImported, withinCl,
                true, true, true, true);

        List<StakeRecord> full = fullStore.getActiveStakeDepositsOnAncestry(currentEpoch,
                anchor.getHash());
        assertContainsValidator(full, "full-history node includes the deposit");
        List<StakeRecord> imported = importedStore.getActiveStakeDepositsOnAncestry(currentEpoch,
                anchor.getHash());

        assertSameActiveSet(full, imported);
    }

    // ------------------------------------------------------------------
    // Case 3: stakeconf absent
    // ------------------------------------------------------------------

    @Test
    void case3StakeconfAbsentWithinWindowLosesTheDepositWeight() throws Exception {
        buildChain(withinCl);
        seedFullHistory(fullStore, withinCl);
        seedImported(importedStore, connImported, withinCl,
                true, true, true, false);

        List<StakeRecord> full = fullStore.getActiveStakeDepositsOnAncestry(currentEpoch,
                anchor.getHash());
        assertContainsValidator(full, "full-history node includes the deposit");
        List<StakeRecord> imported = importedStore.getActiveStakeDepositsOnAncestry(currentEpoch,
                anchor.getHash());

        // The brfact window still locates the STAKE reference, but without the
        // confirmation ledger the bond weight is zero and the capped active set
        // drops the validator, exactly as for a deposit below the window.
        assertFalse(imported.stream().anyMatch(r -> r != null && r.getPubkey() != null
                        && Utils.HEX.encode(r.getPubkey())
                                .equals(Utils.HEX.encode(validatorKey.getPubKey()))),
                "without stakeconf the within-window validator is dropped from the active set");
        assertFalse(fullAmount(full).equals(BigInteger.ZERO),
                "the full-history node carries the real bond weight");
    }

    @Test
    void case3StakeconfAbsentBelowWindowTruncatesTheActiveSet() throws Exception {
        buildChain(outsideCl);
        seedFullHistory(fullStore, outsideCl);
        seedImported(importedStore, connImported, outsideCl,
                false, false, false, false);

        List<StakeRecord> full = fullStore.getActiveStakeDepositsOnAncestry(currentEpoch,
                anchor.getHash());
        assertContainsValidator(full, "full-history node includes the deposit");
        List<StakeRecord> imported = importedStore.getActiveStakeDepositsOnAncestry(currentEpoch,
                anchor.getHash());

        assertFalse(imported.stream().anyMatch(r -> r != null && r.getPubkey() != null
                        && Utils.HEX.encode(r.getPubkey())
                                .equals(Utils.HEX.encode(validatorKey.getPubKey()))),
                "without stakeconf and outside the snapshot window the deposit is silently dropped");
    }

    // ------------------------------------------------------------------
    // chain and row seeding
    // ------------------------------------------------------------------

    private void buildChain(long confirmingCl) throws Exception {
        genesis = UtilGeneseBlock.createGenesis(params);
        validatorKey = PQKey.createNew();
        stake = stakeBlock(genesis, validatorKey, confirmingCl - 1L);
        stakeHash = stake.getHash();
        confirming = beacon(genesis, genesis.getHash(), confirmingCl,
                new HashSet<>(Set.of(stakeHash)));
        floorBeacon = beacon(confirming, confirming.getHash(), FLOOR_CL,
                new HashSet<>());
        anchor = beacon(floorBeacon, floorBeacon.getHash(), ANCHOR_CL, new HashSet<>());
    }

    private void seedFullHistory(PostgreSQLFullBlockStore store, long confirmingCl)
            throws Exception {
        putBlock(store, connFull, genesis, 0L, false);
        store.insertReward(genesis.getHash(), Sha256Hash.ZERO_HASH, 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);
        seedCommonDepositRows(store, true);

        putBlock(store, connFull, stake, confirmingCl - 1L, false);
        putBlock(store, connFull, confirming, confirmingCl, false);
        store.insertReward(confirming.getHash(), genesis.getHash(), confirmingCl);
        store.updateRewardConfirmed(confirming.getHash(), true);
        putBranchFact(store, confirming, confirmingCl, genesis.getHash(), Set.of(stakeHash));
        BranchFactTestSupport.materializeSummary(confirming, store);

        putBlock(store, connFull, floorBeacon, FLOOR_CL, false);
        store.insertReward(floorBeacon.getHash(), confirming.getHash(), FLOOR_CL);
        store.updateRewardConfirmed(floorBeacon.getHash(), true);
        putBranchFact(store, floorBeacon, FLOOR_CL, confirming.getHash(), Set.of());
        BranchFactTestSupport.materializeSummary(floorBeacon, store);

        putBlock(store, connFull, anchor, ANCHOR_CL, false);
        store.insertReward(anchor.getHash(), floorBeacon.getHash(), ANCHOR_CL);
        store.updateRewardConfirmed(anchor.getHash(), true);
        putBranchFact(store, anchor, ANCHOR_CL, floorBeacon.getHash(), Set.of());
        BranchFactTestSupport.materializeSummary(anchor, store);
    }

    /**
     * Seeds the snapshot-imported row set: a verified floor at C, windowed
     * blocks/txreward/brfact only for positions inside the confirmed window,
     * bodies pruned (empty {@code blocks.block} bytes) and the full-state
     * deposit/confirmation rows carried across the import.
     */
    private void seedImported(PostgreSQLFullBlockStore store, Connection conn,
            long confirmingCl, boolean beaconRows, boolean rewardRows, boolean stakeBlockRow,
            boolean withStakeconf) throws Exception {
        seedFloorRows(store);
        seedCommonDepositRows(store, withStakeconf);

        boolean confirmingInWindow = confirmingCl >= windowStart;
        if (stakeBlockRow && confirmingCl - 1L >= windowStart) {
            putBlock(store, conn, stake, confirmingCl - 1L, true);
        }
        if (confirmingInWindow && beaconRows) {
            putBlock(store, conn, confirming, confirmingCl, true);
            if (rewardRows) {
                store.insertReward(confirming.getHash(), genesis.getHash(), confirmingCl);
                store.updateRewardConfirmed(confirming.getHash(), true);
            }
            putBranchFact(store, confirming, confirmingCl, genesis.getHash(), Set.of(stakeHash));
            BranchFactTestSupport.materializeSummary(confirming, store);
        }
        // The floor checkpoint and anchor are inside the window in every case.
        putBlock(store, conn, floorBeacon, FLOOR_CL, true);
        store.insertReward(floorBeacon.getHash(), confirming.getHash(), FLOOR_CL);
        store.updateRewardConfirmed(floorBeacon.getHash(), true);
        putBranchFact(store, floorBeacon, FLOOR_CL, confirming.getHash(), Set.of());
        BranchFactTestSupport.materializeSummary(floorBeacon, store);

        putBlock(store, conn, anchor, ANCHOR_CL, false);
        store.insertReward(anchor.getHash(), floorBeacon.getHash(), ANCHOR_CL);
        store.updateRewardConfirmed(anchor.getHash(), true);
        putBranchFact(store, anchor, ANCHOR_CL, floorBeacon.getHash(), Set.of());
        BranchFactTestSupport.materializeSummary(anchor, store);
    }

    private void seedFloorRows(PostgreSQLFullBlockStore store) throws Exception {
        VerifiedFloorFixture floor = VerifiedFloorFixture.snapshot(params,
                floorBeacon.getHash(), FLOOR_CL, FLOOR_CL / slots, FLOOR_CL * slots).seed();
        for (java.util.Map.Entry<String, byte[]> e : floor.pos.entrySet()) {
            int sep = e.getKey().indexOf('/');
            store.savePosState(e.getKey().substring(0, sep), e.getKey().substring(sep + 1),
                    e.getValue());
        }
        assertNotNull(AncestryCheckpointIndex.loadCurrentFloorBaseline(store, slots, 0L),
                "precondition: the snapshot floor baseline verifies");
    }

    private void seedCommonDepositRows(PostgreSQLFullBlockStore store, boolean withStakeconf)
            throws Exception {
        StakeRecord record = new StakeRecord(validatorKey.getPubKey(),
                StakeService.MIN_STAKE, new byte[32]);
        record.setBlockHash(stakeHash);
        record.setActivatedEpoch(0L);
        store.saveStakeDeposit(record);
        Sha256Hash txHash = stake.getTransactions().get(0).getHash();
        store.saveStakeBond(new StakeBond(stakeHash, txHash, 0, validatorKey.getPubKey(),
                StakeService.MIN_STAKE, 0L));
        if (withStakeconf) {
            store.savePosState(StakeService.STAKE_CONFIRMATION_SERVICE,
                    stakeHash + ":" + confirming.getHash(),
                    Long.toString(confirming.getHeight())
                            .getBytes(StandardCharsets.UTF_8));
            store.savePosState(StakeService.STAKE_ACTIVATION_SERVICE,
                    stakeHash + ":" + confirming.getHash(),
                    "0".getBytes(StandardCharsets.UTF_8));
        }
    }

    private void putBranchFact(PostgreSQLFullBlockStore store, Block block, long chainlength,
            Sha256Hash prevReward, Set<Sha256Hash> refs) throws Exception {
        StringBuilder sb = new StringBuilder("C|1\n");
        sb.append("R|").append(chainlength).append("|0|")
                .append(prevReward == null || Sha256Hash.ZERO_HASH.equals(prevReward)
                        ? "-" : prevReward.toString())
                .append('\n');
        refs.stream().sorted().forEach(h -> sb.append("B|").append(h).append('\n'));
        store.savePosState("brfact",
                "b_" + Utils.HEX.encode(block.getHash().getBytes()),
                sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void putBlock(PostgreSQLFullBlockStore store, Connection conn, Block block,
            long chainlength, boolean pruneBody) throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        store.updateBlockEvaluationSolid(block.getHash(), 0L);
        if (pruneBody) {
            try (PreparedStatement s = conn.prepareStatement(
                    "UPDATE blocks SET block = '' WHERE hash = ?")) {
                s.setBytes(1, block.getHash().getBytes());
                s.executeUpdate();
            }
        }
    }

    private Block beacon(Block parent, Sha256Hash prevReward, long chainlength,
            Set<Sha256Hash> refs) throws Exception {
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
            out.writeInt(0);
            byte[] randaoCommitment = net.bigtai.server.service.RandaoService
                    .proposerCommitment(depositor);
            out.writeInt(randaoCommitment == null ? 0 : randaoCommitment.length);
            if (randaoCommitment != null) {
                out.write(randaoCommitment);
            }
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new Coin(BigInteger.valueOf(StakeService.MIN_STAKE.longValue()),
                net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    // ------------------------------------------------------------------
    // assertions / helpers
    // ------------------------------------------------------------------

    private static StakeRecord recordFor(List<StakeRecord> records, byte[] pubkey) {
        String hex = Utils.HEX.encode(pubkey);
        return records.stream()
                .filter(r -> r != null && r.getPubkey() != null
                        && Utils.HEX.encode(r.getPubkey()).equals(hex))
                .findFirst().orElse(null);
    }

    private void assertContainsValidator(List<StakeRecord> records, String message) {
        String hex = Utils.HEX.encode(validatorKey.getPubKey());
        assertTrue(records.stream().anyMatch(r -> r != null && r.getPubkey() != null
                        && Utils.HEX.encode(r.getPubkey()).equals(hex)),
                message);
    }

    private static BigInteger fullAmount(List<StakeRecord> records) {
        BigInteger sum = BigInteger.ZERO;
        for (StakeRecord r : records) {
            if (r != null && r.getAmount() != null) {
                sum = sum.add(r.getAmount());
            }
        }
        return sum;
    }

    private static void assertSameActiveSet(List<StakeRecord> full, List<StakeRecord> imported) {
        assertEquals(full.size(), imported.size(), "active-set size");
        for (int i = 0; i < full.size(); i++) {
            assertEquals(net.bigtai.core.Utils.HEX.encode(full.get(i).getPubkey()),
                    net.bigtai.core.Utils.HEX.encode(imported.get(i).getPubkey()),
                    "active-set member " + i);
            assertEquals(full.get(i).getAmount(), imported.get(i).getAmount(),
                    "active-set weight " + i);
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
}
