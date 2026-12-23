package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.OrderCancelInfo;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Side;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.store.BlockStoreInterface;

/**
 * A referenced order-open block is only new work the first time it is
 * referenced. Confirmation may drop an already-confirmed block after its
 * spent-input check while the matcher still sees it in the reference set, so
 * the matcher must not re-add the original record (which would credit an order
 * twice or resurrect a stale book).
 */
class OrderSettlementAdmissionTest {

    private final NetworkParameters params = new TestParams();
    private static final String BIG = NetworkParameters.BIGT_AI_TOKENID_STRING;

    private class TestService extends ServiceBaseOrder {
        BlockWrap wrap;

        TestService() {
            this(params);
        }

        TestService(NetworkParameters parameters) {
            super(null, parameters, null, null);
        }

        @Override
        public BlockWrap getBlockWrap(Sha256Hash hash, BlockStoreInterface store) {
            return wrap;
        }

        @Override
        protected void connectTypeSpecificUTXOs(Block block, BlockStoreInterface store) {
        }

        @Override
        protected void connectUTXOs(Block block, BlockStoreInterface store) {
        }

        @Override
        protected void connectUTXOs(Block block, List<Transaction> transactions, BlockStoreInterface store) {
        }

        @Override
        public void calculateBlockOrderMatchingResult(Block block, BlockStoreInterface store) {
        }
    }

    private Block orderOpenBlock() {
        return orderOpenBlock("");
    }

    private Block orderOpenBlock(String marker) {
        OrderOpenInfo info = new OrderOpenInfo(BigInteger.TEN, BIG, new byte[] { 1 }, 2_000_000L, 1_000_000L,
                Side.BUY, "beneficiary", BIG, BigInteger.ONE, BigInteger.TEN, BIG);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("OrderOpen");
        tx.setData(info.toByteArray());
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        block.addTransaction(tx);
        if (!marker.isEmpty()) {
            Transaction unique = new Transaction(params);
            unique.setData(marker.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            block.addTransaction(unique);
        }
        return block;
    }

    private OrderRecord record(Block block, boolean spent, Sha256Hash spender) {
        return new OrderRecord(block.getHash(), Sha256Hash.ZERO_HASH, BigInteger.TEN, BIG, false, spent, spender,
                BigInteger.TEN, BIG, new byte[] { 1 }, 2_000_000L, 1_000_000L, Side.BUY.name(), "beneficiary", BIG,
                BigInteger.ONE, 2);
    }

    private TestService service(Block block) {
        TestService service = new TestService();
        service.wrap = new BlockWrap(block, BlockEvaluation.build(block.getHash(), 0, -1, 0, 0, 0, false), params);
        return service;
    }

    private void collect(TestService service, Block block, BlockStoreInterface store, Set<Sha256Hash> live,
            Map<Sha256Hash, OrderRecord> newOrders, Set<OrderRecord> toBeSpent) throws Exception {
        service.collectOrdersWithCancel(block, Set.of(block.getHash()), new ArrayList<OrderCancelInfo>(), newOrders,
                toBeSpent, store, true, 10, true, live, 10);
    }

    private void collectWithBranchVeto(TestService service, Block block, BlockStoreInterface store,
            Set<Sha256Hash> live, Map<Sha256Hash, OrderRecord> newOrders, Set<OrderRecord> toBeSpent,
            Set<Sha256Hash> branchVetoed) throws Exception {
        service.collectOrdersWithCancel(block, Set.of(block.getHash()), new ArrayList<OrderCancelInfo>(), newOrders,
                toBeSpent, store, true, 10, true, live, 10, null, branchVetoed);
    }

    @Test
    void aMultiTransactionOrderActionIsNeverMatchedAfterActivation() throws Exception {
        net.bigtai.params.TestParams orderParams = new net.bigtai.params.TestParams() {
            @Override
            public boolean orderSettlementChain() {
                return true;
            }
        };
        orderParams.setHardeningChainlength(0L);
        Block multi = orderOpenBlock("second-action");
        TestService service = new TestService(orderParams);
        service.wrap = new BlockWrap(multi, BlockEvaluation.build(multi.getHash(), 0, -1, 0, 0, 0, false),
                orderParams);
        BlockStoreInterface store = mock(BlockStoreInterface.class);

        Map<Sha256Hash, OrderRecord> newOrders = new HashMap<>();
        Set<OrderRecord> toBeSpent = new HashSet<>();
        service.collectOrdersWithCancel(multi, Set.of(multi.getHash()), new ArrayList<OrderCancelInfo>(), newOrders,
                toBeSpent, store, true, 10, true, Set.of(), 10);

        assertTrue(newOrders.isEmpty(), "a multi-transaction ORDER_OPEN must not be matched after activation");
        assertTrue(toBeSpent.isEmpty(), "no payout/refund input may be selected");
        verify(store, never()).getOrder(any(), any());
    }

    @Test
    void anOrderWhoseFundingWasVetoedIsNotAdmitted() throws Exception {
        // The matcher must reach the same funding verdict as the confirmation
        // pre-check: an order funded by a block the chain rejected (solid < 0)
        // must not enter matching even though its policy check would pass.
        Sha256Hash funding = Sha256Hash.of("vetoed-funding".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Block block = orderOpenBlock();
        // Same order payload, but funded by an input from the vetoed block.
        Transaction funded = new Transaction(params);
        funded.addInput(funding, Sha256Hash.of("funding-tx".getBytes(java.nio.charset.StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        Block fundedBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        fundedBlock.addTransaction(block.getTransactions().get(0));
        fundedBlock.addTransaction(funded);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockEvaluationsByhashs(funding))
                .thenReturn(BlockEvaluation.build(funding, 1, -1, 0, 0, -1, false));

        Map<Sha256Hash, OrderRecord> newOrders = new HashMap<>();
        Set<OrderRecord> toBeSpent = new HashSet<>();
        collect(service(fundedBlock), fundedBlock, store, Set.of(), newOrders, toBeSpent);

        assertTrue(newOrders.isEmpty(), "an order funded by a vetoed block is not matched");
        assertTrue(toBeSpent.isEmpty());
        verify(store, never()).getOrder(any(), any());
    }

    @Test
    void anOrderWhoseFundingIsLiveIsAdmitted() throws Exception {
        Sha256Hash funding = Sha256Hash.of("live-funding".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        Block block = orderOpenBlock();
        Transaction funded = new Transaction(params);
        funded.addInput(funding, Sha256Hash.of("funding-tx".getBytes(java.nio.charset.StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        Block fundedBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        fundedBlock.addTransaction(block.getTransactions().get(0));
        fundedBlock.addTransaction(funded);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockEvaluationsByhashs(funding))
                .thenReturn(BlockEvaluation.build(funding, 1, -1, 0, 0, 0, false));
        OrderRecord fresh = record(fundedBlock, false, null);
        when(store.getOrder(fundedBlock.getHash(), Sha256Hash.ZERO_HASH)).thenReturn(fresh);

        Map<Sha256Hash, OrderRecord> newOrders = new HashMap<>();
        Set<OrderRecord> toBeSpent = new HashSet<>();
        collect(service(fundedBlock), fundedBlock, store, Set.of(), newOrders, toBeSpent);

        assertEquals(Set.of(fundedBlock.getHash()), newOrders.keySet(),
                "a live funding block does not veto the order");
    }

    @Test
    void settlementReferencesArePersistedAndRecoveredForRollback() throws Exception {
        NetworkParameters orderParams = new TestParams() {
            @Override
            public boolean orderSettlementChain() {
                return true;
            }
        };
        TestService service = new TestService(orderParams);
        Sha256Hash beacon = Sha256Hash.of("rollback-beacon".getBytes());
        Sha256Hash first = Sha256Hash.of("rollback-ref-1".getBytes());
        Sha256Hash second = Sha256Hash.of("rollback-ref-2".getBytes());
        java.util.Map<String, byte[]> pos = new java.util.HashMap<>();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        doAnswer(invocation -> {
            pos.put(invocation.getArgument(0) + "/" + invocation.getArgument(1), invocation.getArgument(2));
            return null;
        }).when(store).savePosState(any(), any(), any());
        when(store.getPosState(any(), any()))
                .thenAnswer(invocation -> pos.get(invocation.getArgument(0) + "/" + invocation.getArgument(1)));

        service.recordSettlementReferences(beacon, Set.of(first, second), store);
        service.clearSettlementReferences(beacon);
        assertNull(service.settlementReferences(beacon), "in-memory context is gone");
        assertEquals(Set.of(first, second), service.settlementReferences(beacon, store),
                "rollback recovers the persisted settlement decision");
    }

    @Test
    void aVetoAmendsThePersistedSettlementSet() throws Exception {
        NetworkParameters orderParams = new TestParams() {
            @Override
            public boolean orderSettlementChain() {
                return true;
            }
        };
        TestService service = new TestService(orderParams);
        Sha256Hash beacon = Sha256Hash.of("veto-beacon".getBytes());
        Sha256Hash keep = Sha256Hash.of("veto-keep".getBytes());
        Sha256Hash remove = Sha256Hash.of("veto-remove".getBytes());
        java.util.Map<String, byte[]> pos = new java.util.HashMap<>();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        doAnswer(invocation -> {
            pos.put(invocation.getArgument(0) + "/" + invocation.getArgument(1), invocation.getArgument(2));
            return null;
        }).when(store).savePosState(any(), any(), any());
        when(store.getPosState(any(), any()))
                .thenAnswer(invocation -> pos.get(invocation.getArgument(0) + "/" + invocation.getArgument(1)));

        service.recordSettlementReferences(beacon, Set.of(keep, remove), store);
        service.settlementReferenceVetoed(beacon, remove, store);
        service.clearSettlementReferences(beacon);

        assertEquals(Set.of(keep), service.settlementReferences(beacon, store),
                "the persisted record is the post-veto membership");
    }

    @Test
    void aTruncatedSettlementRecordIsRejected() throws Exception {
        NetworkParameters orderParams = new TestParams() {
            @Override
            public boolean orderSettlementChain() {
                return true;
            }
        };
        TestService service = new TestService(orderParams);
        Sha256Hash beacon = Sha256Hash.of("truncated-beacon".getBytes());
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(any(), any())).thenReturn(new byte[31]);

        assertThrows(BlockStoreException.class, () -> service.settlementReferences(beacon, store),
                "a 31-byte record must not look like a smaller valid set");
    }

    @Test
    void settlementReferencesAreRecordedPerBeaconAndClearable() {
        TestService service = new TestService();
        Sha256Hash beacon = Sha256Hash.of("settlement-beacon".getBytes());
        Sha256Hash ref = Sha256Hash.of("settlement-ref".getBytes());
        assertNull(service.settlementReferences(beacon), "no set is recorded until confirmation");
        service.recordSettlementReferences(beacon, Set.of(ref));
        assertEquals(Set.of(ref), service.settlementReferences(beacon));
        service.clearSettlementReferences(beacon);
        assertNull(service.settlementReferences(beacon));
    }

    @Test
    void aVetoedOrderBlockIsNotAdmitted() throws Exception {
        Block block = orderOpenBlock();
        BlockStoreInterface store = mock(BlockStoreInterface.class);

        Map<Sha256Hash, OrderRecord> newOrders = new HashMap<>();
        Set<OrderRecord> toBeSpent = new HashSet<>();
        collectWithBranchVeto(service(block), block, store, Set.of(), newOrders, toBeSpent,
                Set.of(block.getHash()));

        assertTrue(newOrders.isEmpty(), "a block vetoed by the branch verdict is not matched");
        assertTrue(toBeSpent.isEmpty());
    }

    @Test
    void aStaleLocalParkedFlagDoesNotDropABranchAcceptedOrder() throws Exception {
        Block block = orderOpenBlock();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockEvaluationsByhashs(block.getHash()))
                .thenReturn(BlockEvaluation.build(block.getHash(), 0, -1, 0, 0, -1, false));
        OrderRecord fresh = record(block, false, null);
        when(store.getOrder(block.getHash(), Sha256Hash.ZERO_HASH)).thenReturn(fresh);

        Map<Sha256Hash, OrderRecord> newOrders = new HashMap<>();
        Set<OrderRecord> toBeSpent = new HashSet<>();
        collectWithBranchVeto(service(block), block, store, Set.of(), newOrders, toBeSpent, Set.of());

        assertEquals(Set.of(block.getHash()), newOrders.keySet(),
                "the node-local solid<0 parking flag is not a branch rejection");
        assertEquals(Set.of(fresh), toBeSpent);
    }

    @Test
    void aCarriedOrderIsNotReAdmittedAsNew() throws Exception {
        Block block = orderOpenBlock();
        BlockStoreInterface store = mock(BlockStoreInterface.class);

        Map<Sha256Hash, OrderRecord> newOrders = new HashMap<>();
        Set<OrderRecord> toBeSpent = new HashSet<>();
        collect(service(block), block, store, Set.of(block.getHash()), newOrders, toBeSpent);

        assertTrue(newOrders.isEmpty(), "an order already resting must not be re-added");
        assertTrue(toBeSpent.isEmpty());
        verify(store, never()).getOrder(any(), any());
    }

    @Test
    void aSpentOrderIsNotMatchedAgain() throws Exception {
        Block block = orderOpenBlock();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getOrder(block.getHash(), Sha256Hash.ZERO_HASH))
                .thenReturn(record(block, true, Sha256Hash.of("earlier-beacon".getBytes())));

        Map<Sha256Hash, OrderRecord> newOrders = new HashMap<>();
        Set<OrderRecord> toBeSpent = new HashSet<>();
        collect(service(block), block, store, Set.of(), newOrders, toBeSpent);

        assertTrue(newOrders.isEmpty(), "a matched/refunded order must not be credited twice");
        assertTrue(toBeSpent.isEmpty());
    }

    @Test
    void anOrderSpentByTheBeaconBeingUndoneIsRestored() throws Exception {
        Block block = orderOpenBlock();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        // Unconfirmation recomputes this beacon's match: the row was marked
        // spent by THIS beacon during confirmation and must be picked up again
        // so rollback can restore it.
        OrderRecord spentByThisBeacon = record(block, true, block.getHash());
        when(store.getOrder(block.getHash(), Sha256Hash.ZERO_HASH)).thenReturn(spentByThisBeacon);

        Map<Sha256Hash, OrderRecord> newOrders = new HashMap<>();
        Set<OrderRecord> toBeSpent = new HashSet<>();
        collect(service(block), block, store, Set.of(), newOrders, toBeSpent);

        assertEquals(Set.of(block.getHash()), newOrders.keySet());
        assertEquals(Set.of(spentByThisBeacon), toBeSpent);
    }

    @Test
    void aBeaconWithAnOldAndAFreshOrderAdmitsOnlyTheFreshOne() throws Exception {
        Block oldBlock = orderOpenBlock("old");
        Block freshBlock = orderOpenBlock("fresh");
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getOrder(oldBlock.getHash(), Sha256Hash.ZERO_HASH))
                .thenReturn(record(oldBlock, true, Sha256Hash.of("earlier-beacon".getBytes())));
        OrderRecord fresh = record(freshBlock, false, null);
        when(store.getOrder(freshBlock.getHash(), Sha256Hash.ZERO_HASH)).thenReturn(fresh);

        // getBlockWrap is called per hash; return the matching block.
        TestService multi = new TestService() {
            @Override
            public BlockWrap getBlockWrap(Sha256Hash hash, BlockStoreInterface s) {
                Block block = oldBlock.getHash().equals(hash) ? oldBlock : freshBlock;
                return new BlockWrap(block, BlockEvaluation.build(hash, 0, -1, 0, 0, 0, false), params);
            }
        };

        Block beacon = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Map<Sha256Hash, OrderRecord> newOrders = new HashMap<>();
        Set<OrderRecord> toBeSpent = new HashSet<>();
        multi.collectOrdersWithCancel(beacon, Set.of(oldBlock.getHash(), freshBlock.getHash()),
                new ArrayList<OrderCancelInfo>(), newOrders, toBeSpent, store, true, 10, true, Set.of(), 10);

        assertEquals(Set.of(freshBlock.getHash()), newOrders.keySet(), "the old order is not credited again");
        assertEquals(Set.of(fresh), toBeSpent);
    }

    @Test
    void aFreshOrderIsAdmitted() throws Exception {
        Block block = orderOpenBlock();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        OrderRecord fresh = record(block, false, null);
        when(store.getOrder(block.getHash(), Sha256Hash.ZERO_HASH)).thenReturn(fresh);

        Map<Sha256Hash, OrderRecord> newOrders = new HashMap<>();
        Set<OrderRecord> toBeSpent = new HashSet<>();
        collect(service(block), block, store, Set.of(), newOrders, toBeSpent);

        assertEquals(Set.of(block.getHash()), newOrders.keySet());
        assertEquals(Set.of(fresh), toBeSpent);
    }
}
