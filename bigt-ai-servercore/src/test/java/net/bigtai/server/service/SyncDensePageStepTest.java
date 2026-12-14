package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * A 1000-chainlength window can hold more than the server's 2000-block page
 * cap; the server rejects it and the client had no fallback, so a dense chain
 * could never be fetched. These are the boundaries of the halving fallback.
 */
class SyncDensePageStepTest {

    @Test
    void aDensePageErrorIsRecognisedFromTheServerEnvelope() {
        // 2026-12-23 review item 13: only the typed code is dense. The old
        // text match fired on every error whose message embedded the URL.
        assertTrue(SyncBlockService.isDensePageFailure(new net.bigtai.exception.ServerErrorException(
                net.bigtai.response.ErrorResponse.DENSE_PAGE, "http://peer:8082",
                "chainlength range 10..1010 returned too many blocks")));
        assertFalse(SyncBlockService.isDensePageFailure(new RuntimeException(
                "Server:http://peer:8082 Server Error: chainlength range 10..1010 returned too many blocks")));
    }

    @Test
    void ordinarySyncErrorsAreNotTreatedAsDensePages() {
        assertFalse(SyncBlockService.isDensePageFailure(new java.io.IOException("connection reset")));
        assertFalse(SyncBlockService.isDensePageFailure(null));
        assertFalse(SyncBlockService.isDensePageFailure(
                new RuntimeException("Server Error: block not found")));
    }

    @Test
    void theStepHalvesDownToAWorkingFloor() {
        assertEquals(500, SyncBlockService.halveSyncStep(1000));
        assertEquals(1, SyncBlockService.halveSyncStep(2));
        assertEquals(1, SyncBlockService.halveSyncStep(1));
    }
}
