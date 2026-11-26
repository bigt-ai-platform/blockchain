package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.store.BlockStoreInterface;

/**
 * The beacon's settlement subset is bounded and ordered by chain data only, so
 * confirmation and the matcher agree and local arrival order cannot choose a
 * different set of funding spends.
 */
class SettlementReferencesTest {

    private BlockStoreInterface storeWithChainlengths() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockEvaluationsByhashs(any())).thenAnswer(invocation -> {
            Sha256Hash hash = invocation.getArgument(0);
            // chainlength = first byte of the hash, so ordering is varied.
            long chainlength = hash.getBytes()[0] & 0xff;
            return BlockEvaluation.build(hash, chainlength, 1, 0, 0, 0, true);
        });
        return store;
    }

    private List<Sha256Hash> refs(int count) {
        List<Sha256Hash> refs = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            refs.add(Sha256Hash.of(("ref-" + i).getBytes(StandardCharsets.UTF_8)));
        }
        return refs;
    }

    @Test
    void boundedToTheSameLimitAsConfirmation() throws Exception {
        BlockStoreInterface store = storeWithChainlengths();
        List<Sha256Hash> selected = SettlementReferences.select(new LinkedHashSet<>(refs(100)), store);
        assertEquals(SettlementReferences.MAX_PER_CYCLE, selected.size());
    }

    @Test
    void selectionDoesNotDependOnInputIterationOrder() throws Exception {
        BlockStoreInterface store = storeWithChainlengths();
        List<Sha256Hash> refs = refs(60);

        Set<Sha256Hash> forward = new LinkedHashSet<>(refs);
        List<Sha256Hash> shuffled = new ArrayList<>(refs);
        Collections.reverse(shuffled);
        Set<Sha256Hash> backward = new LinkedHashSet<>(shuffled);

        assertEquals(SettlementReferences.select(forward, store), SettlementReferences.select(backward, store));
    }

    @Test
    void orderedByChainlengthThenHash() throws Exception {
        BlockStoreInterface store = storeWithChainlengths();
        List<Sha256Hash> selected = SettlementReferences.select(new LinkedHashSet<>(refs(50)), store);
        for (int i = 1; i < selected.size(); i++) {
            long previous = store.getBlockEvaluationsByhashs(selected.get(i - 1)).getChainlength();
            long current = store.getBlockEvaluationsByhashs(selected.get(i)).getChainlength();
            assertTrue(previous < current || (previous == current
                    && selected.get(i - 1).toString().compareTo(selected.get(i).toString()) < 0));
        }
    }
}
