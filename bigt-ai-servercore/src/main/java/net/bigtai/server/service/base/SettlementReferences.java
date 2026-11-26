package net.bigtai.server.service.base;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.store.BlockStoreInterface;

/**
 * The blocks a beacon settles.
 *
 * <p>Two paths exist on purpose. The ORDER (L1) path selects a bounded set in a
 * stable order derived from the immutable reference hashes only, and takes a
 * selected order-open block's unconfirmed funding blocks with it. Confirmation,
 * the matcher and virtual payout generation all use the same set, so two nodes
 * that received the same blocks in a different order produce the same result.
 * The L0 path keeps its historical "oldest by local insertion time" order
 * unchanged; a chain without an order book must not change which ordinary
 * blocks confirm because of an L1 rule.</p>
 *
 * <p>ORDER selection never ranks by a mutable evaluation value. It reads only
 * block bytes (immutable) and the block type. A missing row aborts the
 * calculation with a dependency to retry; it never re-ranks the set.</p>
 */
public final class SettlementReferences {

    /** Ranked subset per cycle: at most this many independently selected blocks. */
    public static final int MAX_PER_CYCLE = 40;

    /**
     * Hard cap on the settled set including funding companions. A selected
     * order may pull in the unconfirmed blocks that fund it, so the set can be
     * larger than {@link #MAX_PER_CYCLE}; it is still bounded and small.
     */
    public static final int MAX_SETTLEMENT_SIZE = MAX_PER_CYCLE * 2;

    private static final Comparator<Sha256Hash> BY_HASH = Comparator.comparing(Sha256Hash::toString);

    private SettlementReferences() {
    }

    /**
     * Select the blocks a reward chain settles on an ORDER chain.
     *
     * <p>The first {@value #MAX_PER_CYCLE} references by block hash are
     * selected. Any order-open block among them that consumes an output of a
     * referenced but not-yet-selected block pulls that funding block into the
     * set, so the order cannot settle before the value that funds it. If the
     * companion cap would be exceeded, the order-open block is deferred: it
     * stays unconfirmed and the next beacon retries it (unconfirmed blocks are
     * re-referenced), by which time the funding block has confirmed.</p>
     *
     * <p>Both decisions use only the reference set and the blocks' immutable
     * bytes. Nothing here depends on whether this beacon has already confirmed
     * a block, so virtual payout generation and confirmation select the same
     * set.</p>
     */
    public static List<Sha256Hash> select(Set<Sha256Hash> refs, BlockStoreInterface store)
            throws BlockStoreException {
        if (refs == null || refs.isEmpty()) {
            return List.of();
        }
        List<Sha256Hash> ordered = new ArrayList<>(refs);
        ordered.sort(BY_HASH);

        LinkedHashSet<Sha256Hash> accepted = new LinkedHashSet<>(
                ordered.subList(0, Math.min(MAX_PER_CYCLE, ordered.size())));
        Map<Sha256Hash, BlockType> typeCache = new HashMap<>();
        Map<Sha256Hash, List<Sha256Hash>> dependencyCache = new HashMap<>();

        // Fixpoint: pulling a funding block can itself be an order-open block
        // with its own funding dependency. Bounded by the set cap.
        for (int round = 0; round < MAX_SETTLEMENT_SIZE; round++) {
            boolean changed = false;
            for (Sha256Hash hash : new ArrayList<>(accepted)) {
                if (!accepted.contains(hash)) {
                    continue;
                }
                if (type(hash, store, typeCache) != BlockType.BLOCKTYPE_ORDER_OPEN) {
                    continue;
                }
                for (Sha256Hash dependency : fundingDependencies(hash, store, dependencyCache)) {
                    if (accepted.contains(dependency) || !refs.contains(dependency)) {
                        // Already settled together, or not part of this
                        // beacon's references (so not an unconfirmed orphan of
                        // this settlement).
                        continue;
                    }
                    if (accepted.size() >= MAX_SETTLEMENT_SIZE) {
                        // No room for both: defer the ORDER block. It remains
                        // unconfirmed and is retried by a later beacon.
                        accepted.remove(hash);
                        changed = true;
                        break;
                    }
                    accepted.add(dependency);
                    changed = true;
                }
            }
            if (!changed) {
                break;
            }
        }

        List<Sha256Hash> result = new ArrayList<>(accepted);
        result.sort(BY_HASH);
        return result;
    }

    /**
     * The blocks whose outputs this order-open block spends. These are the
     * funding (and fee) dependencies that must be settled with it.
     */
    private static List<Sha256Hash> fundingDependencies(Sha256Hash hash, BlockStoreInterface store,
            Map<Sha256Hash, List<Sha256Hash>> cache) throws BlockStoreException {
        List<Sha256Hash> cached = cache.get(hash);
        if (cached != null) {
            return cached;
        }
        BlockWrap wrap = store.getBlockWrap(hash);
        if (wrap == null) {
            throw new VerificationException.MissingDependencyException();
        }
        Set<Sha256Hash> dependencies = new LinkedHashSet<>();
        Block block = wrap.getBlock();
        for (Transaction tx : block.getTransactions()) {
            if (tx.isCoinBase()) {
                continue;
            }
            for (TransactionInput input : tx.getInputs()) {
                if (input.getOutpoint() == null) {
                    continue;
                }
                Sha256Hash dependency = input.getOutpoint().getBlockHash();
                if (dependency != null && !Sha256Hash.ZERO_HASH.equals(dependency)) {
                    dependencies.add(dependency);
                }
            }
        }
        List<Sha256Hash> result = new ArrayList<>(dependencies);
        cache.put(hash, result);
        return result;
    }

    private static BlockType type(Sha256Hash hash, BlockStoreInterface store, Map<Sha256Hash, BlockType> cache)
            throws BlockStoreException {
        if (cache.containsKey(hash)) {
            return cache.get(hash);
        }
        BlockType type = store.getBlockType(hash);
        if (type == null) {
            throw new VerificationException.MissingDependencyException();
        }
        cache.put(hash, type);
        return type;
    }

    /**
     * The historical L0 selection: oldest locally-observed block first, using
     * the evaluation insertion time. Kept byte-for-byte in behaviour for
     * chains that have no ORDER settlement rule.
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
