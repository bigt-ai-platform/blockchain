package net.bigtangle.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.PriorityQueue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockEvaluation;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.TXReward;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.exception.NoBlockException;
import net.bigtangle.params.MainNetParams;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.core.BlockWrap;
import net.bigtangle.store.BlockStoreInterface;

/**
 * Regression for the 2026-10-29 ORDER incident: getBlockPrototype attached
 * token blocks to a GHOST tip whose block or parent was not in the local store,
 * so every successor failed checkReferencedBlockRequirements with
 * MissingPredecessor. The fallback must stay at the confirmed head: anchoring
 * on an older block (e.g. a lagging justified checkpoint) puts new blocks below
 * the beacons' reward cutoff, so they would never confirm.
 */
public class CacheBlockPrototypeServiceTest {

    private final NetworkParameters params = MainNetParams.get();
    private CacheBlockPrototypeService service;
    private GhostService ghostService;
    private BlockStoreInterface store;
    private final Map<Sha256Hash, Block> stored = new HashMap<>();
    private final Block genesis = UtilGeneseBlock.createGenesis(params);

    @BeforeEach
    public void setUp() throws Exception {
        service = new CacheBlockPrototypeService();
        ghostService = mock(GhostService.class);
        store = mock(BlockStoreInterface.class);
        service.ghostService = ghostService;
        service.networkParameters = params;
        when(store.get(any(Sha256Hash.class))).thenAnswer(i -> stored.get(i.getArgument(0)));
        when(store.getBlockEvaluationsByhashs(any(Sha256Hash.class))).thenAnswer(i -> {
            Block b = stored.get(i.getArgument(0));
            if (b == null) {
                return null;
            }
            BlockEvaluation e = BlockEvaluation.buildInitial(b);
            e.setSolid(2);
            e.setHeight(b.getHeight());
            return e;
        });
        store(genesis);
    }

    private Block store(Block b) {
        stored.put(b.getHash(), b);
        return b;
    }

    private void head(Block beacon) throws Exception {
        when(store.getMaxConfirmedReward())
                .thenReturn(new TXReward(beacon.getHash(), true, false, genesis.getHash(), null, 1));
    }

    @Test
    public void usesBothGhostTipsWhenPresent() throws Exception {
        Block base = store(Block.createBlock(params, genesis, genesis));
        Block tip1 = store(Block.createBlock(params, base, base));
        Block tip2 = store(Block.createBlock(params, base, genesis));
        when(ghostService.getTwoTips(store)).thenReturn(Arrays.asList(tip1.getHash(), tip2.getHash()));

        Block prototype = service.getBlockPrototype(store);

        assertEquals(tip1.getHash(), prototype.getPrevBlockHash());
        assertEquals(tip2.getHash(), prototype.getPrevBranchBlockHash());
        verify(ghostService, never()).getDagRoot(store);
    }

    @Test
    public void tipWithMissingParentIsReplacedByTheOtherTip() throws Exception {
        Block base = store(Block.createBlock(params, genesis, genesis));
        Block absent = Block.createBlock(params, base, genesis);
        Block orphanTip = store(Block.createBlock(params, absent, absent));
        Block goodTip = store(Block.createBlock(params, base, base));
        when(ghostService.getTwoTips(store)).thenReturn(Arrays.asList(orphanTip.getHash(), goodTip.getHash()));

        Block prototype = service.getBlockPrototype(store);

        assertEquals(goodTip.getHash(), prototype.getPrevBlockHash());
        assertEquals(goodTip.getHash(), prototype.getPrevBranchBlockHash());
    }

    @Test
    public void unusableTipsFallBackToConfirmedHeadNotAnOlderRoot() throws Exception {
        Block oldRoot = store(Block.createBlock(params, genesis, genesis));
        Block confirmedHead = store(Block.createBlock(params, oldRoot, oldRoot));
        Block absent = Block.createBlock(params, confirmedHead, genesis);
        when(ghostService.getTwoTips(store)).thenReturn(Arrays.asList(absent.getHash(), absent.getHash()));
        when(ghostService.getDagRoot(store)).thenReturn(oldRoot.getHash());
        head(confirmedHead);

        Block prototype = service.getBlockPrototype(store);

        assertEquals(confirmedHead.getHash(), prototype.getPrevBlockHash());
        assertEquals(confirmedHead.getHash(), prototype.getPrevBranchBlockHash());
    }

    @Test
    public void unusableHeadScansOnlyFromTheHeadHeight() throws Exception {
        Block base = store(Block.createBlock(params, genesis, genesis));
        Block absent = Block.createBlock(params, base, genesis);
        Block confirmedHead = store(Block.createBlock(params, absent, absent));
        Block good = store(Block.createBlock(params, confirmedHead, confirmedHead));
        when(ghostService.getTwoTips(store)).thenReturn(Arrays.asList(absent.getHash(), absent.getHash()));
        head(confirmedHead);
        PriorityQueue<BlockWrap> solids = new PriorityQueue<>(
                Comparator.comparingLong((BlockWrap w) -> w.getBlock().getHeight()).reversed());
        BlockEvaluation goodEval = BlockEvaluation.buildInitial(good);
        goodEval.setSolid(2);
        solids.add(new BlockWrap(good, goodEval, params));
        when(store.getSolidBlocksInIntervalDescending(confirmedHead.getHeight(), Long.MAX_VALUE)).thenReturn(solids);

        Block prototype = service.getBlockPrototype(store);

        assertEquals(good.getHash(), prototype.getPrevBlockHash());
        verify(store, never()).getSolidBlocksInIntervalDescending(0, Long.MAX_VALUE);
    }

    @Test
    public void noUsableAnchorThrows() throws Exception {
        Sha256Hash absent = Sha256Hash.of(new byte[] { 0x42 });
        when(ghostService.getTwoTips(store)).thenReturn(Arrays.asList(absent, absent));

        assertThrows(NoBlockException.class, () -> service.getBlockPrototype(store));
    }
}
