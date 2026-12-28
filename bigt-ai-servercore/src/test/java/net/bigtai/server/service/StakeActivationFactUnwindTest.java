package net.bigtai.server.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.store.BlockStoreInterface;

/**
 * C6 (2026-12-15 review): a STAKE block's activation fact is shared by every
 * beacon that confirms it. Unwinding one beacon must not delete the fact while
 * another confirmation still applies it.
 */
class StakeActivationFactUnwindTest {

    @Test
    void theFactSurvivesWhenAnotherBeaconStillConfirmsTheStake() throws Exception {
        Sha256Hash stake = Sha256Hash.of("stake".getBytes());
        Sha256Hash beacon1 = Sha256Hash.of("beacon-1".getBytes());
        Sha256Hash beacon2 = Sha256Hash.of("beacon-2".getBytes());
        String stakeHash = stake.toString();

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosStateKeysByServicePrefix(eq(StakeService.STAKE_CONFIRMATION_SERVICE), eq("")))
                .thenReturn(Set.of(stakeHash + ":" + beacon1, stakeHash + ":" + beacon2));
        when(store.getPosStateByServicePrefix(eq(StakeService.STAKE_CONFIRMATION_SERVICE),
                eq(stakeHash + ":")))
                .thenReturn(Map.of(stakeHash + ":" + beacon2, new byte[] { 1 }));
        when(store.getPosState(eq(StakeService.STAKE_CONFIRMATION_SERVICE), eq(stakeHash)))
                .thenReturn(null);
        when(store.getRewardChainLength(any())).thenReturn(-1L);

        StakeService.clearStakeConfirmationsForBeacon(beacon1, store);

        verify(store).deletePosState(StakeService.STAKE_CONFIRMATION_SERVICE, stakeHash + ":" + beacon1);
        verify(store, never()).deletePosState(eq(StakeService.STAKE_ACTIVATION_SERVICE), anyString());
    }

    @Test
    void theFactIsDroppedWithTheLastConfirmation() throws Exception {
        Sha256Hash stake = Sha256Hash.of("only-stake".getBytes());
        Sha256Hash beacon = Sha256Hash.of("only-beacon".getBytes());
        String stakeHash = stake.toString();

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosStateKeysByServicePrefix(eq(StakeService.STAKE_CONFIRMATION_SERVICE), eq("")))
                .thenReturn(Set.of(stakeHash + ":" + beacon));
        when(store.getPosStateByServicePrefix(eq(StakeService.STAKE_CONFIRMATION_SERVICE),
                eq(stakeHash + ":")))
                .thenReturn(Map.of());
        when(store.getPosState(eq(StakeService.STAKE_CONFIRMATION_SERVICE), eq(stakeHash)))
                .thenReturn(null);
        when(store.getRewardChainLength(any())).thenReturn(-1L);

        StakeService.clearStakeConfirmationsForBeacon(beacon, store);

        verify(store).deletePosState(StakeService.STAKE_ACTIVATION_SERVICE, stakeHash);
    }
}
