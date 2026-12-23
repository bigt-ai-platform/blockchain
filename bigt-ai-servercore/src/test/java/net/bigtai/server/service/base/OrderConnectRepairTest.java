package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.OrderCancelInfo;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Side;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.store.BlockStoreInterface;

/**
 * Review finding: lazy ORDER_OPEN connect only checked whether the order row
 * existed, so a store whose row was present but whose generic output index or
 * type-specific state was missing skipped connect forever. The repair path must
 * run whenever either half is missing, and an order-settlement chain must fail
 * loudly instead of silently dropping the order when no handler can connect it.
 */
class OrderConnectRepairTest {

    private static final String BIG = NetworkParameters.BIGT_AI_TOKENID_STRING;
    private final TestParams orderParams = new TestParams() {
        @Override
        public boolean orderSettlementChain() {
            return true;
        }
    };

    private static final class TestService extends ServiceBaseOrder {
        int connectCalls;
        BlockWrap wrap;

        TestService(NetworkParameters params) {
            super(null, params, null, null);
        }

        @Override
        public BlockWrap getBlockWrap(Sha256Hash hash, BlockStoreInterface store) {
            return wrap;
        }

        @Override
        protected void connectTypeSpecificUTXOs(Block block, BlockStoreInterface store) {
            connectCalls++;
        }

        @Override
        protected void connectUTXOs(Block block, BlockStoreInterface store) {
            connectCalls++;
        }

        @Override
        protected void connectUTXOs(Block block, java.util.List<Transaction> transactions,
                BlockStoreInterface store) {
            connectCalls++;
        }

        @Override
        public void calculateBlockOrderMatchingResult(Block block, BlockStoreInterface store) {
        }
    }

    private Block orderBlock(boolean withOutput) {
        OrderOpenInfo info = new OrderOpenInfo(BigInteger.TEN, BIG, new byte[] { 1 }, 2_000_000L, 1_000_000L,
                Side.BUY, "beneficiary", BIG, BigInteger.ONE, BigInteger.TEN, BIG);
        Transaction tx = new Transaction(orderParams);
        tx.setDataClassName("OrderOpen");
        tx.setData(info.toByteArray());
        if (withOutput) {
            tx.addOutput(new Coin(BigInteger.TEN, net.bigtai.core.Utils.HEX.decode(BIG)),
                    new Script(new byte[] { 0x51 }));
        }
        Block block = Block.setBlock7(orderParams, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        block.addTransaction(tx);
        return block;
    }

    private OrderRecord record(Block block) {
        return new OrderRecord(block.getHash(), Sha256Hash.ZERO_HASH, BigInteger.TEN, BIG, false, false, null,
                BigInteger.TEN, BIG, new byte[] { 1 }, 2_000_000L, 1_000_000L, Side.BUY.name(), "beneficiary", BIG,
                BigInteger.ONE, 2);
    }

    private void collect(TestService service, Block block, BlockStoreInterface store,
            Map<Sha256Hash, OrderRecord> newOrders) throws Exception {
        service.collectOrdersWithCancel(block, Set.of(block.getHash()), new ArrayList<OrderCancelInfo>(), newOrders,
                new HashSet<>(), store, true, 10, true, Set.of(), 10);
    }

    private TestService service(Block block) {
        TestService service = new TestService(orderParams);
        service.wrap = new BlockWrap(block, BlockEvaluation.build(block.getHash(), 0, -1, 0, 0, 0, false),
                orderParams);
        return service;
    }

    @Test
    void presentOrderRowWithMissingOutputsStillRunsConnect() throws Exception {
        Block block = orderBlock(true);
        TestService service = service(block);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        OrderRecord row = record(block);
        when(store.getOrder(block.getHash(), Sha256Hash.ZERO_HASH)).thenReturn(row);
        when(store.getTransactionOutput(any(), any(), anyLong())).thenReturn(null);
        Map<Sha256Hash, OrderRecord> newOrders = new HashMap<>();

        collect(service, block, store, newOrders);

        assertEquals(2, service.connectCalls, "the generic output index and the type-specific state are repaired");
        assertTrue(newOrders.containsKey(block.getHash()));
    }

    @Test
    void missingOrderRowOnSettlementChainThrowsInsteadOfDroppingOrder() {
        Block block = orderBlock(false);
        TestService service = service(block);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Map<Sha256Hash, OrderRecord> newOrders = new HashMap<>();

        assertThrows(BlockStoreException.class, () -> collect(service, block, store, newOrders));
        assertTrue(newOrders.isEmpty());
    }
}
