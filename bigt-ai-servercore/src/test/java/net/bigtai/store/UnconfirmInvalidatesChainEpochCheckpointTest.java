package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashSet;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.StakeService;

/**
 * C-10 (2026-12-04 review): checkpoint invalidation on unconfirm used the
 * beacon's wall-clock slot epoch ({@code slot / slotsPerEpoch}), which on a
 * live chain is ~10^5 larger than the checkpoint's chain epoch. The call
 * therefore invalidated nothing, leaving a reorged checkpoint cached forever.
 *
 * <p>Checkpoints are keyed by the reward-chain epoch; the invalidation must use
 * that axis.
 */
class UnconfirmInvalidatesChainEpochCheckpointTest {

    @Test
    void invalidationUsesTheChainEpochNotTheWallClockSlotEpoch() throws Exception {
        NetworkParameters params = TestParams.get();
        long spe = params.getSlotsPerEpoch();
        long chainlength = 3 * spe + 1;

        Sha256Hash prev = Sha256Hash.of("reward-parent".getBytes());
        Block beacon = Block.setBlock7(params, prev, prev, BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction reward = new Transaction(params);
        reward.setDataClassName("RewardInfo");
        reward.setData(new RewardInfo(prev, new HashSet<>(), chainlength).toByteArray());
        beacon.addTransaction(reward);
        SlotData sd = new SlotData(5_000_000L, 5_000_000L / spe, 0L, prev);
        beacon.addTransaction(SlotDataCodec.toTransaction(params, sd));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getRewardChainLength(prev)).thenReturn(chainlength);

        long invalidationEpoch = BlockStoreService.checkpointEpochOfUnconfirmedBeacon(beacon, store, spe);
        assertEquals(3L, invalidationEpoch,
                "the invalidation epoch is the beacon's chain epoch");
        assertNotEquals(invalidationEpoch, params.getEpochForSlot(sd.getSlot()),
                "the wall-clock slot epoch is a different axis and misses every checkpoint");
        assertEquals(3L, StakeService.chainEpochOfChainlength(chainlength, spe));
    }
}
