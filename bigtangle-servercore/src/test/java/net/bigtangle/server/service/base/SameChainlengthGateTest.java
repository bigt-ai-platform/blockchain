package net.bigtangle.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.Sha256Hash;

/**
 * Unit coverage for the one-confirmed-beacon-per-chainlength gate decision
 * (see {@link ServiceVerifyReward#sameChainlengthGateEntry}).
 *
 * <p>Two beacons can share a reward parent and therefore the same
 * {@code chainlength} while occupying different slots (a proposer builds on the
 * confirmed tip it last saw before the previous slot's beacon solidifies). The
 * same-slot gate keys on {@code SlotData.slot} and cannot see that case, so each
 * node used to confirm whichever sibling it received first — different confirmed
 * heads at the same chainlength. The per-chainlength gate closes it with the
 * same deterministic, higher-hash-wins order used by the slot gate and GHOST.
 */
public class SameChainlengthGateTest {

    private static Sha256Hash h(int b) {
        return Sha256Hash.of(new byte[] { (byte) b });
    }

    @Test
    public void missingMarkerRecordsTheBeacon() {
        assertEquals(ServiceVerifyReward.HEIGHT_GATE_IDEMPOTENT,
                ServiceVerifyReward.sameHeightGateDecision(h(1), null, false),
                "no marker must be a no-op decision at the pure core (caller records)");
    }

    @Test
    public void sameBlockIsIdempotent() {
        assertEquals(ServiceVerifyReward.HEIGHT_GATE_IDEMPOTENT,
                ServiceVerifyReward.sameHeightGateDecision(h(1), h(1), true),
                "re-confirming the marker block must be idempotent");
        assertEquals(ServiceVerifyReward.HEIGHT_GATE_IDEMPOTENT,
                ServiceVerifyReward.sameHeightGateDecision(h(1), h(1), false),
                "idempotent regardless of the marker's confirmed flag");
    }

    @Test
    public void higherHashSupersedesAConfirmedMarker() {
        Sha256Hash a = h(1);
        Sha256Hash b = h(2);
        Sha256Hash higher;
        Sha256Hash lower;
        if (a.toString().compareTo(b.toString()) > 0) {
            higher = a;
            lower = b;
        } else {
            higher = b;
            lower = a;
        }
        assertEquals(ServiceVerifyReward.HEIGHT_GATE_SUPERSEDE,
                ServiceVerifyReward.sameHeightGateDecision(higher, lower, true),
                "the higher-hash sibling supersedes a confirmed lower-hash marker");
    }

    @Test
    public void lowerHashLosesToAConfirmedMarker() {
        Sha256Hash a = h(1);
        Sha256Hash b = h(2);
        Sha256Hash higher = a.toString().compareTo(b.toString()) > 0 ? a : b;
        Sha256Hash lower = higher.equals(a) ? b : a;
        assertEquals(ServiceVerifyReward.HEIGHT_GATE_REFUSE,
                ServiceVerifyReward.sameHeightGateDecision(lower, higher, true),
                "the lower-hash sibling is refused while the marker is confirmed");
    }

    @Test
    public void staleUnconfirmedMarkerReopensTheHeight() {
        Sha256Hash a = h(1);
        Sha256Hash b = h(2);
        // Either direction may record when the marker is no longer confirmed
        // (a reorg rewind left a stale marker), so the height is reopenable.
        assertEquals(ServiceVerifyReward.HEIGHT_GATE_RECORD,
                ServiceVerifyReward.sameHeightGateDecision(a, b, false),
                "an unconfirmed marker must not block this beacon at the height");
        assertEquals(ServiceVerifyReward.HEIGHT_GATE_RECORD,
                ServiceVerifyReward.sameHeightGateDecision(b, a, false),
                "an unconfirmed marker must not block this beacon at the height");
    }

    /**
     * The decision must be antisymmetric: exactly one side of a confirmed
     * equal-height split can win, never both (oscillation) and never neither
     * (permanent split).
     */
    @Test
    public void confirmedSplitResolvesToExactlyOneWinner() {
        for (int i = 1; i <= 8; i++) {
            for (int j = 1; j <= 8; j++) {
                if (i == j) {
                    continue;
                }
                Sha256Hash x = h(i);
                Sha256Hash y = h(j);
                int xy = ServiceVerifyReward.sameHeightGateDecision(x, y, true);
                int yx = ServiceVerifyReward.sameHeightGateDecision(y, x, true);
                assertTrue(xy == ServiceVerifyReward.HEIGHT_GATE_SUPERSEDE
                                && yx == ServiceVerifyReward.HEIGHT_GATE_REFUSE
                                || xy == ServiceVerifyReward.HEIGHT_GATE_REFUSE
                                && yx == ServiceVerifyReward.HEIGHT_GATE_SUPERSEDE,
                        "one sibling supersedes and the other is refused: xy=" + xy + " yx=" + yx);
            }
        }
    }
}
