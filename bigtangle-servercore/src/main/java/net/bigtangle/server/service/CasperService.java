package net.bigtangle.server.service;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtangle.core.AttestationData;
import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.StakeRecord;
import net.bigtangle.core.TXReward;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.core.Utils;
import net.bigtangle.crypto.pq.PQScriptUtils;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.store.BlockStoreInterface;

/**
 * Casper FFG finality over the LMD-GHOST fork choice.
 *
 * <p>Checkpoints are created at each epoch boundary from the current beacon
 * head. A checkpoint is justified when more than 2/3 of the active stake has
 * attested for its source→target pair, and finalized when its parent is already
 * finalized. Attestations are authenticated (signature over the full message)
 * before they are counted, and only genuine double votes trigger slashing —
 * out-of-order or duplicate delivery of an identical vote never slashes.
 */
@Service
public class CasperService {
    private static final Logger log = LoggerFactory.getLogger(CasperService.class);

    public static class Checkpoint {
        // volatile: repairStaleCheckpoint re-roots a live checkpoint object in
        // place (see ensureCheckpoint), so readers on other threads must not
        // keep seeing the dead sibling hash.
        volatile Sha256Hash blockHash;
        long epoch;
        boolean justified;
        boolean finalized;

        Checkpoint(Sha256Hash blockHash, long epoch) {
            this.blockHash = blockHash;
            this.epoch = epoch;
        }

        public Sha256Hash getBlockHash() {
            return blockHash;
        }

        public long getEpoch() {
            return epoch;
        }

        public boolean isJustified() {
            return justified;
        }

        public boolean isFinalized() {
            return finalized;
        }
    }

    private final ConcurrentHashMap<Long, Checkpoint> checkpoints = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> latestVotes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Sha256Hash> latestVoteBeacons = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Sha256Hash> latestVoteSources = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Sha256Hash> latestVoteTargets = new ConcurrentHashMap<>();
    // Per-(validator, target-epoch) vote records: a vote for epoch E keeps
    // counting toward E's checkpoint even after the validator votes in a later
    // epoch (Ethereum's attestation inclusion window). With latest-vote-only
    // accounting, a vote stops counting the moment the validator's next-epoch
    // vote arrives, so justification at the epoch boundary depends on each
    // node's wall-clock/gossip timing and diverges between nodes.
    private final ConcurrentHashMap<String, ConcurrentHashMap<Long, Sha256Hash>> epochVoteTargets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ConcurrentHashMap<Long, Sha256Hash>> epochVoteSources = new ConcurrentHashMap<>();

    // Pubkeys this node has already proposed a SLASHING block for (per restart).
    // Guards against re-proposing on every duplicate delivery of an
    // equivocating vote pair.
    private final Set<String> slashingReported = ConcurrentHashMap.newKeySet();

    // FFG equivocation registry: epoch -> validator -> the distinct NON-ZERO
    // target checkpoints seen for that epoch. A validator with two different
    // targets for one epoch has signed conflicting finality votes (the
    // same-target-epoch double vote that SlashingService form (b) deliberately
    // does not slash, because honest transient boundary targets can legitimately
    // differ); its stake must never count toward ANY target's justification or
    // finalization — the 2026-10-02 epoch-2528 sibling race certified both
    // siblings at once precisely because every branch counted the equivocators
    // toward its own hash. STATIC: the chain-walk detector
    // (collectIncludedAttestations) is static and records into the same
    // node-wide registry. resetEquivocationState() clears all four for
    // idempotent reload and test isolation.
    private static final ConcurrentHashMap<Long, ConcurrentHashMap<String, Set<Sha256Hash>>>
            SEEN_VOTE_TARGETS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Long, Set<String>> EQUIVOCATORS = new ConcurrentHashMap<>();
    private static final Set<Long> EQ_STORE_LOADED = ConcurrentHashMap.newKeySet();
    private static final Set<Long> EQ_LOGGED_EPOCHS = ConcurrentHashMap.newKeySet();

    @Autowired
    private GhostService ghostService;

    @Autowired
    private net.bigtangle.server.config.ServerConfiguration serverConfiguration;

    @Autowired
    private StakeService stakeService;

    @Autowired
    private SlashingService slashingService;

    @Autowired
    private GossipService gossipService;

    @Autowired
    private StoreService storeService;

    @Autowired
    private CacheBlockService cacheBlockService;

    @Autowired
    private NetworkParameters networkParameters;

    /** Slot-tick interval (pos.slotIntervalMs); must match SlotService's epoch base. */
    @org.springframework.beans.factory.annotation.Value("${pos.slotIntervalMs:12000}")
    private long slotIntervalMs = SlotService.SLOT_DURATION_MS;

    /** Bounded clock-skew tolerance (pos.maxClockSkewMs, 0 = default one slot).
     *  See {@link net.bigtangle.server.service.SlotService#maxClockSkewMs()}. */
    @org.springframework.beans.factory.annotation.Value("${pos.maxClockSkewMs:0}")
    private long maxClockSkewMs = 0;

    private long maxClockSkewMs() {
        return maxClockSkewMs > 0 ? maxClockSkewMs : slotIntervalMs;
    }

    /**
     * Optional weak-subjectivity anchor: "{@code epoch}:{hex-blockhash}". A
     * long-range attacker who controlled historic keys can fork the chain from
     * before any on-chain finality. The operator's node pins the finalized floor
     * to this operator-provided checkpoint (obtained out-of-band), so a fork
     * that rewrites pre-checkpoint history can never be adopted. Empty disables
     * it. Fail-closed: a malformed value or a checkpoint that conflicts with the
     * node's stored chain prevents startup.
     */
    @org.springframework.beans.factory.annotation.Value("${pos.weakSubjectivityCheckpoint:}")
    private String weakSubjectivityCheckpoint = "";

    @PostConstruct
    public void restoreState() {
        // Idempotent reload: rebuild in-memory state from persisted rows, never
        // merge into stale maps (so a test/restart reset cannot leak old votes).
        checkpoints.clear();
        latestVotes.clear();
        latestVoteBeacons.clear();
        latestVoteSources.clear();
        latestVoteTargets.clear();
        epochVoteTargets.clear();
        epochVoteSources.clear();
        resetEquivocationState();
        includedCacheTip = null;
        includedCache = java.util.Collections.emptyMap();
        try {
            BlockStoreInterface store = storeService.getStore();
            try {
                Map<String, byte[]> saved = store.getPosStateByService("casper");
                for (Map.Entry<String, byte[]> e : saved.entrySet()) {
                    String key = e.getKey();
                    if (key.startsWith("vote_")) {
                        String pubkey = key.substring(5);
                        long slot = new java.math.BigInteger(e.getValue()).longValue();
                        latestVotes.put(pubkey, slot);
                    } else if (key.startsWith("src_")) {
                        latestVoteSources.put(key.substring(4), new Sha256Hash(e.getValue()));
                    } else if (key.startsWith("tgt_")) {
                        latestVoteTargets.put(key.substring(4), new Sha256Hash(e.getValue()));
                    } else if (key.startsWith("beacon_")) {
                        latestVoteBeacons.put(key.substring(7), new Sha256Hash(e.getValue()));
                    } else if (key.startsWith("ckpt_")) {
                        long epoch = Long.parseLong(key.substring(5));
                        String[] parts = new String(e.getValue(), StandardCharsets.UTF_8).split(",");
                        Checkpoint cp = new Checkpoint(Sha256Hash.wrap(net.bigtangle.core.Utils.HEX.decode(parts[0])), epoch);
                        cp.justified = Boolean.parseBoolean(parts[1]);
                        cp.finalized = Boolean.parseBoolean(parts[2]);
                        checkpoints.put(epoch, cp);
                    } else if (key.startsWith("evotes_")) {
                        String pubkey = key.substring(7);
                        String raw = new String(e.getValue(), StandardCharsets.UTF_8);
                        for (String part : raw.split(";")) {
                            String[] p = part.split(":");
                            if (p.length == 3) {
                                try {
                                    long ep = Long.parseLong(p[0]);
                                    epochVoteTargets.computeIfAbsent(pubkey, k -> new ConcurrentHashMap<>())
                                            .put(ep, Sha256Hash.wrap(Utils.HEX.decode(p[1])));
                                    epochVoteSources.computeIfAbsent(pubkey, k -> new ConcurrentHashMap<>())
                                            .put(ep, Sha256Hash.wrap(Utils.HEX.decode(p[2])));
                                } catch (Exception ignored) {
                                    // skip malformed entry
                                }
                            }
                        }
                    } else if (key.startsWith("eq_") && key.length() > 14) {
                        // Durable equivocation marker: eq_<10-digit epoch>_<pubkey>.
                        // Reloaded so a restart cannot un-condemn a validator whose
                        // conflicting votes were seen before the restart.
                        try {
                            long ep = Long.parseLong(key.substring(3, 13));
                            EQUIVOCATORS.computeIfAbsent(ep, k -> ConcurrentHashMap.newKeySet())
                                    .add(key.substring(14));
                            EQ_STORE_LOADED.add(ep);
                        } catch (NumberFormatException ignored) {
                            // skip malformed marker
                        }
                    }
                }
                // Heal BEFORE the weak-subjectivity check: a stale (wrong
                // sibling) stored hash would otherwise fail-closed startup
                // against an operator anchor this node's own chain agrees with.
                repairStaleCheckpoints(store);
                applyWeakSubjectivityCheckpoint(store);
            } finally {
                store.close();
            }
        } catch (IllegalStateException e) {
            // FAIL-CLOSED: a conflicting/malformed weak-subjectivity anchor
            // must actually prevent startup, as documented. Swallowing it here
            // (the generic catch below) let an operator pin for a DIFFERENT
            // chain boot silently and re-root finality at the wrong chain.
            throw e;
        } catch (Exception e) {
            log.trace("No prior Casper state to restore", e);
        }
        // Bootstrap finality: the genesis checkpoint is the root of trust
        // (justified + finalized) and must survive restarts. It is seeded even
        // when the store read above failed (e.g. schema not yet created during
        // startup), so finality always has a non-empty anchor.
        if (checkpoints.isEmpty()) {
            Checkpoint genesis = new Checkpoint(
                    UtilGeneseBlock.createGenesis(networkParameters).getHash(), 0);
            genesis.justified = true;
            genesis.finalized = true;
            checkpoints.put(0L, genesis);
            try {
                BlockStoreInterface store = storeService.getStore();
                try {
                    persistCheckpoint(genesis, store);
                } finally {
                    store.close();
                }
            } catch (Exception ignored) {
                // Persist is best-effort here; the in-memory anchor still boots.
            }
        }
        // Refresh the finalized election seed on startup too: a node upgraded
        // from a build predating it may already have a finalized checkpoint but
        // no randao/fseed row, and finality is often stalled — waiting for the
        // next finalization would leave election unseeded indefinitely.
        try {
            BlockStoreInterface store = storeService.getStore();
            try {
                Checkpoint fin = getLastFinalizedCheckpoint(store);
                if (fin != null && fin.blockHash != null && fin.epoch > 0) {
                    persistFinalizedSelectionSeed(fin, store);
                }
            } finally {
                store.close();
            }
        } catch (Exception e) {
            log.debug("finalized selection seed refresh on startup skipped: {}", e.getMessage());
        }
    }

    /**
     * Pins the finalized floor to the operator's weak-subjectivity checkpoint
     * (see {@link #weakSubjectivityCheckpoint}). Fail-closed: a checkpoint that
     * conflicts with the node's stored chain (the operator's anchor differs from
     * what the node confirmed — evidence of a wrong chain or a stale anchor)
     * prevents startup.
     */
    private void applyWeakSubjectivityCheckpoint(BlockStoreInterface store) {
        if (weakSubjectivityCheckpoint == null || weakSubjectivityCheckpoint.isBlank()) {
            return;
        }
        long epoch;
        Sha256Hash hash;
        try {
            String[] parts = weakSubjectivityCheckpoint.trim().split(":");
            if (parts.length != 2) {
                throw new IllegalArgumentException("expected epoch:hex-blockhash");
            }
            epoch = Long.parseLong(parts[0]);
            hash = Sha256Hash.wrap(Utils.HEX.decode(parts[1]));
        } catch (Exception e) {
            throw new IllegalStateException(
                    "Invalid weak-subjectivity checkpoint config '" + weakSubjectivityCheckpoint + "'", e);
        }
        Checkpoint existing = checkpoints.get(epoch);
        if (existing != null) {
            if (!existing.blockHash.equals(hash)) {
                throw new IllegalStateException(
                        "Weak-subjectivity checkpoint at epoch " + epoch + " conflicts with the stored chain");
            }
            if (!existing.justified || !existing.finalized) {
                existing.justified = true;
                existing.finalized = true;
                persistCheckpoint(existing, store);
            }
            return;
        }
        Checkpoint ws = new Checkpoint(hash, epoch);
        ws.justified = true;
        ws.finalized = true;
        checkpoints.put(epoch, ws);
        persistCheckpoint(ws, store);
        log.info("Weak-subjectivity anchor pinned: epoch={}, block={}", epoch, hash);
    }

    /** Returns the existing checkpoint for {@code epoch} or creates it at {@code blockHash}. */
    public Checkpoint ensureCheckpoint(long epoch, Sha256Hash blockHash) {
        return checkpoints.computeIfAbsent(epoch, e -> {
            Checkpoint cp = new Checkpoint(blockHash, e);
            // The genesis checkpoint is the root of trust: justified + finalized.
            if (e == 0) {
                cp.justified = true;
                cp.finalized = true;
            }
            persistCheckpoint(cp, null);
            return cp;
        });
    }

    /**
     * True when {@code hash} is the CACHED canonical checkpoint for
     * {@code epoch} (the chain-derived epoch boundary).
     *
     * <p>{@link #ensureCheckpoint(long, BlockStoreInterface)} returns a
     * TRANSIENT node-local fallback (the confirmed head) while the true
     * boundary is not yet derivable. Attesting such a target is poison: no
     * other node can derive the same hash, so the vote is permanently
     * uncountable for the canonical checkpoint and fragments quorum (observed:
     * justification pinned at exactly 3/5 = 60% while one validator's votes
     * named divergent targets). Duty callers must abstain instead.
     */
    public boolean isCanonicalCheckpoint(long epoch, Sha256Hash hash) {
        Checkpoint cp = checkpoints.get(epoch);
        return cp != null && cp.blockHash != null && cp.blockHash.equals(hash);
    }

    /**
     * The highest epoch with a canonical (cached, chain-derived) checkpoint,
     * or -1 when none exists. Duty callers use this as a vote-target fallback
     * when the live chain epoch's boundary is not yet derivable (stale reward
     * cache during a finality stall) so attestation production continues at a
     * stable boundary instead of abstaining until the cache catches up.
     */
    public long highestCanonicalEpoch() {
        long best = -1;
        for (java.util.Map.Entry<Long, Checkpoint> en : checkpoints.entrySet()) {
            if (en.getValue() != null && en.getValue().blockHash != null && en.getKey() > best) {
                best = en.getKey();
            }
        }
        return best;
    }

    /**
     * The highest epoch whose boundary is DERIVABLE from the confirmed chain,
     * capped at {@code maxEpoch}. Unlike {@link #highestCanonicalEpoch()},
     * which reports this node's in-memory checkpoint map, this is a PURE
     * function of the store's confirmed reward tip (the same source
     * {@link net.bigtangle.server.service.SlotService#currentChainEpoch} and
     * {@link #epochBoundaryHash} use), so every node that has confirmed the
     * same chain computes the same value. It is the deterministic
     * attestation-target fallback when the live chain epoch's boundary sits
     * exactly on the confirmed tip and is therefore not yet derivable.
     *
     * <p>Derivable epoch for a tip at chainlength {@code cl} is
     * {@code (cl-1)/slotsPerEpoch}: boundary {@code E*slots} needs
     * {@code cl > E*slots}.
     */
    public long highestConfirmableEpoch(BlockStoreInterface store, long maxEpoch) {
        if (maxEpoch <= 0) {
            return 0;
        }
        try {
            TXReward tip = store.getMaxConfirmedReward();
            if (tip == null) {
                return 0;
            }
            long slots = networkParameters != null ? networkParameters.getSlotsPerEpoch() : 1;
            if (slots <= 0) {
                slots = 1;
            }
            long cl = tip.getChainLength();
            long derivable = cl > 0 ? (cl - 1) / slots : 0;
            return Math.max(0, Math.min(maxEpoch, derivable));
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * Chain-derived checkpoint creation. The checkpoint hash for an epoch is a
     * PURE FUNCTION of the confirmed chain: the last confirmed beacon with slot
     * &lt; epoch*32 (the epoch boundary, see {@link #epochBoundaryHash}). This
     * is deterministic AND stable for the whole epoch — beacons of the epoch
     * have slots at/above the boundary, so the boundary never changes while the
     * epoch advances. Because the boundary is a confirmed, immutable block, the
     * checkpoint can be cached as soon as it is derivable; a reorg invalidates
     * it via {@link #invalidateCheckpointsFrom}. When the boundary is not yet
     * derivable (epoch 0 pre-genesis, or an empty chain) a transient
     * (non-cached) checkpoint is returned so the cache is never poisoned with a
     * node-local value.
     */
    public Checkpoint ensureCheckpoint(long epoch, BlockStoreInterface store) {
        Checkpoint existing = checkpoints.get(epoch);
        if (existing != null) {
            return repairStaleCheckpoint(existing, store);
        }
        Sha256Hash boundaryHash = epochBoundaryHash(epoch, store);
        if (boundaryHash == null) {
            // Boundary not derivable yet: return a transient checkpoint that is
            // NOT cached, so it cannot poison future lookups. The transient
            // target is DETERMINISTIC wherever possible: the previous epoch's
            // cached chain-derived checkpoint (identical on every synced node)
            // instead of this node's confirmed head, which is node-local and
            // would fragment attestation targets during the first confirmed
            // position of each epoch.
            Checkpoint prev = epoch > 0 ? checkpoints.get(epoch - 1) : null;
            if (prev != null && prev.blockHash != null) {
                return new Checkpoint(prev.blockHash, epoch);
            }
            Checkpoint transientCp = new Checkpoint(confirmedHeadOrGenesis(store), epoch);
            if (epoch == 0) {
                transientCp.justified = true;
                transientCp.finalized = true;
            }
            return transientCp;
        }
        Checkpoint cp = new Checkpoint(boundaryHash, epoch);
        if (epoch == 0) {
            cp.justified = true;
            cp.finalized = true;
        }
        checkpoints.put(epoch, cp);
        try {
            String val = cp.blockHash.toString() + "," + cp.justified + "," + cp.finalized;
            store.savePosState("casper", "ckpt_" + cp.epoch,
                    val.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ex) {
            log.debug("Failed to persist checkpoint at creation", ex);
        }
        return cp;
    }

    /**
     * Repairs a cached checkpoint whose block this node's CONFIRMED reward
     * chain no longer contains, by re-rooting it to the chain-derived boundary
     * for the same epoch (which is always on the confirmed chain).
     *
     * <p>Why this exists: two beacons can share the same parent and the same
     * chainlength (a proposer race at the epoch boundary). The fork-choice
     * winner is confirmed, its sibling is not — but the sibling may already
     * have been cached as this node's checkpoint for that epoch. Everything
     * downstream then keys off a hash that is on no one's chain: attestation
     * targets fragment, {@code descendsFrom} refuses every later reorg
     * ("Reorg refused: new chain does not descend from finalized checkpoint
     * epoch N"), a supermajority of historical votes can still be read for the
     * dead sibling so {@link #finalizeCheckpoint} finalizes an off-chain anchor
     * permanently, and later justification is blocked by the same anchor
     * (production 2026-09-30: epoch 1370 = block 36fdb5c5... finalized while
     * every node confirmed its sibling 72758436... — finality froze, lag
     * 128+).
     *
        * <p>Finality belongs to a specific block hash and must never transfer to
        * a sibling. A finalized checkpoint is retained unchanged on a conflict;
        * an unfinalized replacement must earn its own justification. Returns the
        * checkpoint unchanged when it is already on the
     * confirmed chain, when it is genesis, or when the boundary is not
     * derivable yet (lagging node: refuse rather than guess — see the
     * confirmed-target guard in {@link #finalizeCheckpoint}).
     */
    private Checkpoint repairStaleCheckpoint(Checkpoint cp, BlockStoreInterface store) {
        if (cp == null || store == null || cp.blockHash == null || cp.epoch <= 0) {
            return cp;
        }
        try {
            if (store.getRewardConfirmed(cp.blockHash)) {
                return cp;
            }
        } catch (Exception e) {
            log.debug("checkpoint liveness check failed for epoch {}: {}", cp.epoch, e.getMessage());
            return cp;
        }
        Sha256Hash derived = null;
        try {
            derived = epochBoundaryHash(cp.epoch, store);
        } catch (Exception e) {
            log.debug("epoch boundary derivation failed for epoch {}: {}", cp.epoch, e.getMessage());
        }
        if (derived == null || derived.equals(cp.blockHash)) {
            return cp;
        }
        if (cp.finalized) {
            log.error("Finalized checkpoint conflict: epoch={} finalized={} confirmedBoundary={}; "
                + "refusing to replace finalized hash", cp.epoch, cp.blockHash, derived);
            return cp;
        }
        log.error("Checkpoint epoch={} block={} is not on this node's confirmed chain; "
                + "re-rooting to chain-derived boundary {} (justified={} finalized={})",
                cp.epoch, cp.blockHash, derived, cp.justified, cp.finalized);
        cp.blockHash = derived;
        cp.justified = false;
        persistCheckpoint(cp, store);
        return cp;
    }

    /**
     * Repairs every cached checkpoint (see {@link #repairStaleCheckpoint}).
     * Runs from {@link #restoreState()} so a node wedged by a sibling race
     * heals on deploy/restart instead of waiting for the next epoch boundary.
     * Bounded: only a handful of {@code ckpt_} rows survive pruning.
     */
    public void repairStaleCheckpoints(BlockStoreInterface store) {
        if (store == null) {
            return;
        }
        for (Checkpoint cp : checkpoints.values()) {
            repairStaleCheckpoint(cp, store);
        }
    }

    /**
     * True unless {@code hash} is known to be OFF this node's confirmed reward
     * chain. Fail-open on store errors: an unreadable store is not evidence of
     * an orphan, and refusing finality on a transient DB error would stall the
     * mesh where the callers below only need a sanity check.
     */
    private boolean notOnConfirmedChain(BlockStoreInterface store, Sha256Hash hash) {
        if (store == null || hash == null) {
            return false;
        }
        try {
            return !store.getRewardConfirmed(hash);
        } catch (Exception e) {
            log.debug("confirmed-chain check failed for {}: {}", hash, e.getMessage());
            return false;
        }
    }

    /**
     * The SlotData slot of a beacon, or null when it carries none (legacy).
     */
    private Long slotOf(Block b) {
        try {
            for (Transaction tx : b.getTransactions()) {
                if (net.bigtangle.core.SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
                    net.bigtangle.core.SlotData sd = net.bigtangle.core.SlotDataCodec.decode(tx);
                    if (sd != null) {
                        return sd.getSlot();
                    }
                }
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    private Sha256Hash confirmedHeadOrGenesis(BlockStoreInterface store) {
        try {
            TXReward r = cacheBlockService.getMaxConfirmedReward(store);
            if (r != null) {
                return r.getBlockHash();
            }
        } catch (Exception ignored) {
            // fall through
        }
        return UtilGeneseBlock.createGenesis(networkParameters).getHash();
    }

    /**
     * The DETERMINISTIC attestation-target checkpoint for {@code epoch}: the
     * last CONFIRMED beacon at chainlength {@code &lt;= epoch*32} (the epoch
     * boundary). The boundary is derived from the CONFIRMED reward chain's
     * position (RewardInfo.chainlength), NOT from the beacon's absolute
     * wall-clock slot.
     *
     * <p>Beacon slots are absolute wall-clock slots since the 2018 genesis
     * (slot ~21,000,000 today), so a slot-relative walk ({@code slot < epoch*32})
     * can never find the boundary for the FIRST chain epochs on a fresh chain —
     * every beacon has a huge slot, the walk always falls through to genesis,
     * and every node derives a fragmented/identical-to-genesis checkpoint, so
     * 2/3 justification never forms. Chainlength, by contrast, is a pure
     * function of the confirmed reward chain: position {@code E*32} is
     * deterministic and identical on every node that has confirmed the same
     * chain, so honest attestations all target the same checkpoint.
     *
     * <p>Returns the genesis hash when {@code epoch} is 0 or the chain has not
     * yet reached the boundary (the genesis checkpoint is the root of trust).
     */
    public Sha256Hash epochBoundaryHash(long epoch, BlockStoreInterface store) {
        long boundaryChainlength = epoch * networkParameters.getSlotsPerEpoch();
        try {
            // CONSISTENCY: derive the boundary from the SAME confirmed tip the
            // target epoch is computed from (SlotService.currentChainEpoch reads
            // store.getMaxConfirmedReward()). Reading the memoized
            // CacheBlockService copy instead lets a stale-cache node derive a
            // different (or no) boundary for the same epoch than a fresh-cache
            // node — the two then attest different checkpoints and quorum
            // fragments (live L0 split at cl 48430 after a ~99 min stall).
            TXReward tip = store.getMaxConfirmedReward();
            if (tip == null) {
                return null;
            }
            if (tip.getChainLength() <= boundaryChainlength) {
                // The chain has not yet reached this epoch's boundary: the
                // highest confirmed position is the current floor, but for the
                // target epoch the boundary is the confirmed beacon at exactly
                // boundaryChainlength. If the chain is still inside this epoch
                // (tip <= boundary), the checkpoint for THIS epoch is not yet
                // confirmable — the last complete epoch boundary is the tip of
                // the previous one. Callers (ensureCheckpoint) only create a
                // cached checkpoint once the boundary is confirmed; until then a
                // transient checkpoint is returned and no finality is attempted.
                return null;
            }
            Sha256Hash cursor = tip.getBlockHash();
            java.util.Set<Sha256Hash> visited = new java.util.HashSet<>();
            while (cursor != null && visited.add(cursor)) {
                Block b = store.get(cursor);
                if (b == null || b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    // Reached genesis: it is the boundary of epoch 0 and the
                    // floor for every later epoch's walk.
                    return cursor;
                }
                net.bigtangle.core.RewardInfo ri;
                try {
                    ri = new net.bigtangle.core.RewardInfo()
                            .parseChecked(b.getTransactions().get(0).getData());
                } catch (Exception e) {
                    return cursor;
                }
                long cl = ri.getChainlength();
                if (cl > boundaryChainlength) {
                    // Still inside (or past) epoch `epoch`: walk back toward the
                    // first beacon at/below the boundary.
                    cursor = ri.getPrevRewardHash();
                    continue;
                }
                // First confirmed beacon at/below the boundary chainlength: the
                // deterministic epoch checkpoint.
                return cursor;
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    public boolean isCheckpointJustified(long epoch) {
        Checkpoint cp = checkpoints.get(epoch);
        return cp != null && cp.justified;
    }

    public boolean isCheckpointFinalized(long epoch) {
        Checkpoint cp = checkpoints.get(epoch);
        return cp != null && cp.finalized;
    }

    /** The highest justified checkpoint (the source for the next epoch's votes). */
    public Checkpoint getJustifiedCheckpoint() {
        Checkpoint best = null;
        for (Checkpoint cp : checkpoints.values()) {
            if (cp.justified && (best == null || cp.epoch > best.epoch)) {
                best = cp;
            }
        }
        return best;
    }

    /**
     * The highest JUSTIFIED checkpoint whose block is still on this node's
     * CONFIRMED reward chain, or {@code null} when none is. Mirrors
     * {@link #getLastFinalizedCheckpoint(BlockStoreInterface)}: the unfiltered
     * lookup above is per-node in-memory state and, after a reorg or a
     * divergent branch, can name a block this node's reward chain no longer
     * contains. Fork choice, the advertised justified anchor and
     * optimistic-finality reporting must not root on a dead branch.
     *
     * <p>CONFIRMED, not merely present: a sibling that lost the boundary race
     * keeps a txreward row (chainlength &gt;= 0) but is not on the confirmed
     * chain — checking row presence alone let a dead sibling be used as the
     * justification source, which is exactly the wedge this guards against.
     */
    public Checkpoint getJustifiedCheckpoint(BlockStoreInterface store) {
        if (store == null) {
            return getJustifiedCheckpoint();
        }
        Checkpoint best = null;
        for (Checkpoint cp : checkpoints.values()) {
            if (!cp.justified) {
                continue;
            }
            if (best != null && cp.epoch <= best.epoch) {
                continue;
            }
            try {
                if (store.getRewardConfirmed(cp.blockHash)) {
                    best = cp;
                }
            } catch (Exception e) {
                log.debug("justified checkpoint liveness check failed for epoch {}: {}",
                        cp.epoch, e.getMessage());
            }
        }
        return best;
    }

    /** The highest FINALIZED checkpoint — the immutable anchor of fork choice. */
    public Checkpoint getLastFinalizedCheckpoint() {
        Checkpoint best = null;
        for (Checkpoint cp : checkpoints.values()) {
            if (cp.finalized && (best == null || cp.epoch > best.epoch)) {
                best = cp;
            }
        }
        return best;
    }

    /**
        * The highest recorded FINALIZED checkpoint, including an off-chain anchor.
        * A conflicting confirmed chain must not silently lower the finality floor.
        * Callers must resolve the conflict without replacing the finalized hash.
     */
    public Checkpoint getLastFinalizedCheckpoint(BlockStoreInterface store) {
        return getLastFinalizedCheckpoint();
    }

    /**
     * Demote JUSTIFIED checkpoints whose block is no longer CONFIRMED on this
     * node's current reward chain — orphaned by a reorg that crossed them.
     *
     * <p>A reorg may legitimately abandon a branch that carried this node's
     * justified checkpoint: the justified-descent veto is overridden by a
     * material length lead or by the deterministic fork order. Leaving the
     * orphan justified is not benign — validators keep voting with it as their
     * source, peers cannot recognize that source as justified, and 2/3
     * justification can never form. After the 2026-09-26 L0 convergence each
     * node counted only its own 32M of the 64M needed, and finality stayed
     * frozen below the split. Demoting falls back to the highest checkpoint
     * that IS on the confirmed chain (normally the finalized anchor), which
     * every node shares, so votes realign and justification resumes.
     *
     * <p>FINALIZED checkpoints are never demoted ("once finalized, never
     * reverted"), nor is genesis (epoch 0). Demotions are persisted so a
     * restart cannot resurrect them.
     *
     * @return the highest surviving justified checkpoint
     */
    public Checkpoint demoteOrphanedJustified(BlockStoreInterface store) {
        if (store == null) {
            return getJustifiedCheckpoint();
        }
        for (Checkpoint cp : checkpoints.values()) {
            if (!cp.justified || cp.finalized || cp.epoch == 0 || cp.blockHash == null) {
                continue;
            }
            try {
                if (!store.getRewardConfirmed(cp.blockHash)) {
                    cp.justified = false;
                    persistCheckpoint(cp, store);
                    log.info("Justified checkpoint epoch={} demoted: block {} is not on the confirmed chain",
                            cp.epoch, cp.blockHash);
                }
            } catch (Exception e) {
                log.debug("justified demotion check failed for epoch {}: {}", cp.epoch, e.getMessage());
            }
        }
        return getJustifiedCheckpoint();
    }

    /**
     * Cold-start anchor adoption for a node whose Casper state begins empty
     * (fresh rejoin or first sync after the mesh moved on): back-justifying
     * history is impossible by construction, because embedded votes live only
     * {@link #ATTESTATION_LOOKBACK_EPOCHS} deep in the confirmed chain — once
     * the mesh finalizes past an epoch, its votes are gone. The peers'
     * finalized checkpoint is adopted instead. Its hash is verified against
     * THIS node's chain-derived epoch boundary, so a peer can only ever name
     * an anchor our own confirmed chain already contains; justification then
     * resumes from the anchor with live votes (~2 epochs to the next
     * finalization via the consecutive-epoch link rule).
     */
    public synchronized boolean adoptFinalizedAnchor(long epoch, Sha256Hash blockHash, BlockStoreInterface store) {
        if (epoch <= 0 || blockHash == null) {
            return false;
        }
        Checkpoint best = getLastFinalizedCheckpoint(store);
        if (best != null && best.epoch >= epoch) {
            return false;
        }
        Checkpoint boundary = ensureCheckpoint(epoch, store);
        if (boundary == null || boundary.blockHash == null || !boundary.blockHash.equals(blockHash)) {
            log.debug("anchor adoption refused: advertised {} != chain-derived boundary {}",
                    blockHash, boundary == null ? "null" : boundary.blockHash);
            return false;
        }
        boundary.justified = true;
        boundary.finalized = true;
        persistCheckpoint(boundary, store);
        log.info("Adopted peers' finalized checkpoint as anchor: epoch={}, block={}", epoch, blockHash);
        return true;
    }

    /**
     * True if the reward chain containing {@code startHash} descends from (or
     * is) {@code chainAncestor}. {@code startHash} MUST already be persisted —
     * callers pass the new block's prevRewardHash (whose existence solidity
     * checking guaranteed), never the not-yet-connected tip itself: an
     * unresolvable start hash returns false, which would refuse every reorg.
     * The walk is bounded by the chainlength delta to the anchor (chainlength
     * strictly decreases along prevRewardHash links), so a stalled-finality
     * anchor far behind the head can never turn this into an unbounded scan or
     * a wrong refusal.
     */
    public boolean descendsFrom(Sha256Hash startHash, Sha256Hash chainAncestor, BlockStoreInterface store) {
        if (startHash == null || chainAncestor == null) {
            return false;
        }
        long anchorChainlength = rewardChainlengthOf(chainAncestor, store);
        // The confirmed reward chain is a single path: once the walk reaches it, a
        // confirmed anchor is answered by chainlength instead of walking (with
        // finality parked near genesis during a cold replay, the walk read every
        // block down to the anchor on each fork-choice call).
        boolean anchorConfirmed = false;
        long anchorConfirmedCl = -1;
        try {
            anchorConfirmed = store.getRewardConfirmed(chainAncestor);
            anchorConfirmedCl = anchorConfirmed ? store.getRewardChainLength(chainAncestor) : -1;
        } catch (Exception e) {
            anchorConfirmed = false;
        }
        Sha256Hash cursor = startHash;
        java.util.Set<Sha256Hash> visited = new java.util.HashSet<>();
        while (cursor != null && visited.add(cursor)) {
            if (cursor.equals(chainAncestor)) {
                return true;
            }
            try {
                if (anchorConfirmed && anchorConfirmedCl >= 0 && store.getRewardConfirmed(cursor)) {
                    return store.getRewardChainLength(cursor) >= anchorConfirmedCl;
                }
                Block b = store.get(cursor);
                if (b == null || b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    return false;
                }
                net.bigtangle.core.RewardInfo ri = new net.bigtangle.core.RewardInfo()
                        .parseChecked(b.getTransactions().get(0).getData());
                if (ri == null) {
                    return false;
                }
                // At/below the anchor's height the anchor can no longer be met.
                if (anchorChainlength >= 0 && ri.getChainlength() <= anchorChainlength) {
                    return false;
                }
                cursor = ri.getPrevRewardHash();
            } catch (Exception e) {
                return false;
            }
        }
        return false;
    }

    /** Reward chainlength of a stored beacon, or -1 for genesis/unparseable. */
    private long rewardChainlengthOf(Sha256Hash hash, BlockStoreInterface store) {
        try {
            Block b = store.get(hash);
            if (b == null || b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return -1;
            }
            net.bigtangle.core.RewardInfo ri = new net.bigtangle.core.RewardInfo()
                    .parseChecked(b.getTransactions().get(0).getData());
            return ri != null ? ri.getChainlength() : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    public void processSlot(long slot, Sha256Hash beaconHash,
            List<AttestationData> attestations, BlockStoreInterface store) throws Exception {
        if (beaconHash != null) {
            ensureCheckpoint(networkParameters.getEpochForSlot(slot), store);
        }
        for (AttestationData att : attestations) {
            processVote(att, store);
        }
    }

    public void processVote(AttestationData att, BlockStoreInterface store) throws Exception {
        if (att.getValidatorPubkey() == null) {
            return;
        }
        String vkey = Utils.HEX.encode(att.getValidatorPubkey());

        // Cheap rejection FIRST: unknown/slashed/not-yet-active pubkeys are
        // dropped before any expensive work, so the endpoint cannot be spammed
        // with random-key garbage that forces a PQ/BLS signature verification
        // per request (DoS cost bound).
        if (stakeService.getEffectiveStake(att.getValidatorPubkey(), store) <= 0) {
            log.warn("Rejecting attestation from non-validator pubkey={} slot={}", vkey, att.getSlot());
            return;
        }

        // Authenticate the attestation before it influences any state.
        if (!verifyAttestation(att)) {
            log.warn("Rejecting unauthenticated attestation from pubkey={} slot={}", vkey, att.getSlot());
            return;
        }

        // Sanity: the vote's epoch must be its slot's own epoch (honest votes
        // always satisfy this), and far-future targets are rejected — otherwise
        // a validator could inflate per-epoch vote records with arbitrary
        // epochs. The TARGET epoch may legitimately be older than the slot's
        // epoch (a late vote still counts toward its target, like Ethereum's
        // attestation inclusion window).
        if (att.getEpoch() != networkParameters.getEpochForSlot(att.getSlot())) {
            log.warn("Rejecting attestation with inconsistent epoch from pubkey={} slot={} epoch={}",
                    vkey, att.getSlot(), att.getEpoch());
            return;
        }
        // The wall epoch uses the bounded clock-skew upper bound: a node whose
        // clock is behind by up to maxClockSkewMs must not reject attestations
        // for the REAL current epoch as "far future".
        long wallEpoch = SlotService.epochAt(System.currentTimeMillis() + maxClockSkewMs(), slotIntervalMs,
                networkParameters.getSlotsPerEpoch());
        if (att.getTargetEpoch() > wallEpoch + 1) {
            log.warn("Rejecting far-future attestation from pubkey={} slot={} (wall epoch {})",
                    vkey, att.getSlot(), wallEpoch);
            return;
        }

        // Reject votes targeting checkpoints BELOW the justified checkpoint:
        // those targets are already superseded and can never contribute to
        // quorum. A fixed chain-epoch-relative bound must NOT be used here:
        // once validators' chain epochs diverge (a lagging/wedged validator),
        // a fixed lookback permanently locks the laggard's votes out of every
        // healthy node, starves fork choice of weight, and removes the only
        // path back to a common epoch — an unrecoverable liveness trap.
        // Votes for older (but ≥ justified) targets still count toward their
        // target epoch's checkpoint, so they are accepted and naturally expire.
        long justifiedEpochFloor = 0;
        Checkpoint justifiedNow = getJustifiedCheckpoint();
        if (justifiedNow != null) {
            justifiedEpochFloor = justifiedNow.epoch;
        }
        if (att.getTargetEpoch() < justifiedEpochFloor) {
            log.warn("Rejecting below-justified attestation from pubkey={} slot={} target={} (justified epoch {})",
                    vkey, att.getSlot(), att.getTargetEpoch(), justifiedEpochFloor);
            return;
        }

        // Only a genuine double vote (two different heads for the same slot)
        // or a surround vote slashes. The slash is proposed as a consensus
        // BLOCKTYPE_SLASHING block (validated + applied by every node), never
        // by directly mutating local UTXO state.
        AttestationData evidence = slashingService.checkDoubleVote(att);
        if (evidence == null) {
            evidence = slashingService.checkSurroundVote(att);
        }
        if (evidence != null) {
            log.warn("Slashing: slashable vote by pubkey={} slot={}", vkey, att.getSlot());
            // Discard the equivocating validator from fork choice (PR #2845).
            ghostService.markEquivocating(att.getValidatorPubkey());
            // Propose the slashing block ONCE per equivocating pubkey: every
            // node that observes both conflicting votes would otherwise build
            // its own SLASHING block on its local head, forking the reward
            // chain N ways per event. Application is idempotent either way;
            // this only avoids the duplicate-proposal noise.
            if (slashingReported.add(vkey)) {
                stakeService.submitSlashing(evidence, att, store);
            } else {
                log.debug("Slashing evidence for pubkey={} already reported", vkey);
            }
            return;
        }

        // FFG double vote: TWO DIFFERENT target checkpoints for the SAME target
        // epoch. The slashing forms above only cover same-slot head conflicts
        // (the same-target-epoch and surround forms are disabled in
        // SlashingService because honest transient boundary targets can differ),
        // so a validator re-signing a different epoch boundary passes the
        // slashing gate untouched — and on the 2026-10-02 epoch-2528 race every
        // branch then counted its conflicting votes as a supermajority for its
        // own hash, certifying two siblings at once. Detect at receive time and
        // mark the validator out of fork choice and finality counting. This
        // runs BEFORE the stale/duplicate guard below: a later conflicting vote
        // must not be dropped as "stale" before the conflict is recorded, and
        // the vote itself is still recorded afterwards (the attestation rows are
        // the slashing evidence an operator needs).
        if (noteVoteTarget(att.getTargetEpoch(), vkey, att.getTargetCheckpoint(), store)) {
            ghostService.markEquivocating(att.getValidatorPubkey());
        }

        // Ignore stale/duplicate votes; the latest vote is the highest slot seen.
        Long lastSlot = latestVotes.get(vkey);
        if (lastSlot != null && att.getSlot() <= lastSlot) {
            return;
        }

        latestVotes.put(vkey, att.getSlot());
        latestVoteBeacons.put(vkey, att.getBeaconBlockHash());
        latestVoteSources.put(vkey, att.getSourceCheckpoint() != null ? att.getSourceCheckpoint() : Sha256Hash.ZERO_HASH);
        latestVoteTargets.put(vkey, att.getTargetCheckpoint() != null ? att.getTargetCheckpoint() : Sha256Hash.ZERO_HASH);

        // Per-epoch record: the vote keeps counting toward its target epoch's
        // checkpoint even after this validator votes in later epochs.
        epochVoteTargets.computeIfAbsent(vkey, k -> new ConcurrentHashMap<>()).put(att.getTargetEpoch(),
                att.getTargetCheckpoint() != null ? att.getTargetCheckpoint() : Sha256Hash.ZERO_HASH);
        epochVoteSources.computeIfAbsent(vkey, k -> new ConcurrentHashMap<>()).put(att.getTargetEpoch(),
                att.getSourceCheckpoint() != null ? att.getSourceCheckpoint() : Sha256Hash.ZERO_HASH);

        // ghostService.processAttestation also persists the vote (LMD: one row
        // per validator) — no separate save here.
        ghostService.processAttestation(att, store);

        store.savePosState("casper", "vote_" + vkey,
                java.math.BigInteger.valueOf(att.getSlot()).toByteArray());
        if (att.getSourceCheckpoint() != null) {
            store.savePosState("casper", "src_" + vkey, att.getSourceCheckpoint().getBytes());
        }
        if (att.getTargetCheckpoint() != null) {
            store.savePosState("casper", "tgt_" + vkey, att.getTargetCheckpoint().getBytes());
        }
        if (att.getBeaconBlockHash() != null) {
            store.savePosState("casper", "beacon_" + vkey, att.getBeaconBlockHash().getBytes());
        }
        persistEpochVotes(vkey, store);
        persistFullAttestation(att, store);

        // Kafka is the reliable vote transport (the gossip HTTP path proved
        // lossy under load — see AttestationStreamHandler). Relaying every
        // first-seen vote via HTTP on TOP of kafka triple-delivered each
        // attestation: receivers paid HTTP parse + BLS verify + DB writes
        // per redundant copy, dominating CPU at ~0 useful blocks/min.
        if (!serverConfiguration.getRunKafkaStream()) {
            gossipService.broadcastAttestation(att);
        }
    }

    /** Persists the validator's per-epoch vote window (epochs below the finality floor are dropped). */
    private void persistEpochVotes(String vkey, BlockStoreInterface store) {
        try {
            Checkpoint fin = getLastFinalizedCheckpoint(store);
            long floor = fin != null ? fin.epoch - 1 : 0;
            ConcurrentHashMap<Long, Sha256Hash> tgts = epochVoteTargets.get(vkey);
            ConcurrentHashMap<Long, Sha256Hash> srcs = epochVoteSources.get(vkey);
            StringBuilder sb = new StringBuilder();
            if (tgts != null) {
                for (Map.Entry<Long, Sha256Hash> en : tgts.entrySet()) {
                    if (en.getKey() < floor) {
                        continue;
                    }
                    Sha256Hash src = srcs != null ? srcs.get(en.getKey()) : null;
                    sb.append(en.getKey()).append(':').append(en.getValue().toString()).append(':')
                            .append(src != null ? src.toString() : Sha256Hash.ZERO_HASH.toString()).append(';');
                }
            }
            store.savePosState("casper", "evotes_" + vkey, sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.debug("Failed to persist epoch votes", e);
        }
    }

    /** Drops per-epoch vote records that can no longer influence justification/finalization. */
    private void pruneEpochVotes(long finalizedEpoch, BlockStoreInterface store) {
        long floor = finalizedEpoch - 1; // one epoch of slack
        for (ConcurrentHashMap<Long, Sha256Hash> m : epochVoteTargets.values()) {
            m.keySet().removeIf(e -> e < floor);
        }
        for (ConcurrentHashMap<Long, Sha256Hash> m : epochVoteSources.values()) {
            m.keySet().removeIf(e -> e < floor);
        }
        pruneEquivocationState(floor, store);
    }

    /**
     * Bounds the per-epoch vote maps against growth during finality stalls: any
     * vote whose target epoch is older than {@code currentEpoch} minus the
     * inactivity-leak window (plus slack) can no longer contribute to a live
     * checkpoint, so it is dropped. Runs unconditionally at each checkpoint
     * evaluation, independent of whether finality actually advances.
     */
    private void pruneStaleEpochVotes(long currentEpoch, BlockStoreInterface store) {
        long floor = currentEpoch - INACTIVITY_WINDOW_EPOCHS - 1;
        for (ConcurrentHashMap<Long, Sha256Hash> m : epochVoteTargets.values()) {
            m.keySet().removeIf(e -> e < floor);
        }
        for (ConcurrentHashMap<Long, Sha256Hash> m : epochVoteSources.values()) {
            m.keySet().removeIf(e -> e < floor);
        }
        pruneEquivocationState(floor, store);
    }

    // ---- FFG equivocation: detection, durable markers, exclusion -----------

    /** Durable key for a per-(epoch, validator) equivocation marker. */
    static String equivocatorKey(long epoch, String vkey) {
        return "eq_" + String.format("%010d", epoch) + "_" + vkey;
    }

    /** Clears the whole equivocation registry (idempotent reload + test isolation). */
    static void resetEquivocationState() {
        SEEN_VOTE_TARGETS.clear();
        EQUIVOCATORS.clear();
        EQ_STORE_LOADED.clear();
        EQ_LOGGED_EPOCHS.clear();
    }

    /**
     * Records a vote target for (epoch, validator). Returns {@code true} when
     * this vote is (or repeats) evidence of FFG equivocation: a second distinct
     * NON-ZERO target checkpoint for the same target epoch, or a validator
     * already condemned by a durable marker (e.g. detected before a restart).
     * Null/zero targets are malformed and never count as evidence.
     *
     * <p>The first detection persists {@code eq_<epoch>_<pubkey>} under the
     * {@code casper} service so exclusion survives restarts, and logs once.
     * Callers (receive path and chain walk) then drop the validator out of
     * fork choice ({@code ghostService.markEquivocating}) and out of every
     * justification/finalization count ({@link #isEquivocator}).
     */
    static boolean noteVoteTarget(long epoch, String vkey, Sha256Hash target,
            BlockStoreInterface store) {
        if (vkey == null || target == null || Sha256Hash.ZERO_HASH.equals(target)) {
            return false;
        }
        if (!EQ_STORE_LOADED.contains(epoch)) {
            loadPersistedEquivocators(epoch, store);
        }
        Map<String, Set<Sha256Hash>> seen =
                SEEN_VOTE_TARGETS.computeIfAbsent(epoch, k -> new ConcurrentHashMap<>());
        Set<Sha256Hash> targets = seen.computeIfAbsent(vkey, k -> ConcurrentHashMap.newKeySet());
        targets.add(target);
        if (targets.size() < 2) {
            // First target seen for this epoch — but a marker persisted before a
            // restart may already condemn this validator: its vote is evidence
            // of a conflict this in-memory view cannot see.
            return isEquivocator(epoch, vkey, store);
        }
        Set<String> eqs = EQUIVOCATORS.computeIfAbsent(epoch, k -> ConcurrentHashMap.newKeySet());
        if (eqs.add(vkey)) {
            try {
                if (store != null) {
                    store.savePosState("casper", equivocatorKey(epoch, vkey),
                            targets.toString().getBytes(StandardCharsets.UTF_8));
                }
            } catch (Exception e) {
                // In-memory exclusion still applies; the marker is retried on the
                // next conflicting vote and reloaded from peers' evidence via the
                // chain walk. Losing it only weakens restart persistence locally.
                log.warn("Failed to persist equivocation marker for epoch {} pubkey={}",
                        epoch, vkey, e);
            }
            log.error("EQUIVOCATION: pubkey={} signed {} conflicting target checkpoints "
                    + "for epoch {} {} — excluded from justification/finalization counting",
                    vkey, targets.size(), epoch, targets);
        }
        return true;
    }

    /** The equivocators for {@code epoch}, loading durable markers lazily once. */
    static Set<String> equivocatorsForEpoch(long epoch, BlockStoreInterface store) {
        if (!EQ_STORE_LOADED.contains(epoch)) {
            loadPersistedEquivocators(epoch, store);
        }
        Set<String> eqs = EQUIVOCATORS.get(epoch);
        return eqs == null ? java.util.Collections.emptySet() : eqs;
    }

    /** Whether this validator signed conflicting targets for {@code epoch}. */
    static boolean isEquivocator(long epoch, String vkey, BlockStoreInterface store) {
        return vkey != null && equivocatorsForEpoch(epoch, store).contains(vkey);
    }

    /** One-time (per epoch) lazy load of durable {@code eq_<epoch>_*} markers. */
    private static void loadPersistedEquivocators(long epoch, BlockStoreInterface store) {
        if (store == null) {
            return; // nothing to load; keep pending so a later store resolves it
        }
        try {
            Map<String, byte[]> rows =
                    store.getPosStateByServicePrefix("casper", equivocatorKey(epoch, ""));
            if (rows != null && !rows.isEmpty()) {
                Set<String> eqs = EQUIVOCATORS.computeIfAbsent(epoch, k -> ConcurrentHashMap.newKeySet());
                for (String key : rows.keySet()) {
                    int sep = key.indexOf('_', 3);
                    if (key.startsWith("eq_") && sep > 0 && sep + 1 < key.length()) {
                        eqs.add(key.substring(sep + 1));
                    }
                }
            }
            EQ_STORE_LOADED.add(epoch);
        } catch (Exception e) {
            // Leave EQ_STORE_LOADED unset so the load is retried: silently
            // counting an equivocator because a read failed would recreate the
            // dual-certificate bug this guard exists to prevent.
            log.warn("Failed to load persisted equivocation markers for epoch {}", epoch, e);
        }
    }

    /**
     * Bounds the equivocation registry with the same floor the per-epoch vote
     * maps use: markers below the floor can no longer influence a live
     * checkpoint (counting only evaluates epochs at/above it), so the
     * in-memory registries and the durable {@code eq_} rows drop together.
     */
    private static void pruneEquivocationState(long floor, BlockStoreInterface store) {
        SEEN_VOTE_TARGETS.keySet().removeIf(e -> e < floor);
        EQUIVOCATORS.keySet().removeIf(e -> e < floor);
        EQ_STORE_LOADED.removeIf(e -> e < floor);
        EQ_LOGGED_EPOCHS.removeIf(e -> e < floor);
        if (store == null || floor <= 0) {
            return;
        }
        try {
            store.deletePosStateByServiceKeyRange("casper",
                    equivocatorKey(0, ""), equivocatorKey(floor, ""));
        } catch (Exception e) {
            log.debug("Failed to prune equivocation markers below epoch {}", floor, e);
        }
    }

    /** Verifies the attestation signature against the declared validator pubkey. */
    public boolean verifyAttestation(AttestationData att) {
        return att != null && att.authentic(networkParameters);
    }

    /** Chain policy for the static embedded-attestation walks; unset outside Spring (plain signature check). */
    private static volatile NetworkParameters attestationPolicy;

    @jakarta.annotation.PostConstruct
    void initAttestationPolicy() {
        attestationPolicy = networkParameters;
    }

    static boolean authentic(AttestationData att) {
        NetworkParameters p = attestationPolicy;
        return p != null ? att.authentic(p) : att.verifySignature();
    }

    /**
     * Whether on-chain embedded attestations are the source of truth for
     * justification/fork-choice. A HARD height gate (not a "non-empty" heuristic):
     * at/above {@code POS_BEACON_SLOTDATA_ACTIVATION} votes are read from the
     * embedded chain set; below it the gossip view is used. This makes the fork
     * transition deterministic — every node on the same chain height uses the
     * same source.
     */
    public static boolean onChainAttestationActive(BlockStoreInterface store) {
        try {
            TXReward tip = store.getMaxConfirmedReward();
            return tip != null && tip.getChainLength() >= NetworkParameters.posAttestationActivation();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Deterministic root over an (unordered) set of attestations: sorts by
     * message hash and hashes the concatenation. The same set yields the same
     * root on every node — the inclusion commitment the proposer signs.
     */
    public static Sha256Hash computeAttestationRoot(List<AttestationData> attestations) {
        if (attestations == null || attestations.isEmpty()) {
            return Sha256Hash.ZERO_HASH;
        }
        List<AttestationData> sorted = new ArrayList<>(attestations);
        sorted.sort(Comparator.comparing(a -> a.getMessageHash().toString()));
        java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
        for (AttestationData a : sorted) {
            baos.write(a.getMessageHash().getBytes(), 0, 32);
        }
        return Sha256Hash.of(baos.toByteArray());
    }

    /**
     * Zero-padded slot in the pos_state attestation key so lexicographic key
     * order matches slot order. This lets the epoch prune delete the stale range
     * in a single statement and keeps the per-slot prefix read exact.
     */
    static String attestationKey(long slot, byte[] validatorPubkey) {
        return "att_" + String.format("%020d", slot) + "_" + Utils.HEX.encode(validatorPubkey);
    }

    /**
     * Upper bound on attestations a proposer embeds in one beacon. Bounds beacon
     * size (each attestation is a signed JSON payload) until BLS aggregation
     * lands; with one vote per validator per slot it only binds above ~1k
     * validators. Selection is deterministic (newest slots first, pubkey
     * tie-break) so the commitment root always matches the embedded set.
     */
    public static final int MAX_ATTESTATIONS_PER_BEACON = 1024;

    /** The newest {@link #MAX_ATTESTATIONS_PER_BEACON} attestations, deterministically selected. */
    static List<AttestationData> capAttestations(List<AttestationData> attestations) {
        if (attestations == null || attestations.size() <= MAX_ATTESTATIONS_PER_BEACON) {
            return attestations;
        }
        List<AttestationData> sorted = new ArrayList<>(attestations);
        sorted.sort(Comparator.comparingLong(AttestationData::getSlot)
                .thenComparing(a -> Utils.HEX.encode(a.getValidatorPubkey())));
        return new ArrayList<>(sorted.subList(sorted.size() - MAX_ATTESTATIONS_PER_BEACON, sorted.size()));
    }

    /** Persists the full (signed) attestation so it can be committed into the beacon. */
    private void persistFullAttestation(AttestationData att, BlockStoreInterface store) {
        try {
            byte[] json = net.bigtangle.utils.Json.jsonmapper().writeValueAsBytes(att);
            store.savePosState("attestation",
                    attestationKey(att.getSlot(), att.getValidatorPubkey()), json);
        } catch (Exception e) {
            log.debug("Failed to persist full attestation for slot {}", att.getSlot(), e);
        }
    }

    /**
     * Carry-forward window for attestation embedding: a vote is offered to
     * EVERY proposer for this many slots after it was cast, not just to the
     * proposer of the same slot. The old same-slot-only rule made embedding a
     * lottery — the single proposer of slot N had to observe the vote BEFORE
     * building, otherwise the vote never entered ANY beacon, leaving early
     * confirmed history without embedded attestations. That starved both
     * justification (0-weight checkpoints) and bootstrap-fork reconciliation
     * (branch walks found no votes to compare).
     */
    public static final long EMBED_CARRY_SLOTS = 32;
    /** Upper bound on embedded attestations per beacon (payload safety). */
    public static final int EMBED_MAX_ATTESTATIONS = 256;

    /** The full (signed) attestations persisted for {@code slot} on this node. */
    private List<AttestationData> readAttestationsForSlot(long slot, BlockStoreInterface store) {
        List<AttestationData> list = new ArrayList<>();
        String prefix = "att_" + String.format("%020d", slot) + "_";
        try {
            // Prefix-scoped read: only this slot's attestations are loaded, so the
            // per-slot proposer path stays O(attestations of the slot) instead of
            // scanning the whole "attestation" service map.
            for (Map.Entry<String, byte[]> e : store.getPosStateByServicePrefix("attestation", prefix).entrySet()) {
                try {
                    AttestationData att = net.bigtangle.utils.Json.jsonmapper()
                            .readValue(e.getValue(), AttestationData.class);
                    if (att != null) {
                        list.add(att);
                    }
                } catch (Exception ex) {
                    // skip malformed entry
                }
            }
        } catch (Exception e) {
            log.debug("Failed to read attestations for slot {}", slot, e);
        }
        return list;
    }

    /**
     * Attestations to embed in the beacon proposed for {@code slot}: this
     * slot's votes plus the LATEST-per-validator vote from the trailing
     * {@link #EMBED_CARRY_SLOTS} window. Latest-wins per validator keeps the
     * set LMD-consistent (a later vote supersedes an earlier one from the same
     * validator) and bounded.
     */
    public List<AttestationData> getAttestationsForSlot(long slot, BlockStoreInterface store) {
        Map<String, AttestationData> latest = new java.util.LinkedHashMap<>();
        for (AttestationData att : readAttestationsForSlot(slot, store)) {
            latest.put(Utils.HEX.encode(att.getValidatorPubkey()), att);
        }
        long from = Math.max(0, slot - EMBED_CARRY_SLOTS);
        for (long s = slot - 1; s >= from && latest.size() < EMBED_MAX_ATTESTATIONS; s--) {
            for (AttestationData att : readAttestationsForSlot(s, store)) {
                String pk = Utils.HEX.encode(att.getValidatorPubkey());
                AttestationData existing = latest.get(pk);
                if (existing == null || att.getSlot() > existing.getSlot()) {
                    latest.put(pk, att);
                }
            }
        }
        return new ArrayList<>(latest.values());
    }

    /**
     * Drops votes already embedded in the reward chain ending at {@code parentBeacon}
     * (within the carry window), so a per-epoch vote is carried on chain once.
     */
    public List<AttestationData> notYetEmbedded(List<AttestationData> atts, Sha256Hash parentBeacon,
            BlockStoreInterface store) {
        if (atts == null || atts.isEmpty() || parentBeacon == null) {
            return atts;
        }
        Set<Sha256Hash> onChain = new HashSet<>();
        try {
            Sha256Hash cursor = parentBeacon;
            Set<Sha256Hash> visited = new HashSet<>();
            for (long n = 0; cursor != null && visited.add(cursor) && n < EMBED_CARRY_SLOTS; n++) {
                Block b = store.get(cursor);
                if (b == null || b.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                    break;
                }
                for (AttestationData a : embeddedAttestationsOf(b)) {
                    onChain.add(a.getMessageHash());
                }
                net.bigtangle.core.RewardInfo ri = new net.bigtangle.core.RewardInfo()
                        .parseChecked(b.getTransactions().get(0).getData());
                cursor = ri != null ? ri.getPrevRewardHash() : null;
            }
        } catch (Exception e) {
            log.debug("Failed to read embedded attestations below {}", parentBeacon, e);
        }
        List<AttestationData> out = new ArrayList<>(atts.size());
        for (AttestationData a : atts) {
            if (!onChain.contains(a.getMessageHash())) {
                out.add(a);
            }
        }
        return out;
    }

    /**
     * Bounds per-(validator, target-epoch) vote records during finality stalls:
     * votes whose target epoch is older than this window past the evaluated
     * epoch can no longer contribute to a live checkpoint, so they are pruned to
     * bound memory. NOTE: this is a bookkeeping bound only — justification
     * itself uses a pure 2/3-of-total-stake threshold, never this window.
     */
    public static final long INACTIVITY_WINDOW_EPOCHS = 8;

    /**
     * Bouncing-attack defense (Ethereum): a justified checkpoint may only switch
     * to a competing (non-descendant) chain during the first this-many slots of
     * an epoch; afterwards it must descend from the current justified checkpoint.
     * Canonical value: 8 slots = 25 % of a 32-slot epoch. DERIVED per network
     * ({@link #safeSlotsToUpdateJustified(long)}) so shorter epochs keep the
     * same fraction of the epoch open for a switch — with a hardcoded slot
     * count, slotsPerEpoch &lt; 8 would leave the window permanently open and
     * silently disable the defense.
     */
    public static final long SAFE_SLOTS_TO_UPDATE_JUSTIFIED = 8;

    /** The epoch length every slot-normalized constant is defined against. */
    public static final long CANONICAL_SLOTS_PER_EPOCH = 32L;

    /** Per-network switch window: 25 % of an epoch, at least one slot. */
    public static long safeSlotsToUpdateJustified(long slotsPerEpoch) {
        return Math.max(1, slotsPerEpoch / 4);
    }

    /**
     * Chain-read lookback (slots) for on-chain embedded attestations: 10 epochs
     * covers the inactivity window (8) plus the 2-epoch reward lookback. Must be
     * longer than the reward-chain horizon — the attestation read needs to reach
     * further back than {@code CHAINLENGTH_CUTOFF}.
     */
    /**
     * Attestation inclusion lookback, in EPOCHS (10 at 32-slot epochs = 320
     * slots). Slots are derived per network ({@code lookbackEpochs ×
     * slotsPerEpoch}) so shorter-epoch networks keep the same wall-history
     * window semantics.
     */
    public static final int ATTESTATION_LOOKBACK_EPOCHS = 10;

    /**
     * The inactivity leak (Ethereum): when the chain fails to finalize for more
     * than the derived threshold, validators that stopped voting have their
     * effective weight drained so the remaining online stake regains 2/3 and
     * finality resumes. The leak is a pure function of CHAIN state (on-chain
     * embedded attestations + finality delay), never the node's local vote
     * view.
     *
     * <p>Epoch-length safe: the tolerance is canonicalized in SLOTS
     * ({@link #INACTIVITY_PENALTY_THRESHOLD_SLOTS} = 4 × 32 epochs), so the
     * wall-time grace period does not shrink when epochs do. At 4-slot epochs
     * a hardcoded 4-epoch threshold would start draining offline stake after
     * ~96 s of stall — an outage punishing validators instead of the attacker.
     */
    public static final long INACTIVITY_PENALTY_THRESHOLD_SLOTS = 128L;
    /** Quadratic-drain divisor for the leak (Ethereum's inactivity score analog). */
    public static final long INACTIVITY_LEAK_DIVISOR = 64;
    /** pos_state service namespace for the real inactivity leak bookkeeping. */
    public static final String LEAK_SERVICE = "leak";

    /**
     * Per-network leak tolerance in epochs, preserving the canonical 128-slot
     * (≈ 25.6 min at 12 s) grace: 32-slot epochs → 4, 8-slot → 16, 4-slot → 32.
     */
    public static long inactivityPenaltyThresholdEpochs(long slotsPerEpoch) {
        return Math.max(4, Math.ceilDiv(INACTIVITY_PENALTY_THRESHOLD_SLOTS, slotsPerEpoch));
    }

    /**
     * The 2/3 justification threshold over the TOTAL active stake — Ethereum's
     * rule. It is a pure function of chain state, never the node's local vote
     * view, so every node that applied the same chain derives the identical
     * threshold and cannot disagree on justification.
     */
    private BigInteger justificationThreshold(BigInteger totalStake) {
        return totalStake.multiply(BigInteger.valueOf(2)).divide(BigInteger.valueOf(3));
    }

    /**
     * Bouncing-attack defense: a justified checkpoint may only switch to a
     * competing (non-descendant) chain during the first
     * {@link #SAFE_SLOTS_TO_UPDATE_JUSTIFIED} slots of the current epoch; after
     * that it must descend from the current justified checkpoint (same chain).
     */
    private boolean canSwitchJustification(Checkpoint target, Checkpoint source, BlockStoreInterface store) {
        if (!onChainAttestationActive(store)) {
            return true; // pre-fork: checkpoints may be synthetic (bootstrap/tests)
        }
        // The safe window uses the EARLIEST plausible wall-clock time (now minus
        // the bounded skew): a node whose clock is ahead must not think the
        // window already closed and refuse a switch the rest of the network
        // allows — fail-safe on the permissive side.
        long earliestNow = System.currentTimeMillis() - maxClockSkewMs();
        if (SlotService.currentSlotInEpoch(earliestNow, slotIntervalMs, networkParameters.getSlotsPerEpoch())
                < safeSlotsToUpdateJustified(networkParameters.getSlotsPerEpoch())) {
            return true;
        }
        try {
            return descendsFrom(target.blockHash, source.blockHash, store);
        } catch (Exception e) {
            log.debug("Justification descent check failed: {}", e.getMessage());
            return true; // fail-open on resolution errors (avoid liveness stall)
        }
    }

    /**
     * Total active stake for the justification denominator at {@code epoch}.
     * Sums the effective balances of the validators active as of that epoch.
     * The REAL inactivity leak ({@link #applyInactivityLeak}) has already
     * reduced the stake.amount of non-voters at each epoch boundary, so this
     * sum shrinks naturally when finality stalls — the online majority regains
     * 2/3 of the reduced total and finality resumes. Fully deterministic —
     * derived from chain state only.
     */
    private BigInteger leakedTotalStake(BlockStoreInterface store, long epoch) {
        try {
            List<StakeRecord> active = store.getActiveStakeDeposits(epoch);
            BigInteger total = BigInteger.ZERO;
            for (StakeRecord v : active) {
                total = total.add(StakeService.effectiveBalance(v));
            }
            return total;
        } catch (Exception e) {
            log.debug("Failed to compute leaked total stake", e);
            return BigInteger.ZERO;
        }
    }

    /**
     * REAL inactivity leak: when finality is stalled past the threshold, each
     * active validator that did NOT attest the just-ended epoch has its ACTUAL
     * bonded balance reduced quadratically (stake.amount * 64 / (64 + delay^2)),
     * applied deterministically at the epoch boundary (the first beacon of the
     * following epoch confirms). This is a real balance bleed — not a virtual
     * denominator drain — so leaked validators' weight, rewards and withdrawn
     * bond all shrink. Reorg-aware: the reductions are keyed to the boundary
     * beacon and reverted by {@link #revertInactivityLeak} on unconfirm.
     *
     * <p>Only runs post-fork ({@link #onChainAttestationActive}), where the
     * voter set is the deterministic chain-read set. Pre-fork the vote view is
     * not chain-authoritative, so no balance is destroyed.
     */
    public void applyInactivityLeak(long epoch, Block boundaryBeacon, BlockStoreInterface store) {
        if (boundaryBeacon == null) {
            return;
        }
        try {
            // Idempotent: this boundary beacon has already applied its leak.
            String appliedKey = "applied_" + boundaryBeacon.getHashAsString();
            if (store.getPosState(LEAK_SERVICE, appliedKey) != null) {
                return;
            }
            Set<String> voters = votersForEpoch(epoch, store, networkParameters.getSlotsPerEpoch());
            if (voters == null) {
                return; // pre-fork — no chain-authoritative voter set
            }
            Checkpoint fin = getLastFinalizedCheckpoint(store);
            long delay = fin != null ? epoch - fin.epoch : 0;
            long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
            if (delay <= inactivityPenaltyThresholdEpochs(slotsPerEpoch)) {
                store.savePosState(LEAK_SERVICE, appliedKey, new byte[] { 1 });
                return; // no leak while finality is healthy
            }
            // Normalize the delay to canonical 32-slot epochs so the quadratic
            // drain keeps its wall-time shape at any epoch length (a hardcoded
            // delay^2 would drain 4× faster per wall-minute at 8-slot epochs).
            long delayCanonical = delay * slotsPerEpoch / CANONICAL_SLOTS_PER_EPOCH;
            long div = INACTIVITY_LEAK_DIVISOR + delayCanonical * delayCanonical;
            for (StakeRecord v : store.getActiveStakeDeposits(epoch)) {
                if (voters.contains(Utils.HEX.encode(v.getPubkey()))) {
                    continue;
                }
                // Record the pre-leak balance for reorg revert, then reduce it.
                store.savePosState(LEAK_SERVICE,
                        "pre_" + boundaryBeacon.getHashAsString() + "_" + Utils.HEX.encode(v.getPubkey()),
                        v.getAmount().toByteArray());
                BigInteger reduced = v.getAmount()
                        .multiply(BigInteger.valueOf(INACTIVITY_LEAK_DIVISOR))
                        .divide(BigInteger.valueOf(div));
                if (reduced.compareTo(v.getAmount()) >= 0) {
                    continue; // no reduction — nothing to record
                }
                store.updateStakeDepositAmount(v.getPubkey(), reduced.longValue(),
                        v.getBlockHash(), v.getTxHash(), v.getActivatedEpoch());
                log.info("Inactivity leak: epoch={} reduced stake of {} {} -> {}",
                        epoch, Utils.HEX.encode(v.getPubkey()), v.getAmount(), reduced);
            }
            store.savePosState(LEAK_SERVICE, appliedKey, new byte[] { 1 });
        } catch (Exception e) {
            log.debug("Inactivity leak application failed for epoch {} beacon {}: {}",
                    epoch, boundaryBeacon.getHashAsString(), e.getMessage());
        }
    }

    /**
     * Reverts the inactivity leak applied by a boundary beacon that was
     * unconfirmed: restores each leaked validator's pre-leak balance. Idempotent
     * — a beacon that never applied a leak has nothing to revert.
     */
    public void revertInactivityLeak(Block boundaryBeacon, BlockStoreInterface store) {
        if (boundaryBeacon == null) {
            return;
        }
        try {
            String appliedKey = "applied_" + boundaryBeacon.getHashAsString();
            if (store.getPosState(LEAK_SERVICE, appliedKey) == null) {
                return;
            }
            String prefix = "pre_" + boundaryBeacon.getHashAsString() + "_";
            // Prefix-scoped read: only THIS boundary beacon's pre-leak rows are
            // loaded, not the whole leak namespace (every other boundary's
            // records stay untouched on disk).
            for (Map.Entry<String, byte[]> e : store.getPosStateByServicePrefix(LEAK_SERVICE, prefix).entrySet()) {
                byte[] pubkey = Utils.HEX.decode(e.getKey().substring(prefix.length()));
                BigInteger pre = new BigInteger(e.getValue());
                StakeRecord v = store.getStakeDeposit(pubkey);
                if (v != null) {
                    store.updateStakeDepositAmount(pubkey, pre.longValue(),
                            v.getBlockHash(), v.getTxHash(), v.getActivatedEpoch());
                }
                store.deletePosState(LEAK_SERVICE, e.getKey());
            }
            store.deletePosState(LEAK_SERVICE, appliedKey);
            log.info("Reorg: reverted inactivity leak for beacon {}",
                    boundaryBeacon.getHashAsString());
        } catch (Exception e) {
            log.debug("Inactivity leak revert failed for beacon {}: {}",
                    boundaryBeacon.getHashAsString(), e.getMessage());
        }
    }

    /** Pubkeys (hex) that attested the given target epoch, from on-chain embedded
     *  attestations. Returns {@code null} pre-fork (below the activation height),
     *  which callers treat as "reward all active validators". Deterministic
     *  post-fork — the basis for per-attestation rewards.
     */
    public static Set<String> votersForEpoch(long epoch, BlockStoreInterface store, long slotsPerEpoch) {
        if (!onChainAttestationActive(store)) {
            return null;
        }
        Set<String> voters = new HashSet<>();
        for (AttestationData att : includedAttestations(store, slotsPerEpoch).values()) {
            if (att.getTargetEpoch() == epoch) {
                voters.add(Utils.HEX.encode(att.getValidatorPubkey()));
            }
        }
        return voters;
    }

    public void finalizeCheckpoint(long epoch, BlockStoreInterface store) throws Exception {
        if (epoch < 0) {
            return;
        }
        // Bounded vote history: even when finality is stalled, prune per-epoch
        // vote records that can no longer influence justification/finalization.
        // The reference is the CHAIN epoch being evaluated (which advances every
        // epoch even without finality), never the wall clock — a node's clock can
        // be far ahead of the chain. The inactivity-leak window is
        // INACTIVITY_WINDOW_EPOCHS, so votes for epochs older than epoch - window
        // - slack are beyond the reach of any live checkpoint; without this, a
        // long stall would grow epochVoteTargets/epochVoteSources without bound.
        pruneStaleEpochVotes(epoch, store);
        // Chain-derived creation: any node (including non-proposing relays)
        // derives the checkpoint from confirmed chain state. Returning early on
        // a missing local entry would mean finality only advances on proposer
        // nodes.
        Checkpoint target = ensureCheckpoint(epoch, store);
        if (target == null || checkpoints.get(epoch) != target) {
            // Missing, or TRANSIENT (the epoch boundary is not yet confirmed
            // locally): justifying/finalizing a transient checkpoint would
            // persist a checkpoint whose hash is the current confirmed head
            // instead of the epoch boundary.
            return;
        }
        // On-chain attestations are the source of truth only above the
        // activation height; below it (bootstrap/young chain, tests) checkpoints
        // are synthetic by construction and cannot be "confirmed" in the reward
        // chain — the same pre-fork allowance canSwitchJustification documents.
        boolean onChain = onChainAttestationActive(store);
        Checkpoint finalizedAnchor = getLastFinalizedCheckpoint();
        if (onChain && finalizedAnchor != null && finalizedAnchor.epoch > 0
            && !store.getRewardConfirmed(finalizedAnchor.blockHash)) {
            log.error("Refusing finalization: finalized checkpoint epoch={} hash={} is not confirmed",
                finalizedAnchor.epoch, finalizedAnchor.blockHash);
            return;
        }
        // FINALITY MUST BE ANCHORED ON THIS NODE'S OWN CHAIN: never justify or
        // finalize a checkpoint whose block is not confirmed. ensureCheckpoint
        // derives (and repairs) boundaries from the confirmed chain, but a
        // cached boundary sibling can survive a race when its epoch is no
        // longer derivable here (lagging tip) — and the historical votes that
        // endorsed the sibling are still readable, so without this refusal the
        // supermajority would finalize an off-chain anchor that no later chain
        // descends from, permanently. Epoch 0 (genesis) is the root of trust.
        if (onChain && epoch > 0 && notOnConfirmedChain(store, target.blockHash)) {
            log.warn("Checkpoint epoch={} block={} is not on the confirmed chain; "
                    + "skipping justification/finalization", epoch, target.blockHash);
            return;
        }
        ensureCheckpoint(epoch - 1, store);
        Checkpoint parent = checkpoints.get(epoch - 1);

        // One chain-read inclusion set per evaluation: justification and both
        // finalization rules read the same confirmed tip, so the 320-slot walk
        // must not repeat per vote sum (memoized per tip — see
        // {@link #includedAttestations}).
        Map<String, AttestationData> included = onChain
                ? includedAttestations(store, networkParameters.getSlotsPerEpoch()) : null;

        // Fail-closed visibility: equivocating validators never count toward
        // any vote sum below, so an apparent supermajority resting on them
        // simply fails the 2/3 gate — but the operator must see WHY finality
        // refuses instead of an unexplained stake shortfall. Once per epoch.
        Set<String> excludedEquivocators = equivocatorsForEpoch(epoch, store);
        if (!excludedEquivocators.isEmpty() && EQ_LOGGED_EPOCHS.add(epoch)) {
            log.error("Finality EXCLUDES {} equivocating validator(s) at epoch {}: "
                    + "conflicting target votes cannot certify a checkpoint",
                    excludedEquivocators.size(), epoch);
        }

        BigInteger totalStake = leakedTotalStake(store, epoch);
        if (totalStake.compareTo(BigInteger.ZERO) <= 0) {
            return;
        }
        BigInteger twoThirds = justificationThreshold(totalStake);

        if (!target.justified) {
            // Store-aware source (on-chain mode): a justified checkpoint this
            // node no longer confirms is not a valid base for the next
            // justification step (descendsFrom would refuse it anyway — this
            // avoids the attempt). Bootstrap mode keeps the synthetic source.
            Checkpoint justifySource = onChain ? getJustifiedCheckpoint(store)
                    : getJustifiedCheckpoint();
            if (justifySource != null && justifySource.epoch < target.epoch) {
                // A vote for the target counts if it came from ANY justified
                // source, so an advancing justified checkpoint cannot orphan
                // pending votes. Counting is per (validator, target-epoch):
                // later votes in newer epochs never erase this epoch's votes.
                BigInteger votedStake = votedStakeFor(target, null, store, included);
                if (votedStake.compareTo(twoThirds) >= 0
                        && canSwitchJustification(target, justifySource, store)) {
                    target.justified = true;
                    log.info("Checkpoint justified: epoch={}, block={}, votedStake={}/{}",
                            epoch, target.blockHash, votedStake, totalStake);
                    persistCheckpoint(target, store);
                } else {
                    log.debug("Checkpoint not justified: epoch={}, votedStake={}/{} (need {})",
                            epoch, votedStake, totalStake, twoThirds);
                }
            }
        }

        // Finalization (Ethereum's rules, adapted):
        // (a) target justified + parent already finalized → the target finalizes.
        // (b) target justified + parent justified (not finalized) + a 2/3
        //     supermajority link parent→target → the PARENT finalizes (and the
        //     target via (a)). Rule (b) is what lets finality RESUME after an
        //     epoch that failed to justify: requiring an already-finalized
        //     direct parent alone would stall finalization forever after a
        //     single missed justification.
        if (target.justified && !target.finalized && parent != null && parent.finalized) {
            target.finalized = true;
            log.info("Checkpoint FINALIZED: epoch={}, block={}", epoch, target.blockHash);
            persistCheckpoint(target, store);
            pruneEpochVotes(target.epoch, store);
        }
        if (target.justified && parent != null && parent.justified && !parent.finalized) {
            BigInteger link = votedStakeFor(target, parent.blockHash, store, included);
            if (link.compareTo(twoThirds) >= 0) {
                parent.finalized = true;
                log.info("Checkpoint FINALIZED via consecutive-epoch link: epoch={}, block={}",
                        parent.epoch, parent.blockHash);
                persistCheckpoint(parent, store);
                pruneEpochVotes(parent.epoch, store);
                if (!target.finalized) {
                    target.finalized = true;
                    log.info("Checkpoint FINALIZED: epoch={}, block={}", epoch, target.blockHash);
                    persistCheckpoint(target, store);
                    pruneEpochVotes(target.epoch, store);
                }
            }
        }
    }

    private void persistCheckpoint(Checkpoint cp, BlockStoreInterface store) {
        String val = cp.blockHash.toString() + "," + cp.justified + "," + cp.finalized;
        if (store != null) {
            try {
                store.savePosState("casper", "ckpt_" + cp.epoch, val.getBytes(StandardCharsets.UTF_8));
                if (cp.finalized && cp.blockHash != null) {
                    persistFinalizedSelectionSeed(cp, store);
                }
            } catch (Exception e) {
                log.debug("Failed to persist checkpoint", e);
            }
        } else {
            // Store is only null during ensureCheckpoint creation; persist lazily
            // at the next store-bearing call (finalizeCheckpoint/processEpoch).
            log.debug("Checkpoint {} created (persist deferred)", cp.epoch);
        }
    }

    /**
     * Persists the FINALIZED checkpoint's block hash as the proposer-election
     * seed ({@code randao/fseed}, with its epoch in {@code randao/fsep}). Every
     * node finalizes the same checkpoint, so the seed is identical mesh-wide and
     * election no longer depends on the local tip — see
     * {@link net.bigtangle.server.service.RandaoService#selectionMixForSlot}.
     * Only advances to a HIGHER finalized epoch so a transient out-of-order
     * finalization cannot regress the seed.
     */
    private void persistFinalizedSelectionSeed(Checkpoint cp, BlockStoreInterface store) {
        try {
            long current = -1;
            byte[] cur = store.getPosState("randao",
                    RandaoService.FINALIZED_SELECTION_EPOCH_KEY);
            if (cur != null) {
                try {
                    current = Long.parseLong(new String(cur, StandardCharsets.UTF_8));
                } catch (NumberFormatException ignore) {
                    // treat as unset
                }
            }
            if (cp.epoch < current) {
                return;
            }
            store.savePosState("randao", RandaoService.FINALIZED_SELECTION_SEED_KEY,
                    cp.blockHash.getBytes());
            store.savePosState("randao", RandaoService.FINALIZED_SELECTION_EPOCH_KEY,
                    String.valueOf(cp.epoch).getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.debug("Failed to persist finalized selection seed at epoch {}", cp.epoch, e);
        }
    }

    /**
     * Drops cached and persisted checkpoints at/above {@code epoch} so they are
     * re-derived from the (possibly reorged) canonical chain. Called by the
     * confirm/unconfirm path when beacons at/above the epoch are reverted. The
     * genesis checkpoint (epoch 0) and any finalized checkpoint BELOW the reorg
     * point are left intact — the fork-choice rule never lets a reorg cross a
     * finalized checkpoint, so only non-finalized checkpoints need re-deriving.
     */
    public void invalidateCheckpointsFrom(long epoch, BlockStoreInterface store) {
        // FINALIZED checkpoints are the immutable anchor ("once finalized, never
        // reverted"); the fork-choice rule never lets a reorg cross one, so they
        // must survive an invalidation sweep even when the caller passes a low
        // epoch. Dropping them (the previous behaviour) let a sweep from epoch 1
        // wipe the whole checkpoint map down to genesis, collapsing the
        // justified/finalized anchor.
        java.util.Set<Long> finalized = new java.util.HashSet<>();
        checkpoints.forEach((e, cp) -> {
            if (cp.finalized) {
                finalized.add(e);
            }
        });
        checkpoints.keySet().removeIf(e -> e >= epoch && !finalized.contains(e));
        if (store != null) {
            try {
                for (String key : store.getPosStateKeysByServicePrefix("casper", "ckpt_")) {
                    if (!key.startsWith("ckpt_")) {
                        continue;
                    }
                    try {
                        long e = Long.parseLong(key.substring(5));
                        if (e >= epoch && !finalized.contains(e)) {
                            store.deletePosState("casper", key);
                        }
                    } catch (NumberFormatException ignore) {
                        // non-numeric key — leave it
                    }
                }
            } catch (Exception e) {
                log.debug("Failed to invalidate persisted checkpoints from epoch {}", epoch, e);
            }
        }
    }

    /**
     * Stake that has attested the target checkpoint. Counted from the ON-CHAIN
     * embedded attestations at/above the activation height; below it from the
     * node-local gossip vote view. When {@code requiredSource} is null the vote
     * counts from ANY justified source; when non-null only votes with exactly
     * that source count (used for the consecutive-epoch supermajority link that
     * finalizes the parent).
     *
     * <p>{@code included} is a precomputed chain-read inclusion set (from
     * {@link #collectIncludedAttestations}); callers that evaluate several
     * vote sums against the same confirmed tip pass it once so the 320-slot
     * chain walk runs a single time per evaluation. {@code null} = compute it.
     */
    private BigInteger votedStakeFor(Checkpoint target, Sha256Hash requiredSource,
            BlockStoreInterface store, Map<String, AttestationData> included) throws Exception {
        if (onChainAttestationActive(store)) {
            Map<String, AttestationData> inc = included != null ? included
                    : includedAttestations(store, networkParameters.getSlotsPerEpoch());
            return votedStakeFromChain(target, requiredSource, store, inc);
        }
        return votedStakeFromGossip(target, requiredSource, store);
    }

    // Memoized chain-read inclusion set, keyed by the confirmed tip hash. The
    // walk is a pure function of the confirmed chain (identical tip hash ⇒
    // identical ancestry ⇒ identical result), so one memoized walk per tip
    // serves every consumer in a confirm batch: finality vote sums, the
    // inactivity-leak voter set and the epoch-reward split each used to repeat
    // the ATTESTATION_LOOKBACK_SLOTS block walk independently.
    private static final Object INCLUDED_CACHE_LOCK = new Object();
    private static volatile Sha256Hash includedCacheTip;
    private static volatile long includedCacheLookback;
    private static volatile Map<String, AttestationData> includedCache = java.util.Collections.emptyMap();

    /**
     * {@link #collectIncludedAttestations} memoized per confirmed tip. Racy
     * recomputation is harmless (pure function), so reads stay lock-free.
     */
    static Map<String, AttestationData> includedAttestations(BlockStoreInterface store, long slotsPerEpoch) {
        Sha256Hash tip;
        try {
            TXReward t = store.getMaxConfirmedReward();
            tip = t != null ? t.getBlockHash() : null;
        } catch (Exception e) {
            return collectIncludedAttestations(store, slotsPerEpoch);
        }
        if (tip == null) {
            return new HashMap<>();
        }
        Map<String, AttestationData> cached = includedCache;
        if (tip.equals(includedCacheTip) && includedCacheLookback == slotsPerEpoch && cached != null) {
            return cached;
        }
        Map<String, AttestationData> fresh = collectIncludedAttestations(store, slotsPerEpoch);
        synchronized (INCLUDED_CACHE_LOCK) {
            includedCacheTip = tip;
            includedCacheLookback = slotsPerEpoch;
            includedCache = fresh;
        }
        return fresh;
    }

    /**
     * The latest ON-CHAIN embedded attestation per (validator, target-epoch),
     * walked from the confirmed tip back through the reward chain. This is the
     * deterministic inclusion set every node derives identically from the
     * confirmed chain — the source of truth for justification post-fork.
     */
    static Map<String, AttestationData> collectIncludedAttestations(BlockStoreInterface store, long slotsPerEpoch) {
        Map<String, AttestationData> latest = new HashMap<>();
        try {
            TXReward tip = store.getMaxConfirmedReward();
            if (tip == null) {
                return latest;
            }
            Sha256Hash cursor = tip.getBlockHash();
            Set<Sha256Hash> visited = new HashSet<>();
            int count = 0;
            while (cursor != null && visited.add(cursor)
                    && count < ATTESTATION_LOOKBACK_EPOCHS * slotsPerEpoch) {
                count++;
                Block b = store.get(cursor);
                if (b == null || b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    break;
                }
                for (AttestationData att : embeddedAttestationsOf(b)) {
                    // Chain-view equivocation detection: an embedded vote can
                    // reveal a conflicting pair this node never saw via gossip
                    // (kafka history loss, or a validator that shopped one vote
                    // straight to a proposer). Only signature-verified embeds
                    // reach this loop (embeddedAttestationsOf → signatureValid),
                    // so a Byzantine proposer cannot forge a conflict against an
                    // honest validator here. Durable + idempotent; the walk is
                    // memoized per confirmed tip, so this runs on tip change.
                    noteVoteTarget(att.getTargetEpoch(),
                            att.getValidatorPubkey() == null ? null
                                    : Utils.HEX.encode(att.getValidatorPubkey()),
                            att.getTargetCheckpoint(), store);
                    String key = Utils.HEX.encode(att.getValidatorPubkey()) + ":" + att.getTargetEpoch();
                    AttestationData existing = latest.get(key);
                    if (existing == null || att.getSlot() > existing.getSlot()) {
                        latest.put(key, att);
                    }
                }
                net.bigtangle.core.RewardInfo ri = new net.bigtangle.core.RewardInfo()
                        .parseChecked(b.getTransactions().get(0).getData());
                cursor = ri != null ? ri.getPrevRewardHash() : null;
            }
        } catch (Exception e) {
            log.debug("Failed to collect included attestations", e);
        }
        return latest;
    }

    /** The attestations embedded in a beacon's SlotData, or empty. */
    static List<AttestationData> embeddedAttestationsOf(Block b) {
        for (Transaction tx : b.getTransactions()) {
            if (net.bigtangle.core.SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
                try {
                    net.bigtangle.core.SlotData sd = net.bigtangle.core.SlotDataCodec.decode(tx);
                    if (sd != null && sd.getAttestations() != null) {
                        return signatureValid(sd.getAttestations());
                    }
                } catch (Exception e) {
                    return List.of();
                }
            }
        }
        return List.of();
    }

    /**
     * BLS-verdict cache for embedded votes, keyed by message hash. Embedded
     * attestations are proposer-supplied content: without this gate a
     * Byzantine proposer could fabricate OTHER validators' votes inside its
     * own beacon and forge majority weight for its fork — poisoning GHOST,
     * justification and reconciliation alike. Verdicts are immutable per
     * attestation content, so caching is safe; the cache bounds the BLS cost
     * of repeated chain walks.
     */
    private static final java.util.concurrent.ConcurrentHashMap<Sha256Hash, Boolean> EMBED_SIG_VERDICTS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int EMBED_SIG_CACHE_MAX = 100_000;

    static List<AttestationData> signatureValid(List<AttestationData> atts) {
        if (atts == null || atts.isEmpty()) {
            return atts;
        }
        List<AttestationData> out = new ArrayList<>(atts.size());
        for (AttestationData att : atts) {
            if (att == null || att.getMessageHash() == null) {
                continue;
            }
            Sha256Hash key = att.verdictKey();
            Boolean ok = EMBED_SIG_VERDICTS.get(key);
            if (ok == null) {
                ok = authentic(att);
                if (!ok) {
                    log.warn("EMBEDDED ATTESTATION FORGED/INVALID: pubkey={} slot={} — excluded from consensus",
                            Utils.HEX.encode(att.getValidatorPubkey() == null ? new byte[0] : att.getValidatorPubkey()),
                            att.getSlot());
                }
                if (EMBED_SIG_VERDICTS.size() >= EMBED_SIG_CACHE_MAX) {
                    EMBED_SIG_VERDICTS.clear();
                }
                EMBED_SIG_VERDICTS.put(key, ok);
            }
            if (ok) {
                out.add(att);
            }
        }
        return out;
    }

    private BigInteger votedStakeFromChain(Checkpoint target, Sha256Hash requiredSource,
            BlockStoreInterface store, Map<String, AttestationData> included) throws Exception {
        // Stake is counted only for validators active at the TARGET epoch: a
        // deposit still in its activation-delay window has zero weight.
        List<StakeRecord> validators = store.getActiveStakeDeposits(target.epoch);
        Map<String, BigInteger> stakeByPubkey = new HashMap<>();
        for (StakeRecord v : validators) {
            stakeByPubkey.put(Utils.HEX.encode(v.getPubkey()), StakeService.effectiveBalance(v));
        }
        BigInteger voted = BigInteger.ZERO;
        Map<Sha256Hash, Boolean> countableSource = new HashMap<>();
        for (AttestationData att : included.values()) {
            if (att.getTargetEpoch() != target.epoch) {
                continue;
            }
            if (att.getTargetCheckpoint() == null || !att.getTargetCheckpoint().equals(target.blockHash)) {
                continue;
            }
            // Equivocators never certify: a validator that signed a different
            // target for this epoch cannot count toward ANY target — counting
            // its latest vote per branch is exactly how the 2026-10-02
            // epoch-2528 race certified both siblings at once.
            if (isEquivocator(target.epoch, Utils.HEX.encode(att.getValidatorPubkey()), store)) {
                continue;
            }
            if (requiredSource != null) {
                if (!requiredSource.equals(att.getSourceCheckpoint())) {
                    continue;
                }
            } else {
                Sha256Hash src = att.getSourceCheckpoint();
                if (src == null) {
                    continue;
                }
                Boolean ok = countableSource.get(src);
                if (ok == null) {
                    ok = isCountableJustificationSource(target, src, store);
                    countableSource.put(src, ok);
                }
                if (!ok) {
                    continue;
                }
            }
            voted = voted.add(stakeByPubkey.getOrDefault(Utils.HEX.encode(att.getValidatorPubkey()), BigInteger.ZERO));
        }
        return voted;
    }

    /**
     * Whether a vote's SOURCE checkpoint may count toward {@code target}'s
     * justification. Normally the source must be a checkpoint this node has
     * itself justified. But a node that fell behind on justification — e.g. its
     * branch-local justified checkpoint was demoted back to the shared
     * finalized anchor by a reorg — never justified the source the
     * supermajority is now voting from, so requiring local justification makes
     * it count only its OWN weight and re-justify never (the 2026-09-26 L0
     * stall: eu1/eu2 read 32M/96M while eu3 justified at 64M/96M, freezing
     * finality at the demotion epoch). Accept a source that is an ANCESTOR of
     * the target on the confirmed chain: fork safety is preserved because the
     * target is this node's own chain-derived epoch boundary and
     * {@code canSwitchJustification} still gates the switch against the
     * locally justified anchor.
     */
    private boolean isCountableJustificationSource(Checkpoint target, Sha256Hash source,
            BlockStoreInterface store) {
        if (source == null) {
            return false;
        }
        if (isJustifiedCheckpointHash(source)) {
            return true;
        }
        return descendsFrom(target.blockHash, source, store);
    }

    private BigInteger votedStakeFromGossip(Checkpoint target, Sha256Hash requiredSource,
            BlockStoreInterface store) throws Exception {
        // Stake is counted only for validators active at the TARGET epoch: a
        // deposit still in its activation-delay window has zero weight.
        List<StakeRecord> validators = store.getActiveStakeDeposits(target.epoch);
        Map<String, BigInteger> stakeByPubkey = new HashMap<>();
        for (StakeRecord v : validators) {
            stakeByPubkey.put(Utils.HEX.encode(v.getPubkey()), StakeService.effectiveBalance(v));
        }

        BigInteger voted = BigInteger.ZERO;
        for (Map.Entry<String, ConcurrentHashMap<Long, Sha256Hash>> entry : epochVoteTargets.entrySet()) {
            Sha256Hash tgt = entry.getValue().get(target.epoch);
            if (tgt == null || !tgt.equals(target.blockHash)) {
                continue;
            }
            // Equivocators never certify (see votedStakeFromChain): their
            // latest-recorded target is excluded entirely, whatever it says.
            if (isEquivocator(target.epoch, entry.getKey(), store)) {
                continue;
            }
            ConcurrentHashMap<Long, Sha256Hash> srcs = epochVoteSources.get(entry.getKey());
            Sha256Hash src = srcs != null ? srcs.get(target.epoch) : null;
            if (requiredSource != null) {
                if (!requiredSource.equals(src)) {
                    continue;
                }
            } else if (src == null || !isJustifiedCheckpointHash(src)) {
                continue;
            }
            voted = voted.add(stakeByPubkey.getOrDefault(entry.getKey(), BigInteger.ZERO));
        }
        return voted;
    }

    private boolean isJustifiedCheckpointHash(Sha256Hash hash) {
        for (Checkpoint cp : checkpoints.values()) {
            if (cp.justified && hash.equals(cp.blockHash)) {
                return true;
            }
        }
        return false;
    }
}
