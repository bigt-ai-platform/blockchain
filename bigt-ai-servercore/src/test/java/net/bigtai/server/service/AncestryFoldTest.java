package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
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

    @Test
    void onlyAGenuinelyPrunedAncestryUsesThePrunedSignal() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block first = beacon(genesis, genesis.getHash(), 10L, Set.of());
        Block second = beacon(first, first.getHash(), 20L, Set.of());
        BlockStoreInterface store = store(Map.of(
                genesis.getHash(), genesis,
                second.getHash(), second)); // first is pruned
        when(store.isBlockPruned(first.getHash())).thenReturn(true);
        assertThrows(AncestryFold.PrunedAncestryException.class,
                () -> AncestryFold.walk(second.getHash(), 20L, store, params),
                "only a real prune may authorise the durable-ledger fallback");
    }

    /**
     * Item 11 (2026-12-19 review): apply REJECTS a STAKE for an exited key
     * (H6/R-12) — the row stays retired. The fold used to open a new generation
     * and hand the rejected deposit an activation, so it counted as a validator.
     */
    @Test
    void aReStakeAfterAnExitIsRejectedLikeApply() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block parent = beacon(genesis, genesis.getHash(), 64L, Set.of());
        PQKey key = PQKey.createNew();
        Block firstStake = stakeBlock(parent, key, StakeService.MIN_STAKE, 1L);
        Block firstBeacon = beacon(parent, parent.getHash(), 100L, Set.of(firstStake.getHash()));
        Block exit = exitBlock(parent, key, 2L);
        Block exitBeacon = beacon(firstBeacon, firstBeacon.getHash(), 110L, Set.of(exit.getHash()));
        Block reStake = stakeBlock(parent, key, StakeService.MIN_STAKE.multiply(BigInteger.TWO), 3L);
        Block lastBeacon = beacon(exitBeacon, exitBeacon.getHash(), 120L, Set.of(reStake.getHash()));

        BlockStoreInterface store = store(Map.of(
                genesis.getHash(), genesis,
                parent.getHash(), parent,
                firstStake.getHash(), firstStake,
                firstBeacon.getHash(), firstBeacon,
                exit.getHash(), exit,
                exitBeacon.getHash(), exitBeacon,
                reStake.getHash(), reStake,
                lastBeacon.getHash(), lastBeacon));

        AncestryFold fold = AncestryFold.walk(lastBeacon.getHash(), -1L, store, params);
        Map<String, StakeRecord> stakes = fold.stakeDeposits(store, params);
        String hex = Utils.HEX.encode(key.getPubKey());
        // Apply leaves the ORIGINAL retired row in place and records no new
        // bond, so the fold must keep the original generation and its amount.
        assertTrue(stakes.containsKey(hex), "the retired generation is still the row");
        assertEquals(0, stakes.get(hex).getAmount().compareTo(StakeService.MIN_STAKE),
                "the rejected re-stake must not replace the retired bond");
        assertEquals(firstStake.getHash(), stakes.get(hex).getBlockHash(),
                "the rejected re-stake must not become the current generation");
        assertTrue(fold.exitedPositions(store).containsKey(hex),
                "the retired key stays exited");
    }

    private Block stakeBlock(Block parent, PQKey depositor, BigInteger amount, long height) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            byte[] pubkey = depositor.getPubKey();
            out.writeInt(pubkey.length);
            out.write(pubkey);
            out.writeInt(depositor.getPubKeyHash().length);
            out.write(depositor.getPubKeyHash());
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new Coin(amount, NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private Block exitBlock(Block parent, PQKey validator, long height) throws Exception {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_EXIT);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(("{\"pubkey\":\"" + Utils.HEX.encode(validator.getPubKey()) + "\"}")
                .getBytes(StandardCharsets.UTF_8));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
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
