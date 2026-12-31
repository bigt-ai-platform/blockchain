package net.bigtai.server.service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * STK-N14 / LK-N7 (2026-12-13 review), Phase 6a: the read-only ancestry fold.
 *
 * <p>
 * Everything branch-derived must be a function of one anchor's own reward
 * ancestry, never of a table this node happened to write. The fold records the
 * CONFIRMED set (every block referenced by an epoch-start beacon at or below the
 * read's position bound, with its EARLIEST referencing chainlength) and derives
 * the branch's validators, offences and leak-webs from that set.
 *
 * <p>
 * 2026-12-14 review:
 * <ul>
 * <li><b>N3</b> — every derivation iterates in {@code (position, hash)} order;
 * a re-stake after an exit starts a new generation, so an old bond/offence does
 * not carry.</li>
 * <li><b>N10</b> — slash/exit positions are {@code L-1}, matching the stored
 * records.</li>
 * <li><b>N13</b> — only a genuinely pruned ancestry ({@link PrunedAncestryException})
 * may use the durable-ledger fallback; a missing row or store failure defers.</li>
 * <li><b>N15</b> — each confirmed body is read once per derivation and the
 * confirmed set is capped.</li>
 * </ul>
 */
public final class AncestryFold {

    /** Same bound the existing ancestry readers use. */
    public static final int MAX_ANCESTRY_WALK = 4096;
    /** Hard upper bound for fallback segmented walks (per 4096-block segment). */
    static final int MAX_ANCESTRY_SEGMENTS = 1024;

    /**
     * N15: a fixed read budget for the confirmed set. The walk can reach 4096
     * beacons, each with references; a branch claiming more confirmed blocks than
     * this is not a legitimate read and DEFERS.
     */
    public static final int MAX_CONFIRMED_BLOCKS = 200_000;

    /**
     * N13: the ancestry is genuinely pruned (the block row exists but its bytes
     * are blanked). This is the only condition under which the reader may fall
     * back to the durable confirmation ledger; every other transient is missing
     * state and must defer.
     */
    public static class PrunedAncestryException extends TransientCheckException {
        private static final long serialVersionUID = 1L;

        public PrunedAncestryException(String message) {
            super(message);
        }
    }

    /** One reward-chain beacon on the folded ancestry, ascending by position. */
    public record Beacon(Sha256Hash hash, long chainlength, long epoch, boolean epochStart) {
    }

    /** Branch-derived validator view (Phase 6b shape). {@code pubkey} is also the attester key. */
    public record BranchValidator(byte[] pubkey, byte[] withdrawalCredentials, BigInteger amount,
            long activatedEpoch, boolean slashed, long slashPosition, boolean exited, long exitPosition,
            Sha256Hash originStakeBlock) {
    }

    /**
     * One branch-derived bond generation: its confirmed STAKE origin, applied
     * activation, confirmed exit/slash position and deterministic withdrawal
     * release epoch on this ancestry.
     */
    public record BranchGeneration(String pubkeyHex, byte[] pubkey, Sha256Hash originStakeBlock,
            byte[] withdrawalCredentials, Sha256Hash txHash, BigInteger amount,
            long activationEpoch, long startPosition,
            long exitPosition, long slashPosition, long withdrawableEpoch, long releaseEpoch) {
        public boolean released() { return releaseEpoch >= 0; }
    }

    /**
     * One accepted lifecycle event on the folded branch, at its effective
     * position (the confirming beacon's parent position, matching the durable
     * branch ledgers). Used by validation-mode readers for keys (such as
     * genesis/legacy seeds) that have no STAKE generation.
     */
    public record LifecycleEvent(long effectivePosition, Sha256Hash blockHash, byte[] pubkey,
            char kind) {
    }

    /**
     * One derivation of the fold: the current generation per pubkey and the
     * earliest offence position per pubkey (already {@code L-1}).
     */
    public record Derived(Map<String, StakeRecord> stakes, Map<String, Long> slashed,
            Map<String, Long> exited, List<BranchGeneration> generations,
            Set<Sha256Hash> acceptedStakeBlocks, List<LifecycleEvent> lifecycleEvents) {

        /** True when this pubkey/generation was slashed on this branch at or below the bound. */
        public boolean isSlashedOnBranch(byte[] pubkey, Sha256Hash generation, long positionBound) {
            return hasOffenceOnBranch(pubkey, generation, positionBound, 'L');
        }

        /** True when this pubkey/generation exited on this branch at or below the bound. */
        public boolean isExitedOnBranch(byte[] pubkey, Sha256Hash generation, long positionBound) {
            return hasOffenceOnBranch(pubkey, generation, positionBound, 'X');
        }

        private boolean hasOffenceOnBranch(byte[] pubkey, Sha256Hash generation,
                long positionBound, char kind) {
            if (pubkey == null || generation == null) {
                return false;
            }
            String pubHex = Utils.HEX.encode(pubkey);
            boolean sawGeneration = false;
            for (BranchGeneration g : generations) {
                if (g == null || g.pubkeyHex() == null || !pubHex.equals(g.pubkeyHex())) {
                    continue;
                }
                sawGeneration = true;
                if (g.originStakeBlock() == null || !g.originStakeBlock().equals(generation)) {
                    continue;
                }
                long pos = kind == 'L' ? g.slashPosition() : g.exitPosition();
                if (pos >= 0 && (positionBound < 0 || pos <= positionBound)) {
                    return true;
                }
            }
            if (sawGeneration) {
                // A staked key's offence belongs to its own generation; a
                // different generation's event must never mark this one.
                return false;
            }
            if (lifecycleEvents == null) {
                return false;
            }
            for (LifecycleEvent e : lifecycleEvents) {
                if (e == null || e.kind() != kind || e.pubkey() == null
                        || !pubHex.equals(Utils.HEX.encode(e.pubkey()))) {
                    continue;
                }
                if (e.effectivePosition() >= 0
                        && (positionBound < 0 || e.effectivePosition() <= positionBound)) {
                    return true;
                }
            }
            return false;
        }
    }

    private record Event(long position, Sha256Hash blockHash, byte[] pubkey, boolean stake, boolean slash,
            boolean exit, StakeRecord record) {
    }

    /**
     * The confirming beacon's chain epoch for a lifecycle transition. Apply
     * batches bucket STAKE/EXIT at the confirming beacon's epoch (SX-1) and
     * derive the first-deposit activation from that epoch plus the delay, so
     * the branch fold and the live apply path agree even for a STAKE whose DAG
     * parent is an older beacon.
     */
    /**
     * C5 (2026-12-18 review): a churn-deferred EXIT takes effect at the
     * admitted apply-epoch boundary ({@code appliedEpoch * slots - 1}), not at
     * its original confirming-parent position. The same branch-effective
     * position drives exclusion and the withdrawal release schedule, matching
     * PosTransitionService and StakeService confirmation.
     */
    private static long branchEffectiveExitPosition(Event ev,
            Map<Sha256Hash, Long> admittedApplyEpochs, long slots) {
        long base = ev != null && ev.position() > 0 ? ev.position() - 1 : 0L;
        if (ev == null || ev.blockHash() == null || slots <= 0 || admittedApplyEpochs == null) {
            return base;
        }
        Long applied = admittedApplyEpochs.get(ev.blockHash());
        if (applied == null || applied <= 0) {
            return base;
        }
        long boundary;
        try {
            boundary = Math.multiplyExact(applied, slots) - 1L;
        } catch (ArithmeticException overflow) {
            return base;
        }
        return Math.max(base, boundary);
    }

    private static long transitionApplyEpoch(long confirmingPosition, long fallbackEpoch, long slots) {
        if (slots > 0 && confirmingPosition >= 0) {
            return confirmingPosition / slots;
        }
        return fallbackEpoch;
    }

    private static long transitionBaseActivation(long applyEpoch, long fallbackActivation, long slots) {
        if (slots <= 0 || applyEpoch < 0) {
            return fallbackActivation;
        }
        return applyEpoch <= 0 ? 0L : applyEpoch + StakeService.activationDelayEpochs();
    }

    private static final class Generation {
        final byte[] pubkey;
        final String pubkeyHex;
        final Sha256Hash startBlock;
        final long startPosition;
        final StakeRecord startRecord;
        BigInteger amount;
        long activation;
        boolean ended;
        // Branch-effective exit position (L-1, matching the durable ledger),
        // used for both exclusion and withdrawable epoch.
        long exitPosition = -1L;
        long slashPosition = -1L;
        long withdrawableEpoch = -1L;
        long releaseEpoch = -1L;
        final Set<Sha256Hash> stakeBlocks = new java.util.LinkedHashSet<>();

        Generation(byte[] pubkey, Sha256Hash startBlock, long startPosition, StakeRecord startRecord,
                BigInteger amount, long activation) {
            this.pubkey = pubkey;
            this.pubkeyHex = Utils.HEX.encode(pubkey);
            this.startBlock = startBlock;
            this.startPosition = startPosition;
            this.startRecord = startRecord;
            this.amount = amount == null ? BigInteger.ZERO : amount;
            this.activation = activation;
        }
    }

    private final List<Beacon> beacons;
    private final Map<Sha256Hash, Long> confirmed;
    private final Map<Sha256Hash, Sha256Hash> confirmingBeacons;
    private final List<BranchFacts.LifecycleFact> factEvents;
    private final boolean complete;
    private final NetworkParameters params;
    private final Sha256Hash anchorHash;
    private final Long expectedEraId;
    /** First chainlength with a contiguous reward chain; 0 for a complete ancestry. */
    private final long historyStart;
    /**
     * True only when this fold was proven to cover the complete ancestry from
     * genesis (or from a persisted checkpoint that itself carries the proof).
     * A fold that ends at a floor terminator window is never complete history.
     */
    private final boolean completeHistory;

    private AncestryFold(List<Beacon> beacons, Map<Sha256Hash, Long> confirmed,
            Map<Sha256Hash, Sha256Hash> confirmingBeacons, List<BranchFacts.LifecycleFact> factEvents,
            boolean complete, NetworkParameters params, Sha256Hash anchorHash,
            Long expectedEraId, long historyStart, boolean completeHistory) {
        this.historyStart = historyStart;
        this.completeHistory = completeHistory;
        this.beacons = List.copyOf(beacons);
        this.confirmed = Map.copyOf(confirmed);
        this.confirmingBeacons = Map.copyOf(confirmingBeacons);
        this.factEvents = factEvents == null ? null : List.copyOf(factEvents);
        this.complete = complete;
        this.params = params;
        this.anchorHash = anchorHash;
        this.expectedEraId = expectedEraId;
    }

    /**
     * Walks {@code anchor}'s reward ancestry down to genesis (or the step cap).
     *
     * @param positionBound the highest chainlength whose references count for
     *                      this read; negative means no bound
     * @throws PrunedAncestryException when a needed beacon is blanked by the prune
     * @throws TransientCheckException on any other unreadable/incomplete ancestry
     */
    /**
     * Accepted references for one persisted branch-fact beacon. A confirmed fact
     * already carries the confirmed accepted set. An unconfirmed raw admission
     * fact only declares RewardInfo.blocks: confirmation/legacy strict readers
     * keep that historical admission view, while a validation-mode store view
     * routes the fact through the shared verdict reader so the unconfirmed
     * beacon's own declared outcome is derived from its confirmed ancestry
     * exactly as confirmation will derive it later.
     */
    private static Set<Sha256Hash> acceptedFactReferences(BlockStoreInterface store,
            BranchFacts.BeaconFact fact) {
        if (fact.confirmed()) {
            return fact.references() == null ? Set.of() : new LinkedHashSet<>(fact.references());
        }
        if (fact.references() == null || fact.references().isEmpty()) {
            return Set.of();
        }
        // An unconfirmed raw admission fact has no authoritative outcome
        // summary. Validation-mode stores derive the accepted subset from the
        // confirmed ancestry; strict (plain-store) readers defer instead of
        // treating every raw declared reference as accepted.
        try {
            return net.bigtai.server.service.base.ReferenceVerdicts
                    .acceptedReferencesOnBranch(store, fact.hash(), fact.references());
        } catch (BlockStoreException e) {
            throw new TransientCheckException(
                    "branch fact reference outcome is unreadable at " + fact.hash(), e);
        }
    }

    public static AncestryFold walk(Sha256Hash anchor, long positionBound, BlockStoreInterface store,
            NetworkParameters params) throws BlockStoreException {
        return walk(anchor, positionBound, store, params, null, false);
    }

    /**
     * Era-aware live walk: an explicit era is verified against the floor
     * (mismatch fails closed); a null era uses the store's configured snapshot
     * era when present, otherwise the legacy no-era fallback.
     */
    public static AncestryFold walk(Sha256Hash anchor, long positionBound, BlockStoreInterface store,
            NetworkParameters params, Long expectedEraId) throws BlockStoreException {
        return walk(anchor, positionBound, store, params, expectedEraId, false);
    }

    /** Explicit-era overload; {@code expectedEraId} must be >= 0. */
    public static AncestryFold walk(Sha256Hash anchor, long positionBound, BlockStoreInterface store,
            NetworkParameters params, long expectedEraId) throws BlockStoreException {
        if (expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        return walk(anchor, positionBound, store, params, Long.valueOf(expectedEraId), false);
    }

    /**
     * Snapshot-root walk: ends at the verified floor (checked against the
     * configured snapshot era) and yields only its W_confirmed window. Callers
     * must resolve older rows through the authenticated floor membership; live
     * consensus reads must use {@link #walk} instead, which keeps the complete
     * history below a locally produced floor.
     */
    public static AncestryFold walkFromVerifiedFloor(Sha256Hash anchor, long positionBound, BlockStoreInterface store,
            NetworkParameters params, long expectedEraId) throws BlockStoreException {
        if (expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        return walk(anchor, positionBound, store, params, Long.valueOf(expectedEraId), true);
    }

    private static AncestryFold walk(Sha256Hash anchor, long positionBound, BlockStoreInterface store,
            NetworkParameters params, Long expectedEraId, boolean endAtFloor) throws BlockStoreException {
        if (anchor == null) {
            throw new TransientCheckException("ancestry anchor is missing");
        }
        if (store == null) {
            throw new TransientCheckException("ancestry store is missing");
        }
        expectedEraId = AncestryCheckpointIndex.resolveExpectedEraId(store, expectedEraId);
        long slots = params != null ? params.getSlotsPerEpoch() : 0L;
        AncestryFold fromFacts = walkFacts(anchor, positionBound, store, params, slots,
                expectedEraId, endAtFloor);
        if (fromFacts != null) {
            return fromFacts;
        }
        List<Beacon> beacons = new ArrayList<>();
        Map<Sha256Hash, Long> confirmed = new HashMap<>();
        Map<Sha256Hash, Sha256Hash> confirmingBeacons = new HashMap<>();
        Set<Sha256Hash> visited = new HashSet<>();
        Sha256Hash cursor = anchor;
        boolean complete = false;
        int steps = 0;
        int segments = 0;
        long historyStart = 0L;
        boolean completeHistory = false;
        while (cursor != null) {
            if (!visited.add(cursor)) {
                throw new TransientCheckException("ancestry cycle at " + cursor);
            }
            if (steps >= MAX_ANCESTRY_WALK) {
                steps = 0;
                if (++segments >= MAX_ANCESTRY_SEGMENTS) {
                    throw new TransientCheckException(
                            "ancestry walk from " + anchor + " exceeds the segmented walk budget");
                }
            }
            AncestryFold checkpointPrefix = checkpointFold(store, cursor, positionBound, params, anchor,
                    false, expectedEraId, endAtFloor);
            if (checkpointPrefix != null) {
                mergePrefix(confirmed, confirmingBeacons, beacons, null, checkpointPrefix);
                historyStart = checkpointPrefix.historyStart;
                completeHistory = checkpointPrefix.completeHistory;
                complete = true;
                break;
            }
            steps++;
            Block block = store.get(cursor);
            if (block == null) {
                if (store.isBlockPruned(cursor)) {
                    throw new PrunedAncestryException("ancestry block is pruned: " + cursor);
                }
                throw new TransientCheckException("ancestry block is missing: " + cursor);
            }
            if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                complete = true;
                completeHistory = true;
                break;
            }
            if (block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                // A container between beacons: continue through the DAG parent.
                cursor = block.getPrevBlockHash();
                continue;
            }
            RewardInfo ri = rewardInfo(block, cursor);
            long chainlength = ri.getChainlength();
            if (chainlength < 0) {
                throw new TransientCheckException("reward position is missing at " + cursor);
            }
            if (positionBound < 0 || chainlength <= positionBound) {
                if (ri.getBlocks() != null) {
                    for (Sha256Hash referenced : net.bigtai.server.service.base.ReferenceVerdicts
                            .acceptedReferencesOnBranch(store, cursor, ri.getBlocks())) {
                        if (referenced != null) {
                            // Earliest confirmation wins (VAL-N13): a later
                            // re-reference must not move the position.
                            Long prior = confirmed.get(referenced);
                            if (prior == null || chainlength < prior) {
                                confirmed.put(referenced, chainlength);
                                confirmingBeacons.put(referenced, cursor);
                            } else if (chainlength == prior) {
                                Sha256Hash oldBeacon = confirmingBeacons.get(referenced);
                                if (oldBeacon == null || cursor.toString().compareTo(oldBeacon.toString()) < 0) {
                                    confirmingBeacons.put(referenced, cursor);
                                }
                            }
                            if (confirmed.size() > MAX_CONFIRMED_BLOCKS) {
                                // N15: bound the walk's memory, not just the
                                // final derive. A branch claiming more confirmed
                                // blocks than this is not a legitimate read.
                                throw new TransientCheckException(
                                        "ancestry confirmed set exceeds the read budget at " + anchor
                                                + ": " + confirmed.size());
                            }
                        }
                    }
                }
                boolean epochStart = slots > 0
                        && SlotService.isEpochStartBeacon(block, ri, slots);
                beacons.add(new Beacon(cursor, chainlength,
                        slots > 0 ? chainlength / slots : 0L, epochStart));
            }
            cursor = ri.getPrevRewardHash();
        }
        if (!complete) {
            throw new TransientCheckException(
                    "ancestry walk from " + anchor + " did not reach genesis within "
                            + MAX_ANCESTRY_WALK + " steps per segment");
        }
        if (confirmed.size() > MAX_CONFIRMED_BLOCKS) {
            throw new TransientCheckException(
                    "ancestry confirmed set exceeds the read budget at " + anchor + ": " + confirmed.size());
        }
        beacons.sort(Comparator.comparingLong(Beacon::chainlength));
        return new AncestryFold(beacons, confirmed, confirmingBeacons, null, true, params, anchor,
                expectedEraId, historyStart, completeHistory);
    }

    /**
     * Rebuilds the same fold from the immutable branch facts recorded at
     * confirmation. No confirmed block body is loaded, so physical pruning of
     * the action/beacon bytes cannot change a verdict.
     *
     * @return null when facts are unavailable (legacy fixture/manual store), so
     *         the caller falls back to the block-body walk
     */
    private static AncestryFold walkFacts(Sha256Hash anchor, long positionBound,
            BlockStoreInterface store, NetworkParameters params, long slots, Long expectedEraId,
            boolean endAtFloor) {
        BranchFacts.BeaconFact anchorFact = BranchFacts.read(anchor, store);
        if (anchorFact == null) {
            return null;
        }
        List<BranchFacts.BeaconFact> chain = new ArrayList<>();
        Set<Sha256Hash> seen = new HashSet<>();
        Sha256Hash cursor = anchor;
        boolean complete = false;
        AncestryFold prefix = null;
        while (cursor != null && !Sha256Hash.ZERO_HASH.equals(cursor)) {
            if (!seen.add(cursor)) {
                return null;
            }
            if (chain.size() >= MAX_ANCESTRY_SEGMENTS * MAX_ANCESTRY_WALK) {
                throw new TransientCheckException(
                        "branch fact ancestry exceeds the segmented walk budget at " + anchor);
            }
            AncestryFold checkpointPrefix = checkpointFold(store, cursor, positionBound, params, anchor,
                    true, expectedEraId, endAtFloor);
            if (checkpointPrefix != null) {
                prefix = checkpointPrefix;
                complete = true;
                break;
            }
            BranchFacts.BeaconFact fact = BranchFacts.read(cursor, store);
            if (fact == null) {
                // Genesis is not a beacon and carries no fact. Its durable
                // reward row (chainlength 0, confirmed) identifies it without
                // loading any block bytes.
                try {
                    if (store.getRewardChainLength(cursor) == 0L
                            && CanonicalConfirmation.isConfirmed(cursor, store, 0L)) {
                        complete = true;
                        break;
                    }
                } catch (TransientCheckException e) {
                    throw e;
                } catch (Exception ignore) {
                    // fall through to body check
                }
                try {
                    Block tail = store.get(cursor);
                    if (tail != null && tail.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                        complete = true;
                        break;
                    }
                } catch (Exception e) {
                    throw new TransientCheckException(
                            "branch fact ancestry is unreadable at " + cursor, e);
                }
                return null; // incomplete fact chain: fallback to body walk
            }
            chain.add(fact);
            Sha256Hash parent = fact.prevReward();
            if (parent == null) {
                return null;
            }
            cursor = parent;
        }
        if (!complete) {
            return null;
        }
        List<Beacon> beacons = new ArrayList<>();
        Map<Sha256Hash, Long> confirmed = new HashMap<>();
        Map<Sha256Hash, Sha256Hash> confirmingBeacons = new HashMap<>();
        List<BranchFacts.LifecycleFact> events = new ArrayList<>();
        if (prefix != null) {
            beacons.addAll(prefix.beacons);
            confirmed.putAll(prefix.confirmed);
            confirmingBeacons.putAll(prefix.confirmingBeacons);
            events.addAll(prefix.factEvents);
        }
        for (int i = chain.size() - 1; i >= 0; i--) {
            BranchFacts.BeaconFact fact = chain.get(i);
            boolean included = positionBound < 0 || fact.chainlength() <= positionBound;
            if (!included) {
                continue;
            }
            long chainlength = fact.chainlength();
            Set<Sha256Hash> factAccepted = acceptedFactReferences(store, fact);
            for (Sha256Hash referenced : factAccepted) {
                if (referenced == null) {
                    continue;
                }
                Long prior = confirmed.get(referenced);
                if (prior == null || chainlength < prior) {
                    confirmed.put(referenced, chainlength);
                    confirmingBeacons.put(referenced, fact.hash());
                } else if (chainlength == prior) {
                    Sha256Hash oldBeacon = confirmingBeacons.get(referenced);
                    if (oldBeacon == null || fact.hash().toString().compareTo(oldBeacon.toString()) < 0) {
                        confirmingBeacons.put(referenced, fact.hash());
                    }
                }
                if (confirmed.size() > MAX_CONFIRMED_BLOCKS) {
                    throw new TransientCheckException(
                            "ancestry confirmed set exceeds the read budget at " + anchor);
                }
            }
            long epoch = slots > 0 ? chainlength / slots : 0L;
            beacons.add(new Beacon(fact.hash(), chainlength, epoch, fact.epochStart()));
            if (fact.confirmed()) {
                for (BranchFacts.LifecycleFact event : fact.events()) {
                    events.add(event);
                }
            } else {
                // Admit-time raw beacon fact: derive lifecycle events only from
                // references whose shared verdict accepted them, so even a
                // manual/pruned store reaches the same branch view without block
                // bytes.
                for (Sha256Hash ref : factAccepted) {
                    BranchFacts.ActionFact af = BranchFacts.readAction(ref, store);
                    if (af != null && af.kind() != 0 && af.pubkey() != null) {
                        boolean applied = af.kind() != 'L'
                                || slashEventApplied(store, fact.hash(), ref);
                        if (applied) {
                            events.add(af.lifecycle(chainlength, ref, fact.hash()));
                        }
                    }
                }
            }
        }
        beacons.sort(Comparator.comparingLong(Beacon::chainlength));
        return new AncestryFold(beacons, confirmed, confirmingBeacons, events, true, params, anchor,
                expectedEraId, prefix == null ? 0L : prefix.historyStart,
                prefix == null || prefix.completeHistory);
    }

    private static AncestryFold checkpointFold(BlockStoreInterface store, Sha256Hash cursor,
            long positionBound, NetworkParameters params, Sha256Hash anchor, boolean includeFactEvents,
            Long expectedEraId, boolean endAtFloor) {
        if (cursor == null || store == null) {
            return null;
        }
        long slots = params != null ? params.getSlotsPerEpoch() : 0L;
        AncestryCheckpointIndex.Fold checkpoint = AncestryCheckpointIndex.load(store, cursor);
        if (checkpoint != null) {
            if (endAtFloor) {
                // Snapshot-root reads pair the floor window with floor
                // membership; a checkpoint at or above the floor (or any
                // windowed checkpoint) does not carry the authenticated window.
                if (floorAtOrBelow(store, checkpoint.chainlength(), slots, expectedEraId)
                        || !checkpoint.usableForLiveConsensus()) {
                    checkpoint = null;
                }
            } else if (!checkpoint.usableForLiveConsensus()) {
                // A shortened/windowed checkpoint must never answer a live
                // consensus read: continue to a cumulative checkpoint/genesis,
                // or defer at the floor below.
                checkpoint = null;
            }
        }
        if (checkpoint != null) {
            if (positionBound >= 0 && positionBound < checkpoint.historyStart()) {
                throw new PrunedAncestryException("position " + positionBound
                        + " is below the imported history window at " + cursor);
            }
            return fromCheckpoint(checkpoint, positionBound, params, anchor, includeFactEvents,
                    expectedEraId);
        }
        if (slots <= 0) {
            // The canonical floor terminator window bounds and B| epoch
            // derivation need the chain slotsPerEpoch: fail closed rather than
            // loading a terminator that cannot be validated.
            if (AncestryCheckpointIndex.loadFloor(store, cursor, 0L, expectedEraId) == null) {
                return null;
            }
            throw new TransientCheckException(
                    "snapshot floor terminator requires slotsPerEpoch at " + cursor);
        }
        AncestryCheckpointIndex.FloorBaseline baseline =
                AncestryCheckpointIndex.loadFloorBaseline(store, cursor, slots, expectedEraId);
        if (baseline == null) {
            return null;
        }
        if (!endAtFloor) {
            // A floor terminator carries only the W_confirmed window. Stakes
            // older than it, and exits/slashes whose withdrawal delay outlasts
            // it, are still inputs of live transitions.
            if (baseline.baseline().floor.floorSource
                    == net.bigtai.state.SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_LOCAL) {
                // A locally produced floor keeps the complete history below it
                // (the nearest cumulative checkpoint is at most one stride
                // away): continue below rather than end at the window. Missing
                // or unreadable lower history defers (never falls back to the
                // windowed terminator).
                if (completeHistoryBelow(store, cursor)) {
                    return null;
                }
                throw new TransientCheckException(
                        "ancestry below the local floor is not a cumulative history at "
                                + cursor);
            }
            // A snapshot-imported floor has no pre-floor bodies and no
            // approved way to reconstruct the pre-window stake lifecycle
            // (C1/I3, design decision required). The windowed terminator would
            // silently decide with a short history from a full node, so defer
            // instead.
            throw new TransientCheckException(
                    "snapshot-imported floor has no live stake history at " + cursor);
        }
        AncestryCheckpointIndex.FloorTerminator floor = baseline.terminator();
        // R17/§5.2: a position bound below the floor's window boundary is a
        // deterministic pruned/deferred result, never a silent partial fold.
        long windowStart = floor.chainlength()
                - net.bigtai.state.SnapshotConstants.wConfirmed(slots);
        if (positionBound >= 0 && positionBound < windowStart) {
            throw new PrunedAncestryException("position " + positionBound
                    + " is below the snapshot floor window at " + cursor);
        }
        return fromFloor(floor, positionBound, params, anchor, includeFactEvents, expectedEraId);
    }

    /** True when {@code anchor}'s fold names {@code hash} as a beacon or confirmed block. */
    public static boolean recordsConfirmation(Sha256Hash hash, Sha256Hash anchor,
            BlockStoreInterface store) throws BlockStoreException {
        AncestryFold fold;
        try {
            fold = walk(anchor, -1L, store, store.getParams());
        } catch (TransientCheckException e) {
            return false; // the caller reports the missing dependency
        }
        if (fold.confirmed.containsKey(hash)) {
            return true;
        }
        for (Beacon b : fold.beacons) {
            if (hash.equals(b.hash())) {
                return true;
            }
        }
        return false;
    }

    /**
     * True when the current <em>verified</em> floor (era-aware and fail-closed
     * through {@link AncestryCheckpointIndex#loadCurrentFloorBaseline}) lies at
     * or below {@code chainlength}. A raw, unverified floor record is never
     * trusted to shorten a snapshot-root walk.
     */
    private static boolean floorAtOrBelow(BlockStoreInterface store, long chainlength, long slots,
            Long expectedEraId) {
        AncestryCheckpointIndex.FloorBaseline current =
                AncestryCheckpointIndex.loadCurrentFloorBaseline(store, slots, expectedEraId);
        return current != null && current.terminator().chainlength() <= chainlength;
    }

    /**
     * True when the reward ancestry below a locally produced floor still links
     * to a durable <em>cumulative</em> checkpoint ({@code historyStart == 0})
     * or to the confirmed genesis. A missing, unreadable or non-cumulative
     * link defers, so neither a database error nor a windowed checkpoint can
     * silently shorten the fold.
     */
    private static boolean completeHistoryBelow(BlockStoreInterface store, Sha256Hash floorCheckpoint) {
        Set<Sha256Hash> seen = new HashSet<>();
        Sha256Hash cursor = floorCheckpoint;
        try {
            while (cursor != null && !Sha256Hash.ZERO_HASH.equals(cursor)) {
                if (!seen.add(cursor)) {
                    throw new TransientCheckException("ancestry cycle at " + cursor);
                }
                if (seen.size() > MAX_ANCESTRY_SEGMENTS * MAX_ANCESTRY_WALK) {
                    throw new TransientCheckException(
                            "ancestry below the floor exceeds the segmented walk budget at "
                                    + floorCheckpoint);
                }
                AncestryCheckpointIndex.Fold lower = AncestryCheckpointIndex.load(store, cursor);
                if (lower != null && lower.usableForLiveConsensus()) {
                    return true;
                }
                BranchFacts.BeaconFact fact = BranchFacts.read(cursor, store);
                if (fact != null) {
                    cursor = fact.prevReward();
                    continue;
                }
                Block block = store.get(cursor);
                if (block == null) {
                    if (store.isBlockPruned(cursor)) {
                        throw new PrunedAncestryException(
                                "ancestry below the floor is pruned at " + cursor);
                    }
                    throw new TransientCheckException(
                            "ancestry below the floor is missing at " + cursor);
                }
                if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    return true;
                }
                // Same confirmed-genesis criterion as walkFacts: an unconfirmed
                // chainlength-0 row is not genesis.
                try {
                    if (store.getRewardChainLength(cursor) == 0L
                            && CanonicalConfirmation.isConfirmed(cursor, store, 0L)) {
                        return true;
                    }
                } catch (TransientCheckException e) {
                    throw e;
                } catch (Exception e) {
                    throw new TransientCheckException(
                            "ancestry below the floor is unreadable at " + cursor, e);
                }
                cursor = block.getBlockType() == BlockType.BLOCKTYPE_BEACON
                        ? rewardInfo(block, cursor).getPrevRewardHash()
                        : block.getPrevBlockHash();
            }
            throw new TransientCheckException(
                    "ancestry below the floor ends without genesis at " + floorCheckpoint);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "ancestry below the floor is unreadable at " + cursor, e);
        }
    }

    /**
     * Rebuild a fold prefix from a verified floor terminator (R17): the
     * windowed B|/C|/E| rows are filtered at the caller's position bound and
     * the fold is complete at the floor checkpoint without reading pre-floor
     * bodies or pre-window brfact rows.
     */
    static AncestryFold fromFloor(AncestryCheckpointIndex.FloorTerminator floor,
            long positionBound, NetworkParameters params, Sha256Hash anchor,
            boolean includeFactEvents, Long expectedEraId) {
        List<Beacon> beacons = new ArrayList<>();
        Map<Sha256Hash, Long> confirmed = new HashMap<>();
        Map<Sha256Hash, Sha256Hash> confirmingBeacons = new HashMap<>();
        for (Beacon b : floor.beacons()) {
            if (b != null && (positionBound < 0 || b.chainlength() <= positionBound)) {
                beacons.add(b);
            }
        }
        for (Map.Entry<Sha256Hash, Long> e : floor.confirmed().entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            if (positionBound < 0 || e.getValue() <= positionBound) {
                confirmed.put(e.getKey(), e.getValue());
                Sha256Hash cb = floor.confirmingBeacons().get(e.getKey());
                if (cb != null) {
                    confirmingBeacons.put(e.getKey(), cb);
                }
            }
        }
        List<BranchFacts.LifecycleFact> events = null;
        if (includeFactEvents) {
            events = new ArrayList<>();
            for (AncestryCheckpointIndex.FoldEvent fe : floor.events()) {
                if (fe == null || fe.blockHash() == null) {
                    continue;
                }
                if (positionBound < 0 || fe.position() <= positionBound) {
                    events.add(fe.toLifecycleFact());
                }
            }
        }
        beacons.sort(Comparator.comparingLong(Beacon::chainlength));
        long slots = params != null ? params.getSlotsPerEpoch() : 0L;
        long historyStart = slots > 0L
                ? Math.max(0L, floor.chainlength()
                        - net.bigtai.state.SnapshotConstants.wConfirmed(slots))
                : 0L;
        return new AncestryFold(beacons, confirmed, confirmingBeacons, events, true, params, anchor,
                expectedEraId, historyStart, false);
    }

    private static void mergePrefix(Map<Sha256Hash, Long> confirmed,
            Map<Sha256Hash, Sha256Hash> confirmingBeacons, List<Beacon> beacons,
            List<BranchFacts.LifecycleFact> events, AncestryFold prefix) {
        if (prefix == null) {
            return;
        }
        for (Map.Entry<Sha256Hash, Long> e : prefix.confirmed.entrySet()) {
            Long prior = confirmed.get(e.getKey());
            if (prior == null || e.getValue() < prior) {
                confirmed.put(e.getKey(), e.getValue());
                Sha256Hash confirming = prefix.confirmingBeacons.get(e.getKey());
                if (confirming != null) {
                    confirmingBeacons.put(e.getKey(), confirming);
                }
            } else if (e.getValue().equals(prior)) {
                Sha256Hash existing = confirmingBeacons.get(e.getKey());
                Sha256Hash candidate = prefix.confirmingBeacons.get(e.getKey());
                if (candidate != null && (existing == null
                        || candidate.toString().compareTo(existing.toString()) < 0)) {
                    confirmingBeacons.put(e.getKey(), candidate);
                }
            }
        }
        beacons.addAll(prefix.beacons);
        if (events != null && prefix.factEvents != null) {
            events.addAll(prefix.factEvents);
        }
    }

    private static RewardInfo rewardInfo(Block beacon, Sha256Hash hash) {
        if (beacon.getTransactions() == null || beacon.getTransactions().isEmpty()
                || beacon.getTransactions().get(0).getData() == null) {
            throw new TransientCheckException("reward header is missing at " + hash);
        }
        try {
            RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
            if (ri == null) {
                throw new TransientCheckException("reward header is unreadable at " + hash);
            }
            return ri;
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException("reward header is unreadable at " + hash, e);
        }
    }

    /** See {@link AncestryCheckpointIndex.Fold#historyStart()}; 0 for a complete ancestry. */
    public long historyStart() {
        return historyStart;
    }

    /**
     * True only when the live walk proved the complete ancestry from genesis
     * (or from a persisted checkpoint carrying the same proof). Never true for
     * a fold ending at a floor terminator window.
     */
    public boolean completeHistory() {
        return completeHistory;
    }

    /** Confirming beacon for a confirmed block, if recorded. */
    Sha256Hash confirmingBeaconOf(Sha256Hash blockHash) {
        return confirmingBeacons.get(blockHash);
    }

    /** Fact-walk lifecycle events; empty for a body-only fold. */
    /** Confirming beacon for each confirmed block at/below the anchor position. */
    public Map<Sha256Hash, Sha256Hash> confirmingBeacons() {
        return java.util.Collections.unmodifiableMap(confirmingBeacons);
    }

    /** Windowed fact events for the floor terminator/checkpoint index (may be null). */
    public List<BranchFacts.LifecycleFact> factEventsOrEmpty() {
        return factEvents == null ? List.of() : factEvents;
    }

    /**
     * Rebuild a fold prefix from a durable checkpoint snapshot. The snapshot is
     * the cumulative state through its own beacon; a historical read filters it
     * at the caller's position bound exactly as the live walk would.
     */
    static AncestryFold fromCheckpoint(AncestryCheckpointIndex.Fold checkpoint, long positionBound,
            NetworkParameters params, Sha256Hash anchor, boolean includeFactEvents,
            Long expectedEraId) {
        List<Beacon> beacons = new ArrayList<>();
        Map<Sha256Hash, Long> confirmed = new HashMap<>();
        Map<Sha256Hash, Sha256Hash> confirmingBeacons = new HashMap<>();
        for (Beacon b : checkpoint.beacons()) {
            if (b != null && (positionBound < 0 || b.chainlength() <= positionBound)) {
                beacons.add(b);
            }
        }
        for (Map.Entry<Sha256Hash, Long> e : checkpoint.confirmed().entrySet()) {
            if (e.getKey() == null || e.getValue() == null) {
                continue;
            }
            if (positionBound < 0 || e.getValue() <= positionBound) {
                confirmed.put(e.getKey(), e.getValue());
                Sha256Hash cb = checkpoint.confirmingBeacons().get(e.getKey());
                if (cb != null) {
                    confirmingBeacons.put(e.getKey(), cb);
                }
            }
        }
        List<BranchFacts.LifecycleFact> events = null;
        if (includeFactEvents) {
            events = new ArrayList<>();
            for (AncestryCheckpointIndex.FoldEvent fe : checkpoint.events()) {
                if (fe == null || fe.blockHash() == null) {
                    continue;
                }
                if (positionBound < 0 || fe.position() <= positionBound) {
                    events.add(fe.toLifecycleFact());
                }
            }
        }
        beacons.sort(Comparator.comparingLong(Beacon::chainlength));
        return new AncestryFold(beacons, confirmed, confirmingBeacons, events, true, params, anchor,
                expectedEraId, checkpoint.historyStart(), checkpoint.completeHistory());
    }

    /** Reward beacons on this ancestry, ascending by chainlength. */
    public List<Beacon> beacons() {
        return beacons;
    }

    /** Confirmed block -> earliest referencing chainlength. */
    public Map<Sha256Hash, Long> confirmedBlocks() {
        return confirmed;
    }

    /**
     * N3: deterministic iteration. A HashMap order let the first STAKE seen (and
     * therefore its activation/identity) vary between nodes and restarts.
     */
    private List<Map.Entry<Sha256Hash, Long>> orderedConfirmed() {
        List<Map.Entry<Sha256Hash, Long>> ordered = new ArrayList<>(confirmed.entrySet());
        ordered.sort(Comparator.comparingLong((Map.Entry<Sha256Hash, Long> e) -> e.getValue())
                .thenComparing(e -> e.getKey().toString()));
        return ordered;
    }

    /** The earliest confirmation position of {@code block}, or null when not on this ancestry. */
    public Long positionOf(Sha256Hash block) {
        return confirmed.get(block);
    }

    /** True when the walk reached genesis. */
    public boolean isComplete() {
        return complete;
    }

    /**
     * Whether a SLASHING reference has an applied outcome on this branch.
     * A confirmed outcome row wins; for an unconfirmed candidate beacon the
     * deterministic no-op cases (released generation, offence predating the
     * generation) are derived from its ancestry so validation agrees with the
     * outcome confirmation will record.
     */
    private static boolean slashEventApplied(BlockStoreInterface store,
            Sha256Hash confirmingBeacon, Sha256Hash slashingHash) {
        Boolean outcome = StakeService.slashAppliedOnBranch(confirmingBeacon, slashingHash, store);
        if (outcome != null) {
            return outcome;
        }
        if (!net.bigtai.server.service.base.ReferenceVerdicts.isValidationStore(store)) {
            // Strict/legacy folds treat an undecided outcome as provisionally
            // applied until confirmation records the terminal outcome.
            return true;
        }
        Block slashing = null;
        try {
            slashing = store.get(slashingHash);
        } catch (Exception e) {
            throw new TransientCheckException(
                    "slashing evidence is unreadable at " + slashingHash, e);
        }
        if (slashing == null) {
            // A validation-mode read cannot guess the branch outcome without
            // either the authoritative applied/no-op row or the evidence body
            // needed to derive it. Missing chain state must defer instead of
            // excluding a live generation speculatively.
            throw new TransientCheckException(
                    "slashing evidence body is missing at " + slashingHash
                            + " with no recorded applied/no-op outcome at " + confirmingBeacon);
        }
        if (confirmingBeacon == null) {
            return true;
        }
        return StakeService.slashingWouldApplyOnBranch(slashing, confirmingBeacon, store);
    }

    private static byte[] stakeCommitment(Sha256Hash stakeBlockHash, BlockStoreInterface store)
            throws BlockStoreException {
        if (stakeBlockHash == null || store == null) {
            return null;
        }
        BranchFacts.ActionFact af = BranchFacts.readAction(stakeBlockHash, store);
        if (af != null && af.randaoCommitment() != null) {
            return af.randaoCommitment();
        }
        Block body = store.get(stakeBlockHash);
        return body == null ? null : StakeService.randaoCommitmentFromStakeBlock(body);
    }

    private static void emitActionFact(BranchFacts.ActionFact af, Sha256Hash blockHash, long position,
            Sha256Hash confirmingBeacon, BlockStoreInterface store, long slots,
            List<Event> events, List<AncestryChurnReplay.Transition> transitions) {
        if (af == null || af.kind() == 0 || af.pubkey() == null) {
            return;
        }
        if (af.kind() == 'S') {
            long activation = -1L;
            if (confirmingBeacon != null) {
                activation = StakeService.stakeActivationOf(blockHash, confirmingBeacon, store);
            }
            if (activation < 0) {
                activation = af.activation();
            }
            StakeRecord record = new StakeRecord(af.pubkey(), af.amount(), af.withdrawalCredentials());
            record.setBlockHash(blockHash);
            record.setTxHash(af.txHash());
            record.setActivatedEpoch(activation);
            record.setRandaoCommitment(af.randaoCommitment());
            events.add(new Event(position, blockHash, af.pubkey(), true, false, false, record));
            long evalEpoch = transitionApplyEpoch(position, af.evaluationEpoch(), slots);
            transitions.add(new AncestryChurnReplay.Transition(blockHash, af.pubkey(), position,
                    evalEpoch, true, transitionBaseActivation(evalEpoch, activation, slots)));
        } else if (af.kind() == 'X') {
            events.add(new Event(position, blockHash, af.pubkey(), false, false, true, null));
            long evalEpoch = transitionApplyEpoch(position, af.evaluationEpoch(), slots);
            transitions.add(new AncestryChurnReplay.Transition(blockHash, af.pubkey(), position,
                    evalEpoch, false, -1L));
        } else if (af.kind() == 'L') {
            if (!slashEventApplied(store, confirmingBeacon, blockHash)) {
                return;
            }
            events.add(new Event(position, blockHash, af.pubkey(), false, true, false, null));
        }
    }

    /** Derives the current validator generations and offences in one pass. */
    public Derived derive(BlockStoreInterface store) throws BlockStoreException {
        long slots = params != null ? params.getSlotsPerEpoch() : 0L;
        List<Event> events = new ArrayList<>();
        List<AncestryChurnReplay.Transition> transitions = new ArrayList<>();
        if (factEvents != null) {
            Map<Sha256Hash, BranchFacts.LifecycleFact> unique = new LinkedHashMap<>();
            for (BranchFacts.LifecycleFact fe : factEvents) {
                if (fe == null || fe.blockHash() == null) {
                    continue;
                }
                BranchFacts.LifecycleFact prior = unique.get(fe.blockHash());
                if (prior == null || fe.position() < prior.position()
                        || (fe.position() == prior.position()
                                && fe.confirmingBeacon() != null && prior.confirmingBeacon() != null
                                && fe.confirmingBeacon().toString()
                                        .compareTo(prior.confirmingBeacon().toString()) < 0)) {
                    unique.put(fe.blockHash(), fe);
                }
            }
            for (BranchFacts.LifecycleFact fe : unique.values()) {
                StakeRecord record = fe.kind() == 'S' ? fe.stakeRecord() : null;
                if (fe.kind() == 'S') {
                    if (record == null || record.getPubkey() == null) {
                        continue;
                    }
                    if (record.getRandaoCommitment() == null) {
                        record.setRandaoCommitment(stakeCommitment(fe.blockHash(), store));
                    }
                    events.add(new Event(fe.position(), fe.blockHash(), fe.pubkey(), true, false, false,
                            record));
                    long applyEpoch = transitionApplyEpoch(fe.position(), fe.evaluationEpoch(), slots);
                    transitions.add(new AncestryChurnReplay.Transition(fe.blockHash(), fe.pubkey(),
                            fe.position(), applyEpoch, true,
                            transitionBaseActivation(applyEpoch, record.getActivatedEpoch(), slots)));
                } else if (fe.kind() == 'X') {
                    if (fe.pubkey() == null) {
                        continue;
                    }
                    events.add(new Event(fe.position(), fe.blockHash(), fe.pubkey(), false, false, true,
                            null));
                    long applyEpoch = transitionApplyEpoch(fe.position(), fe.evaluationEpoch(), slots);
                    transitions.add(new AncestryChurnReplay.Transition(fe.blockHash(), fe.pubkey(),
                            fe.position(), applyEpoch, false, -1L));
                } else if (fe.kind() == 'L') {
                    if (fe.pubkey() == null || !fe.applied()) {
                        continue;
                    }
                    events.add(new Event(fe.position(), fe.blockHash(), fe.pubkey(), false, true, false,
                            null));
                }
            }
        } else {
            for (Map.Entry<Sha256Hash, Long> e : orderedConfirmed()) {
                Sha256Hash blockHash = e.getKey();
                long position = e.getValue();
                Block block = store.get(blockHash);
                if (block == null) {
                    BranchFacts.ActionFact af = BranchFacts.readAction(blockHash, store);
                    if (af != null) {
                        emitActionFact(af, blockHash, position, confirmingBeacons.get(blockHash),
                                store, slots, events, transitions);
                        continue;
                    }
                    if (store.isBlockPruned(blockHash)) {
                        throw new PrunedAncestryException("confirmed block body is pruned: " + blockHash);
                    }
                    throw new TransientCheckException("confirmed block body is missing: " + blockHash);
                }
                if (block.getBlockType() == BlockType.BLOCKTYPE_STAKE) {
                    StakeRecord record = StakeService.stakeRecordFromBlock(block, store, params);
                    if (record == null || record.getPubkey() == null) {
                        continue;
                    }
                    events.add(new Event(position, blockHash, record.getPubkey(), true, false, false, record));
                    long applyEpoch = transitionApplyEpoch(position,
                            StakeService.evaluationEpoch(block, store, slots), slots);
                    transitions.add(new AncestryChurnReplay.Transition(blockHash, record.getPubkey(), position,
                            applyEpoch, true,
                            transitionBaseActivation(applyEpoch, record.getActivatedEpoch(), slots)));
                } else if (block.getBlockType() == BlockType.BLOCKTYPE_EXIT) {
                    byte[] pubkey = exitPubkey(block, blockHash);
                    if (pubkey != null) {
                        events.add(new Event(position, blockHash, pubkey, false, false, true, null));
                        long applyEpoch = transitionApplyEpoch(position,
                                StakeService.evaluationEpoch(block, store, slots), slots);
                        transitions.add(new AncestryChurnReplay.Transition(blockHash, pubkey, position,
                                applyEpoch, false, -1L));
                    }
                } else if (block.getBlockType() == BlockType.BLOCKTYPE_SLASHING) {
                    byte[] pubkey = slashingPubkey(block, blockHash);
                    if (pubkey != null && slashEventApplied(store,
                            confirmingBeacons.get(blockHash), blockHash)) {
                        events.add(new Event(position, blockHash, pubkey, false, true, false, null));
                    }
                }
            }
        }
        events.sort(Comparator.comparingLong(Event::position)
                .thenComparing(ev -> ev.blockHash().toString()));

        List<AncestryChurnReplay.SlashOffence> slashOffences = new ArrayList<>();
        for (Event ev : events) {
            if (ev.slash() && ev.pubkey() != null) {
                long slashEffective = ev.position() > 0 ? ev.position() - 1 : 0L;
                long slashEpoch = slots > 0 ? slashEffective / slots : 0L;
                slashOffences.add(new AncestryChurnReplay.SlashOffence(ev.position(), slashEpoch,
                        ev.pubkey()));
            }
        }
        AncestryChurnReplay.Replay replay = AncestryChurnReplay.replay(transitions,
                net.bigtai.store.GenesisValidatorSeeds.configured().size(), slashOffences);
        Map<Sha256Hash, Long> admittedApplyEpochs = replay.applyEpochs();

        List<LifecycleEvent> lifecycleEvents = new ArrayList<>();
        for (Event ev : events) {
            if (ev.pubkey() == null) {
                continue;
            }
            char kind = ev.stake() ? 'S' : (ev.slash() ? 'L' : 'X');
            long effective = ev.exit()
                    ? branchEffectiveExitPosition(ev, admittedApplyEpochs, slots)
                    : (ev.position() > 0 ? ev.position() - 1 : 0L);
            lifecycleEvents.add(new LifecycleEvent(effective, ev.blockHash(), ev.pubkey(), kind));
        }

        // Phase 6b: the applied fact wins; a never-applied block uses the replay.
        Map<Sha256Hash, Long> replayActivations = replay.stakeActivations();

        List<Generation> allGenerations = new ArrayList<>();
        Map<String, Generation> current = new LinkedHashMap<>();
        int index = 0;
        while (index < events.size()) {
            long position = events.get(index).position();
            int end = index;
            while (end < events.size() && events.get(end).position() == position) {
                end++;
            }
            for (int i = index; i < end; i++) {
                Event ev = events.get(i);
                if (!ev.stake()) {
                    continue;
                }
                String pubkeyHex = Utils.HEX.encode(ev.pubkey());
                Generation generation = current.get(pubkeyHex);
                if (generation == null || generation.ended) {
                    // The activation fact is keyed by this branch's confirming
                    // beacon; when absent (a node that never applied it) replay
                    // the churn schedule deterministically.
                    Sha256Hash confirmingBeacon = confirmingBeacons.get(ev.blockHash());
                    long applied = StakeService.stakeActivationOf(ev.blockHash(), confirmingBeacon, store);
                    boolean seedReplacement = StakeService.isSeedReplacement(ev.blockHash(), store)
                            || StakeService.isGenesisSeedIdentity(ev.pubkey(), store);
                    long activation = seedReplacement ? 0L : (applied >= 0 ? applied
                            : replayActivations.getOrDefault(ev.blockHash(),
                                    ev.record().getActivatedEpoch()));
                    generation = new Generation(ev.pubkey(), ev.blockHash(), ev.position(),
                            ev.record(), ev.record().getAmount(), activation);
                    generation.stakeBlocks.add(ev.blockHash());
                    current.put(pubkeyHex, generation);
                    allGenerations.add(generation);
                } else {
                    generation.amount = generation.amount.add(
                            ev.record().getAmount() == null ? BigInteger.ZERO : ev.record().getAmount());
                    generation.stakeBlocks.add(ev.blockHash());
                }
            }
            for (int i = index; i < end; i++) {
                Event ev = events.get(i);
                if (ev.stake()) {
                    continue;
                }
                String pubkeyHex = Utils.HEX.encode(ev.pubkey());
                Generation generation = current.get(pubkeyHex);
                if (generation == null) {
                    continue;
                }
                long effective = ev.exit()
                        ? branchEffectiveExitPosition(ev, admittedApplyEpochs, slots)
                        : (ev.position() > 0 ? ev.position() - 1 : 0L);
                if (ev.slash()) {
                    generation.slashPosition = generation.slashPosition < 0 ? effective
                            : Math.min(generation.slashPosition, effective);
                } else if (ev.exit()) {
                    generation.exitPosition = generation.exitPosition < 0 ? effective
                            : Math.min(generation.exitPosition, effective);
                }
                generation.ended = true;
            }
            index = end;
        }

        // A rejected re-stake must not consume churn slots or shift an accepted
        // generation's release tranche. Determine the accepted generations and
        // their release schedule together: remove any generation that fails the
        // shared finalized-release re-stake predicate, recompute the schedule,
        // and repeat until the accepted set is stable.
        List<Generation> remainingCandidates = new ArrayList<>(allGenerations);
        List<Generation> acceptedGenerations = new ArrayList<>();
        Map<String, Generation> lastAccepted = new LinkedHashMap<>();
        if (!remainingCandidates.isEmpty()) {
            while (true) {
                computeReleaseSchedule(remainingCandidates, beacons, slots);
                Map<String, List<Generation>> byPubkey = new LinkedHashMap<>();
                for (Generation g : remainingCandidates) {
                    byPubkey.computeIfAbsent(g.pubkeyHex, k -> new ArrayList<>()).add(g);
                }
                List<Generation> nextAccepted = new ArrayList<>();
                Map<String, Generation> nextLastAccepted = new LinkedHashMap<>();
                Set<Generation> rejected = java.util.Collections.newSetFromMap(
                        new java.util.IdentityHashMap<>());
                for (Map.Entry<String, List<Generation>> e : byPubkey.entrySet()) {
                    List<Generation> list = e.getValue();
                    list.sort(Comparator.comparingLong((Generation g) -> g.startPosition)
                            .thenComparing(g -> g.startBlock.toString()));
                    Generation accepted = null;
                    for (Generation candidate : list) {
                        if (accepted == null) {
                            accepted = candidate;
                            nextAccepted.add(candidate);
                            continue;
                        }
                        boolean releasedBeforeRestake = accepted.ended
                                && accepted.exitPosition >= 0 && accepted.slashPosition < 0
                                && accepted.releaseEpoch >= 0
                                && slots > 0
                                && accepted.releaseEpoch <= candidate.startPosition / slots;
                        if (releasedBeforeRestake) {
                            // The finality proof must use the branch's accepted
                            // generations, never a candidate that is being (or
                            // has been) rejected in this convergence pass, and
                            // must include local rows with no lifecycle
                            // generation (genesis/legacy seeds). Build same
                            // view as StakeService.branchDerivedActiveStore.
                            List<BranchGeneration> activeView = new ArrayList<>();
                            for (Generation g : remainingCandidates) {
                                if (!rejected.contains(g)) {
                                    activeView.add(branchGeneration(g));
                                }
                            }
                            releasedBeforeRestake = releaseFinalizedBefore(
                                    confirmingBeacons.get(candidate.startBlock),
                                    accepted.releaseEpoch, slots, store, activeView, expectedEraId);
                        }
                        if (releasedBeforeRestake) {
                            accepted = candidate;
                            nextAccepted.add(candidate);
                        } else {
                            rejected.add(candidate);
                        }
                    }
                    nextLastAccepted.put(e.getKey(), accepted);
                }
                if (rejected.isEmpty()) {
                    acceptedGenerations = nextAccepted;
                    lastAccepted = nextLastAccepted;
                    break;
                }
                remainingCandidates.removeIf(rejected::contains);
            }
        }

        Map<String, StakeRecord> stakes = new LinkedHashMap<>();
        Map<String, Long> slashed = new HashMap<>();
        Map<String, Long> exited = new HashMap<>();
        List<BranchGeneration> branchGenerations = new ArrayList<>();
        for (Generation g : acceptedGenerations) {
            branchGenerations.add(branchGeneration(g));
        }
        for (Map.Entry<String, Generation> e : lastAccepted.entrySet()) {
            Generation g = e.getValue();
            if (g == null) {
                continue;
            }
            StakeRecord record = new StakeRecord(g.startRecord.getPubkey(), g.amount,
                    g.startRecord.getWithdrawalCredentials());
            record.setBlockHash(g.startBlock);
            record.setTxHash(g.startRecord.getTxHash());
            record.setActivatedEpoch(g.activation);
            record.setRandaoCommitment(g.startRecord.getRandaoCommitment());
            stakes.put(e.getKey(), record);
            if (g.slashPosition >= 0) {
                slashed.put(e.getKey(), g.slashPosition);
            } else if (g.exitPosition >= 0) {
                exited.put(e.getKey(), g.exitPosition);
            }
        }
        Set<Sha256Hash> acceptedStakeBlocks = new java.util.LinkedHashSet<>();
        for (Generation g : acceptedGenerations) {
            acceptedStakeBlocks.addAll(g.stakeBlocks);
        }
        return new Derived(stakes, slashed, exited, branchGenerations, acceptedStakeBlocks,
                lifecycleEvents);
    }

    /**
     * Assigns the deterministic withdrawal-release tranche for every generation
     * in {@code generations}. Only accepted generations are passed here, so a
     * rejected re-stake cannot consume a churn slot or delay another release.
     */
    private static void computeReleaseSchedule(List<Generation> generations, List<Beacon> beacons, long slots) {
        for (Generation g : generations) {
            g.releaseEpoch = -1L;
            g.withdrawableEpoch = -1L;
        }
        if (slots <= 0 || generations.isEmpty()) {
            return;
        }
        long delay = StakeService.withdrawalDelayEpochs(slots);
        long maxEpoch = 0L;
        for (Beacon b : beacons) {
            maxEpoch = Math.max(maxEpoch, b.chainlength() / slots);
        }
        for (Generation g : generations) {
            long eventPosition = g.exitPosition >= 0 ? g.exitPosition : g.slashPosition;
            if (eventPosition >= 0) {
                g.withdrawableEpoch = eventPosition / slots + delay;
            }
        }
        List<Generation> candidates = new ArrayList<>();
        long minWithdrawable = Long.MAX_VALUE;
        for (Generation g : generations) {
            if (g.withdrawableEpoch >= 0) {
                candidates.add(g);
                minWithdrawable = Math.min(minWithdrawable, g.withdrawableEpoch);
            }
        }
        if (candidates.isEmpty() || minWithdrawable > maxEpoch) {
            return;
        }
        int remaining = candidates.size();
        for (long epoch = Math.max(0L, minWithdrawable); epoch <= maxEpoch && remaining > 0; epoch++) {
            long active = 0L;
            for (Generation g : generations) {
                long exitPosition = g.exitPosition;
                if (g.activation <= epoch
                        && (exitPosition < 0 || exitPosition / slots > epoch)
                        && (g.slashPosition < 0 || g.slashPosition / slots > epoch)) {
                    active++;
                }
            }
            long churn = StakeService.churnLimit(active);
            List<Generation> eligible = new ArrayList<>();
            for (Generation g : candidates) {
                if (g.releaseEpoch < 0 && g.withdrawableEpoch <= epoch) {
                    eligible.add(g);
                }
            }
            eligible.sort(Comparator
                    .comparingLong((Generation g) -> g.withdrawableEpoch)
                    .thenComparing(g -> g.pubkeyHex)
                    .thenComparing(g -> g.startBlock.toString()));
            int take = (int) Math.min(churn, eligible.size());
            for (int i = 0; i < take; i++) {
                eligible.get(i).releaseEpoch = epoch;
                remaining--;
            }
        }
    }

    /**
     * True only when the release tranche epoch was finalized on the branch
     * ending at the candidate's confirming beacon. Re-stake eligibility, bond
     * release, churn and slashing share this one finality rule so the fold can
     * never accept a re-stake that local application still holds retired.
     */
    private static BranchGeneration branchGeneration(Generation g) {
        return new BranchGeneration(g.pubkeyHex, g.pubkey, g.startBlock,
                g.startRecord == null ? null : g.startRecord.getWithdrawalCredentials(),
                g.startRecord == null ? null : g.startRecord.getTxHash(), g.amount,
                g.activation, g.startPosition, g.exitPosition, g.slashPosition,
                g.withdrawableEpoch, g.releaseEpoch);
    }

    static boolean releaseFinalizedBefore(Sha256Hash confirmingBeacon, long releaseEpoch, long slots,
            BlockStoreInterface store, List<BranchGeneration> generations) {
        return releaseFinalizedBefore(confirmingBeacon, releaseEpoch, slots, store, generations,
                null);
    }

    static boolean releaseFinalizedBefore(Sha256Hash confirmingBeacon, long releaseEpoch, long slots,
            BlockStoreInterface store, List<BranchGeneration> generations, Long expectedEraId) {
        if (releaseEpoch < 0 || slots <= 0) {
            return false;
        }
        if (confirmingBeacon == null || store == null) {
            throw new TransientCheckException(
                    "re-stake release finality anchor is unavailable");
        }
        long anchorCl;
        try {
            Block anchor = store.get(confirmingBeacon);
            anchorCl = store.getRewardChainLength(confirmingBeacon);
            if (anchorCl < 0 && anchor != null && anchor.getBlockType() == BlockType.BLOCKTYPE_BEACON
                    && anchor.getTransactions() != null && !anchor.getTransactions().isEmpty()) {
                RewardInfo ri = new RewardInfo().parseChecked(anchor.getTransactions().get(0).getData());
                anchorCl = ri == null ? -1L : ri.getChainlength();
            }
            if (anchorCl < 0 && anchor == null) {
                BranchFacts.BeaconFact fact = BranchFacts.read(confirmingBeacon, store);
                if (fact != null) {
                    anchorCl = fact.chainlength();
                }
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "re-stake release anchor is not readable at " + confirmingBeacon, e);
        }
        if (anchorCl < 0) {
            // Missing anchor position is missing chain state, never "the
            // release was not finalized": returning false here made a lagging
            // or pruned node permanently reject a re-stake that a full node
            // accepted.
            throw new TransientCheckException(
                    "re-stake release anchor position is not derivable for " + confirmingBeacon);
        }
        long anchorEpoch = anchorCl / slots;
        if (anchorEpoch < releaseEpoch) {
            return false;
        }
        try {
            BlockStoreInterface activeView = branchDerivedActiveStore(store, generations, slots);
            CasperService.AncestryFinality finality = expectedEraId == null
                    ? CasperService.finalityOnAncestry(
                            confirmingBeacon, anchorCl, activeView, slots, anchorEpoch)
                    : CasperService.finalityOnAncestry(
                            confirmingBeacon, anchorCl, activeView, slots, anchorEpoch,
                            expectedEraId);
            if (finality == null || !finality.complete) {
                throw new TransientCheckException(
                        "re-stake release finality ancestry is incomplete at " + confirmingBeacon);
            }
            return finality.highestFinalizedEpoch >= releaseEpoch;
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "re-stake release finality ancestry is not derivable at " + confirmingBeacon, e);
        }
    }

    /**
     * Shared branch-derived active-set view used by both the fold's re-stake
     * release finality and slashing's release check. It returns the accepted
     * branch generations plus local stake rows whose pubkey has NO branch
     * lifecycle generation (configured genesis/legacy seeds). A row whose
     * pubkey has a branch generation is represented solely by that generation,
     * so a node that never applied the local row reaches the same weights.
     */
    public static BlockStoreInterface branchDerivedActiveStore(BlockStoreInterface delegate,
            List<BranchGeneration> acceptedGenerations, long slots) {
        final List<BranchGeneration> gens = acceptedGenerations == null
                ? List.of() : List.copyOf(acceptedGenerations);
        final Set<String> branchPubkeys = new HashSet<>();
        for (BranchGeneration g : gens) {
            if (g != null && g.pubkeyHex() != null) {
                branchPubkeys.add(g.pubkeyHex());
            }
        }
        return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                BlockStoreInterface.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("getActiveStakeDepositsOnAncestry".equals(name)
                            || "getActiveStakeDepositsOnAncestryAtPosition".equals(name)) {
                        long epoch = ((Number) args[0]).longValue();
                        Sha256Hash anchorHash = (Sha256Hash) args[1];
                        long overrideBound = args.length > 2 && args[2] instanceof Number n
                                ? n.longValue() : -1L;
                        Block anchor = anchorHash == null ? null : delegate.get(anchorHash);
                        long anchorCl = anchorHash == null ? -1L : delegate.getRewardChainLength(anchorHash);
                        if (anchorCl < 0 && anchor != null) {
                            try {
                                net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                                        .parseChecked(anchor.getTransactions().get(0).getData());
                                anchorCl = ri == null ? -1L : ri.getChainlength();
                            } catch (Exception ignore) {
                                anchorCl = -1L;
                            }
                        }
                        if (anchorCl < 0 && anchorHash != null) {
                            BranchFacts.BeaconFact fact = BranchFacts.read(anchorHash, delegate);
                            if (fact != null) {
                                anchorCl = fact.chainlength();
                            }
                        }
                        long bound = overrideBound >= 0 ? overrideBound
                                : net.bigtai.store.BlockStoreInterface.activeSetPositionBound(
                                        anchorCl, epoch, slots);
                        Map<String, BranchGeneration> latest = new java.util.LinkedHashMap<>();
                        for (BranchGeneration g : gens) {
                            if (g == null || g.pubkeyHex() == null) {
                                continue;
                            }
                            if (bound >= 0 && g.startPosition() > bound) {
                                continue;
                            }
                            latest.put(g.pubkeyHex(), g);
                        }
                        Map<String, StakeRecord> active = new java.util.LinkedHashMap<>();
                        List<StakeRecord> localRows = null;
                        BranchSeedFacts seedFacts = null;
                        boolean seedFallback = false;
                        // Recursive release-finality resolution inside the fold
                        // itself must not re-enter validation-mode fold
                        // derivation: the overlaid generations already carry
                        // the branch lifecycle, and only local no-generation
                        // seed rows are needed from the delegate.
                        BlockStoreInterface localStore =
                                net.bigtai.server.service.base.ReferenceVerdicts.rawStore(delegate);
                        try {
                            boolean atPosition = "getActiveStakeDepositsOnAncestryAtPosition".equals(name)
                                    || overrideBound >= 0;
                            localRows = atPosition
                                    ? localStore.getActiveStakeDepositsOnAncestryAtPosition(epoch, anchorHash,
                                            overrideBound)
                                    : localStore.getActiveStakeDepositsOnAncestry(epoch, anchorHash);
                        } catch (TransientCheckException prunedOrMissing) {
                            // Only a proven pruned anchor may use the branch
                            // facts. A missing anchor or a transient store
                            // failure must defer instead of silently shrinking
                            // the active set.
                            if (!isProvablyPrunedAnchor(delegate, anchorHash, prunedOrMissing)) {
                                throw prunedOrMissing;
                            }
                            seedFacts = readBranchSeedFacts(anchorHash, delegate, slots);
                            if (seedFacts == null) {
                                throw new TransientCheckException(
                                        "pruned anchor branch facts are unavailable for " + anchorHash,
                                        prunedOrMissing);
                            }
                            // A pruned historical anchor cannot be read through
                            // the body-based local path. The branch generations
                            // below cover staked pubkeys; no-generation seeds
                            // are reconstructed from the immutable genesis seed
                            // configuration plus branch-indexed lifecycle and
                            // leak facts.
                            localRows = branchSeedRows(delegate, branchPubkeys, epoch, bound, seedFacts);
                            seedFallback = true;
                        }
                        if (localRows != null) {
                            for (StakeRecord r : localRows) {
                                if (r == null || r.getPubkey() == null) {
                                    continue;
                                }
                                String key = Utils.HEX.encode(r.getPubkey());
                                if (!branchPubkeys.contains(key)) {
                                    active.put(key, r);
                                }
                            }
                        }
                        for (BranchGeneration g : latest.values()) {
                            if (g.activationEpoch() < 0 || g.activationEpoch() > epoch) {
                                continue;
                            }
                            if (bound >= 0 && g.exitPosition() >= 0 && g.exitPosition() <= bound) {
                                continue;
                            }
                            if (bound >= 0 && g.slashPosition() >= 0 && g.slashPosition() <= bound) {
                                continue;
                            }
                            StakeRecord r = new StakeRecord(g.pubkey(), g.amount(), null);
                            r.setActivatedEpoch(g.activationEpoch());
                            r.setBlockHash(g.originStakeBlock());
                            active.put(g.pubkeyHex(), r);
                        }
                        if (seedFallback) {
                            List<StakeRecord> list = new ArrayList<>(active.values());
                            applyBranchSeedLeakDeltas(list, epoch, bound, delegate, seedFacts);
                            return list;
                        }
                        return new ArrayList<>(active.values());
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (java.lang.reflect.InvocationTargetException e) {
                        Throwable cause = e.getCause();
                        if (cause instanceof RuntimeException re) {
                            throw re;
                        }
                        if (cause instanceof Error er) {
                            throw er;
                        }
                        throw cause;
                    }
                });
    }

    /** Branch-indexed lifecycle and ancestry facts for seed reconstruction. */
    private record BranchSeedFacts(Map<Sha256Hash, Long> beacons,
            Map<String, Long> slashPositions, Map<String, Long> exitPositions) {
    }

    /**
     * Only a proven pruned anchor may use the body-free branch-fact fallback.
     * A missing anchor, an unreadable store row, or any other transient is
     * missing chain state and must defer.
     */
    private static boolean isProvablyPrunedAnchor(BlockStoreInterface store,
            Sha256Hash anchorHash, TransientCheckException failure) {
        if (anchorHash == null || store == null) {
            return false;
        }
        try {
            if (store.isBlockPruned(anchorHash)) {
                return true;
            }
        } catch (Exception ignored) {
            // Fall back to the explicit pruning signal below.
        }
        return failure instanceof PrunedAncestryException;
    }

    /**
     * Reads the branch-indexed facts (beacon positions, confirmed slash/exit
     * outcomes) for the ancestry ending at {@code anchor}. No block body is
     * loaded, so physical pruning cannot change the result.
     *
     * @return null when the fact chain cannot be proven complete
     */
    private static BranchSeedFacts readBranchSeedFacts(Sha256Hash anchor, BlockStoreInterface store,
            long slots) {
        if (anchor == null || store == null) {
            return null;
        }
        Map<Sha256Hash, Long> beacons = new LinkedHashMap<>();
        Map<String, Long> slashPositions = new HashMap<>();
        Map<String, Long> exitPositions = new HashMap<>();
        Map<Sha256Hash, BranchFacts.LifecycleFact> lifecycle = new LinkedHashMap<>();
        Set<Sha256Hash> seen = new HashSet<>();
        Sha256Hash cursor = anchor;
        while (cursor != null && !Sha256Hash.ZERO_HASH.equals(cursor)) {
            if (!seen.add(cursor) || seen.size() > MAX_ANCESTRY_WALK) {
                throw new TransientCheckException(
                        "branch seed fact ancestry cycle or bound at " + cursor);
            }
            BranchFacts.BeaconFact fact = BranchFacts.read(cursor, store);
            if (fact == null) {
                boolean terminal = false;
                try {
                    if (store.getRewardChainLength(cursor) == 0L
                            && CanonicalConfirmation.isConfirmed(cursor, store, 0L)) {
                        terminal = true;
                    }
                } catch (TransientCheckException e) {
                    throw e;
                } catch (Exception ignored) {
                    // fall through to the body check
                }
                Block body = null;
                try {
                    body = store.get(cursor);
                } catch (Exception e) {
                    throw new TransientCheckException(
                            "branch seed fact ancestry is unreadable at " + cursor, e);
                }
                if (!terminal) {
                    terminal = body != null && body.getBlockType() == BlockType.BLOCKTYPE_INITIAL;
                }
                if (terminal) {
                    beacons.put(cursor, 0L);
                    break;
                }
                if (body == null) {
                    return null;
                }
                // A fixture/legacy store may have a stored beacon without a
                // branch fact. Its body carries the same immutable reward link.
                if (body.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
                    RewardInfo ri = rewardInfo(body, cursor);
                    if (ri.getChainlength() < 0) {
                        return null;
                    }
                    beacons.put(cursor, ri.getChainlength());
                    if (ri.getBlocks() != null) {
                        java.util.Set<Sha256Hash> acceptedRefs;
                        try {
                            acceptedRefs = net.bigtai.server.service.base.ReferenceVerdicts
                                    .acceptedReferencesOnBranch(store, cursor, ri.getBlocks());
                        } catch (net.bigtai.exception.BlockStoreException unreadable) {
                            throw new TransientCheckException(
                                    "branch seed reference summary is unreadable at " + cursor,
                                    unreadable);
                        }
                        for (Sha256Hash ref : acceptedRefs) {
                            BranchFacts.ActionFact af = BranchFacts.readAction(ref, store);
                            if (af == null || af.kind() == 0 || af.pubkey() == null) {
                                continue;
                            }
                            boolean applied = af.kind() != 'L'
                                    || slashEventApplied(store, cursor, ref);
                            addSeedLifecycle(lifecycle,
                                    af.lifecycle(ri.getChainlength(), ref, cursor).withApplied(applied));
                        }
                    }
                    Sha256Hash prev = ri.getPrevRewardHash();
                    if (prev == null) {
                        return null;
                    }
                    cursor = prev;
                    continue;
                }
                return null;
            }
            beacons.put(fact.hash(), fact.chainlength());
            if (fact.confirmed()) {
                for (BranchFacts.LifecycleFact fe : fact.events()) {
                    addSeedLifecycle(lifecycle, fe);
                }
            } else {
                for (Sha256Hash ref : acceptedFactReferences(store, fact)) {
                    BranchFacts.ActionFact af = BranchFacts.readAction(ref, store);
                    if (af == null || af.kind() == 0 || af.pubkey() == null) {
                        continue;
                    }
                    boolean applied = af.kind() != 'L'
                            || slashEventApplied(store, fact.hash(), ref);
                    addSeedLifecycle(lifecycle,
                            af.lifecycle(fact.chainlength(), ref, fact.hash()).withApplied(applied));
                }
            }
            Sha256Hash parent = fact.prevReward();
            if (parent == null) {
                return null;
            }
            cursor = parent;
        }
        recordSeedLifecyclePositions(lifecycle, slots, slashPositions, exitPositions);
        return new BranchSeedFacts(beacons, slashPositions, exitPositions);
    }

    /** One earliest lifecycle event per block, matching {@link #derive}. */
    private static void addSeedLifecycle(Map<Sha256Hash, BranchFacts.LifecycleFact> unique,
            BranchFacts.LifecycleFact fe) {
        if (fe == null || fe.blockHash() == null || fe.kind() == 0 || fe.pubkey() == null) {
            return;
        }
        BranchFacts.LifecycleFact prior = unique.get(fe.blockHash());
        if (prior == null || fe.position() < prior.position()
                || (fe.position() == prior.position()
                        && fe.confirmingBeacon() != null && prior.confirmingBeacon() != null
                        && fe.confirmingBeacon().toString()
                                .compareTo(prior.confirmingBeacon().toString()) < 0)) {
            unique.put(fe.blockHash(), fe);
        }
    }

    /**
     * Reconstructs seed slash/exit exclusion positions from branch facts using
     * the same L-1 effective position as {@link #derive}, even when the anchor
     * block body is pruned.
     */
    private static void recordSeedLifecyclePositions(
            Map<Sha256Hash, BranchFacts.LifecycleFact> lifecycle, long slots,
            Map<String, Long> slashPositions, Map<String, Long> exitPositions) {
        if (lifecycle == null || lifecycle.isEmpty()) {
            return;
        }
        // C5: reconstruct the same churn-admission stream as derive() so a
        // churn-deferred EXIT gets the same prepare-epoch boundary on a pruned
        // anchor read as on a full node.
        List<AncestryChurnReplay.Transition> transitions = new ArrayList<>();
        List<AncestryChurnReplay.SlashOffence> slashOffences = new ArrayList<>();
        for (BranchFacts.LifecycleFact fe : lifecycle.values()) {
            if (fe == null || fe.blockHash() == null || fe.pubkey() == null || fe.position() < 0) {
                continue;
            }
            if (fe.kind() == 'S') {
                long applyEpoch = transitionApplyEpoch(fe.position(), fe.evaluationEpoch(), slots);
                transitions.add(new AncestryChurnReplay.Transition(fe.blockHash(), fe.pubkey(),
                        fe.position(), applyEpoch, true,
                        transitionBaseActivation(applyEpoch, fe.activation(), slots)));
            } else if (fe.kind() == 'X') {
                long applyEpoch = transitionApplyEpoch(fe.position(), fe.evaluationEpoch(), slots);
                transitions.add(new AncestryChurnReplay.Transition(fe.blockHash(), fe.pubkey(),
                        fe.position(), applyEpoch, false, -1L));
            } else if (fe.kind() == 'L' && fe.applied()) {
                long slashEffective = fe.position() > 0 ? fe.position() - 1 : 0L;
                long slashEpoch = slots > 0 ? slashEffective / slots : 0L;
                slashOffences.add(new AncestryChurnReplay.SlashOffence(fe.position(), slashEpoch,
                        fe.pubkey()));
            }
        }
        AncestryChurnReplay.Replay replay = AncestryChurnReplay.replay(transitions,
                net.bigtai.store.GenesisValidatorSeeds.configured().size(), slashOffences);
        Map<Sha256Hash, Long> admittedApplyEpochs = replay.applyEpochs();
        for (BranchFacts.LifecycleFact fe : lifecycle.values()) {
            if (fe.pubkey() == null || fe.position() < 0) {
                continue;
            }
            if (fe.kind() == 'L') {
                if (!fe.applied()) {
                    continue;
                }
                long effective = fe.position() > 0 ? fe.position() - 1 : 0L;
                recordSeedEffective(fe.pubkey(), 'L', effective, slashPositions, exitPositions);
            } else if (fe.kind() == 'X') {
                long base = fe.position() > 0 ? fe.position() - 1 : 0L;
                long effective = base;
                Long applied = admittedApplyEpochs.get(fe.blockHash());
                if (applied != null && applied > 0 && slots > 0) {
                    try {
                        long boundary = Math.multiplyExact(applied, slots) - 1L;
                        effective = Math.max(base, boundary);
                    } catch (ArithmeticException overflow) {
                        effective = base;
                    }
                }
                recordSeedEffective(fe.pubkey(), 'X', effective, slashPositions, exitPositions);
            }
        }
    }

    private static void recordSeedEffective(byte[] pubkey, char kind, long effective,
            Map<String, Long> slashPositions, Map<String, Long> exitPositions) {
        if (pubkey == null || effective < 0 || (kind != 'L' && kind != 'X')) {
            return;
        }
        String key = Utils.HEX.encode(pubkey);
        Map<String, Long> target = kind == 'L' ? slashPositions : exitPositions;
        Long prior = target.get(key);
        if (prior == null || effective < prior) {
            target.put(key, effective);
        }
    }

    /**
     * C2: bootstrap seed identities derived from the immutable genesis
     * configuration plus the beacon's branch lifecycle facts. It never consults
     * local stake-row presence: a node whose local table has not replayed (or
     * still carries a losing branch's row) must reach the same verdict.
     *
     * @throws TransientCheckException when the ancestry facts cannot be proven
     */
    public static List<StakeRecord> bootstrapSeedRows(Sha256Hash anchorHash, long positionBound,
            BlockStoreInterface store, long slots) {
        if (anchorHash == null || store == null) {
            throw new TransientCheckException("bootstrap seed ancestry is unavailable");
        }
        BranchSeedFacts facts = readBranchSeedFacts(anchorHash, store, slots);
        if (facts == null) {
            throw new TransientCheckException(
                    "bootstrap seed ancestry cannot be proven at " + anchorHash);
        }
        List<StakeRecord> out = new ArrayList<>();
        for (net.bigtai.store.GenesisValidatorSeeds.Seed seed
                : net.bigtai.store.GenesisValidatorSeeds.configured()) {
            if (seed == null || seed.pubkey == null) {
                continue;
            }
            String key = Utils.HEX.encode(seed.pubkey);
            if (seedOffenceOnBranch(facts, key, positionBound)) {
                continue;
            }
            StakeRecord copy = new StakeRecord(seed.pubkey, seed.amount, null);
            copy.setBlockHash(null);
            copy.setTxHash(net.bigtai.store.GenesisValidatorSeeds.seedMarker(seed.pubkey));
            copy.setActivatedEpoch(0L);
            out.add(copy);
        }
        out.sort(Comparator.comparing(r -> Utils.HEX.encode(r.getPubkey())));
        return out;
    }

    private static boolean seedOffenceOnBranch(BranchSeedFacts facts, String pubkeyHex, long bound) {
        if (facts == null || pubkeyHex == null) {
            return false;
        }
        Long slash = facts.slashPositions().get(pubkeyHex);
        if (slash != null && (bound < 0 || slash <= bound)) {
            return true;
        }
        Long exit = facts.exitPositions().get(pubkeyHex);
        return exit != null && (bound < 0 || exit <= bound);
    }

    /**
     * No-generation seed rows derived from immutable genesis seed configuration
     * plus branch-indexed facts. Membership, weight, slash, exit and position
     * bound use the same rules as the full-node ancestry read; local stake rows
     * are consulted only for legacy seeds that have no configuration entry.
     */
    private static List<StakeRecord> branchSeedRows(BlockStoreInterface store,
            Set<String> branchPubkeys, long epoch, long bound, BranchSeedFacts facts) {
        Map<String, StakeRecord> out = new LinkedHashMap<>();
        if (epoch >= 0) {
            for (net.bigtai.store.GenesisValidatorSeeds.Seed seed
                    : net.bigtai.store.GenesisValidatorSeeds.configured()) {
                if (seed == null || seed.pubkey == null) {
                    continue;
                }
                String key = Utils.HEX.encode(seed.pubkey);
                if (branchPubkeys.contains(key) || seedOffenceOnBranch(facts, key, bound)) {
                    continue;
                }
                StakeRecord copy = new StakeRecord(seed.pubkey, seed.amount, null);
                copy.setBlockHash(null);
                copy.setTxHash(net.bigtai.store.GenesisValidatorSeeds.seedMarker(seed.pubkey));
                copy.setActivatedEpoch(0L);
                out.put(key, copy);
            }
        }
        List<StakeRecord> all;
        try {
            all = store.getAllStakeDeposits();
        } catch (Exception e) {
            throw new TransientCheckException("local seed stake rows are not readable", e);
        }
        if (all != null) {
            for (StakeRecord r : all) {
                if (r == null || r.getPubkey() == null || r.isRefundLock()
                        || r.getBlockHash() != null) {
                    continue;
                }
                String key = Utils.HEX.encode(r.getPubkey());
                if (branchPubkeys.contains(key) || out.containsKey(key)
                        || seedOffenceOnBranch(facts, key, bound)) {
                    continue;
                }
                if (r.getActivatedEpoch() < 0 || r.getActivatedEpoch() > epoch) {
                    continue;
                }
                BigInteger seedAmount = localSeedAmount(r, store);
                if (seedAmount == null) {
                    continue;
                }
                StakeRecord copy = new StakeRecord(r.getPubkey(), seedAmount,
                        r.getWithdrawalCredentials());
                copy.setBlockHash(null);
                copy.setTxHash(r.getTxHash());
                copy.setActivatedEpoch(r.getActivatedEpoch());
                out.put(key, copy);
            }
        }
        List<StakeRecord> list = new ArrayList<>(out.values());
        list.sort(Comparator.comparing(r -> Utils.HEX.encode(r.getPubkey())));
        return list;
    }

    private static BigInteger localSeedAmount(StakeRecord row, BlockStoreInterface store) {
        net.bigtai.store.GenesisValidatorSeeds.Seed configured =
                net.bigtai.store.GenesisValidatorSeeds.configuredSeed(row.getPubkey());
        if (configured != null) {
            return configured.amount;
        }
        BigInteger replacement = StakeService.seedReplacementAmountForPubkey(
                row.getPubkey(), store);
        if (replacement != null) {
            return replacement;
        }
        if (row.getBlockHash() == null) {
            return row.getAmount() == null ? BigInteger.ZERO : row.getAmount();
        }
        return null;
    }

    /**
     * H3 equivalent for the pruned-anchor fallback: subtract weight-only leak
     * deltas whose recorded boundary is a fact on this branch at or below the
     * read's position bound and whose epoch is at or below the read epoch.
     */
    private static void applyBranchSeedLeakDeltas(List<StakeRecord> active, long currentEpoch,
            long positionBound, BlockStoreInterface store, BranchSeedFacts facts) {
        if (active == null || active.isEmpty() || currentEpoch < 0
                || store == null || facts == null) {
            return;
        }
        Map<String, byte[]> rows;
        try {
            rows = store.getPosStateByServicePrefix(CasperService.LEAK_SERVICE, "delta_");
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "inactivity-leak deltas are not readable", e);
        }
        if (rows == null || rows.isEmpty()) {
            return;
        }
        Map<String, BigInteger> applied = new HashMap<>();
        Map<Long, Boolean> visibleByEpoch = new HashMap<>();
        for (Map.Entry<String, byte[]> entry : rows.entrySet()) {
            String key = entry.getKey();
            if (key == null || !key.startsWith("delta_")) {
                continue;
            }
            int sep = key.indexOf('_', "delta_".length());
            if (sep < 0) {
                continue;
            }
            long deltaEpoch;
            try {
                deltaEpoch = Long.parseLong(key.substring("delta_".length(), sep));
            } catch (NumberFormatException bad) {
                continue;
            }
            if (deltaEpoch > currentEpoch) {
                continue;
            }
            Boolean visible = visibleByEpoch.get(deltaEpoch);
            if (visible == null) {
                visible = leakBoundaryVisibleOnBranch(deltaEpoch, facts, positionBound, store);
                visibleByEpoch.put(deltaEpoch, visible);
            }
            if (!visible) {
                continue;
            }
            BigInteger delta = weightOnlyLeakApplied(entry.getValue());
            if (delta == null || delta.signum() <= 0) {
                continue;
            }
            applied.merge(key.substring(sep + 1), delta, BigInteger::add);
        }
        if (applied.isEmpty()) {
            return;
        }
        for (StakeRecord r : active) {
            if (r == null || r.getPubkey() == null) {
                continue;
            }
            BigInteger delta = applied.get(Utils.HEX.encode(r.getPubkey()));
            if (delta == null || delta.signum() <= 0) {
                continue;
            }
            BigInteger amount = r.getAmount() == null ? BigInteger.ZERO : r.getAmount();
            r.setAmount(amount.subtract(delta).max(BigInteger.ZERO));
        }
    }

    private static boolean leakBoundaryVisibleOnBranch(long epoch, BranchSeedFacts facts,
            long positionBound, BlockStoreInterface store) {
        try {
            byte[] raw = store.getPosState(CasperService.LEAK_SERVICE, "leakb_" + epoch);
            if (raw == null || raw.length != 32) {
                return false;
            }
            Sha256Hash boundary = Sha256Hash.wrap(raw);
            Long chainlength = facts.beacons().get(boundary);
            if (chainlength == null) {
                return false;
            }
            return positionBound < 0 || chainlength <= positionBound;
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "inactivity-leak boundary is not readable for epoch " + epoch, e);
        }
    }

    private static BigInteger weightOnlyLeakApplied(byte[] raw) {
        if (raw == null) {
            return null;
        }
        String text = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
        if (!text.startsWith("v2:")) {
            return null;
        }
        String[] parts = text.split(":", -1);
        if (parts.length < 4) {
            return null;
        }
        try {
            return new BigInteger(parts[3]);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Item 8 (2026-12-19 review): the churn-adjusted activation of {@code stake}
     * from a BOUNDED window ending at the confirming beacon.
     *
     * <p>The full fold requires a walk to genesis, which a chain older than
     * {@link #MAX_ANCESTRY_WALK} beacons cannot satisfy — so the S1 writer went
     * silent on every real chain. Only transitions in the deposit's apply epoch
     * consume its churn slot, and those are confirmed within a couple of epochs
     * of the confirming beacon, so a short window reproduces apply exactly. The
     * active-set size used for the churn cap is the store's chain-derived set at
     * that epoch.</p>
     *
     * @return the activation epoch, or -1 when the window cannot place the
     *         deposit (the caller must not invent a fact)
     */
    public static long activationFromWindow(Sha256Hash stakeBlockHash, Block confirmingBeacon,
            BlockStoreInterface store, NetworkParameters params) throws BlockStoreException {
        if (stakeBlockHash == null || confirmingBeacon == null || store == null || params == null) {
            return -1L;
        }
        Block stake;
        try {
            stake = store.get(stakeBlockHash);
        } catch (BlockStoreException e) {
            throw new TransientCheckException(
                    "stake activation body is unreadable at " + stakeBlockHash, e);
        }
        if (stake == null) {
            // Missing body is missing chain state, never "no transition":
            // returning -1 here wrote a confirmation row without its activation
            // fact and diverged from a node that retained the block.
            throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                    "stake activation body is missing at " + stakeBlockHash);
        }
        long slots = params.getSlotsPerEpoch();
        // 2026-12-20 review item 6: the activation fact is derived from the
        // CONFIRMING beacon's epoch, not the STAKE parent's epoch. A STAKE built
        // on genesis (or any old beacon) and confirmed much later used to write
        // a fact at epoch ~2, retroactively making a ledger-only stake active in
        // earlier elections. The confirmation position cannot be chosen by the
        // submitter and is the chain fact every node shares.
        // 2026-12-21 review item 5: the live apply buckets the transition at the
        // CONFIRMING beacon's epoch (SX-1), never the STAKE's submitter-chosen
        // parent. Bucket here the same way, then floor the result at
        // confirmingEpoch + delay, so an old-parent STAKE cannot become active
        // in the epoch that confirms it and the fact never undercuts apply.
        long confirmingChainlength = confirmingBeacon.getBlockType() == BlockType.BLOCKTYPE_BEACON
                ? beaconOwnChainlength(confirmingBeacon, store)
                : StakeService.chainPositionOf(confirmingBeacon, store);
        long confirmingEpoch = confirmingChainlength >= 0 ? confirmingChainlength / slots : -1L;
        long applyEpoch = confirmingEpoch >= 0
                ? confirmingEpoch
                : StakeService.evaluationEpoch(stake, store, slots);
        long floor = Math.max(0L, (applyEpoch - 2L) * slots);
        List<AncestryChurnReplay.Transition> transitions = new ArrayList<>();
        java.util.Set<Sha256Hash> seen = new java.util.HashSet<>();
        Sha256Hash cursor = confirmingBeacon.getHash();
        int steps = 0;
        while (cursor != null) {
            if (steps++ >= MAX_ANCESTRY_WALK) {
                // 2026-12-18 review: never derive a partial window as a
                // missing/absent activation fact at the cap. Defer instead.
                throw new TransientCheckException(
                        "stake activation ancestry exceeds walk bound at " + cursor);
            }
            Block beacon = store.get(cursor);
            if (beacon == null) {
                throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                        "stake activation ancestry block is missing at " + cursor);
            }
            if (beacon.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                break;
            }
            if (beacon.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                cursor = beacon.getPrevBlockHash();
                continue;
            }
            RewardInfo ri = rewardInfo(beacon, cursor);
            if (ri.getChainlength() < 0) {
                throw new TransientCheckException(
                        "stake activation ancestry position is not derivable at " + cursor);
            }
            long position = ri.getChainlength();
            if (ri.getBlocks() != null) {
                // Missing/corrupt reference side state must defer the
                // confirmation rather than silently omitting the activation
                // fact. Only an explicit empty transition window returns -1.
                java.util.Set<Sha256Hash> acceptedRefs = net.bigtai.server.service.base.ReferenceVerdicts
                        .acceptedReferencesOnBranch(store, cursor, ri.getBlocks());
                for (Sha256Hash referenced : acceptedRefs) {
                    if (referenced == null || !seen.add(referenced)) {
                        continue;
                    }
                    Block child;
                    try {
                        child = store.get(referenced);
                    } catch (BlockStoreException e) {
                        throw new TransientCheckException(
                                "stake activation referenced block is unreadable at " + referenced, e);
                    }
                    if (child == null) {
                        // A pruned/partial node must not silently skip an
                        // accepted STAKE/EXIT transition and compute a different
                        // churn activation than a node with the body.
                        throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                                "stake activation referenced block is missing at " + referenced);
                    }
                    if (child.getBlockType() == BlockType.BLOCKTYPE_STAKE) {
                        StakeRecord record = StakeService.stakeRecordFromBlock(child, store, params);
                        if (record != null && record.getPubkey() != null) {
                            transitions.add(new AncestryChurnReplay.Transition(referenced,
                                    record.getPubkey(), position, applyEpoch, true,
                                    record.getActivatedEpoch()));
                        }
                    } else if (child.getBlockType() == BlockType.BLOCKTYPE_EXIT) {
                        byte[] pubkey = exitPubkey(child, referenced);
                        if (pubkey != null) {
                            transitions.add(new AncestryChurnReplay.Transition(referenced, pubkey,
                                    position, StakeService.evaluationEpoch(child, store, slots), false,
                                    -1L));
                        }
                    }
                }
            }
            if (position <= floor) {
                break;
            }
            cursor = ri.getPrevRewardHash();
        }
        if (transitions.isEmpty()) {
            return -1L;
        }
        long seedActive = 0L;
        try {
            List<StakeRecord> active = SlotService.seatValidatorsForEpoch(applyEpoch,
                    confirmingBeacon.getHash(), store, slots);
            seedActive = active == null ? 0L : active.size();
        } catch (TransientCheckException e) {
            throw e;
        } catch (net.bigtai.exception.VerificationException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "stake activation active-set read failed at " + confirmingBeacon.getHash(), e);
        }
        Map<Sha256Hash, Long> activations = AncestryChurnReplay.stakeActivations(transitions, seedActive);
        Long activation = activations.get(stakeBlockHash);
        if (activation == null) {
            return -1L;
        }
        // Floor AFTER the churn result: a deposit confirmed at E cannot be
        // active before E + delay, even when its parent is ancient.
        long activationFloor = confirmingEpoch + StakeService.activationDelayEpochs();
        return Math.max(activation, activationFloor);
    }

    /** The beacon's OWN reward chainlength (not its parent's position). */
    private static long beaconOwnChainlength(Block beacon, BlockStoreInterface store)
            throws BlockStoreException {
        if (beacon == null || beacon.getTransactions() == null || beacon.getTransactions().isEmpty()) {
            return -1L;
        }
        try {
            RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
            return ri == null ? -1L : ri.getChainlength();
        } catch (Exception e) {
            throw new TransientCheckException(
                    "confirming beacon position is unreadable for " + beacon.getHashAsString(), e);
        }
    }

    /** Current-generation STAKE deposits confirmed on this ancestry, keyed by pubkey. */
    public Map<String, StakeRecord> stakeDeposits(BlockStoreInterface store, NetworkParameters ignored)
            throws BlockStoreException {
        return derive(store).stakes();
    }

    /** Pubkey -> earliest relevant confirmed SLASHING position (L-1) on this ancestry. */
    public Map<String, Long> slashedPositions(BlockStoreInterface store) throws BlockStoreException {
        return derive(store).slashed();
    }

    /** Pubkey -> earliest relevant confirmed EXIT position (L-1) on this ancestry. */
    public Map<String, Long> exitedPositions(BlockStoreInterface store) throws BlockStoreException {
        return derive(store).exited();
    }

    /** All accepted bond generations (including released retired ones). */
    public List<BranchGeneration> generations(BlockStoreInterface store) throws BlockStoreException {
        return derive(store).generations();
    }

    /**
     * The slashed validator named by a SLASHING container. Proposal equivocation
     * derives its pubkey from the election set (not available here); skipping it
     * (rather than throwing) keeps one such container from disabling the whole
     * branch read. Attestation evidence names the validator directly.
     */
    private static byte[] slashingPubkey(Block block, Sha256Hash hash) {
        try {
            if (block.getTransactions() == null || block.getTransactions().isEmpty()
                    || block.getTransactions().get(0).getData() == null) {
                return null;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> data = net.bigtai.utils.Json.jsonmapper()
                    .readValue(block.getTransactions().get(0).getData(), Map.class);
            if (Boolean.TRUE.equals(data.get("proposal"))) {
                // A proposal slash cannot be resolved without the election set.
                // Do not disable the reader; the durable ledger still marks a
                // local row, and this is a documented fold-only limitation.
                return null;
            }
            net.bigtai.core.AttestationData att = net.bigtai.utils.Json.jsonmapper()
                    .convertValue(data.get("attestation1"), net.bigtai.core.AttestationData.class);
            return att != null ? att.getValidatorPubkey() : null;
        } catch (Exception e) {
            throw new TransientCheckException("slashing evidence is unreadable at " + hash, e);
        }
    }

    private static byte[] exitPubkey(Block block, Sha256Hash hash) {
        try {
            if (block.getTransactions() == null || block.getTransactions().isEmpty()
                    || block.getTransactions().get(0).getData() == null) {
                return null;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> data = net.bigtai.utils.Json.jsonmapper()
                    .readValue(block.getTransactions().get(0).getData(), Map.class);
            String hex = (String) data.get("pubkey");
            return hex != null ? Utils.HEX.decode(hex) : null;
        } catch (Exception e) {
            throw new TransientCheckException("exit payload is unreadable at " + hash, e);
        }
    }
}
