package net.bigtai.server.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.DurableAdmissionStore;

/** One submission must enter exactly one batch queue. */
class BlockServiceSingleQueueTest {

    private static final class OrderParams extends TestParams {
        @Override
        public boolean orderSettlementChain() {
            return true;
        }
    }

    @Test
    void orderSubmissionUsesOnlyTheDurableQueue() throws Exception {
        BlockService service = new BlockService();
        MempoolService mempool = mock(MempoolService.class);
        DurableAdmissionStore store = mock(DurableAdmissionStore.class);
        service.mempoolService = mempool;
        service.networkParameters = new OrderParams();
        Block block = Block.setBlock7(new OrderParams(), Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        org.mockito.Mockito.when(mempool.admitDurable(block, store))
                .thenReturn(new MempoolService.DurableAdmission(java.util.List.of(), java.util.List.of()));
        org.mockito.Mockito.when(store.claimActionAdmission(any(), org.mockito.ArgumentMatchers.eq("DURABLE")))
                .thenReturn(new DurableAdmissionStore.ActionAdmissionClaim("DURABLE", true, 1L));

        service.batchBlock(block, store);

        verify(store).insertBatchBlock(block);
        verify(store).commitDatabaseBatchWrite();
        verify(mempool, never()).submit(any());
    }

    /**
     * A store without the durable-admission capability (L0 and other chains
     * that never opted in) must keep the exact historical path: validate the
     * block, then insert the queue row. No claim/reservation calls exist on
     * the shared interface any more.
     */
    @Test
    void nonDurableStoreKeepsLegacyAdmissionAndPersist() throws Exception {
        BlockService service = new BlockService();
        MempoolService mempool = mock(MempoolService.class);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        service.mempoolService = mempool;
        service.networkParameters = new OrderParams();
        Block block = Block.setBlock7(new OrderParams(), Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        org.mockito.Mockito.when(mempool.validateForAdmission(block)).thenReturn(true);

        service.batchBlock(block, store);

        verify(mempool).validateForAdmission(block);
        verify(mempool, never()).admitDurable(any(), any());
        verify(store).insertBatchBlock(block);
        verify(store, never()).beginDatabaseBatchWrite();
        verify(store, never()).commitDatabaseBatchWrite();
        verify(store, never()).abortDatabaseBatchWrite();
    }

    @Test
    void legacyAdmissionRejectionDoesNotPersistTheRow() throws Exception {
        BlockService service = new BlockService();
        MempoolService mempool = mock(MempoolService.class);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        service.mempoolService = mempool;
        service.networkParameters = new OrderParams();
        Block block = Block.setBlock7(new OrderParams(), Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        org.mockito.Mockito.when(mempool.validateForAdmission(block)).thenReturn(false);

        service.batchBlock(block, store);

        verify(store, never()).insertBatchBlock(any());
    }

    /**
     * A durable conflict is still reported as a conflict, and the admission
     * transaction is aborted exactly once.
     */
    @Test
    void durableConflictKeepsItsExceptionTypeAndAbortsOnce() throws Exception {
        BlockService service = new BlockService();
        MempoolService mempool = mock(MempoolService.class);
        DurableAdmissionStore store = mock(DurableAdmissionStore.class);
        service.mempoolService = mempool;
        service.networkParameters = new OrderParams();
        Block block = Block.setBlock7(new OrderParams(), Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        block.addTransaction(new Transaction(new OrderParams()));
        org.mockito.Mockito.when(mempool.admitDurable(block, store))
                .thenReturn(new MempoolService.DurableAdmission(java.util.List.of(), java.util.List.of()));
        org.mockito.Mockito.when(store.claimActionAdmission(any(), org.mockito.ArgumentMatchers.eq("DURABLE")))
                .thenReturn(new DurableAdmissionStore.ActionAdmissionClaim("MICRO", false, 1L));
        org.mockito.Mockito.when(store.replaceActionAdmission(any(), org.mockito.ArgumentMatchers.eq("MICRO"),
                org.mockito.ArgumentMatchers.eq("DURABLE"), org.mockito.ArgumentMatchers.anyLong()))
                .thenReturn(false);

        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.exception.VerificationException.ConflictPossibleException.class,
                () -> service.batchBlock(block, store));
        verify(store, org.mockito.Mockito.times(1)).abortDatabaseBatchWrite();
        verify(store, never()).insertBatchBlock(any());
    }

    @Test
    void invalidOrderActionIsRejectedBeforeItEntersTheDurableQueue() throws Exception {
        BlockService service = new BlockService();
        MempoolService mempool = mock(MempoolService.class);
        DurableAdmissionStore store = mock(DurableAdmissionStore.class);
        service.mempoolService = mempool;
        service.networkParameters = new OrderParams();
        Block block = Block.setBlock7(new OrderParams(), Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        org.mockito.Mockito.doThrow(new net.bigtai.exception.VerificationException(
                "invalid signature")).when(mempool).admitDurable(block, store);

        org.junit.jupiter.api.Assertions.assertThrows(net.bigtai.exception.VerificationException.class,
                () -> service.batchBlock(block, store));
        verify(store, never()).insertBatchBlock(any());
    }

    @Test
    void microBatchOnlyConfigurationUsesTheMempoolConsumer() throws Exception {
        BlockService service = new BlockService();
        MempoolService mempool = mock(MempoolService.class);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        service.mempoolService = mempool;
        service.networkParameters = new OrderParams();
        net.bigtai.server.config.ScheduleConfiguration schedule =
                mock(net.bigtai.server.config.ScheduleConfiguration.class);
        org.mockito.Mockito.when(schedule.isBlockBatchService_active()).thenReturn(false);
        org.mockito.Mockito.when(schedule.isMicroBatch_active()).thenReturn(true);
        service.scheduleConfiguration = schedule;
        Block block = Block.setBlock7(new OrderParams(), Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);

        service.batchBlock(block, store);

        verify(mempool).submit(block);
        verify(store, never()).insertBatchBlock(any());
    }

    @Test
    void noBatchConsumerRejectsTheSubmission() throws Exception {
        BlockService service = new BlockService();
        service.mempoolService = mock(MempoolService.class);
        service.networkParameters = new OrderParams();
        net.bigtai.server.config.ScheduleConfiguration schedule =
                mock(net.bigtai.server.config.ScheduleConfiguration.class);
        org.mockito.Mockito.when(schedule.isBlockBatchService_active()).thenReturn(false);
        org.mockito.Mockito.when(schedule.isMicroBatch_active()).thenReturn(false);
        service.scheduleConfiguration = schedule;
        Block block = Block.setBlock7(new OrderParams(), Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);

        org.junit.jupiter.api.Assertions.assertThrows(net.bigtai.exception.VerificationException.class,
                () -> service.batchBlock(block, mock(BlockStoreInterface.class)));
    }

    @Test
    void l0SubmissionUsesExactlyOneQueue() throws Exception {
        BlockService service = new BlockService();
        MempoolService mempool = mock(MempoolService.class);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        service.mempoolService = mempool;
        service.networkParameters = new TestParams();
        Block block = Block.setBlock7(new TestParams(), Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);

        service.batchBlock(block, store);

        // M8: feeding both consumers drained every transaction twice into twin
        // blocks. With no schedule configuration the row batcher is the default.
        verify(store).insertBatchBlock(block);
        verify(mempool, org.mockito.Mockito.never()).submit(block);
    }
}
