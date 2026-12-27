package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.CasperService;

/**
 * C2 (review: consensus critic): confirm-time inactivity leak, validator
 * snapshot and finality collection must use the beacon's CHAIN epoch
 * ({@code RewardInfo.chainlength / slotsPerEpoch}), never its wall-clock slot
 * epoch ({@code getEpochForSlot(slot)}). On a production chain the wall-clock
 * slot epoch is ~10^5x larger, so the old confirm path persisted
 * {@code leak/owner_*} / {@code leak/base_*_*} / {@code leak/pending_<wall>}
 * rows under the wrong axis and fed wall-clock epochs to
 * {@code finalizeCheckpoint}, which no-op'd against every chain checkpoint.
 *
 * <p>Drives the real extracted confirm-path epoch state handler
 * ({@link BlockStoreService#applyConfirmedBeaconChainState}) against a real
 * PostgreSQL store with the production-shaped far-future slot offset, then
 * checks the leak/finality state keys written by the real chain-epoch calls.
 */
public class ConfirmLeakEpochDomainDbTest {

    private static final String DB = "bigtangle_confirm_epoch_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private long slots;
    private PostgreSQLFullBlockStore store;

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
        slots = params.getSlotsPerEpoch();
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
    public void confirmedBeaconUsesChainEpochForLeakAndFinalityNotWallSlotEpoch() throws Exception {
        // Chain epoch 3, but the beacon's wall-clock slot epoch is 5,000,000.
        long chainlength = 3L * slots + 1L;
        long chainEpoch = chainlength / slots;
        long wallSlotEpoch = 5_000_000L;
        long wallSlot = wallSlotEpoch * slots + 1L;
        assertEquals(3L, chainEpoch, "precondition: beacon sits in chain epoch 3");
        assertTrue(wallSlotEpoch > 100_000L,
                "precondition: production-shaped wall-clock slot epoch dwarfs the chain epoch");

        Block beacon = beacon(chainlength, wallSlot, wallSlotEpoch);
        store.put(beacon);
        // Seed one active deposit so the snapshot writer does not take its
        // "never freeze an empty set" early return and the row assertion below
        // observes the real writer output.
        StakeRecord active = new StakeRecord(new byte[] { 0x11 },
                net.bigtai.core.StakeWeights.MIN_STAKE, null);
        active.setActivatedEpoch(0);
        store.saveStakeDeposit(active);
        RecordingCasper casper = new RecordingCasper();
        List<Object[]> chainBeacons = new ArrayList<>();
        chainBeacons.add(new Object[] { chainlength, wrap(beacon) });

        Set<Long> finalityEpochs = BlockStoreService.applyConfirmedBeaconChainState(
                chainBeacons, slots, casper, store);

        assertEquals(List.of(2L), casper.leakEpochs,
                "the confirm inactivity leak must be keyed by the closed CHAIN epoch, not the wall slot epoch");
        assertEquals(new TreeSet<>(List.of(1L, 2L)), finalityEpochs,
                "the confirm finality collection must feed CHAIN epochs to finalizeCheckpoint");

        // Drive the post-commit finality loop the way confirmDo does.
        for (Long epoch : finalityEpochs) {
            casper.finalizeCheckpoint(epoch, store);
        }
        assertEquals(List.of(1L, 2L), casper.finalizedEpochs,
                "finalizeCheckpoint receives chain epochs only");
        assertEquals(List.of(1L, 2L), casper.ckptKeysWritten,
                "only chain-epoch checkpoint keys were persisted");

        // Real store assertions: chain-epoch keys exist; wall-epoch keys do not.
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, "applied_epoch_2"),
                "the leak applied for chain epoch 2");
        assertNull(store.getPosState(CasperService.LEAK_SERVICE,
                        "applied_epoch_" + wallSlotEpoch),
                "no leak row may be keyed by the wall-clock slot epoch");
        assertNull(store.getPosState(CasperService.LEAK_SERVICE,
                        "pending_" + wallSlotEpoch),
                "no pending leak row may be keyed by the wall-clock slot epoch");
        assertNotNull(store.getPosState("casper", "ckpt_2"),
                "the chain-epoch checkpoint row was written");
        assertNull(store.getPosState("casper", "ckpt_" + wallSlotEpoch),
                "no casper checkpoint row may be keyed by the wall-clock slot epoch");
        // C2 follow-up: the boundary snapshot write must NOT be a no-op. The
        // key uses the slot election domain shared with the live writer/reader,
        // while the active-set query used the beacon's chain epoch.
        assertNotNull(store.getPosState("posvalidators",
                        net.bigtai.server.service.SlotService.boundarySnapshotKey(
                                wallSlotEpoch - 1, beacon.getHash())),
                "a non-null boundary beacon must produce a real _chain snapshot row");
    }

    @Test
    public void multipleConfirmedBeaconsInOneEpochApplyLeakOnceAndInChainOrder() throws Exception {
        long firstChainlength = 3L * slots + 1L;
        long secondChainlength = 3L * slots + slots - 1L; // same chain epoch 3
        Block first = beacon(firstChainlength, 5_000_000L * slots + 1L, 5_000_000L);
        Block second = beacon(secondChainlength, 5_000_000L * slots + 2L, 5_000_000L);
        store.put(first);
        store.put(second);

        RecordingCasper casper = new RecordingCasper();
        // Deliberately pass the newer beacon first: the handler must sort by
        // reward chainlength and apply the epoch's leak exactly once.
        List<Object[]> chainBeacons = new ArrayList<>();
        chainBeacons.add(new Object[] { secondChainlength, wrap(second) });
        chainBeacons.add(new Object[] { firstChainlength, wrap(first) });

        Set<Long> finalityEpochs = BlockStoreService.applyConfirmedBeaconChainState(
                chainBeacons, slots, casper, store);

        assertEquals(List.of(2L), casper.leakEpochs,
                "one leak application per closed chain epoch in the confirm batch");
        assertEquals(List.of(first.getHash()), casper.leakBoundaries,
                "the single per-epoch leak call is anchored to the earliest"
                        + " reward-chainlength beacon even when input order is reversed");
        assertEquals(new TreeSet<>(List.of(1L, 2L)), finalityEpochs);
        assertNull(store.getPosState(CasperService.LEAK_SERVICE, "applied_epoch_5000000"),
                "no wall-clock epoch key may appear for any confirmed beacon");
    }

    private Block beacon(long chainlength, long slot, long slotEpoch) throws Exception {
        Sha256Hash prev = Sha256Hash.of(("parent-" + chainlength).getBytes());
        Block block = Block.setBlock7(params, prev, prev, BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction reward = new Transaction(params);
        reward.setDataClassName("RewardInfo");
        reward.setData(new RewardInfo(prev, new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(reward);
        SlotData sd = new SlotData(slot, slotEpoch, 0L, prev);
        block.addTransaction(SlotDataCodec.toTransaction(params, sd));
        return block;
    }

    private BlockWrap wrap(Block block) {
        return new BlockWrap(block,
                BlockEvaluation.build(block.getHash(), 0, -1, 0, 0, 1, false), params);
    }

    /** Records the chain-epoch calls and writes representative state keys. */
    private static final class RecordingCasper extends CasperService {
        final List<Long> leakEpochs = new ArrayList<>();
        final List<Sha256Hash> leakBoundaries = new ArrayList<>();
        final List<Long> finalizedEpochs = new ArrayList<>();
        final List<Long> ckptKeysWritten = new ArrayList<>();

        @Override
        public void applyInactivityLeak(long epoch, Block boundaryBeacon, BlockStoreInterface store) {
            leakEpochs.add(epoch);
            leakBoundaries.add(boundaryBeacon.getHash());
            try {
                store.savePosState(LEAK_SERVICE, "applied_epoch_" + epoch,
                        new byte[] { 1 });
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

        @Override
        public Block canonicalLeakBoundary(long leakEpoch, Block reference, BlockStoreInterface store) {
            // The synthetic beacons in this test are not persisted in the real
            // store; the canonical boundary normalization is covered by
            // ConfirmSnapshotLeakDomainTest with a full fake ancestry.
            return reference;
        }

        @Override
        public void finalizeCheckpoint(long epoch, BlockStoreInterface store) throws Exception {
            finalizedEpochs.add(epoch);
            ckptKeysWritten.add(epoch);
            store.savePosState("casper", "ckpt_" + epoch,
                    new byte[] { 1 });
        }
    }
}
