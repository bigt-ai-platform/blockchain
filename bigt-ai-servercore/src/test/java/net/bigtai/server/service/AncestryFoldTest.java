package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * Phase 6a: the ancestry fold is the read-only primitive every branch-derived
 * answer will use. It must take confirmation positions from the EARLIEST
 * referencing beacon (VAL-N13), respect the read's position bound, and defer on
 * an unreadable ancestry instead of inventing a verdict.
 */
class AncestryFoldTest {

    private final NetworkParameters params = TestParams.get();

    @Test
    void earliestConfirmationWinsAndThePositionBoundIsHonoured() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Sha256Hash a = Sha256Hash.of("block-A".getBytes());
        Sha256Hash b = Sha256Hash.of("block-B".getBytes());
        Block first = beacon(genesis, genesis.getHash(), 10L, Set.of(a));
        Block second = beacon(first, first.getHash(), 20L, Set.of(a, b));

        BlockStoreInterface store = store(Map.of(
                genesis.getHash(), genesis,
                first.getHash(), first,
                second.getHash(), second));

        AncestryFold full = AncestryFold.walk(second.getHash(), 20L, store, params);
        assertTrue(full.isComplete());
        assertEquals(2, full.beacons().size());
        assertEquals(10L, full.positionOf(a), "a re-reference at 20 must not move A's 10");
        assertEquals(20L, full.positionOf(b));
        assertEquals(10L, full.beacons().get(0).chainlength());
        assertEquals(20L, full.beacons().get(1).chainlength());

        // A read bounded at 15 cannot see the beacon at 20, so B is not confirmed.
        AncestryFold bounded = AncestryFold.walk(second.getHash(), 15L, store, params);
        assertEquals(10L, bounded.positionOf(a));
        assertNull(bounded.positionOf(b), "a reference above the bound is not part of this read");
        assertEquals(1, bounded.beacons().size());
    }

    @Test
    void genesisIsACompleteEmptyFold() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        BlockStoreInterface store = store(Map.of(genesis.getHash(), genesis));
        AncestryFold fold = AncestryFold.walk(genesis.getHash(), -1L, store, params);
        assertTrue(fold.isComplete());
        assertTrue(fold.confirmedBlocks().isEmpty());
        assertTrue(fold.beacons().isEmpty());
    }

    @Test
    void aMissingAncestryBlockDefers() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block first = beacon(genesis, genesis.getHash(), 10L, Set.of());
        Block second = beacon(first, first.getHash(), 20L, Set.of());
        BlockStoreInterface store = store(Map.of(
                genesis.getHash(), genesis,
                second.getHash(), second)); // first is missing
        assertThrows(TransientCheckException.class,
                () -> AncestryFold.walk(second.getHash(), 20L, store, params),
                "an unreadable ancestry is missing state, not an empty confirmation set");
    }

    private BlockStoreInterface store(Map<Sha256Hash, Block> blocks) throws BlockStoreException {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> blocks.get(inv.getArgument(0)));
        return store;
    }

    private Block beacon(Block parent, Sha256Hash prevReward, long chainlength, Set<Sha256Hash> refs) {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevReward, new HashSet<>(refs), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }
}
