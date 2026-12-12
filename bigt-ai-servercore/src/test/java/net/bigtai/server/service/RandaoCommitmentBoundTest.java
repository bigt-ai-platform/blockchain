package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * 2026-12-21 review item 9: a next-epoch RANDAO commitment must be embedded
 * below the boundary it commits to; a later embedding lets the proposer choose
 * the secret after other reveals are public.
 */
class RandaoCommitmentBoundTest {

    private static final long SLOTS = 8;

    @Test
    void aCommitmentBelowTheBoundaryIsAllowed() {
        // Target epoch 10 commits to boundary (10+1)*8 = 88.
        assertTrue(CasperService.commitmentEmbeddingAllowed(87L, 10L, true, SLOTS));
    }

    @Test
    void aCommitmentAtOrAfterTheBoundaryIsRejected() {
        assertFalse(CasperService.commitmentEmbeddingAllowed(88L, 10L, true, SLOTS));
        assertFalse(CasperService.commitmentEmbeddingAllowed(120L, 10L, true, SLOTS));
    }

    @Test
    void aVoteWithoutACommitmentIsUnaffected() {
        assertTrue(CasperService.commitmentEmbeddingAllowed(120L, 10L, false, SLOTS));
    }
}
