package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/**
 * 2026-12-21 C5: the retired advertised-length quorum selector was removed
 * (peers are ranked by fork-choice weight with length only as the tie-break).
 * Requester URL normalisation used to deduplicate the self/duplicate peer
 * remains covered here.
 */
class SyncTargetSelectionTest {

    @Test
    void requesterHostsAreNormalisedForDeduplication() {
        assertEquals("node.example", SyncBlockService.requesterHost("http://node.example:8082/"));
        assertEquals("10.0.0.1", SyncBlockService.requesterHost("https://10.0.0.1:8082"));
        assertEquals("http://bad url", SyncBlockService.requesterHost("http://bad url"));
    }
}
