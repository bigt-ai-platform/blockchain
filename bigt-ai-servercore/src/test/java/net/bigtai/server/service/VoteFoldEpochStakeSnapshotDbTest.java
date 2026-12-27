package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.core.ValidatorPubkeyIndex;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.store.GenesisValidatorSeeds;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * C1 acceptance regression on real PostgreSQL stores: the justification
 * denominator for target epoch E is ONE active-stake snapshot taken at E's
 * FIXED end position {@code (E + 1) * slotsPerEpoch - 1}, not the current tip.
 *
 * <p>A fold tip inside E has no fixed snapshot yet, even when an actual EXIT
 * transition has already shrunk the current active set enough that the same
 * votes would justify against that moving denominator. Two independent stores
 * (with unequal stakes, the real EXIT transition and the identical branch) must
 * agree once the tip reaches the epoch end.
 *
 * <p>Runs against scratch PostgreSQL databases and is skipped when none is
 * reachable.
 */
public class VoteFoldEpochStakeSnapshotDbTest {

    private static final String DB_A = "bigtangle_vote_snapshot_a";
    private static final String DB_B = "bigtangle_vote_snapshot_b";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private long slots;
    private StakeService stakeService;
    private final List<PostgreSQLFullBlockStore> stores = new ArrayList<>();

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            for (String database : new String[] { DB_A, DB_B }) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + database + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + database);
                s.execute("CREATE DATABASE " + database);
            }
        } finally {
            try {
                maintenance.close();
            } catch (SQLException ignored) {
                // best effort
            }
        }
        params = TestParams.get();
        slots = params.getSlotsPerEpoch();
        CasperService.useAttestationPolicy(params);
        CasperService.clearJustifiedOnAncestryCache();
        CasperService.resetEquivocationState();
        stakeService = new StakeService();
        set(stakeService, "networkParameters", params);
        set(stakeService, "serverConfiguration", null);
    }

    @AfterEach
    public void tearDown() {
        for (PostgreSQLFullBlockStore store : stores) {
            try {
                store.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    @Test
    public void fixedEpochEndSnapshotIgnoresAnInProgressTipAfterAnActualExitOnBothStores()
            throws Exception {
        PostgreSQLFullBlockStore storeA = openStore(DB_A);
        PostgreSQLFullBlockStore storeB = openStore(DB_B);

        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        PQKey c = PQKey.createNew();
        // Unequal effective balances, all above the minimum: A = 2M, B = 2M,
        // C = M. Before the EXIT A+C is 60% of the total; after B exits it is
        // the whole remaining set.
        BigInteger amountA = StakeService.MIN_STAKE.multiply(BigInteger.TWO);
        BigInteger amountB = StakeService.MIN_STAKE.multiply(BigInteger.TWO);
        BigInteger amountC = StakeService.MIN_STAKE;

        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block boundary = beacon(genesis, slots, List.of());
        List<AttestationData> votes = List.of(
                vote(a, 1L, 0L, boundary, genesis),
                vote(c, 1L, 0L, boundary, genesis));
        Block votesBlock = beacon(boundary, slots + 2, votes);
        Block exitConfirmBeacon = beacon(votesBlock, slots + 6, List.of());
        Block midTip = beacon(exitConfirmBeacon, slots + 8, List.of());
        Block epochEnd = beacon(midTip, 2L * slots - 1L, List.of());
        Block finalTip = beacon(epochEnd, 2L * slots + 5L, List.of());

        Block exit = exitBlock(genesis, b, 2L);

        for (PostgreSQLFullBlockStore store : List.of(storeA, storeB)) {
            putGenesis(store, genesis);
            putBeacon(store, boundary, genesis.getHash(), slots);
            putBeacon(store, votesBlock, boundary.getHash(), slots + 2);
            putBeacon(store, exitConfirmBeacon, votesBlock.getHash(), slots + 6);
            putBeacon(store, midTip, exitConfirmBeacon.getHash(), slots + 8);
            putBeacon(store, epochEnd, midTip.getHash(), 2L * slots - 1L);
            putBeacon(store, finalTip, epochEnd.getHash(), 2L * slots + 5L);
            store.put(exit);
            store.updateBlockEvaluationChainlength(exit.getHash(), 2L);
            store.updateBlockEvaluationConfirmed(exit.getHash(), false);
            store.updateBlockEvaluationSolid(exit.getHash(), 0L);

            seedDeposit(store, a, amountA);
            seedDeposit(store, b, amountB);
            seedDeposit(store, c, amountC);

            // The actual EXIT transition is confirmed at parent position
            // slots+5, inside target epoch 1 (epoch end is 2*slots-1).
            PosTransitionService.applyConfirmed(stakeService,
                    List.of(wrap(store, exit)), (slots + 6) / slots, slots, -1L,
                    exitConfirmBeacon, store);
            StakeRecord exited = store.getStakeDeposit(b.getPubKey());
            assertNotNull(exited, "precondition: the validator row exists");
            assertTrue(exited.isExiting(), "precondition: the EXIT transition applied");
        }

        String aHex = Utils.HEX.encode(a.getPubKey());
        String bHex = Utils.HEX.encode(b.getPubKey());
        String cHex = Utils.HEX.encode(c.getPubKey());

        // The live active set at the in-progress tip already excludes the
        // exited validator: this is exactly the moving denominator the old
        // snapshot read used.
        List<StakeRecord> atMid = storeA.getActiveStakeDepositsOnAncestry(1L, midTip.getHash());
        Set<String> atMidKeys = pubkeys(atMid);
        assertEquals(Set.of(aHex, cHex), atMidKeys,
                "the EXIT inside epoch 1 removes B from the current-tip active set");
        assertFalse(atMidKeys.contains(bHex));

        // Tip inside target epoch 1: the fixed epoch-end snapshot is not
        // derivable yet, so the votes must NOT justify the in-progress epoch.
        CasperService.VoteFoldResult midA = fold(midTip, slots + 8, storeA);
        CasperService.VoteFoldResult midB = fold(midTip, slots + 8, storeB);
        assertFalse(midA.justified.contains(1L),
                "an in-progress epoch must not justify against the current-tip denominator");
        assertFalse(midB.justified.contains(1L));
        assertTrue(midA.chosen(1L).isEmpty(),
                "no vote is counted for target epoch 1 until the epoch-end snapshot is available");
        assertEquals(midA.justified, midB.justified,
                "two database stores agree the in-progress epoch is not justified");
        assertEquals(midA.chosen(1L).keySet(), midB.chosen(1L).keySet());

        // Once the tip reaches the fixed epoch end, both stores derive the same
        // epoch-end snapshot (A and C, with the actual EXIT applied) and justify
        // from it. An independent later tip must not move the denominator.
        CasperService.VoteFoldResult endA = fold(epochEnd, 2L * slots - 1L, storeA);
        CasperService.VoteFoldResult endB = fold(epochEnd, 2L * slots - 1L, storeB);
        assertTrue(endA.justified.contains(1L),
                "the fixed epoch-end snapshot justifies the epoch on store A");
        assertTrue(endB.justified.contains(1L),
                "the fixed epoch-end snapshot justifies the epoch on store B");
        assertEquals(endA.justified, endB.justified);
        assertEquals(endA.chosen(1L).keySet(), endB.chosen(1L).keySet());
        assertEquals(Set.of(aHex, cHex), endA.chosen(1L).keySet(),
                "both canonical voters are selected from the fixed snapshot");

        CasperService.VoteFoldResult finalA = fold(finalTip, 2L * slots + 5L, storeA);
        CasperService.VoteFoldResult finalB = fold(finalTip, 2L * slots + 5L, storeB);
        assertEquals(endA.justified, finalA.justified,
                "advancing the tip past the epoch end does not change the target epoch's verdict");
        assertEquals(endA.chosen(1L).keySet(), finalA.chosen(1L).keySet());
        assertEquals(finalA.justified, finalB.justified,
                "two database stores agree after the tip advances past the epoch end");
        assertEquals(finalA.chosen(1L).keySet(), finalB.chosen(1L).keySet());
        // No vote from outside the fixed snapshot leaked into the tally.
        assertFalse(finalA.chosen(1L).containsKey(bHex));
    }

    private CasperService.VoteFoldResult fold(Block tip, long tipChainlength,
            PostgreSQLFullBlockStore store) throws Exception {
        Map<String, AttestationData> included = CasperService.includedAttestationsFrom(
                tip.getHash(), store, slots);
        return CasperService.voteFoldOnAncestry(tip.getHash(), tipChainlength, included,
                tip.getHash(), slots, store);
    }

    private static Set<String> pubkeys(List<StakeRecord> records) {
        Set<String> out = new HashSet<>();
        if (records != null) {
            for (StakeRecord r : records) {
                if (r != null && r.getPubkey() != null) {
                    out.add(Utils.HEX.encode(r.getPubkey()));
                }
            }
        }
        return out;
    }

    private void seedDeposit(PostgreSQLFullBlockStore store, PQKey key, BigInteger amount)
            throws Exception {
        StakeRecord record = new StakeRecord(key.getPubKey(), amount, key.getPubKeyHash());
        record.setBlockHash(null);
        record.setTxHash(GenesisValidatorSeeds.seedMarker(key.getPubKey()));
        record.setActivatedEpoch(0L);
        store.saveStakeDeposit(record);
    }

    private void putGenesis(PostgreSQLFullBlockStore store, Block genesis) throws Exception {
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        store.updateBlockEvaluationSolid(genesis.getHash(), 2L);
        store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);
    }

    private void putBeacon(PostgreSQLFullBlockStore store, Block beacon, Sha256Hash prevReward,
            long chainlength) throws Exception {
        store.put(beacon);
        store.updateBlockEvaluationChainlength(beacon.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(beacon.getHash(), true);
        store.updateBlockEvaluationSolid(beacon.getHash(), 2L);
        store.insertReward(beacon.getHash(), prevReward, chainlength);
        store.updateRewardConfirmed(beacon.getHash(), true);
    }

    private BlockWrap wrap(PostgreSQLFullBlockStore store, Block block) throws Exception {
        return new BlockWrap(block, store.getBlockEvaluationsByhashs(block.getHash()), params);
    }

    private AttestationData vote(PQKey key, long targetEpoch, long sourceEpoch, Block target,
            Block source) {
        ValidatorPubkeyIndex.register(key.getPubKey());
        AttestationData a = new AttestationData();
        long wallClockEpoch = 50_000L;
        a.setEpoch(wallClockEpoch);
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(target.getHash());
        a.setSourceCheckpoint(source.getHash());
        a.setTargetCheckpoint(target.getHash());
        a.setValidatorPubkey(key.getPubKey());
        a.setSlot(AttestationData.assignedSlot(key.getPubKey(), wallClockEpoch, slots));
        CasperService.useAttestationPolicy(params);
        a.setSignature(key.sign(a.signingHash(params)).serialize());
        return a;
    }

    private Block beacon(Block prev, long chainlength, List<AttestationData> attestations)
            throws Exception {
        Block b = Block.createBlock(params, prev, prev);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(chainlength);
        b.setTime(1_700_000_000L + chainlength);
        Transaction rtx = new Transaction(params);
        RewardInfo ri = new RewardInfo(prev.getHash(), new HashSet<>(), chainlength);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        if (attestations != null && !attestations.isEmpty()) {
            SlotData sd = new SlotData(chainlength, chainlength / slots, 0L, prev.getHash());
            sd.setAttestations(new ArrayList<>(attestations));
            sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
            b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        }
        b.invalidateTransactionHashes();
        return b;
    }

    private Block exitBlock(Block parent, PQKey validator, long height) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_EXIT);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(("{\"pubkey\":\"" + Utils.HEX.encode(validator.getPubKey()) + "\",\"nonce\":1}")
                .getBytes(StandardCharsets.UTF_8));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private PostgreSQLFullBlockStore openStore(String database) throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        PostgreSQLFullBlockStore store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + database, USER, PASSWORD));
        store.create();
        stores.add(store);
        return store;
    }

    private static Connection openOrSkip(String base) {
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

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
