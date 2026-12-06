package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.lang.reflect.Method;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * STK-N17 (2026-12-13 review): a churn requeue must be keyed by the beacon that
 * wrote it. The old block-only key let a later beacon overwrite the earlier
 * record, so unwinding the later beacon could not restore the earlier queued
 * apply.
 */
class PendingTransitionKeyTest {

    private final NetworkParameters params = TestParams.get();

    @Test
    void twoBeaconsQueueTheSameBlockUnderDifferentKeys() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block stake = beacon(genesis, 64L);
        stake.setBlockType(BlockType.BLOCKTYPE_STAKE);
        Block first = beacon(genesis, 96L);
        Block second = beacon(genesis, 128L);

        Method key = PosTransitionService.class.getDeclaredMethod("pendingKey", Block.class, Block.class);
        key.setAccessible(true);

        String firstKey = (String) key.invoke(null, stake, first);
        String secondKey = (String) key.invoke(null, stake, second);

        assertNotEquals(firstKey, secondKey,
                "the later beacon must not overwrite the earlier requeue");
        assertEquals(firstKey, key.invoke(null, stake, first), "same beacon + block is idempotent");
    }

    private Block beacon(Block parent, long chainlength) {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(parent.getHash(), new java.util.HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }
}
