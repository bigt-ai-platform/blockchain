package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * F5 (2026-12-05 review): adopting a peer's finalized anchor writes a
 * checkpoint and is reachable from the slot tick. It must serialise on the
 * shared chain-state monitor, not only on the CasperService instance, or it can
 * race a reorg that is changing the same checkpoint rows.
 */
class FinalizedAnchorChainLockTest {

    @Test
    void attestationTargetDoesNotWaitForTheChainStateMonitor() throws Exception {
        CasperService casper = new CasperService();
        java.lang.reflect.Field params = CasperService.class.getDeclaredField("networkParameters");
        params.setAccessible(true);
        params.set(casper, TestParams.get());
        java.lang.reflect.Field cps = CasperService.class.getDeclaredField("checkpoints");
        cps.setAccessible(true);
        @SuppressWarnings("unchecked")
        java.util.concurrent.ConcurrentHashMap<Long, CasperService.Checkpoint> checkpoints =
                (java.util.concurrent.ConcurrentHashMap<Long, CasperService.Checkpoint>) cps.get(casper);
        checkpoints.put(0L, new CasperService.Checkpoint(Sha256Hash.of("genesis".getBytes()), 0L));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        java.util.concurrent.ExecutorService pool =
                java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            synchronized (ChainStateLock.get()) {
                java.util.concurrent.Future<CasperService.Checkpoint> future = pool.submit(
                        () -> casper.attestationCheckpoint(0L, store));
                CasperService.Checkpoint cp = future.get(2, TimeUnit.SECONDS);
                assertTrue(cp != null && cp.getEpoch() == 0,
                        "R6: the attestation duty must not block behind a reorg holding the monitor");
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void anUncachedButDerivableChainEpochTargetIsCanonical() {
        CasperService casper = org.mockito.Mockito.spy(new CasperService());
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Sha256Hash boundary = Sha256Hash.of("boundary-3".getBytes());
        org.mockito.Mockito.doReturn(boundary).when(casper).epochBoundaryHash(3L, store);

        assertFalse(casper.isCanonicalCheckpoint(3L, boundary),
                "precondition: the read-only duty path leaves epoch 3 uncached");
        assertTrue(casper.isCanonicalCheckpoint(3L, boundary, store),
                "FIN-1: the duty must attest the chain-derived boundary without a cache entry");
        assertFalse(casper.isCanonicalCheckpoint(3L, Sha256Hash.of("other".getBytes()), store),
                "a hash that is not the derived boundary stays non-canonical");

        org.mockito.Mockito.doReturn(null).when(casper).epochBoundaryHash(4L, store);
        assertFalse(casper.isCanonicalCheckpoint(4L, boundary, store),
                "a non-derivable boundary is not canonical");
    }

    @Test
    void adoptionWaitsForTheSharedChainStateMonitor() throws Exception {
        CasperService casper = new CasperService();
        java.lang.reflect.Field params = CasperService.class.getDeclaredField("networkParameters");
        params.setAccessible(true);
        params.set(casper, TestParams.get());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        AtomicBoolean finished = new AtomicBoolean(false);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);

        Thread adopter = new Thread(() -> {
            started.countDown();
            try {
                casper.adoptFinalizedAnchor(7L, Sha256Hash.of("anchor".getBytes()), store);
            } finally {
                finished.set(true);
            }
        });

        synchronized (ChainStateLock.get()) {
            adopter.start();
            assertTrue(started.await(5, TimeUnit.SECONDS), "the adopting thread must start");
            Thread.sleep(100);
            assertFalse(finished.get(),
                    "adoption must block while another writer holds the chain-state monitor");
            release.countDown();
        }
        assertTrue(release.await(5, TimeUnit.SECONDS));
        adopter.join(5_000);
        assertTrue(finished.get(), "adoption proceeds once the monitor is released");
    }
}
