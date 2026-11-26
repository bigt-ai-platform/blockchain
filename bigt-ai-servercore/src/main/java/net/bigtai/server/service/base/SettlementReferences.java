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
 * The blocks a beacon settles: a bounded subset of its reference list.
 *
 * <p>Two paths exist on purpose. The ORDER (L1) path selects in a stable order
 * derived from the immutable reference hashes only, so confirmation, the
 * matcher and virtual payout generation all settle the same set and two nodes
 * that received the same blocks in a different order produce the same result.
 * The L0 path keeps its historical "oldest by local insertion time" order
 * unchanged; a chain without an order book must not change which ordinary
 * blocks confirm because of an L1 rule.</p>
 *
 * <p>The L1 selector takes no store argument: it cannot be influenced by a
 * mutable evaluation row, and a database read can never change which block
 * falls outside the cutoff. A read failure therefore cannot re-rank the set —
 * there is no read.</p>
 */
public final class SettlementReferences {

    /** Bounded per cycle: at most this many referenced blocks are settled. */
    public static final int MAX_PER_CYCLE = 40;

    private static final Comparator<Sha256Hash> BY_HASH = Comparator.comparing(Sha256Hash::toString);

    private SettlementReferences() {
    }

    /**
     * Select the blocks a reward chain settles on an ORDER chain.
     *
     * <p>Pure function of the reference set: sort by block hash, take the
     * first {@value #MAX_PER_CYCLE}. Blocks that were not confirmed are still
     * referenced by the next beacon (the proposal sweeps every unconfirmed
     * block), so a hash-ordered slice makes progress exactly like an
     * age-ordered one — it just cannot depend on node-local state.</p>
     */
    public static List<Sha256Hash> select(Set<Sha256Hash> refs) {
        if (refs == null || refs.isEmpty()) {
            return List.of();
        }
        List<Sha256Hash> ordered = new ArrayList<>(refs);
        ordered.sort(BY_HASH);
        if (ordered.size() <= MAX_PER_CYCLE) {
            return ordered;
        }
        return new ArrayList<>(ordered.subList(0, MAX_PER_CYCLE));
    }

    /**
     * The historical L0 selection: oldest locally-observed block first, using
     * the evaluation insertion time. Kept byte-for-byte in behaviour for
     * chains that have no ORDER settlement seam registered.
     */
    public static List<Sha256Hash> selectOldest(Set<Sha256Hash> refs, BlockStoreInterface store)
            throws BlockStoreException {
        if (refs == null || refs.isEmpty()) {
            return List.of();
        }
        if (refs.size() <= MAX_PER_CYCLE) {
            return new ArrayList<>(refs);
        }
        List<Sha256Hash> ordered = new ArrayList<>(refs);
        ordered.sort(Comparator.comparingLong((Sha256Hash h) -> {
            try {
                BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(h);
                return evaluation == null ? Long.MAX_VALUE : evaluation.getInsertTime();
            } catch (BlockStoreException e) {
                return Long.MAX_VALUE;
            }
        }));
        return new ArrayList<>(ordered.subList(0, MAX_PER_CYCLE));
    }
}
