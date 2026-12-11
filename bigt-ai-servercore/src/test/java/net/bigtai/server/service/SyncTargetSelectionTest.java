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

    private TXReward reward(long length) {
        TXReward reward = new TXReward();
        reward.setChainLength(length);
        reward.setBlockHash(Sha256Hash.of(String.valueOf(length).getBytes()));
        return reward;
    }
}
