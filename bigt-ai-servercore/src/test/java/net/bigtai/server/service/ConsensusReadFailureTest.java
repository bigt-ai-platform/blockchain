package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-12 review: three finality/fork-choice helpers converted a STORE READ
 * FAILURE into a real verdict ("does not descend", "no boundary", "no chain
 * position"). A node with a transient DB error then refused a branch or skipped
 * an epoch's leak that its peers accepted.
 */
class ConsensusReadFailureTest {

    private final NetworkParameters params = TestParams.get();

    @Test
    void descendsFromDefersWhenAnAncestryBlockIsUnreadable() {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Sha256Hash start = Sha256Hash.of("start".getBytes());
        Sha256Hash ancestor = Sha256Hash.of("ancestor".getBytes());
        Sha256Hash missing = Sha256Hash.of("missing-parent".getBytes());

        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(ancestor, beacon(genesis, genesis.getHash(), 0));
        blocks.put(start, beacon(genesis, missing, 10));
        Store store = new Store(blocks);
        store.failOn.add(missing);
        store.confirmed.add(start);

        assertThrows(TransientCheckException.class,
                () -> CasperService.descendsFrom(start, ancestor, store.proxy()),
                "an unreadable ancestry step is a deferral, not 'does not descend'");
    }

    @Test
    void epochBoundaryDefersWhenTheWalkHitsAMissingBlock() {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Sha256Hash tip = Sha256Hash.of("tip".getBytes());
        Sha256Hash missing = Sha256Hash.of("pruned-parent".getBytes());

        CasperService casper = new CasperService();
        set(casper, "networkParameters", params);

        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(tip, beacon(genesis, missing, 640));
        Store store = new Store(blocks);
        store.tip = new TXReward(tip, true, false, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, 640L);

        // Epoch 1 boundary is 32: the walk leaves the tip and hits `missing`,
        // which is not stored. The old code returned `missing` as the boundary.
        assertThrows(TransientCheckException.class,
                () -> casper.epochBoundaryHash(1L, store.proxy()),
                "a missing block is missing chain state, not the genesis floor");
    }

    @Test
    void posTransitionChainPositionDefersOnAStoreFailure() throws Exception {
        Block block = UtilGeneseBlock.createGenesis(params);
        Store store = new Store(new HashMap<>());
        store.failEvaluation = true;

        Method m = PosTransitionService.class.getDeclaredMethod("chainlengthOf", Block.class,
                BlockStoreInterface.class);
        m.setAccessible(true);
        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> m.invoke(null, block, store.proxy()));
        assertTrue(thrown.getCause() instanceof TransientCheckException,
                "a position read failure must defer, not become -1 / the block's own position");
    }

    @Test
    void onBoundaryAncestryDefersWhenTheWalkHitsAnUnreadableBlock() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Sha256Hash ancestor = Sha256Hash.of("boundary-basis-ancestor".getBytes());
        Sha256Hash missing = Sha256Hash.of("boundary-basis-missing".getBytes());

        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(ancestor, beacon(genesis, genesis.getHash(), 0));
        Block boundary = beacon(genesis, missing, 10);
        blocks.put(boundary.getHash(), boundary);
        Store store = new Store(blocks);

        CasperService casper = new CasperService();
        Method m = CasperService.class.getDeclaredMethod("onBoundaryAncestry", Block.class,
                Sha256Hash.class, BlockStoreInterface.class);
        m.setAccessible(true);
        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> m.invoke(casper, boundary, ancestor, store.proxy()));
        assertTrue(thrown.getCause() instanceof TransientCheckException,
                "recomputing the leak basis after a read failure changes the leaked amount here only");
    }

    @Test
    void canSwitchJustificationDefersWhenTheWalkHitsAnUnreadableBlock() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Sha256Hash sourceHash = Sha256Hash.of("justify-source".getBytes());
        Sha256Hash missing = Sha256Hash.of("justify-missing".getBytes());

        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(sourceHash, beacon(genesis, genesis.getHash(), 0));
        Block targetBlock = beacon(genesis, missing, 10);
        blocks.put(targetBlock.getHash(), targetBlock);
        Store store = new Store(blocks);

        CasperService casper = new CasperService();
        CasperService.Checkpoint target = new CasperService.Checkpoint(targetBlock.getHash(), 5L);
        CasperService.Checkpoint source = new CasperService.Checkpoint(sourceHash, 5L);
        Method m = CasperService.class.getDeclaredMethod("canSwitchJustification",
                CasperService.Checkpoint.class, CasperService.Checkpoint.class,
                BlockStoreInterface.class);
        m.setAccessible(true);
        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> m.invoke(casper, target, source, store.proxy()));
        assertTrue(thrown.getCause() instanceof TransientCheckException,
                "a read failure must retry the justification switch, not refuse it");
    }

    @Test
    void leakedTotalStakeDefersOnAStoreFailure() throws Exception {
        Store store = new Store(new HashMap<>());
        store.failActiveSet = true;

        Method m = CasperService.class.getDeclaredMethod("leakedTotalStake",
                BlockStoreInterface.class, long.class, Sha256Hash.class);
        m.setAccessible(true);
        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> m.invoke(new CasperService(), store.proxy(), 5L,
                        Sha256Hash.of("checkpoint".getBytes())));
        assertTrue(thrown.getCause() instanceof TransientCheckException,
                "an unreadable stake set is not 'total stake is zero'");
    }

    @Test
    void aLeakBasisThatCannotBePersistedDefersTheApply() throws Exception {
        Block boundary = UtilGeneseBlock.createGenesis(params);
        Store store = new Store(new HashMap<>());
        store.failBasisSave = true;

        Method m = CasperService.class.getDeclaredMethod("persistLeakBasis", long.class, Block.class,
                Map.class, BlockStoreInterface.class);
        m.setAccessible(true);
        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> m.invoke(new CasperService(), 5L, boundary,
                        new HashMap<>(Map.of("aa", java.math.BigInteger.TEN)), store.proxy()));
        assertTrue(thrown.getCause() instanceof TransientCheckException,
                "applying a leak without its basis would change a later deferred delta");
    }

    @Test
    void aLeakBasisMarkReadFailureDefersInsteadOfAssumingPriorLeaks() throws Exception {
        Block boundary = UtilGeneseBlock.createGenesis(params);
        Store store = new Store(new HashMap<>());
        store.failKeyEnumeration = true;

        Method m = CasperService.class.getDeclaredMethod("persistLeakBasis", long.class, Block.class,
                Map.class, BlockStoreInterface.class);
        m.setAccessible(true);
        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> m.invoke(new CasperService(), 5L, boundary,
                        new HashMap<>(Map.of("aa", java.math.BigInteger.TEN)), store.proxy()));
        assertTrue(thrown.getCause() instanceof TransientCheckException,
                "a transient key-enumeration failure is not 'the store cannot enumerate'");
    }

    /**
     * FIN-N7 (2026-12-12 review): the canonical leak boundary used to fall back
     * to the batch-supplied beacon when the canonical crossing block could not
     * be read. The caller then persisted a different {@code leakb_} anchor and
     * leaked amount on that node only.
     */
    @Test
    void finalityOnAncestryDefersWhenTheBeaconWalkIsUnreadable() {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block beacon = beacon(genesis, genesis.getHash(), 640L);
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(beacon.getHash(), beacon);
        Store store = new Store(blocks);
        store.failOn.add(beacon.getHash());

        assertThrows(TransientCheckException.class,
                () -> CasperService.finalityOnAncestry(beacon, store.proxy(), 32L, 5L),
                "LK-N6: a failed finality walk must abort the leak batch, not freeze partial weights");
    }

    @Test
    void currentChainEpochDefersOnATipReadFailure() {
        Store store = new Store(new HashMap<>());
        store.failTip = true;
        assertThrows(TransientCheckException.class,
                () -> SlotService.currentChainEpoch(store.proxy(), 32L),
                "STK-N18: a failed tip read is not epoch 0");
    }

    @Test
    void depositActivationDefersWhenTheParentPositionIsUnreadable() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block stake = beacon(genesis, genesis.getHash(), 64L);
        stake.setBlockType(BlockType.BLOCKTYPE_STAKE);
        Store store = new Store(new HashMap<>()); // parent is not stored
        StakeService stakeService = new StakeService();
        set(stakeService, "networkParameters", params);

        Method m = StakeService.class.getDeclaredMethod("depositActivationEpoch", Block.class,
                BlockStoreInterface.class);
        m.setAccessible(true);
        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> m.invoke(stakeService, stake, store.proxy()));
        assertTrue(thrown.getCause() instanceof TransientCheckException,
                "STK-N18: a missing parent must defer, not use this node's tip");
    }

    @Test
    void transitionEnumerationDefersOnAStoreFailure() {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block beacon = beacon(genesis, genesis.getHash(), 64L);
        Store store = new Store(new HashMap<>());
        store.failKeyEnumeration = true;
        net.bigtai.server.core.BlockWrap wrap = new net.bigtai.server.core.BlockWrap(beacon, null, params);

        assertThrows(TransientCheckException.class,
                () -> PosTransitionService.applyUnconfirmed(new StakeService(), null, List.of(wrap),
                        32L, store.proxy()),
                "STK-N21/FC-N14: a failed enumeration must abort the unwind");
    }

    @Test
    void canonicalLeakBoundaryDefersWhenTheCanonicalBlockIsUnreadable() {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block canonical = beacon(genesis, genesis.getHash(), 64L);
        Block reference = beacon(canonical, canonical.getHash(), 65L);
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        blocks.put(canonical.getHash(), canonical);
        blocks.put(reference.getHash(), reference);
        Store store = new Store(blocks);
        CasperService casper = new CasperService();
        set(casper, "networkParameters", params);

        // The walk reads the canonical block once; the second read (the one
        // canonicalLeakBoundary performs to return the block) finds it gone.
        BlockStoreInterface flaky = storeMissingAfter(store.proxy(), canonical.getHash(), 1);

        assertThrows(TransientCheckException.class,
                () -> casper.canonicalLeakBoundary(1L, reference, flaky),
                "an unreadable canonical boundary must defer, not anchor on the batch beacon");
    }

    @Test
    void canonicalLeakBoundaryDefersWhenTheReferencePositionIsUnreadable() {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block reference = beacon(genesis, genesis.getHash(), -1L);
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        blocks.put(reference.getHash(), reference);
        Store store = new Store(blocks);
        CasperService casper = new CasperService();
        set(casper, "networkParameters", params);

        assertThrows(TransientCheckException.class,
                () -> casper.canonicalLeakBoundary(1L, reference, store.proxy()),
                "an unreadable reference position must defer, not anchor on the batch beacon");
    }

    private Block beacon(Block parent, Sha256Hash prevRewardHash, long chainlength) {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevRewardHash, new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private static void set(Object target, String field, Object value) {
        try {
            java.lang.reflect.Field f = target.getClass().getDeclaredField(field);
            f.setAccessible(true);
            f.set(target, value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Delegates every call but hides {@code missingHash} after {@code allowedReads}. */
    private static BlockStoreInterface storeMissingAfter(BlockStoreInterface delegate, Sha256Hash missingHash,
            int allowedReads) {
        int[] reads = { 0 };
        return (BlockStoreInterface) Proxy.newProxyInstance(
                ConsensusReadFailureTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if (method.getName().equals("get") && args != null && args.length == 1
                            && missingHash.equals(args[0]) && ++reads[0] > allowedReads) {
                        return null;
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    private static final class Store implements InvocationHandler {
        private final Map<Sha256Hash, Block> blocks;
        private final java.util.Set<Sha256Hash> failOn = new HashSet<>();
        private final java.util.Set<Sha256Hash> confirmed = new HashSet<>();
        private TXReward tip;
        private boolean failEvaluation;
        private boolean failKeyEnumeration;
        private boolean failBasisSave;
        private boolean failActiveSet;
        private boolean failTip;

        Store(Map<Sha256Hash, Block> blocks) {
            this.blocks = blocks;
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "get": {
                    Sha256Hash hash = (Sha256Hash) args[0];
                    if (failOn.contains(hash)) {
                        throw new BlockStoreException("injected read failure for " + hash);
                    }
                    return blocks.get(hash);
                }
                case "getRewardConfirmed":
                    return confirmed.contains(args[0]);
                case "getRewardChainLength": {
                    Block b = blocks.get(args[0]);
                    return b == null ? -1L : b.getHeight();
                }
                case "getMaxConfirmedReward":
                    if (failTip) {
                        throw new BlockStoreException("injected tip read failure");
                    }
                    return tip;
                case "getBlockEvaluationsByhashs":
                    if (failEvaluation) {
                        throw new BlockStoreException("injected evaluation read failure");
                    }
                    return null;
                case "getActiveStakeDepositsOnAncestry":
                    if (failActiveSet) {
                        throw new BlockStoreException("injected active-set read failure");
                    }
                    return null;
                case "getPosStateKeysByServicePrefix":
                    if (failKeyEnumeration) {
                        throw new BlockStoreException("injected key-enumeration failure");
                    }
                    return new HashSet<String>();
                case "savePosState":
                    if (failBasisSave && ((String) args[1]).startsWith("base_")) {
                        throw new BlockStoreException("injected basis write failure");
                    }
                    return null;
                case "toString":
                    return "consensus-read-failure-store";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == long.class) {
                        return -1L;
                    }
                    return null;
            }
        }
    }
}
