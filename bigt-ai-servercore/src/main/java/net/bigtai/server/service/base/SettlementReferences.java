package net.bigtai.server.service.base;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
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
 * stable order derived from the immutable reference hashes only. An order-open
 * block in that set is deferred unless every block that funds it was confirmed
 * by an earlier beacon, so a funding veto later in this confirmation pass can
 * never invalidate a virtual payout that was already written. Confirmation, the
 * matcher and virtual payout generation all use the same rule and the same
 * beacon height, so two nodes that received the same blocks in a different
 * order produce the same result. The L0 path keeps its historical "oldest by
 * local insertion time" order unchanged; a chain without an order book must not
 * change which ordinary blocks confirm because of an L1 rule.</p>
 *
 * <p>ORDER selection never ranks by a mutable evaluation value: ranking is by
 * block hash only. The only mutable fact it reads is whether a funding block
 * was confirmed by a strictly earlier beacon, which none of this beacon's own
 * confirmations can change. A missing row aborts the calculation with a
 * dependency to retry; it never re-ranks the set.</p>
 */
public final class SettlementReferences {

    /** Ranked subset per cycle: at most this many independently selected blocks. */
    public static final int MAX_PER_CYCLE = 40;

    private static final Comparator<Sha256Hash> BY_HASH = Comparator.comparing(Sha256Hash::toString);

    private SettlementReferences() {
    }

    /**
     * Select the blocks a reward chain settles on an ORDER chain.
     *
     * <p>References are walked in deterministic block-hash order and at most
     * {@value #MAX_PER_CYCLE} ELIGIBLE blocks are selected. An order-open block
     * may only settle once the value that funds it is already final: every
     * input's source block must have been confirmed by an EARLIER beacon (a
     * lower reward chainlength). A funding block that is merely referenced by
     * this same beacon, or that is unconfirmed anywhere, defers the order — it
     * is skipped and does NOT consume a slot, so the funding transfer (even if
     * it ranks later) can confirm in this beacon and the order settles in the
     * next one. Slicing the first 40 and removing deferred orders afterwards
     * could return an empty set and re-reference the same blocks forever.</p>
     *
     * <p>The same rule applies to TRANSFER blocks: a transfer is deferred until
     * its own sources were confirmed by an earlier beacon. A transfer must not
     * confirm while a source is pending and can still be vetoed; otherwise the
     * confirmed child would later be accepted as final funding.</p>
     *
     * <p>This is deliberately stricter than "settle them together". Generating
     * the virtual payout happens during solidification, before the referenced
     * blocks are confirmed and before their pre-confirm vetoes run; if the
     * order depended on one of those blocks, a later veto could invalidate a
     * payout that was already written. Requiring earlier confirmation removes
     * that window, so virtual generation, confirmation and reversal all see
     * the same funding state. A veto anywhere in the chain leaves a block
     * unconfirmed, so the dependent order is deferred as well.</p>
     *
     * <p>Deferral is transitive: a deferred order is unconfirmed, so any order
     * that spends its output fails the same check and is deferred too.</p>
     */
    public static List<Sha256Hash> select(Set<Sha256Hash> refs, BlockStoreInterface store, long beaconChainlength)
            throws BlockStoreException {
        if (refs == null || refs.isEmpty()) {
            return List.of();
        }
        List<Sha256Hash> ordered = new ArrayList<>(refs);
        ordered.sort(BY_HASH);

        LinkedHashSet<Sha256Hash> accepted = new LinkedHashSet<>();
        Caches caches = new Caches();

        // Walk references in deterministic hash order and take eligible blocks
        // until the bound is full. A deferred order does NOT consume a slot:
        // its funding transfer (which may rank later) can then confirm first,
        // and the order settles in a later beacon. Taking the first 40 and
        // removing ineligible orders afterwards could return an empty set and
        // re-reference the same blocks forever.
        for (Sha256Hash hash : ordered) {
            if (accepted.size() >= MAX_PER_CYCLE) {
                break;
            }
            if (isConfirmed(hash, store, caches)) {
                // Historical reward reference. Re-confirming it would write
                // this beacon's height over the original one and invalidate the
                // strict "funding confirmed earlier" proof for its dependents.
                continue;
            }
            BlockType blockType = type(hash, store, caches.types);
            // Any input-bearing value movement must spend value that was
            // confirmed by an earlier beacon. This covers CROSSTANGLE, token
            // creation, contract events, stake/exit and every other type that
            // can create an output an order spends — not just transfers.
            // Inputless issuance blocks keep their own issuance rules.
            if (mayCarryInputs(blockType)
                    && !fundingConfirmedBefore(hash, store, beaconChainlength, caches)) {
                continue;
            }
            accepted.add(hash);
        }

        List<Sha256Hash> result = new ArrayList<>(accepted);
        result.sort(BY_HASH);
        return result;
    }

    /**
     * True when every input's source block was confirmed by a beacon strictly
     * earlier than this one. An inputless block has no funding dependency.
     */
    private static boolean fundingConfirmedBefore(Sha256Hash block, BlockStoreInterface store, long beaconChainlength,
            Caches caches) throws BlockStoreException {
        for (Sha256Hash dependency : fundingDependencies(block, store, caches.dependencies)) {
            if (!confirmedEarlier(dependency, store, beaconChainlength, caches)) {
                return false;
            }
        }
        return true;
    }

    /** True when the block row says confirmed, at any height. */
    private static boolean isConfirmed(Sha256Hash hash, BlockStoreInterface store, Caches caches)
            throws BlockStoreException {
        BlockEvaluation evaluation = evaluation(hash, store, caches);
        return evaluation != null && evaluation.isConfirmed();
    }

    /** Confirmed by a beacon with a strictly lower reward chainlength. */
    private static boolean confirmedEarlier(Sha256Hash hash, BlockStoreInterface store, long beaconChainlength,
            Caches caches) throws BlockStoreException {
        BlockEvaluation evaluation = evaluation(hash, store, caches);
        return evaluation != null && evaluation.isConfirmed() && evaluation.getChainlength() >= 0
                && evaluation.getChainlength() < beaconChainlength;
    }

    private static BlockEvaluation evaluation(Sha256Hash hash, BlockStoreInterface store, Caches caches)
            throws BlockStoreException {
        if (caches.evaluations.containsKey(hash)) {
            return caches.evaluations.get(hash);
        }
        BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(hash);
        caches.evaluations.put(hash, evaluation);
        return evaluation;
    }

    /**
     * Block types that cannot carry transaction inputs (or are not referenced
     * work). Everything else may create an output an order spends, so its own
     * sources must already be final.
     */
    private static boolean mayCarryInputs(BlockType type) {
        return type != BlockType.BLOCKTYPE_INITIAL && type != BlockType.BLOCKTYPE_BEACON
                && type != BlockType.BLOCKTYPE_STABLECOIN_POLICY;
    }

    /**
     * The blocks whose outputs this block spends. These are the funding (and
     * fee) dependencies that must already be final for an order to settle.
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
                if (dependency != null && !Sha256Hash.ZERO_HASH.equals(dependency) && !dependency.equals(hash)) {
                    // A transaction may spend another transaction of the SAME
                    // block; that output is settled by this block itself and
                    // must not make the block depend on itself.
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

    /** Per-selection read caches: one DB read per hash, never a re-rank. */
    private static final class Caches {
        final Map<Sha256Hash, BlockType> types = new HashMap<>();
        final Map<Sha256Hash, List<Sha256Hash>> dependencies = new HashMap<>();
        final Map<Sha256Hash, BlockEvaluation> evaluations = new HashMap<>();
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
