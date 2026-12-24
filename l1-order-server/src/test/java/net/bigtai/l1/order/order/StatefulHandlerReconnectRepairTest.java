package net.bigtai.l1.order.order;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.ContractEventCancel;
import net.bigtai.core.ContractEventCancelInfo;
import net.bigtai.core.ContractEventInfo;
import net.bigtai.core.ContractEventRecord;
import net.bigtai.core.OrderCancel;
import net.bigtai.core.OrderCancelInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.l1.contract.store.ContractBlockStore;
import net.bigtai.l1.order.store.OrderBlockStore;
import net.bigtai.l1.prediction.handler.PredictionContractEventCancelHandler;
import net.bigtai.l1.prediction.handler.PredictionContractEventHandler;
import net.bigtai.layer1.handler.OrderCancelHandler;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBaseCheck;

/**
 * F1: solid=2 re-delivery of every stateful L1 block type reconstructs its
 * missing connect row exactly once and the second delivery is a no-op.
 */
class StatefulHandlerReconnectRepairTest {

    private static final TestParams PARAMS = new TestParams();
    private static final Sha256Hash TARGET = Sha256Hash.of("repair-target".getBytes());

    private static Block block(BlockType type, String dataClass, byte[] data) {
        Block block = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, type.name(), 0, 0);
        Transaction tx = new Transaction(PARAMS);
        tx.setDataClassName(dataClass);
        tx.setData(data);
        block.addTransaction(tx);
        return block;
    }

    private static BlockEvaluation eval(Block block) {
        return BlockEvaluation.build(block.getHash(), 0L, 1L, 0L, 0L, 2L, true);
    }

    @Test
    void solidTwoOrderCancelRedeliveryRebuildsRowOnce() throws Exception {
        OrderBlockStore store = mock(OrderBlockStore.class);
        Map<Sha256Hash, Integer> rows = new LinkedHashMap<>();
        org.mockito.Mockito.doAnswer(inv -> {
            OrderCancel cancel = inv.getArgument(0);
            rows.putIfAbsent(cancel.getBlockHash(), 1);
            return null;
        }).when(store).insertCancelOrder(any());
        Block block = block(BlockType.BLOCKTYPE_ORDER_CANCEL, "OrderCancelInfo",
                new OrderCancelInfo(TARGET).toByteArray());
        when(store.getBlockEvaluationsByhashs(block.getHash())).thenReturn(eval(block));

        ServiceBaseCheck checker = checker(BlockType.BLOCKTYPE_ORDER_CANCEL, new OrderCancelHandler());
        checker.solidifyBlock(block, SolidityState.getSuccessState(), false, store);
        assertEquals(1, rows.size());
        checker.solidifyBlock(block, SolidityState.getSuccessState(), false, store);
        assertEquals(1, rows.size(), "second re-delivery must not duplicate the cancel row");
    }

    @Test
    void solidTwoContractEventRedeliveryRebuildsRowOnce() throws Exception {
        ContractBlockStore store = mock(ContractBlockStore.class);
        Map<Sha256Hash, Integer> rows = new LinkedHashMap<>();
        org.mockito.Mockito.doAnswer(inv -> {
            Collection<ContractEventRecord> records = inv.getArgument(0);
            for (ContractEventRecord r : records) {
                rows.putIfAbsent(r.getBlockHash(), 1);
            }
            return null;
        }).when(store).insertContractEvent(any());
        ContractEventInfo info = new ContractEventInfo("c1", BigInteger.TEN, "tok", "addr", null, null, "{}");
        Block block = block(BlockType.BLOCKTYPE_CONTRACT_EVENT, "ContractEventInfo", info.toByteArray());
        when(store.getBlockEvaluationsByhashs(block.getHash())).thenReturn(eval(block));

        ServiceBaseCheck checker = checker(BlockType.BLOCKTYPE_CONTRACT_EVENT,
                new PredictionContractEventHandler());
        checker.solidifyBlock(block, SolidityState.getSuccessState(), false, store);
        assertEquals(1, rows.size());
        checker.solidifyBlock(block, SolidityState.getSuccessState(), false, store);
        assertEquals(1, rows.size(), "second re-delivery must not duplicate the event row");
    }

    @Test
    void solidTwoContractEventCancelRedeliveryRebuildsRowOnce() throws Exception {
        ContractBlockStore store = mock(ContractBlockStore.class);
        Map<Sha256Hash, Integer> rows = new LinkedHashMap<>();
        org.mockito.Mockito.doAnswer(inv -> {
            ContractEventCancel cancel = inv.getArgument(0);
            rows.putIfAbsent(cancel.getBlockHash(), 1);
            return null;
        }).when(store).insertContractEventCancel(any());
        Block block = block(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL, "ContractEventCancelInfo",
                new ContractEventCancelInfo(TARGET).toByteArray());
        when(store.getBlockEvaluationsByhashs(block.getHash())).thenReturn(eval(block));

        ServiceBaseCheck checker = checker(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
                new PredictionContractEventCancelHandler());
        checker.solidifyBlock(block, SolidityState.getSuccessState(), false, store);
        assertEquals(1, rows.size());
        checker.solidifyBlock(block, SolidityState.getSuccessState(), false, store);
        assertEquals(1, rows.size(), "second re-delivery must not duplicate the cancel row");
    }

    private static ServiceBaseCheck checker(BlockType type,
            net.bigtai.server.service.base.handler.BlockTypeHandler handler) {
        ServiceBaseCheck checker = new ServiceBaseCheck(null, PARAMS, null, null);
        checker.handlerRegistry().register(type, handler);
        return checker;
    }
}
