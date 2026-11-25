package net.bigtai.l1.order.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.ContractEventRecord;
import net.bigtai.core.ContractExecutionResult;
import net.bigtai.core.OrderExecutionResult;
import net.bigtai.core.Sha256Hash;
import net.bigtai.l1.contract.confirmation.L1ContractExecutionConfirmation;
import net.bigtai.l1.contract.data.Contractresult;
import net.bigtai.l1.contract.store.ContractBlockStore;
import net.bigtai.l1.order.order.OrderMatchingConfirmation;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.core.ConflictCandidate;
import net.bigtai.server.core.ConflictPoint;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.store.BlockStoreInterface;

/** The moved conflict checks must read only the module store capabilities. */
class ConflictExtensionTest {

    private final Sha256Hash prev = Sha256Hash.of("prev".getBytes());
    private final Sha256Hash blockHash = Sha256Hash.of("block".getBytes());
    private final Sha256Hash otherHash = Sha256Hash.of("other".getBytes());

    private ConflictCandidate candidate(ConflictPoint point) {
        BlockWrap wrap = mock(BlockWrap.class);
        when(wrap.getBlockHash()).thenReturn(blockHash);
        return ConflictCandidate.fromConflictPoint(wrap, point);
    }

    @Test
    void contractConflictUsesTheContractStoreCapability() throws Exception {
        ContractBlockStore store = mock(ContractBlockStore.class);
        Contractresult row = new Contractresult(otherHash, false, false, prev, null, new byte[0], "token", -1, 7, 0L);
        when(store.getContractresultWithPrev(prev)).thenReturn(List.of(row));

        ContractExecutionResult execution = new ContractExecutionResult();
        execution.setPrevblockhash(prev);
        L1ContractExecutionConfirmation extension = new L1ContractExecutionConfirmation();
        long conflict = extension.conflictDependency(mock(ServiceBaseConfirmation.class),
                candidate(ConflictPoint.fromContractExecution(execution)), true, store);

        assertEquals(7, conflict);
    }

    @Test
    void contractConfirmedAndOpenEventsUseTheContractStoreCapability() throws Exception {
        ContractBlockStore store = mock(ContractBlockStore.class);
        Contractresult confirmed = new Contractresult(prev, true, false, null, null, new byte[0], "token", -1, 1, 0L);
        when(store.getContractresult(prev)).thenReturn(confirmed);
        ContractEventRecord event = new ContractEventRecord();
        when(store.getContractEventRecordOpen("token")).thenReturn(List.of(event));

        ContractExecutionResult execution = new ContractExecutionResult();
        execution.setPrevblockhash(prev);
        L1ContractExecutionConfirmation extension = new L1ContractExecutionConfirmation();
        ConflictCandidate candidate = candidate(ConflictPoint.fromContractExecution(execution));

        assertTrue(extension.usedConfirmed(candidate, store));
        assertSame(event, extension.openContractEvents("token", store).get(0));
    }

    @Test
    void orderConflictUsesTheOrderStoreCapability() throws Exception {
        OrderBlockStore store = mock(OrderBlockStore.class);
        Orderresult row = new Orderresult(otherHash, false, false, prev, null, new byte[0], -1, 5, 0L);
        when(store.getOrderresultWithPrev(prev)).thenReturn(List.of(row));

        OrderExecutionResult execution = new OrderExecutionResult();
        execution.setPrevblockhash(prev);
        OrderMatchingConfirmation extension = new OrderMatchingConfirmation();
        long conflict = extension.conflictDependency(mock(ServiceBaseConfirmation.class),
                candidate(ConflictPoint.fromOrderExecution(execution)), true, store);

        assertEquals(5, conflict);
    }

    @Test
    void orderConfirmedUsesTheOrderStoreCapability() throws Exception {
        OrderBlockStore store = mock(OrderBlockStore.class);
        Orderresult confirmed = new Orderresult(prev, true, false, null, null, new byte[0], -1, 1, 0L);
        when(store.getOrderResult(prev)).thenReturn(confirmed);

        OrderExecutionResult execution = new OrderExecutionResult();
        execution.setPrevblockhash(prev);
        OrderMatchingConfirmation extension = new OrderMatchingConfirmation();

        assertTrue(extension.usedConfirmed(candidate(ConflictPoint.fromOrderExecution(execution)), store));
    }

    @Test
    void openContractEventsIsEmptyOnAStoreWithoutContractSchema() throws Exception {
        L1ContractExecutionConfirmation extension = new L1ContractExecutionConfirmation();
        assertTrue(extension.openContractEvents("token", mock(BlockStoreInterface.class)).isEmpty());
    }

    @Test
    void zeroPreviousResultIsTreatedAsConfirmed() throws Exception {
        OrderExecutionResult execution = new OrderExecutionResult();
        execution.setPrevblockhash(Sha256Hash.ZERO_HASH);
        OrderMatchingConfirmation extension = new OrderMatchingConfirmation();

        assertTrue(extension.usedConfirmed(candidate(ConflictPoint.fromOrderExecution(execution)),
                mock(BlockStoreInterface.class)));
    }
}
