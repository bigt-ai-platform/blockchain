package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * R2 (2026-12-04 review): the fork-choice validator-majority denominator used
 * THIS node's active-set count. Two nodes with different local tables then
 * required different majorities for the same pair of branches, so the same
 * branch could be adopted on one node and not the other. Votes from zero-weight
 * keys also raised the count.
 *
 * <p>The denominator is now the active set of the BRANCH at the common
 * position, counting only non-zero-weight keys.
 */
class ForkChoiceDenominatorDeterminismTest {

    @Test
    void theDenominatorComesFromTheBranchNotTheLocalTable() throws Exception {
        NetworkParameters params = TestParams.get();
        long spe = params.getSlotsPerEpoch();
        long len = 3 * spe + 1;
        Sha256Hash a = Sha256Hash.of("tip-a".getBytes());
        Sha256Hash b = Sha256Hash.of("tip-b".getBytes());

        List<StakeRecord> ancestry = new ArrayList<>();
        ancestry.add(record("one", 10));
        ancestry.add(record("zero", 0));
        ancestry.add(record("two", 20));

        BlockStoreInterface storeA = mock(BlockStoreInterface.class);
        when(storeA.getRewardChainLength(a)).thenReturn(len);
        when(storeA.getRewardChainLength(b)).thenReturn(len);
        when(storeA.getActiveStakeDepositsOnAncestry(anyLong(), any())).thenReturn(ancestry);

        BlockStoreInterface storeB = mock(BlockStoreInterface.class);
        when(storeB.getRewardChainLength(a)).thenReturn(len);
        when(storeB.getRewardChainLength(b)).thenReturn(len);
        when(storeB.getActiveStakeDepositsOnAncestry(anyLong(), any())).thenReturn(ancestry);
        // A different LOCAL table must not influence the answer.
        when(storeB.getActiveStakeDeposits(anyLong())).thenReturn(
                List.of(record("x", 1), record("y", 1), record("z", 1), record("w", 1), record("v", 1)));

        BlockStoreService service = new BlockStoreService();
        set(service, "networkParameters", params);

        long da = service.forkChoiceDenominator(storeA, a, b);
        long db = service.forkChoiceDenominator(storeB, a, b);

        assertEquals(2L, da, "only non-zero-weight branch keys count");
        assertEquals(da, db, "two stores must return the same threshold for the same branches");
        verify(storeA, never()).getActiveStakeDeposits(anyLong());
        verify(storeB, never()).getActiveStakeDeposits(anyLong());
    }

    @Test
    void anUnreadableBranchDefersInsteadOfUsingALocalCount() throws Exception {
        NetworkParameters params = TestParams.get();
        Sha256Hash a = Sha256Hash.of("a".getBytes());
        Sha256Hash b = Sha256Hash.of("b".getBytes());
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getRewardChainLength(any())).thenThrow(new net.bigtai.exception.BlockStoreException("down"));

        BlockStoreService service = new BlockStoreService();
        set(service, "networkParameters", params);

        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.server.data.TransientCheckException.class,
                () -> service.forkChoiceDenominator(store, a, b),
                "an unreadable branch must defer, not fall back to the local table");
    }

    private static StakeRecord record(String seed, long amount) {
        StakeRecord r = new StakeRecord();
        r.setPubkey(seed.getBytes());
        r.setAmount(BigInteger.valueOf(amount));
        return r;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
