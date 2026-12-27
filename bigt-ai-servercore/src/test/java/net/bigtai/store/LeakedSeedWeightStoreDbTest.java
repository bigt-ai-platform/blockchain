package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.CasperService;

/**
 * H3 (2026-12-09 review): the store-derived ancestry set is the PRE-leak value
 * for a weight-only leak (a genesis seed has no bond to replace), so a leaked
 * seed kept full weight in the fold, {@code isEpochFinalized} and
 * {@code evaluateLeakEpoch} and finality could never reach 2/3. The store now
 * applies those deltas, bounded by the read epoch.
 *
 * <p>Runs against a scratch PostgreSQL database; skipped when none is reachable.
 */
public class LeakedSeedWeightStoreDbTest {

    private static final String SCRATCH_DB = "bigtangle_leaked_seed_h3";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;
    private Block anchor;
    private Block leakBoundary;
    private byte[] pubkey;
    private BigInteger seedAmount;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + SCRATCH_DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
            s.execute("CREATE DATABASE " + SCRATCH_DB);
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        try {
            store = new PostgreSQLFullBlockStore(params = TestParams.get(),
                    DriverManager.getConnection(base + SCRATCH_DB, USER, PASSWORD));
        } catch (SQLException e) {
            Assumptions.abort("cannot open scratch database " + SCRATCH_DB + ": " + e.getMessage());
        }
        store.create();

        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        // 2026-12-12 second pass: a leak boundary for epoch 5 must sit at or
        // below that epoch's end (191), not above it. The old fixture used the
        // anchor itself, which only passed because the bound was inverted.
        leakBoundary = beacon(genesis, 160);
        store.put(leakBoundary);
        store.updateBlockEvaluationChainlength(leakBoundary.getHash(), 160);
        store.updateBlockEvaluationConfirmed(leakBoundary.getHash(), true);
        anchor = beacon(leakBoundary, 640);
        store.put(anchor);
        store.updateBlockEvaluationChainlength(anchor.getHash(), 640);
        store.updateBlockEvaluationConfirmed(anchor.getHash(), true);

        pubkey = Sha256Hash.of("h3-seed".getBytes()).getBytes();
        seedAmount = net.bigtai.core.StakeWeights.MIN_STAKE;
        System.setProperty(GenesisValidatorSeeds.PROPERTY,
                Utils.HEX.encode(pubkey) + ":" + seedAmount);
        StakeRecord seed = new StakeRecord(pubkey, seedAmount, null);
        seed.setActivatedEpoch(0);
        store.saveStakeDeposit(seed);
    }

    @AfterEach
    public void tearDown() throws Exception {
        System.clearProperty(GenesisValidatorSeeds.PROPERTY);
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void aWeightOnlyLeakIsSubtractedFromTheAncestryRead() throws Exception {
        store.savePosState(CasperService.LEAK_SERVICE, "leakb_" + 5L, leakBoundary.getHash().getBytes());
        store.savePosState(CasperService.LEAK_SERVICE, deltaKey(5L),
                weightOnlyDelta().getBytes(StandardCharsets.UTF_8));

        assertEquals(0, seedAmount(5L).compareTo(BigInteger.ZERO),
                "the weight-only leak must reduce the chain-derived weight");
    }

    /**
     * 2026-12-12 second pass: the position bound is the HIGHEST allowed
     * position. An earlier epoch's boundary is below a later checkpoint's bound
     * and must still reduce its weight; passing the bound as the walk's
     * stop-below value dropped every such leak.
     */
    @Test
    public void anEarlierEpochLeakReducesALaterCheckpointWeight() throws Exception {
        store.savePosState(CasperService.LEAK_SERVICE, "leakb_" + 5L, leakBoundary.getHash().getBytes());
        store.savePosState(CasperService.LEAK_SERVICE, deltaKey(5L),
                weightOnlyDelta().getBytes(StandardCharsets.UTF_8));

        assertEquals(0, seedAmount(10L).compareTo(BigInteger.ZERO),
                "a leak from an earlier epoch is part of a later checkpoint's stake set");
    }

    @Test
    public void aLeakAfterTheReadEpochIsNotApplied() throws Exception {
        store.savePosState(CasperService.LEAK_SERVICE, "leakb_" + 5L, leakBoundary.getHash().getBytes());
        store.savePosState(CasperService.LEAK_SERVICE, deltaKey(5L),
                weightOnlyDelta().getBytes(StandardCharsets.UTF_8));

        assertEquals(0, seedAmount(4L).compareTo(seedAmount),
                "a later leak is not part of an earlier epoch's set");
    }

    @Test
    public void aValueRealLeakIsNotSubtractedAgain() throws Exception {
        store.savePosState(CasperService.LEAK_SERVICE, "leakb_" + 5L, leakBoundary.getHash().getBytes());
        store.savePosState(CasperService.LEAK_SERVICE, deltaKey(5L),
                ("v3:" + seedAmount + ":0:" + seedAmount + ":aa:bb:0:0:cc:dd:0")
                        .getBytes(StandardCharsets.UTF_8));

        assertEquals(0, seedAmount(5L).compareTo(seedAmount),
                "a value-real leak already reduced the bonds; do not subtract again");
    }

    /**
     * 2026-12-12 review: a delta without its {@code leakb_} marker cannot be
     * attributed to this anchor. It used to be treated as visible, so a stray
     * row reduced this node's weight while peers kept the full weight.
     */
    @Test
    public void aDeltaWithoutItsBoundaryMarkerIsNotVisible() throws Exception {
        store.savePosState(CasperService.LEAK_SERVICE, deltaKey(5L),
                weightOnlyDelta().getBytes(StandardCharsets.UTF_8));

        assertEquals(0, seedAmount(5L).compareTo(seedAmount),
                "no boundary marker: the reduction is not attributable to this anchor");
    }

    /**
     * 2026-12-12 review: a boundary block this node has not stored yet is a
     * missing dependency. The old code answered "not visible", so the lagging
     * node skipped the reduction its peers applied.
     */
    @Test
    public void anUnavailableBoundaryBlockDefersInsteadOfHidingTheLeak() throws Exception {
        Sha256Hash unsynced = Sha256Hash.of("unsynced-leak-boundary".getBytes());
        store.savePosState(CasperService.LEAK_SERVICE, "leakb_" + 5L, unsynced.getBytes());
        store.savePosState(CasperService.LEAK_SERVICE, deltaKey(5L),
                weightOnlyDelta().getBytes(StandardCharsets.UTF_8));

        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.server.data.TransientCheckException.class, () -> seedAmount(5L),
                "the read must defer until the boundary block arrives");
    }

    /**
     * 2026-12-12 review: a missing ancestry anchor used to return an EMPTY
     * validator set. The finality and correlation denominators then collapsed
     * (a slash could burn the whole bond instead of the 1/16 floor) on this
     * node only.
     */
    @Test
    public void anUnavailableAnchorDefersInsteadOfReturningAnEmptySet() throws Exception {
        Sha256Hash unsyncedAnchor = Sha256Hash.of("unsynced-stake-anchor".getBytes());

        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.server.data.TransientCheckException.class,
                () -> store.getActiveStakeDepositsOnAncestry(5L, unsyncedAnchor),
                "a missing anchor is missing chain state, not an empty validator set");
    }

    private BigInteger seedAmount(long epoch) throws Exception {
        List<StakeRecord> set = store.getActiveStakeDepositsOnAncestry(epoch, anchor.getHash());
        for (StakeRecord r : set) {
            if (java.util.Arrays.equals(r.getPubkey(), pubkey)) {
                return r.getAmount();
            }
        }
        // The active-set cap drops zero-effective-balance records, so a seed
        // reduced to zero by a leak is absent rather than present with weight 0.
        return BigInteger.ZERO;
    }

    private String deltaKey(long epoch) {
        return "delta_" + epoch + "_" + Utils.HEX.encode(pubkey);
    }

    private String weightOnlyDelta() {
        return "v2:" + seedAmount + ":0:" + seedAmount;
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
