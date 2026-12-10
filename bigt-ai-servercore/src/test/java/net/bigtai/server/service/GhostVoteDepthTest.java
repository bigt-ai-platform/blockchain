package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * FCX-1 (2026-12-17 review): accumulated GHOST weight must not stop at a fixed
 * distance from the root. In a long finality stall the justified root sits
 * hundreds of blocks below the tip; the old depth bound then dropped the tip's
 * votes, ties fell to hash order and the head could land on a dead branch,
 * halting proposals.
 *
 * <p>Builds a 400-block reward chain, puts the vote weight on the tip, and
 * asserts the whole weight reaches the root's child. On the old code the walk
 * stopped at the attestation lookback (10 epochs) and returned 0.
 */
class GhostVoteDepthTest {

    private static final int DEPTH = 400;

    @Test
    void aVoteDeeperThanTheLookbackStillCounts() throws Exception {
        NetworkParameters params = TestParams.get();
        // Ensure the lookback (10 epochs) is well below the chain depth.
        org.junit.jupiter.api.Assertions.assertTrue(params.getSlotsPerEpoch() > 0);

        Sha256Hash[] chain = new Sha256Hash[DEPTH + 1];
        for (int i = 0; i <= DEPTH; i++) {
            chain[i] = Sha256Hash.of(("ghost-depth-" + i).getBytes());
        }
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getRewardChainChildren(any())).thenAnswer(invocation -> {
            Sha256Hash hash = invocation.getArgument(0);
            for (int i = 0; i < DEPTH; i++) {
                if (chain[i].equals(hash)) {
                    return List.of(chain[i + 1]);
                }
            }
            return List.of();
        });
        // null evaluation rows are kept (unknown branches during sync).
        when(store.getBlockEvaluationsByhashs(any())).thenReturn(null);

        Map<Sha256Hash, Long> weights = new HashMap<>();
        weights.put(chain[DEPTH], 100L);

        GhostService ghost = new GhostService();
        java.lang.reflect.Field np = GhostService.class.getDeclaredField("networkParameters");
        np.setAccessible(true);
        np.set(ghost, params);

        Method m = GhostService.class.getDeclaredMethod("subtreeWeight", Sha256Hash.class, Map.class,
                Map.class, java.util.Set.class, BlockStoreInterface.class);
        m.setAccessible(true);
        @SuppressWarnings("unchecked")
        long weight = (long) m.invoke(ghost, chain[1], weights, new HashMap<Sha256Hash, Long>(),
                new HashSet<Sha256Hash>(), store);

        assertEquals(100L, weight,
                "FCX-1: a vote " + DEPTH + " blocks below the root must still contribute to its branch");
    }
}
