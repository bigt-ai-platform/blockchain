package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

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
import net.bigtai.core.StakeBond;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.core.ValidatorPubkeyIndex;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * C3 (2026-12-22 consensus review): a missing local stake row during a leak
 * revert is only a withdrawn bond when the unwound branch proves the LATEST
 * accepted generation was ended and its withdrawal release is finalized on the
 * boundary ancestry. Otherwise the revert must defer and leave every leak row
 * intact.
 */
public class LeakRevertMissingStakeRowDbTest {

    private static final String DB = "bigtangle_leak_missing_stake";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private NetworkParameters params;
    private PostgreSQLFullBlockStore store;
    private CasperService casper;
    private PQKey key;
    private byte[] pubkey;
    private String hex;
    private long slotsPerEpoch;
    private final BigInteger pre = net.bigtai.core.StakeWeights.MIN_STAKE;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD);
                Statement s = maintenance.createStatement()) {
            s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                    + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
            s.execute("DROP DATABASE IF EXISTS " + DB);
            s.execute("CREATE DATABASE " + DB);
        } catch (SQLException e) {
            Assumptions.abort("PostgreSQL not reachable: " + e.getMessage());
            return;
        }
        params = new TestParams();
        // With 8192 slots per epoch the withdrawal delay is one epoch, so a
        // finality fixture with two epochs of votes can prove a release.
        params.setSlotsPerEpoch(8192L);
        slotsPerEpoch = params.getSlotsPerEpoch();
        CasperService.useAttestationPolicy(params);
        store = new PostgreSQLFullBlockStore(params, DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
        key = PQKey.createNew();
        pubkey = key.getPubKey();
        hex = Utils.HEX.encode(pubkey);
        casper = new CasperService();
        set(casper, "networkParameters", params);
        @SuppressWarnings("unchecked")
        Map<Long, CasperService.Checkpoint> checkpoints =
                (Map<Long, CasperService.Checkpoint>) field(casper, "checkpoints");
        java.lang.reflect.Constructor<CasperService.Checkpoint> ctor =
                CasperService.Checkpoint.class.getDeclaredConstructor(Sha256Hash.class, long.class);
        ctor.setAccessible(true);
        CasperService.Checkpoint fin = ctor.newInstance(Sha256Hash.ZERO_HASH, 0L);
        java.lang.reflect.Field finalized = CasperService.Checkpoint.class.getDeclaredField("finalized");
        finalized.setAccessible(true);
        finalized.setBoolean(fin, true);
        checkpoints.put(0L, fin);
    }

    @AfterEach
    public void tearDown() {
        if (store != null) {
            try {
                store.close();
            } catch (Exception ignored) {
                // best effort
            }
        }
    }

    @Test
    public void missingStakeRowWithoutBranchWithdrawalProofDefersAndKeepsLeakRows() throws Exception {
        long epoch = 10;
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.put(genesis);
        store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
        store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        store.updateBlockEvaluationConfirmed(genesis.getHash(), true);
        Block boundary = beam(genesis, epoch);
        store.put(boundary);
        store.updateBlockEvaluationConfirmed(boundary.getHash(), true);

        StakeBond bond = new StakeBond(Sha256Hash.of("bond-block".getBytes()), Sha256Hash.of("bond-tx".getBytes()),
                0, pubkey, pre, 0);
        insertConfirmedBlockRow(bond.getBlockHash(), 7);
        store.saveStakeBond(bond);
        StakeRecord deposit = new StakeRecord(pubkey, pre, null);
        deposit.setActivatedEpoch(0);
        store.saveStakeDeposit(deposit);

        casper.applyInactivityLeak(epoch, boundary, store);
        String deltaKey = "delta_" + epoch + "_" + hex;
        String doneKey = "done_" + epoch + "_" + hex;
        String ownerKey = "owner_" + boundary.getHashAsString();
        String appliedKey = "applied_epoch_" + epoch;
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, deltaKey),
                "precondition: the leak recorded its delta");
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, doneKey));
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, ownerKey));
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, appliedKey));
        byte[] deltaBefore = store.getPosState(CasperService.LEAK_SERVICE, deltaKey);

        // Local row disappears without any withdrawal on the branch.
        store.deleteStakeDeposit(pubkey);

        assertThrows(TransientCheckException.class,
                () -> casper.revertInactivityLeak(boundary, store),
                "a missing row without branch withdrawal proof is missing state and must defer");
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, deltaKey),
                "the delta row must remain intact on a deferred revert");
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, doneKey));
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, ownerKey));
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, appliedKey));
        assertEquals(deltaBefore.length, store.getPosState(CasperService.LEAK_SERVICE, deltaKey).length);
    }

    @Test
    public void branchProvenFinalizedWithdrawalSkipsRestoreAndRemovesAllLeakRows() throws Exception {
        final long leakEpoch = 50;
        WithdrawalFixture f = withdrawalFixture(key, true, false);
        assertReleaseFinalized(f.boundary, pubkey, true);

        seedLeakRows(f.boundary, pubkey, leakEpoch);
        casper.revertInactivityLeak(f.boundary, store);

        assertNull(store.getStakeDeposit(pubkey), "the withdrawn row is not resurrected");
        assertNull(store.getPosState(CasperService.LEAK_SERVICE, "delta_" + leakEpoch + "_" + hex));
        assertNull(store.getPosState(CasperService.LEAK_SERVICE, "done_" + leakEpoch + "_" + hex));
        assertNull(store.getPosState(CasperService.LEAK_SERVICE, "owner_" + f.boundary.getHashAsString()));
        assertNull(store.getPosState(CasperService.LEAK_SERVICE, "applied_epoch_" + leakEpoch));
    }

    @Test
    public void unfinalizedWithdrawalReleaseIsNotProofAndDefers() throws Exception {
        final long leakEpoch = 50;
        WithdrawalFixture f = withdrawalFixture(key, false, false);
        assertReleaseFinalized(f.boundary, pubkey, false);

        seedLeakRows(f.boundary, pubkey, leakEpoch);
        byte[] deltaBefore = store.getPosState(CasperService.LEAK_SERVICE, "delta_" + leakEpoch + "_" + hex);
        assertThrows(TransientCheckException.class,
                () -> casper.revertInactivityLeak(f.boundary, store),
                "an unfinalized release tranche is not a withdrawal proof");
        assertLeakRowsIntact(f.boundary, pubkey, leakEpoch, deltaBefore);
    }

    @Test
    public void liveReStakeAfterReleasedGenerationIsNotProofAndDefers() throws Exception {
        final long leakEpoch = 50;
        WithdrawalFixture f = withdrawalFixture(key, true, true);
        AncestryFold.Derived derived = StakeService.branchFoldFor(f.boundary.getHash(), store).derive(store);
        long generations = derived.generations().stream()
                .filter(g -> g != null && hex.equals(g.pubkeyHex())).count();
        assertEquals(2, generations,
                "precondition: the fold accepts both the released generation and the live re-stake");

        seedLeakRows(f.boundary, pubkey, leakEpoch);
        byte[] deltaBefore = store.getPosState(CasperService.LEAK_SERVICE, "delta_" + leakEpoch + "_" + hex);
        assertThrows(TransientCheckException.class,
                () -> casper.revertInactivityLeak(f.boundary, store),
                "a live latest generation means the missing row is not a branch withdrawal");
        assertLeakRowsIntact(f.boundary, pubkey, leakEpoch, deltaBefore);
    }

    private void assertLeakRowsIntact(Block boundary, byte[] pubkey, long leakEpoch, byte[] deltaBefore)
            throws Exception {
        String pubHex = Utils.HEX.encode(pubkey);
        assertEquals(deltaBefore.length,
                store.getPosState(CasperService.LEAK_SERVICE, "delta_" + leakEpoch + "_" + pubHex).length,
                "the delta row must remain intact on a deferred revert");
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, "done_" + leakEpoch + "_" + pubHex));
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, "owner_" + boundary.getHashAsString()));
        assertNotNull(store.getPosState(CasperService.LEAK_SERVICE, "applied_epoch_" + leakEpoch));
    }

    private void seedLeakRows(Block boundary, byte[] pubkey, long leakEpoch) throws Exception {
        String pubHex = Utils.HEX.encode(pubkey);
        store.savePosState(CasperService.LEAK_SERVICE, "owner_" + boundary.getHashAsString(),
                String.valueOf(leakEpoch).getBytes(StandardCharsets.UTF_8));
        store.savePosState(CasperService.LEAK_SERVICE, "applied_epoch_" + leakEpoch, new byte[] { 1 });
        store.savePosState(CasperService.LEAK_SERVICE, "delta_" + leakEpoch + "_" + pubHex,
                "5".getBytes(StandardCharsets.UTF_8));
        store.savePosState(CasperService.LEAK_SERVICE, "done_" + leakEpoch + "_" + pubHex, new byte[] { 1 });
    }

    private void assertReleaseFinalized(Block boundary, byte[] pubkey, boolean expected) throws Exception {
        String pubHex = Utils.HEX.encode(pubkey);
        AncestryFold.Derived derived = StakeService.branchFoldFor(boundary.getHash(), store).derive(store);
        AncestryFold.BranchGeneration generation = derived.generations().stream()
                .filter(g -> g != null && pubHex.equals(g.pubkeyHex()))
                .findFirst().orElseThrow(() -> new AssertionError("fixture has no generation for the key"));
        assertTrue(generation.exitPosition() >= 0, "fixture generation must be ended");
        assertTrue(generation.releaseEpoch() >= 0, "fixture generation must have a release tranche");
        assertEquals(expected,
                AncestryFold.releaseFinalizedBefore(boundary.getHash(), generation.releaseEpoch(),
                        slotsPerEpoch, store, derived.generations()),
                "fixture release finality mismatch");
    }

    /**
     * Builds the same branch shape as
     * {@code AncestryFoldReleaseFinalityTest}: an exited offender generation
     * whose release tranche is at epoch 4, a voter staked early enough to
     * contribute weight, and optional votes that finalize epoch 4.
     */
    private WithdrawalFixture withdrawalFixture(PQKey offender, boolean includeVotes, boolean includeRestake)
            throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        PQKey voter = PQKey.createNew();
        ValidatorPubkeyIndex.register(offender.getPubKey());
        ValidatorPubkeyIndex.register(voter.getPubKey());

        Block stake = BranchFactTestSupport.stakeBlock(params, genesis, offender, StakeService.MIN_STAKE, 1);
        Block exit = BranchFactTestSupport.exitBlock(params, genesis, offender.getPubKey(), 2);
        Block voterStake = BranchFactTestSupport.stakeBlock(params, genesis, voter, StakeService.MIN_STAKE, 3);
        putConfirmed(stake, 1L);
        putConfirmed(exit, 2L);
        putConfirmed(voterStake, 3L);
        StakeRecord voterRow = new StakeRecord(voter.getPubKey(), StakeService.MIN_STAKE, voter.getPubKeyHash());
        voterRow.setActivatedEpoch(0L);
        voterRow.setBlockHash(voterStake.getHash());
        store.saveStakeDeposit(voterRow);

        long voterChainlength = 1L;
        Block b0 = beacon(genesis, genesis.getHash(), voterChainlength,
                List.of(voterStake.getHash()), List.of(), 40);
        putBeacon(b0, genesis.getHash(), voterChainlength);
        BranchFactTestSupport.recordConfirmed(b0, List.of(voterStake), store);

        long eventChainlength = 4L * slotsPerEpoch;
        Block b1 = beacon(b0, b0.getHash(), eventChainlength,
                List.of(stake.getHash(), exit.getHash()), List.of(), 41);
        putBeacon(b1, b0.getHash(), eventChainlength);
        BranchFactTestSupport.recordConfirmed(b1, List.of(stake, exit), store);

        Block restake = null;
        List<Sha256Hash> b2Refs = new ArrayList<>();
        if (includeRestake) {
            restake = BranchFactTestSupport.stakeBlock(params, genesis, offender,
                    StakeService.MIN_STAKE.multiply(BigInteger.TWO), 4);
            putConfirmed(restake, 5L);
            b2Refs.add(restake.getHash());
        }
        long candidateChainlength = 6L * slotsPerEpoch;
        List<AttestationData> votes = new ArrayList<>();
        if (includeVotes) {
            votes.add(vote(voter, 4, 0, genesis.getHash(), b1.getHash()));
            votes.add(vote(voter, 5, 4, b1.getHash(), b1.getHash()));
        }
        Block b2 = beacon(b1, b1.getHash(), candidateChainlength, b2Refs, votes, 42);
        putBeacon(b2, b1.getHash(), candidateChainlength);
        BranchFactTestSupport.recordConfirmed(b2,
                includeRestake ? List.of(restake) : List.of(), store);
        return new WithdrawalFixture(b2, stake, exit, restake);
    }

    private AttestationData vote(PQKey voter, long targetEpoch, long sourceEpoch,
            Sha256Hash sourceCheckpoint, Sha256Hash targetCheckpoint) {
        AttestationData a = new AttestationData();
        long slot = AttestationData.assignedSlot(voter.getPubKey(), targetEpoch, slotsPerEpoch);
        a.setSlot(slot);
        a.setEpoch(params.getEpochForSlot(slot));
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setSourceCheckpoint(sourceCheckpoint);
        a.setTargetCheckpoint(targetCheckpoint);
        a.setBeaconBlockHash(Sha256Hash.of(("head-" + targetEpoch).getBytes()));
        a.setValidatorPubkey(voter.getPubKey());
        AttestationSigner.sign(a, voter, params);
        return a;
    }

    private Block beacon(Block dagParent, Sha256Hash prevReward, long chainlength,
            List<Sha256Hash> refs, List<AttestationData> votes, int salt) throws Exception {
        Block b = Block.createBlock(params, dagParent, dagParent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(chainlength);
        b.setTime(1_700_000_000L + salt * 10_000L + chainlength);
        Transaction rtx = new Transaction(params);
        rtx.setData(new RewardInfo(prevReward, new HashSet<>(refs), chainlength).toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(chainlength, chainlength / slotsPerEpoch, salt, dagParent.getHash());
        sd.setAttestations(new ArrayList<>(votes));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        b.invalidateTransactionHashes();
        return b;
    }

    private void putConfirmed(Block block, long chainlength) throws Exception {
        store.put(block);
        store.updateBlockEvaluationChainlength(block.getHash(), chainlength);
        store.updateBlockEvaluationSolid(block.getHash(), 2);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
    }

    private void putBeacon(Block beacon, Sha256Hash prevReward, long chainlength) throws Exception {
        putConfirmed(beacon, chainlength);
        store.insertReward(beacon.getHash(), prevReward, chainlength);
        store.updateRewardConfirmed(beacon.getHash(), true);
    }

    private static final class WithdrawalFixture {
        final Block boundary;
        final Block stake;
        final Block exit;
        final Block restake;

        WithdrawalFixture(Block boundary, Block stake, Block exit, Block restake) {
            this.boundary = boundary;
            this.stake = stake;
            this.exit = exit;
            this.restake = restake;
        }
    }

    private Block beam(Block parent, long epoch) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength((epoch + 1) * params.getSlotsPerEpoch());
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        b.invalidateTransactionHashes();
        return b;
    }

    private void insertConfirmedBlockRow(Sha256Hash hash, long height) throws SQLException {
        try (PreparedStatement s = store.getConnection().prepareStatement(
                "INSERT INTO blocks (hash, height, block, prevblockhash, prevbranchblockhash, blocktype, "
                        + "chainlength, chainlengthlastupdate, confirmed, solid, inserttime) "
                        + "VALUES (?, ?, ?, ?, ?, 'BLOCKTYPE_STAKE', 0, 0, TRUE, 2, 0)")) {
            s.setBytes(1, hash.getBytes());
            s.setLong(2, height);
            s.setBytes(3, new byte[] { 0 });
            s.setBytes(4, Sha256Hash.ZERO_HASH.getBytes());
            s.setBytes(5, Sha256Hash.ZERO_HASH.getBytes());
            s.executeUpdate();
        }
    }

    private static Object field(Object target, String name) throws Exception {
        java.lang.reflect.Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }
}
