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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.store.BlockStoreInterface;

/**
 * The beacon's settlement subset is bounded and ordered by immutable data only,
 * so confirmation, matching and virtual payout generation agree and local
 * arrival order cannot choose a different set of funding spends. The L0 path
 * stays on the historical insertion-time selection.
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

    @Test
    void boundedToTheSameLimitAsConfirmation() {
        List<Sha256Hash> selected = SettlementReferences.select(new LinkedHashSet<>(refs(100)));
        assertEquals(SettlementReferences.MAX_PER_CYCLE, selected.size());
    }

    @Test
    void selectionDoesNotDependOnInputIterationOrder() {
        List<Sha256Hash> refs = refs(60);
        Set<Sha256Hash> forward = new LinkedHashSet<>(refs);
        List<Sha256Hash> shuffled = new ArrayList<>(refs);
        Collections.reverse(shuffled);
        Set<Sha256Hash> backward = new LinkedHashSet<>(shuffled);

        assertEquals(SettlementReferences.select(forward), SettlementReferences.select(backward));
    }

    @Test
    void exactlyTheFortySmallestHashesSettleAndTheRestWait() {
        List<Sha256Hash> refs = refs(41);
        List<Sha256Hash> sorted = new ArrayList<>(refs);
        sorted.sort(BY_HASH);
        List<Sha256Hash> expectedSelected = new ArrayList<>(sorted.subList(0, 40));
        Sha256Hash expectedExcluded = sorted.get(40);

        List<Sha256Hash> selected = SettlementReferences.select(new LinkedHashSet<>(refs));

        assertEquals(expectedSelected, selected, "the same 40 hashes in the same order");
        assertFalse(selected.contains(expectedExcluded), "the 41st hash is not settled this cycle");
        // Re-running the selection over the remaining reference set (the next
        // beacon still carries the unconfirmed block) picks it up.
        List<Sha256Hash> nextCycle = SettlementReferences
                .select(new LinkedHashSet<>(List.of(expectedExcluded)));
        assertEquals(List.of(expectedExcluded), nextCycle);
    }

    @Test
    void selectingTheSameReferenceSetTwiceYieldsTheSamePayoutInputs() {
        // Virtual payout generation and confirmation invoke the matcher twice;
        // the selection must be identical both times.
        Set<Sha256Hash> refs = new LinkedHashSet<>(refs(57));
        assertEquals(SettlementReferences.select(refs), SettlementReferences.select(refs));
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

        List<Sha256Hash> l1 = SettlementReferences.select(new LinkedHashSet<>(refs));
        assertNotEquals(l0, l1, "the ORDER chain uses a different, chain-data ordering");
    }

    @Test
    void smallReferenceSetIsSettledWhollyOnBothPaths() throws Exception {
        List<Sha256Hash> refs = refs(3);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        assertEquals(3, SettlementReferences.select(new LinkedHashSet<>(refs)).size());
        assertEquals(3, SettlementReferences.selectOldest(new LinkedHashSet<>(refs), store).size());
        assertTrue(SettlementReferences.select(Set.of()).isEmpty());
    }
}
