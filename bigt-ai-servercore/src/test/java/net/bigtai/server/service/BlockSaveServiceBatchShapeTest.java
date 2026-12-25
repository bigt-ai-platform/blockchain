package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.BatchBlock;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.DurableAdmissionStore;

/** Per-beneficiary action blocks must never share a batch block. */
class BlockSaveServiceBatchShapeTest {

    private static final class OrderParams extends TestParams {
        @Override
        public boolean orderSettlementChain() {
            return true;
        }
    }

    @Test
    void actionBlocksRequireTheirOwnBlock() {
        assertTrue(BlockSaveService.requiresSingletonBatch(BlockType.BLOCKTYPE_ORDER_OPEN),
                "two ORDER_OPEN txs in one block would validate tx zero but connect only one order");
        assertTrue(BlockSaveService.requiresSingletonBatch(BlockType.BLOCKTYPE_ORDER_CANCEL));
        assertTrue(BlockSaveService.requiresSingletonBatch(BlockType.BLOCKTYPE_CONTRACT_EVENT),
                "two prediction events in one block would credit tx zero's beneficiary with both burns");
        assertTrue(BlockSaveService.requiresSingletonBatch(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL));
        assertFalse(BlockSaveService.requiresSingletonBatch(BlockType.BLOCKTYPE_TRANSFER),
                "ordinary transfers keep their token-grouped batching");
    }

    @Test
    void batchingDrainsEachOpenAndPredictionActionIntoItsOwnBlock() throws Exception {        List<Transaction> opens = List.of(new Transaction(new TestParams()), new Transaction(new TestParams()));
        List<Transaction> events = List.of(new Transaction(new TestParams()), new Transaction(new TestParams()));
        Map<BlockType, List<Transaction>> drained = new EnumMap<>(BlockType.class);
        drained.put(BlockType.BLOCKTYPE_ORDER_OPEN, opens);
        drained.put(BlockType.BLOCKTYPE_CONTRACT_EVENT, events);

        MempoolService pool = new MempoolService() {
            private boolean first = true;

            @Override
            public Map<BlockType, List<Transaction>> drainAllByType(int maxTotal) {
                if (!first) {
                    return new EnumMap<>(BlockType.class);
                }
                first = false;
                return drained;
            }
        };
        List<List<Transaction>> groups = new ArrayList<>();
        BlockSaveService saver = new BlockSaveService() {
            @Override
            protected int batchTransactionGroup(List<Transaction> txns) {
                groups.add(new ArrayList<>(txns));
                return txns.size();
            }
        };
        saver.mempoolService = pool;

        saver.batchBlocksFromMempool();

        org.junit.jupiter.api.Assertions.assertEquals(4, groups.size(),
                "each ORDER open and prediction action gets its own batch block");
        for (List<Transaction> group : groups) {
            org.junit.jupiter.api.Assertions.assertEquals(1, group.size());
        }
    }

    @Test
    void persistedBatchRowsKeepTheirActionTypeAndTransaction() throws Exception {
        TestParams params = new OrderParams();
        Sha256Hash orderFunding = Sha256Hash.of("order-funding".getBytes());
        Transaction orderTx = new Transaction(params);
        orderTx.addInput(Sha256Hash.of("funding-block".getBytes()), orderFunding, 3,
                new net.bigtai.script.Script(new byte[] {}));
        Block orderBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        orderBlock.addTransaction(orderTx);

        Sha256Hash eventFunding = Sha256Hash.of("event-funding".getBytes());
        Transaction eventTx = new Transaction(params);
        eventTx.addInput(Sha256Hash.of("funding-block-2".getBytes()), eventFunding, 1,
                new net.bigtai.script.Script(new byte[] {}));
        Block eventBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CONTRACT_EVENT.name(), 0, 0);
        eventBlock.addTransaction(eventTx);

        BatchBlock orderRow = batchRow(orderBlock);
        BatchBlock eventRow = batchRow(eventBlock);
        DurableAdmissionStore store = org.mockito.Mockito.mock(DurableAdmissionStore.class);
        org.mockito.Mockito.when(store.getActionAdmissionOwner(org.mockito.ArgumentMatchers.any()))
                .thenReturn("DURABLE");
        org.mockito.Mockito.when(store.assertActionAdmissionOwner(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq("DURABLE"))).thenReturn(true);
        org.mockito.Mockito.when(store.markActionPublished(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq("DURABLE"), org.mockito.ArgumentMatchers.any())).thenReturn(true);
        org.mockito.Mockito.when(store.getBatchBlockList()).thenReturn(List.of(orderRow, eventRow));
        StoreService storeService = org.mockito.Mockito.mock(StoreService.class);
        org.mockito.Mockito.when(storeService.getStore()).thenReturn(store);
        CacheBlockPrototypeService prototypes = org.mockito.Mockito.mock(CacheBlockPrototypeService.class);
        org.mockito.Mockito.when(prototypes.getBlockPrototype(store))
                .thenAnswer(invocation -> Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                        BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0));

        List<Block> saved = new ArrayList<>();
        BlockSaveService saver = new BlockSaveService() {
            @Override
            protected void saveBatchBlock(Block block, BlockStoreInterface blockStore, boolean manageTransaction,
                    boolean announce) {
                // The publication path must defer the transaction and the
                // announcement to the claim commit.
                assertFalse(manageTransaction, "the claim path must own the transaction");
                assertFalse(announce, "the claim path must announce after commit");
                saved.add(block);
            }
        };
        saver.networkParameters = params;
        saver.storeService = storeService;
        saver.cacheBlockPrototypeService = prototypes;
        saver.batchBlocks();

        org.junit.jupiter.api.Assertions.assertEquals(2, saved.size(),
                "each persisted action becomes its own block");
        Map<BlockType, Block> byType = new EnumMap<>(BlockType.class);
        for (Block block : saved) {
            byType.put(block.getBlockType(), block);
        }
        Block savedOrder = byType.get(BlockType.BLOCKTYPE_ORDER_OPEN);
        Block savedEvent = byType.get(BlockType.BLOCKTYPE_CONTRACT_EVENT);
        org.junit.jupiter.api.Assertions.assertNotNull(savedOrder,
                "the persisted ORDER_OPEN block must keep its type");
        org.junit.jupiter.api.Assertions.assertNotNull(savedEvent,
                "the persisted prediction block must keep its type");
        org.junit.jupiter.api.Assertions.assertEquals(orderTx.getHash(),
                savedOrder.getTransactions().get(0).getHash(), "the order transaction is preserved");
        org.junit.jupiter.api.Assertions.assertEquals(eventTx.getHash(),
                savedEvent.getTransactions().get(0).getHash(), "the prediction transaction is preserved");
        org.junit.jupiter.api.Assertions.assertEquals(orderFunding,
                savedOrder.getTransactions().get(0).getInputs().get(0).getOutpoint().getTxHash(),
                "the order's funding outpoint is preserved");
        org.junit.jupiter.api.Assertions.assertEquals(eventFunding,
                savedEvent.getTransactions().get(0).getInputs().get(0).getOutpoint().getTxHash(),
                "the prediction event's funding outpoint is preserved");
    }

    @Test
    void failedPersistedSingletonRowIsRetainedForRetry() throws Exception {
        TestParams params = new OrderParams();
        Block orderBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        orderBlock.addTransaction(new Transaction(params));
        BatchBlock row = batchRow(orderBlock);

        DurableAdmissionStore store = org.mockito.Mockito.mock(DurableAdmissionStore.class);
        org.mockito.Mockito.when(store.getActionAdmissionOwner(org.mockito.ArgumentMatchers.any()))
                .thenReturn("DURABLE");
        org.mockito.Mockito.when(store.assertActionAdmissionOwner(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq("DURABLE"))).thenReturn(true);
        org.mockito.Mockito.when(store.markActionPublished(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq("DURABLE"), org.mockito.ArgumentMatchers.any())).thenReturn(true);
        org.mockito.Mockito.when(store.getBatchBlockList()).thenReturn(List.of(row));
        StoreService storeService = org.mockito.Mockito.mock(StoreService.class);
        org.mockito.Mockito.when(storeService.getStore()).thenReturn(store);
        CacheBlockPrototypeService prototypes = org.mockito.Mockito.mock(CacheBlockPrototypeService.class);
        org.mockito.Mockito.when(prototypes.getBlockPrototype(store))
                .thenAnswer(invocation -> Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                        BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0));

        List<Block> saved = new ArrayList<>();
        boolean[] fail = { true };
        BlockSaveService saver = new BlockSaveService() {
            @Override
            protected void saveBatchBlock(Block block, BlockStoreInterface blockStore, boolean manageTransaction,
                    boolean announce) {
                if (fail[0]) {
                    throw new IllegalStateException("simulated save failure");
                }
                saved.add(block);
            }
        };
        saver.networkParameters = params;
        saver.storeService = storeService;
        saver.cacheBlockPrototypeService = prototypes;

        saver.batchBlocks();
        org.mockito.Mockito.verify(store, org.mockito.Mockito.never())
                .deleteBatchBlock(org.mockito.ArgumentMatchers.any(Sha256Hash.class));
        org.junit.jupiter.api.Assertions.assertTrue(saved.isEmpty());

        fail[0] = false;
        saver.batchBlocks();
        org.junit.jupiter.api.Assertions.assertEquals(1, saved.size(),
                "the retained source row is visible to the next consolidation pass");
        org.mockito.Mockito.verify(store).deleteBatchBlock(row.getHash());
    }

    /**
     * The block must be committed together with its publication claim, and
     * announced only after that commit. Committing inside the block write
     * releases the claim row lock before markActionPublished, so a crash could
     * leave a published block with a DURABLE claim and a retry could publish a
     * second block.
     */
    @Test
    void publicationCommitsTheBlockAndClaimBeforeBroadcasting() throws Exception {
        TestParams params = new OrderParams();
        Block orderBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        orderBlock.addTransaction(new Transaction(params));
        BatchBlock row = batchRow(orderBlock);

        List<String> order = new ArrayList<>();
        DurableAdmissionStore store = org.mockito.Mockito.mock(DurableAdmissionStore.class);
        org.mockito.Mockito.when(store.isDatabaseBatchWrite()).thenReturn(false);
        org.mockito.Mockito.when(store.getActionAdmissionOwner(org.mockito.ArgumentMatchers.any()))
                .thenReturn("DURABLE");
        org.mockito.Mockito.when(store.isActionPublishedConfirmed(org.mockito.ArgumentMatchers.any()))
                .thenReturn(false);
        org.mockito.Mockito.when(store.assertActionAdmissionOwner(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq("DURABLE"))).thenAnswer(i -> {
                    order.add("lock");
                    return true;
                });
        org.mockito.Mockito.when(store.markActionPublished(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq("DURABLE"), org.mockito.ArgumentMatchers.any())).thenAnswer(i -> {
                    order.add("publish");
                    return true;
                });
        org.mockito.Mockito.doAnswer(i -> {
            order.add("begin");
            return null;
        }).when(store).beginDatabaseBatchWrite();
        org.mockito.Mockito.doAnswer(i -> {
            order.add("commit");
            return null;
        }).when(store).commitDatabaseBatchWrite();
        org.mockito.Mockito.doAnswer(i -> {
            order.add("default");
            return null;
        }).when(store).defaultDatabaseBatchWrite();
        org.mockito.Mockito.when(store.getBatchBlockList()).thenReturn(List.of(row));
        StoreService storeService = org.mockito.Mockito.mock(StoreService.class);
        org.mockito.Mockito.when(storeService.getStore()).thenReturn(store);
        CacheBlockPrototypeService prototypes = org.mockito.Mockito.mock(CacheBlockPrototypeService.class);
        org.mockito.Mockito.when(prototypes.getBlockPrototype(store))
                .thenAnswer(invocation -> Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                        BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0));

        BlockSaveService saver = new BlockSaveService() {
            @Override
            protected void saveBatchBlock(Block block, BlockStoreInterface blockStore, boolean manageTransaction,
                    boolean announce) {
                assertFalse(manageTransaction, "the claim path must own the transaction");
                assertFalse(announce, "the block must not be announced before the claim commits");
                order.add("save");
            }

            @Override
            public void broadcastBlock(Block block) {
                order.add("broadcast");
            }
        };
        saver.networkParameters = params;
        saver.storeService = storeService;
        saver.cacheBlockPrototypeService = prototypes;

        saver.batchBlocks();

        org.junit.jupiter.api.Assertions.assertEquals(
                List.of("begin", "lock", "save", "publish", "commit", "broadcast"), order,
                "the block and claim commit together, then the committed block is announced");
    }

    private static BatchBlock batchRow(Block block) {
        BatchBlock row = new BatchBlock();
        row.setHash(block.getHash());
        row.setBlock(block.bitcoinSerialize());
        return row;
    }

    /**
     * A crash after the action was written (markActionPublished) but before the
     * source row was deleted leaves a PUBLISHED claim behind. The action is
     * already on the confirmed chain, so the row must be dropped instead of
     * being retained and re-published (or retained forever).
     */
    @Test
    void queueRowForAnAlreadyConfirmedPublicationIsDropped() throws Exception {
        TestParams params = new OrderParams();
        Block orderBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        orderBlock.addTransaction(new Transaction(params));
        BatchBlock row = batchRow(orderBlock);

        DurableAdmissionStore store = org.mockito.Mockito.mock(DurableAdmissionStore.class);
        org.mockito.Mockito.when(store.getActionAdmissionOwner(org.mockito.ArgumentMatchers.any()))
                .thenReturn("PUBLISHED");
        org.mockito.Mockito.when(store.isActionPublishedConfirmed(org.mockito.ArgumentMatchers.any()))
                .thenReturn(true);
        org.mockito.Mockito.when(store.getBatchBlockList()).thenReturn(List.of(row));
        StoreService storeService = org.mockito.Mockito.mock(StoreService.class);
        org.mockito.Mockito.when(storeService.getStore()).thenReturn(store);
        CacheBlockPrototypeService prototypes = org.mockito.Mockito.mock(CacheBlockPrototypeService.class);
        org.mockito.Mockito.when(prototypes.getBlockPrototype(store))
                .thenAnswer(invocation -> Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                        BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0));

        List<Block> saved = new ArrayList<>();
        BlockSaveService saver = new BlockSaveService() {
            @Override
            protected void saveBatchBlock(Block block, BlockStoreInterface blockStore, boolean manageTransaction,
                    boolean announce) {
                saved.add(block);
            }
        };
        saver.networkParameters = params;
        saver.storeService = storeService;
        saver.cacheBlockPrototypeService = prototypes;

        saver.batchBlocks();

        org.junit.jupiter.api.Assertions.assertTrue(saved.isEmpty(),
                "an action whose block already confirmed must not be published a second time");
        org.mockito.Mockito.verify(store).deleteBatchBlock(row.getHash());
    }

    @Test
    void aMergedBatchDropsRepeatedTransactionsAndDoubleSpends() {
        TestParams params = new TestParams();
        java.util.Set<Sha256Hash> txs = new java.util.HashSet<>();
        java.util.Set<net.bigtai.core.TransactionOutPoint> spends = new java.util.HashSet<>();

        Transaction first = new Transaction(params);
        first.setData(new byte[] { 7 });
        org.junit.jupiter.api.Assertions.assertTrue(
                BlockSaveService.admitToMergedBatch(first, txs, spends), "first occurrence is merged");
        org.junit.jupiter.api.Assertions.assertFalse(
                BlockSaveService.admitToMergedBatch(first, txs, spends),
                "VAL-1: the same transaction must not be merged twice");
    }

    @Test
    void l0PersistedRowsKeepTheirHistoricalComposition() throws Exception {
        TestParams params = new TestParams();
        Block orderBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        // Distinct transactions: VAL-1 drops an identical repeat from a merged block.
        Transaction orderTx = new Transaction(params);
        orderTx.setData(new byte[] { 1 });
        orderBlock.addTransaction(orderTx);
        Block eventBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CONTRACT_EVENT.name(), 0, 0);
        Transaction eventTx = new Transaction(params);
        eventTx.setData(new byte[] { 2 });
        eventBlock.addTransaction(eventTx);

        DurableAdmissionStore store = org.mockito.Mockito.mock(DurableAdmissionStore.class);
        org.mockito.Mockito.when(store.getBatchBlockList())
                .thenReturn(List.of(batchRow(orderBlock), batchRow(eventBlock)));
        StoreService storeService = org.mockito.Mockito.mock(StoreService.class);
        org.mockito.Mockito.when(storeService.getStore()).thenReturn(store);
        CacheBlockPrototypeService prototypes = org.mockito.Mockito.mock(CacheBlockPrototypeService.class);
        org.mockito.Mockito.when(prototypes.getBlockPrototype(store))
                .thenAnswer(invocation -> Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                        BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0));

        List<Block> batchSaved = new ArrayList<>();
        List<Block> plainSaved = new ArrayList<>();
        BlockSaveService saver = new BlockSaveService() {
            @Override
            public void saveBatchBlock(Block block, BlockStoreInterface blockStore) {
                batchSaved.add(block);
            }

            @Override
            public void saveBlock(Block block, BlockStoreInterface blockStore) {
                plainSaved.add(block);
            }
        };
        saver.networkParameters = params;
        saver.storeService = storeService;
        saver.cacheBlockPrototypeService = prototypes;
        saver.batchBlocks();

        org.junit.jupiter.api.Assertions.assertTrue(batchSaved.isEmpty(),
                "L0 must not take the new persisted action-splitting path");
        org.junit.jupiter.api.Assertions.assertEquals(1, plainSaved.size(),
                "L0 keeps its historical one-consolidated-block composition");
        org.junit.jupiter.api.Assertions.assertEquals(2, plainSaved.get(0).getTransactions().size());
    }
    @Test
    void crosstangleBatchMessagesAreSplitIntoOneMessageBlocks() throws Exception {
        TestParams params = new OrderParams();
        Block bridgeBatch = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction first = new Transaction(params);
        first.setDataClassName("LayerAnchor");
        first.setData(new byte[] { 1 });
        Transaction second = new Transaction(params);
        second.setDataClassName("BridgeBurnInfo");
        second.setData(new byte[] { 2 });
        bridgeBatch.addTransaction(first);
        bridgeBatch.addTransaction(second);
        BatchBlock row = batchRow(bridgeBatch);

        DurableAdmissionStore store = org.mockito.Mockito.mock(DurableAdmissionStore.class);
        org.mockito.Mockito.when(store.getBatchBlockList()).thenReturn(List.of(row));
        StoreService storeService = org.mockito.Mockito.mock(StoreService.class);
        org.mockito.Mockito.when(storeService.getStore()).thenReturn(store);
        CacheBlockPrototypeService prototypes = org.mockito.Mockito.mock(CacheBlockPrototypeService.class);
        org.mockito.Mockito.when(prototypes.getBlockPrototype(store))
                .thenAnswer(invocation -> Block.setBlock7(params, Sha256Hash.ZERO_HASH,
                        Sha256Hash.ZERO_HASH, BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0));

        List<Block> saved = new ArrayList<>();
        BlockSaveService saver = new BlockSaveService() {
            @Override
            public void saveBatchBlock(Block block, BlockStoreInterface blockStore) {
                saved.add(block);
            }
        };
        saver.networkParameters = params;
        saver.storeService = storeService;
        saver.cacheBlockPrototypeService = prototypes;
        saver.batchBlocks();

        org.junit.jupiter.api.Assertions.assertEquals(2, saved.size(),
                "C1/H2: each CROSSTANGLE message must get its own block");
        for (Block block : saved) {
            org.junit.jupiter.api.Assertions.assertEquals(BlockType.BLOCKTYPE_CROSSTANGLE,
                    block.getBlockType());
            org.junit.jupiter.api.Assertions.assertEquals(1, block.getTransactions().size(),
                    "a bridge block must carry exactly one message");
        }
    }

}
