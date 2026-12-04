package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.GhostService;

/**
 * 2026-12-09 review: the reconcile sweep caught every exception and logged it,
 * so a lost chain-lock lease (the M-2 abort) never escaped to the caller. The
 * pass could keep writing after another driver owned the chain.
 */
class ReconcileLockLossTest {

    @Test
    void aLostLeaseDuringReconcileIsPropagated() throws Exception {
        BlockStoreService service = new BlockStoreService();
        service.ghostServiceProvider = provider(mock(GhostService.class));
        service.casperServiceProvider = provider(mock(CasperService.class));

        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.getMaxConfirmedReward(any()))
                .thenThrow(new BlockStoreService.ChainLockLostException("reaped"));
        service.cacheBlockService = cache;

        Method sweep = BlockStoreService.class.getDeclaredMethod("reconcileParallelBranchesDo",
                BlockStoreInterface.class);
        sweep.setAccessible(true);

        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> sweep.invoke(service, mock(BlockStoreInterface.class)),
                "a lost lease must abort the reconcile pass, not be logged away");
        assertInstanceOf(BlockStoreService.ChainLockLostException.class, thrown.getCause());
    }

    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
