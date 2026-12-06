package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * FIN-N1 (2026-11-11 review, tightened 2026-12-12): the inactivity-leak delta
 * fold may only subtract a reduction recorded on THIS anchor's branch.
 *
 * <p>Two defects are covered:
 * <ul>
 *   <li>a delta with no {@code leakb_} marker was treated as visible, silently
 *       changing the stake weight (and therefore the proposer) on a node that
 *       held a stray row;</li>
 *   <li>a boundary block this node had not received yet was treated as
 *       "off-branch" (false) instead of a deferral. The lagging node then
 *       skipped a reduction its peers applied and elected a different proposer.
 * </ul>
 */
class LeakBoundaryVisibilityTest {

    private static final long LEAK_EPOCH = 5;

    private final NetworkParameters params = TestParams.get();

    @Test
    void aMissingBoundaryMarkerIsNotVisible() {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block anchor = beacon(genesis, genesis.getHash(), 640);
        Store store = new Store(genesis, anchor);

        assertFalse(CasperService.leakBoundaryVisibleOnStore(LEAK_EPOCH, anchor.getHash(), 640, store.proxy()),
                "no leakb_ marker means the delta cannot be attributed to this anchor");
    }

    @Test
    void aBoundaryOnAnotherBranchIsNotVisible() {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block anchor = beacon(genesis, genesis.getHash(), 640);
        Block sibling = beacon(genesis, genesis.getHash(), 600);
        Store store = new Store(genesis, anchor, sibling);
        store.pos.put("leakb_" + LEAK_EPOCH, sibling.getHash().getBytes());

        assertFalse(CasperService.leakBoundaryVisibleOnStore(LEAK_EPOCH, anchor.getHash(), 640, store.proxy()),
                "a leak recorded on a sibling branch must not reduce this anchor's weight");
    }

    @Test
    void aBoundaryOnThisAncestryIsVisible() {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block boundary = beacon(genesis, genesis.getHash(), 639);
        Block anchor = beacon(genesis, boundary.getHash(), 640);
        Store store = new Store(genesis, boundary, anchor);
        store.pos.put("leakb_" + LEAK_EPOCH, boundary.getHash().getBytes());

        assertTrue(CasperService.leakBoundaryVisibleOnStore(LEAK_EPOCH, anchor.getHash(), 640, store.proxy()));
    }

    @Test
    void aBoundaryBlockThisNodeHasNotStoredDefers() {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block anchor = beacon(genesis, genesis.getHash(), 640);
        Sha256Hash missing = Sha256Hash.of("not-yet-synced-boundary".getBytes());
        Store store = new Store(genesis, anchor);
        store.pos.put("leakb_" + LEAK_EPOCH, missing.getBytes());

        assertThrows(TransientCheckException.class,
                () -> CasperService.leakBoundaryVisibleOnStore(LEAK_EPOCH, anchor.getHash(), 640, store.proxy()),
                "a missing boundary block is a retryable dependency, not an off-branch verdict");
    }

    @Test
    void thePositionBoundIsTheHighestAllowedPosition() {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block boundary = beacon(genesis, genesis.getHash(), 40);
        Block middle = beacon(genesis, boundary.getHash(), 45);
        Block anchor = beacon(genesis, middle.getHash(), 100);
        Store store = new Store(genesis, boundary, middle, anchor);
        store.pos.put("leakb_" + LEAK_EPOCH, boundary.getHash().getBytes());

        assertTrue(CasperService.leakBoundaryVisibleOnStore(LEAK_EPOCH, anchor.getHash(), 50, store.proxy()),
                "a boundary at or below the bound is visible; the old reversed call dropped it");
        assertFalse(CasperService.leakBoundaryVisibleOnStore(LEAK_EPOCH, anchor.getHash(), 39, store.proxy()),
                "a boundary above the bound is not visible");
    }

    @Test
    void aPrunedBoundaryResolvesThroughItsRewardRow() {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block boundary = beacon(genesis, genesis.getHash(), 40);
        Block middle = beacon(genesis, boundary.getHash(), 45);
        Block anchor = beacon(genesis, middle.getHash(), 100);
        Store store = new Store(genesis, middle, anchor);
        store.prune(boundary, genesis.getHash());
        store.pos.put("leakb_" + LEAK_EPOCH, boundary.getHash().getBytes());

        assertTrue(CasperService.leakBoundaryVisibleOnStore(LEAK_EPOCH, anchor.getHash(), 50, store.proxy()),
                "a fullpruned node keeps the reward row and must not defer forever");
    }

    @Test
    void aPrunedIntermediateBeaconResolvesThroughItsRewardRow() {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block boundary = beacon(genesis, genesis.getHash(), 40);
        Block middle = beacon(genesis, boundary.getHash(), 45);
        Block anchor = beacon(genesis, middle.getHash(), 100);
        Store store = new Store(genesis, boundary, anchor);
        store.prune(middle, boundary.getHash());
        store.pos.put("leakb_" + LEAK_EPOCH, boundary.getHash().getBytes());

        assertTrue(CasperService.leakBoundaryVisibleOnStore(LEAK_EPOCH, anchor.getHash(), 50, store.proxy()),
                "the txreward link carries an ancestry step whose bytes were pruned");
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

    /** Minimal store: blocks by hash plus pos_state by key. */
    private static final class Store implements InvocationHandler {
        private final Map<Sha256Hash, Block> blocks = new HashMap<>();
        private final Map<String, byte[]> pos = new HashMap<>();
        private final Map<Sha256Hash, Long> rewardChainlengths = new HashMap<>();
        private final Map<Sha256Hash, Sha256Hash> rewardPrevs = new HashMap<>();

        Store(Block... stored) {
            for (Block b : stored) {
                blocks.put(b.getHash(), b);
            }
        }

        /** Drops the bytes but keeps the durable reward row, like fullpruned. */
        void prune(Block block, Sha256Hash prevRewardHash) {
            blocks.remove(block.getHash());
            rewardChainlengths.put(block.getHash(), block.getHeight());
            rewardPrevs.put(block.getHash(), prevRewardHash);
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "get":
                    return blocks.get(args[0]);
                case "getPosState":
                    return pos.get((String) args[1]);
                case "getRewardChainLength":
                    return rewardChainlengths.getOrDefault((Sha256Hash) args[0], -1L);
                case "getRewardPrevBlockHash":
                    return rewardPrevs.get((Sha256Hash) args[0]);
                case "toString":
                    return "leak-boundary-store";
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
