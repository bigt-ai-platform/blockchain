package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.exception.ServerErrorException;
import net.bigtai.response.ErrorResponse;

/**
 * 2026-12-23 review item 13: dense-page detection is a typed error code, not
 * a text match. The message embeds the request URL, so the old predicate
 * classified every error from the chain-length endpoint as dense.
 */
class DensePageTypedErrorTest {

    @Test
    void theTypedDenseCodeIsDense() {
        assertTrue(SyncBlockService.isDensePageFailure(new ServerErrorException(
                ErrorResponse.DENSE_PAGE, "http://peer/blocksFromChainLength",
                "chainlength range 0..10000 exceeds 2000")));
    }

    @Test
    void anOrdinaryErrorOnTheSameUrlIsNotDense() {
        assertFalse(SyncBlockService.isDensePageFailure(new ServerErrorException(
                101, "http://peer/blocksFromChainLength", "too many requests")),
                "only the dense code may halve the page");
        assertFalse(SyncBlockService.isDensePageFailure(new RuntimeException(
                "Server:http://peer/blocksFromChainLength Server Error: chainlength range exceeds")),
                "an untyped message must not be classified dense");
    }
}
