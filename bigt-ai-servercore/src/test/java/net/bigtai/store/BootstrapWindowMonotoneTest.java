package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * C-7 (2026-12-04 review): an exit or slash applied AFTER epoch E removed the
 * validator from E's active set too. Chain-derived finality at E then dropped
 * below 2/3 and the bootstrap window reopened on a chain that had already
 * finalized.
 *
 * <p>E's set is evaluated at E's own boundary, not at the current tip.
 */
class BootstrapWindowMonotoneTest {

    @Test
    void anOlderEpochIsBoundedByItsOwnBoundary() {
        assertEquals(63L, DatabaseFullBlockStore.activeSetPositionBound(100L, 1L, 32L),
                "epoch 1 runs through position 63; a transition at 33-63 still counts");
        assertEquals(31L, DatabaseFullBlockStore.activeSetPositionBound(100L, 0L, 32L),
                "epoch 0 ends at position 31; a later exit must not count here");
    }

    @Test
    void aTipInsideTheEpochKeepsTheTipBound() {
        assertEquals(20L, DatabaseFullBlockStore.activeSetPositionBound(20L, 1L, 32L));
        assertEquals(100L, DatabaseFullBlockStore.activeSetPositionBound(100L, -1L, 32L));
        assertEquals(100L, DatabaseFullBlockStore.activeSetPositionBound(100L, 3L, 0L));
        assertEquals(127L, DatabaseFullBlockStore.activeSetPositionBound(-1L, 3L, 32L));
    }
}
