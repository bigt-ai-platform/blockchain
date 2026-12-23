package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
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
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * Fourth-review finding 2: a deferred leak epoch must not be applied after a
 * newer leak and must not be recomputed against a stake table that moved after
 * its boundary.
 *
 * <p>Two nodes confirm the same chain:
 * <ul>
 *   <li>reference — applies leak 11, then leak 12, then a top-up;</li>
 *   <li>deferred — applies leak 11, defers 12 (finality not derivable yet),
 *       applies the top-up, then applies 12 when its boundary is confirmed.</li>
 * </ul>
 *
 * The recorded per-epoch basis makes the deferred application equal to the
 * in-order one; the old code recomputed from the post-top-up amount and
 * truncated against a different base.
 */
class LeakDeferralOrderTest {

    private static final long FINALIZED_EPOCH = 4;
    private static final long FIRST_LEAK_EPOCH = 11;
    private static final long DEFERRED_EPOCH = 12;
    private static final BigInteger PRE = BigInteger.valueOf(1_000_000);
    private static final BigInteger TOP_UP = BigInteger.valueOf(5_000);

    private NetworkParameters params;
    private long slots;
    private PQKey validator;
    private StakeService stakeService;

    @BeforeEach
    void setUp() throws Exception {
        params = TestParams.get();
        slots = params.getSlotsPerEpoch();
        validator = PQKey.createNew();
        stakeService = new StakeService();
        set(stakeService, "networkParameters", params);
    }

    @AfterEach
    void tearDown() {
    }

    @Test
    void aDeferredEpochAppliedAfterATopUpEqualsAnInOrderApplication() throws Exception {
        ChainStore reference = new ChainStore();
        CasperService referenceCasper = newCasper(reference);
        referenceCasper.applyInactivityLeak(FIRST_LEAK_EPOCH, reference.blockAt(FIRST_LEAK_EPOCH + 1),
                reference.proxy());
        referenceCasper.applyInactivityLeak(DEFERRED_EPOCH, reference.blockAt(DEFERRED_EPOCH + 1),
                reference.proxy());
        reference.topUp(TOP_UP);

        // Deferred node: leak 11 applies, then epoch 12 is deferred because this
        // boundary does not cross into epoch 12. Its basis is captured BEFORE
        // the top-up.
        ChainStore deferred = new ChainStore();
        deferred.hide(6); // the walk cannot reach the votes yet: finality unproven
        CasperService deferredCasper = newCasper(deferred);
        deferredCasper.applyInactivityLeak(FIRST_LEAK_EPOCH, deferred.blockAt(FIRST_LEAK_EPOCH + 1),
                deferred.proxy());
        deferredCasper.applyInactivityLeak(DEFERRED_EPOCH, deferred.blockAt(DEFERRED_EPOCH),
                deferred.proxy());
        assertNotNull(deferred.pos.get(CasperService.LEAK_SERVICE + "/pending_" + DEFERRED_EPOCH),
                "with no provable finality the epoch is deferred");

        deferred.topUp(TOP_UP);
        // The sync gap closes: the ancestry now proves the finalized epoch and
        // the retry drains the pending marker at the same chain position.
        deferred.unhide(6);
        Block boundary = deferred.blockAt(DEFERRED_EPOCH + 1);
        net.bigtai.server.core.BlockWrap wrap = new net.bigtai.server.core.BlockWrap(boundary,
                deferred.evaluation(boundary), params);
        PosTransitionService.applyConfirmed(stakeService, deferredCasper, List.of(wrap),
                DEFERRED_EPOCH + 1, slots, -1L, boundary, deferred.proxy());

        assertEquals(reference.amount(), deferred.amount(),
                "a deferred epoch must equal an in-order application even across a top-up");
        assertNotNull(deferred.pos.get(CasperService.LEAK_SERVICE + "/applied_epoch_" + DEFERRED_EPOCH));
    }

    @Test
    void consecutiveDeferredEpochsDrainInAscendingOrder() throws Exception {
        ChainStore reference = new ChainStore();
        CasperService referenceCasper = newCasper(reference);
        referenceCasper.applyInactivityLeak(FIRST_LEAK_EPOCH, reference.blockAt(FIRST_LEAK_EPOCH + 1),
                reference.proxy());
        referenceCasper.applyInactivityLeak(DEFERRED_EPOCH, reference.blockAt(DEFERRED_EPOCH + 1),
                reference.proxy());

        ChainStore deferred = new ChainStore();
        deferred.hide(6);
        CasperService deferredCasper = newCasper(deferred);
        deferredCasper.applyInactivityLeak(FIRST_LEAK_EPOCH, deferred.blockAt(FIRST_LEAK_EPOCH + 1),
                deferred.proxy());
        deferredCasper.applyInactivityLeak(DEFERRED_EPOCH, deferred.blockAt(DEFERRED_EPOCH + 1),
                deferred.proxy());
        assertNotNull(deferred.pos.get(CasperService.LEAK_SERVICE + "/pending_" + FIRST_LEAK_EPOCH));
        assertNotNull(deferred.pos.get(CasperService.LEAK_SERVICE + "/pending_" + DEFERRED_EPOCH));

        deferred.unhide(6);
        deferredCasper.retryPendingInactivityLeaks(deferred.proxy());

        assertEquals(reference.amount(), deferred.amount(),
                "consecutive deferred epochs must compound in ascending order, not against the raw basis");
    }

    @Test
    void aDeferredEpochAppliedAfterASlashEqualsAnInOrderApplication() throws Exception {
        ChainStore reference = new ChainStore();
        CasperService referenceCasper = newCasper(reference);
        referenceCasper.applyInactivityLeak(DEFERRED_EPOCH, reference.blockAt(DEFERRED_EPOCH + 1),
                reference.proxy());
        reference.slash(BigInteger.valueOf(1_000));

        ChainStore deferred = new ChainStore();
        deferred.hide(6);
        CasperService deferredCasper = newCasper(deferred);
        deferredCasper.applyInactivityLeak(DEFERRED_EPOCH, deferred.blockAt(DEFERRED_EPOCH + 1),
                deferred.proxy());
        assertNotNull(deferred.pos.get(CasperService.LEAK_SERVICE + "/pending_" + DEFERRED_EPOCH));
        deferred.slash(BigInteger.valueOf(1_000));
        deferred.unhide(6);
        deferredCasper.retryPendingInactivityLeaks(deferred.proxy());

        assertEquals(reference.amount(), deferred.amount(),
                "a slash between the boundary and the retry must survive as a delta, not be overwritten");
    }

    @Test
    void pendingIsNotPrunedBeforeItIsApplied() throws Exception {
        ChainStore store = new ChainStore();
        store.hide(6);
        CasperService casper = newCasper(store);
        long epoch = DEFERRED_EPOCH;
        Block boundary = store.blockAt(epoch + 1);
        casper.applyInactivityLeak(epoch, boundary, store.proxy());
        assertNotNull(store.pos.get(CasperService.LEAK_SERVICE + "/pending_" + epoch));

        // Simulate the epoch tick's prune sweep far beyond the epoch. A pending
        // marker is the only proof that an application is still owed; it must
        // survive, or the leak is skipped forever.
        SlotService slotService = new SlotService();
        Method prune = SlotService.class.getDeclaredMethod(
                "pruneLeakKeys", BlockStoreInterface.class, long.class);
        prune.setAccessible(true);
        prune.invoke(slotService, store.proxy(), epoch + 100);

        assertNotNull(store.pos.get(CasperService.LEAK_SERVICE + "/pending_" + epoch),
                "pending must never be pruned while it is still owed");
        assertNotNull(store.pos.get(CasperService.LEAK_SERVICE + "/"
                        + CasperService.leakBasisKey(epoch, store.blockAt(epoch + 1))),
                "the deferred epoch's boundary-keyed basis must survive with its pending marker");

        store.unhide(6);
        casper.retryPendingInactivityLeaks(store.proxy());
        assertTrue(store.amount().compareTo(PRE) < 0, "the survived marker lets the retry apply");
    }

    /**
     * H2 (2026-12-09 review): a store failure part-way through the validator
     * loop must abort the leak. The old catch swallowed it and left the epoch
     * "applied" on that node while a node that failed earlier deferred.
     */
    @Test
    void aStoreFailureMidApplyAbortsTheLeak() throws Exception {
        ChainStore store = new ChainStore();
        store.failOnUpdateCall = 1;
        CasperService casper = newCasper(store);
        long epoch = DEFERRED_EPOCH;

        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> casper.applyInactivityLeak(epoch, store.blockAt(epoch + 1), store.proxy()),
                "a thrown apply failure must not be swallowed");
        assertNull(store.pos.get(CasperService.LEAK_SERVICE + "/applied_epoch_" + epoch),
                "an aborted leak must not be marked applied");
    }

    /**
     * H2: the revert half must abort too. A half-reverted leak committed on one
     * node and not another restores different balances for the same chain.
     */
    @Test
    void aStoreFailureMidRevertAbortsTheRevert() throws Exception {
        ChainStore store = new ChainStore();
        CasperService casper = newCasper(store);
        long epoch = DEFERRED_EPOCH;
        Block boundary = store.blockAt(epoch + 1);
        casper.applyInactivityLeak(epoch, boundary, store.proxy());
        assertNotNull(store.pos.get(CasperService.LEAK_SERVICE + "/applied_epoch_" + epoch),
                "precondition: the leak applied");

        store.failOnUpdateCall = store.updateCalls + 1;
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> casper.revertInactivityLeak(boundary, store.proxy()),
                "a thrown revert failure must not be swallowed");
    }

    /**
     * F2/S5 (2026-12-05 review): the LIVE unwind calls revertInactivityLeak
     * through applyUnconfirmed. A store failure there must abort the batch, not
     * be logged and skipped: a partially reverted leak committed on one node
     * leaves its stake weights different from every peer.
     */
    @Test
    void applyUnconfirmedAbortsWhenTheLeakRevertFailsPartWay() throws Exception {
        ChainStore store = new ChainStore();
        CasperService casper = newCasper(store);
        long epoch = DEFERRED_EPOCH;
        Block boundary = store.blockAt(epoch + 1);
        casper.applyInactivityLeak(epoch, boundary, store.proxy());
        assertNotNull(store.pos.get(CasperService.LEAK_SERVICE + "/applied_epoch_" + epoch),
                "precondition: the leak applied");

        // Fail the first stake update the revert performs.
        BigInteger reduced = store.amount();
        store.failOnUpdateCall = store.updateCalls + 1;
        net.bigtai.server.core.BlockWrap wrap = new net.bigtai.server.core.BlockWrap(boundary,
                store.evaluation(boundary), params);

        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> PosTransitionService.applyUnconfirmed(stakeService, casper, List.of(wrap),
                        slots, store.proxy()),
                "applyUnconfirmed must propagate the failed leak revert, not continue");

        assertEquals(reduced, store.amount(),
                "a failed revert must not leave a different (partially restored) bond on this node");
        assertNotNull(store.pos.get(CasperService.LEAK_SERVICE + "/applied_epoch_" + epoch),
                "the applied marker must survive so the retry can finish the revert");
    }

    /**
     * FIN-2 (review 2026-12-05): key `fstate_` by the beacon that evaluates the
     * epoch (boundary(e+1)), so a later pass can read the state persisted by
     * this one. The old lookback freeze key fell back to the caller's beacon,
     * so the fast path never hit and every epoch re-ran the expensive scan.
     */
    @Test
    void leakFinalityKeyIsStableAcrossEvaluationBeacons() throws Exception {
        ChainStore store = new ChainStore();
        CasperService casper = newCasper(store);
        String atBoundary12 = casper.leakFinalityKey(FIRST_LEAK_EPOCH, store.blockAt(12), store.proxy());
        String atBoundary13 = casper.leakFinalityKey(FIRST_LEAK_EPOCH, store.blockAt(13), store.proxy());
        assertEquals(atBoundary12, atBoundary13,
                "the same epoch's fstate key must not depend on which later beacon evaluates it");
    }

    /**
     * FIN-2: a stall longer than the vote lookback must still reach the leak.
     * The old slow path returned null once epoch - seed > 10, which is exactly
     * the stall the leak exists to break.
     */
    @Test
    void aStallLongerThanTheVoteLookbackStillAppliesTheLeak() throws Exception {
        ChainStore store = new ChainStore();
        for (long e = 14; e <= 31; e++) {
            Block b = store.beacon(store.blockAt(e - 1), e * slots, null);
            store.put(b);
            store.byEpoch.put(e, b);
            store.epochByHash.put(b.getHash(), e);
        }
        CasperService casper = newCasper(store);
        long epoch = 30;
        casper.applyInactivityLeak(epoch, store.blockAt(epoch + 1), store.proxy());

        assertNotNull(store.pos.get(CasperService.LEAK_SERVICE + "/applied_epoch_" + epoch),
                "a stalled epoch beyond the vote lookback must apply, not defer forever");
        assertTrue(store.amount().compareTo(PRE) < 0, "the leak must reduce the bond");
    }

    /**
     * STK-1 (2026-12-05 review): the unwind clears the stored chainlength to -1
     * before applyUnconfirmed orders the blocks. The order must still be the
     * chain order (from RewardInfo), not hash order, or an earlier leak epoch is
     * reverted before a later one.
     */
    @Test
    void unwindOrderUsesTheBeaconPositionAfterTheUnconfirmClearedIt() throws Exception {
        ChainStore store = new ChainStore();
        List<net.bigtai.server.core.BlockWrap> wraps = new ArrayList<>();
        for (long e = 1; e <= 13; e++) {
            Block b = store.blockAt(e);
            store.evaluation(b).setChainlength(-1);
            wraps.add(new net.bigtai.server.core.BlockWrap(b, store.evaluation(b), params));
        }
        java.util.Collections.shuffle(wraps, new java.util.Random(7));
        Method ordered = PosTransitionService.class.getDeclaredMethod("ordered",
                java.util.Collection.class, BlockStoreInterface.class, boolean.class);
        ordered.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<Block> out = (List<Block>) ordered.invoke(null, wraps, store.proxy(), true);
        for (int i = 0; i < out.size(); i++) {
            assertEquals(store.blockAt(13 - i).getHash(), out.get(i).getHash(),
                    "unwind must be in descending chain position");
        }
    }

    /** STK-1: a burned (not deleted) mint bond means a newer leak superseded it. */
    @Test
    void aBurnedLeakMintCountsAsSuperseded() {
        net.bigtai.core.StakeBond live = new net.bigtai.core.StakeBond(
                Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, 0, validator.getPubKey(), PRE, 0);
        assertEquals(false, CasperService.leakMintSuperseded(live), "a live mint is not superseded");
        assertTrue(CasperService.leakMintSuperseded(null), "a missing mint is superseded");
        live.setBurnedAt(5);
        assertTrue(CasperService.leakMintSuperseded(live),
                "a burned mint row must count as superseded since burns no longer delete the row");
    }

    /**
     * STK-4 (2026-12-05 review): a pending row whose boundary was unwound must be
     * dropped, not applied to the live chain from the dead branch.
     */
    @Test
    void aPendingLeakOnAnUnwoundBoundaryIsDropped() throws Exception {
        ChainStore store = new ChainStore();
        CasperService casper = newCasper(store);
        long epoch = DEFERRED_EPOCH;
        Block boundary = store.blockAt(epoch + 1);
        store.pos.put(CasperService.LEAK_SERVICE + "/pending_" + epoch, boundary.getHash().getBytes());
        store.evaluations.put(boundary.getHash(), net.bigtai.core.BlockEvaluation.build(
                boundary.getHash(), 0, 0, 0, 0, 0, false));

        Method drain = PosTransitionService.class.getDeclaredMethod("drainPendingLeaks",
                CasperService.class, BlockStoreInterface.class, long.class, Set.class, List.class);
        drain.setAccessible(true);
        List<Object> ops = new ArrayList<>();
        drain.invoke(null, casper, store.proxy(), slots, new HashSet<Long>(), ops);

        assertTrue(ops.isEmpty(), "an unwound boundary must not schedule its leak");
        assertNull(store.pos.get(CasperService.LEAK_SERVICE + "/pending_" + epoch),
                "the stale pending row must be dropped so it cannot block later epochs");
    }

    private CasperService newCasper(ChainStore store) throws Exception {
        CasperService casper = new CasperService();
        set(casper, "networkParameters", params);
        // No persisted ckpt rows and an empty in-memory map: a fresh/replaying
        // store. The leak seed is a fact of the chain's own ancestry.
        return casper;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private final class ChainStore implements java.lang.reflect.InvocationHandler {
        final List<StakeRecord> deposits = new ArrayList<>();
        final Map<String, byte[]> pos = new HashMap<>();
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Map<Long, Block> byEpoch = new HashMap<>();
        final Map<Sha256Hash, Long> epochByHash = new HashMap<>();
        final Set<Long> hidden = new HashSet<>();
        final Map<Sha256Hash, net.bigtai.core.BlockEvaluation> evaluations = new HashMap<>();
        final Map<Long, Sha256Hash> rewardConfirmedAtHeight = new HashMap<>();
        final Map<Sha256Hash, Long> rewardChainlength = new HashMap<>();
        final Block genesis;

        ChainStore() {
            try {
                genesis = UtilGeneseBlock.createGenesis(params);
                StakeRecord deposit = new StakeRecord(validator.getPubKey(), PRE, null);
                deposit.setActivatedEpoch(0);
                deposits.add(deposit);
                put(genesis);
                Block prev = genesis;
                for (long e = 1; e <= 13; e++) {
                    List<AttestationData> votes = new ArrayList<>();
                    // Block 6 carries the votes that finalize epochs 1..4, so
                    // the ancestry (not a persisted ckpt row) proves finality.
                    if (e == 6) {
                        for (long target = 1; target <= 5; target++) {
                            votes.add(vote(target, byEpoch.get(target), target == 1 ? genesis : byEpoch.get(target - 1)));
                        }
                    }
                    Block b = beacon(prev, e * slots, votes);
                    put(b);
                    byEpoch.put(e, b);
                    epochByHash.put(b.getHash(), e);
                    prev = b;
                }
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        /** Simulates a node that has not synced this block yet. */
        void hide(long epoch) {
            hidden.add(epoch);
        }

        void unhide(long epoch) {
            hidden.remove(epoch);
        }

        Block blockAt(long epoch) {
            return epoch == 0 ? genesis : byEpoch.get(epoch);
        }

        Block beacon(Block prev, long chainlength, List<AttestationData> votes) throws Exception {
            Block b = Block.createBlock(params, prev, prev);
            b.setBlockType(BlockType.BLOCKTYPE_BEACON);
            Transaction rtx = new Transaction(params);
            RewardInfo ri = new RewardInfo();
            ri.setChainlength(chainlength);
            ri.setPrevRewardHash(prev.getHash());
            ri.setBlocks(new HashSet<>());
            rtx.setData(ri.toByteArray());
            b.addTransaction(rtx);
            if (votes != null && !votes.isEmpty()) {
                for (AttestationData a : votes) {
                    net.bigtai.core.ValidatorPubkeyIndex.register(a.getValidatorPubkey());
                }
                SlotData sd = new SlotData(chainlength, chainlength / slots, 0, prev.getHash());
                sd.setAttestations(votes);
                sd.setAttestationRoot(CasperService.computeAttestationRoot(votes));
                b.addTransaction(SlotDataCodec.toTransaction(params, sd));
            }
            net.bigtai.core.BlockEvaluation evaluation = net.bigtai.core.BlockEvaluation.build(
                    b.getHash(), 0, 0, 0, 0, 0, true);
            evaluation.setChainlength(chainlength);
            evaluations.put(b.getHash(), evaluation);
            return b;
        }

        AttestationData vote(long targetEpoch, Block target, Block source) {
            AttestationData a = new AttestationData();
            a.setSlot(targetEpoch * slots);
            a.setEpoch(targetEpoch);
            a.setSourceEpoch(targetEpoch - 1);
            a.setTargetEpoch(targetEpoch);
            a.setBeaconBlockHash(target.getHash());
            a.setSourceCheckpoint(source.getHash());
            a.setTargetCheckpoint(target.getHash());
            a.setValidatorPubkey(validator.getPubKey());
            // Consensus counts only authentic votes: at the validator's assigned slot.
            a.setSlot(net.bigtai.core.AttestationData.assignedSlot(a.getValidatorPubkey(),
                    a.getSlot() / params.getSlotsPerEpoch(), params.getSlotsPerEpoch()));
            net.bigtai.server.service.CasperService.useAttestationPolicy(params);
            a.setSignature(validator.sign(a.signingHash(params)).serialize());
            return a;
        }

        void put(Block block) {
            blocks.put(block.getHash(), block);
            evaluations.computeIfAbsent(block.getHash(), h -> net.bigtai.core.BlockEvaluation.build(
                    h, 0, 0, 0, 0, 0, true));
            long cl = -1L;
            if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                cl = 0L;
            } else if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON
                    && block.getTransactions() != null && !block.getTransactions().isEmpty()) {
                try {
                    RewardInfo ri = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
                    if (ri != null) {
                        cl = ri.getChainlength();
                    }
                } catch (Exception ignored) {
                    // non-reward fixture block
                }
            }
            if (cl >= 0) {
                rewardChainlength.put(block.getHash(), cl);
                rewardConfirmedAtHeight.put(cl, block.getHash());
            }
        }

        net.bigtai.core.BlockEvaluation evaluation(Block block) {
            return evaluations.get(block.getHash());
        }

        int updateCalls = 0;
        int failOnUpdateCall = -1;

        void addDeposit(byte[] pubkey, BigInteger amount) {
            StakeRecord d = new StakeRecord(pubkey, amount, null);
            d.setActivatedEpoch(0);
            deposits.add(d);
        }

        void topUp(BigInteger amount) {
            deposits.get(0).setAmount(deposits.get(0).getAmount().add(amount));
        }

        void slash(BigInteger amount) {
            deposits.get(0).setAmount(deposits.get(0).getAmount().subtract(amount));
        }

        BigInteger amount() {
            return deposits.get(0).getAmount();
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments)
                throws Throwable {
            switch (method.getName()) {
                case "getStakeBonds":
                    // H3 fixture: these rows carry no bonded output, so the
                    // value-real leg is a no-op and the weight-only path applies.
                    return new java.util.ArrayList<net.bigtai.core.StakeBond>();
                case "getActiveStakeDeposits":
                case "getActiveStakeDepositsOnAncestry":
                    return new ArrayList<>(deposits);
                case "getStakeDeposit":
                    for (StakeRecord d : deposits) {
                        if (java.util.Arrays.equals(d.getPubkey(), (byte[]) arguments[0])) {
                            return d;
                        }
                    }
                    return null;
                case "updateStakeDepositAmount":
                    updateCalls++;
                    if (updateCalls == failOnUpdateCall) {
                        throw new net.bigtai.exception.BlockStoreException("injected leak store failure");
                    }
                    for (StakeRecord d : deposits) {
                        if (java.util.Arrays.equals(d.getPubkey(), (byte[]) arguments[0])) {
                            d.setAmount(BigInteger.valueOf((Long) arguments[1]));
                            return null;
                        }
                    }
                    return null;
                case "getPosState":
                    return pos.get(arguments[0] + "/" + arguments[1]);
                case "savePosState":
                    pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    return null;
                case "deletePosState":
                    pos.remove(arguments[0] + "/" + arguments[1]);
                    return null;
                case "getPosStateKeysByServicePrefix": {
                    String prefix = arguments[0] + "/" + arguments[1];
                    java.util.Set<String> out = new java.util.HashSet<>();
                    for (String key : pos.keySet()) {
                        if (key.startsWith(prefix)) {
                            out.add(key.substring((arguments[0] + "/").length()));
                        }
                    }
                    return out;
                }
                case "getPosStateByServicePrefix": {
                    String prefix = arguments[0] + "/" + arguments[1];
                    Map<String, byte[]> out = new HashMap<>();
                    for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                        if (e.getKey().startsWith(prefix)) {
                            out.put(e.getKey().substring((arguments[0] + "/").length()), e.getValue());
                        }
                    }
                    return out;
                }
                case "getPosStateByService": {
                    String prefix = arguments[0] + "/";
                    Map<String, byte[]> out = new HashMap<>();
                    for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                        if (e.getKey().startsWith(prefix)) {
                            out.put(e.getKey().substring(prefix.length()), e.getValue());
                        }
                    }
                    return out;
                }
                case "getBlockEvaluationsByhashs":
                    return evaluations.get(arguments[0]);
                case "get": {
                    Block b = blocks.get(arguments[0]);
                    if (b == null) {
                        return null;
                    }
                    Long epoch = epochByHash.get(b.getHash());
                    return epoch != null && hidden.contains(epoch) ? null : b;
                }
                case "getRewardConfirmed": {
                    Block b = blocks.get(arguments[0]);
                    Long cl = b == null ? null : rewardChainlength.get(b.getHash());
                    return cl != null && b.getHash().equals(rewardConfirmedAtHeight.get(cl));
                }
                case "getRewardConfirmedAtHeight": {
                    long cl = ((Number) arguments[0]).longValue();
                    Sha256Hash h = rewardConfirmedAtHeight.get(cl);
                    net.bigtai.core.BlockEvaluation ev = h == null ? null : evaluations.get(h);
                    if (h == null || ev == null || !ev.isConfirmed()) {
                        return null;
                    }
                    return new net.bigtai.core.TXReward(h, true, false, Sha256Hash.ZERO_HASH,
                            Sha256Hash.ZERO_HASH, cl);
                }
                case "getRewardChainLength": {
                    Long cl = rewardChainlength.get(arguments[0]);
                    return cl == null ? -1L : cl;
                }
                case "getConfirmingBeacon":
                    return null;
                case "getMaxConfirmedReward":
                    return null;
                case "toString":
                    return "ChainStore";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == arguments[0];
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        }
    }
}
