package net.bigtai.server.service.base;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.store.BlockStoreInterface;

/**
 * The blocks a beacon settles: a bounded, DETERMINISTIC subset of its
 * reference list. Confirmation and the order matcher must both use this set —
 * previously confirmation confirmed at most 40 references ordered by local
 * insertion time while the matcher used the entire list, so an order could be
 * matched and paid in a beacon whose funding block was not confirmed (and a
 * different arrival order could pick a different subset on each node).
 *
 * <p>Ordering uses chain data only: block evaluation chainlength, then block
 * hash. Node-local insertion time is never consulted.</p>
 */
public final class SettlementReferences {

    /** Bounded per cycle: at most this many referenced blocks are settled. */
    public static final int MAX_PER_CYCLE = 40;

    private SettlementReferences() {
    }

    public static List<Sha256Hash> select(Set<Sha256Hash> refs, BlockStoreInterface store)
            throws BlockStoreException {
        if (refs == null || refs.isEmpty()) {
            return List.of();
        }
        List<Sha256Hash> ordered = new ArrayList<>(refs);
        ordered.sort(Comparator
                .comparingLong((Sha256Hash h) -> chainlengthOf(h, store))
                .thenComparing(Sha256Hash::toString));
        if (ordered.size() <= MAX_PER_CYCLE) {
            return ordered;
        }
        return new ArrayList<>(ordered.subList(0, MAX_PER_CYCLE));
    }

    private static long chainlengthOf(Sha256Hash hash, BlockStoreInterface store) {
        try {
            BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(hash);
            return evaluation == null || evaluation.getChainlength() < 0 ? Long.MAX_VALUE
                    : evaluation.getChainlength();
        } catch (BlockStoreException e) {
            return Long.MAX_VALUE;
        }
    }
}
