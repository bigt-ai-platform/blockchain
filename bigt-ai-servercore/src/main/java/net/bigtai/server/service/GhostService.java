package net.bigtai.server.service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.server.service.StoreService;

@Service
public class GhostService {

    private static final Logger log = LoggerFactory.getLogger(GhostService.class);

    private final ConcurrentHashMap<Sha256Hash, Long> forkChoiceVotes = new ConcurrentHashMap<>();
    // LMD: each validator's LATEST vote only. A validator voting repeatedly must
    // first retract its previous vote, so weights are the sum of current stake
    // over each validator's latest vote — never an ever-growing accumulator.
    private final ConcurrentHashMap<String, Sha256Hash> latestVoteBeacons = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> latestVoteWeights = new ConcurrentHashMap<>();
    // Validators caught equivocating (double/surround vote). Discarded from fork
    // choice entirely (Ethereum PR #2845), so their weight can't tip the balance
    // between two forks (the "balancing attack, LMD edition").
    private final java.util.Set<String> equivocatingValidators = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /**
     * STK-N11 (2026-12-15 review): only CHAIN-VISIBLE equivocation may remove
     * fork-choice weight. Gossip marks stay in the legacy set for reporting and
     * slashing, but cannot change GHOST on one node.
     */
    private final java.util.Set<String> chainEquivocatingValidators = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /**
     * Bumped whenever an equivocation verdict is added, so the memoized
     * fork-choice weights (keyed by tip + observation version) are recomputed.
     * Without it a validator marked equivocating AFTER a cache fill kept its
     * weight until the tip or the observation version changed.
     */
    private final java.util.concurrent.atomic.AtomicLong equivocationVersion =
            new java.util.concurrent.atomic.AtomicLong();

    // Bounded per-process RETRY HINTS. These are deliberately NOT part of
    // fork choice: two nodes with the same chain but different reconnect
    // histories must select the same tip. A proven consensus-invalid verdict is
    // persisted keyed to exact chain context + wire bytes by
    // BlockStoreService.markConsensusInvalid and consulted from the store.
    // Eviction is ordered (oldest insertion first), never clear-all.
    private final java.util.Map<Sha256Hash, Long> rejectedRetryHints = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<Sha256Hash, Long>(256, 0.75f, false) {
                private static final long serialVersionUID = 1L;

                @Override
                protected boolean removeEldestEntry(java.util.Map.Entry<Sha256Hash, Long> eldest) {
                    return size() > REJECTED_BLOCKS_MAX;
                }
            });
    /** Bound on retry hints; a long-lived node must not accumulate them forever. */
    private static final int REJECTED_BLOCKS_MAX =
            Math.max(1, Integer.getInteger("pos.rejectedBlocksMax", 8192));

    /** Record a local retry hint (never a consensus verdict, never used by fork choice). */
    public void rejectBlock(Sha256Hash hash) {
        if (hash != null) {
            rejectedRetryHints.put(hash, System.currentTimeMillis());
            // A rejected beacon no longer belongs to the stored DAG: its
            // observed votes must not keep feeding fork choice (and the
            // memoized weight map must be invalidated if they ever did).
            boolean removed = observedLatestVotes.values().removeIf(
                    v -> v != null && hash.equals(v.sourceBeacon));
            if (removed) {
                observedVersion.incrementAndGet();
            }
        }
    }

    /** Observability/test hook: true when a local retry hint exists. */
    public boolean isRejected(Sha256Hash hash) {
        return hash != null && rejectedRetryHints.containsKey(hash);
    }

    /** True when the store holds a context-bound proof this exact block is invalid. */
    private static boolean isProvenInvalid(Sha256Hash hash, BlockStoreInterface store) {
        try {
            return net.bigtai.store.BlockStoreService.isConsensusInvalid(hash, store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // A store read failure must not turn into "invalid".
            throw new net.bigtai.server.data.TransientCheckException(
                    "could not read the validity verdict for " + hash, e);
        }
    }

    // Chain-read fork-choice weights are a pure function of the CONFIRMED chain
    // tip, so they are memoized per tip hash: executeGhost runs several times
    // per slot (propose + getTwoTips + attest duty) and each uncached run walks
    // ATTESTATION_LOOKBACK_SLOTS confirmed blocks. The cache key is the tip, so
    // any newly confirmed beacon invalidates it naturally.
    private final Object chainVotesLock = new Object();
    private Sha256Hash chainVotesTip;
    private Map<Sha256Hash, Long> chainVotesCache = java.util.Collections.emptyMap();

    // GOSSIP-OBSERVED fork-choice view: each validator's LATEST embedded
    // attestation seen on ANY ingested beacon (kafka stream or gossip),
    // regardless of which branch that beacon sits on. The confirmed-chain
    // derivation above is self-referential after a split — each camp's chain
    // carries only its own validators' votes, so every node computes "my branch
    // wins" and the mesh never reconciles (a 5-node bootstrap split stayed
    // frozen for dozens of slots for exactly this reason). Merging the observed
    // view lets GHOST see majority weight as soon as the votes ARRIVE rather
    // than after they confirm, collapsing forks within ~one epoch.
    private final ConcurrentHashMap<String, ObservedVote> observedLatestVotes = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong observedMaxSlot =
            new java.util.concurrent.atomic.AtomicLong(-1);
    private final java.util.concurrent.atomic.AtomicLong observedVersion =
            new java.util.concurrent.atomic.AtomicLong(0);
    // Memoization for the union derivation (see effectiveForkChoiceWeights):
    // executeGhost runs several times per slot, and PQ re-verification is
    // expensive; the version counter invalidates on every observation.
    private final Object effLock = new Object();
    private String effCacheKey;
    private Map<Sha256Hash, Long> effCache = java.util.Collections.emptyMap();

    /**
     * A fork-choice vote remembered from a connected beacon. The source
     * beacon hash is kept so every derivation can verify that the vote still
     * comes from a beacon in this node's stored reward DAG; queued, rejected,
     * or pruned beacons must never contribute to GHOST weights.
     */
    private static final class ObservedVote {
        final Sha256Hash sourceBeacon;
        final AttestationData attestation;

        ObservedVote(Sha256Hash sourceBeacon, AttestationData attestation) {
            this.sourceBeacon = sourceBeacon;
            this.attestation = attestation;
        }
    }

    // @Lazy breaks the GhostService <-> StakeService <-> BlockSaveService
    // cycle (stakeService is only touched at runtime, never at startup).
    @Lazy
    @Autowired
    private StakeService stakeService;

    @Autowired
    private NetworkParameters networkParameters;

    /**
     * Optional context-owned handler registry. When present, validation-mode
     * ancestry reads use a base carrying this context's handlers instead of
     * rebuilding one from the process-wide registration table.
     */
    @Autowired(required = false)
    private net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry handlerRegistry;
    private volatile net.bigtai.server.service.base.ServiceBase validationBase;

    @Autowired
    private StoreService storeService;

    // @Lazy breaks the GhostService <-> CasperService cycle (CasperService
    // forwards attestations here).
    @Lazy
    @Autowired
    private net.bigtai.server.service.CasperService casperService;

    /**
     * Static confirmation-gate path (no Spring-managed node state): derive the
     * finalized anchor from the current tip's own ancestry instead of the
     * node-local in-memory checkpoint table. Set only on the throwaway
     * GhostService built by {@link #decideSiblingPreference}.
     */
    private boolean chainDerivedFinalityOnly;

    // @Lazy breaks the GhostService <-> SlotService cycle (SlotService uses
    // GhostService for fork choice; the proposer boost reads the slot/proposer).
    @Lazy
    @Autowired
    private SlotService slotService;

    // Lazy provider (not field injection) — ValidatorDutyService itself
    // depends on GhostService, a direct field would be a boot-ordering cycle.
    @Lazy
    @Autowired
    private org.springframework.beans.factory.ObjectProvider<ValidatorDutyService> validatorDutyServiceProvider;

    @PostConstruct
    public void restoreState() {
        reloadForkChoiceFromStore();
    }

    /**
     * Keeps the in-memory fork-choice vote view in sync with the persisted
     * attestation votes. Attestations arriving via the gossip mesh are processed
     * by the layer0-server process (submitAttestation endpoint); the layer0-mcmc
     * process — the one that runs GHOST fork choice and proposes — has no such
     * endpoint and would otherwise only ever see ITS OWN validator's vote in
     * memory. That blinds each mcmc to every peer's gossip vote. The DB is the shared source of truth
     * (every process writes votes there), so periodically re-deriving the maps
     * from it restores the "fork-choice weight shared via gossiped attestations"
     * invariant across processes.
     */
    @Scheduled(fixedDelayString = "${pos.forkChoiceSyncMs:5000}")
    public void reloadForkChoiceFromStore() {
        try {
            BlockStoreInterface store = storeService.getStore();
            try {
                Map<Sha256Hash, Long> saved = store.getSummedAttestationVotes();
                forkChoiceVotes.clear();
                // NOTE: equivocatingValidators is deliberately NOT cleared
                // here. Marks come from authenticated double-vote evidence
                // (like the slot-sighting registry) and must survive the
                // periodic reload — clearing them every cycle would let an
                // equivocating validator regain fork-choice weight between
                // reloads. Also drop the memoized chain-read weights so they
                // are rebuilt under the current mark set.
                synchronized (chainVotesLock) {
                    chainVotesTip = null;
                }
                if (saved != null) {
                    forkChoiceVotes.putAll(saved);
                }
                latestVoteBeacons.clear();
                latestVoteWeights.clear();
                for (net.bigtai.store.BlockStoreInterface.LatestVote v : store.getLatestAttestationVotes()) {
                    String pk = net.bigtai.core.Utils.HEX.encode(v.pubkey);
                    latestVoteBeacons.put(pk, v.blockHash);
                    latestVoteWeights.put(pk, v.weight);
                }
            } finally {
                store.close();
            }
        } catch (Exception e) {
            log.trace("No prior fork-choice state to reload", e);
        }
    }

    public void processAttestation(AttestationData att, BlockStoreInterface store) throws Exception {
        String pk = net.bigtai.core.Utils.HEX.encode(att.getValidatorPubkey());
        // Equivocating validators are discarded from fork choice entirely.
        if (chainEquivocatingValidators.contains(pk)) {
            return;
        }
        // Only active, bonded validators contribute weight to fork choice.
        // Unknown or slashed validators get ZERO weight, never a default.
        long weight = voteWeight(att, store, new HashMap<>());
        if (weight <= 0) {
            return;
        }
        Sha256Hash newBeacon = att.getBeaconBlockHash();
        if (newBeacon == null) {
            return;
        }
        // LMD: retract the validator's previous latest vote before adding the new
        // one, both in memory and in the persisted store.
        Sha256Hash prevBeacon = latestVoteBeacons.get(pk);
        long prevWeight = latestVoteWeights.getOrDefault(pk, 0L);
        if (prevBeacon != null && !prevBeacon.equals(newBeacon) && prevWeight > 0) {
            Long updated = forkChoiceVotes.computeIfPresent(prevBeacon, (h, w) -> w - prevWeight);
            if (updated == null || updated <= 0) {
                forkChoiceVotes.remove(prevBeacon);
            }
            store.deleteAttestationVote(prevBeacon, att.getValidatorPubkey());
        }
        // A re-vote for the SAME head is the common case (the confirmed head is
        // unchanged between slots): adjust only by the weight delta. Adding the
        // full weight again would inflate the in-memory weight above the single
        // persisted (pubkey, blockhash) row and make fork choice diverge after
        // a restart.
        long delta = prevBeacon != null && prevBeacon.equals(newBeacon) ? weight - prevWeight : weight;
        if (delta != 0) {
            forkChoiceVotes.merge(newBeacon, delta, Long::sum);
            Long total = forkChoiceVotes.get(newBeacon);
            if (total != null && total <= 0) {
                forkChoiceVotes.remove(newBeacon);
            }
        }
        latestVoteBeacons.put(pk, newBeacon);
        latestVoteWeights.put(pk, weight);
        store.saveAttestationVote(newBeacon, att.getValidatorPubkey(), weight, att.getSlot());
    }

    /**
     * Marks a validator as equivocating and retracts its fork-choice weight, so
     * it can no longer tip the balance between two forks (Ethereum PR #2845).
     * Called when a double/surround vote is detected.
     */
    public void markEquivocating(byte[] pubkey) {
        // STK-N11: a gossip verdict is kept for reporting/slashing, but it does
        // NOT retract fork-choice weight on this node.
        equivocatingValidators.add(net.bigtai.core.Utils.HEX.encode(pubkey));
    }

    /**
     * STK-N11 (2026-12-15 review): a CHAIN-VISIBLE equivocation (recorded in a
     * confirmed block) is consensus evidence and may retract GHOST weight.
     */
    public void markChainEquivocating(byte[] pubkey) {
        String pk = net.bigtai.core.Utils.HEX.encode(pubkey);
        equivocatingValidators.add(pk);
        if (chainEquivocatingValidators.add(pk)) {
            equivocationVersion.incrementAndGet();
            // Rebuild the memoized chain-read weights without this validator.
            synchronized (chainVotesLock) {
                chainVotesTip = null;
            }
            Sha256Hash prevBeacon = latestVoteBeacons.remove(pk);
            long prevWeight = latestVoteWeights.getOrDefault(pk, 0L);
            latestVoteWeights.remove(pk);
            if (prevBeacon != null && prevWeight > 0) {
                Long updated = forkChoiceVotes.computeIfPresent(prevBeacon, (h, w) -> w - prevWeight);
                if (updated == null || updated <= 0) {
                    forkChoiceVotes.remove(prevBeacon);
                }
            }
        }
    }

    public Sha256Hash executeGhost(Sha256Hash root, BlockStoreInterface store) throws Exception {
        return executeGhost(root, store, null);
    }

    public Sha256Hash executeGhost(Sha256Hash root, BlockStoreInterface store, Sha256Hash excludeSubtree)
            throws Exception {
        Set<Sha256Hash> excluded = new HashSet<>();
        if (excludeSubtree != null) {
            collectSubtree(excludeSubtree, excluded, store);
        }
        // Never exclude an in-memory rejection history here: fork choice is a
        // function of the confirmed chain and verified block state only.
        // Fork-choice weight: LMD over the votes embedded in the stored reward
        // DAG rooted at the (chain-derived) fork-choice root unioned with the
        // gossip-observed view. Never the node's confirmed tip, local stake
        // rows, or a wall-clock proposer boost: two nodes holding the same
        // blocks must compute the same head at any local confirmation position.
        Map<Sha256Hash, Long> weights = effectiveForkChoiceWeights(root, store);
        // LMD-GHOST walks by ACCUMULATED subtree weight: a validator voting for
        // a deep head implicitly supports every ancestor on its branch, so the
        // weight of a child is the sum of all votes in its subtree. Comparing
        // only direct per-block votes would tie-break arbitrarily at the fork
        // point (votes sit on the tip, not on a1/b1) and could pick the wrong
        // branch. Memoize the accumulation for the duration of this walk.
        Map<Sha256Hash, Long> accumulated = new HashMap<>();
        Set<Sha256Hash> accumulating = new HashSet<>();
        Sha256Hash head = root;
        while (true) {
            List<Sha256Hash> children = getChildren(head, store);
            children.removeAll(excluded);
            // Skip a child only when the store holds an explicit, context-bound
            // proof that this exact block is consensus-invalid. A transient
            // failure or a local retry hint is never evidence of invalidity.
            children.removeIf(child -> isProvenInvalid(child, store));
            if (children.isEmpty()) break;

            Sha256Hash bestChild = null;
            long bestWeight = -1;
            boolean bestTieIndistinguishable = false;

            // Deterministic equal-weight tie-break: the sibling proposed in the
            // EARLIER slot wins. The slot is a consensus-bound chain fact (fixed
            // by proposer election and validated against the slot sequence), so
            // a proposer cannot flip the winner by re-hashing a sibling. The old
            // hash-descending order was deterministic but grindable: one extra
            // nonce/content variant reversed the head. Block time is NOT used:
            // it is a proposer-controlled header field bounded only by the slot
            // window, so an equivocating proposer could produce a same-slot
            // variant with an earlier time and flip the winner. When two
            // equal-weight siblings are indistinguishable (same slot, proposer
            // equivocation) the walk stops at the parent instead of letting a
            // hash or time pick a side. The SAME comparator is used by
            // preferCandidate, so GHOST and the proposer/verifier fork order
            // never disagree.
            for (Sha256Hash child : children) {
                long weight = subtreeWeight(child, weights, accumulated, accumulating, store);
                if (weight > bestWeight) {
                    bestWeight = weight;
                    bestChild = child;
                    bestTieIndistinguishable = false;
                } else if (weight == bestWeight && bestChild != null) {
                    int order = compareProposalOrder(store, bestChild, child);
                    if (order > 0) {
                        bestChild = child;
                        bestTieIndistinguishable = false;
                    } else if (order == 0) {
                        bestTieIndistinguishable = true;
                    }
                }
            }

            if (bestChild == null || bestTieIndistinguishable) break;
            head = bestChild;
        }
        return head;
    }

    /**
     * Accumulated attestation weight of the subtree rooted at {@code hash}:
     * the direct vote weight of {@code hash} plus the accumulated weight of
     * every reward-chain descendant.
     *
     * <p>FCX-1 (2026-12-17 review): the walk is NOT bounded by distance from
     * the root. During a long finality stall the justified checkpoint can sit
     * hundreds of blocks below the tip; a depth bound then stopped counting
     * votes before reaching the voted head, ties fell to hash order and the
     * head landed on a dead branch (proposers then skip every slot). Votes are
     * already filtered by slot age when the weight map is built, so a descendant
     * at any depth may contribute. Removing the depth also makes the memo
     * independent of the path it was reached by, which the old truncated memo
     * was not.</p>
     */
    /**
     * Attestation lookback window in SLOTS for this network: the epoch-based
     * lookback ({@link net.bigtai.server.service.CasperService#ATTESTATION_LOOKBACK_EPOCHS})
     * converted with the network's slots-per-epoch.
     */
    private long attestationLookbackSlots() {
        return net.bigtai.server.service.CasperService.ATTESTATION_LOOKBACK_EPOCHS
                * networkParameters.getSlotsPerEpoch();
    }

    private long subtreeWeight(Sha256Hash hash, Map<Sha256Hash, Long> weights,
            Map<Sha256Hash, Long> memo, Set<Sha256Hash> inProgress, BlockStoreInterface store)
            throws Exception {
        if (hash == null) {
            return 0;
        }
        Long cached = memo.get(hash);
        if (cached != null) {
            return cached;
        }
        // R2 (2026-12-17 review): iterative post-order. The recursive walk
        // overflowed the JVM stack on a long branch; the memo/cycle semantics are
        // unchanged.
        java.util.ArrayDeque<Sha256Hash> stack = new java.util.ArrayDeque<>();
        java.util.ArrayDeque<Boolean> expanded = new java.util.ArrayDeque<>();
        stack.push(hash);
        expanded.push(Boolean.FALSE);
        while (!stack.isEmpty()) {
            Sha256Hash current = stack.pop();
            boolean isExpanded = expanded.pop();
            if (memo.containsKey(current)) {
                continue;
            }
            if (isExpanded) {
                long sum = weights.getOrDefault(current, 0L);
                for (Sha256Hash child : getChildren(current, store)) {
                    sum += memo.getOrDefault(child, 0L);
                }
                memo.put(current, sum);
                inProgress.remove(current);
                continue;
            }
            if (!inProgress.add(current)) {
                continue; // cycle guard: contributes nothing
            }
            stack.push(current);
            expanded.push(Boolean.TRUE);
            for (Sha256Hash child : getChildren(current, store)) {
                if (!memo.containsKey(child)) {
                    stack.push(child);
                    expanded.push(Boolean.FALSE);
                }
            }
        }
        return memo.getOrDefault(hash, 0L);
    }

    /**
     * Fork-convergence lead (in reward-chain blocks): when the deterministic,
     * length-first fork order names the candidate AND the candidate is at least
     * this many blocks longer than the current tip, adopt it even over the
     * current branch's embedded-vote supermajority.
     *
     * <p>Why the override: after a first-wins split, each camp's confirmed
     * chain embeds its OWN camp's attestations, so the latest-vote supermajority
     * is self-referential — a shorter branch can hold 2 of 3 votes purely
     * because the third validator's branch out-ran it. In that state the vote
     * supermajority keeps the SHORTER branch forever and the mesh never
     * converges onto the genuinely progressed chain (observed 2026-09-25 L0:
     * eu1/eu2 confirmed 64694 while eu3 advanced to 65121; eu1/eu2 saw
     * candidate=1 current=2 total=3 and never reorged up). A MATERIAL length
     * lead is the only signal the branches have truly diverged, so it breaks the
     * vote deadlock. {@link #preferCandidate} still enforces the finalized-anchor
     * and monotone-length guards, so pre-finality history is never reordered and
     * the longer branch never reorgs down.
     */
    public static long forkOrderLengthLead() {
        return Long.getLong("pos.forkOrderLengthLead", 128L);
    }

    /**
     * Chain-parameter variant: the lead is consensus input, so every node must
     * read the SAME value. Falls back to the property only when no parameters
     * are available (static helpers in tests).
     */
    public static long forkOrderLengthLead(NetworkParameters params) {
        return params != null ? params.getForkOrderLengthLead() : forkOrderLengthLead();
    }

    /**
     * Deterministic LMD-GHOST head-vote weight derived from the ON-CHAIN
     * embedded attestations: each validator's LATEST embedded head vote (by
     * slot) contributes its effective stake to the voted block. Empty when the
     * confirmed chain carries no embedded attestations. Memoized per
     * confirmed tip (see the cache fields above).
     */
    private Map<Sha256Hash, Long> chainForkChoiceVotes(BlockStoreInterface store) {
        Sha256Hash tipHash;
        try {
            TXReward tip = store.getMaxConfirmedReward();
            tipHash = tip != null ? tip.getBlockHash() : null;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // FC-N7 (2026-12-12 review): a failed tip read is missing chain
            // state, not "there are no confirmed votes".
            throw new net.bigtai.server.data.TransientCheckException(
                    "fork-choice confirmed tip is not readable", e);
        }
        if (tipHash == null) {
            return new HashMap<>();
        }
        synchronized (chainVotesLock) {
            if (tipHash.equals(chainVotesTip)) {
                return chainVotesCache;
            }
        }
        Map<Sha256Hash, Long> fresh = deriveChainForkChoiceVotes(store);
        synchronized (chainVotesLock) {
            chainVotesTip = tipHash;
            chainVotesCache = fresh;
        }
        return fresh;
    }

    /** The uncached chain walk behind {@link #chainForkChoiceVotes}. */
    private Map<Sha256Hash, Long> deriveChainForkChoiceVotes(BlockStoreInterface store) {
        Sha256Hash start;
        try {
            TXReward tip = store.getMaxConfirmedReward();
            start = tip != null ? tip.getBlockHash() : null;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // FC-N7 (2026-12-12 review): a failed tip read is missing chain
            // state, not an empty vote set.
            throw new net.bigtai.server.data.TransientCheckException(
                    "fork-choice confirmed tip is not readable", e);
        }
        if (start == null) {
            return new HashMap<>();
        }
        return deriveChainForkChoiceVotesFrom(start, store);
    }

    /**
     * Fork-choice votes derived from the embedded attestations of the reward
     * chain ENDING at {@code startHash}, walked backwards up to the lookback.
     *
     * <p>Public because bootstrap-fork reconciliation needs the SAME derivation
     * for a COMPETING branch: chain-derived weights read only from this node's
     * own confirmed chain, so after an early first-wins split every node sees
     * "my branch wins" forever — even though the majority branch's 2/3-stake
     * attestation proof is already stored locally. Weighing both branches by
     * their own embedded votes is what lets a minority node adopt the majority.
     */
    public Map<Sha256Hash, Long> deriveChainForkChoiceVotesFrom(Sha256Hash startHash,
            BlockStoreInterface store) {
        return weighLatest(deriveChainLatestHeadFrom(startHash, store), store);
    }

    /**
     * Walk backwards from {@code startHash} along the reward chain (bounded by
     * the attestation lookback) collecting each validator's HIGHEST-slot
     * embedded attestation. The raw LMD map behind
     * {@link #deriveChainForkChoiceVotesFrom}.
     */
    private Map<String, AttestationData> deriveChainLatestHeadFrom(Sha256Hash startHash,
            BlockStoreInterface store) {
        Map<String, AttestationData> latestHead = new HashMap<>();
        Sha256Hash cursor = startHash;
        Set<Sha256Hash> visited = new HashSet<>();
        int count = 0;
        while (cursor != null && visited.add(cursor)
                && count < attestationLookbackSlots()) {
            count++;
            Block b;
            try {
                b = store.get(cursor);
            } catch (net.bigtai.server.data.TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "fork-choice chain walk is not readable at " + cursor, e);
            }
            if (b == null) {
                // FC-N7 (2026-12-12 review): an intermediate block this node has
                // not stored is missing chain state, not the end of the reward
                // chain. Returning the votes collected so far under-counts the
                // branch and can choose a different head than a peer that has
                // the block. Defer instead, and never cache a partial map.
                throw new net.bigtai.server.data.TransientCheckException(
                        "fork-choice chain walk block is unavailable at " + cursor);
            }
            if (b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                break;
            }
            try {
                for (AttestationData att : embeddedAttestationsOf(b)) {
                    String pk = Utils.HEX.encode(att.getValidatorPubkey());
                    AttestationData existing = latestHead.get(pk);
                    if (existing == null || att.getSlot() > existing.getSlot()) {
                        latestHead.put(pk, att);
                    }
                }
                RewardInfo ri = new RewardInfo().parseChecked(b.getTransactions().get(0).getData());
                if (ri == null) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "fork-choice chain walk header is unreadable at " + cursor);
                }
                cursor = ri.getPrevRewardHash();
            } catch (net.bigtai.server.data.TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                // A walk that stops part-way is not a fair sample of the branch's
                // votes. Returning it (and caching it in effectiveForkChoiceWeights)
                // would make the fork choice depend on which read failed.
                throw new net.bigtai.server.data.TransientCheckException(
                        "fork-choice chain walk is not readable at " + cursor, e);
            }
        }
        return latestHead;
    }

    /** Stake-weigh a per-validator latest-vote map into per-beacon weights. */
    private Map<Sha256Hash, Long> weighLatest(Map<String, AttestationData> latest,
            BlockStoreInterface store) {
        Map<Sha256Hash, Long> weights = new HashMap<>();
        for (AttestationData att : latest.values()) {
            if (att.getBeaconBlockHash() == null) {
                continue;
            }
            if (chainEquivocatingValidators.contains(net.bigtai.core.Utils.HEX.encode(att.getValidatorPubkey()))) {
                continue; // discard equivocating validators (PR #2845)
            }
            long w = voteWeight(att, store, new HashMap<>());
            if (w <= 0) {
                continue;
            }
            weights.merge(att.getBeaconBlockHash(), w, Long::sum);
        }
        return weights;
    }

    /**
     * Effective stake of the attesting validator as a fact of the vote's target
     * branch (the block the attestation names), derived from that branch's own
     * ancestry, never this node's local stake row. A vote whose target block is
     * not stored locally has no branch-derived active set and therefore zero
     * weight: a node-local stake table must never authorize fork-choice weight.
     */
    private long voteWeight(AttestationData att, BlockStoreInterface store,
            Map<Sha256Hash, BranchStake> branchCache) {
        if (att == null || att.getValidatorPubkey() == null || att.getBeaconBlockHash() == null) {
            return 0L;
        }
        String pk = Utils.HEX.encode(att.getValidatorPubkey());
        Sha256Hash target = att.getBeaconBlockHash();
        try {
            Block targetBlock = store.get(target);
            if (targetBlock != null) {
                BranchStake stake = branchCache.computeIfAbsent(target,
                        h -> branchStake(store, h));
                return stake.weightOf(pk).longValue();
            }
            return 0L;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            if (isTransientReadFailure(e)) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "fork-choice stake read failed", e);
            }
            return 0L;
        }
    }

    /**
     * FC-N1: true when a caught failure is a store/key read failure rather than
     * a malformed value. Walks the cause chain so a wrapped
     * {@link net.bigtai.exception.BlockStoreException} or
     * {@link net.bigtai.core.PubkeyLookupException} is retryable.
     */
    private static boolean isTransientReadFailure(Throwable t) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (c instanceof net.bigtai.server.data.TransientCheckException
                    || c instanceof net.bigtai.exception.BlockStoreException
                    || c instanceof net.bigtai.core.PubkeyLookupException) {
                return true;
            }
            if (c.getCause() == c) {
                break;
            }
        }
        return false;
    }

    /**
     * Fork-choice weights for GHOST: LMD over the UNION of (a) attestations
     * embedded in the stored reward DAG below {@code root} and (b) the
     * gossip-observed view from every ingested beacon ({@link #observeBeacon}).
     * Per validator only the HIGHEST-slot vote counts across both sources, so
     * a validator present in both contributes exactly once — no double
     * counting. The root is the chain-derived fork-choice anchor (justified
     * checkpoint / finalized checkpoint / genesis), never this node's local
     * confirmed tip. Memoized per (root, observation version).
     */
    private Map<Sha256Hash, Long> effectiveForkChoiceWeights(Sha256Hash root, BlockStoreInterface store)
            throws Exception {
        // Readability probe only: a failed tip read is missing chain state
        // (FC-N7), never "the chain has no votes". The VALUE is deliberately
        // not used: fork choice must not depend on this node's local
        // confirmation progress.
        try {
            store.getMaxConfirmedReward();
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "fork-choice confirmed tip is not readable", e);
        }
        Sha256Hash effectiveRoot = root != null ? root : getDagRoot(store);
        String key = (effectiveRoot == null ? "null" : effectiveRoot.toString())
                + "#" + observedVersion.get() + "#" + equivocationVersion.get();
        synchronized (effLock) {
            if (key.equals(effCacheKey)) {
                return effCache;
            }
        }
        Map<String, AttestationData> latest = collectDagLatestVotes(effectiveRoot, store);
        observedLatestVotes.forEach((pk, observed) -> {
            if (observed == null || observed.attestation == null
                    || !beaconStoredInDag(store, observed.sourceBeacon)) {
                return;
            }
            AttestationData att = observed.attestation;
            AttestationData cur = latest.get(pk);
            if (cur == null || att.getSlot() > cur.getSlot()) {
                latest.put(pk, att);
            }
        });
        Map<Sha256Hash, Long> fresh = weighLatest(latest, store);
        synchronized (effLock) {
            effCacheKey = key;
            effCache = fresh;
        }
        return fresh;
    }

    /**
     * Latest embedded attestation per validator across the stored reward DAG
     * below {@code root}. Reads only block bytes and reward-chain rows, so
     * nodes holding the same blocks derive the same votes regardless of local
     * confirmation position.
     */
    private Map<String, AttestationData> collectDagLatestVotes(Sha256Hash root, BlockStoreInterface store) {
        Map<String, AttestationData> latest = new HashMap<>();
        if (root == null || store == null) {
            return latest;
        }
        java.util.ArrayDeque<Sha256Hash> stack = new java.util.ArrayDeque<>();
        Set<Sha256Hash> visited = new HashSet<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            Sha256Hash hash = stack.pop();
            if (hash == null || !visited.add(hash)) {
                continue;
            }
            Block block;
            try {
                block = store.get(hash);
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "fork-choice DAG block is not readable at " + hash, e);
            }
            if (block != null) {
                for (AttestationData att : embeddedAttestationsOf(block)) {
                    if (att == null || att.getValidatorPubkey() == null) {
                        continue;
                    }
                    String pk = Utils.HEX.encode(att.getValidatorPubkey());
                    AttestationData existing = latest.get(pk);
                    if (existing == null || att.getSlot() > existing.getSlot()) {
                        latest.put(pk, att);
                    }
                }
            }
            List<Sha256Hash> children;
            try {
                children = getChildren(hash, store);
            } catch (net.bigtai.server.data.TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "fork-choice DAG children are not readable at " + hash, e);
            }
            for (Sha256Hash child : children) {
                if (child != null) {
                    stack.push(child);
                }
            }
        }
        return latest;
    }

    /**
     * True only when {@code hash} is a beacon this node holds in its STORED
     * reward DAG: block bytes present, a non-negative reward-chain row, and no
     * proven-invalid evaluation. Queued (bytes not connected) and rejected
     * (solid &lt; 0) beacons fail this check and cannot contribute votes.
     */
    private boolean beaconStoredInDag(BlockStoreInterface store, Sha256Hash hash) {
        if (store == null || hash == null) {
            return false;
        }
        try {
            Block block = store.get(hash);
            if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                return false;
            }
            if (store.getRewardChainLength(hash) < 0) {
                return false;
            }
            net.bigtai.core.BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(hash);
            return evaluation == null || evaluation.getSolid() >= 0;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            if (isTransientReadFailure(e)) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "fork-choice source beacon read failed at " + hash, e);
            }
            return false;
        }
    }

    /**
     * Record the embedded attestations of a CONNECTED beacon into the
     * gossip-observed LMD view. Called from BlockStoreService after a beacon
     * is committed into the stored reward DAG (all ingest paths converge
     * there), and gated again on that stored-DAG membership here: queued or
     * rejected beacons must not change fork choice. Only signature-valid
     * attestations are recorded, one vote per validator by slot.
     */
    public void observeBeacon(Block b) {
        if (b == null || b.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
            return;
        }
        long beaconSlot = -1L;
        try {
            net.bigtai.core.SlotData sd = net.bigtai.core.SlotDataCodec.of(b);
            if (sd != null) {
                beaconSlot = sd.getSlot();
            }
        } catch (Exception ignore) {
            beaconSlot = -1L;
        }
        List<AttestationData> raw = CasperService.rawEmbeddedAttestationsOf(b);
        // H-d: bound the proposer-supplied list BEFORE any signature work.
        if (raw.isEmpty() || raw.size() > CasperService.MAX_ATTESTATIONS_PER_BEACON) {
            return;
        }
        long slotBound = SlotService.slotUpperBound();
        java.util.Set<Sha256Hash> seenMessages = new java.util.HashSet<>();
        boolean changed = false;
        BlockStoreInterface store = null;
        try {
            store = storeService.getStore();
            // Only a beacon already in this node's STORED reward DAG may feed
            // fork choice. Ingest queues bytes before connect; observing them
            // here made GHOST depend on node-local arrival/queue history.
            if (!beaconStoredInDag(store, b.getHash())) {
                return;
            }
            for (AttestationData att : raw) {
                // Cheap checks first: identity, slot, freshness, stake and
                // de-duplication before the expensive PQ verification.
                if (att == null || att.getValidatorPubkey() == null || att.getBeaconBlockHash() == null
                        || att.getMessageHash() == null || att.getSlot() < 0) {
                    continue;
                }
                if (beaconSlot >= 0 && att.getSlot() > beaconSlot) {
                    continue;
                }
                if (att.getSlot() > slotBound || att.getTargetEpoch() < 0) {
                    continue;
                }
                if (!seenMessages.add(att.getMessageHash())) {
                    continue;
                }
                String pk = net.bigtai.core.Utils.HEX.encode(att.getValidatorPubkey());
                if (chainEquivocatingValidators.contains(pk)) {
                    continue;
                }
                if (voteWeight(att, store, new HashMap<>()) <= 0) {
                    continue;
                }
                ObservedVote cur = observedLatestVotes.get(pk);
                if (cur != null && cur.attestation != null
                        && att.getSlot() <= cur.attestation.getSlot()) {
                    continue; // older/duplicate: no signature work needed
                }
                // Finally the signature. Only a checked vote may move the
                // observed slot / fork-choice view.
                if (CasperService.signatureValid(List.of(att)).isEmpty()) {
                    continue;
                }
                observedMaxSlot.accumulateAndGet(att.getSlot(), Math::max);
                observedLatestVotes.put(pk, new ObservedVote(b.getHash(), att));
                changed = true;
            }
        } catch (Exception e) {
            log.debug("observeBeacon failed: {}", e.getMessage());
            return;
        } finally {
            if (store != null) {
                try {
                    store.close();
                } catch (Exception ignore) {
                    // best effort
                }
            }
        }
        // Evict entries that fell out of the lookback window so memory stays
        // bounded and ancient votes cannot resurrect an abandoned branch.
        long cutoff = observedMaxSlot.get() - attestationLookbackSlots();
        if (cutoff > 0) {
            observedLatestVotes.values().removeIf(v -> v == null || v.attestation == null
                    || v.attestation.getSlot() < cutoff);
        }
        if (changed) {
            observedVersion.incrementAndGet();
        }
    }

	/**
	 * TRUE LMD reconciliation decision: should the branch ending at
	 * {@code candidateTip} replace the branch ending at {@code currentTip}?
	 *
	 * <p>Per validator, its HIGHEST-slot embedded attestation across both
	 * branches is taken (latest vote wins, Ethereum LMD rule; a validator that
	 * switched sides leaves copies in BOTH histories, so counting branch-
	 * locally would let two branches each claim 2 of 3 voters). The vote then
	 * counts for the branch its TARGET CHECKPOINT commits to — the epoch
	 * boundary relative to the reward-chain split ({@link #voteBranchSide}) —
	 * NOT for the branch carrying the freshest COPY and NOT for the volatile
	 * voted head, whose per-node "latest" selection produced mirrored local
	 * supermajorities during the 2026-10-03 ORDER within-epoch sibling fork
	 * (both sides logging {@code candidate=0 current=4}, neither adopting,
	 * convergence only via restart). A proposer embeds whatever gossip it
	 * hears, so copy-slot attribution let a branch claim every validator by
	 * embedding their attestations about the OTHER branch: a fake
	 * supermajority that flip-flopped as embeds starved and re-extended
	 * (2026-10-02 ORDER: {@code candidate=0 current=4} and
	 * {@code candidate=4 current=0} on the same node minutes apart, confirmed
	 * tips oscillating across siblings, finality frozen at epoch 2527 with
	 * checkpoint attempts at 32–64M of 106.7M).
	 * A vote targeting shared history, a third branch, or an unknown block
	 * supports neither side and counts for neither; when the fork point itself
	 * is not computable (equal/ancestor tips, missing rows, walk bound) the
	 * historical copy-slot comparison is kept as fallback.
	 *
	 * <p>Supermajority of latest votes decides when one side holds it. When
	 * NEITHER side does — e.g. both branches embed the same gossip votes and
	 * the tallies TIE — the old rule {@code candTally > curTally &&
	 * supermajority} adopted NOTHING and the mesh stayed forked forever (prod
	 * three-way split, each node confirming a different sibling at
	 * chainlength 63965). The tie is broken by a deterministic fork-sibling
	 * order every node computes identically (see {@link #preferCandidate}), so
	 * all sides converge on the SAME branch; supermajority above still
	 * overrides it.
	 *
	 * @return true when the candidate holds strictly more latest-votes than
	 *         the current branch AND a strict majority of {@code totalValidators},
	 *         or neither side has a supermajority and the candidate wins the
	 *         deterministic fork order.
	 */
    public enum AdoptDecision {
        /** Replace the current branch with the candidate. */
        ADOPT,
        /** Definitively keep the current branch. */
        KEEP,
        /** The evidence is incomplete or unreadable: adopt nothing. */
        UNKNOWN
    }

    public boolean shouldAdoptBranch(BlockStoreInterface store, Sha256Hash currentTip,
            Sha256Hash candidateTip, long totalValidators) {
        return decideAdoptBranch(store, currentTip, candidateTip, totalValidators)
                == AdoptDecision.ADOPT;
    }

    /**
     * Pure chain-derived sibling preference used by the confirmation gates and
     * regression tests that do not hold a Spring-managed GhostService. The
     * decision is the SAME one {@link #decideAdoptBranch} makes: head votes
     * decide first (including an intra-epoch split whose target checkpoint is
     * shared history), then the deterministic length/slot/stake order, never a
     * hash when a head vote exists.
     */
    public static AdoptDecision decideSiblingPreference(BlockStoreInterface store,
            Sha256Hash currentTip, Sha256Hash candidateTip, long totalValidators,
            NetworkParameters params, CasperService casper) {
        return decideSiblingPreference(store, currentTip, candidateTip, totalValidators, params);
    }

    /**
     * Chain-derived sibling comparison: finality comes only from the current
     * tip's own ancestry. No in-memory checkpoint table is consulted (the
     * legacy overload's CasperService argument is ignored for that reason).
     */
    public static AdoptDecision decideSiblingPreference(BlockStoreInterface store,
            Sha256Hash currentTip, Sha256Hash candidateTip, long totalValidators,
            NetworkParameters params) {
        GhostService ghost = new GhostService();
        ghost.networkParameters = params;
        ghost.chainDerivedFinalityOnly = true;
        return ghost.decideAdoptBranch(store, currentTip, candidateTip, totalValidators);
    }

    /**
     * FC-N1 (2026-12-11 review): the fork-choice decision with an explicit
     * "unknown" value. The boolean {@link #shouldAdoptBranch} callers are
     * FORWARD decisions, where {@code unknown} must mean "do not adopt" and
     * collapsing it to {@code false} is safe. The REVERSE decision (should the
     * current tip replace the candidate?) is the mirror image: only a
     * definitive {@link AdoptDecision#KEEP} proves the candidate wins, so an
     * unknown must never be read as {@code !reverse == adopt}.
     */
    public AdoptDecision decideAdoptBranch(BlockStoreInterface store, Sha256Hash currentTip,
            Sha256Hash candidateTip, long totalValidators) {
        // K9 (2026-12-01 review): fork choice and finality must not disagree.
        // A branch that does not descend from the finalized checkpoint can never
        // be adopted, however many validators/stake its embedded votes name.
        // Finality is one-way and the connect path enforces the same descent
        // guard; doing it here means a hybrid vote win cannot bypass it.
        if (!descendsFromFinalizedAnchor(store, currentTip, candidateTip)) {
            log.info("branch reconciliation check: candidate={} does not descend from the "
                    + "finalized checkpoint → adopt=false", candidateTip);
            return AdoptDecision.KEEP;
        }
        boolean[] currentWalkComplete = new boolean[1];
        boolean[] candidateWalkComplete = new boolean[1];
        Map<String, AttestationData> cur = latestEmbeddedVotes(currentTip, store, currentWalkComplete);
        Map<String, AttestationData> cand = latestEmbeddedVotes(candidateTip, store, candidateWalkComplete);
        // K9: effective stake per branch, read from each branch's own ancestry
        // (H12 reader), never from a node-local stake total or gossip weight.
        BranchStake candBranch = branchStake(store, candidateTip);
        BranchStake curBranch = branchStake(store, currentTip);
        BigInteger candStake = BigInteger.ZERO;
        BigInteger curStake = BigInteger.ZERO;
        ForkPoint fp = forkPointOf(store, currentTip, candidateTip);
        int candTally = 0;
        int curTally = 0;
        java.util.Set<String> all = new java.util.HashSet<>(cur.keySet());
        all.addAll(cand.keySet());
        // H-e (2026-12-06 review): equivocation is a property of the TWO
        // branches being compared, not of a durable marker this node happened
        // to write on an older branch. A validator that carries the same target
        // epoch with a different target checkpoint on the two branches is
        // excluded; after a reorg the answer is identical to a node that never
        // saw the abandoned branch because no marker is consulted.
        java.util.Set<String> chainEquivocators = new java.util.HashSet<>();
        for (String pk : all) {
            AttestationData c = cand.get(pk);
            AttestationData u = cur.get(pk);
            if (c != null && u != null && c.getTargetEpoch() == u.getTargetEpoch()
                    && c.getTargetCheckpoint() != null && u.getTargetCheckpoint() != null
                    && !c.getTargetCheckpoint().equals(u.getTargetCheckpoint())) {
                chainEquivocators.add(pk);
            }
        }
        for (String pk : all) {
            // H3 (2026-12-03 review): do NOT exclude this node's own vote.
            // Two nodes with the same chain but different validator keys each
            // dropped a different vote, so each could adopt the other's tip —
            // an avoidable split. The vote set is chain-derived; it must be
            // evaluated identically on every node.
            if (chainEquivocators.contains(pk)) {
                continue;
            }
            AttestationData c = cand.get(pk);
            AttestationData u = cur.get(pk);
            long cs = c != null ? c.getSlot() : Long.MIN_VALUE;
            long us = u != null ? u.getSlot() : Long.MIN_VALUE;
            // The validator's latest copy — the MAXIMUM slot is independent of
            // argument order, so both directions of the comparison pick the
            // same attestation (antisymmetry of the two-pass reconcile).
            AttestationData latest;
            if (cs > us) {
                latest = c;
            } else if (us > cs) {
                latest = u;
            } else if (c != null && u != null) {
                // Equal slots: the same vote embedded on both branches (the
                // common gossip case) → either copy, direction decides. Two
                // DIFFERENT votes at the same slot are equivocation-flavoured
                // and support neither branch deterministically — count for
                // neither rather than let copy position break symmetry.
                Sha256Hash ch = c.getBeaconBlockHash();
                latest = (ch != null && ch.equals(u.getBeaconBlockHash())) ? c : null;
            } else {
                latest = c != null ? c : u;
            }
            if (latest == null || latest.getBeaconBlockHash() == null) {
                continue;
            }
            int side;
            if (fp != null) {
                // The vote's branch is the branch its TARGET CHECKPOINT commits
                // to. The target is an epoch-boundary block — stable for the
                // whole epoch — whereas the voted head flips with gossip, so
                // head attribution produced MIRRORED local supermajorities:
                // during the 2026-10-03 ORDER within-epoch sibling fork both
                // sides logged `candidate=0 current=4` (each node's own view of
                // "latest head" crowned itself), neither adopted, and the mesh
                // stayed split until a restart. A target at/below the split is
                // shared history and commits to neither branch; the tallies then
                // tie and the deterministic length-first order converges both
                // sides onto the same branch.
                Sha256Hash voted = latest.getTargetCheckpoint() != null
                        ? latest.getTargetCheckpoint()
                        : latest.getBeaconBlockHash();
                side = voteBranchSide(voted, fp, store);
                // 2026-12-23 review item 16: inside an epoch the epoch
                // boundary target can be at or below an intra-epoch split, so
                // target attribution returns 0 for BOTH sides and equal-length
                // siblings fall through to the grindable hash tie-break. When
                // the target does not commit to either side, attribute the
                // vote to the branch containing the head it actually names.
                // Proposer/verifier/fork-choice all use this same direction
                // rule; the hash is never the arbiter while a head vote exists.
                if (side == 0 && latest.getBeaconBlockHash() != null) {
                    side = voteBranchSide(latest.getBeaconBlockHash(), fp, store);
                }
            } else {
                // No computable split (equal/ancestor tips, missing rows, or
                // the walk hit its bound): keep the historical copy-slot
                // attribution for this pass.
                side = cs > us ? 1 : (us > cs ? -1 : 0);
            }
            if (side > 0) {
                BigInteger weight = candBranch.weightOf(pk);
                // R2 (2026-12-04 review): a vote from a zero-weight key must not
                // count toward either the stake sum or the validator tally.
                if (weight != null && weight.signum() > 0) {
                    candTally++;
                    candStake = candStake.add(weight);
                }
            } else if (side < 0) {
                BigInteger weight = curBranch.weightOf(pk);
                if (weight != null && weight.signum() > 0) {
                    curTally++;
                    curStake = curStake.add(weight);
                }
            }
            // side == 0: the vote names shared history, a third branch, or an
            // unknown block — it supports neither side, so the tie (if any)
            // falls to the deterministic fork order below.
        }
        boolean forkOrder;
        // Always consult the deterministic, length-first fork order. It is NOT
        // gated behind "no supermajority": direction attribution (above) removed
        // the copy-freshness self-reference, but the tallies can still tie at
        // zero when votes name shared history or embeds are partial — and a
        // TIE must not pin the node onto a SHORTER branch forever (2026-09-25
        // L0: eu1/eu2 at 64694, eu3 at 65121). A MATERIAL length lead breaks
        // that deadlock — see forkOrderLengthLead.
        Boolean preferred = preferCandidate(store, currentTip, candidateTip, fp, candStake, curStake);
        forkOrder = preferred != null && preferred;
        long curLen = -1L;
        long candLen = -1L;
        try {
            curLen = store.getRewardChainLength(currentTip);
            candLen = store.getRewardChainLength(candidateTip);
        } catch (Exception e) {
            // H1 (2026-12-09 review): a length-read failure is missing data, not
            // "no length". Swallowing it disabled the material-lead guards and
            // could pin the node on a shorter branch.
            throw new net.bigtai.server.data.TransientCheckException(
                    "fork-choice length read failed", e);
        }
        boolean candValidatorMajority = candTally > curTally && candTally * 2L > totalValidators;
        boolean curValidatorMajority = curTally > candTally && curTally * 2L > totalValidators;
        boolean candStakeMajority = stakeMajority(candStake, candBranch.total);
        boolean curStakeMajority = stakeMajority(curStake, curBranch.total);
        boolean materialLead = preferred != null && preferred && curLen >= 0 && candLen >= 0
                && (candLen - curLen) >= forkOrderLengthLead(networkParameters);
        // 2026-12-02: the length lead is a DEADLOCK breaker, not a way around
        // the validator-and-stake majority rule it used to bypass. It may only
        // decide a pass in which NEITHER branch holds a majority of its own; a
        // candidate that holds even a one-dimensional majority must still pass
        // the hybrid gate below, where every non-consensus case is resolved by
        // the deterministic branch order (not by "the current majority keeps").
        if (materialLead && currentWalkComplete[0] && candidateWalkComplete[0]
                && !curValidatorMajority && !curStakeMajority
                && !candValidatorMajority && !candStakeMajority) {
            log.info("branch reconciliation check: candidate={} current={} total={} forkOrder={} → adopt=true (material length lead {} → {}, neither branch has a majority)",
                    candTally, curTally, totalValidators, preferred, curLen, candLen);
            return AdoptDecision.ADOPT;
        }
        // MATERIAL SHORTFALL — the symmetric side of materialLead above. A
        // candidate at least forkOrderLengthLead blocks behind the confirmed
        // tip must not win on votes alone: rolling the confirmed chain backward
        // is always a net loss (observed 2026-09-26 L0 eu1: candidate=3
        // current=0 adopted cl=64699 over its confirmed 65139 tip → 742-block
        // rollback, which the forward material-lead rule then had to undo with
        // a 1187-block reorg). Direction attribution removed the copy-freshness
        // distortion that used to inflate the tallies here, but partial walks
        // and the fp==null slot fallback can still favour a stale shorter
        // candidate — the guard stays. Shortfalls BELOW the lead stay
        // admissible — that is the "node forked ahead on its own" escape hatch.
        if (curLen >= 0 && candLen >= 0 && (curLen - candLen) >= forkOrderLengthLead(networkParameters)) {
            log.info("branch reconciliation check: candidate={} current={} total={} forkOrder={} → adopt=false (material length shortfall {} → {})",
                    candTally, curTally, totalValidators, preferred, curLen, candLen);
            return AdoptDecision.KEEP;
        }
        if (!currentWalkComplete[0] || !candidateWalkComplete[0]) {
            // The current tip's ancestry walk stopped early (a missing ancestor
            // while syncing). Its tally is then an UNDER-count — observed as a
            // bare zero right after a restart — and a zero tally makes ANY
            // candidate look like a stake-supermajority winner, so the node
            // would roll its confirmed chain onto a branch it cannot weigh.
            // Defer to the next pass, when the walk reaches genesis or the
            // finalized anchor and the comparison is meaningful again.
            log.info("branch reconciliation check: candidate={} current={} → adopt=unknown (ancestry incomplete current={} candidate={})",
                    candTally, curTally, currentWalkComplete[0], candidateWalkComplete[0]);
            return AdoptDecision.UNKNOWN;
        }
        // K9 (2026-12-01 review) — HYBRID GATE. A branch is adopted only when
        // BOTH a strict majority of validators AND a strict majority of the
        // effective stake on that branch support it. Finality weighs stake; the
        // old fork choice weighed validator COUNT only, so a validator-heavy /
        // stake-light coalition could steer the observed tip (and the reward
        // ancestry) while being unable to finalize anything.
        //
        // Stake is the H12 chain-derived branch weight: the active set as of
        // the branch tip's own chain epoch, never a node-local total and never
        // a gossip-derived weight.
        // N23 (2026-12-14 review): when neither branch holds a majority AND the
        // deterministic branch order is unavailable, the decision would fall to
        // "KEEP" only by default. That is missing data, not a verdict: defer so
        // the reconcile and connect paths agree.
        if (preferred == null && !candValidatorMajority && !curValidatorMajority
                && !candStakeMajority && !curStakeMajority) {
            log.info("branch reconciliation check: candidate={} current={} total={} "
                    + "→ adopt=unknown (no deterministic branch order)",
                    candTally, curTally, totalValidators);
            return AdoptDecision.UNKNOWN;
        }
        boolean wins = decideAdoptHybrid(candValidatorMajority, curValidatorMajority,
                candStakeMajority, curStakeMajority, forkOrder);
        log.info("branch reconciliation check: candidate={} current={} total={} "
                        + "candStake={}/{} curStake={}/{} forkOrder={} → adopt={}",
                candTally, curTally, totalValidators, candStake, candBranch.total,
                curStake, curBranch.total, forkOrder, wins);
        return wins ? AdoptDecision.ADOPT : AdoptDecision.KEEP;
    }

    /** True when {@code votes} is a strict majority of {@code total} stake. */
    static boolean stakeMajority(BigInteger votes, BigInteger total) {
        if (votes == null || total == null || total.signum() <= 0) {
            return false;
        }
        return votes.multiply(BigInteger.TWO).compareTo(total) > 0;
    }

    /**
     * K9: the effective stake of each validator as of {@code tip}'s branch,
     * read from that branch's own ancestry (the H12 reader). The total is the
     * branch's active stake, so a local-only stake-table mutation cannot move
     * either side of the hybrid gate.
     */
    static final class BranchStake {
        final Map<String, BigInteger> weights;
        final BigInteger total;

        BranchStake(Map<String, BigInteger> weights, BigInteger total) {
            this.weights = weights;
            this.total = total;
        }

        BigInteger weightOf(String pubkeyHex) {
            return weights.getOrDefault(pubkeyHex, BigInteger.ZERO);
        }
    }

    /**
     * K9: chain-derived effective stake for {@code tip}'s branch. Empty when the
     * branch cannot be weighed yet (missing tip block or a store read failure);
     * the caller then cannot establish a stake majority and does not adopt.
     */
    BranchStake branchStake(BlockStoreInterface store, Sha256Hash tip) {
        Map<String, BigInteger> weights = new HashMap<>();
        BigInteger total = BigInteger.ZERO;
        if (store == null || tip == null) {
            return new BranchStake(weights, total);
        }
        try {
            Block tipBlock = store.get(tip);
            if (tipBlock == null) {
                return new BranchStake(weights, total);
            }
            long slotsPerEpoch = networkParameters != null
                    ? networkParameters.getSlotsPerEpoch()
                    : net.bigtai.server.service.SlotService.SLOTS_PER_EPOCH_DEFAULT;
            long epoch = net.bigtai.server.service.SlotService.chainEpochOfAnchor(tipBlock, store,
                    slotsPerEpoch);
            if (epoch < 0) {
                // Unknown anchor epoch: an empty branch weight is correct (the
                // caller cannot establish a majority and does not adopt).
                return new BranchStake(weights, total);
            }
            // Fork-choice weighing is validation-time: derive unconfirmed
            // candidate parents' outcomes instead of depending on local
            // confirmation state.
            BlockStoreInterface readStore = net.bigtai.server.service.base.ReferenceVerdicts
                    .validationView(store, validationBase());
            List<StakeRecord> active = readStore.getActiveStakeDepositsOnAncestry(epoch, tip);
            if (active != null) {
                for (StakeRecord record : active) {
                    if (record == null || record.getPubkey() == null) {
                        continue;
                    }
                    BigInteger weight = net.bigtai.server.service.StakeService.effectiveBalance(record);
                    if (weight.signum() <= 0) {
                        continue;
                    }
                    String pk = Utils.HEX.encode(record.getPubkey());
                    weights.merge(pk, weight, BigInteger::add);
                    total = total.add(weight);
                }
            }
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // H1 (2026-12-09 review): an unreadable branch weight is missing data.
            // Returning an empty weight made "cannot weigh" look like "no stake",
            // which is a fork-choice verdict.
            throw new net.bigtai.server.data.TransientCheckException(
                    "branch stake read failed for " + tip, e);
        }
        return new BranchStake(weights, total);
    }

    /** A validation base carrying this context's handler registry, or null. */
    private net.bigtai.server.service.base.ServiceBase validationBase() {
        if (handlerRegistry == null) {
            return null;
        }
        net.bigtai.server.service.base.ServiceBase base = validationBase;
        if (base == null) {
            synchronized (this) {
                base = validationBase;
                if (base == null) {
                    base = new net.bigtai.server.service.base.ServiceBaseCheck(null, networkParameters,
                            null, null, handlerRegistry);
                    validationBase = base;
                }
            }
        }
        return base;
    }

    /**
     * K9: the candidate must descend from this node's last finalized checkpoint.
     * This mirrors the connect path's FINALITY veto so a hybrid vote win cannot
     * adopt a branch finality would contradict. Unknown markers (null service,
     * absent block) stay permissive: finality enforcement is unchanged there.
     */
    private boolean descendsFromFinalizedAnchor(BlockStoreInterface store, Sha256Hash currentTip,
            Sha256Hash candidateTip) {
        if (chainDerivedFinalityOnly) {
            if (candidateTip == null || currentTip == null || store == null
                    || networkParameters == null) {
                return true;
            }
            try {
                Block current = store.get(currentTip);
                if (current == null) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "fork-choice finality tip is unavailable at " + currentTip);
                }
                net.bigtai.server.service.CasperService.ChainFinalityAnchor anchor =
                        net.bigtai.server.service.CasperService.finalizedAnchorOnAncestry(
                                current, store, networkParameters.getSlotsPerEpoch());
                if (anchor == null || anchor.blockHash() == null) {
                    return true;
                }
                return net.bigtai.server.service.CasperService.descendsFrom(candidateTip,
                        anchor.blockHash(), store);
            } catch (net.bigtai.server.data.TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "chain-derived finalized-anchor descent check failed for "
                                + candidateTip, e);
            }
        }
        net.bigtai.server.service.CasperService casper = casperService;
        if (casper == null || candidateTip == null || store == null) {
            return true;
        }
        try {
            net.bigtai.server.service.CasperService.Checkpoint fin = casper.getLastFinalizedCheckpoint(store);
            if (fin == null || fin.blockHash == null || store.get(fin.blockHash) == null) {
                return true;
            }
            return casper.descendsFrom(candidateTip, fin.blockHash, store);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // H1 (2026-12-09 review): a failed descent read is not "descends".
            // Returning true let a hybrid vote win adopt a branch finality could
            // contradict.
            throw new net.bigtai.server.data.TransientCheckException(
                    "finalized-anchor descent check failed for " + candidateTip, e);
        }
    }

    /**
     * The adoption decision once both branches' latest-vote tallies and the
     * (optional) deterministic fork order are known. Package-visible for unit
     * tests.
     *
     * <p>Rules, in order:
     * <ol>
     * <li>candidate supermajority → adopt;</li>
     * <li>current supermajority → keep;</li>
     * <li>neither → {@code forkOrder} (the deterministic sibling order; both
     * sides of a split compute it identically, so the mesh converges to one
     * branch instead of staying forked).</li>
     * </ol>
     */
    static boolean decideAdopt(int candTally, int curTally, long totalValidators, boolean forkOrder) {
        if (candTally > curTally && candTally * 2L > totalValidators) {
            return true;
        }
        if (curTally > candTally && curTally * 2L > totalValidators) {
            return false;
        }
        return forkOrder;
    }

    /**
     * K9 hybrid-gate decision, including the 2026-12-02 split tie-break.
     *
     * <p>A branch needs BOTH a strict validator majority and a strict branch
     * stake majority to be consensus. A single one-dimensional majority is not
     * enough, and the deterministic fork order must not be used to smuggle one
     * in. That was too strong, however, when the two branches each hold a
     * DIFFERENT one-dimensional majority (validator-majority current vs
     * stake-majority candidate): both directions kept their own tip forever,
     * and the stake-majority branch could not finalize because it lacked the
     * validator count. The split is broken deterministically in favour of the
     * STAKE majority: finality is stake-weighted, the rule is a pure function
     * of the two branch views (so every node computes the same winner), and it
     * never lets a stake-MINORITY branch be adopted.
     *
     * <p>Every remaining case — one branch with a one-dimensional majority and
     * the other with none, both branches with the same one-dimensional
     * majority, or no majority anywhere — is decided by the deterministic
     * branch order when that order is available. It must be, in BOTH
     * directions: "the branch with any majority always keeps" is not
     * antisymmetric, so a longer branch with no majority and a shorter branch
     * with one would each hold their own tip forever. Whenever it is available
     * the order is antisymmetric over the two branches, so both nodes pick the
     * same winner. A one-dimensional majority still never gets two-dimensional
     * consensus: it wins only because the order prefers that branch, exactly
     * like a tie.
     *
     * <p>The order is deliberately UNAVAILABLE — `preferCandidate` returns null
     * and both sides keep their own tip — for a split at or below the last
     * finalized checkpoint, or when the fork point / chainlength cannot be
     * read. Pre-finality history is never reordered by order alone; that is a
     * convergence delay, not the majority-keeps deadlock this method fixes.
     *
     * <p>Package-visible so the full combination table can be tested without a
     * store fixture.
     */
    static boolean decideAdoptHybrid(boolean candValidatorMajority, boolean curValidatorMajority,
            boolean candStakeMajority, boolean curStakeMajority, boolean forkOrder) {
        if (candValidatorMajority && candStakeMajority) {
            return true;
        }
        if (curValidatorMajority && curStakeMajority) {
            return false;
        }
        // SPLIT: each branch holds a different one-dimensional majority.
        // Finality is stake-weighted, so converge on the stake-majority branch.
        if (candStakeMajority && curValidatorMajority) {
            return true;
        }
        if (curStakeMajority && candValidatorMajority) {
            return false;
        }
        // Everything else is a deterministic branch-order decision. See the
        // javadoc: using "keep" for a current one-dimensional majority would
        // leave the mesh permanently split against a longer, unsupported
        // branch.
        return forkOrder;
    }

    /** Max reward-chain steps walked back when locating a fork point. */
    public static final int FORK_POINT_MAX_STEPS = 4096;

    /**
     * The two reward siblings immediately after the common ancestor of two
     * diverging branches, plus the split block itself. Public so cross-package
     * integration tests can assert the order direction directly.
     */
    public static final class ForkPoint {
        final Sha256Hash split;
        final Sha256Hash currentSibling;
        final Sha256Hash candidateSibling;

        ForkPoint(Sha256Hash split, Sha256Hash currentSibling, Sha256Hash candidateSibling) {
            this.split = split;
            this.currentSibling = currentSibling;
            this.candidateSibling = candidateSibling;
        }

        public Sha256Hash getSplit() {
            return split;
        }

        public Sha256Hash getCurrentSibling() {
            return currentSibling;
        }

        public Sha256Hash getCandidateSibling() {
            return candidateSibling;
        }
    }

    /**
     * Locates the reward-chain split point of two tips and the first block each
     * branch adds after it. Returns {@code null} when the tips are equal, one is
     * an ancestor of the other (not divergent siblings), either is not in the
     * reward chain, or the split is beyond {@code maxSteps}. Pure function over
     * two lookup lambdas — public so tests can drive it without a store.
     */
    public static ForkPoint findForkPoint(Sha256Hash currentTip, Sha256Hash candidateTip,
            java.util.function.Function<Sha256Hash, Long> chainLength,
            java.util.function.Function<Sha256Hash, Sha256Hash> prevRewardHash,
            int maxSteps) {
        if (currentTip == null || candidateTip == null || currentTip.equals(candidateTip)) {
            return null;
        }
        Long ca0 = chainLength.apply(currentTip);
        Long cb0 = chainLength.apply(candidateTip);
        if (ca0 == null || cb0 == null || ca0 < 0 || cb0 < 0) {
            return null;
        }
        long ca = ca0;
        long cb = cb0;
        Sha256Hash a = currentTip;
        Sha256Hash b = candidateTip;
        int steps = 0;
        while (ca > cb) {
            a = prevRewardHash.apply(a);
            if (a == null) return null;
            ca--;
            if (++steps > maxSteps) return null;
        }
        while (cb > ca) {
            b = prevRewardHash.apply(b);
            if (b == null) return null;
            cb--;
            if (++steps > maxSteps) return null;
        }
        Sha256Hash siblingCur = null;
        Sha256Hash siblingCand = null;
        while (!a.equals(b)) {
            siblingCur = a;
            siblingCand = b;
            a = prevRewardHash.apply(a);
            b = prevRewardHash.apply(b);
            if (a == null || b == null) return null;
            if (++steps > maxSteps) return null;
        }
        if (siblingCur == null || siblingCand == null) {
            return null; // one tip is an ancestor of the other — not siblings
        }
        return new ForkPoint(a, siblingCur, siblingCand);
    }

    /** Store-backed chainlength lookup for {@link #findForkPoint}: -1 when unknown. */
    private static long chainLengthOf(BlockStoreInterface store, Sha256Hash hash) {
        try {
            return store.getRewardChainLength(hash);
        } catch (Exception e) {
            // R5 (2026-12-05 review): a read failure is not a chainlength.
            throw new net.bigtai.server.data.TransientCheckException(
                    "fork-point chainlength is not readable for " + hash, e);
        }
    }

    /**
     * Store-backed reward-parent lookup for {@link #findForkPoint}: the previous
     * reward-chain block, or {@code null} at genesis / when the block is absent.
     * A read failure propagates instead of becoming "no parent".
     */
    private static Sha256Hash prevRewardOf(BlockStoreInterface store, Sha256Hash hash) {
        try {
            Block b = store.get(hash);
            if (b == null || b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return null;
            }
            RewardInfo ri = new RewardInfo().parseChecked(b.getTransactions().get(0).getData());
            Sha256Hash prev = ri != null ? ri.getPrevRewardHash() : null;
            if (prev == null || Sha256Hash.ZERO_HASH.equals(prev)) {
                return null;
            }
            return prev;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "fork-point reward parent is not readable for " + hash, e);
        }
    }

    /** The reward-chain fork point of two tips over a store (see {@link #findForkPoint}). */
    private static ForkPoint forkPointOf(BlockStoreInterface store, Sha256Hash currentTip,
            Sha256Hash candidateTip) {
        return findForkPoint(currentTip, candidateTip, h -> chainLengthOf(store, h),
                h -> prevRewardOf(store, h), FORK_POINT_MAX_STEPS);
    }

    /**
     * Deterministic, non-grindable order for two equal-length reward siblings.
     *
     * <p>The consensus-bound proposal slot decides (strictly increasing along
     * the reward chain and bound to the elected proposer). Neither the block
     * HASH nor the block TIME is consulted: a proposer can re-hash a sibling by
     * changing transaction order or other content without changing its slot,
     * and can choose any time inside the slot window, so either tie-break let
     * one extra variant force a one-block reorg (2026-12-23 review item 16).
     *
     * @return -1 when {@code first} is preferred (earlier), +1 when
     *         {@code second} is preferred, 0 when they are indistinguishable
     *         (same slot, or metadata unreadable)
     */
    private static int compareProposalOrder(BlockStoreInterface store, Sha256Hash first,
            Sha256Hash second) throws Exception {
        if (first == null || second == null || first.equals(second)) {
            return 0;
        }
        Block a = store.get(first);
        Block b = store.get(second);
        if (a == null || b == null) {
            return 0;
        }
        long sa = beaconSlotOf(a);
        long sb = beaconSlotOf(b);
        if (sa < 0 || sb < 0) {
            return 0;
        }
        if (sa != sb) {
            return sa < sb ? -1 : 1;
        }
        // Same slot: defer. Block time is inside the proposer's control.
        return 0;
    }

    /** Consensus SlotData slot of a block, or -1 when the block carries none. */
    private static long beaconSlotOf(Block block) {
        try {
            net.bigtai.core.SlotData sd = net.bigtai.core.SlotDataCodec.of(block);
            return sd == null ? -1L : sd.getSlot();
        } catch (Exception e) {
            return -1L;
        }
    }

    /**
     * Which side of the split {@code fp} the vote target {@code target} lies
     * on: {@code 1} = descends from the candidate's first sibling,
     * {@code -1} = from the current branch's, {@code 0} = indeterminate (the
     * target IS the split or a shared ancestor, lives on a third branch, is
     * absent from the reward chain, or the walk failed).
     *
     * <p>This is the DIRECTION of a validator's latest vote — the branch the
     * vote actually names — as opposed to which branch's history carries the
     * freshest COPY of it. Attesting to the other camp's head while sitting on
     * this branch is normal gossip (a proposer embeds whatever it hears), so
     * copy-slot attribution counted those votes for the embedding branch and
     * produced fake supermajorities that flip-flopped as embeds starved and
     * re-extended (2026-10-02 ORDER: same node logging
     * `candidate=0 current=4` and `candidate=4 current=0` minutes apart while
     * confirmed tips oscillated across siblings and finality stayed frozen).
     */
    private int voteBranchSide(Sha256Hash target, ForkPoint fp, BlockStoreInterface store) {
        if (target == null || fp == null) {
            return 0;
        }
        if (target.equals(fp.candidateSibling)) {
            return 1;
        }
        if (target.equals(fp.currentSibling)) {
            return -1;
        }
        if (target.equals(fp.split)) {
            return 0;
        }
        long splitLen = chainLengthOf(store, fp.split);
        long targetLen = chainLengthOf(store, target);
        if (splitLen < 0 || targetLen < 0) {
            return 0;
        }
        // At/below the split the target is SHARED history: it supports
        // neither branch. Checked before walking so a stale vote for an old
        // canonical block does not walk all the way to genesis.
        if (targetLen <= splitLen) {
            return 0;
        }
        int bound = (int) Math.min(targetLen - splitLen, FORK_POINT_MAX_STEPS) + 1;
        Sha256Hash cursor = target;
        for (int steps = 0; steps < bound; steps++) {
            cursor = prevRewardOf(store, cursor);
            if (cursor == null) {
                return 0;
            }
            if (cursor.equals(fp.candidateSibling)) {
                return 1;
            }
            if (cursor.equals(fp.currentSibling)) {
                return -1;
            }
            if (cursor.equals(fp.split)) {
                return 0;
            }
        }
        return 0;
    }

    /**
     * Deterministic preference for {@code candidateTip} over {@code currentTip}
     * when no stake supermajority exists: {@code null} when no order applies
     * (equal tips, ancestor relation, walk bound, or no live finality anchor),
     * otherwise TRUE iff the candidate's branch wins the fork order. The order
     * is LENGTH-FIRST — the LONGER branch wins — with the first block each
     * branch adds after the split proposed in the EARLIER slot as the
     * equal-length tie-break (same-slot siblings defer). That is the same
     * direction as {@link #executeGhost}'s equal-weight tie-break, and neither
     * the block hash nor the proposer-controlled block time is consulted, so a
     * proposer cannot force a reorg by re-hashing a sibling or changing its
     * timestamp inside the slot window. Length-first is
     * required for convergence: a shorter candidate is rejected outright (see
     * {@link #shouldAdoptBranch}'s monotone-length rule), so a hash-only order
     * that elected the shorter sibling left the longer side unable to adopt it
     * and the shorter side keeping its own — a permanent fork.
     *
     * <p>Two guards keep the order from doing anything stake-less history
     * rewrites:
     * <ul>
     * <li>the split must lie at or above a SHARED checkpoint — the live
     * justified checkpoint when the split descends from it, else the last
     * finalized checkpoint. A branch-local justified checkpoint (above the
     * split, on the losing side) does not apply: justification is revertible
     * and must not block the deterministic tie-break. A split below finality
     * is never reordered;</li>
     * <li>the candidate must be at least as long as the current tip — the order
     * may pick between parallel branches, but never discards confirmed length
     * (the monotone "shorter branch never reorgs" invariant).</li>
     * </ul>
     */
    private Boolean preferCandidate(BlockStoreInterface store, Sha256Hash currentTip,
            Sha256Hash candidateTip, ForkPoint fp, BigInteger candStake, BigInteger curStake) {
        try {
            if (fp == null) {
                return null;
            }
            net.bigtai.server.service.CasperService casper = casperService;
            if (casper == null) {
                return null;
            }
            long curLen = store.getRewardChainLength(currentTip);
            long candLen = store.getRewardChainLength(candidateTip);
            if (candLen < 0 || curLen < 0) {
                return null;
            }
            // Anchor the order on the highest checkpoint BOTH branches share.
            // Prefer the justified checkpoint while the split descends from it;
            // a branch-local justified checkpoint — above the split, on the
            // losing side — must not veto the order. Justification is
            // revertible, and after a first-wins split each branch's local
            // tally is self-referential, so a 1-1 vote tie has no other way to
            // converge (2026-09-26 L0: three tips within 52 blocks, justified
            // epochs 7994/8086/8129 each on its own branch,
            // `candidate=1 current=1 forkOrder=false → adopt=false` forever
            // even after the material-lead fix unpinned the 440-block case).
            // Fall back to the last FINALIZED checkpoint: shared by both
            // branches whenever the split descends from it, and never unwound
            // by the reorg. A split below finality still returns null —
            // pre-finality history is never reordered by order alone.
            net.bigtai.server.service.CasperService.Checkpoint anchor;
            anchor = casper.getJustifiedCheckpoint(store);
            if (anchor == null || anchor.blockHash == null
                    || !(fp.split.equals(anchor.blockHash)
                            || casper.descendsFrom(fp.split, anchor.blockHash, store))) {
                anchor = casper.getLastFinalizedCheckpoint(store);
            }
            if (anchor == null || anchor.blockHash == null) {
                return null;
            }
            // Both branches must contain the anchor: their common ancestor is
            // the anchor itself or descends from it.
            if (!(fp.split.equals(anchor.blockHash)
                    || casper.descendsFrom(fp.split, anchor.blockHash, store))) {
                return null;
            }
            // Deterministic, LENGTH-AWARE fork order: prefer the LONGER branch,
            // with the earlier-slot first-divergent sibling as the equal-length
            // tie-break. The candidate must otherwise be rejected when shorter
            // (the caller also enforces "never discard confirmed length"), so a
            // hash-only order that elected the SHORTER sibling deadlocked: the
            // longer side would not reorg down to it and the shorter side kept
            // its own hash winner — a permanent fork (2026-09 L0 tips, eu2
            // `candidate=0 current=2 forkOrder=false → adopt=false` forever).
            // Length-first makes the order winner always adoptable by the other
            // side, so the mesh converges; supermajority still overrides it.
            if (candLen != curLen) {
                return candLen > curLen;
            }
            // L10: an equal-length tie is broken by GHOST WEIGHT before the
            // hash. A hash-only tie-break is deterministic but grindable: an
            // equivocating proposer can produce siblings until the hash order
            // names its branch. Voter count is the same weight the GHOST walk
            // sums, so the two never disagree.
            //
            // L10: tie-break on the SAME quantity executeGhost walks by —
            // accumulated attestation STAKE weight of each first-divergent
            // sibling — so fork choice and this order cannot name different
            // winners on an equal-length fork. Deliberately the UNBOOSTED map:
            // the proposer boost is derived from this node's current slot, and a
            // wall-clock input here is what L10 exists to remove. Weight comes
            // from votes, not from block hashes, so an equivocating proposer
            // cannot grind the tie-break.
            // M1 (2026-12-03 review): break the equal-length tie on the UNION
            // of the two branches' embedded votes, weighted by each branch's
            // own chain-derived effective stake — never on this node's local
            // tip votes, gossip view or stake table. Those node-local inputs
            // let two nodes order the same fork differently.
            if (candStake != null && curStake != null && candStake.compareTo(curStake) != 0) {
                return candStake.compareTo(curStake) > 0;
            }
            // Equal length and equal vote/stake weight: order by the
            // consensus-bound proposal slot (earlier wins) — never the
            // grindable sibling hash or proposer-controlled block time.
            // Same-slot siblings defer (null) instead of letting a re-hash or
            // timestamp change force a reorg.
            int siblingOrder = compareProposalOrder(store, fp.currentSibling, fp.candidateSibling);
            if (siblingOrder == 0) {
                return null;
            }
            return siblingOrder > 0;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            // R5: an unreadable fork-point/length is a retry, not a tie.
            throw e;
        } catch (Exception e) {
            if (e instanceof net.bigtai.exception.BlockStoreException
                    || e.getCause() instanceof net.bigtai.exception.BlockStoreException) {
                // FC-N16 (2026-12-13 review): the reconcile and connect paths
                // must agree; a store failure is a deferral on both, never a
                // silent "no preference" on one.
                throw new net.bigtai.server.data.TransientCheckException(
                        "fork-order preference is not readable", e);
            }
            log.debug("fork-order preference failed: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Distinct validators whose latest embedded vote lies on {@code branchTip}'s
     * branch. Integer-valued ON PURPOSE: summed stake flips-flops when one side's
     * ancestry is only partially stored (freshly reconciled node mid-backfill),
     * causing adopt/adoption-reverse oscillation. Voter COUNT is stable under
     * partial walks — a missing ancestor can only undercount BOTH sides equally
     * near the common ancestor, never invert the majority.
     */
    public long branchVoterCount(Sha256Hash branchTip, BlockStoreInterface store) {
        long count = 0;
        for (AttestationData att : latestEmbeddedVotes(branchTip, store).values()) {
            if (att.getBeaconBlockHash() == null) {
                continue;
            }
            if (chainEquivocatingValidators.contains(net.bigtai.core.Utils.HEX.encode(att.getValidatorPubkey()))) {
                continue;
            }
            count++;
        }
        return count;
    }

    /**
     * Total voting weight behind {@code branchTip}'s branch: one unit per
     * distinct validator, weighted by effective stake when resolvable.
     */
    public long branchVoteWeight(Sha256Hash branchTip, BlockStoreInterface store) {
        BranchStake stake = branchStake(store, branchTip);
        long total = 0;
        for (AttestationData att : latestEmbeddedVotes(branchTip, store).values()) {
            if (att.getBeaconBlockHash() == null) {
                continue;
            }
            if (chainEquivocatingValidators.contains(net.bigtai.core.Utils.HEX.encode(att.getValidatorPubkey()))) {
                continue;
            }
            String pk = net.bigtai.core.Utils.HEX.encode(att.getValidatorPubkey());
            total += stake.weightOf(pk).longValue();
        }
        return total;
    }

    // latestEmbeddedVotes(tip) is a pure function of the tip's (immutable)
    // reward ancestry, and reconcileParallelBranches re-evaluates the same
    // tips across seeds and passes: the current confirmed tip for every seed
    // and each divergent candidate once per pass. Uncached, every check paid
    // the full lookback walk twice — on the order chain's slow store that was
    // ~10 s per candidate, so one reconcile pass monopolized the chain driver
    // for tens of minutes (queues grew, nothing confirmed). Memoize only
    // COMPLETE walks: a walk that stopped at a missing ancestor (sync race)
    // must be retried once the block arrives.
    private final java.util.concurrent.ConcurrentHashMap<Sha256Hash, Map<String, AttestationData>> embeddedVotesCache =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int EMBEDDED_VOTES_CACHE_MAX =
            Integer.getInteger("pos.embeddedVotesCacheMax", 4096);

    /**
     * Latest-slot embedded attestation per validator pubkey along the reward
     * chain ending at {@code startHash}, walked backwards up to the lookback.
     */
    private Map<String, AttestationData> latestEmbeddedVotes(Sha256Hash startHash,
            BlockStoreInterface store) {
        return latestEmbeddedVotes(startHash, store, null);
    }

    /**
     * @param completeOut one-element flag set to {@code true} only when the
     *        walk reached genesis/the finalized anchor or the full lookback —
     *        i.e. when the returned map is a fair sample of the branch's votes.
     *        A walk that stops at a missing ancestor (sync race, purge) yields
     *        an UNDER-count, which a caller must not treat as consensus.
     */
    private Map<String, AttestationData> latestEmbeddedVotes(Sha256Hash startHash,
            BlockStoreInterface store, boolean[] completeOut) {
        if (startHash == null) {
            if (completeOut != null) {
                completeOut[0] = false;
            }
            return new HashMap<>();
        }
        Map<String, AttestationData> cached = embeddedVotesCache.get(startHash);
        if (cached != null) {
            if (completeOut != null) {
                // only complete walks are ever cached
                completeOut[0] = true;
            }
            return cached;
        }
        Map<String, AttestationData> latest = new HashMap<>();
        boolean complete = false;
        try {
            Sha256Hash cursor = startHash;
            Set<Sha256Hash> visited = new HashSet<>();
            int count = 0;
            while (cursor != null && visited.add(cursor)) {
                if (count >= attestationLookbackSlots()) {
                    complete = true;
                    break;
                }
                count++;
                Block b = store.get(cursor);
                if (b == null) {
                    break; // partial ancestry (sync race) — do not cache
                }
                if (b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    complete = true;
                    break;
                }
                for (AttestationData att : embeddedAttestationsOf(b)) {
                    String pk = Utils.HEX.encode(att.getValidatorPubkey());
                    AttestationData existing = latest.get(pk);
                    if (existing == null || att.getSlot() > existing.getSlot()) {
                        latest.put(pk, att);
                    }
                }
                RewardInfo ri = new RewardInfo().parseChecked(b.getTransactions().get(0).getData());
                cursor = ri != null ? ri.getPrevRewardHash() : null;
            }
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            if (isTransientReadFailure(e)) {
                // FC-N1 (2026-12-11 review): a read failure part-way through the
                // lookback is missing chain state, not a short vote list. A
                // partial walk must defer, never become a fork-choice decision.
                throw new net.bigtai.server.data.TransientCheckException(
                        "embedded-vote lineage read failed", e);
            }
            log.debug("Failed to collect embedded votes", e);
        }
        if (complete) {
            if (embeddedVotesCache.size() >= EMBEDDED_VOTES_CACHE_MAX) {
                embeddedVotesCache.clear();
            }
            embeddedVotesCache.put(startHash, latest);
        }
        if (completeOut != null) {
            completeOut[0] = complete;
        }
        return latest;
    }

    /** The attestations embedded in a beacon's SlotData, or empty. */
    private List<AttestationData> embeddedAttestationsOf(Block b) {
        for (Transaction tx : b.getTransactions()) {
            if (net.bigtai.core.SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
                try {
                    net.bigtai.core.SlotData sd = net.bigtai.core.SlotDataCodec.decode(tx);
                    if (sd != null && sd.getAttestations() != null) {
                        // Verdict-cached filter (see CasperService): a
                        // Byzantine proposer must not be able to forge other
                        // validators' votes into its own branch's evidence.
                        return CasperService.signatureValid(sd.getAttestations());
                    }
                } catch (net.bigtai.core.PubkeyLookupException e) {
                    // VAL-4: missing key state must defer, not drop the votes.
                    throw new net.bigtai.server.data.TransientCheckException(
                            "embedded attestation key lookup failed", e);
                } catch (Exception e) {
                    return List.of();
                }
            }
        }
        return List.of();
    }

    public List<Sha256Hash> getTwoTips(BlockStoreInterface store) throws Exception {
        return getTwoTips(getDagRoot(store), store);
    }

    /**
     * Two-tip fork choice from an ALREADY-CAPTURED root. Callers that also need
     * the root (e.g. the signed {@code SlotData.dagStateRoot}) must capture the
     * root once and use this overload: three separate {@code getDagRoot} walks
     * in one proposal could observe a concurrent state change between calls and
     * sign a beacon whose reward parent disagrees with its DAG parents.
     */
    public List<Sha256Hash> getTwoTips(Sha256Hash root, BlockStoreInterface store) throws Exception {
        Sha256Hash tip1 = executeGhost(root, store, null);
        Sha256Hash tip2 = executeGhost(root, store, tip1);
        if (tip2.equals(tip1) || tip2.equals(root)) {
            tip2 = tip1;
        }
        List<Sha256Hash> tips = new ArrayList<>();
        tips.add(tip1);
        tips.add(tip2);
        return tips;
    }

    public Sha256Hash getDagRoot(BlockStoreInterface store) throws Exception {
        // GHOST starts at the highest JUSTIFIED checkpoint (the reward beacon of
        // that epoch boundary), never at genesis — votes below a justified
        // checkpoint cannot drag the fork choice across finalized history.
        //
        // LIVENESS FILTER: the justified checkpoint is per-node in-memory state
        // (restored from ckpt_*), so after a reorg/tip-churn it can name a block
        // that is no longer in this node's reward chain. Rooting the walk there
        // made proposer, attester and connect-side fork choice disagree with
        // nodes whose justified checkpoint (or reward chain) differs — a
        // sibling factory. Only root at a LIVE justified block; otherwise fall
        // back to the highest live FINALIZED checkpoint (already
        // liveness-filtered and chain-derived), then genesis.
        if (casperService != null) {
            // Use the LIVENESS-FILTERED justified checkpoint: the unfiltered
            // getter can name a block this node's reward chain no longer
            // contains (a reorg/divergence left it on an abandoned branch),
            // which would root the walk on a dead branch and make proposer,
            // attester and connect-side fork choice disagree (the sibling
            // factory). Fall back to the live finalized checkpoint, then genesis.
            net.bigtai.server.service.CasperService.Checkpoint justified = casperService
                    .getJustifiedCheckpoint(store);
            if (justified != null && justified.blockHash != null
                    && checkpointLive(justified.blockHash, store)) {
                return justified.blockHash;
            }
            net.bigtai.server.service.CasperService.Checkpoint fin = store != null
                    ? casperService.getLastFinalizedCheckpoint(store) : null;
            // FC-N8 (2026-12-15 review): only a LIVE finalized checkpoint may
            // root the walk. An unfiltered one can name a block the reward chain
            // no longer has.
            if (fin != null && fin.blockHash != null && checkpointLive(fin.blockHash, store)) {
                return fin.blockHash;
            }
        }
        // FC-N8/FC-N11: derive the genesis from the stored chain identity, never
        // from current parameters. A read failure must defer, not silently root
        // on a different cl-0 block.
        List<byte[]> storedGenesis;
        try {
            storedGenesis = store == null ? null : store.blocksFromChainLength(0, 0);
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "chain genesis identity is not readable", e);
        }
        return net.bigtai.server.service.SyncBlockService
                .genesisIdentity(networkParameters, storedGenesis);
    }

    /**
     * True when {@code hash} is present in the local reward chain (txreward row
     * with chainlength &gt;= 0). A checkpoint whose block is absent from the
     * reward chain — reset by a reorg, or synced before its reward row — must
     * never be used as a fork-choice root.
     */
    private boolean checkpointLive(Sha256Hash hash, BlockStoreInterface store) throws Exception {
        if (store == null) {
            return false;
        }
        try {
            return store.get(hash) != null && store.getRewardChainLength(hash) >= 0;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // A read failure is not "not live": deferring the fork-choice walk
            // is safer than rooting it on genesis or an unfiltered checkpoint.
            throw new net.bigtai.server.data.TransientCheckException(
                    "checkpoint liveness is not readable: " + hash, e);
        }
    }

    public ConcurrentHashMap<Sha256Hash, Long> getForkChoiceVotes() {
        return new ConcurrentHashMap<>(forkChoiceVotes);
    }

    public void loadVotes(Map<Sha256Hash, Long> votes) {
        if (votes != null) {
            forkChoiceVotes.putAll(votes);
        }
    }

    public List<AttestationData> collectAttestations(long slot, BlockStoreInterface store) throws Exception {
        // Read the FULL signed attestations persisted for the slot (pos_state
        // service='attestation'). store.getAttestationsForSlot reads the LMD
        // attestation_votes table, which only keeps {beaconHash, pubkey, slot} —
        // no signature — so votes read back from there fail verifySignature.
        return casperService.getAttestationsForSlot(slot, store);
    }

    private List<Sha256Hash> getChildren(Sha256Hash hash, BlockStoreInterface store) throws Exception {
        // LMD-GHOST over the REWARD CHAIN: children are the beacons whose reward
        // parent (txreward.prevblockhash) is this block. A beacon's DAG
        // prevblockhash points at its trunk/branch tips, NOT its reward ancestor,
        // so walking the DAG would select a DAG tip as the "head" and the
        // producer would build on a non-reward block.
        //
        // C1 (2026-12-03 review): a reward-chain child that has not reached
        // solidity (solid < 2) is not a confirmed head yet. Walking into it let
        // a beacon that was merely DEFERRED (for example an unproven proposer)
        // become the GHOST head, and honest proposers then skipped the slot.
        // Unknown evaluations are kept: sync walks branches an older store may
        // not have an evaluation row for.
        List<Sha256Hash> children = store.getRewardChainChildren(hash);
        if (children == null || children.isEmpty()) {
            return new ArrayList<>();
        }
        // C3 (2026-12-06 review): solid < 0 is a PROVEN invalid verdict and can
        // never be a head. The previous pass stopped filtering solid < 2
        // entirely; that was right for merely deferred side branches (solid=1),
        // but it also let an Invalid beacon into GHOST if a reward row survived
        // from before the verdict. Deferred/unproven beacons have no reward row
        // at all; only a real (non-negative) invalid row is filtered here.
        List<Sha256Hash> usable = new ArrayList<>(children.size());
        for (Sha256Hash child : children) {
            net.bigtai.core.BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(child);
            if (evaluation != null && evaluation.getSolid() < 0) {
                continue;
            }
            usable.add(child);
        }
        return usable;
    }

    private void collectSubtree(Sha256Hash root, Set<Sha256Hash> out, BlockStoreInterface store) throws Exception {
        // R2 (2026-12-17 review): iterative DFS — a long chain must not overflow
        // the JVM stack.
        if (root == null) {
            return;
        }
        java.util.ArrayDeque<Sha256Hash> stack = new java.util.ArrayDeque<>();
        stack.push(root);
        while (!stack.isEmpty()) {
            Sha256Hash hash = stack.pop();
            if (hash == null || !out.add(hash)) {
                continue;
            }
            for (Sha256Hash child : getChildren(hash, store)) {
                if (!out.contains(child)) {
                    stack.push(child);
                }
            }
        }
    }
}
