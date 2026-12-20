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
import net.bigtai.exception.VerificationException;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.base.ReferenceVerdicts;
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
    void deepChainBeyondTheWalkCapResolvesInSegments() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Map<Sha256Hash, Block> blocks = new java.util.HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        Block parent = genesis;
        int depth = AncestryFold.MAX_ANCESTRY_WALK + 32;
        for (int i = 1; i <= depth; i++) {
            Block next = beacon(parent, parent.getHash(), i, Set.of());
            blocks.put(next.getHash(), next);
            parent = next;
        }
        BlockStoreInterface store = store(blocks);
        AncestryFold fold = AncestryFold.walk(parent.getHash(), -1L, store, params);
        assertTrue(fold.isComplete(), "a chain deeper than one segment must still reach genesis");
        assertEquals(depth, fold.beacons().size());
        assertEquals(depth, fold.beacons().get(depth - 1).chainlength());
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
            out.writeInt(0); // proofOfPossession length (absent in fixture)
            byte[] randaoCommitment = net.bigtai.server.service.RandaoService.proposerCommitment(depositor);
            out.writeInt(randaoCommitment == null ? 0 : randaoCommitment.length);
            if (randaoCommitment != null) {
                out.write(randaoCommitment);
            }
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
        Map<String, byte[]> summaries = new java.util.HashMap<>();
        for (Block block : blocks.values()) {
            if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_BEACON
                    || block.getTransactions() == null || block.getTransactions().isEmpty()) {
                continue;
            }
            try {
                RewardInfo ri = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
                StringBuilder sb = new StringBuilder("B|1\n");
                if (ri != null && ri.getBlocks() != null) {
                    java.util.List<Sha256Hash> refs = new java.util.ArrayList<>(ri.getBlocks());
                    java.util.Collections.sort(refs, (a, b) -> a.toString().compareTo(b.toString()));
                    for (Sha256Hash ref : refs) {
                        sb.append("A|").append(ref).append('\n');
                    }
                }
                summaries.put("sum|" + net.bigtai.core.Utils.HEX.encode(block.getHash().getBytes()),
                        ReferenceVerdicts.frameSummary(sb.toString()));
            } catch (Exception ignore) {
                // Non-reward fixture beacon.
            }
        }
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(org.mockito.ArgumentMatchers.any())).thenAnswer(inv -> blocks.get(inv.getArgument(0)));
        when(store.getPosState(org.mockito.ArgumentMatchers.eq(
                net.bigtai.server.service.base.ReferenceVerdicts.OUTCOME_SERVICE),
                org.mockito.ArgumentMatchers.anyString()))
                .thenAnswer(inv -> summaries.get(inv.getArgument(1)));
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

    @Test
    void aMissingStakeAncestrySummaryDefersConfirmationWithoutPartialFacts() throws Exception {
        assertActivationSummaryDefers("missing");
    }

    @Test
    void aTruncatedStakeAncestrySummaryDefersConfirmationWithoutPartialFacts() throws Exception {
        assertActivationSummaryDefers("truncated");
    }

    @Test
    void aZeroByteStakeAncestrySummaryDefersConfirmationWithoutPartialFacts() throws Exception {
        assertActivationSummaryDefers("zero");
    }

    private void assertActivationSummaryDefers(String mode) throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);
        PQKey key = PQKey.createNew();
        Block stake = BranchFactTestSupport.stakeBlock(params, genesis, key,
                StakeService.MIN_STAKE, 1L);
        store.putBlock(stake, 1L, true);
        Block confirming = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 2L,
                Set.of(stake.getHash()));
        store.putBlock(confirming, 2L, true);
        String summaryKey = "sum|" + Utils.HEX.encode(confirming.getHash().getBytes());
        if ("truncated".equals(mode)) {
            String framed = new String(ReferenceVerdicts.frameSummary(
                    "B|1\nA|" + Sha256Hash.of("other".getBytes()) + "\n"),
                    StandardCharsets.UTF_8);
            int end = framed.indexOf("E|");
            store.pos.put(BranchTestStore.key(ReferenceVerdicts.OUTCOME_SERVICE, summaryKey),
                    framed.substring(0, end).getBytes(StandardCharsets.UTF_8));
        } else if ("zero".equals(mode)) {
            store.pos.put(BranchTestStore.key(ReferenceVerdicts.OUTCOME_SERVICE, summaryKey),
                    new byte[0]);
        }
        assertThrows(TransientCheckException.class,
                () -> StakeService.recordStakeConfirmation(stake, confirming, 2L, store.proxy()),
                "activation derivation must defer on a " + mode + " ancestry summary");
        String stakeKey = stake.getHash().toString() + ":" + confirming.getHash();
        assertFalse(store.pos.containsKey(BranchTestStore.key(
                StakeService.STAKE_CONFIRMATION_SERVICE, stakeKey)),
                "no confirmation fact may be written when activation defers");
        assertFalse(store.pos.containsKey(BranchTestStore.key(
                StakeService.STAKE_ACTIVATION_SERVICE, stake.getHash().toString())),
                "no activation fact may be written when activation defers");
        assertFalse(store.pos.containsKey(BranchTestStore.key(
                StakeService.STAKE_ACTIVATION_SERVICE,
                stake.getHash().toString() + ":" + confirming.getHash())),
                "no branch activation fact may be written when activation defers");
        RuntimeException deferred = assertThrows(RuntimeException.class,
                () -> AncestryFold.activationFromWindow(stake.getHash(), confirming,
                        store.proxy(), params));
        assertTrue(deferred instanceof TransientCheckException
                        || deferred instanceof VerificationException.MissingDependencyException,
                "the activation derivation must surface a retryable missing-state signal");
    }

    @Test
    void aMissingStakeBodyDefersConfirmationWithoutPartialFacts() throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);
        PQKey key = PQKey.createNew();
        Block stake = BranchFactTestSupport.stakeBlock(params, genesis, key,
                StakeService.MIN_STAKE, 1L);
        Block confirming = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 2L,
                Set.of(stake.getHash()));
        store.putBlock(confirming, 2L, true);
        BranchFactTestSupport.materializeSummary(confirming, store.proxy());
        // Keep the beacon summary that accepts the STAKE, but prune its body.
        store.blocks.remove(stake.getHash());

        assertThrows(TransientCheckException.class,
                () -> StakeService.recordStakeConfirmation(stake, confirming, 2L, store.proxy()),
                "a missing stake body must defer, never write a bare confirmation row");
        assertNoStakeFacts(store, stake, confirming);
        RuntimeException deferred = assertThrows(RuntimeException.class,
                () -> AncestryFold.activationFromWindow(stake.getHash(), confirming,
                        store.proxy(), params));
        assertTrue(deferred instanceof TransientCheckException
                        || deferred instanceof VerificationException.MissingDependencyException);
    }

    @Test
    void aMissingAcceptedReferenceStakeBodyDefersActivationWithoutPartialFacts() throws Exception {
        NetworkParameters params = TestParams.get();
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);
        PQKey targetKey = PQKey.createNew();
        PQKey missingKey = PQKey.createNew();
        Block targetStake = BranchFactTestSupport.stakeBlock(params, genesis, targetKey,
                StakeService.MIN_STAKE, 1L);
        Block missingStake = BranchFactTestSupport.stakeBlock(params, genesis, missingKey,
                StakeService.MIN_STAKE, 1L);
        Block earlier = BranchFactTestSupport.beacon(params, genesis, genesis.getHash(), 1L,
                Set.of(missingStake.getHash()));
        Block confirming = BranchFactTestSupport.beacon(params, earlier, earlier.getHash(), 2L,
                Set.of(targetStake.getHash()));
        store.putBlock(targetStake, 1L, true);
        store.putBlock(earlier, 1L, true);
        store.putBlock(confirming, 2L, true);
        BranchFactTestSupport.materializeSummary(earlier, store.proxy());
        BranchFactTestSupport.materializeSummary(confirming, store.proxy());
        // Keep the earlier beacon's summary, but remove the accepted STAKE body
        // from the churn transition window.
        store.blocks.remove(missingStake.getHash());

        assertThrows(TransientCheckException.class,
                () -> StakeService.recordStakeConfirmation(targetStake, confirming, 2L, store.proxy()),
                "a missing accepted reference body must defer activation derivation");
        assertNoStakeFacts(store, targetStake, confirming);
    }

    private void assertNoStakeFacts(BranchTestStore store, Block stake, Block confirming) {
        String stakeKey = stake.getHash().toString() + ":" + confirming.getHash();
        assertFalse(store.pos.containsKey(BranchTestStore.key(
                StakeService.STAKE_CONFIRMATION_SERVICE, stakeKey)),
                "no confirmation fact may be written when activation defers");
        assertFalse(store.pos.containsKey(BranchTestStore.key(
                StakeService.STAKE_ACTIVATION_SERVICE, stake.getHash().toString())),
                "no activation fact may be written when activation defers");
        assertFalse(store.pos.containsKey(BranchTestStore.key(
                StakeService.STAKE_ACTIVATION_SERVICE,
                stake.getHash().toString() + ":" + confirming.getHash())),
                "no branch activation fact may be written when activation defers");
    }
}
