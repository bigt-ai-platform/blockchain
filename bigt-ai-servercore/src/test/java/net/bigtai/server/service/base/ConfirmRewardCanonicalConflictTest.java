package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;

/**
 * C4 (2026-12-07 review): a sibling confirm at an already-confirmed
 * chainlength must be refused BEFORE the previous reward is marked spent.
 * This pins the writer order; the DB test pins the schema and the real
 * reorg path.
 */
class ConfirmRewardCanonicalConflictTest {

    @Test
    void aSiblingConfirmWritesNothing() throws Exception {
        NetworkParameters params = TestParams.get();
        Sha256Hash hash = Sha256Hash.of("candidate".getBytes());
        Block block = mock(Block.class);
        when(block.getHash()).thenReturn(hash);
        BlockWrap wrap = mock(BlockWrap.class);
        when(wrap.getBlock()).thenReturn(block);

        TXReward existing = new TXReward();
        existing.setBlockHash(Sha256Hash.of("already-confirmed".getBytes()));
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getRewardChainLength(hash)).thenReturn(7L);
        when(store.getRewardConfirmedAtHeight(7L)).thenReturn(existing);

        ServiceBaseConfirmation service = new TestService(params);
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> service.confirmReward(wrap, true, store),
                "a sibling at the canonical position is a retryable deferral");

        verify(store, never()).updateRewardSpent(any(), anyBoolean(), any());
        verify(store, never()).updateRewardConfirmed(any(), anyBoolean());
    }

    private static final class TestService extends ServiceBaseConfirmation {
        TestService(NetworkParameters params) {
            super(new ServerConfiguration(), params, new CacheBlockService(), new ObjectMapper());
        }

        @Override
        protected void connectTypeSpecificUTXOs(Block block, BlockStoreInterface store) {
        }

        @Override
        protected void connectUTXOs(Block block, BlockStoreInterface store) {
        }

        @Override
        protected void connectUTXOs(Block block, List<Transaction> transactions,
                BlockStoreInterface store) {
        }

        @Override
        public void calculateBlockOrderMatchingResult(Block block, BlockStoreInterface store) {
        }
    }
}
