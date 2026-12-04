package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.ChainStateLock;
import net.bigtai.server.service.base.ServiceVerifyReward;

/**
 * 2026-12-09 review: the finality monitor was released when
 * {@code handleNewBestChainAttempt} returned, before the reorg's batch
 * committed. A finality write could then interleave between the unwind and its
 * commit. The monitor must be held across the commit.
 */
class FinalityMonitorCommitOrderingTest {

    @Test
    void theOwnedReorgCommitHoldsTheChainStateMonitor() throws Exception {
        NetworkParameters params = TestParams.get();
        AtomicBoolean committedUnderLock = new AtomicBoolean(false);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.isDatabaseBatchWrite()).thenReturn(false);
        doAnswer(invocation -> {
            committedUnderLock.set(Thread.holdsLock(ChainStateLock.get()));
            return null;
        }).when(store).commitDatabaseBatchWrite();

        ServiceVerifyReward verifier = mock(ServiceVerifyReward.class);
        when(verifier.handleNewBestChainAttempt(any(), any(), anyList(), anyBoolean()))
                .thenReturn(null);

        Block candidate = Block.setBlock7(params, Sha256Hash.of("candidate".getBytes()),
                Sha256Hash.of("candidate".getBytes()), BlockType.BLOCKTYPE_BEACON.name(), 0, 0);

        BlockStoreService.adoptBranchInOwnedBatch(store, params, verifier, candidate, List.of());

        assertTrue(committedUnderLock.get(),
                "the reorg commit must run while the chain-state monitor is held");
    }
}
