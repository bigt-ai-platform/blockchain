package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.exception.VerificationException.MalformedTransactionDataException;
import net.bigtai.l1.contract.handler.ContractConnectHelper;
import net.bigtai.l1.prediction.handler.PredictionContractEventCancelHandler;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBase;
import net.bigtai.server.service.base.handler.SolidityContext;

/**
 * Review finding: malformed connect payloads threw retryable
 * {@link RuntimeException}s (or were silently accepted), so an invalid block
 * was retried forever or poisoned the connect queue. Connect now rejects the
 * payload with {@link BlockInvalidException}, which the queue classifies as a
 * consensus-invalid archive rather than a retryable defer.
 */
class MalformedConnectPayloadTest {

    private static final TestParams PARAMS = new TestParams();

    private static Block block(BlockType type, byte[] payload) {
        Transaction tx = new Transaction(PARAMS);
        tx.setDataClassName(type == BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL
                ? "ContractEventCancelInfo" : "ContractEventInfo");
        tx.setData(payload);
        Block block = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, type.name(), 0, 0);
        block.addTransaction(tx);
        return block;
    }

    private static void assertArchived(BlockInvalidException error) {
        assertEquals(BlockStoreService.ConnectFailureDisposition.ARCHIVE,
                BlockStoreService.connectFailureDisposition(error),
                "a malformed payload is a deterministic invalid block, not a retryable queue entry");
    }

    @Test
    void malformedCancelConnectPayloadIsInvalidAndArchived() {
        Block cancel = block(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL, new byte[] { 1, 2, 3 });
        BlockInvalidException error = assertThrows(BlockInvalidException.class,
                () -> ContractConnectHelper.connectContractEventCancel(cancel, mock(BlockStoreInterface.class)));
        assertArchived(error);
    }

    @Test
    void malformedContractEventConnectPayloadIsInvalidAndArchived() {
        Block event = block(BlockType.BLOCKTYPE_CONTRACT_EVENT, new byte[] { 1, 2, 3 });
        BlockInvalidException error = assertThrows(BlockInvalidException.class,
                () -> ContractConnectHelper.connectContractEvent(event, mock(BlockStoreInterface.class)));
        assertArchived(error);
    }

    @Test
    void malformedCancelFailsFormalCheckInsteadOfDeferring() throws Exception {
        Block cancel = block(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL, new byte[] { 1, 2, 3 });
        PredictionContractEventCancelHandler handler = new PredictionContractEventCancelHandler();

        SolidityState formal = handler.checkFormal(SolidityContext.builder().block(cancel)
                .store(mock(BlockStoreInterface.class)).chainlength(10).throwExceptions(false).build());
        assertTrue(formal.isFailState(), "malformed cancellation must fail formal validation");
        assertThrows(MalformedTransactionDataException.class,
                () -> handler.checkFormal(SolidityContext.builder().block(cancel)
                        .store(mock(BlockStoreInterface.class)).chainlength(10).throwExceptions(true).build()));
        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(PARAMS);
        assertFalse(handler.checkPreConfirm(SolidityContext.builder().block(cancel)
                .store(mock(BlockStoreInterface.class)).base(base).chainlength(10).build()),
                "pre-confirm must veto a malformed cancellation instead of accepting it");
    }
}
