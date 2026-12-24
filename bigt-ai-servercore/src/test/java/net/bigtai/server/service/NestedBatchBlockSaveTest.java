package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreService;

/**
 * 2026-12-20 review item 25: a save reached from a block handler
 * (L0AnchorHandler -> BridgeService peg-in/peg-out) runs inside the outer
 * connect's database batch. Forcing a nested begin/commit committed
 * mid-connect. The save must own the transaction only when no enclosing batch
 * exists.
 */
class NestedBatchBlockSaveTest {

    @Test
    void aSaveInsideAnEnclosingBatchDoesNotOwnTheTransaction() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.isDatabaseBatchWrite()).thenReturn(true);

        BlockSaveService service = new BlockSaveService();

        assertFalse(service.manageTransactionFor(store),
                "inside the outer connect batch the caller must not begin/commit");
    }

    @Test
    void aStandaloneSaveOwnsItsTransaction() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.isDatabaseBatchWrite()).thenReturn(false);

        BlockSaveService service = new BlockSaveService();

        assertTrue(service.manageTransactionFor(store));
    }

    @Test
    void nestedSaveUpdatesSpendPendingOnTheCallersStore() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        BlockStoreService blockgraph = mock(BlockStoreService.class);
        BlockSaveService service = new BlockSaveService();
        service.blockgraph = blockgraph;
        Block block = mock(Block.class);

        service.updateSpendPendingAfterSave(block, store, false);

        verify(blockgraph).updateTransactionOutputSpendPendingForBlock(block, store);
        verify(blockgraph, never()).updateTransactionOutputSpendPendingDo(block);
    }

    @Test
    void standaloneSaveOpensItsOwnSpendPendingConnection() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        BlockStoreService blockgraph = mock(BlockStoreService.class);
        BlockSaveService service = new BlockSaveService();
        service.blockgraph = blockgraph;
        Block block = mock(Block.class);

        service.updateSpendPendingAfterSave(block, store, true);

        verify(blockgraph).updateTransactionOutputSpendPendingDo(block);
        verify(blockgraph, never()).updateTransactionOutputSpendPendingForBlock(block, store);
    }
}
