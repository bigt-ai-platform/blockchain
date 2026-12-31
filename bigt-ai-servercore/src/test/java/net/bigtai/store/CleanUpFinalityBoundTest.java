package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Proxy;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.schedule.BlockPruneService;

/**
 * R7/R15: {@code BlockStoreService.cleanUpDo} must delete only below the
 * finalized checkpoint's R15 window, never relative to the confirmed tip.
 */
class CleanUpFinalityBoundTest {

    @Test
    void cleanupUsesTheFinalizedCheckpointWindowNotTheConfirmedTip() throws Exception {
        NetworkParameters params = TestParams.get();
        long keep = BlockPruneService.requiredKeepChainLength(params);
        long finalizedChainLength = keep + 1234L;
        TrackingStore tracking = new TrackingStore(finalizedChainLength, true);
        CasperService casper = mock(CasperService.class);
        CasperService.Checkpoint checkpoint = mock(CasperService.Checkpoint.class);
        when(checkpoint.getBlockHash()).thenReturn(Sha256Hash.of("finalized".getBytes()));
        when(casper.getLastFinalizedCheckpoint(any(), any(), anyLong(), anyLong())).thenReturn(checkpoint);

        BlockStoreService service = new BlockStoreService();
        service.networkParameters = params;
        service.casperServiceProvider = provider(casper);
        // The legacy confirmed-tip argument is retained only for compatibility.
        TXReward confirmedTip = mock(TXReward.class);
        when(confirmedTip.getChainLength()).thenReturn(1_000_000L);

        service.cleanUpDo(confirmedTip, tracking.proxy());

        assertEquals(1234L, tracking.prunedHistoryUtxo,
                "UTXO cleanup must use C.cl - W_confirmed, not the confirmed tip");
        assertTrue(tracking.closedOrdersBoundary == 1234L,
                "closed-order cleanup must use the same finalized window");
        assertEquals(4242L, tracking.closedOrdersTime,
                "closed-order time bound must come from the finalized checkpoint block");
    }

    @Test
    void cleanupDoesNothingBeforeFinalityLeavesTheKeepWindow() throws Exception {
        NetworkParameters params = TestParams.get();
        long keep = BlockPruneService.requiredKeepChainLength(params);
        TrackingStore tracking = new TrackingStore(keep - 1, true);
        CasperService casper = mock(CasperService.class);
        CasperService.Checkpoint checkpoint = mock(CasperService.Checkpoint.class);
        when(checkpoint.getBlockHash()).thenReturn(Sha256Hash.of("finalized".getBytes()));
        when(casper.getLastFinalizedCheckpoint(any(), any(), anyLong(), anyLong())).thenReturn(checkpoint);

        BlockStoreService service = new BlockStoreService();
        service.networkParameters = params;
        service.casperServiceProvider = provider(casper);
        service.cleanUpDo(null, tracking.proxy());

        assertFalse(tracking.cleanupCalled,
                "nothing may be deleted while C.cl - W_confirmed <= 0");
    }

    @Test
    void cleanupWithoutAFiniteFinalizedCheckpointDoesNothing() throws Exception {
        NetworkParameters params = TestParams.get();
        TrackingStore tracking = new TrackingStore(100_000L, true);
        CasperService casper = mock(CasperService.class);
        when(casper.getLastFinalizedCheckpoint(any(), any(), anyLong(), anyLong())).thenReturn(null);

        BlockStoreService service = new BlockStoreService();
        service.networkParameters = params;
        service.casperServiceProvider = provider(casper);
        service.cleanUpDo(null, tracking.proxy());

        assertFalse(tracking.cleanupCalled);
    }

    @Test
    void cleanUpDoesNotReadTheConfirmedTip() throws Exception {
        NetworkParameters params = TestParams.get();
        long keep = BlockPruneService.requiredKeepChainLength(params);
        TrackingStore tracking = new TrackingStore(keep + 10, true);
        CasperService casper = mock(CasperService.class);
        CasperService.Checkpoint checkpoint = mock(CasperService.Checkpoint.class);
        when(checkpoint.getBlockHash()).thenReturn(Sha256Hash.of("finalized".getBytes()));
        when(casper.getLastFinalizedCheckpoint(any(), any(), anyLong(), anyLong())).thenReturn(checkpoint);

        BlockStoreService service = new BlockStoreService();
        service.networkParameters = params;
        service.casperServiceProvider = provider(casper);
        service.cacheBlockService = mock(CacheBlockService.class);

        service.cleanUp(tracking.proxy());

        assertEquals(10L, tracking.prunedHistoryUtxo);
    }

    private static <T> ObjectProvider<T> provider(T value) {
        @SuppressWarnings("unchecked")
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    private static final class TrackingStore {
        private final long finalizedChainLength;
        private final boolean hasFinalizedBlock;
        private long prunedHistoryUtxo = -1L;
        private long closedOrdersBoundary = -1L;
        private long closedOrdersTime = -1L;
        private boolean cleanupCalled;

        TrackingStore(long finalizedChainLength, boolean hasFinalizedBlock) {
            this.finalizedChainLength = finalizedChainLength;
            this.hasFinalizedBlock = hasFinalizedBlock;
        }

        BlockStoreInterface proxy() {
            Block finalizedBlock = mock(Block.class);
            when(finalizedBlock.getTimeSeconds()).thenReturn(4242L);
            return (BlockStoreInterface) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "getRewardChainLength":
                                return finalizedChainLength;
                            case "get":
                                return hasFinalizedBlock ? finalizedBlock : null;
                            case "prunedHistoryUTXO":
                                cleanupCalled = true;
                                prunedHistoryUtxo = (Long) args[0];
                                return null;
                            case "prunedClosedOrders":
                                cleanupCalled = true;
                                closedOrdersTime = (Long) args[0];
                                closedOrdersBoundary = args.length > 1 ? (Long) args[1] : -1L;
                                return null;
                            case "toString":
                                return "cleanup-tracking-store";
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return proxy == args[0];
                            default:
                                if (method.getReturnType() == boolean.class) {
                                    return false;
                                }
                                if (method.getReturnType() == long.class) {
                                    return -1L;
                                }
                                return null;
                        }
                    });
        }
    }
}
