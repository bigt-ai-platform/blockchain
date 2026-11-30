package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.ServiceVerifyReward;

/**
 * The branch-adoption transaction contract: every chain (L0 and ORDER) owns a
 * batch around a reconcile reorg and an explicit failed reconnect aborts it
 * instead of committing the old branch's unwind.
 */
class BlockStoreServiceBranchAdoptionTest {

    /** Core-only stand-in for an ORDER chain (core must not import the L1 params). */
    private static final class OrderParams extends TestParams {
        @Override
        public boolean orderSettlementChain() {
            return true;
        }
    }

    private ServiceVerifyReward verifier(ServiceVerifyReward.ReorgOutcome outcome) throws Exception {
        ServiceVerifyReward verifier = mock(ServiceVerifyReward.class);
        when(verifier.handleNewBestChainAttempt(any(), any(), any(), anyBoolean())).thenReturn(outcome);
        return verifier;
    }

    @Test
    void orderAdoptionAbortsTheOwnedBatchWhenReconnectFails() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.isDatabaseBatchWrite()).thenReturn(false);
        ServiceVerifyReward.ReorgOutcome outcome = new ServiceVerifyReward.ReorgOutcome(
                Sha256Hash.ZERO_HASH, ServiceVerifyReward.ReorgStatus.RECONNECT_FAILED);

        assertThrows(BlockStoreService.ReorgAbortedException.class,
                () -> BlockStoreService.adoptBranchInOwnedBatch(store, new OrderParams(),
                        verifier(outcome), null, List.of()));

        verify(store).beginDatabaseBatchWrite();
        verify(store).abortDatabaseBatchWrite();
        verify(store, never()).commitDatabaseBatchWrite();
    }

    @Test
    void connectEnclosingBatchReceivesTheReconnectFailureForItsOwnerToAbort() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        // saveChainConnected already owns the batch around connectRewardBlock.
        when(store.isDatabaseBatchWrite()).thenReturn(true);
        ServiceVerifyReward.ReorgOutcome outcome = new ServiceVerifyReward.ReorgOutcome(
                Sha256Hash.ZERO_HASH, ServiceVerifyReward.ReorgStatus.RECONNECT_FAILED);

        assertThrows(BlockStoreService.ReorgAbortedException.class,
                () -> BlockStoreService.adoptBranchInOwnedBatch(store, new OrderParams(),
                        verifier(outcome), null, List.of()));

        verify(store, never()).beginDatabaseBatchWrite();
        verify(store, never()).commitDatabaseBatchWrite();
        verify(store, never()).abortDatabaseBatchWrite();
    }

    @Test
    void deferredIsNotAnAdoption() {
        ServiceVerifyReward.ReorgOutcome deferred = ServiceVerifyReward.ReorgOutcome.DEFERRED;
        assertEquals(true, deferred.deferred());
        assertEquals(false, deferred.adopted());
        assertEquals(false, deferred.reconnectFailed());

        ServiceVerifyReward.ReorgOutcome adopted = new ServiceVerifyReward.ReorgOutcome(
                null, ServiceVerifyReward.ReorgStatus.ADOPTED);
        assertEquals(true, adopted.adopted());
        assertEquals(false, adopted.deferred());
    }

    @Test
    void retryableReorgAbortStaysQueuedAndInvalidWinnerIsQuarantined() {
        net.bigtai.server.service.GhostService ghost = mock(net.bigtai.server.service.GhostService.class);
        net.bigtai.exception.VerificationException retryable = BlockStoreService.reorgFailureForConnect(
                new BlockStoreService.ReorgAbortedException(null), ghost);
        assertTrue(retryable instanceof net.bigtai.exception.VerificationException.MissingDependencyException,
                "a valid winner whose dependency is missing must stay in the connect queue");
        verify(ghost, never()).rejectBlock(any());

        Sha256Hash invalid = Sha256Hash.of("invalid-winner".getBytes());
        net.bigtai.exception.VerificationException fatal = BlockStoreService.reorgFailureForConnect(
                new BlockStoreService.ReorgAbortedException(invalid), ghost);
        assertFalse(fatal instanceof net.bigtai.exception.VerificationException.MissingDependencyException,
                "an identified invalid winner must not be retried forever");
        verify(ghost).rejectBlock(invalid);
    }

    @Test
    void l0AdoptionOwnsABatchAndAbortsWhenTheReconnectFails() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.isDatabaseBatchWrite()).thenReturn(false);
        ServiceVerifyReward.ReorgOutcome outcome = new ServiceVerifyReward.ReorgOutcome(
                Sha256Hash.ZERO_HASH, ServiceVerifyReward.ReorgStatus.RECONNECT_FAILED);
        ServiceVerifyReward verifier = verifier(outcome);

        assertThrows(BlockStoreService.ReorgAbortedException.class,
                () -> BlockStoreService.adoptBranchInOwnedBatch(store, new TestParams(),
                        verifier, null, List.of()));

        // H-1: the L0 unwind must not be committed when the winner cannot
        // reconnect — a failed reconnect leaves the old head and its rows.
        verify(store).beginDatabaseBatchWrite();
        verify(store).abortDatabaseBatchWrite();
        verify(store, never()).commitDatabaseBatchWrite();
        // The reconnect walk must not commit part-way through the owned batch.
        verify(verifier).handleNewBestChainAttempt(any(), any(), any(), eq(true));
    }

    @Test
    void l0ConnectEnclosingBatchReceivesTheFailureForItsOwnerToAbort() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.isDatabaseBatchWrite()).thenReturn(true);
        ServiceVerifyReward.ReorgOutcome outcome = new ServiceVerifyReward.ReorgOutcome(
                Sha256Hash.ZERO_HASH, ServiceVerifyReward.ReorgStatus.RECONNECT_FAILED);

        assertThrows(BlockStoreService.ReorgAbortedException.class,
                () -> BlockStoreService.adoptBranchInOwnedBatch(store, new TestParams(),
                        verifier(outcome), null, List.of()));

        verify(store, never()).beginDatabaseBatchWrite();
        verify(store, never()).commitDatabaseBatchWrite();
        verify(store, never()).abortDatabaseBatchWrite();
    }

    @Test
    void l0AdoptionCommitsAndSettlesAfterCommit() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.isDatabaseBatchWrite()).thenReturn(false);
        java.util.concurrent.atomic.AtomicBoolean settled =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        ServiceVerifyReward.ReorgOutcome outcome = new ServiceVerifyReward.ReorgOutcome(
                null, ServiceVerifyReward.ReorgStatus.ADOPTED, () -> settled.set(true));

        ServiceVerifyReward.ReorgOutcome returned = BlockStoreService.adoptBranchInOwnedBatch(store,
                new TestParams(), verifier(outcome), null, List.of());

        assertEquals(outcome, returned);
        verify(store).beginDatabaseBatchWrite();
        verify(store).commitDatabaseBatchWrite();
        verify(store, never()).abortDatabaseBatchWrite();
        assertTrue(settled.get(), "mempool re-admission happens only after the commit");
    }
}
