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
 * C1 (2026-12-03 review) + H1 (2026-12-04 review). The durable "proposer
 * proven" marker is the reward-chain row, not the solidity flag: a beacon
 * deferred for an unproven proposer gets no row, while every legitimate
 * unconfirmed side branch is stored with solid=1 and must stay visible to fork
 * choice.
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
    void anUnconfirmedSideBranchWithARewardRowIsWalked() throws Exception {
        Sha256Hash root = Sha256Hash.of("root".getBytes());
        Sha256Hash child = Sha256Hash.of("side-branch-child".getBytes());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getMaxConfirmedReward()).thenReturn(null);
        when(store.getPosState(anyString(), anyString())).thenReturn(null);
        when(store.getRewardChainChildren(root)).thenReturn(List.of(child));
        when(store.getRewardChainChildren(child)).thenReturn(List.of());
        when(store.getBlockEvaluationsByhashs(child)).thenReturn(evaluation(child, 1));

        assertEquals(child, ghost().executeGhost(root, store),
                "H1: solid=1 is normal for an unconfirmed side branch and must not hide it");
    }

    @Test
    void aBeaconWithoutARewardRowIsNotAChild() throws Exception {
        Sha256Hash root = Sha256Hash.of("root".getBytes());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getMaxConfirmedReward()).thenReturn(null);
        when(store.getPosState(anyString(), anyString())).thenReturn(null);
        // An unproven-proposer beacon has no reward row, so the reward-chain
        // child query returns nothing for it.
        when(store.getRewardChainChildren(root)).thenReturn(List.of());

        assertEquals(root, ghost().executeGhost(root, store));
    }

    @Test
    void anInvalidChildIsNeverAWalkedHead() throws Exception {
        Sha256Hash root = Sha256Hash.of("root".getBytes());
        Sha256Hash invalid = Sha256Hash.of("invalid-child".getBytes());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getMaxConfirmedReward()).thenReturn(null);
        when(store.getPosState(anyString(), anyString())).thenReturn(null);
        when(store.getRewardChainChildren(root)).thenReturn(List.of(invalid));
        when(store.getRewardChainChildren(invalid)).thenReturn(List.of());
        when(store.getBlockEvaluationsByhashs(invalid)).thenReturn(evaluation(invalid, -1));

        assertEquals(root, ghost().executeGhost(root, store),
                "C3: a proven Invalid (solid<0) beacon is excluded from GHOST");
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
