package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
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
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.store.BlockStoreInterface;

/**
 * The beacon's settlement set is bounded and ordered by immutable data only,
 * so confirmation, matching and virtual payout generation agree and local
 * arrival order cannot choose a different set of funding spends. An ORDER
 * block's unconfirmed funding block is settled with it. The L0 path stays on
 * the historical insertion-time selection.
 */
class SettlementReferencesTest {

    private static final Comparator<Sha256Hash> BY_HASH = Comparator.comparing(Sha256Hash::toString);

    private List<Sha256Hash> refs(int count) {
        List<Sha256Hash> refs = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            refs.add(Sha256Hash.of(("ref-" + i).getBytes(StandardCharsets.UTF_8)));
        }
        return refs;
    }

    /** A store whose blocks are all ordinary transfers unless stubbed otherwise. */
    private BlockStoreInterface transferStore() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockType(any())).thenReturn(BlockType.BLOCKTYPE_TRANSFER);
        return store;
    }

    @Test
    void boundedToTheSameLimitAsConfirmation() throws Exception {
        BlockStoreInterface store = transferStore();
        List<Sha256Hash> selected = SettlementReferences.select(new LinkedHashSet<>(refs(100)), store);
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

        assertEquals(SettlementReferences.select(forward, store), SettlementReferences.select(backward, store));
    }

    @Test
    void exactlyTheFortySmallestHashesSettleAndTheRestWait() throws Exception {
        BlockStoreInterface store = transferStore();
        List<Sha256Hash> refs = refs(41);
        List<Sha256Hash> sorted = new ArrayList<>(refs);
        sorted.sort(BY_HASH);
        List<Sha256Hash> expectedSelected = new ArrayList<>(sorted.subList(0, 40));
        Sha256Hash expectedExcluded = sorted.get(40);

        List<Sha256Hash> selected = SettlementReferences.select(new LinkedHashSet<>(refs), store);

        assertEquals(expectedSelected, selected, "the same 40 hashes in the same order");
        assertFalse(selected.contains(expectedExcluded), "the 41st hash is not settled this cycle");
        // Re-running the selection over the remaining reference set (the next
        // beacon still carries the unconfirmed block) picks it up.
        List<Sha256Hash> nextCycle = SettlementReferences
                .select(new LinkedHashSet<>(List.of(expectedExcluded)), store);
        assertEquals(List.of(expectedExcluded), nextCycle);
    }

    @Test
    void anOrdersUnconfirmedFundingBlockIsSettledWithIt() throws Exception {
        // dep sorts last: it would fall outside the hash-ranked 40.
        byte[] depBytes = new byte[32];
        java.util.Arrays.fill(depBytes, (byte) 0xff);
        Sha256Hash dep = Sha256Hash.wrap(depBytes);

        TestParams params = new TestParams();
        Block orderBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(dep, Sha256Hash.of("funding-tx".getBytes(StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        orderBlock.addTransaction(tx);
        Sha256Hash order = orderBlock.getHash();

        Set<Sha256Hash> refs = new LinkedHashSet<>();
        for (int i = 0; i < 39; i++) {
            byte[] filler = new byte[32];
            filler[0] = 0x01;
            filler[1] = (byte) i;
            refs.add(Sha256Hash.wrap(filler));
        }
        refs.add(order);
        refs.add(dep);

        // Sanity: the order is inside the ranked 40 and its funding block is
        // the one that falls outside it.
        List<Sha256Hash> ranked = new ArrayList<>(refs);
        ranked.sort(BY_HASH);
        assertTrue(ranked.subList(0, 40).contains(order));
        assertEquals(dep, ranked.get(40));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockType(any())).thenReturn(BlockType.BLOCKTYPE_TRANSFER);
        when(store.getBlockType(order)).thenReturn(BlockType.BLOCKTYPE_ORDER_OPEN);
        when(store.getBlockWrap(order)).thenReturn(
                new BlockWrap(orderBlock, BlockEvaluation.build(order, 0, -1, 0, 0, 0, false), params));

        List<Sha256Hash> selected = SettlementReferences.select(refs, store);
        assertTrue(selected.contains(order));
        assertTrue(selected.contains(dep), "the unconfirmed funding block settles with the order");
        assertEquals(41, selected.size(), "40 ranked references plus one funding companion");
    }

    private Block orderFundedBy(Sha256Hash dep, TestParams params) {
        Block orderBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(dep, Sha256Hash.of("funding-tx".getBytes(StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        orderBlock.addTransaction(tx);
        return orderBlock;
    }

    private BlockStoreInterface storeForOrder(Block orderBlock, Sha256Hash order, TestParams params)
            throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockType(any())).thenReturn(BlockType.BLOCKTYPE_TRANSFER);
        when(store.getBlockType(order)).thenReturn(BlockType.BLOCKTYPE_ORDER_OPEN);
        when(store.getBlockWrap(order)).thenReturn(
                new BlockWrap(orderBlock, BlockEvaluation.build(order, 0, -1, 0, 0, 0, false), params));
        return store;
    }

    @Test
    void anOrdersAlreadyConfirmedFundingIsNotPulledIn() throws Exception {
        TestParams params = new TestParams();
        Sha256Hash dep = Sha256Hash.of("confirmed-funding".getBytes(StandardCharsets.UTF_8));
        Block orderBlock = orderFundedBy(dep, params);
        Sha256Hash order = orderBlock.getHash();
        BlockStoreInterface store = storeForOrder(orderBlock, order, params);
        when(store.getBlockEvaluationsByhashs(dep))
                .thenReturn(BlockEvaluation.build(dep, 1, 1, 0, 0, 2, true));

        List<Sha256Hash> selected = SettlementReferences.select(Set.of(order), store);
        assertEquals(List.of(order), selected);
    }

    @Test
    void anOrdersUnconfirmedOutOfSetFundingDefersTheOrder() throws Exception {
        TestParams params = new TestParams();
        Sha256Hash dep = Sha256Hash.of("missing-funding".getBytes(StandardCharsets.UTF_8));
        Block orderBlock = orderFundedBy(dep, params);
        Sha256Hash order = orderBlock.getHash();
        BlockStoreInterface store = storeForOrder(orderBlock, order, params);
        // Not in this beacon's references and not confirmed: the order's value
        // is not final, so it may not settle. It stays unconfirmed for retry.
        when(store.getBlockEvaluationsByhashs(dep))
                .thenReturn(BlockEvaluation.build(dep, 1, -1, 0, 0, 0, false));

        assertTrue(SettlementReferences.select(Set.of(order), store).isEmpty());
    }

    @Test
    void l0KeepsInsertionTimeOrderEvenWhenItDiffersFromHashOrder() throws Exception {
        List<Sha256Hash> refs = refs(41);
        // Oldest = insertion time 1 .. 41; hash order is unrelated.
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockEvaluationsByhashs(any())).thenAnswer(invocation -> {
            Sha256Hash hash = invocation.getArgument(0);
            int index = refs.indexOf(hash);
            return BlockEvaluation.build(hash, 0, -1, 0, index + 1L, 0, false);
        });

        List<Sha256Hash> l0 = SettlementReferences.selectOldest(new LinkedHashSet<>(refs), store);
        assertEquals(new ArrayList<>(refs.subList(0, 40)), l0, "L0 still settles the oldest 40");

        BlockStoreInterface l1Store = transferStore();
        List<Sha256Hash> l1 = SettlementReferences.select(new LinkedHashSet<>(refs), l1Store);
        assertNotEquals(l0, l1, "the ORDER chain uses a different, chain-data ordering");
    }

    @Test
    void smallReferenceSetIsSettledWhollyOnBothPaths() throws Exception {
        List<Sha256Hash> refs = refs(3);
        BlockStoreInterface store = transferStore();
        assertEquals(3, SettlementReferences.select(new LinkedHashSet<>(refs), store).size());
        assertEquals(3, SettlementReferences.selectOldest(new LinkedHashSet<>(refs), store).size());
        assertTrue(SettlementReferences.select(Set.of(), store).isEmpty());
    }
}
