package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.store.BlockStoreInterface;

/**
 * H7 (2026-12-03 review): a value-real (v3) leak already replaced the bond
 * rows, so the ancestry stake read includes the reduction. Re-applying the
 * delta made the live and ancestry finality totals disagree.
 */
class LeakRecordDomainTest {

    @Test
    void aV3RecordIsValueRealAndAV2RecordIsNot() {
        assertTrue(CasperService.isValueRealLeakRecord("v3:100:90:10".getBytes(StandardCharsets.UTF_8)));
        assertFalse(CasperService.isValueRealLeakRecord("v2:100:90:10".getBytes(StandardCharsets.UTF_8)));
        assertFalse(CasperService.isValueRealLeakRecord(null));
    }

    @Test
    void aValueRealDeltaIsNotSubtractedFromTheAncestryStakeAgain() throws Exception {
        byte[] pubkey = new byte[] { 7, 7, 7 };
        StakeRecord record = new StakeRecord(pubkey, BigInteger.valueOf(100), pubkey);
        record.setActivatedEpoch(0);
        Sha256Hash checkpoint = Sha256Hash.of("checkpoint".getBytes());
        String deltaKey = "delta_5_" + net.bigtai.core.Utils.HEX.encode(pubkey);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getActiveStakeDepositsOnAncestry(5L, checkpoint))
                .thenReturn(new ArrayList<>(List.of(record)));
        when(store.getPosStateKeysByServicePrefix(net.bigtai.server.service.CasperService.LEAK_SERVICE,
                "delta_")).thenReturn(java.util.Set.of(deltaKey));
        when(store.getPosState(net.bigtai.server.service.CasperService.LEAK_SERVICE, deltaKey))
                .thenReturn("v3:100:90:10".getBytes(StandardCharsets.UTF_8));
        when(store.getPosState(net.bigtai.server.service.CasperService.LEAK_SERVICE, "leakb_5"))
                .thenReturn(checkpoint.getBytes());

        Method m = net.bigtai.server.service.CasperService.class.getDeclaredMethod("checkpointStakeSet",
                BlockStoreInterface.class, long.class, Sha256Hash.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<StakeRecord> set = (List<StakeRecord>) m.invoke(new CasperService(), store, 5L, checkpoint);

        assertEquals(0, set.get(0).getAmount().compareTo(BigInteger.valueOf(100)),
                "H7: a v3 leak must not be subtracted a second time");
    }

    @Test
    void aWeightOnlyLeakIsStillSubtracted() throws Exception {
        byte[] pubkey = new byte[] { 8, 8, 8 };
        StakeRecord record = new StakeRecord(pubkey, BigInteger.valueOf(100), pubkey);
        record.setActivatedEpoch(0);
        Sha256Hash checkpoint = Sha256Hash.of("checkpoint2".getBytes());
        String deltaKey = "delta_5_" + net.bigtai.core.Utils.HEX.encode(pubkey);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getActiveStakeDepositsOnAncestry(5L, checkpoint))
                .thenReturn(new ArrayList<>(List.of(record)));
        when(store.getPosStateKeysByServicePrefix(net.bigtai.server.service.CasperService.LEAK_SERVICE,
                "delta_")).thenReturn(java.util.Set.of(deltaKey));
        when(store.getPosState(net.bigtai.server.service.CasperService.LEAK_SERVICE, deltaKey))
                .thenReturn("v2:100:90:10".getBytes(StandardCharsets.UTF_8));
        when(store.getPosState(net.bigtai.server.service.CasperService.LEAK_SERVICE, "leakb_5"))
                .thenReturn(checkpoint.getBytes());

        Method m = net.bigtai.server.service.CasperService.class.getDeclaredMethod("checkpointStakeSet",
                BlockStoreInterface.class, long.class, Sha256Hash.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<StakeRecord> set = (List<StakeRecord>) m.invoke(new CasperService(), store, 5L, checkpoint);

        assertEquals(0, set.get(0).getAmount().compareTo(BigInteger.valueOf(90)),
                "a weight-only leak (no bond swap) still has to be applied here");
    }
}
