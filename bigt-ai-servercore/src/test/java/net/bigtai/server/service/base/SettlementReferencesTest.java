package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.store.BlockStoreInterface;

/**
 * The beacon's settlement set is bounded and hash-ordered. An order-open block
 * settles only when the value that funds it was confirmed by an EARLIER beacon:
 * a funding block in the same beacon's reference set (or an unconfirmed one) is
 * deferred, so a veto after virtual payout generation cannot invalidate a payout
 * that was already written. The L0 path stays on insertion-time selection.
 */
class SettlementReferencesTest {

    private static final Comparator<Sha256Hash> BY_HASH = Comparator.comparing(Sha256Hash::toString);
    private static final long BEACON = 10;

    private List<Sha256Hash> refs(int count) {
        return refs("ref-", count);
    }

    private List<Sha256Hash> refs(String prefix, int count) {
        List<Sha256Hash> refs = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            refs.add(Sha256Hash.of((prefix + i).getBytes(StandardCharsets.UTF_8)));
        }
        return refs;
    }

    /** A store whose blocks have no inputs unless stubbed otherwise. */
    private BlockStoreInterface transferStore() throws Exception {
        TestParams params = new TestParams();
        Block empty = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_STABLECOIN_POLICY.name(), 0, 0);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockWrap(any())).thenAnswer(invocation -> new BlockWrap(empty,
                BlockEvaluation.build(invocation.getArgument(0), 0, -1, 0, 0, 0, false), params));
        return store;
    }

    private static void canonicalConfirmed(BlockStoreInterface store, Sha256Hash hash, long chainlength)
            throws Exception {
        when(store.getRewardChainLength(hash)).thenReturn(chainlength);
        when(store.getRewardConfirmedAtHeight(chainlength)).thenReturn(
                new net.bigtai.core.TXReward(hash, true, false, Sha256Hash.ZERO_HASH, null, chainlength));
    }

    /**
     * R-4 (2026-12-15 review): {C} spends an output of X, but X is neither in
     * the declared set nor confirmed on the beacon's ancestry. Confirming C
     * would spend an output that never exists on this branch.
     */
    @Test
    void aSetThatSpendsAnUnconfirmedFundingBlockIsRejected() throws Exception {
        TestParams params = new TestParams();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block declared = Block.createBlock(params, genesis, genesis);
        declared.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        Sha256Hash sourceBlock = Sha256Hash.of("unconfirmed-funding".getBytes());
        Sha256Hash sourceTx = Sha256Hash.of("unconfirmed-funding-tx".getBytes());
        Transaction tx = new Transaction(params);
        tx.addInput(sourceBlock, sourceTx, 0, new net.bigtai.script.Script(new byte[] { 0x51 }));
        declared.addTransaction(tx);
        declared.invalidateTransactionHashes();

        UTXO funding = new UTXO();
        funding.setBlockHash(sourceBlock);
        funding.setHash(sourceTx);
        funding.setIndex(0);
        funding.setConfirmed(false);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockWrap(declared.getHash())).thenReturn(
                new BlockWrap(declared, BlockEvaluation.buildInitial(declared), params));
        when(store.getTransactionOutput(sourceBlock, sourceTx, 0)).thenReturn(funding);
        when(store.get(any())).thenReturn(null);
        when(store.get(sourceBlock)).thenReturn(Block.setBlock7(params, Sha256Hash.ZERO_HASH,
                Sha256Hash.ZERO_HASH, BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0));
        when(store.get(genesis.getHash())).thenReturn(genesis);

        assertFalse(SettlementReferences.validateDeclared(Set.of(declared.getHash()),
                genesis.getHash(), Sha256Hash.of("beacon".getBytes()), store),
                "a funding block that never confirms must not be spendable");
    }

    /**
     * R-6 (2026-12-15 review): a canonical candidate on a canonical anchor is
     * answered from the reward index, without walking the whole chain.
     */
    @Test
    void aCanonicalBeaconIsAnsweredWithoutWalkingTheWholeAncestry() throws Exception {
        Sha256Hash candidate = Sha256Hash.of("canonical-candidate".getBytes());
        Sha256Hash anchor = Sha256Hash.of("canonical-anchor".getBytes());
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(candidate)).thenReturn(null);
        when(store.get(anchor)).thenReturn(null);
        when(store.getRewardChainLength(candidate)).thenReturn(10L);
        when(store.getRewardChainLength(anchor)).thenReturn(300_000L);
        when(store.getRewardConfirmedAtHeight(10L)).thenReturn(
                new net.bigtai.core.TXReward(candidate, true, false, Sha256Hash.ZERO_HASH, null, 10L));
        when(store.getRewardConfirmedAtHeight(300_000L)).thenReturn(
                new net.bigtai.core.TXReward(anchor, true, false, Sha256Hash.ZERO_HASH, null, 300_000L));

        assertTrue(SettlementReferences.confirmedOnAncestry(candidate, anchor, store),
                "two canonical rows prove the ancestry in O(1)");
    }

    /**
     * Inactivity-leak boundaries are confirmed beacons on the canonical chain.
     * Checking them through the confirmed-at-height rows must not walk the full
     * reward ancestry (nine boundaries did this on every active-set read).
     */
    @Test
    void aCanonicalLeakBoundaryIsAnsweredWithoutWalkingTheWholeAncestry() throws Exception {
        Sha256Hash boundary = Sha256Hash.of("leak-boundary".getBytes());
        Sha256Hash anchor = Sha256Hash.of("leak-anchor".getBytes());
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(boundary)).thenReturn(null);
        when(store.get(anchor)).thenReturn(null);
        when(store.getRewardChainLength(boundary)).thenReturn(2_312L);
        when(store.getRewardChainLength(anchor)).thenReturn(29_274L);
        when(store.getRewardConfirmedAtHeight(2_312L)).thenReturn(
                new net.bigtai.core.TXReward(boundary, true, false, Sha256Hash.ZERO_HASH, null, 2_312L));
        when(store.getRewardConfirmedAtHeight(29_274L)).thenReturn(
                new net.bigtai.core.TXReward(anchor, true, false, Sha256Hash.ZERO_HASH, null, 29_274L));

        assertTrue(SettlementReferences.beaconConfirmedOnAncestryAtOrBelow(boundary, anchor, -1L, store),
                "canonical boundary and canonical anchor prove ancestry in O(1)");
        verify(store, never()).getRewardPrevBlockHash(any());
    }

    /**
     * Validation prewarms a brand-new beacon whose parent is the confirmed head.
     * The anchor has no confirmed row of its own yet, but one step back reaches
     * the confirmed chain, so a canonical leak boundary is still answered
     * without walking the whole reward ancestry for every boundary.
     */
    @Test
    void aCanonicalBoundaryUnderAnUnconfirmedBeaconIsAnsweredWithoutTheFullWalk()
            throws Exception {
        SettlementReferences.clearRewardStepCacheForTest();
        Sha256Hash boundary = Sha256Hash.of("unconfirmed-anchor-boundary".getBytes());
        Sha256Hash anchor = Sha256Hash.of("unconfirmed-anchor".getBytes());
        Sha256Hash parent = Sha256Hash.of("unconfirmed-anchor-parent".getBytes());
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(boundary)).thenReturn(null);
        when(store.get(anchor)).thenReturn(null);
        when(store.get(parent)).thenReturn(null);
        when(store.getRewardChainLength(boundary)).thenReturn(2_312L);
        when(store.getRewardChainLength(anchor)).thenReturn(29_298L);
        when(store.getRewardPrevBlockHash(anchor)).thenReturn(parent);
        when(store.getRewardChainLength(parent)).thenReturn(29_297L);
        when(store.getRewardConfirmedAtHeight(2_312L)).thenReturn(
                new net.bigtai.core.TXReward(boundary, true, false, Sha256Hash.ZERO_HASH, null,
                        2_312L));
        when(store.getRewardConfirmedAtHeight(29_298L)).thenReturn(null);
        when(store.getRewardConfirmedAtHeight(29_297L)).thenReturn(
                new net.bigtai.core.TXReward(parent, true, false, Sha256Hash.ZERO_HASH, null,
                        29_297L));

        assertTrue(SettlementReferences.beaconConfirmedOnAncestryAtOrBelow(boundary, anchor, -1L,
                store), "unconfirmed anchor one step above the confirmed head proves ancestry");
        verify(store, never()).getRewardPrevBlockHash(parent);
    }

    @Test
    void boundedToTheSameLimitAsConfirmation() throws Exception {
        BlockStoreInterface store = transferStore();
        List<Sha256Hash> selected = SettlementReferences.select(new LinkedHashSet<>(refs(100)), store, BEACON);
        assertEquals(SettlementReferences.MAX_PER_CYCLE, selected.size());
    }

    @Test
    void selectionDoesNotDependOnInputIterationOrder() throws Exception {
        BlockStoreInterface store = transferStore();
        List<Sha256Hash> refs = refs(60);
        Set<Sha256Hash> forward = new LinkedHashSet<>(refs);
        List<Sha256Hash> shuffled = new ArrayList<>(refs);
        Collections.reverse(shuffled);
        Set<Sha256Hash> backward = new LinkedHashSet<>(shuffled);

        assertEquals(SettlementReferences.select(forward, store, BEACON),
                SettlementReferences.select(backward, store, BEACON));
    }

    @Test
    void exactlyTheFortySmallestHashesSettleAndTheRestWait() throws Exception {
        BlockStoreInterface store = transferStore();
        List<Sha256Hash> refs = refs(41);
        List<Sha256Hash> sorted = new ArrayList<>(refs);
        sorted.sort(BY_HASH);
        List<Sha256Hash> expectedSelected = new ArrayList<>(sorted.subList(0, 40));
        Sha256Hash expectedExcluded = sorted.get(40);

        List<Sha256Hash> selected = SettlementReferences.select(new LinkedHashSet<>(refs), store, BEACON);

        assertEquals(expectedSelected, selected, "the same 40 hashes in the same order");
        assertFalse(selected.contains(expectedExcluded), "the 41st hash is not settled this cycle");
        assertEquals(List.of(expectedExcluded),
                SettlementReferences.select(new LinkedHashSet<>(List.of(expectedExcluded)), store, BEACON));
    }

    @Test
    void selectForBeaconBoundsRetainedRecordedAcceptedReferences() throws Exception {
        BlockStoreInterface store = transferStore();
        List<Sha256Hash> accepted = refs("accepted-", 65);
        Set<Sha256Hash> acceptedSet = new LinkedHashSet<>(accepted);
        Set<Sha256Hash> declared = new LinkedHashSet<>(accepted);
        declared.addAll(refs("new-", 50));
        ReferenceVerdicts.BranchRecorded recorded =
                new ReferenceVerdicts.BranchRecorded(acceptedSet, Set.of());

        List<Sha256Hash> forward = SettlementReferences.selectForBeacon(declared, true, BEACON,
                null, store, recorded);
        List<Sha256Hash> reversedDeclared = new ArrayList<>(new LinkedHashSet<>(declared));
        Collections.reverse(reversedDeclared);
        List<Sha256Hash> backward = SettlementReferences.selectForBeacon(
                new LinkedHashSet<>(reversedDeclared), true, BEACON, null, store, recorded);

        assertEquals(SettlementReferences.MAX_PER_CYCLE, forward.size(),
                "an epoch-start sweep with many recorded-accepted references must stay within the per-cycle limit");
        assertEquals(forward, backward, "the capped declaration is deterministic");
        List<Sha256Hash> sortedAccepted = new ArrayList<>(accepted);
        sortedAccepted.sort(BY_HASH);
        assertEquals(sortedAccepted.subList(0, SettlementReferences.MAX_PER_CYCLE), forward,
                "the deterministic hash prefix of retained accepted references is kept");
    }

    @Test
    void selectForBeaconFillsRemainingCapacityWithNewReferences() throws Exception {
        BlockStoreInterface store = transferStore();
        List<Sha256Hash> accepted = refs("accepted-", 25);
        Set<Sha256Hash> acceptedSet = new LinkedHashSet<>(accepted);
        List<Sha256Hash> selectable = refs("new-", 100);
        Set<Sha256Hash> declared = new LinkedHashSet<>(accepted);
        declared.addAll(selectable);
        ReferenceVerdicts.BranchRecorded recorded =
                new ReferenceVerdicts.BranchRecorded(acceptedSet, Set.of());

        List<Sha256Hash> selected = SettlementReferences.selectForBeacon(declared, true, BEACON,
                null, store, recorded);

        assertEquals(SettlementReferences.MAX_PER_CYCLE, selected.size(),
                "retained accepted references consume slots in the per-cycle bound");
        List<Sha256Hash> sortedAccepted = new ArrayList<>(accepted);
        sortedAccepted.sort(BY_HASH);
        assertTrue(selected.containsAll(sortedAccepted), "every retained reference is kept");
        List<Sha256Hash> sortedSelectable = new ArrayList<>(selectable);
        sortedSelectable.sort(BY_HASH);
        assertEquals(sortedSelectable.subList(0, SettlementReferences.MAX_PER_CYCLE - accepted.size()),
                selected.subList(sortedAccepted.size(), selected.size()),
                "new references fill only the remaining capacity in deterministic order");
    }

    @Test
    void l0SelectionIsBoundedOldestFirstAndDeterministic() throws Exception {
        // K2 (2026-12-04 review): the producer must emit the same bounded set
        // confirmation can settle. L0 ranks by (height, hash), so two nodes that
        // received the same references in a different order pick the same 40.
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        List<Sha256Hash> all = refs(120);
        java.util.Map<Sha256Hash, Long> heights = new java.util.HashMap<>();
        for (int i = 0; i < all.size(); i++) {
            Sha256Hash h = all.get(i);
            long height = i / 2L;
            heights.put(h, height);
            when(store.getBlockEvaluationsByhashs(h)).thenReturn(
                    BlockEvaluation.build(h, height, 1, 0, 0, 0, false));
        }
        List<Sha256Hash> forward = SettlementReferences.selectOldest(new LinkedHashSet<>(all), store);
        List<Sha256Hash> reversed = new ArrayList<>(all);
        Collections.reverse(reversed);
        List<Sha256Hash> backward = SettlementReferences.selectOldest(new LinkedHashSet<>(reversed), store);

        assertEquals(SettlementReferences.MAX_PER_CYCLE, forward.size());
        assertEquals(forward, backward);

        List<Sha256Hash> expected = new ArrayList<>(all);
        expected.sort(Comparator.comparingLong((Sha256Hash h) -> heights.get(h)).thenComparing(BY_HASH));
        assertEquals(new ArrayList<>(expected.subList(0, 40)), forward,
                "the oldest 40 by (height, hash) are selected");
        assertFalse(forward.contains(all.get(119)), "the newest reference waits for the next cycle");
    }

    private Block orderFundedBy(Sha256Hash dep, TestParams params) {
        return orderFundedBy(dep, params, 0);
    }

    private Block orderFundedBy(Sha256Hash dep, TestParams params, int unique) {
        Block orderBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(dep, Sha256Hash.of(("funding-tx-" + unique).getBytes(StandardCharsets.UTF_8)), unique,
                new net.bigtai.script.Script(new byte[] {}));
        orderBlock.addTransaction(tx);
        return orderBlock;
    }

    private BlockStoreInterface storeForOrder(Block orderBlock, Sha256Hash order, TestParams params)
            throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(org.mockito.ArgumentMatchers.eq(ReferenceVerdicts.OUTCOME_SERVICE),
                org.mockito.ArgumentMatchers.anyString()))
                .thenReturn(ReferenceVerdicts.frameSummary("B|1\n"));
        Block empty = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_STABLECOIN_POLICY.name(), 0, 0);
        when(store.getBlockWrap(any())).thenAnswer(invocation -> new BlockWrap(empty,
                BlockEvaluation.build(invocation.getArgument(0), 0, -1, 0, 0, 0, false), params));
        when(store.getBlockWrap(order)).thenReturn(
                new BlockWrap(orderBlock, BlockEvaluation.build(order, 0, -1, 0, 0, 0, false), params));
        return store;
    }

    @Test
    void anOrderFundedByHistoryConfirmedBeforeThisBeaconIsSettled() throws Exception {
        TestParams params = new TestParams();
        Sha256Hash dep = Sha256Hash.of("earlier-funding".getBytes(StandardCharsets.UTF_8));
        Block orderBlock = orderFundedBy(dep, params);
        Sha256Hash order = orderBlock.getHash();
        BlockStoreInterface store = storeForOrder(orderBlock, order, params);
        when(store.getBlockEvaluationsByhashs(dep))
                .thenReturn(BlockEvaluation.build(dep, 1, BEACON - 1, 0, 0, 2, true));
        canonicalConfirmed(store, dep, BEACON - 1);

        assertEquals(List.of(order), SettlementReferences.select(Set.of(order), store, BEACON));
    }

    @Test
    void selectionWithAnchorUsesRewardInfoNotLocalConfirmation() throws Exception {
        TestParams params = new TestParams();
        Sha256Hash dep = Sha256Hash.of("content-confirmed-funding".getBytes(StandardCharsets.UTF_8));
        Block orderBlock = orderFundedBy(dep, params);
        Sha256Hash order = orderBlock.getHash();
        BlockStoreInterface store = storeForOrder(orderBlock, order, params);
        // This node's own evaluation says "unconfirmed".
        when(store.getBlockEvaluationsByhashs(dep))
                .thenReturn(BlockEvaluation.build(dep, 1, -1, 0, 0, 0, false));

        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(params);
        Block anchor = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction anchorTx = new Transaction(params);
        anchorTx.setData(new net.bigtai.core.RewardInfo(genesis.getHash(),
                new HashSet<>(Set.of(dep)), BEACON - 1).toByteArray());
        anchor.addTransaction(anchorTx);
        when(store.get(anchor.getHash())).thenReturn(anchor);
        when(store.get(genesis.getHash())).thenReturn(genesis);
        when(store.getPosState(org.mockito.ArgumentMatchers.eq(ReferenceVerdicts.OUTCOME_SERVICE),
                org.mockito.ArgumentMatchers.eq("sum|" + net.bigtai.core.Utils.HEX.encode(
                        anchor.getHash().getBytes()))))
                .thenReturn(ReferenceVerdicts.frameSummary("B|1\nA|" + dep + "\n"));

        // Legacy (no anchor) is node-local, so it defers.
        assertTrue(SettlementReferences.select(Set.of(order), store, BEACON).isEmpty());
        // The beacon's own reward content proves the funding was confirmed by
        // an earlier beacon, so every node settles the order.
        assertEquals(List.of(order),
                SettlementReferences.select(Set.of(order), store, BEACON, anchor.getHash()));
    }

    @Test
    void anOrderFundedByTheSameBeaconIsDeferredEvenAfterItConfirms() throws Exception {
        TestParams params = new TestParams();
        Sha256Hash dep = Sha256Hash.of("same-beacon-funding".getBytes(StandardCharsets.UTF_8));
        Block orderBlock = orderFundedBy(dep, params);
        Sha256Hash order = orderBlock.getHash();
        BlockStoreInterface store = storeForOrder(orderBlock, order, params);
        // The funding block was confirmed by THIS beacon. Virtual payout
        // generation ran before that confirmation, so the order must stay
        // deferred; otherwise the two stages disagree.
        when(store.getBlockEvaluationsByhashs(dep))
                .thenReturn(BlockEvaluation.build(dep, 1, BEACON, 0, 0, 2, true));
        canonicalConfirmed(store, dep, BEACON);

        assertTrue(SettlementReferences.select(Set.of(order), store, BEACON).isEmpty());
    }

    @Test
    void anUnconfirmedFundingBlockInTheReferenceSetDefersTheOrder() throws Exception {
        TestParams params = new TestParams();
        Sha256Hash dep = Sha256Hash.of("unconfirmed-funding".getBytes(StandardCharsets.UTF_8));
        Block orderBlock = orderFundedBy(dep, params);
        Sha256Hash order = orderBlock.getHash();
        BlockStoreInterface store = storeForOrder(orderBlock, order, params);
        when(store.getBlockType(dep)).thenReturn(BlockType.BLOCKTYPE_STABLECOIN_POLICY);
        when(store.getBlockEvaluationsByhashs(dep))
                .thenReturn(BlockEvaluation.build(dep, 1, -1, 0, 0, 0, false));

        List<Sha256Hash> selected = SettlementReferences.select(Set.of(order, dep), store, BEACON);
        assertFalse(selected.contains(order), "the order is deferred until its funding is final");
        // The funding transfer itself is ordinary work and may still confirm;
        // it is not pulled in *for* the deferred order.
        assertTrue(selected.contains(dep));
    }

    @Test
    void anUnknownFundingBlockDefersTheOrder() throws Exception {
        TestParams params = new TestParams();
        Sha256Hash dep = Sha256Hash.of("missing-funding".getBytes(StandardCharsets.UTF_8));
        Block orderBlock = orderFundedBy(dep, params);
        Sha256Hash order = orderBlock.getHash();
        BlockStoreInterface store = storeForOrder(orderBlock, order, params);
        // No evaluation row: not confirmed, so not final.
        assertTrue(SettlementReferences.select(Set.of(order), store, BEACON).isEmpty());
    }

    /** A beacon chain whose RewardInfo headers reference nothing. */
    private List<Block> emptyBeaconChain(TestParams params, Block genesis, int fromChainlength,
            int toChainlength) {
        List<Block> beacons = new ArrayList<>();
        Sha256Hash prev = genesis.getHash();
        for (int cl = fromChainlength; cl <= toChainlength; cl++) {
            Block beacon = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                    BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
            Transaction tx = new Transaction(params);
            tx.setData(new net.bigtai.core.RewardInfo(prev, new HashSet<>(), cl).toByteArray());
            beacon.addTransaction(tx);
            beacons.add(beacon);
            prev = beacon.getHash();
        }
        return beacons;
    }

    /**
     * 2026-12-24 bridge drill: the ancestry walk is bounded by
     * CHAINLENGTH_CUTOFF beacons, so a wallet output minted hundreds of
     * chainlengths ago is absent from the window. Treating that absence as
     * "unconfirmed" deferred the burn block that spent it forever (no beacon
     * ever referenced it). A funding block whose canonical reward position is
     * strictly below the window floor was confirmed by an earlier beacon.
     */
    @Test
    void aFundingBlockConfirmedBeforeTheAncestryWindowStillSettles() throws Exception {
        TestParams params = new TestParams();
        Sha256Hash dep = Sha256Hash.of("old-funding".getBytes(StandardCharsets.UTF_8));
        Block orderBlock = orderFundedBy(dep, params);
        Sha256Hash order = orderBlock.getHash();
        BlockStoreInterface store = storeForOrder(orderBlock, order, params);

        Block genesis = UtilGeneseBlock.createGenesis(params);
        when(store.get(genesis.getHash())).thenReturn(genesis);
        List<Block> beacons = emptyBeaconChain(params, genesis, 1, 60);
        for (Block beacon : beacons) {
            when(store.get(beacon.getHash())).thenReturn(beacon);
        }
        Block anchor = beacons.get(beacons.size() - 1);
        // The window walks 40 beacons back from the anchor (60 -> 21).
        canonicalConfirmed(store, dep, 5);

        assertEquals(List.of(order),
                SettlementReferences.select(Set.of(order), store, 61, anchor.getHash()),
                "a funding block confirmed before the walked window is final");
    }

    /**
     * The complement: a canonical confirmation INSIDE the walked window that
     * the walk did not see is a disagreement, not proof, so it still defers.
     */
    @Test
    void aFundingBlockCanonicalInsideTheWindowButAbsentFromTheWalkDefers() throws Exception {
        TestParams params = new TestParams();
        Sha256Hash dep = Sha256Hash.of("window-gap-funding".getBytes(StandardCharsets.UTF_8));
        Block orderBlock = orderFundedBy(dep, params);
        Sha256Hash order = orderBlock.getHash();
        BlockStoreInterface store = storeForOrder(orderBlock, order, params);

        Block genesis = UtilGeneseBlock.createGenesis(params);
        when(store.get(genesis.getHash())).thenReturn(genesis);
        List<Block> beacons = emptyBeaconChain(params, genesis, 1, 60);
        for (Block beacon : beacons) {
            when(store.get(beacon.getHash())).thenReturn(beacon);
        }
        Block anchor = beacons.get(beacons.size() - 1);
        canonicalConfirmed(store, dep, 40);

        assertTrue(SettlementReferences.select(Set.of(order), store, 61, anchor.getHash()).isEmpty(),
                "a window position the walk did not see defers instead of settling");
    }

    @Test
    void aVetoedFundingBlockIsNeverConfirmedSoTheOrderIsDeferred() throws Exception {
        TestParams params = new TestParams();
        Sha256Hash dep = Sha256Hash.of("vetoed-funding".getBytes(StandardCharsets.UTF_8));
        Block orderBlock = orderFundedBy(dep, params);
        Sha256Hash order = orderBlock.getHash();
        BlockStoreInterface store = storeForOrder(orderBlock, order, params);
        when(store.getBlockEvaluationsByhashs(dep))
                .thenReturn(BlockEvaluation.build(dep, 1, -1, 0, 0, -1, false));

        assertTrue(SettlementReferences.select(Set.of(order), store, BEACON).isEmpty());
    }

    @Test
    void deferredOrdersDoNotStarveTheTransferAndSettleOnceItConfirms() throws Exception {
        // Reviewer's backlog: 40 orders rank ahead of the transfer T that
        // funds them, and T itself is funded by confirmed history. Beacon 1
        // selects T (not nothing); after T confirms, the next beacon selects
        // the 40 orders that T backs. Each order spends a REAL output of T:
        // the (block hash, transaction hash, output index) tuple is asserted.
        TestParams params = new TestParams();
        Sha256Hash anchor = Sha256Hash.of("final-anchor".getBytes(StandardCharsets.UTF_8));

        Block transferBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction transferTx = new Transaction(params);
        transferTx.addInput(anchor, Sha256Hash.of("anchor-tx".getBytes(StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        for (int i = 0; i < 40; i++) {
            transferTx.addOutput(new net.bigtai.core.Coin(java.math.BigInteger.valueOf(i + 1), new byte[] { 1 }),
                    new net.bigtai.script.Script(new byte[] {}));
        }
        transferBlock.addTransaction(transferTx);
        Sha256Hash transfer = transferBlock.getHash();
        Sha256Hash transferTxHash = transferTx.getHash();
        assertEquals(40, transferTx.getOutputs().size(), "the funding transfer has 40 real outputs");

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockType(any())).thenReturn(BlockType.BLOCKTYPE_TRANSFER);
        when(store.getBlockType(transfer)).thenReturn(BlockType.BLOCKTYPE_TRANSFER);
        when(store.getBlockWrap(transfer)).thenReturn(
                new BlockWrap(transferBlock, BlockEvaluation.build(transfer, 1, -1, 0, 0, 0, false), params));
        when(store.getBlockEvaluationsByhashs(anchor))
                .thenReturn(BlockEvaluation.build(anchor, 1, BEACON - 9, 0, 0, 2, true));
        canonicalConfirmed(store, anchor, BEACON - 9);

        Set<Sha256Hash> refs = new LinkedHashSet<>();
        List<Sha256Hash> orders = new ArrayList<>();
        Set<String> spentOutpoints = new HashSet<>();
        for (int i = 0; i < 40; i++) {
            Block order = orderSpending(transfer, transferTxHash, i, params, transfer);
            TransactionInput input = order.getTransactions().get(0).getInputs().get(0);
            assertTrue(order.getHash().toString().compareTo(transfer.toString()) < 0,
                    "the order ranks ahead of the transfer");
            assertEquals(1, order.getTransactions().get(0).getInputs().size());
            assertEquals(transfer, input.getOutpoint().getBlockHash());
            assertEquals(transferTxHash, input.getOutpoint().getTxHash());
            assertEquals((long) i, input.getOutpoint().getIndex());
            assertTrue(spentOutpoints.add(transfer + ":" + transferTxHash + ":" + i),
                    "each order spends a distinct (block, tx, index) outpoint");
            Sha256Hash orderHash = order.getHash();
            orders.add(orderHash);
            refs.add(orderHash);
            when(store.getBlockType(orderHash)).thenReturn(BlockType.BLOCKTYPE_ORDER_OPEN);
            when(store.getBlockWrap(orderHash)).thenReturn(
                    new BlockWrap(order, BlockEvaluation.build(orderHash, 0, -1, 0, 0, 0, false), params));
        }
        assertEquals(40, spentOutpoints.size(), "all 40 outputs are claimed exactly once");
        refs.add(transfer);
        // T is pending at beacon 1.
        when(store.getBlockEvaluationsByhashs(transfer))
                .thenReturn(BlockEvaluation.build(transfer, 1, -1, 0, 0, 0, false));

        assertEquals(List.of(transfer), SettlementReferences.select(refs, store, BEACON),
                "the eligible transfer is selected even though 40 orders rank ahead");

        // T confirmed in the previous beacon: the orders that spend its
        // outputs are now eligible and fill the set.
        when(store.getBlockEvaluationsByhashs(transfer))
                .thenReturn(BlockEvaluation.build(transfer, 1, BEACON, 0, 0, 2, true));
        canonicalConfirmed(store, transfer, BEACON);
        List<Sha256Hash> next = SettlementReferences.select(refs, store, BEACON + 1);
        assertEquals(40, next.size());
        assertTrue(next.containsAll(orders), "all 40 orders backed by T become eligible");
        assertFalse(next.contains(transfer), "the already-confirmed T is not needed again");
    }

    /**
     * Builds an order-open block that spends exactly (sourceBlock, sourceTx,
     * index) and whose block hash sorts before {@code upperBound}, so the
     * backlog ranking is deterministic without faking the outpoint.
     */
    private Block orderSpending(Sha256Hash sourceBlock, Sha256Hash sourceTx, int index, TestParams params,
            Sha256Hash upperBound) {
        for (int attempt = 0; attempt < 2048; attempt++) {
            Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                    BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
            Transaction tx = new Transaction(params);
            tx.addInput(sourceBlock, sourceTx, index, new net.bigtai.script.Script(new byte[] {}));
            block.addTransaction(tx);
            for (int marker = 0; marker < attempt; marker++) {
                Transaction extra = new Transaction(params);
                extra.setData(("marker-" + index + "-" + marker).getBytes(StandardCharsets.UTF_8));
                block.addTransaction(extra);
            }
            if (block.getHash().toString().compareTo(upperBound.toString()) < 0) {
                return block;
            }
        }
        throw new IllegalStateException("could not build an order below the transfer hash");
    }

    @Test
    void aTransferWithAPendingSourceIsDeferredUntilItConfirms() throws Exception {
        TestParams params = new TestParams();
        Sha256Hash source = Sha256Hash.of("pending-transfer-source".getBytes(StandardCharsets.UTF_8));
        Block transferBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(source, Sha256Hash.of("src-tx".getBytes(StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        transferBlock.addTransaction(tx);
        Sha256Hash transfer = transferBlock.getHash();

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockType(transfer)).thenReturn(BlockType.BLOCKTYPE_TRANSFER);
        when(store.getBlockWrap(transfer)).thenReturn(
                new BlockWrap(transferBlock, BlockEvaluation.build(transfer, 1, -1, 0, 0, 0, false), params));
        when(store.getBlockEvaluationsByhashs(source))
                .thenReturn(BlockEvaluation.build(source, 1, -1, 0, 0, 0, false));

        assertTrue(SettlementReferences.select(Set.of(transfer), store, BEACON).isEmpty(),
                "a transfer cannot confirm while its source is pending");

        when(store.getBlockEvaluationsByhashs(source))
                .thenReturn(BlockEvaluation.build(source, 1, BEACON, 0, 0, 2, true));
        canonicalConfirmed(store, source, BEACON);
        assertEquals(List.of(transfer), SettlementReferences.select(Set.of(transfer), store, BEACON + 1),
                "once the source is confirmed earlier, the transfer is eligible");
    }

    @Test
    void aPolicyBlockWithAPendingFeeInputIsDeferred() throws Exception {
        // A policy block is not inputless: the wallet adds a BIG fee input and
        // can create change. Its change must not become order funding until
        // that fee source has confirmed.
        TestParams params = new TestParams();
        Sha256Hash fee = Sha256Hash.of("policy-fee".getBytes(StandardCharsets.UTF_8));
        Block policy = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_STABLECOIN_POLICY.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(fee, Sha256Hash.of("fee-tx".getBytes(StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        policy.addTransaction(tx);
        Sha256Hash hash = policy.getHash();

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockWrap(hash)).thenReturn(
                new BlockWrap(policy, BlockEvaluation.build(hash, 0, -1, 0, 0, 0, false), params));
        when(store.getBlockEvaluationsByhashs(fee))
                .thenReturn(BlockEvaluation.build(fee, 1, -1, 0, 0, 0, false));

        assertTrue(SettlementReferences.select(Set.of(hash), store, BEACON).isEmpty(),
                "a policy block with a pending fee input is deferred");

        when(store.getBlockEvaluationsByhashs(fee))
                .thenReturn(BlockEvaluation.build(fee, 1, BEACON, 0, 0, 2, true));
        canonicalConfirmed(store, fee, BEACON);
        assertEquals(List.of(hash), SettlementReferences.select(Set.of(hash), store, BEACON + 1));
    }

    @Test
    void anInputBearingBlockOfAnyTypeIsDeferredUntilItsSourceConfirms() throws Exception {
        // CROSSTANGLE is not transfer/order but can create an output an order
        // spends; the funding rule must not be a type whitelist.
        TestParams params = new TestParams();
        Sha256Hash source = Sha256Hash.of("cross-source".getBytes(StandardCharsets.UTF_8));
        Block cross = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(source, Sha256Hash.of("cross-tx".getBytes(StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        cross.addTransaction(tx);
        Sha256Hash crossHash = cross.getHash();

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockType(crossHash)).thenReturn(BlockType.BLOCKTYPE_CROSSTANGLE);
        when(store.getBlockWrap(crossHash)).thenReturn(
                new BlockWrap(cross, BlockEvaluation.build(crossHash, 0, -1, 0, 0, 0, false), params));
        when(store.getBlockEvaluationsByhashs(source))
                .thenReturn(BlockEvaluation.build(source, 1, -1, 0, 0, 0, false));

        assertTrue(SettlementReferences.select(Set.of(crossHash), store, BEACON).isEmpty(),
                "an input-bearing CROSSTANGLE block waits for its source");

        when(store.getBlockEvaluationsByhashs(source))
                .thenReturn(BlockEvaluation.build(source, 1, BEACON, 0, 0, 2, true));
        canonicalConfirmed(store, source, BEACON);
        assertEquals(List.of(crossHash), SettlementReferences.select(Set.of(crossHash), store, BEACON + 1));
    }

    @Test
    void anInputlessIssuanceBlockIsEligibleImmediately() throws Exception {
        TestParams params = new TestParams();
        Block issuance = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TOKEN_CREATION.name(), 0, 0);
        // No transactions/inputs: a pure issuance keeps its own rules.
        Sha256Hash hash = issuance.getHash();

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockType(hash)).thenReturn(BlockType.BLOCKTYPE_TOKEN_CREATION);
        when(store.getBlockWrap(hash)).thenReturn(
                new BlockWrap(issuance, BlockEvaluation.build(hash, 0, -1, 0, 0, 0, false), params));

        assertEquals(List.of(hash), SettlementReferences.select(Set.of(hash), store, BEACON));
    }

    @Test
    void aReReferencedConfirmedFundingBlockIsNotReConfirmed() throws Exception {
        // A confirmed transfer re-referenced by a later beacon must not be
        // selected as new work: re-confirming would overwrite its original
        // height and invalidate the strict "funding confirmed earlier" proof.
        TestParams params = new TestParams();
        Sha256Hash anchor = Sha256Hash.of("re-anchor".getBytes(StandardCharsets.UTF_8));
        Block depBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction depTx = new Transaction(params);
        depTx.addInput(anchor, Sha256Hash.of("anchor-tx".getBytes(StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        depBlock.addTransaction(depTx);
        Sha256Hash dep = depBlock.getHash();
        Block orderBlock = orderFundedBy(dep, params);
        Sha256Hash order = orderBlock.getHash();

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockType(any())).thenReturn(BlockType.BLOCKTYPE_STABLECOIN_POLICY);
        when(store.getBlockType(dep)).thenReturn(BlockType.BLOCKTYPE_TRANSFER);
        when(store.getBlockType(order)).thenReturn(BlockType.BLOCKTYPE_ORDER_OPEN);
        when(store.getBlockWrap(order)).thenReturn(
                new BlockWrap(orderBlock, BlockEvaluation.build(order, 0, -1, 0, 0, 0, false), params));
        when(store.getBlockEvaluationsByhashs(anchor))
                .thenReturn(BlockEvaluation.build(anchor, 1, 1, 0, 0, 2, true));
        canonicalConfirmed(store, anchor, 1);
        when(store.getBlockEvaluationsByhashs(dep))
                .thenReturn(BlockEvaluation.build(dep, 1, BEACON - 1, 0, 0, 2, true));
        canonicalConfirmed(store, dep, BEACON - 1);

        assertEquals(List.of(order), SettlementReferences.select(Set.of(order, dep), store, BEACON),
                "the confirmed transfer is historical, the dependent order is the new work");
        assertEquals(List.of(order), SettlementReferences.select(Set.of(order, dep), store, BEACON),
                "replay selects the same set; the funding height is not rewritten");
    }

    /**
     * L0-1: two nodes that received the same 41 references in opposite order
     * (opposite local insertion times) must settle the same 40: the lowest
     * DAG heights, block hash as the tie-break.
     */
    @Test
    void l0SelectionIgnoresLocalInsertionTime() throws Exception {
        List<Sha256Hash> refs = refs(41);
        // Heights: the first 20 share height 1, the rest are higher, so the hash
        // tie-break decides which height-1 blocks win only if needed.
        java.util.function.ToLongFunction<Sha256Hash> height = h -> refs.indexOf(h) < 20 ? 1 : 2 + refs.indexOf(h);
        BlockStoreInterface early = mock(BlockStoreInterface.class);
        BlockStoreInterface late = mock(BlockStoreInterface.class);
        when(early.getBlockEvaluationsByhashs(any())).thenAnswer(invocation -> {
            Sha256Hash hash = invocation.getArgument(0);
            return BlockEvaluation.build(hash, height.applyAsLong(hash), -1, 0, refs.indexOf(hash) + 1L, 0, false);
        });
        when(late.getBlockEvaluationsByhashs(any())).thenAnswer(invocation -> {
            Sha256Hash hash = invocation.getArgument(0);
            return BlockEvaluation.build(hash, height.applyAsLong(hash), -1, 0, 1_000L - refs.indexOf(hash), 0, false);
        });

        List<Sha256Hash> a = SettlementReferences.selectOldest(new LinkedHashSet<>(refs), early);
        List<Sha256Hash> reversed = new ArrayList<>(refs);
        java.util.Collections.reverse(reversed);
        List<Sha256Hash> b = SettlementReferences.selectOldest(new LinkedHashSet<>(reversed), late);
        assertEquals(a, b, "local insertion time and set order must not change the settled subset");
        assertEquals(40, a.size());
        assertFalse(a.contains(refs.get(40)), "the highest block is the one deferred");
    }

    @Test
    void l0SelectionDefersOnAMissingEvaluation() throws Exception {
        List<Sha256Hash> refs = refs(41);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockEvaluationsByhashs(any())).thenAnswer(invocation -> {
            Sha256Hash hash = invocation.getArgument(0);
            return hash.equals(refs.get(7)) ? null : BlockEvaluation.build(hash, 1, -1, 0, 0, 0, false);
        });
        assertThrows(net.bigtai.exception.VerificationException.MissingDependencyException.class,
                () -> SettlementReferences.selectOldest(new LinkedHashSet<>(refs), store));
    }

    @Test
    void smallReferenceSetIsSettledWhollyOnBothPaths() throws Exception {
        List<Sha256Hash> refs = refs(3);
        BlockStoreInterface store = transferStore();
        assertEquals(3, SettlementReferences.select(new LinkedHashSet<>(refs), store, BEACON).size());
        assertEquals(3, SettlementReferences.selectOldest(new LinkedHashSet<>(refs), store).size());
        assertTrue(SettlementReferences.select(Set.of(), store, BEACON).isEmpty());
    }
}
