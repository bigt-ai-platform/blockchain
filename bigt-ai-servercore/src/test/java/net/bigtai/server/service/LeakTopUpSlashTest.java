package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * K7 (2026-11-29 review): the old leak revert restored an ABSOLUTE pre-value, so
 * a top-up (or a slash) that landed between apply and revert was erased. The
 * revert must add back the exact leak delta. This fixture applies a leak, then a
 * top-up, then a slash, then reverts: the result must be
 * {@code pre + topUp - slash}.
 */
class LeakTopUpSlashTest {

    private NetworkParameters params;
    private CasperService casper;
    private FakeStore store;
    private final byte[] pubkey = new byte[] { 7, 7, 7 };
    private final BigInteger pre = BigInteger.valueOf(1_000_000);
    private Block boundary;

    @BeforeEach
    void setUp() throws Exception {
        params = TestParams.get();
        casper = new CasperService();
        set(casper, "networkParameters", params);
        @SuppressWarnings("unchecked")
        Map<Long, CasperService.Checkpoint> checkpoints =
                (Map<Long, CasperService.Checkpoint>) field(casper, "checkpoints");
        CasperService.Checkpoint fin = new CasperService.Checkpoint(Sha256Hash.ZERO_HASH, 0);
        fin.finalized = true;
        checkpoints.put(0L, fin);
        store = new FakeStore();
        store.deposits.add(new StakeRecord(pubkey, pre, null));
        store.put(UtilGeneseBlock.createGenesis(params));
        boundary = boundaryBeacon(10);
    }

    /**
     * A beacon that actually crosses the epoch boundary: finality for {@code
     * epoch} is derived from this beacon's reward ancestry, so it must carry a
     * chainlength above {@code epoch * slotsPerEpoch}.
     */
    private Block boundaryBeacon(long epoch) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(params);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength((epoch + 1) * params.getSlotsPerEpoch());
        ri.setPrevRewardHash(genesis.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        store.put(b);
        return b;
    }

    @AfterEach
    void tearDown() {
    }

    @Test
    void revertPreservesATopUpAndALaterSlash() throws Exception {
        long epoch = 10;
        casper.applyInactivityLeak(epoch, boundary, store.proxy());
        BigInteger afterLeak = store.byPubkey().getAmount();
        assertTrue(afterLeak.compareTo(pre) < 0, "the leak must reduce the weight");

        // A top-up lands before the reorg...
        BigInteger topUp = BigInteger.valueOf(5_000);
        store.update(afterLeak.add(topUp));
        // ...and a later slash reduces the (already leaked) weight.
        BigInteger slash = BigInteger.valueOf(1_000);
        store.update(store.byPubkey().getAmount().subtract(slash));

        casper.revertInactivityLeak(boundary, store.proxy());
        assertEquals(pre.add(topUp).subtract(slash), store.byPubkey().getAmount(),
                "revert adds the exact leak delta back; it never overwrites the aggregate");
        assertNull(store.pos.get(CasperService.LEAK_SERVICE
                + "/delta_" + epoch + "_" + net.bigtai.core.Utils.HEX.encode(pubkey)));
        assertNull(store.pos.get(CasperService.LEAK_SERVICE + "/applied_epoch_" + epoch));
    }

    @Test
    void aClampedLeakRevertsOnlyTheAmountActuallyDeducted() throws Exception {
        long epoch = 10;
        Block boundary = boundaryBeacon(epoch);
        Block canonical = casper.canonicalLeakBoundary(epoch, boundary, store.proxy());
        assertNotNull(canonical);
        String hex = net.bigtai.core.Utils.HEX.encode(pubkey);
        // A basis captured at deferral time (before an intervening slash), as if
        // this epoch had been deferred and retried later.
        store.pos.put(CasperService.LEAK_SERVICE + "/" + CasperService.leakBasisKey(epoch, canonical),
                (hex + "=" + pre + ";").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        BigInteger preLeak = BigInteger.valueOf(100_000);
        store.update(preLeak);

        casper.applyInactivityLeak(epoch, boundary, store.proxy());
        assertEquals(BigInteger.ZERO, store.byPubkey().getAmount(),
                "the leak clamps the row at zero because the basis is far above it");
        String deltaKey = CasperService.LEAK_SERVICE + "/delta_" + epoch + "_" + hex;
        assertEquals("v2:" + pre + ":0:" + preLeak,
                new String(store.pos.get(deltaKey), java.nio.charset.StandardCharsets.UTF_8),
                "the recorded reduction is what was actually deducted, not the nominal delta");

        BigInteger topUp = BigInteger.valueOf(5_000);
        store.update(topUp);
        casper.revertInactivityLeak(boundary, store.proxy());
        assertEquals(preLeak.add(topUp), store.byPubkey().getAmount(),
                "revert restores exactly the pre-leak row plus the later top-up, not the nominal delta");
    }

    @Test
    void aClampedLeakRetriesAfterACrashWithoutOverRestoring() throws Exception {
        long epoch = 10;
        Block boundary = boundaryBeacon(epoch);
        Block canonical = casper.canonicalLeakBoundary(epoch, boundary, store.proxy());
        assertNotNull(canonical);
        String hex = net.bigtai.core.Utils.HEX.encode(pubkey);
        store.pos.put(CasperService.LEAK_SERVICE + "/" + CasperService.leakBasisKey(epoch, canonical),
                (hex + "=" + pre + ";").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        BigInteger preLeak = BigInteger.valueOf(100_000);
        store.update(preLeak);
        String deltaKey = CasperService.LEAK_SERVICE + "/delta_" + epoch + "_" + hex;

        store.failNextUpdate = true;
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> casper.applyInactivityLeak(epoch, boundary, store.proxy()),
                "H2: a mid-apply store failure aborts the batch");
        assertEquals(preLeak, store.byPubkey().getAmount(),
                "the failed update leaves the clamped intent without applying it");
        assertEquals("v2:" + pre + ":0:" + preLeak,
                new String(store.pos.get(deltaKey), java.nio.charset.StandardCharsets.UTF_8));

        casper.applyInactivityLeak(epoch, boundary, store.proxy());
        assertEquals(BigInteger.ZERO, store.byPubkey().getAmount(),
                "the retry recognizes the pre-update amount as reduced + applied and clamps to zero");
        casper.revertInactivityLeak(boundary, store.proxy());
        assertEquals(preLeak, store.byPubkey().getAmount(),
                "revert returns exactly the row the clamped leak started from");
    }

    @Test
    void revertDeletesTheDeferredAnchorsBasisBeforeDroppingItsMarker() throws Exception {
        long epoch = 10;
        Block deferred = Block.createBlock(params, boundary, boundary);
        deferred.setBlockType(BlockType.BLOCKTYPE_BEACON);
        store.put(deferred);
        casper.applyInactivityLeak(epoch, deferred, store.proxy());
        byte[] pendingHash = store.pos.get(CasperService.LEAK_SERVICE + "/pending_" + epoch);
        assertNotNull(pendingHash, "the anchor that could not derive finality is deferred");
        Block pendingAnchor = store.blocks.get(Sha256Hash.wrap(pendingHash));
        assertNotNull(pendingAnchor);
        String pendingBasis = CasperService.LEAK_SERVICE + "/"
                + CasperService.leakBasisKey(epoch, pendingAnchor);
        assertNotNull(store.pos.get(pendingBasis));

        // A sibling beacon of the same epoch owns the revert, while the deferred
        // anchor is still recorded under a different hash. The canonical epoch
        // boundary row must name this sibling, not another confirmed beacon.
        Block sibling = Block.createBlock(params, boundary, boundary);
        store.put(sibling);
        store.setConfirmed(boundary, false);
        store.pos.put(CasperService.LEAK_SERVICE + "/owner_" + sibling.getHashAsString(),
                String.valueOf(epoch).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        store.pos.remove(CasperService.LEAK_SERVICE + "/owner_" + pendingAnchor.getHashAsString());

        casper.revertInactivityLeak(sibling, store.proxy());
        assertNull(store.pos.get(pendingBasis),
                "the pending anchor's basis must be captured before pending_ is deleted");
        assertNull(store.pos.get(CasperService.LEAK_SERVICE + "/pending_" + epoch));
    }

    @Test
    void applyingTheSameEpochTwiceIsIdempotent() throws Exception {
        long epoch = 10;
        casper.applyInactivityLeak(epoch, boundary, store.proxy());
        BigInteger once = store.byPubkey().getAmount();
        casper.applyInactivityLeak(epoch, boundary, store.proxy());
        assertEquals(once, store.byPubkey().getAmount(),
                "a second confirmation batch in the same epoch must not leak twice");
    }

    @Test
    void unknownFinalityIsDeferredInsteadOfFreezingAWrongDelay() throws Exception {
        long epoch = 10;
        // A beacon that does NOT cross the epoch boundary: its ancestry cannot
        // anchor finality for `epoch`. The old code would read the node-local
        // checkpoint map (here genesis) and leak with delay=10, then write
        // applied_epoch_ so the mistake could never be corrected.
        Block unanchored = Block.createBlock(params, boundary, boundary);
        unanchored.setBlockType(BlockType.BLOCKTYPE_BEACON);
        store.put(unanchored);

        casper.applyInactivityLeak(epoch, unanchored, store.proxy());

        assertEquals(pre, store.byPubkey().getAmount(),
                "finality is not a chain fact at this beacon: the leak must not run");
        assertNull(store.pos.get(CasperService.LEAK_SERVICE + "/applied_epoch_" + epoch),
                "a deferred epoch must not be marked applied");
        assertNotNull(store.pos.get(CasperService.LEAK_SERVICE + "/pending_" + epoch),
                "the epoch is recorded for a later retry");

        // The real boundary makes the same epoch derivable, and the retry applies
        // it exactly once.
        casper.applyInactivityLeak(epoch, boundary, store.proxy());
        assertTrue(store.byPubkey().getAmount().compareTo(pre) < 0);
        assertNotNull(store.pos.get(CasperService.LEAK_SERVICE + "/applied_epoch_" + epoch));
        assertNull(store.pos.get(CasperService.LEAK_SERVICE + "/pending_" + epoch));
    }

    @Test
    void aConfirmedSiblingKeepsTheLeakAndTheLastUnconfirmedSiblingRevertsIt() throws Exception {
        long epoch = 10;
        Block sibling = Block.createBlock(params, boundary, boundary);
        store.put(boundary);
        store.put(sibling);
        store.setChainlength(boundary, boundary.getTransactions().isEmpty() ? 0L
                : new RewardInfo().parseChecked(boundary.getTransactions().get(0).getData()).getChainlength());
        store.setChainlength(sibling, (epoch + 1L) * params.getSlotsPerEpoch());

        casper.applyInactivityLeak(epoch, boundary, store.proxy());
        BigInteger leaked = store.byPubkey().getAmount();
        assertTrue(leaked.compareTo(pre) < 0);
        // A second beacon of the SAME chain epoch confirms (different batch).
        casper.applyInactivityLeak(epoch, sibling, store.proxy());
        assertEquals(leaked, store.byPubkey().getAmount(), "the sibling must not leak again");

        // The owner is unconfirmed, but the sibling still confirms the epoch.
        store.setConfirmed(boundary, false);
        store.setConfirmed(sibling, true);
        casper.revertInactivityLeak(boundary, store.proxy());
        assertEquals(leaked, store.byPubkey().getAmount(),
                "a confirmed sibling still needs the leak applied");
        assertNotNull(store.pos.get(CasperService.LEAK_SERVICE + "/applied_epoch_" + epoch));

        // Now the last confirmed beacon of the epoch is unconfirmed: revert.
        store.setConfirmed(sibling, false);
        casper.revertInactivityLeak(sibling, store.proxy());
        assertEquals(pre, store.byPubkey().getAmount());
        assertNull(store.pos.get(CasperService.LEAK_SERVICE + "/applied_epoch_" + epoch));
    }

    @Test
    void aCrashBetweenIntentAndUpdateIsRetriedWithoutDoubleReducing() throws Exception {
        long epoch = 10;
        store.failNextUpdate = true;
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> casper.applyInactivityLeak(epoch, boundary, store.proxy()),
                "H2: a mid-apply store failure aborts the batch");
        assertEquals(pre, store.byPubkey().getAmount(),
                "the failed update leaves the recorded intent but no reduction");

        // Retry: the intent exists and the amount is still the pre-value, so the
        // reduction is applied exactly once.
        casper.applyInactivityLeak(epoch, boundary, store.proxy());
        BigInteger once = store.byPubkey().getAmount();
        assertTrue(once.compareTo(pre) < 0, "the retry applies the leak");
        casper.applyInactivityLeak(epoch, boundary, store.proxy());
        assertEquals(once, store.byPubkey().getAmount(), "a further retry is a no-op");

        casper.revertInactivityLeak(boundary, store.proxy());
        assertEquals(pre, store.byPubkey().getAmount());
    }

    @Test
    void theLiveConfirmPathAppliesAndRevertsTheLeak() throws Exception {
        long slotsPerEpoch = params.getSlotsPerEpoch();
        long epoch = 10;
        Block beacon = boundaryBeacon(epoch);
        // PosTransitionService derives the leak epoch as chainlength/spe - 1.
        store.setChainlength(beacon, (epoch + 1) * slotsPerEpoch);
        net.bigtai.server.core.BlockWrap wrap = new net.bigtai.server.core.BlockWrap(beacon,
                store.evaluation(beacon), params);

        StakeService stake = new StakeService();
        set(stake, "networkParameters", params);
        PosTransitionService.applyConfirmed(stake, casper, List.of(wrap), epoch + 1, slotsPerEpoch, -1L,
                beacon, store.proxy());
        assertTrue(store.byPubkey().getAmount().compareTo(pre) < 0,
                "applyConfirmed must drive the leak through the live path");

        PosTransitionService.applyUnconfirmed(stake, casper, List.of(wrap), slotsPerEpoch, store.proxy());
        assertEquals(pre, store.byPubkey().getAmount(),
                "applyUnconfirmed must revert the leak through the live path");
    }

    @Test
    void aLaterTargetConflictDoesNotTakeTheFirstValidVoteOffline() {
        long epoch = 10;
        String hex = net.bigtai.core.Utils.HEX.encode(pubkey);

        AttestationData first = new AttestationData();
        first.setValidatorPubkey(pubkey);
        first.setSourceEpoch(0);
        first.setTargetEpoch(epoch);
        first.setSourceCheckpoint(Sha256Hash.of("source".getBytes()));
        first.setTargetCheckpoint(Sha256Hash.of("target-a".getBytes()));
        AttestationData second = new AttestationData();
        second.setValidatorPubkey(pubkey);
        second.setSourceEpoch(0);
        second.setTargetEpoch(epoch);
        second.setSourceCheckpoint(Sha256Hash.of("source".getBytes()));
        second.setTargetCheckpoint(Sha256Hash.of("target-b".getBytes()));

        CasperService.IncludedVotes included = new CasperService.IncludedVotes();
        included.record(first, 1L);
        included.record(second, 1L);

        // The first valid vote keeps the validator online for the leak; a
        // later conflicting target is slash evidence, not retroactive removal.
        assertTrue(CasperService.votersForEpoch(epoch, included).contains(hex),
                "the first valid vote remains online participation");
        Set<String> excluded = CasperService.chainEquivocators(included).get(epoch);
        assertNotNull(excluded, "two distinct targets for one epoch remain slash evidence");
        assertTrue(excluded.contains(hex));
        assertFalse(CasperService.votersForEpoch(epoch, included, Set.of(hex)).contains(hex),
                "an explicit caller exclusion is still honored");
    }

    /**
     * FIN-N7 (2026-12-12 review): the revert must resolve the canonical boundary
     * before deleting its intent. If it deleted {@code owner_} / {@code
     * applied_epoch_} first and then deferred, a retry would return early and
     * leave the stale basis rows behind.
     */
    @Test
    void aDeferredCanonicalBoundaryLeavesTheRevertIntentIntact() throws Exception {
        long epoch = 10;
        Block later = Block.createBlock(params, boundary, boundary);
        later.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(params);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength((epoch + 1) * params.getSlotsPerEpoch() + 1L);
        ri.setPrevRewardHash(boundary.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        rtx.setData(ri.toByteArray());
        later.addTransaction(rtx);
        store.put(later);

        String ownerKey = CasperService.LEAK_SERVICE + "/owner_" + later.getHashAsString();
        String appliedKey = CasperService.LEAK_SERVICE + "/applied_epoch_" + epoch;
        store.setConfirmed(boundary, false);
        store.pos.put(ownerKey, String.valueOf(epoch)
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        store.pos.put(appliedKey, "x".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        // The walk reaches the canonical crossing block (the boundary) but its
        // bytes are not readable, so the revert must defer.
        BlockStoreInterface hiding = storeMissingAt(store.proxy(), boundary.getHash());
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> casper.revertInactivityLeak(later, hiding),
                "an unreadable canonical boundary must defer the revert");

        assertNotNull(store.pos.get(ownerKey),
                "the revert intent must survive a deferred canonical read");
        assertNotNull(store.pos.get(appliedKey),
                "the applied marker must survive a deferred canonical read");
    }

    private static BlockStoreInterface storeMissingAt(BlockStoreInterface delegate, Sha256Hash missingHash) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                LeakTopUpSlashTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if (method.getName().equals("get") && args != null && args.length == 1
                            && missingHash.equals(args[0])) {
                        return null;
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private final class FakeStore implements java.lang.reflect.InvocationHandler {
        final List<StakeRecord> deposits = new ArrayList<>();
        final Map<String, byte[]> pos = new HashMap<>();
        final Map<Sha256Hash, net.bigtai.core.BlockEvaluation> evaluations = new HashMap<>();
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        boolean failNextUpdate;

        StakeRecord byPubkey() {
            return deposits.get(0);
        }

        void update(BigInteger amount) {
            byPubkey().setAmount(amount);
        }

        void put(Block block) {
            blocks.put(block.getHash(), block);
            evaluations.computeIfAbsent(block.getHash(), h -> net.bigtai.core.BlockEvaluation.build(h, 0, 0, 0, 0, 0,
                    true));
        }

        void setConfirmed(Block block, boolean confirmed) {
            evaluation(block).setConfirmed(confirmed);
        }

        void setChainlength(Block block, long chainlength) {
            evaluation(block).setChainlength(chainlength);
        }

        net.bigtai.core.BlockEvaluation evaluation(Block block) {
            return evaluations.computeIfAbsent(block.getHash(), h -> net.bigtai.core.BlockEvaluation.build(h, 0, 0, 0,
                    0, 0, true));
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) {
            switch (method.getName()) {
                case "getStakeBonds":
                    // H3 fixture: these rows carry no bonded output, so the
                    // value-real leg is a no-op and the weight-only path applies.
                    return new java.util.ArrayList<net.bigtai.core.StakeBond>();
                case "getActiveStakeDeposits":
                case "getActiveStakeDepositsOnAncestry":
                    // One chain in this fixture: the ancestry set is the set.
                    return new ArrayList<>(deposits);
                case "getStakeDeposit":
                    return java.util.Arrays.equals((byte[]) arguments[0], pubkey) ? byPubkey() : null;
                case "updateStakeDepositAmount":
                    if (failNextUpdate) {
                        failNextUpdate = false;
                        throw new IllegalStateException("injected update failure");
                    }
                    byPubkey().setAmount(BigInteger.valueOf((Long) arguments[1]));
                    return null;
                case "getPosState":
                    return pos.get(arguments[0] + "/" + arguments[1]);
                case "savePosState":
                    pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    return null;
                case "deletePosState":
                    pos.remove(arguments[0] + "/" + arguments[1]);
                    return null;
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
                case "getBlockEvaluationsByhashs":
                    return evaluations.get(arguments[0]);
                case "get":
                    return blocks.get(arguments[0]);
                case "getMaxConfirmedReward":
                    return null;
                case "getParams":
                    return params;
                case "getRewardConfirmed":
                    // This fixture has no txreward rows; descent is parsed from
                    // the beacon headers, which is the same chain fact.
                    return false;
                case "getRewardChainLength": {
                    Object target = arguments[0];
                    if (target instanceof Block) {
                        return rewardChainlength((Block) target);
                    }
                    return target instanceof Sha256Hash
                            ? rewardChainlength(blocks.get(target)) : -1L;
                }
                case "getRewardConfirmedAtHeight": {
                    long requested = (Long) arguments[0];
                    for (Map.Entry<Sha256Hash, net.bigtai.core.BlockEvaluation> e
                            : evaluations.entrySet()) {
                        if (e.getValue() == null || !e.getValue().isConfirmed()) {
                            continue;
                        }
                        Block b = blocks.get(e.getKey());
                        if (b != null && rewardChainlength(b) == requested) {
                            return new net.bigtai.core.TXReward(e.getKey(), true, false,
                                    Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, requested);
                        }
                    }
                    return null;
                }
                case "toString":
                    return "FakeStore";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == arguments[0];
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        }

        private long rewardChainlength(Block block) {
            if (block == null) {
                return -1L;
            }
            if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return 0L;
            }
            if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON
                    && block.getTransactions() != null && !block.getTransactions().isEmpty()) {
                try {
                    RewardInfo ri = new RewardInfo().parseChecked(
                            block.getTransactions().get(0).getData());
                    if (ri != null) {
                        return ri.getChainlength();
                    }
                } catch (Exception malformed) {
                    // fall through to the evaluation row
                }
            }
            return evaluation(block).getChainlength();
        }
    }
}
