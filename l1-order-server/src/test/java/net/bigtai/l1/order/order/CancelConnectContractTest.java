package net.bigtai.l1.order.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.ContractEventCancelInfo;
import net.bigtai.core.OrderCancelInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.l1.contract.handler.ContractConnectHelper;
import net.bigtai.l1.contract.store.ContractBlockStore;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.server.service.base.ServiceVerifyReward;

/**
 * F8: cancel connect rows are documented as a legacy row-validity flag and
 * repeated connect is idempotent; malformed share/data-class payloads fail as
 * consensus-invalid during connect even if validation was skipped.
 */
class CancelConnectContractTest {

    private static final TestParams PARAMS = new TestParams();
    private static final Sha256Hash TARGET = Sha256Hash.of("cancel-target".getBytes());

    private static Block orderCancelBlock(BlockType type, String dataClass, int txCount, byte[] data) {
        Block block = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, type.name(), 0, 0);
        for (int i = 0; i < txCount; i++) {
            Transaction tx = new Transaction(PARAMS);
            tx.setDataClassName(dataClass);
            tx.setData(data);
            block.addTransaction(tx);
        }
        return block;
    }

    @Test
    void repeatedOrderCancelConnectIsIdempotent() throws Exception {
        net.bigtai.l1.order.store.OrderBlockStore store =
                mock(net.bigtai.l1.order.store.OrderBlockStore.class);
        Block block = orderCancelBlock(BlockType.BLOCKTYPE_ORDER_CANCEL, "OrderCancelInfo", 1,
                new OrderCancelInfo(TARGET).toByteArray());

        OrderValidationSupport support = new OrderValidationSupport(PARAMS, store);
        support.connectCancelOrder(block);
        support.connectCancelOrder(block);

        verify(store, times(2)).insertCancelOrder(any());
    }

    @Test
    void repeatedContractEventCancelConnectIsIdempotent() throws Exception {
        ContractBlockStore store = mock(ContractBlockStore.class);
        Block block = orderCancelBlock(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
                "ContractEventCancelInfo", 1, new ContractEventCancelInfo(TARGET).toByteArray());

        ContractConnectHelper.connectContractEventCancel(block, store);
        ContractConnectHelper.connectContractEventCancel(block, store);

        verify(store, times(2)).insertContractEventCancel(any());
    }

    @Test
    void orderCancelConnectRejectsWrongDataClassAndShapeAsConsensusInvalid() {
        net.bigtai.l1.order.store.OrderBlockStore store =
                mock(net.bigtai.l1.order.store.OrderBlockStore.class);
        OrderValidationSupport support = new OrderValidationSupport(PARAMS, store);

        Block wrongClass = orderCancelBlock(BlockType.BLOCKTYPE_ORDER_CANCEL, "SomethingElse", 1,
                new OrderCancelInfo(TARGET).toByteArray());
        BlockInvalidException classError = assertThrows(BlockInvalidException.class,
                () -> support.connectCancelOrder(wrongClass));
        assertEquals(true, ServiceVerifyReward.classifyFailure(classError).isConsensusInvalid(),
                "a malformed cancel payload is a deterministic invalid block");

        Block multiTx = orderCancelBlock(BlockType.BLOCKTYPE_ORDER_CANCEL, "OrderCancelInfo", 2,
                new OrderCancelInfo(TARGET).toByteArray());
        assertThrows(BlockInvalidException.class, () -> support.connectCancelOrder(multiTx),
                "a cancellation block must be a singleton transaction");
    }

    @Test
    void contractCancelConnectRejectsWrongDataClassAndShapeAsConsensusInvalid() {
        ContractBlockStore store = mock(ContractBlockStore.class);
        Block wrongClass = orderCancelBlock(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
                "OrderCancelInfo", 1, new ContractEventCancelInfo(TARGET).toByteArray());
        BlockInvalidException classError = assertThrows(BlockInvalidException.class,
                () -> ContractConnectHelper.connectContractEventCancel(wrongClass, store));
        assertEquals(true, ServiceVerifyReward.classifyFailure(classError).isConsensusInvalid(),
                "a malformed cancel payload is a deterministic invalid block");

        Block multiTx = orderCancelBlock(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
                "ContractEventCancelInfo", 2, new ContractEventCancelInfo(TARGET).toByteArray());
        assertThrows(BlockInvalidException.class,
                () -> ContractConnectHelper.connectContractEventCancel(multiTx, store));
    }

    @Test
    void contractEventConnectRejectsWrongDataClassAndShapeAsConsensusInvalid() {
        BlockStoreInterface store = mock(ContractBlockStore.class);
        Block wrongClass = orderCancelBlock(BlockType.BLOCKTYPE_CONTRACT_EVENT,
                "ContractEventCancelInfo", 1, new byte[] { 1, 2, 3 });
        assertThrows(BlockInvalidException.class,
                () -> ContractConnectHelper.connectContractEvent(wrongClass, store));
        Block multiTx = orderCancelBlock(BlockType.BLOCKTYPE_CONTRACT_EVENT,
                "ContractEventInfo", 2, new byte[] { 1, 2, 3 });
        assertThrows(BlockInvalidException.class,
                () -> ContractConnectHelper.connectContractEvent(multiTx, store));
    }
}
