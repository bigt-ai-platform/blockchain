package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;

/**
 * R3 (2026-12-04 review): the connect path switched branches on this node's own
 * GHOST view without the reverse check reconcile performs. Two nodes could each
 * adopt the other's tip on the next arrival and flip back and forth.
 *
 * <p>The switch is now a symmetric decision: adopt only when the candidate wins
 * and the current tip does not; a cycle is broken by deterministic hash order.
 */
class ConnectPathGhostOscillationTest {

    private final Sha256Hash a = Sha256Hash.of("branch-a".getBytes());
    private final Sha256Hash b = Sha256Hash.of("branch-b".getBytes());

    @Test
    void aOneSidedWinAdoptsAndTheReverseViewRefuses() {
        assertTrue(BlockStoreService.symmetricPreference(true, false, b, a));
        assertFalse(BlockStoreService.symmetricPreference(false, true, a, b),
                "the other side must reach the opposite decision");
    }

    @Test
    void aCycleIsBrokenByDeterministicHashOrder() {
        boolean adoptB = BlockStoreService.symmetricPreference(true, true, b, a);
        boolean adoptA = BlockStoreService.symmetricPreference(true, true, a, b);
        assertFalse(adoptB == adoptA, "a cycle must not adopt both branches");
        assertEquals(b.toString().compareTo(a.toString()) < 0, adoptB);
    }

    @Test
    void neitherSideWinsKeepsTheCurrentBranch() {
        assertFalse(BlockStoreService.symmetricPreference(false, false, b, a));
        assertFalse(BlockStoreService.symmetricPreference(false, true, b, a));
    }
}
