package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;

/** R4: a single nontrivial advertisement cannot choose the sync progress target. */
class SyncTargetSelectionTest {

    @Test
    void singleLyingHeightCannotDisplaceTheMajorityHeight() {
        assertEquals(20L, SyncBlockService.supportedChainLength(List.of(20L, 20L, 20_000_000L)));
    }

    @Test
    void anEvenMajorityOutranksTheLongestMinority() {
        assertEquals(20L, SyncBlockService.supportedChainLength(List.of(17L, 19L, 20L, 20L)));
    }

    @Test
    void noMajorityHonoursTheConservativeQuorumNotTheMaximum() {
        assertEquals(20L, SyncBlockService.supportedChainLength(List.of(19L, 20L, 20_000_000L)));
        assertEquals(20L, SyncBlockService.supportedChainLength(List.of(10L, 20L, 20_000_000L, 21L)));
    }

    @Test
    void noResponsesOrASingleResponseHaveNoSupportedTarget() {
        assertEquals(-1L, SyncBlockService.supportedChainLength(List.of()));
        assertEquals(-1L, SyncBlockService.supportedChainLength(List.of(20L)));
    }

    @Test
    void twoEqualLowAdvertsDoNotExcludeHonestPeersOneBlockAhead() {
        // 2026-12-20 item 16: the value is an UPPER bound. A low quorum must not
        // cap the target below an honest peer that is one block ahead.
        assertEquals(-1L, SyncBlockService.supportedChainLength(List.of(18L, 18L, 19L)));
        assertEquals(-1L, SyncBlockService.supportedChainLength(List.of(20L, 20L, 21L)));
    }

    @Test
    void twoEqualLowAdvertsAtFourPeersDoNotExcludeTheHonestPair() {
        // 2026-12-23 review: the two-low quorum case was only exercised at
        // n=3/n=5. At n=4 two equal lows are exactly half the peers, not a
        // quorum; they must not cap the target below the two honest values.
        assertEquals(-1L, SyncBlockService.supportedChainLength(List.of(18L, 18L, 19L, 20L)));
        assertEquals(-1L, SyncBlockService.supportedChainLength(List.of(20L, 20L, 21L, 22L)));
    }

    @Test
    void twoZeroAdvertsDoNotCapTheTargetAtZero() {
        // 2026-12-21 item 25: [0,0,N,N+1,N+2] used to return 0 and exclude
        // every honest peer.
        assertEquals(-1L, SyncBlockService.supportedChainLength(List.of(0L, 0L, 100L, 101L, 102L)));
        assertEquals(-1L, SyncBlockService.supportedChainLength(List.of(50L, 50L, 100L, 101L, 102L)));
    }

    @Test
    void aClearlyInflatedTopValueIsStillExcluded() {
        assertEquals(20L, SyncBlockService.supportedChainLength(List.of(20L, 20L, 200L)));
    }

    @Test
    void requesterHostsAreNormalisedForDeduplication() {
        assertEquals("node.example", SyncBlockService.requesterHost("http://node.example:8082/"));
        assertEquals("10.0.0.1", SyncBlockService.requesterHost("https://10.0.0.1:8082"));
        assertEquals("http://bad url", SyncBlockService.requesterHost("http://bad url"));
    }

    private TXReward reward(long length) {
        TXReward reward = new TXReward();
        reward.setChainLength(length);
        reward.setBlockHash(Sha256Hash.of(String.valueOf(length).getBytes()));
        return reward;
    }
}
