package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.store.BlockStoreInterface;

/**
 * K12 (2026-12-02 review): two Spring contexts in one JVM must not share the
 * equivocation registry. Before this fix the maps were JVM-static, so a
 * conflict observed by store A condemned the same validator on store B even
 * though B's chain had never seen the second target. That is a test-harness
 * and embedded-relay hazard, and it made every scenario depend on a manual
 * {@code resetEquivocationState()}.
 */
class TwoContextEquivocationIsolationTest {

    @AfterEach
    void clear() {
        CasperService.resetEquivocationState();
    }

    @Test
    void aConflictInOneStoreDoesNotCondemnTheSameValidatorInAnother() {
        BlockStoreInterface storeA = mock(BlockStoreInterface.class);
        BlockStoreInterface storeB = mock(BlockStoreInterface.class);
        String validator = "aabbcc";
        Sha256Hash first = Sha256Hash.of(new byte[] { 1 });
        Sha256Hash second = Sha256Hash.of(new byte[] { 2 });

        assertFalse(CasperService.noteVoteTarget(7, validator, first, storeA),
                "A's first target is not evidence");
        assertTrue(CasperService.noteVoteTarget(7, validator, second, storeA),
                "A sees the conflicting pair");
        assertTrue(CasperService.isEquivocator(7, validator, storeA));

        assertFalse(CasperService.noteVoteTarget(7, validator, first, storeB),
                "B has only ever seen one target; A's evidence must not leak into B");
        assertFalse(CasperService.isEquivocator(7, validator, storeB),
                "B must not exclude a validator whose conflict its chain never carried");

        assertTrue(CasperService.isEquivocator(7, validator, storeA),
                "A keeps its own evidence");
    }

    @Test
    void resettingOneStoreLeavesTheOtherContextIntact() {
        BlockStoreInterface storeA = mock(BlockStoreInterface.class);
        BlockStoreInterface storeB = mock(BlockStoreInterface.class);
        String validator = "ddeeff";

        assertFalse(CasperService.noteVoteTarget(9, validator, Sha256Hash.of(new byte[] { 3 }), storeA));
        assertTrue(CasperService.noteVoteTarget(9, validator, Sha256Hash.of(new byte[] { 4 }), storeA));
        assertTrue(CasperService.isEquivocator(9, validator, storeA));

        // B has its own independent conflict before A resets.
        assertFalse(CasperService.noteVoteTarget(9, validator, Sha256Hash.of(new byte[] { 5 }), storeB));
        assertTrue(CasperService.noteVoteTarget(9, validator, Sha256Hash.of(new byte[] { 6 }), storeB));
        assertTrue(CasperService.isEquivocator(9, validator, storeB));

        CasperService.resetEquivocationState(storeA);

        assertFalse(CasperService.isEquivocator(9, validator, storeA),
                "an idempotent reload of A clears only A");
        assertTrue(CasperService.isEquivocator(9, validator, storeB),
                "B's registry is independent and survives A's reload");
    }
}
