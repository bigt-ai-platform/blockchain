package net.bigtai.server.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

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
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        service.mempoolService = mempool;
        service.networkParameters = new OrderParams();
        Block block = Block.setBlock7(new OrderParams(), Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        org.mockito.Mockito.when(mempool.validateForAdmission(block)).thenReturn(true);

        service.batchBlock(block, store);

        verify(store).insertBatchBlock(block);
        verify(mempool, never()).submit(any());
    }

    @Test
    void invalidOrderActionIsRejectedBeforeItEntersTheDurableQueue() throws Exception {
        BlockService service = new BlockService();
        MempoolService mempool = mock(MempoolService.class);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        service.mempoolService = mempool;
        service.networkParameters = new OrderParams();
        Block block = Block.setBlock7(new OrderParams(), Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        org.mockito.Mockito.doThrow(new net.bigtai.exception.VerificationException(
                "invalid signature")).when(mempool).validateForAdmission(block);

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
    void l0SubmissionKeepsThePersistedQueue() throws Exception {
        BlockService service = new BlockService();
        MempoolService mempool = mock(MempoolService.class);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        service.mempoolService = mempool;
        service.networkParameters = new TestParams();
        Block block = Block.setBlock7(new TestParams(), Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);

        service.batchBlock(block, store);

        verify(mempool).submit(block);
        verify(store).insertBatchBlock(block);
    }
}
