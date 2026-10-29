package net.bigtangle.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Comparator;
import java.util.PriorityQueue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockEvaluation;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.exception.NoBlockException;
import net.bigtangle.params.MainNetParams;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.core.BlockWrap;
import net.bigtangle.store.BlockStoreInterface;

/**
 * Regression for the 2026-10-29 ORDER incident: getBlockPrototype attached
 * token/beacon blocks to a GHOST tip (or the justified checkpoint) whose block
 * was not in the local store, so every successor failed
 * checkReferencedBlockRequirements with MissingPredecessor.
 */
public class CacheBlockPrototypeServiceTest {

    private final NetworkParameters params = MainNetParams.get();
    private CacheBlockPrototypeService service;
    private GhostService ghostService;
    private BlockStoreInterface store;

    @BeforeEach
    public void setUp() {
        service = new CacheBlockPrototypeService();
        ghostService = mock(GhostService.class);
        store = mock(BlockStoreInterface.class);
        service.ghostService = ghostService;
        service.networkParameters = params;
    }

    private BlockWrap wrap(Block block) {
        BlockEvaluation evaluation = BlockEvaluation.buildInitial(block);
        evaluation.setSolid(2);
        return new BlockWrap(block, evaluation, params);
    }

    @Test
    public void missingDagRootFallsBackToFullyAncestoredSolidBlock() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block base = Block.createBlock(params, genesis, genesis);
        Block good = Block.createBlock(params, base, base);
        Block absent = Block.createBlock(params, base, base);
        Block bad = Block.createBlock(params, absent, absent);

        when(store.get(any(Sha256Hash.class))).thenAnswer(invocation -> {
            Sha256Hash hash = invocation.getArgument(0);
            if (hash.equals(genesis.getHash())) {
                return genesis;
            }
            if (hash.equals(base.getHash())) {
                return base;
            }
            if (hash.equals(good.getHash())) {
                return good;
            }
            if (hash.equals(bad.getHash())) {
                return bad;
            }
            return null;
        });
        when(ghostService.getDagRoot(store)).thenReturn(absent.getHash());

        PriorityQueue<BlockWrap> solids = new PriorityQueue<>(
                Comparator.comparingLong((BlockWrap w) -> w.getBlock().getHeight()).reversed());
        solids.add(wrap(bad));
        solids.add(wrap(good));
        when(store.getSolidBlocksInIntervalDescending(0, Long.MAX_VALUE)).thenReturn(solids);

        Block prototype = service.getBlockPrototype(store);

        assertEquals(good.getHash(), prototype.getPrevBlockHash(),
                "the prototype must not attach to a block whose ancestry is missing");
        assertEquals(good.getHash(), prototype.getPrevBranchBlockHash(),
                "both parents must be locally valid");
    }

    @Test
    public void presentDagRootIsUsed() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block root = Block.createBlock(params, genesis, genesis);
        when(store.get(root.getHash())).thenReturn(root);
        when(ghostService.getDagRoot(store)).thenReturn(root.getHash());

        Block prototype = service.getBlockPrototype(store);

        assertEquals(root.getHash(), prototype.getPrevBlockHash());
        assertEquals(root.getHash(), prototype.getPrevBranchBlockHash());
    }

    @Test
    public void noPresentAnchorThrows() throws Exception {
        Sha256Hash absent = Sha256Hash.of(new byte[] { 0x42 });
        when(ghostService.getDagRoot(store)).thenReturn(absent);
        when(store.getSolidBlocksInIntervalDescending(0, Long.MAX_VALUE))
                .thenReturn(new PriorityQueue<>());

        assertThrows(NoBlockException.class, () -> service.getBlockPrototype(store));
    }
}
