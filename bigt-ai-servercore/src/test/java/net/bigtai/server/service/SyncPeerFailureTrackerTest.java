package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** R4: repeated bad pages quarantine their requester, but not permanently. */
class SyncPeerFailureTrackerTest {

    @Test
    void twoBadPagesDoNotQuarantineAnHonestPeerThatHasOneTransientFailure() {
        SyncPeerFailureTracker tracker = new SyncPeerFailureTracker(3, 60_000L);
        tracker.recordFailure("peer", 1_000L);
        tracker.recordFailure("peer", 2_000L);
        assertFalse(tracker.shouldSkip("peer", 2_001L));
    }

    @Test
    void repeatedBadPagesQuarantineOnlyTheirPeer() {
        SyncPeerFailureTracker tracker = new SyncPeerFailureTracker(3, 60_000L);
        for (int i = 0; i < 3; i++) {
            tracker.recordFailure("bad", 1_000L + i);
        }
        assertTrue(tracker.shouldSkip("bad", 1_100L));
        assertFalse(tracker.shouldSkip("honest", 1_100L));
    }

    @Test
    void quarantineExpiresAndAGoodPageClearsTheScore() {
        SyncPeerFailureTracker tracker = new SyncPeerFailureTracker(3, 60_000L);
        for (int i = 0; i < 3; i++) {
            tracker.recordFailure("peer", 1_000L + i);
        }
        assertFalse(tracker.shouldSkip("peer", 61_002L));
        tracker.recordFailure("peer", 61_003L);
        tracker.recordFailure("peer", 61_004L);
        tracker.recordSuccess("peer");
        for (int i = 0; i < 2; i++) {
            tracker.recordFailure("peer", 61_005L + i);
        }
        assertFalse(tracker.shouldSkip("peer", 61_010L));
    }
}
