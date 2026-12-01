package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.store.BlockStoreInterface;

/**
 * H6 (2026-12-01 review): a reorg must unwind old blocks HIGHEST-FIRST on every
 * chain. Unwinding a parent before its child frees outputs and state the child
 * still references; the child's revert then runs against a parent that no
 * longer exists (or silently sees freed state).
 *
 * <p>The old {@code unconfirmBlocksSorted} sorted ASCENDING by height, so the
 * insertion-independent order was parent-first for L0 (the ORDER-only sort in
 * {@code ServiceVerifyReward} was descending). This test observes the order the
 * unwinder actually calls and requires it never to ascend.
 */
class L0ReorgUnwindOrderTest {

    private final List<Block> observed = new ArrayList<>();

    @Test
    void aForkedChainIsUnwoundChildBeforeParent() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block parent = block(params, genesis, genesis, 1);
        Block child = block(params, parent, parent, 2);

        // Insertion order is parent-first: an unwinder that follows insertion
        // order (or sorts ascending) unwinds the parent before its child.
        Set<BlockWrap> blocks = new LinkedHashSet<>();
        blocks.add(wrap(parent, params));
        blocks.add(wrap(child, params));

        recorder(params).unconfirmBlocksSorted(store(), blocks, new HashSet<>());

        assertEquals(List.of(child.getHash(), parent.getHash()), hashes(),
                "a child above a parent must be unwound first");
        assertTrue(observed.get(0).getHeight() > observed.get(1).getHeight(),
                "the unwind order must be strictly descending");
    }

    @Test
    void sideAndBatchChainsNeverAscendAndEveryChildPrecedesItsParent() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        // Two independent forks (a beacon chain and a side/batch chain), each
        // with a parent and a child. Their heights tie across chains.
        Block a1 = block(params, genesis, genesis, 11);
        Block a2 = block(params, a1, a1, 12);
        Block b1 = block(params, genesis, genesis, 21);
        Block b2 = block(params, b1, b1, 22);

        // Deliberately interleaved insertion order.
        Set<BlockWrap> blocks = new LinkedHashSet<>();
        blocks.add(wrap(a1, params));
        blocks.add(wrap(b2, params));
        blocks.add(wrap(a2, params));
        blocks.add(wrap(b1, params));

        recorder(params).unconfirmBlocksSorted(store(), blocks, new HashSet<>());

        for (int i = 1; i < observed.size(); i++) {
            assertTrue(observed.get(i - 1).getHeight() >= observed.get(i).getHeight(),
                    "the unwind must never go back up the DAG: " + heights());
        }
        assertBefore(a2, a1);
        assertBefore(b2, b1);
    }

    // ---- fixture -------------------------------------------------------------

    private ServiceBaseConfirmation recorder(NetworkParameters params) {
        return new ServiceBaseConfirmation(mock(ServerConfiguration.class), params, null, null) {
            @Override
            public void unconfirm(BlockWrap blockWrap, HashSet<Sha256Hash> traversedBlockHashes,
                    long chainlength, BlockStoreInterface blockStore) {
                observed.add(blockWrap.getBlock());
            }

            @Override
            protected void connectUTXOs(Block block, BlockStoreInterface blockStore) {
                // ordering test: no store work
            }

            @Override
            protected void connectUTXOs(Block block, List<net.bigtai.core.Transaction> transactions,
                    BlockStoreInterface blockStore) {
                // ordering test: no store work
            }

            @Override
            protected void connectTypeSpecificUTXOs(Block block, BlockStoreInterface blockStore)
                    throws net.bigtai.exception.BlockStoreException, net.bigtai.exception.VerificationException {
                // ordering test: no store work
            }


        };
    }

    private static BlockStoreInterface store() {
        return mock(BlockStoreInterface.class);
    }

    private static Block block(NetworkParameters params, Block prev, Block branch, int secondsOffset) {
        Block b = Block.createBlock(params, prev, branch);
        // Distinct hashes even for two siblings created in the same second.
        b.setTime(prev.getTimeSeconds() + secondsOffset);
        return b;
    }

    private static BlockWrap wrap(Block block, NetworkParameters params) {
        return new BlockWrap(block, null, params);
    }

    private List<Sha256Hash> hashes() {
        List<Sha256Hash> out = new ArrayList<>();
        for (Block b : observed) {
            out.add(b.getHash());
        }
        return out;
    }

    private String heights() {
        StringBuilder sb = new StringBuilder();
        for (Block b : observed) {
            if (sb.length() > 0) {
                sb.append(" -> ");
            }
            sb.append(b.getHeight());
        }
        return sb.toString();
    }

    private void assertBefore(Block child, Block parent) {
        int ci = observed.indexOf(child);
        int pi = observed.indexOf(parent);
        assertTrue(ci >= 0 && pi >= 0, "both blocks must be unwound");
        assertTrue(ci < pi, "child " + child.getHash() + " must be unwound before parent "
                + parent.getHash() + " (observed " + heights() + ")");
    }
}
