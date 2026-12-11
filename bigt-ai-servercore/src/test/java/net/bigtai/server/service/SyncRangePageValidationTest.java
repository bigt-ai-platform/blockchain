package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;

/**
 * R4 (2026-12-17 review): a sync page from a peer must be beacon-only, inside
 * the requested chainlength window, and linked; anything else is discarded.
 */
class SyncRangePageValidationTest {

    private final TestParams params = new TestParams();

    @Test
    void aLinkedBeaconPageInsideTheRangeIsValid() {
        Block first = beacon(Sha256Hash.of("root".getBytes()), 10);
        Block second = beacon(first.getHash(), 11);
        assertTrue(SyncBlockService.isValidRangePage(List.of(first, second), 10, 11));
    }

    @Test
    void aNonBeaconBlockInvalidatesThePage() {
        Block transfer = Block.setBlock7(params, Sha256Hash.of("root".getBytes()),
                Sha256Hash.of("root".getBytes()), BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        assertFalse(SyncBlockService.isValidRangePage(List.of(transfer), 10, 11),
                "a non-beacon page is not a range page");
    }

    @Test
    void aBlockOutsideTheRequestedRangeInvalidatesThePage() {
        Block far = beacon(Sha256Hash.of("root".getBytes()), 99);
        assertFalse(SyncBlockService.isValidRangePage(List.of(far), 10, 11));
    }

    @Test
    void aBrokenRewardLinkInvalidatesThePage() {
        Block first = beacon(Sha256Hash.of("root".getBytes()), 10);
        Block second = beacon(Sha256Hash.of("different".getBytes()), 11);
        assertFalse(SyncBlockService.isValidRangePage(List.of(first, second), 10, 11));
    }

    private Block beacon(Sha256Hash prevReward, long chainlength) {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevReward, new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        return block;
    }
}
