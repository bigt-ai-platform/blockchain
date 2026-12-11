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
 * R4 (2026-12-17 and 2026-12-19 reviews): a range page is the whole
 * chainlength window, so it legitimately contains genesis and non-beacon
 * blocks. Only the beacon subsequence must be inside the window and linked.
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
    void aPageWithGenesisAndTransfersIsStillValid() {
        // The server returns every block in the window; a cold node's first page
        // begins with the INITIAL block. Beacon-only validation rejected it and
        // the node retried the same range forever.
        Block genesis = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_INITIAL.name(), 0, 0);
        Block transfer = Block.setBlock7(params, Sha256Hash.of("a".getBytes()),
                Sha256Hash.of("b".getBytes()), BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Block first = beacon(Sha256Hash.of("root".getBytes()), 10);
        Block second = beacon(first.getHash(), 11);
        assertTrue(SyncBlockService.isValidRangePage(List.of(genesis, transfer, first, second), 10, 11));
    }

    @Test
    void aBeaconOutsideTheRequestedRangeInvalidatesThePage() {
        Block genesis = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_INITIAL.name(), 0, 0);
        Block far = beacon(Sha256Hash.of("root".getBytes()), 99);
        assertFalse(SyncBlockService.isValidRangePage(List.of(genesis, far), 10, 11));
    }

    @Test
    void aBrokenBeaconLinkInvalidatesThePage() {
        Block first = beacon(Sha256Hash.of("root".getBytes()), 10);
        Block second = beacon(Sha256Hash.of("different".getBytes()), 11);
        assertFalse(SyncBlockService.isValidRangePage(List.of(first, second), 10, 11));
    }

    @Test
    void aBeaconWithoutRewardDataInvalidatesThePage() {
        Block empty = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        assertFalse(SyncBlockService.isValidRangePage(List.of(empty), 10, 11));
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
