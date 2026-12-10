package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeBond;
import net.bigtai.store.BlockStoreInterface;

/**
 * STK-N30 (2026-12-16 review): a withdrawal records a global, final burn
 * (ZERO_HASH) and no slash may claim it. A legacy bond with no recorded burner
 * is likewise not owned by a slash.
 */
class StakeBondBurnOwnershipTest {

    @Test
    void aWithdrawalBurnIsNeverOwnedByASlash() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getStakeBondBurns(any(), any(), anyLong())).thenReturn(java.util.List.of());
        StakeBond bond = bond();
        bond.setBurnedAt(5L);
        bond.setBurnedBy(Sha256Hash.ZERO_HASH);

        assertFalse(StakeService.burnOwnedByContainer(bond, Sha256Hash.of("slash".getBytes()), store),
                "a withdrawal is final and cannot be seized by a slash");
    }

    @Test
    void aBondWithNoRecordedBurnerIsNotOwnedByASlash() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getStakeBondBurns(any(), any(), anyLong())).thenReturn(java.util.List.of());
        StakeBond bond = bond();
        bond.setBurnedAt(5L);
        bond.setBurnedBy(null);

        assertFalse(StakeService.burnOwnedByContainer(bond, Sha256Hash.of("slash".getBytes()), store),
                "an unattributed burn is never owned by a slash");
    }

    @Test
    void theSameSlashMayRetryItsOwnBurn() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Sha256Hash slash = Sha256Hash.of("slash".getBytes());
        when(store.getStakeBondBurns(any(), any(), anyLong())).thenReturn(java.util.List.of(slash));
        StakeBond bond = bond();
        bond.setBurnedAt(5L);
        bond.setBurnedBy(slash);

        assertTrue(StakeService.burnOwnedByContainer(bond, slash, store));
    }

    private static StakeBond bond() {
        return new StakeBond(Sha256Hash.of("stake".getBytes()), Sha256Hash.of("tx".getBytes()), 0,
                new byte[] { 1 }, BigInteger.TEN, 0);
    }
}
