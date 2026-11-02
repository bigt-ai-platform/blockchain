package net.bigtangle.server.service;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockEvaluation;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.exception.VerificationException.UnsolidException;
import net.bigtangle.params.MainNetParams;
import net.bigtangle.store.BlockStoreInterface;

public class BlockSaveServiceTest {

    private BlockSaveService service;
    private BlockStoreInterface store;
    private Block block;

    @BeforeEach
    public void setUp() {
        service = new BlockSaveService();
        // promoteValidatedBlock evicts the cached solid=1 evaluation after
        // promotion (see a7dbbe1e4); the manual instance needs that collaborator.
        service.cacheBlockService = mock(CacheBlockService.class);
        store = mock(BlockStoreInterface.class);
        block = UtilGeneseBlock.createGenesis(MainNetParams.get());
    }

    private void storedSolid(long solid) throws Exception {
        BlockEvaluation evaluation = BlockEvaluation.buildInitial(block);
        evaluation.setSolid(solid);
        when(store.getBlockEvaluationsByhashs(block.getHash())).thenReturn(evaluation);
    }

    @Test
    public void missingCalculationIsPromoted() throws Exception {
        storedSolid(1);

        service.promoteValidatedBlock(block, store);

        verify(store).updateBlockEvaluationSolid(block.getHash(), 2);
    }

    @Test
    public void alreadySolidIsNotRewritten() throws Exception {
        storedSolid(2);

        service.promoteValidatedBlock(block, store);

        verify(store, never()).updateBlockEvaluationSolid(any(Sha256Hash.class), anyLong());
    }

    @Test
    public void missingOrInvalidStateIsNeverPromoted() throws Exception {
        for (long solid : new long[] { 0, -1, -20 }) {
            storedSolid(solid);

            assertThrows(UnsolidException.class, () -> service.promoteValidatedBlock(block, store),
                    "stored solid=" + solid + " must fail closed");
        }
        verify(store, never()).updateBlockEvaluationSolid(any(Sha256Hash.class), anyLong());
    }

    @Test
    public void missingEvaluationIsNeverPromoted() throws Exception {
        assertThrows(UnsolidException.class, () -> service.promoteValidatedBlock(block, store));

        verify(store, never()).updateBlockEvaluationSolid(any(Sha256Hash.class), anyLong());
    }
}
