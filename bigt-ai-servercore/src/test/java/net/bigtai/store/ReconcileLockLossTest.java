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

    /**
     * FC-4 (2026-12-05 review): a failure that escapes the owned batch (an
     * unwind TransientCheckException, a store error) must back the candidate off
     * and advance the seed, like a ReorgAbortedException, instead of re-running
     * the same failing unwind first on every pass.
     */
    @Test
    void aFailureOutsideTheOwnedBatchBacksOffAndAdvancesTheSeed() throws Exception {
        BlockStoreService service = new BlockStoreService();
        net.bigtai.core.Sha256Hash candidate = net.bigtai.core.Sha256Hash.of("candidate".getBytes());
        set(service, "reconcileInFlightCandidate", candidate);
        set(service, "reconcileInFlightNextOffset", 3);

        service.backOffInFlightReconcileCandidate(
                new net.bigtai.server.data.TransientCheckException("unwind leak revert failed"));

        java.lang.reflect.Field backoff = BlockStoreService.class.getDeclaredField("reconcileBackoffUntil");
        backoff.setAccessible(true);
        java.util.Map<?, ?> until = (java.util.Map<?, ?>) backoff.get(service);
        org.junit.jupiter.api.Assertions.assertTrue(until.containsKey(candidate),
                "the failing candidate must be backed off");
        java.lang.reflect.Field offset = BlockStoreService.class.getDeclaredField("reconcileSeedOffset");
        offset.setAccessible(true);
        org.junit.jupiter.api.Assertions.assertEquals(3, offset.getInt(service),
                "the next pass must start after the failing seed");
    }

    private static void set(Object target, String name, Object value) throws Exception {
        java.lang.reflect.Field f = BlockStoreService.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
