package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.DurableAdmissionStore;

/**
 * The production pre-confirm veto branch must amend the persisted settlement
 * set itself. A unit test calling settlementReferenceVetoed directly would not
 * protect the wiring.
 */
class SettlementVetoConfirmationTest {

    private static final class Params extends TestParams {
        @Override
        public boolean orderSettlementChain() {
            return true;
        }
    }

    private static final class VetoHandler implements BlockTypeHandler {
        @Override
        public boolean checkPreConfirm(net.bigtai.server.service.base.handler.SolidityContext ctx) {
            return false;
        }
    }

    private ServiceBaseConfirmation unconfirmService(NetworkParameters params, RuntimeException failure) {
        return new ServiceBaseConfirmation(null, params, null, null) {
            @Override
            protected void confirm(BlockWrap blockWrap, HashSet<Sha256Hash> traversedBlockHashes, long chainlength,
                    boolean confirmation, BlockStoreInterface store) {
                throw failure;
            }

            @Override
            protected void connectTypeSpecificUTXOs(Block block, BlockStoreInterface blockStore) {
            }

            @Override
            protected void connectUTXOs(Block block, BlockStoreInterface blockStore) {
            }

            @Override
            protected void connectUTXOs(Block block, java.util.List<Transaction> transactions,
                    BlockStoreInterface blockStore) {
            }

            @Override
            public void calculateBlockOrderMatchingResult(Block block, BlockStoreInterface blockStore) {
            }
        };
    }

    @Test
    void unconfirmPropagatesAnL1RollbackDependency() throws Exception {
        // An L1 prediction rollback that cannot read one of its dependencies
        // must keep the block queued: it was abandoned halfway.
        ServiceBaseConfirmation service = unconfirmService(new Params(),
                new net.bigtai.exception.VerificationException.L1RollbackDependencyException("not readable yet"));
        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.exception.VerificationException.L1RollbackDependencyException.class,
                () -> service.unconfirm(mock(BlockWrap.class), new HashSet<>(), -1, mock(BlockStoreInterface.class)));
    }

    @Test
    void unconfirmPropagatesPlainMissingDependenciesOnEveryChain() throws Exception {
        // 2026-12-09 review (user-authorized): a plain missing dependency is not
        // "out of order, ignore it". It aborts the unwind so the half-reverted
        // state is not committed on this node only.
        ServiceBaseConfirmation service = unconfirmService(new Params(),
                new net.bigtai.exception.VerificationException.MissingDependencyException("out of order"));
        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.exception.VerificationException.MissingDependencyException.class,
                () -> service.unconfirm(mock(BlockWrap.class), new HashSet<>(), -1,
                        mock(BlockStoreInterface.class)));
    }

    @Test
    void aPreConfirmVetoRemovesTheBlockFromThePersistedSet() throws Exception {
        NetworkParameters params = new Params();
        ServiceVerifyReward service = new ServiceVerifyReward(null, params, null, null) {
            @Override
            public void evictTransactionsAndBlockEva(Block block, BlockStoreInterface store) {
            }
        };
        service.handlerRegistry().register(BlockType.BLOCKTYPE_USERDATA, new VetoHandler());

        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_USERDATA.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setData("vetoed".getBytes(StandardCharsets.UTF_8));
        block.addTransaction(tx);
        Sha256Hash vetoed = block.getHash();
        Sha256Hash keep = Sha256Hash.of("keep".getBytes(StandardCharsets.UTF_8));
        Sha256Hash beacon = Sha256Hash.of("beacon".getBytes(StandardCharsets.UTF_8));

        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        doAnswer(invocation -> {
            pos.put(invocation.getArgument(0) + "/" + invocation.getArgument(1), invocation.getArgument(2));
            return null;
        }).when(store).savePosState(any(), any(), any());
        when(store.getPosState(any(), any()))
                .thenAnswer(invocation -> pos.get(invocation.getArgument(0) + "/" + invocation.getArgument(1)));

        service.recordSettlementReferences(beacon, Set.of(vetoed, keep), store);
        service.beginSettlement(beacon);
        BlockWrap wrap = new BlockWrap(block,
                BlockEvaluation.build(vetoed, 0, -1, 0, 0, 0, false), params);
        service.confirmBlocksSorted(store, 10, Set.of(wrap), new HashSet<>());
        service.endSettlement();
        service.clearSettlementReferences(beacon);

        assertNull(service.settlementReferences(beacon), "in-memory context is gone");
        assertEquals(Set.of(keep), service.settlementReferences(beacon, store),
                "the production veto branch removed the block from the persisted set");
    }

    /**
     * A durable (ORDER) pre-confirm veto must also drop the block's publication
     * claim: the block can never confirm, so the sender's action is retryable
     * immediately rather than after the publication lease.
     */
    @Test
    void aDurablePreConfirmVetoInvalidatesItsPublicationClaim() throws Exception {
        NetworkParameters params = new Params();
        ServiceVerifyReward service = new ServiceVerifyReward(null, params, null, null) {
            @Override
            public void evictTransactionsAndBlockEva(Block block, BlockStoreInterface store) {
            }
        };
        service.handlerRegistry().register(BlockType.BLOCKTYPE_USERDATA, new VetoHandler());

        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_USERDATA.name(), 0, 0);
        block.addTransaction(new Transaction(params));
        BlockWrap wrap = new BlockWrap(block,
                BlockEvaluation.build(block.getHash(), 0, -1, 0, 0, 0, false), params);
        DurableAdmissionStore store = mock(DurableAdmissionStore.class);

        service.confirmBlocksSorted(store, 10, Set.of(wrap), new HashSet<>());

        org.mockito.Mockito.verify(store).releaseDurableReservations(block);
        org.mockito.Mockito.verify(store).invalidatePublishedActions(block);
    }

    private static ServiceBaseConfirmation noOpConfirmService(NetworkParameters params) {
        return new ServiceBaseConfirmation(null, params, null, null) {
            @Override
            protected void confirm(BlockWrap blockWrap, HashSet<Sha256Hash> traversedBlockHashes, long chainlength,
                    boolean confirmation, BlockStoreInterface store) {
            }

            @Override
            protected void connectUTXOs(Block block, BlockStoreInterface store) {
            }

            @Override
            protected void connectUTXOs(Block block, List<Transaction> transactions, BlockStoreInterface store) {
            }

            @Override
            protected void connectTypeSpecificUTXOs(Block block, BlockStoreInterface store) {
            }

            @Override
            public void checkSum(BlockStoreInterface store) {
            }
        };
    }

    private static BlockWrap wrap(NetworkParameters params, String seed) {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        block.addTransaction(new Transaction(params));
        return new BlockWrap(block, BlockEvaluation.build(block.getHash(), 0, -1, 0, 0, 0, false), params);
    }

    /**
     * A non-durable (L0) unwind keeps its historical per-block writes: no
     * enclosing database transaction and no admission-claim invalidation.
     */
    @Test
    void nonDurableUnwindDoesNotOpenATransaction() throws Exception {
        NetworkParameters params = new TestParams();
        ServiceBaseConfirmation service = noOpConfirmService(params);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        BlockWrap block = wrap(params, "l0");

        service.unconfirmBlocksSorted(store, Set.of(block), new HashSet<>());

        org.mockito.Mockito.verify(store, org.mockito.Mockito.never()).beginDatabaseBatchWrite();
        org.mockito.Mockito.verify(store, org.mockito.Mockito.never()).commitDatabaseBatchWrite();
        org.mockito.Mockito.verify(store, org.mockito.Mockito.never()).abortDatabaseBatchWrite();
    }

    /**
     * The ORDER store still unwinds every feature in one transaction and marks
     * the block's publication claims DROPPED.
     */
    @Test
    void durableUnwindIsAtomicAndInvalidatesItsClaims() throws Exception {
        NetworkParameters params = new Params();
        ServiceBaseConfirmation service = noOpConfirmService(params);
        java.util.concurrent.atomic.AtomicBoolean autoCommit = new java.util.concurrent.atomic.AtomicBoolean(true);
        DurableAdmissionStore store = trackingStore(autoCommit);
        BlockWrap block = wrap(params, "l1");

        service.unconfirmBlocksSorted(store, Set.of(block), new HashSet<>());

        org.mockito.Mockito.verify(store).beginDatabaseBatchWrite();
        org.mockito.Mockito.verify(store).commitDatabaseBatchWrite();
        org.mockito.Mockito.verify(store).invalidatePublishedActions(block.getBlock());
        org.mockito.Mockito.verify(store, org.mockito.Mockito.never()).abortDatabaseBatchWrite();
        org.mockito.Mockito.verify(store).defaultDatabaseBatchWrite();
        org.junit.jupiter.api.Assertions.assertTrue(autoCommit.get(),
                "the connection is back in auto-commit mode after the unwind commits");
    }

    /**
     * A plain missing dependency (not the L1-specific type) must abort the
     * single-transaction ORDER unwind instead of committing a half-finished
     * rollback.
     */
    @Test
    void durableUnwindAbortsOnPlainMissingDependencyAndResetsBatchMode() throws Exception {
        NetworkParameters params = new Params();
        ServiceBaseConfirmation service = unconfirmService(params,
                new net.bigtai.exception.VerificationException.MissingDependencyException("out of order"));
        java.util.concurrent.atomic.AtomicBoolean autoCommit = new java.util.concurrent.atomic.AtomicBoolean(true);
        DurableAdmissionStore store = trackingStore(autoCommit);
        BlockWrap block = wrap(params, "l1-missing");

        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.exception.VerificationException.MissingDependencyException.class,
                () -> service.unconfirmBlocksSorted(store, Set.of(block), new HashSet<>()));

        org.mockito.Mockito.verify(store).beginDatabaseBatchWrite();
        org.mockito.Mockito.verify(store).abortDatabaseBatchWrite();
        org.mockito.Mockito.verify(store, org.mockito.Mockito.never()).commitDatabaseBatchWrite();
        org.mockito.Mockito.verify(store, org.mockito.Mockito.never())
                .invalidatePublishedActions(any());
        org.mockito.Mockito.verify(store).defaultDatabaseBatchWrite();
        org.junit.jupiter.api.Assertions.assertTrue(autoCommit.get(),
                "the connection is back in auto-commit mode after the aborted unwind");
    }

    /**
     * Mock durable store that tracks the connection's auto-commit flag so the
     * test can assert the batch mode is reset, not merely that a method ran.
     */
    private static DurableAdmissionStore trackingStore(
            java.util.concurrent.atomic.AtomicBoolean autoCommit) throws Exception {
        DurableAdmissionStore store = mock(DurableAdmissionStore.class);
        when(store.isDatabaseBatchWrite()).thenAnswer(invocation -> !autoCommit.get());
        doAnswer(invocation -> {
            autoCommit.set(false);
            return null;
        }).when(store).beginDatabaseBatchWrite();
        doAnswer(invocation -> {
            autoCommit.set(true);
            return null;
        }).when(store).commitDatabaseBatchWrite();
        doAnswer(invocation -> {
            autoCommit.set(true);
            return null;
        }).when(store).abortDatabaseBatchWrite();
        doAnswer(invocation -> {
            autoCommit.set(true);
            return null;
        }).when(store).defaultDatabaseBatchWrite();
        return store;
    }
}
