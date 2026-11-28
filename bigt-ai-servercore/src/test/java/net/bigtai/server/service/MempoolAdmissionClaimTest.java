package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.DurableAdmissionStore;
import net.bigtai.store.DurableAdmissionStore.ActionAdmissionClaim;

/**
 * Publication ownership for L1 actions. A claim that is PUBLISHED by a block
 * whose confirmation never happened must not block a client retry forever; a
 * claim whose block is still live must never be re-admitted.
 */
class MempoolAdmissionClaimTest {

    /** ORDER deployment: durable claims and the MICRO/DURABLE arbitration. */
    private static final class OrderParams extends TestParams {
        @Override
        public boolean orderSettlementChain() {
            return true;
        }
    }

    private static MempoolService mempool(BlockStoreInterface store) throws Exception {
        MempoolService mempool = new MempoolService();
        setField(mempool, "networkParameters", new OrderParams());
        StoreService storeService = mock(StoreService.class);
        when(storeService.getStore()).thenReturn(store);
        setField(mempool, "storeService", storeService);
        return mempool;
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = MempoolService.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    @Test
    void aStalePublishedClaimIsRetakenAndTheRetryIsAdmitted() throws Exception {
        DurableAdmissionStore store = mock(DurableAdmissionStore.class);
        when(store.claimActionAdmission(any(), eq("MICRO")))
                .thenReturn(new ActionAdmissionClaim("PUBLISHED", false, 0L))
                .thenReturn(new ActionAdmissionClaim("MICRO", true, 1L));
        when(store.reclaimStalePublishedAction(any(), eq("MICRO"),
                eq(MempoolService.PUBLISHED_CLAIM_LEASE_MS))).thenReturn(true);

        MempoolService mempool = mempool(store);
        mempool.submitTransaction(new Transaction(new OrderParams()));

        assertEquals(1, mempool.size(),
                "a retry after the publishing block was dropped must be admitted again");
        verify(store).reclaimStalePublishedAction(any(Sha256Hash.class), eq("MICRO"),
                eq(MempoolService.PUBLISHED_CLAIM_LEASE_MS));
    }

    @Test
    void aLivePublishedClaimStillRefusesADuplicate() throws Exception {
        DurableAdmissionStore store = mock(DurableAdmissionStore.class);
        when(store.claimActionAdmission(any(), eq("MICRO")))
                .thenReturn(new ActionAdmissionClaim("PUBLISHED", false, 0L));
        when(store.reclaimStalePublishedAction(any(), eq("MICRO"), eq(
                MempoolService.PUBLISHED_CLAIM_LEASE_MS))).thenReturn(false);

        MempoolService mempool = mempool(store);
        mempool.submitTransaction(new Transaction(new OrderParams()));

        assertEquals(0, mempool.size(),
                "an action whose publishing block is live/confirmed must never be admitted twice");
        verify(store, never()).resetActionAdmission(any());
    }

    @Test
    void aRetakenPublishedClaimReportsNewOwnership() throws Exception {
        DurableAdmissionStore store = mock(DurableAdmissionStore.class);
        when(store.claimActionAdmission(any(), eq("DURABLE")))
                .thenReturn(new ActionAdmissionClaim("PUBLISHED", false, 0L))
                .thenReturn(new ActionAdmissionClaim("DURABLE", false, 1L));
        when(store.reclaimStalePublishedAction(any(), eq("DURABLE"),
                eq(MempoolService.PUBLISHED_CLAIM_LEASE_MS))).thenReturn(true);

        ActionAdmissionClaim claim = MempoolService.claimAction(store, Sha256Hash.of(new byte[] { 2 }),
                "DURABLE");

        assertEquals("DURABLE", claim.owner());
        assertTrue(claim.newlyAcquired(),
                "a reclaimed claim must be reported as newly owned or the durable caller "
                        + "acknowledges a re-admission without inserting a queue row");
    }

    @Test
    void aDroppedClaimIsRetakenImmediately() throws Exception {
        DurableAdmissionStore store = mock(DurableAdmissionStore.class);
        when(store.claimActionAdmission(any(), eq("MICRO")))
                .thenReturn(new ActionAdmissionClaim("DROPPED", false, 0L))
                .thenReturn(new ActionAdmissionClaim("MICRO", false, 1L));
        // A rollback already invalidated the claim, so the retry must not be
        // gated by the publication lease.
        when(store.reclaimStalePublishedAction(any(), eq("MICRO"), eq(0L))).thenReturn(true);

        ActionAdmissionClaim claim = MempoolService.claimAction(store, Sha256Hash.of(new byte[] { 3 }),
                "MICRO");
        assertEquals("MICRO", claim.owner());
        assertTrue(claim.newlyAcquired(),
                "an action whose publishing block was unconfirmed must be retryable immediately");
        verify(store).reclaimStalePublishedAction(any(Sha256Hash.class), eq("MICRO"), eq(0L));
        verify(store, never()).reclaimStalePublishedAction(any(Sha256Hash.class), eq("MICRO"),
                eq(MempoolService.PUBLISHED_CLAIM_LEASE_MS));
    }

    @Test
    void aClaimWithoutAnObservedRowIsNeverReportedAsOwned() throws Exception {
        DurableAdmissionStore store = mock(DurableAdmissionStore.class);
        // The store refuses to invent ownership: it reports the persisted owner.
        when(store.claimActionAdmission(any(), eq("MICRO")))
                .thenReturn(new ActionAdmissionClaim("MICRO", true, 1L));

        ActionAdmissionClaim claim = MempoolService.claimAction(store, Sha256Hash.of(new byte[] { 1 }),
                "MICRO");
        assertTrue(claim.newlyAcquired());
        assertEquals("MICRO", claim.owner());
        // No PUBLISHED row exists, so no retake is attempted.
        verify(store, never()).reclaimStalePublishedAction(any(), any(), org.mockito.ArgumentMatchers.anyLong());
    }
}
