package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * C1 (2026-12-03 review): GHOST must not walk into a reward-chain child that
 * has not reached solidity. A beacon deferred because its proposer could not be
 * proven used to get a reward row (solid=1) and became the head, so honest
 * proposers then skipped the slot.
 */
class GhostSolidChildTest {

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private GhostService ghost() throws Exception {
        GhostService g = new GhostService();
        set(g, "networkParameters", TestParams.get());
        return g;
    }

    private static BlockEvaluation evaluation(Sha256Hash hash, long solid) {
        return BlockEvaluation.build(hash, 1, 1, 0, 0, solid, false);
    }

    @Test
    void aDeferredChildIsNotTheGhostHead() throws Exception {
        Sha256Hash root = Sha256Hash.of("root".getBytes());
        Sha256Hash child = Sha256Hash.of("deferred-child".getBytes());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getMaxConfirmedReward()).thenReturn(null);
        when(store.getPosState(anyString(), anyString())).thenReturn(null);
        when(store.getRewardChainChildren(root)).thenReturn(List.of(child));
        when(store.getRewardChainChildren(child)).thenReturn(List.of());
        when(store.getBlockEvaluationsByhashs(child)).thenReturn(evaluation(child, 1));

        assertEquals(root, ghost().executeGhost(root, store),
                "C1: an unsolid (solid=1) child must never become the GHOST head");
    }

    @Test
    void aSolidChildIsStillWalked() throws Exception {
        Sha256Hash root = Sha256Hash.of("root".getBytes());
        Sha256Hash child = Sha256Hash.of("solid-child".getBytes());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getMaxConfirmedReward()).thenReturn(null);
        when(store.getPosState(anyString(), anyString())).thenReturn(null);
        when(store.getRewardChainChildren(root)).thenReturn(List.of(child));
        when(store.getRewardChainChildren(child)).thenReturn(List.of());
        when(store.getBlockEvaluationsByhashs(any())).thenReturn(null);
        when(store.getBlockEvaluationsByhashs(child)).thenReturn(evaluation(child, 2));

        assertEquals(child, ghost().executeGhost(root, store),
                "a confirmed (solid=2) child remains a normal GHOST step");
    }
}
