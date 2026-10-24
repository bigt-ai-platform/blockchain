package net.bigtangle.p2p.node;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;

import org.junit.jupiter.api.Test;

class PeerRateLimiterTest {

    @Test
    void enforcesPerTypeLimits() {
        PeerRateLimiter limiter = new PeerRateLimiter(Map.of("block", 2, "inv", 3));
        assertTrue(limiter.allow("block"));
        assertTrue(limiter.allow("block"));
        assertFalse(limiter.allow("block"));
        assertTrue(limiter.allow("inv"));
        assertTrue(limiter.allow("inv"));
        assertTrue(limiter.allow("inv"));
        assertFalse(limiter.allow("inv"));
    }

    @Test
    void unknownCommandsUseTheDefaultLimit() {
        PeerRateLimiter limiter = new PeerRateLimiter(Map.of());
        for (int i = 0; i < 100; i++) {
            assertTrue(limiter.allow("ping"), "ping #" + i);
        }
        assertFalse(limiter.allow("ping"));
    }
}
