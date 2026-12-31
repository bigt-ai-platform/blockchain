package net.bigtai.server.service;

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

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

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

    /**
     * K12 (2026-12-02 review): the equivocation registries are keyed by the
     * STORE they belong to, not process-wide. The chain-walk detector
     * ({@code collectIncludedAttestations}) is static, so a single field per
     * service instance would still be shared by every context that calls it;
     * partitioning on the store keeps two Spring contexts in one JVM — a test
     * harness, an embedded relay, a second chain — from condemning each
     * other's validators. Production runs one context per JVM, where this is
     * the same state as before.
     *
     * <p>FFG equivocation: epoch -> validator -> the distinct NON-ZERO target
     * checkpoints seen for that epoch. A validator with two different targets
     * for one epoch has signed conflicting finality votes, slashable as
     * {@code SlashingService.isDoubleVote} form (b). Counting follows the
     * sequential first-valid-copy rule: a later conflicting copy is retained as
     * slash evidence only and never retroactively removes counted weight.
     */
    private static final class EquivocationState {
        final ConcurrentHashMap<Long, ConcurrentHashMap<String, Set<Sha256Hash>>> seenVoteTargets =
                new ConcurrentHashMap<>();
        final ConcurrentHashMap<Long, Set<String>> equivocators = new ConcurrentHashMap<>();
        final Set<Long> storeLoaded = ConcurrentHashMap.newKeySet();
        final Set<Long> loggedEpochs = ConcurrentHashMap.newKeySet();
        /**
         * Chain-visible conflict evidence recorded durably for slash/evidence
         * consumers. It is no longer a counting exclusion: finality, leak,
         * voter and RANDAO consumers use the same sequential first-valid-copy
         * fold and keep weight that already counted.
         */
        final ConcurrentHashMap<Long, Set<String>> chainEquivocators = new ConcurrentHashMap<>();
        final Set<Long> chainStoreLoaded = ConcurrentHashMap.newKeySet();
    }

    private static final ConcurrentHashMap<Object, EquivocationState> EQUIVOCATION_STATES =
            new ConcurrentHashMap<>();
    private static final Object UNKNOWN_STORE_KEY = new Object();
    /** Fallback partition when a DB store's catalog/schema cannot be read. */
    private static final Object UNKNOWN_DB_STORE_KEY = new Object();
    /**
     * Memoized {@link #storeKey} per DB store instance. Weak keys so a store
     * that stops being referenced does not pin its identity (or the registry).
     */
    private static final java.util.Map<BlockStoreInterface, Object> STORE_KEYS =
            java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static final String CHAIN_EQ_PREFIX = "ceq_";

    @Autowired
    private GhostService ghostService;

    @Autowired
    private net.bigtai.server.config.ServerConfiguration serverConfiguration;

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
     *  See {@link net.bigtai.server.service.SlotService#maxClockSkewMs()}. */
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
        // CHECKPOINTS are special (H4): they are only installed after every row
        // has been validated against this node's chain, and a failed/missing
        // restore must leave a live finalized anchor untouched instead of
        // silently restarting finality at genesis.
        latestVotes.clear();
        latestVoteBeacons.clear();
        latestVoteSources.clear();
        latestVoteTargets.clear();
        epochVoteTargets.clear();
        epochVoteSources.clear();
        includedCacheTip = null;
        includedCache = new java.util.LinkedHashMap<>();
        Map<Long, Checkpoint> restoredCheckpoints = new java.util.LinkedHashMap<>();
        int checkpointRows = 0;
        try {
            BlockStoreInterface store = storeService.getStore();
            // K12: clear only THIS store's partition. A second context in the
            // same JVM must keep its own evidence.
            resetEquivocationState(store);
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
                        checkpointRows++;
                        Checkpoint cp = parseStoredCheckpoint(key, e.getValue(), store);
                        if (cp != null) {
                            restoredCheckpoints.put(cp.epoch, cp);
                        }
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
                            EquivocationState state = stateFor(store);
                            state.equivocators.computeIfAbsent(ep, k -> ConcurrentHashMap.newKeySet())
                                    .add(key.substring(14));
                            state.storeLoaded.add(ep);
                        } catch (NumberFormatException ignored) {
                            // skip malformed marker
                        }
                    }
                }
                // Heal BEFORE the weak-subjectivity check: a stale (wrong
                // sibling) stored hash would otherwise fail-closed startup
                // against an operator anchor this node's own chain agrees with.
                installRestoredCheckpoints(restoredCheckpoints, checkpointRows, store);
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
            log.warn("Casper state restore failed; keeping the previous in-memory anchor: {}", e.toString());
        }
        // Bootstrap finality: the genesis checkpoint is the root of trust
        // (justified + finalized) and must survive restarts. It is seeded even
        // when the store read above failed (e.g. schema not yet created during
        // startup), so finality always has a non-empty anchor.
        if (checkpoints.get(0L) == null) {
            Checkpoint genesis = new Checkpoint(
                    UtilGeneseBlock.createGenesis(networkParameters).getHash(), 0);
            genesis.justified = true;
            genesis.finalized = true;
            checkpoints.putIfAbsent(0L, genesis);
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
                // Startup/display accessor: refresh the seed from the restored
                // finalized checkpoint ledger, not a consensus verdict.
                Checkpoint fin = getLastFinalizedCheckpoint();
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
     * H4: validate one persisted {@code ckpt_<epoch>} row against this node's
     * chain. Returns null (reject the row) for anything that cannot be proven:
     * a malformed value, an unknown block, a block from a later epoch, or an
     * inconsistent flag set. A rejected row is never installed as finality.
     */
    private Checkpoint parseStoredCheckpoint(String key, byte[] raw, BlockStoreInterface store) {
        if (raw == null) {
            log.warn("restore: rejected checkpoint row {} (no value)", key);
            return null;
        }
        try {
            long epoch = Long.parseLong(key.substring(5));
            if (epoch < 0) {
                log.warn("restore: rejected checkpoint row {} (negative epoch)", key);
                return null;
            }
            String[] parts = new String(raw, StandardCharsets.UTF_8).split(",", -1);
            if (parts.length != 3) {
                log.warn("restore: rejected malformed checkpoint row {} (expected hash,justified,finalized)",
                        key);
                return null;
            }
            boolean justified;
            boolean finalized;
            if ("true".equals(parts[1])) {
                justified = true;
            } else if ("false".equals(parts[1])) {
                justified = false;
            } else {
                log.warn("restore: rejected checkpoint row {} (non-boolean justified)", key);
                return null;
            }
            if ("true".equals(parts[2])) {
                finalized = true;
            } else if ("false".equals(parts[2])) {
                finalized = false;
            } else {
                log.warn("restore: rejected checkpoint row {} (non-boolean finalized)", key);
                return null;
            }
            if (finalized && !justified) {
                // FFG invariants: finality implies justification. An impossible
                // flag pair is corruption, not a weaker anchor to adopt.
                log.warn("restore: rejected checkpoint row {} (finalized without justified)", key);
                return null;
            }
            byte[] decoded = net.bigtai.core.Utils.HEX.decode(parts[0]);
            if (decoded.length != 32) {
                log.warn("restore: rejected checkpoint row {} (block hash is {} bytes)", key, decoded.length);
                return null;
            }
            Sha256Hash hash = Sha256Hash.wrap(decoded);
            Block block = store.get(hash);
            if (block == null) {
                log.warn("restore: rejected checkpoint row {} (block {} is not stored)", key, hash);
                return null;
            }
            if (epoch == 0) {
                Sha256Hash genesis = UtilGeneseBlock.createGenesis(networkParameters).getHash();
                if (!hash.equals(genesis)) {
                    log.warn("restore: rejected epoch-0 checkpoint {} (not the genesis root)", hash);
                    return null;
                }
                justified = true;
                finalized = true;
            } else {
                long slots = networkParameters != null ? networkParameters.getSlotsPerEpoch() : 0L;
                long chainlength = store.getRewardChainLength(hash);
                if (slots > 0 && chainlength >= 0 && chainlength / slots > epoch) {
                    log.warn("restore: rejected checkpoint row {} (block {} is at chainlength {}, "
                            + "a later epoch)", key, hash, chainlength);
                    return null;
                }
            }
            Checkpoint cp = new Checkpoint(hash, epoch);
            cp.justified = justified;
            cp.finalized = finalized;
            return cp;
        } catch (Exception e) {
            log.warn("restore: rejected checkpoint row {} ({})", key, e.toString());
            return null;
        }
    }

    /**
     * H4: install the validated checkpoint set. A live finalized checkpoint is
     * the strongest fact this process holds; a weaker or conflicting restored
     * row never replaces it. A finalized restored checkpoint must also descend
     * from the finalized anchor already accepted, so two independently
     * validated rows cannot splice a fork together.
     */
    private void installRestoredCheckpoints(Map<Long, Checkpoint> restored, int checkpointRows,
            BlockStoreInterface store) {
        synchronized (checkpointLock) {
            if (checkpointRows == 0) {
                // A clean store (fresh node/test reset) has no persisted anchor:
                // clear the in-memory set so a reload is idempotent. Genesis is
                // re-seeded by the caller.
                checkpoints.clear();
                return;
            }
            Checkpoint liveFinalized = getLastFinalizedCheckpoint();
            Map<Long, Checkpoint> installed = new java.util.LinkedHashMap<>();
            java.util.List<Long> epochs = new ArrayList<>(restored.keySet());
            java.util.Collections.sort(epochs);
            Checkpoint lastFinalized = null;
            for (Long epoch : epochs) {
                Checkpoint candidate = restored.get(epoch);
                Checkpoint live = checkpoints.get(epoch);
                if (live != null && live.finalized) {
                    if (live.blockHash.equals(candidate.blockHash)) {
                        installed.put(epoch, live);
                        lastFinalized = live;
                        continue;
                    }
                    log.error("restore: refusing to replace live finalized checkpoint epoch={} {} "
                            + "with stored {}", epoch, live.blockHash, candidate.blockHash);
                    installed.put(epoch, live);
                    lastFinalized = live;
                    continue;
                }
                Checkpoint anchor = lastFinalized;
                if (anchor == null && liveFinalized != null && epoch > liveFinalized.epoch) {
                    anchor = liveFinalized;
                }
                if (candidate.finalized && anchor != null
                        && !candidate.blockHash.equals(anchor.blockHash)) {
                    boolean descends;
                    try {
                        descends = descendsFrom(candidate.blockHash, anchor.blockHash, store);
                    } catch (TransientCheckException e) {
                        // A read failure is not a verdict. Restore is fail-closed:
                        // skip this row (keep the accepted anchor) and let the
                        // next restart verify it once the ancestry is readable.
                        log.warn("restore: could not verify finalized checkpoint epoch={} block={} "
                                + "against anchor epoch={} ({}); skipping it",
                                epoch, candidate.blockHash, anchor.epoch, e.getMessage());
                        continue;
                    }
                    if (!descends) {
                        log.error("restore: rejected finalized checkpoint epoch={} block={}: it does not "
                                + "descend from the accepted finalized anchor epoch={} block={}",
                                epoch, candidate.blockHash, anchor.epoch, anchor.blockHash);
                        continue;
                    }
                }
                installed.put(epoch, candidate);
                if (candidate.finalized) {
                    lastFinalized = candidate;
                }
            }
            if (installed.isEmpty() && !checkpoints.isEmpty()) {
                log.warn("restore: no verifiable checkpoint row; keeping the live anchor");
                return;
            }
            checkpoints.clear();
            checkpoints.putAll(installed);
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
                boolean wasJustified = existing.justified;
                boolean wasFinalized = existing.finalized;
                existing.justified = true;
                existing.finalized = true;
                if (!persistCheckpoint(existing, store)) {
                    // FIN-N9: roll the in-memory flags back with the failed write.
                    existing.justified = wasJustified;
                    existing.finalized = wasFinalized;
                }
            }
            return;
        }
        Checkpoint ws = new Checkpoint(hash, epoch);
        ws.justified = true;
        ws.finalized = true;
        checkpoints.put(epoch, ws);
        if (!persistCheckpoint(ws, store)) {
            checkpoints.remove(epoch, ws);
            log.warn("Weak-subjectivity anchor was not persisted; refusing to keep it in memory");
            return;
        }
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
     * Read-only variant for the attestation duty: canonical when cached, or
     * when {@code hash} IS the boundary derivable from the confirmed chain.
     * The duty no longer caches the chain epoch's checkpoint (R6), so the
     * cache-only check would abstain for every epoch the tick has not cached.
     */
    public boolean isCanonicalCheckpoint(long epoch, Sha256Hash hash, BlockStoreInterface store) {
        if (hash == null) {
            return false;
        }
        // Review of d843bc856: the chain-derived boundary is authoritative. A
        // cached entry that a reorg made stale must not be signed: the vote is
        // on a dead branch and slashing protection then blocks the real one.
        Sha256Hash derived = epochBoundaryHash(epoch, store);
        if (derived != null) {
            return derived.equals(hash);
        }
        if (!isCanonicalCheckpoint(epoch, hash)) {
            return false;
        }
        return CanonicalConfirmation.isConfirmed(hash, store);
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
     * {@link net.bigtai.server.service.SlotService#currentChainEpoch} and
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
     * R6 (2026-12-05 review): the attestation duty must not wait behind a reorg
     * that holds the chain-state monitor. Checkpoints live in a concurrent map
     * and the chain boundary is a pure function of the confirmed store, so a
     * read-only derivation can produce the same target without the monitor.
     * Nothing is cached or persisted here: the epoch/finality path owns writes.
     */
    public Checkpoint attestationCheckpoint(long epoch, BlockStoreInterface store) {
        Checkpoint existing = checkpoints.get(epoch);
        if (existing != null) {
            if (epoch <= 0 || existing.blockHash == null) {
                return existing;
            }
            try {
                if (CanonicalConfirmation.isConfirmed(existing.blockHash, store)) {
                    return existing;
                }
            } catch (TransientCheckException e) {
                // Cannot prove it stale; use the cached chain-derived value.
                return existing;
            }
            try {
                Sha256Hash derived = epochBoundaryHash(epoch, store);
                if (derived != null) {
                    return new Checkpoint(derived, epoch);
                }
            } catch (Exception ignore) {
                // fall through to the cached value
            }
            return existing;
        }
        Sha256Hash boundaryHash = epochBoundaryHash(epoch, store);
        if (boundaryHash == null) {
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
        return cp;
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
        synchronized (checkpointLock) {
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
    }

    /**
     * Lock-free variant for the attestation duty's fallback. Reading the cached
     * checkpoints and the chain-derived boundary does not need the chain-state
     * monitor, and the duty must not miss a slot behind a long reorg. It never
     * caches or repairs, so it cannot write outside the lock.
     */
    public Checkpoint ensureCheckpointWithoutChainLock(long epoch, BlockStoreInterface store) {
        Checkpoint existing = checkpoints.get(epoch);
        if (existing != null) {
            return existing;
        }
        Sha256Hash boundaryHash = epochBoundaryHash(epoch, store);
        if (boundaryHash != null) {
            Checkpoint cp = new Checkpoint(boundaryHash, epoch);
            if (epoch == 0) {
                cp.justified = true;
                cp.finalized = true;
            }
            return cp;
        }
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
        synchronized (checkpointLock) {
            if (cp == null || store == null || cp.blockHash == null || cp.epoch <= 0) {
                return cp;
            }
            try {
                if (CanonicalConfirmation.isConfirmed(cp.blockHash, store)) {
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
            // A sibling race at an epoch boundary is expected and self-heals here;
            // keep it at WARN so infra error-level alerting does not page on a
            // repaired, unfinalized checkpoint. A finalized conflict above stays
            // ERROR: that one is a real safety stop.
            log.warn("Checkpoint epoch={} block={} is not on this node's confirmed chain; "
                    + "re-rooting to chain-derived boundary {} (justified={} finalized={})",
                    cp.epoch, cp.blockHash, derived, cp.justified, cp.finalized);
            cp.blockHash = derived;
            cp.justified = false;
            persistCheckpoint(cp, store);
            return cp;
        }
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
        synchronized (checkpointLock) {
            for (Checkpoint cp : checkpoints.values()) {
                repairStaleCheckpoint(cp, store);
            }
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
            return !CanonicalConfirmation.isConfirmed(hash, store);
        } catch (Exception e) {
            throw new TransientCheckException(
                    "confirmed-chain check failed for " + hash, e);
        }
    }

    /**
     * The SlotData slot of a beacon, or null when it carries none (legacy).
     */
    private Long slotOf(Block b) {
        try {
            for (Transaction tx : b.getTransactions()) {
                if (net.bigtai.core.SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
                    net.bigtai.core.SlotData sd = net.bigtai.core.SlotDataCodec.decode(tx);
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
            return epochBoundaryHash(epoch, tip.getBlockHash(), tip.getChainLength(), store);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // K6/H5: an unreadable store is missing chain state, not "no
            // boundary". Returning null made the node silently drop its vote.
            throw new TransientCheckException("epoch boundary is not derivable at epoch " + epoch, e);
        }
    }

    /**
     * Chain-anchored variant: derive the boundary from an EXPLICIT reward-chain
     * tip instead of this node's current confirmed head. The inactivity leak
     * uses it to evaluate finality as of the confirming boundary beacon, so two
     * nodes that confirm the same beacon derive the same checkpoint even when
     * their local tips differ.
     */
    private Sha256Hash epochBoundaryHash(long epoch, Sha256Hash tipHash, long tipChainlength,
            BlockStoreInterface store) {
        return epochBoundaryHash(epoch, tipHash, tipChainlength, networkParameters.getSlotsPerEpoch(), store);
    }

    /**
     * Chain-anchored epoch boundary: the first reward-chain block at/below
     * {@code epoch * slotsPerEpoch}, derived from an EXPLICIT tip. Static and
     * slot-domain explicit so a verifier can reproduce a proposer's boundary
     * without reading this node's configured network or confirmed tip (N3).
     */
    static Sha256Hash epochBoundaryHash(long epoch, Sha256Hash tipHash, long tipChainlength,
            long slotsPerEpoch, BlockStoreInterface store) {
        // H-3: an exact multiplication. 2^59 * 32 wraps to 0, which made the
        // boundary walk fall through to genesis, so a peer advertising epoch
        // 2^59 could "finalize" the genesis hash at that epoch.
        long boundaryChainlength;
        try {
            boundaryChainlength = Math.multiplyExact(epoch, slotsPerEpoch);
        } catch (ArithmeticException overflow) {
            return null;
        }
        try {
            if (tipHash == null) {
                return null;
            }
            if (tipChainlength <= boundaryChainlength) {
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
            Sha256Hash cursor = tipHash;
            java.util.Set<Sha256Hash> visited = new java.util.HashSet<>();
            while (cursor != null && visited.add(cursor)) {
                Block b = store.get(cursor);
                BranchFacts.BeaconFact fact = null;
                if (b == null) {
                    fact = BranchFacts.read(cursor, store);
                }
                if (b == null && fact == null) {
                    // A pruned/unstored block is missing chain state, not the
                    // genesis floor. Returning the cursor here pinned the cached
                    // checkpoint to a block that is not this epoch's boundary.
                    throw new TransientCheckException(
                            "reward block " + cursor + " is unavailable while deriving the boundary of epoch "
                                    + epoch);
                }
                if (fact != null) {
                    long cl = fact.chainlength();
                    if (cl > boundaryChainlength) {
                        cursor = fact.prevReward();
                        continue;
                    }
                    // The first beacon at/below the boundary on the branch is
                    // the deterministic epoch checkpoint; its body may be pruned.
                    return cursor;
                }
                if (b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    // Reached genesis: it is the boundary of epoch 0 and the
                    // floor for every later epoch's walk.
                    return cursor;
                }
                net.bigtai.core.RewardInfo ri;
                try {
                    ri = new net.bigtai.core.RewardInfo()
                            .parseChecked(b.getTransactions().get(0).getData());
                } catch (Exception e) {
                    // H1 (2026-12-09 review): an unreadable boundary header must
                    // not silently become the boundary.
                    throw new TransientCheckException(
                            "epoch boundary header is unreadable at " + cursor, e);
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
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // K6/H5: a store failure must not become "the boundary is absent".
            throw new TransientCheckException(
                    "epoch boundary is not derivable at epoch " + epoch, e);
        }
        return null;
    }

    /**
     * Read-only chain-anchored epoch boundary for snapshot canonicalization.
     * Returns the first reward-chain block at or below {@code epoch * slots}
     * on the explicit tip's ancestry (genesis when no beacon lies below it),
     * or {@code null} when the tip has not crossed the boundary yet.
     */
    public static Sha256Hash canonicalEpochBoundaryHash(long epoch, Sha256Hash tipHash,
            long tipChainlength, BlockStoreInterface store, NetworkParameters params) {
        if (params == null) {
            return null;
        }
        return epochBoundaryHash(epoch, tipHash, tipChainlength,
                params.getSlotsPerEpoch(), store);
    }

    /**
     * Authenticated variant of {@link #canonicalEpochBoundaryHash} for the
     * reward-ancestry witness that proves a missed-slot logical epoch boundary.
     *
     * <p>A witness is an untrusted statement {@code (hash, chainlength)}: the
     * hash must name a reward-chain block and the chain-state chainlength of
     * that block must equal the claimed chainlength and lie strictly above the
     * epoch boundary {@code epoch * slotsPerEpoch}. Otherwise the witness
     * proves nothing (in particular the checkpoint can never witness itself by
     * claiming a chainlength above the boundary). Returns the first reward
     * block at or below the boundary on the witness's reward ancestry, or
     * {@code null} when the boundary is not derivable.</p>
     */
    public static Sha256Hash witnessedEpochBoundaryHash(long epoch,
            net.bigtai.state.SnapshotSelector.Witness witness, long slotsPerEpoch,
            BlockStoreInterface store) {
        if (witness == null) {
            throw new TransientCheckException(
                    "no reward-ancestry witness proves the epoch " + epoch + " boundary");
        }
        if (slotsPerEpoch <= 0) {
            throw new TransientCheckException(
                    "epoch boundary requires positive slotsPerEpoch for epoch " + epoch);
        }
        long boundaryChainlength;
        try {
            boundaryChainlength = Math.multiplyExact(epoch, slotsPerEpoch);
        } catch (ArithmeticException overflow) {
            throw new TransientCheckException(
                    "epoch boundary position overflows at epoch " + epoch, overflow);
        }
        if (witness.chainlength() <= boundaryChainlength) {
            throw new TransientCheckException("witness chainlength " + witness.chainlength()
                    + " does not cross the epoch " + epoch + " boundary at "
                    + boundaryChainlength);
        }
        Sha256Hash witnessHash = Sha256Hash.wrap(witness.hash());
        long actualChainlength;
        try {
            actualChainlength = CanonicalConfirmation.rewardChainlengthOf(witnessHash, store);
        } catch (TransientCheckException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new TransientCheckException(
                    "witness reward position is unreadable at " + witnessHash, e);
        }
        if (actualChainlength < 0) {
            throw new TransientCheckException("witness " + witnessHash
                    + " is not a reward-chain block while proving the epoch " + epoch
                    + " boundary");
        }
        if (actualChainlength != witness.chainlength()) {
            throw new TransientCheckException("witness " + witnessHash + " claims chainlength "
                    + witness.chainlength() + " but chain state says " + actualChainlength);
        }
        if (actualChainlength <= boundaryChainlength) {
            throw new TransientCheckException("witness " + witnessHash + " at chainlength "
                    + actualChainlength + " does not cross the epoch " + epoch
                    + " boundary at " + boundaryChainlength);
        }
        return epochBoundaryHash(epoch, witnessHash, actualChainlength, slotsPerEpoch, store);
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
    /**
     * 2026-12-09 review: bound the in-memory checkpoint map to the finalized
     * floor. {@code ckpt_} rows are already pruned; this map was not, so it
     * grew with chain age. Epoch 0 is the root and is kept.
     */
    void pruneCheckpointsBelow(long floorEpoch) {
        if (floorEpoch <= 0) {
            return;
        }
        checkpoints.keySet().removeIf(epoch -> epoch > 0 && epoch < floorEpoch);
    }

    /** Test hook: number of cached checkpoints. */
    int cachedCheckpointCount() {
        return checkpoints.size();
    }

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
                if (CanonicalConfirmation.isConfirmed(cp.blockHash, store)) {
                    best = cp;
                }
            } catch (net.bigtai.server.data.TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                // A read failure must not silently LOWER the justified anchor:
                // validators would vote from a source peers cannot justify.
                throw new net.bigtai.server.data.TransientCheckException(
                        "justified checkpoint liveness read failed for epoch " + cp.epoch, e);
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
     * The finalized checkpoint derived from the canonical confirmed reward
     * ancestry of this node's chain. Never the per-process checkpoint map: a
     * stale or off-chain map entry must not change a consensus verdict on one
     * node only. An unreadable ancestry throws {@link TransientCheckException}
     * so the caller defers instead of guessing.
     *
     * <p>When the ancestry has not finalized an epoch yet the genesis root is
     * returned as the shared finality floor (epoch 0), matching the bootstrap
     * checkpoint ledger. When no confirmed reward exists yet there is no
     * canonical ancestry to anchor on, so {@code null} is returned.</p>
     */
    public Checkpoint getLastFinalizedCheckpoint(BlockStoreInterface store) {
        return getLastFinalizedCheckpoint(store, (NetworkParameters) null, 0L, (Long) null);
    }

    /**
     * Era-aware finalized checkpoint from the canonical confirmed reward
     * ancestry. The configured snapshot era is threaded into the verified
     * floor terminator read so an era-N pruned/snapshot-imported store
     * resolves the floor's authenticated finality fact instead of deferring on
     * pre-floor bodies; an explicit era mismatch fails closed with
     * {@link TransientCheckException}.
     */
    public Checkpoint getLastFinalizedCheckpoint(BlockStoreInterface store, long expectedEraId) {
        if (expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        return getLastFinalizedCheckpoint(store, (NetworkParameters) null, 0L,
                Long.valueOf(expectedEraId));
    }

    /**
     * Era-aware finalized checkpoint with explicit local chain parameters and
     * slots. A non-positive {@code slotsPerEpoch} falls back to the supplied or
     * stored parameters; a {@code null} result era keeps the deterministic
     * walk fallback (a non-default-era floor is not trusted without a locally
     * established era).
     */
    public Checkpoint getLastFinalizedCheckpoint(BlockStoreInterface store,
            NetworkParameters localParams, long slotsPerEpoch, long expectedEraId) {
        if (expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        return getLastFinalizedCheckpoint(store, localParams, slotsPerEpoch,
                Long.valueOf(expectedEraId));
    }

    private Checkpoint getLastFinalizedCheckpoint(BlockStoreInterface store,
            NetworkParameters localParams, long slotsPerEpoch, Long expectedEraId) {
        if (expectedEraId != null && expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        if (store == null) {
            throw new TransientCheckException(
                    "finalized checkpoint requires a chain store");
        }
        NetworkParameters params = localParams;
        if (params == null && networkParameters != null
                && networkParameters.getSlotsPerEpoch() > 0) {
            params = networkParameters;
        }
        if (params == null || params.getSlotsPerEpoch() <= 0) {
            try {
                params = store.getParams();
            } catch (TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                throw new TransientCheckException(
                        "finalized checkpoint chain parameters are unavailable", e);
            }
        }
        long slots = slotsPerEpoch > 0 ? slotsPerEpoch
                : (params == null ? 0L : params.getSlotsPerEpoch());
        if (slots <= 0) {
            throw new TransientCheckException(
                    "finalized checkpoint requires valid chain parameters");
        }
        TXReward tip;
        try {
            tip = store.getMaxConfirmedReward();
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "confirmed reward tip is unreadable for the finalized checkpoint", e);
        }
        if (tip == null || tip.getBlockHash() == null) {
            // No confirmed reward yet: there is no canonical ancestry to anchor
            // on and no finality claim to make.
            return null;
        }
        ChainFinalityAnchor anchor = finalizedAnchorOnAncestry(tip.getBlockHash(),
                tip.getChainLength(), store, slots, expectedEraId);
        if (anchor != null && anchor.blockHash() != null) {
            return new Checkpoint(anchor.blockHash(), anchor.epoch());
        }
        return genesisCheckpoint(store, params);
    }

    /** Shared genesis floor for chain-derived finality when no epoch is finalized yet. */
    static Checkpoint genesisCheckpoint(BlockStoreInterface store, NetworkParameters networkParameters) {
        java.util.List<byte[]> storedGenesis = null;
        try {
            if (store != null) {
                storedGenesis = store.blocksFromChainLength(0, 0);
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (UnsupportedOperationException unsupportedFixture) {
            storedGenesis = null;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "chain genesis identity is not readable", e);
        }
        if (networkParameters == null) {
            throw new TransientCheckException(
                    "chain parameters are unavailable for the genesis finality floor");
        }
        Sha256Hash genesis = SyncBlockService.genesisIdentity(networkParameters, storedGenesis);
        Checkpoint cp = new Checkpoint(genesis, 0L);
        cp.justified = true;
        cp.finalized = true;
        return cp;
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
                if (!CanonicalConfirmation.isConfirmed(cp.blockHash, store)) {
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
    public boolean adoptFinalizedAnchor(long epoch, Sha256Hash blockHash, BlockStoreInterface store) {
        // F5 (2026-12-05 review): this writes the finalized checkpoint and is
        // reachable from the slot tick. It must serialise with the reorg path
        // under the same chain-state monitor, not only on this service instance.
        synchronized (net.bigtai.server.service.ChainStateLock.get()) {
            return adoptFinalizedAnchorLocked(epoch, blockHash, store);
        }
    }

    private boolean adoptFinalizedAnchorLocked(long epoch, Sha256Hash blockHash, BlockStoreInterface store) {
        if (epoch <= 0 || blockHash == null) {
            return false;
        }
        // H-3 (phase-2 review): an epoch accepted from peers is bounded by this
        // node's own chain epoch. A peer claim cannot name a future epoch, and
        // bounding before ensureCheckpoint keeps a hostile value away from the
        // epoch arithmetic entirely.
        try {
            long chainEpoch = net.bigtai.server.service.SlotService.currentChainEpoch(store,
                    networkParameters.getSlotsPerEpoch());
            if (chainEpoch >= 0 && epoch > chainEpoch) {
                log.warn("anchor adoption refused: advertised epoch {} is beyond this node's chain epoch {}",
                        epoch, chainEpoch);
                return false;
            }
        } catch (Exception e) {
            return false;
        }
        // Bootstrap ledger check: an anchor already recorded (locally or by a
        // previous adoption) is not re-adopted. Consensus queries derive
        // finality from the chain; this method maintains the recorded ledger.
        Checkpoint best = getLastFinalizedCheckpoint();
        if (best != null && best.epoch >= epoch) {
            return false;
        }
        // H5: the peer's number/hash pair is a CLAIM. It may be adopted only if
        // it is exactly the boundary OUR chain derives for that epoch. Calling
        // ensureCheckpoint first is not enough: while the boundary is not yet
        // derivable it returns a TRANSIENT checkpoint carrying the previous
        // epoch's hash, so (E, previous-boundary) would otherwise finalize E at
        // a block that is not its boundary at all.
        Sha256Hash derived;
        try {
            derived = epochBoundaryHash(epoch, store);
        } catch (Exception e) {
            log.warn("anchor adoption refused: epoch boundary {} is not derivable ({})",
                    epoch, e.toString());
            return false;
        }
        if (derived == null) {
            log.warn("anchor adoption refused: epoch {} boundary is not yet derivable from our chain",
                    epoch);
            return false;
        }
        if (!derived.equals(blockHash)) {
            log.debug("anchor adoption refused: advertised {} != chain-derived boundary {}",
                    blockHash, derived);
            return false;
        }
        try {
            if (!CanonicalConfirmation.isConfirmed(derived, store)) {
                log.warn("anchor adoption refused: derived boundary {} is not confirmed locally",
                        derived);
                return false;
            }
        } catch (Exception e) {
            return false;
        }
        // C4 + F-4: a peer quorum is only a TRIGGER. Finality evidence must be
        // an FFG certificate on OUR OWN confirmed reward ancestry, never a local
        // justification map entry (a local justified checkpoint at a later epoch
        // is not a certificate for epoch E) and never the peer claim itself.
        Checkpoint justifiedEntry = getJustifiedCheckpoint();
        if (justifiedEntry != null && justifiedEntry.blockHash != null) {
            boolean onChain;
            try {
                onChain = CanonicalConfirmation.isConfirmed(justifiedEntry.blockHash, store);
                if (onChain) {
                    TXReward head = store.getMaxConfirmedReward();
                    if (head != null && head.getBlockHash() != null
                            && !head.getBlockHash().equals(justifiedEntry.blockHash)) {
                        onChain = descendsFrom(head.getBlockHash(), justifiedEntry.blockHash, store);
                    }
                }
            } catch (Exception e) {
                onChain = false;
            }
            if (!onChain) {
                log.warn("anchor adoption refused: local justified checkpoint epoch={} block={} "
                                + "is not on the current confirmed chain",
                        justifiedEntry.epoch, justifiedEntry.blockHash);
                return false;
            }
        }
        // Chain-derived finality certificate for EXACTLY this epoch (or a later
        // finalized epoch on the same ancestry, which implies E's certificate):
        // a supermajority E->E+1 link with the canonical boundaries. When the
        // ancestry is unreadable or the proof is absent, refuse and defer (the
        // slot tick re-offers the peer claim on the next pass).
        boolean proven = false;
        try {
            TXReward tip = store.getMaxConfirmedReward();
            Block tipBlock = tip != null ? store.get(tip.getBlockHash()) : null;
            if (tipBlock != null && networkParameters != null
                    && networkParameters.getSlotsPerEpoch() > 0) {
                AncestryFinality proof = finalityOnAncestry(tipBlock, store,
                        networkParameters.getSlotsPerEpoch(), epoch);
                proven = proof != null && proof.highestFinalizedEpoch >= epoch;
            }
        } catch (Exception e) {
            proven = false;
        }
        if (!proven) {
            log.warn("anchor adoption refused: epoch {} has no chain-derived finality proof "
                    + "on the confirmed ancestry", epoch);
            return false;
        }
        // The anchor must extend the finalized anchor we already hold. A
        // conflicting finalized history is evidence of a different chain, not a
        // reason to move this node's finality.
        if (best != null && best.blockHash != null && best.epoch > 0
                && !best.blockHash.equals(derived)
                && !descendsFrom(derived, best.blockHash, store)) {
            log.warn("anchor adoption refused: derived boundary {} does not descend from finalized {}",
                    derived, best.blockHash);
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
        if (!persistCheckpoint(boundary, store)) {
            // FIN-N9: a failed write must not leave finality set in memory.
            boundary.justified = false;
            boundary.finalized = false;
            return false;
        }
        ADOPTED_ANCHORS.incrementAndGet();
        log.info("Adopted peers' finalized checkpoint as anchor: epoch={}, block={}", epoch, blockHash);
        return true;
    }

    private static final java.util.concurrent.atomic.AtomicLong ADOPTED_ANCHORS =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * Peer-advertised finalized anchors adopted (phase-0 instrumentation,
     * plan/l0-consensus-redesign.md). After C4 this should only grow with
     * evidence attached; on a healthy mesh it stays 0.
     */
    public static long adoptedAnchors() {
        return ADOPTED_ANCHORS.get();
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
    public static boolean descendsFrom(Sha256Hash startHash, Sha256Hash chainAncestor,
            BlockStoreInterface store) {
        if (startHash == null || chainAncestor == null) {
            return false;
        }
        long anchorChainlength = CanonicalConfirmation.rewardChainlengthOf(chainAncestor, store);
        // The confirmed reward chain is a single path: once the walk reaches it, a
        // confirmed anchor is answered by chainlength instead of walking (with
        // finality parked near genesis during a cold replay, the walk read every
        // block down to the anchor on each fork-choice call).
        boolean anchorConfirmed = anchorChainlength >= 0
                && CanonicalConfirmation.isConfirmed(chainAncestor, store, anchorChainlength);
        long anchorConfirmedCl = anchorConfirmed ? anchorChainlength : -1;
        Sha256Hash cursor = startHash;
        java.util.Set<Sha256Hash> visited = new java.util.HashSet<>();
        while (cursor != null && visited.add(cursor)) {
            if (cursor.equals(chainAncestor)) {
                return true;
            }
            try {
                if (anchorConfirmed && anchorConfirmedCl >= 0) {
                    long cursorCl = CanonicalConfirmation.rewardChainlengthOf(cursor, store);
                    if (cursorCl >= 0
                            && CanonicalConfirmation.isConfirmed(cursor, store, cursorCl)) {
                        return cursorCl >= anchorConfirmedCl;
                    }
                }
                Block b = store.get(cursor);
                if (b == null) {
                    if (cursor.equals(startHash)) {
                        // The caller passed a start hash this node has never
                        // stored. It cannot be an ancestor, and treating it as a
                        // deferral would let a bogus hash stall fork choice.
                        return false;
                    }
                    // An intermediate ancestry block is not stored (lagging sync
                    // or a pruned store hole). This is missing chain state, not
                    // proof that the branch is unrelated.
                    throw new TransientCheckException(
                            "reward ancestry block is unavailable while checking descent at " + cursor);
                }
                if (b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    return false;
                }
                net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                        .parseChecked(b.getTransactions().get(0).getData());
                if (ri == null) {
                    throw new TransientCheckException(
                            "reward ancestry header is unreadable while checking descent at " + cursor);
                }
                // At/below the anchor's height the anchor can no longer be met.
                if (anchorChainlength >= 0 && ri.getChainlength() <= anchorChainlength) {
                    return false;
                }
                cursor = ri.getPrevRewardHash();
            } catch (TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                throw new TransientCheckException(
                        "descent walk is not readable at " + cursor, e);
            }
        }
        return false;
    }

    /** Reward chainlength of a stored beacon, or -1 for genesis/unparseable. */
    private static long rewardChainlengthOf(Sha256Hash hash, BlockStoreInterface store) {
        return CanonicalConfirmation.rewardChainlengthOf(hash, store);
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

    private enum SidecarVerdict { VALID, INVALID, UNAVAILABLE }

    /**
     * H1: classify the bridge checkpoint sidecar signature over the real
     * source-to-target digest. VALID is the only state a vote may use to count
     * toward finality on a light-client chain; UNAVAILABLE is node-local missing
     * chain data (the vote may be stored but does not count until the target
     * commitments are readable); INVALID is deterministic.
     */
    private static SidecarVerdict bridgeSidecarVerdict(AttestationData att,
            BlockStoreInterface store, NetworkParameters params) {
        if (att == null) {
            return SidecarVerdict.INVALID;
        }
        boolean required = params != null && params.isBridgeLightClientEnabled();
        byte[] sidecar = att.getBridgeCheckpointSignature();
        if (sidecar == null || sidecar.length == 0) {
            return required ? SidecarVerdict.INVALID : SidecarVerdict.VALID;
        }
        if (store == null || params == null || att.getValidatorPubkey() == null
                || att.getSourceCheckpoint() == null || att.getTargetCheckpoint() == null
                || att.getTargetEpoch() <= att.getSourceEpoch()) {
            return SidecarVerdict.INVALID;
        }
        try {
            long boundaryChainlength = BridgeLightClientCommitments.checkpointChainlength(
                    att.getTargetEpoch(), params.getSlotsPerEpoch());
            if (boundaryChainlength <= 0) {
                return SidecarVerdict.INVALID;
            }
            Block target = store.get(att.getTargetCheckpoint());
            Sha256Hash validatorSetHash;
            if (target != null && target.getTransactions() != null
                    && !target.getTransactions().isEmpty()) {
                net.bigtai.core.RewardInfo ri;
                try {
                    ri = new net.bigtai.core.RewardInfo()
                            .parseChecked(target.getTransactions().get(0).getData());
                } catch (Exception malformedHeader) {
                    return SidecarVerdict.INVALID;
                }
                if (ri == null || ri.getChainlength() != boundaryChainlength
                        || ri.getValidatorSetHash() == null) {
                    return SidecarVerdict.INVALID;
                }
                validatorSetHash = ri.getValidatorSetHash();
            } else {
                // F4 (follow-up): a pruned/missing canonical boundary must not
                // turn into an indefinite deferral. Reconstruct the target's
                // validator-set hash from the durable reward row and the
                // ancestor stake ledger instead of requiring the block body.
                long storedLength;
                net.bigtai.core.TXReward confirmedAtHeight;
                Sha256Hash prevRewardHash;
                try {
                    storedLength = store.getRewardChainLength(att.getTargetCheckpoint());
                    if (storedLength < 0 || storedLength != boundaryChainlength) {
                        return SidecarVerdict.UNAVAILABLE;
                    }
                    confirmedAtHeight = store.getRewardConfirmedAtHeight(boundaryChainlength);
                    if (confirmedAtHeight == null || confirmedAtHeight.getBlockHash() == null) {
                        return SidecarVerdict.UNAVAILABLE;
                    }
                    if (!confirmedAtHeight.getBlockHash().equals(att.getTargetCheckpoint())) {
                        return SidecarVerdict.INVALID;
                    }
                    prevRewardHash = store.getRewardPrevBlockHash(att.getTargetCheckpoint());
                    if (prevRewardHash == null) {
                        return SidecarVerdict.UNAVAILABLE;
                    }
                } catch (Exception durableReadFailure) {
                    log.debug("Durable boundary header read failed for slot {}: {}",
                            att.getSlot(), durableReadFailure.getMessage());
                    return SidecarVerdict.UNAVAILABLE;
                }
                java.util.List<net.bigtai.core.StakeRecord> active;
                try {
                    active = BridgeLightClientCommitments.activeValidatorsForBoundary(
                            store, att.getTargetEpoch(), prevRewardHash, boundaryChainlength);
                } catch (Exception stakeReadFailure) {
                    log.debug("Durable boundary stake read failed for slot {}: {}",
                            att.getSlot(), stakeReadFailure.getMessage());
                    return SidecarVerdict.UNAVAILABLE;
                }
                if (active == null || active.isEmpty()) {
                    return SidecarVerdict.UNAVAILABLE;
                }
                try {
                    validatorSetHash = net.bigtai.core.BridgeValidatorSetCommitment
                            .hashStakeRecords(active);
                } catch (IllegalArgumentException overLimit) {
                    return SidecarVerdict.INVALID;
                }
            }
            Sha256Hash root = BridgeLightClientCommitments.confirmedRootForBoundary(store,
                    att.getTargetCheckpoint(), boundaryChainlength);
            if (root == null) {
                return SidecarVerdict.UNAVAILABLE;
            }
            Sha256Hash digest = net.bigtai.core.BridgeCheckpointDigest.signingDigest(
                    params.getChainId(), att.getSourceEpoch(),
                    att.getSourceCheckpoint(), att.getTargetEpoch(), att.getTargetCheckpoint(),
                    validatorSetHash, root);
            boolean valid;
            try {
                valid = net.bigtai.crypto.pq.PQScriptUtils.verifyPQ(
                        net.bigtai.core.PQKey.fromPublicOnly(att.getValidatorPubkey())
                                .getPublicKeyBytes(),
                        sidecar, digest);
            } catch (Exception malformedSignature) {
                // Readable commitments plus a malformed/forged signature is a
                // deterministic INVALID verdict, never an indefinite deferral.
                return SidecarVerdict.INVALID;
            }
            return valid ? SidecarVerdict.VALID : SidecarVerdict.INVALID;
        } catch (Exception e) {
            log.debug("Bridge sidecar verification unavailable for slot {}: {}",
                    att.getSlot(), e.getMessage());
            return SidecarVerdict.UNAVAILABLE;
        }
    }

    /**
     * Cheap, store-free structural check for a bridge checkpoint sidecar.
     * Runs before any attestation intake work so a malformed or absent required
     * sidecar is rejected without reads, while an unavailable target stays
     * eligible to be stored for a later fold.
     */
    private static boolean bridgeSidecarStructureValid(AttestationData att,
            NetworkParameters params) {
        if (att == null) {
            return false;
        }
        boolean required = params != null && params.isBridgeLightClientEnabled();
        byte[] sidecar = att.getBridgeCheckpointSignature();
        if (sidecar == null || sidecar.length == 0) {
            return !required;
        }
        if (params == null || att.getValidatorPubkey() == null
                || att.getSourceCheckpoint() == null || att.getTargetCheckpoint() == null
                || att.getTargetEpoch() <= att.getSourceEpoch()) {
            return false;
        }
        try {
            return BridgeLightClientCommitments.checkpointChainlength(
                    att.getTargetEpoch(), params.getSlotsPerEpoch()) > 0;
        } catch (Exception malformedEpoch) {
            return false;
        }
    }

    private static NetworkParameters finalityParams(BlockStoreInterface store,
            NetworkParameters params) {
        if (params != null) {
            return params;
        }
        if (store == null) {
            return attestationPolicy;
        }
        try {
            NetworkParameters resolved = store.getParams();
            if (resolved != null) {
                return resolved;
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (UnsupportedOperationException legacyFixture) {
            // Minimal test/fixture stores predate chain parameters; the
            // process-local policy remains their compatibility source only.
        } catch (Exception unreadable) {
            return null;
        }
        return attestationPolicy;
    }

    /** Instance view used by callers/tests: counts under THIS service's chain. */
    boolean bridgeSidecarCountsForFinalityOnChain(AttestationData att,
            BlockStoreInterface store) {
        return bridgeSidecarCountsForFinality(att, store, networkParameters);
    }

    /**
     * H1: true when this vote's bridge sidecar is valid enough to COUNT toward
     * finality. The chain policy is passed explicitly (or resolved from this
     * store), never from a process-wide static: two contexts/chains sharing a
     * JVM must not overwrite each other's requirement. An absent policy fails
     * closed (the vote does not count).
     *
     * <p>Non-light-client chains keep the legacy behaviour (sidecar not
     * required). On a light-client chain a missing, malformed or unverifiable
     * sidecar is excluded, so no vote lacking a certificate-ready sidecar can
     * justify or finalize a checkpoint.</p>
     */
    static boolean bridgeSidecarCountsForFinality(AttestationData att,
            BlockStoreInterface store, NetworkParameters params) {
        NetworkParameters policy = finalityParams(store, params);
        if (policy == null) {
            // Fail closed: without chain parameters we cannot establish that
            // the sidecar is optional, so an unverifiable vote must not count.
            return false;
        }
        if (!policy.isBridgeLightClientEnabled()) {
            return true;
        }
        SidecarVerdict verdict = bridgeSidecarVerdict(att, store, policy);
        if (verdict == SidecarVerdict.UNAVAILABLE) {
            // F4: node-local missing data is not a vote verdict. Silently
            // excluding the vote made this node compute a smaller finality
            // denominator than its peers; defer until the commitments are
            // readable so every node reaches the same finalized epoch.
            throw new TransientCheckException(
                    "bridge checkpoint sidecar cannot be verified yet for slot "
                            + (att != null ? att.getSlot() : -1L));
        }
        return verdict == SidecarVerdict.VALID;
    }

    /** Compatibility overload: resolves chain policy from the store, never a static. */
    static boolean bridgeSidecarCountsForFinality(AttestationData att,
            BlockStoreInterface store) {
        return bridgeSidecarCountsForFinality(att, store, null);
    }

    /**
     * H1 intake check: verifies the bridge checkpoint sidecar before a gossiped
     * vote is persisted. A deterministically invalid sidecar is rejected; an
     * UNAVAILABLE one (unknown or lagging target data) is stored for a later
     * fold instead of throwing before the vote can be retained or counted once
     * the target arrives. Fold-time verification keeps the transient deferral
     * only for a proven canonical boundary whose durable data is unreadable.
     */
    private boolean verifyBridgeCheckpointSidecar(AttestationData att, BlockStoreInterface store) {
        if (!bridgeSidecarStructureValid(att, networkParameters)) {
            return false;
        }
        SidecarVerdict verdict = bridgeSidecarVerdict(att, store, networkParameters);
        boolean required = networkParameters != null
                && networkParameters.isBridgeLightClientEnabled();
        if (verdict == SidecarVerdict.UNAVAILABLE) {
            // Store for later fold: the fold gates on canonical boundaries and
            // defers only for canonical data that is unreadable.
            return true;
        }
        return required ? verdict == SidecarVerdict.VALID
                : verdict != SidecarVerdict.INVALID;
    }

    public boolean processVote(AttestationData att, BlockStoreInterface store) throws Exception {
        if (att == null || att.getValidatorPubkey() == null) {
            return false;
        }
        // 2026-12-23 review item 2: never store or relay a vote the consensus
        // byte bounds reject; otherwise one padded vote wedges every honest
        // proposer that embeds it.
        if (!att.withinByteBounds()) {
            log.warn("Rejecting oversized attestation from pubkey={} ({} bytes)",
                    Utils.HEX.encode(att.getValidatorPubkey()), att.serializedSize());
            return false;
        }
        String vkey = Utils.HEX.encode(att.getValidatorPubkey());

        // M3 (2026-12-03 review): a vote's SLOT is bounded by the wall clock.
        // There was no upper bound, so one far-future vote pinned LMD-GHOST to
        // an unreachable head and (because it also became the validator's
        // latest slot) cleared the slashing history window. One epoch of grace
        // absorbs ordinary clock/processing drift; a vote millions of slots
        // ahead is still rejected.
        long slotBound = SlotService.slotUpperBound()
                + Math.max(0L, networkParameters != null ? networkParameters.getSlotsPerEpoch() : 0L);
        if (att.getSlot() > slotBound) {
            log.warn("Rejecting far-future slot attestation from pubkey={} slot={} upperBound={}",
                    vkey, att.getSlot(), slotBound);
            return false;
        }

        // C-4 (2026-12-04 review): reject a SLOT far below the justified epoch
        // BEFORE any stake lookup or signature verification. The target-floor
        // check below already rejects a genuinely old vote (its target is old
        // too); a vote that claims a CURRENT target from a long-past slot is
        // internally inconsistent and is exactly the shape used to make every
        // request rewrite the voter's full persisted history (the
        // 60 MB-per-request flood). One epoch of grace keeps ordinary
        // out-of-order delivery accepted.
        long slotsPerEpoch = Math.max(1L, networkParameters.getSlotsPerEpoch());
        long justifiedEpochFloor = 0L;
        Checkpoint justifiedNow = getJustifiedCheckpoint();
        if (justifiedNow != null) {
            justifiedEpochFloor = justifiedNow.epoch;
        }
        // SLS-N1 (2026-12-16 review): att.getSlot() is a WALL-CLOCK slot; a
        // floor derived from a CHAIN epoch is a different unit and filters
        // almost nothing. Compare in the slot's own domain, with one epoch of
        // grace for normal out-of-order delivery.
        long slotFloor = Math.max(0L, SlotService.slotUpperBound() - 2L * slotsPerEpoch);
        // A laggard's vote is authentic at its assigned slot even when that slot
        // is old. Only a below-floor slot that is NOT the assigned slot is spam.
        AttestationScheduleService.View schedule;
        try {
            schedule = AttestationScheduleService.forVote(att, store, networkParameters);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            schedule = null;
        }
        boolean assignedSlot = schedule != null
                && schedule.epoch() == att.getEpoch()
                && schedule.assignedSlot(att.getValidatorPubkey()) == att.getSlot();
        if (att.getSlot() < 0 || (att.getSlot() < slotFloor && !assignedSlot)) {
            log.warn("Rejecting long-past slot attestation from pubkey={} slot={} floor={}",
                    vkey, att.getSlot(), slotFloor);
            return false;
        }

        // Cheap rejection FIRST: unknown/slashed/not-yet-active pubkeys are
        // dropped before any expensive work, so the endpoint cannot be spammed
        // with random-key garbage that forces a PQ signature verification
        // per request (DoS cost bound).
        if (stakeService.getEffectiveStake(att.getValidatorPubkey(), store) <= 0) {
            log.warn("Rejecting attestation from non-validator pubkey={} slot={}", vkey, att.getSlot());
            return false;
        }

        // Authenticate the attestation before it influences any state.
        if (schedule == null || !schedule.authentic(att, networkParameters)) {
            log.warn("Rejecting unauthenticated attestation from pubkey={} slot={}", vkey, att.getSlot());
            return false;
        }
        // Cheap sidecar structure FIRST (no store read, no PQ verify): a
        // missing required or malformed sidecar is rejected here; target
        // availability is checked later so an unknown/lagging target and a
        // conflicting vote can still be retained and become slashing evidence.
        if (!bridgeSidecarStructureValid(att, networkParameters)) {
            log.warn("Rejecting attestation with invalid bridge sidecar structure from pubkey={} slot={}",
                    vkey, att.getSlot());
            return false;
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
            return false;
        }

        // F-08 (2026-11-29 review): compare the target against the CHAIN epoch,
        // never the wall clock. `AttestationData.targetEpoch` is a chain epoch
        // (`ValidatorDutyService` writes `currentChainEpoch`), while the wall
        // epoch is millions of epochs higher — the old comparison could never
        // fire, so a validator could persist arbitrary future target epochs in
        // `casper/evotes_<pubkey>`. The bound is deliberately generous (the
        // inactivity window): a node whose chain epoch lags the signer's must
        // still accept and store a legitimate vote, while a +1000 bogus target
        // is rejected.
        //
        // K8 (sixth review): the chain-domain bound and the persisted
        // `evotes_` ceiling are NODE-LOCAL hardening, not a consensus change, so
        // they must not wait for the G5 bootstrap-window activation. Leaving
        // them gated made the shipped default looser than HEAD: an active
        // validator could persist an unbounded future target epoch. The bound is
        // deliberately generous (the inactivity/attestation window), so a
        // receiver that legitimately lags the signer still accepts live votes.
        //
        // SX-4 (2026-12-17 review): this check MUST run before the vote is
        // recorded. Recording first let one huge-target vote raise the prune
        // watermark and wipe the validator's real history, erasing a slashable
        // pair. Authentication and the slot/epoch consistency check above still
        // run first, so only a forged target is dropped here.
        long chainEpoch = SlotService.currentChainEpoch(store, networkParameters.getSlotsPerEpoch());
        if (isFarFutureTarget(att.getTargetEpoch(), chainEpoch)) {
            log.warn("Rejecting far-future attestation from pubkey={} slot={} targetEpoch={} chainEpoch={}",
                    vkey, att.getSlot(), att.getTargetEpoch(), chainEpoch);
            return false;
        }

        // C-3 (2026-12-04 review): the slashing gate runs after the vote is
        // authenticated and its target is proven reachable (SX-4), but BEFORE
        // the target-floor/stale rejection. A late conflicting vote must still
        // be slashed.
        if (slashIfConflicting(att, vkey, store)) {
            // 2026-12-21 review item 26: the vote is slashable, not invalid. It
            // is valid evidence and must still be accepted by the P2P relay
            // (which caches/serves the signed bytes and dedups re-delivery)
            // without letting a conflicting slot replace the validator's LMD
            // latest vote or being re-verified as a fresh vote.
            return true;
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
        // The floor itself is computed above, before any expensive work.
        if (att.getTargetEpoch() < justifiedEpochFloor) {
            log.warn("Rejecting below-justified attestation from pubkey={} slot={} target={} (justified epoch {})",
                    vkey, att.getSlot(), att.getTargetEpoch(), justifiedEpochFloor);
            return false;
        }

        // H1 intake verification: proof that a sidecar verifies over a known
        // canonical target may be absent on a lagging node. INVALID is rejected
        // deterministically; UNAVAILABLE is stored and counted later by the
        // fold once the canonical target data is readable.
        if (!verifyBridgeCheckpointSidecar(att, store)) {
            log.warn("Rejecting attestation with invalid bridge sidecar from pubkey={} slot={}",
                    vkey, att.getSlot());
            return false;
        }

        // FFG double vote: TWO DIFFERENT target checkpoints for the SAME target
        // epoch. K10 (2026-12-02) makes this slashable in
        // SlashingService.isDoubleVote form (b). The target was already
        // recorded by the slashing gate above (it runs FIRST so a late vote is
        // still evidence); this registry must never be skipped for a vote that
        // the stale/duplicate guard below is about to drop.
        if (noteVoteTarget(att.getTargetEpoch(), vkey, att.getTargetCheckpoint(), store)) {
            ghostService.markEquivocating(att.getValidatorPubkey());
        }

        // Ignore stale/duplicate votes; the latest vote is the highest slot seen.
        // A duplicate is ACCEPTED (known), not rejected: returning false made the
        // relay un-cache it and re-process every re-delivery at full ML-DSA cost.
        Long lastSlot = latestVotes.get(vkey);
        if (lastSlot != null && att.getSlot() <= lastSlot) {
            return true;
        }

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

        // Per-epoch record: the vote keeps counting toward its target epoch's
        // checkpoint even after this validator votes in later epochs. Populate
        // the maps only after the direct store writes above succeed: a write
        // failure must leave the latest-slot dedupe unchanged so Kafka/gossip
        // re-delivery can retry and persist the vote instead of being dropped.
        epochVoteTargets.computeIfAbsent(vkey, k -> new ConcurrentHashMap<>()).put(att.getTargetEpoch(),
                att.getTargetCheckpoint() != null ? att.getTargetCheckpoint() : Sha256Hash.ZERO_HASH);
        epochVoteSources.computeIfAbsent(vkey, k -> new ConcurrentHashMap<>()).put(att.getTargetEpoch(),
                att.getSourceCheckpoint() != null ? att.getSourceCheckpoint() : Sha256Hash.ZERO_HASH);
        persistEpochVotes(vkey, chainEpoch, store);
        persistFullAttestation(att, store);

        latestVotes.put(vkey, att.getSlot());
        latestVoteBeacons.put(vkey, att.getBeaconBlockHash());
        latestVoteSources.put(vkey, att.getSourceCheckpoint() != null ? att.getSourceCheckpoint() : Sha256Hash.ZERO_HASH);
        latestVoteTargets.put(vkey, att.getTargetCheckpoint() != null ? att.getTargetCheckpoint() : Sha256Hash.ZERO_HASH);

        // Kafka is the reliable vote transport (the gossip HTTP path proved
        // lossy under load — see AttestationStreamHandler). Relaying every
        // first-seen vote via HTTP on TOP of kafka triple-delivered each
        // attestation: receivers paid HTTP parse + signature verify + DB writes
        // per redundant copy, dominating CPU at ~0 useful blocks/min.
        if (!serverConfiguration.getRunKafkaStream()) {
            gossipService.broadcastAttestation(att);
        }
        return true;
    }

    /**
     * C-3 (2026-12-04 review): one slashing gate for gossip AND chain-visible
     * votes. It records the target (so the exclusion counts see it), proposes
     * the SLASHING block at most once per evidence digest, and reports whether
     * the vote was slashable.
     *
     * <p>The old marker was keyed by validator and never cleared, so a report
     * built on an abandoned branch permanently suppressed a real conflict on
     * the winning branch. Keying by the evidence pair lets a different
     * conflict be proposed while still deduping the same one.
     */
    boolean slashIfConflicting(AttestationData att, String vkey, BlockStoreInterface store)
            throws Exception {
        if (noteVoteTarget(att.getTargetEpoch(), vkey, att.getTargetCheckpoint(), store)) {
            ghostService.markEquivocating(att.getValidatorPubkey());
        }
        // Only a genuine double vote (same slot/different head, or same target
        // epoch/different target checkpoint), a surround vote, or a
        // commitment-withholding pair slashes. The slash is proposed as a
        // consensus BLOCKTYPE_SLASHING block (validated + applied by every
        // node), never by directly mutating local UTXO state.
        // 2026-12-20 review item 10: prune the history against the CHAIN epoch,
        // not the validator's newest target, so a filler vote cannot move the
        // cut. A chain read failure defers pruning entirely (never falls back
        // to newest target, which could erase a valid evidence pair).
        long chainEpoch = -1L;
        if (store != null) {
            try {
                chainEpoch = SlotService.currentChainEpoch(store, networkParameters.getSlotsPerEpoch());
            } catch (Exception e) {
                chainEpoch = -1L;
            }
        }
        AttestationData evidence = slashingService.checkDoubleVote(att, chainEpoch);
        if (evidence == null) {
            // C4 (latest review): surround slashing must actually be PROPOSED,
            // not just accepted by the verifier. The signing guard now refuses
            // both surround directions and the source is ancestry-bound, so a
            // pure epoch-containment pair is equivocation, not a reorg
            // regression.
            evidence = slashingService.checkSurroundVote(att, null, chainEpoch);
        }
        if (evidence == null) {
            evidence = slashingService.checkRandaoWithholding(att, chainEpoch);
        }
        if (evidence == null) {
            return false;
        }
        log.warn("Slashing: slashable vote by pubkey={} slot={}", vkey, att.getSlot());
        ghostService.markEquivocating(att.getValidatorPubkey());

        String key = slashingEvidenceKey(vkey, evidence, att);
        if (!slashingReported.add(key)) {
            log.debug("Slashing evidence for pubkey={} already reported", vkey);
            return true;
        }
        if (slashingReported.size() > 8192) {
            // Bounded: an attacker cannot grow the dedupe set without bound.
            slashingReported.clear();
        }
        try {
            stakeService.submitSlashing(evidence, att, store);
        } catch (Exception e) {
            // H2: a failed submit must not suppress this evidence forever.
            slashingReported.remove(key);
            throw e;
        }
        return true;
    }

    /**
     * M3 (2026-12-04 review): the "already reported" marker is per piece of
     * EVIDENCE, not per validator. A lost/failed SLASHING proposal for one
     * conflict used to suppress re-reporting until restart, so the same
     * validator's NEXT conflict (or the same one after a reorg) was dropped.
     */
    static String slashingEvidenceKey(String validatorHex, AttestationData evidence, AttestationData current) {
        // Dedupe per (validator, target epoch): every vote in one target epoch
        // that conflicts with another describes the same offence, so it must
        // produce ONE proposal. A different epoch (or the same epoch after
        // clearSlashingReport) is a fresh report. The old key was the validator
        // alone, which suppressed every later epoch until restart.
        long e1 = evidence != null ? evidence.getTargetEpoch() : -1L;
        long e2 = current != null ? current.getTargetEpoch() : -1L;
        long epoch = Math.max(e1, e2);
        return validatorHex + "|" + epoch;
    }

    /**
     * C-3: propose a slashing block for conflicting targets that are visible
     * only on the confirmed chain. Only validators whose chain view contains
     * two different targets for one epoch are touched, so a normal walk costs
     * two hash-map scans and no signature work.
     */
    void slashChainVisibleConflicts(Map<String, AttestationData> included,
            BlockStoreInterface store) {
        if (slashingService == null || stakeService == null) {
            return;
        }
        java.util.Map<String, java.util.Map<Long, java.util.Set<String>>> targets =
                new java.util.HashMap<>();
        java.util.Map<String, java.util.List<AttestationData>> copies = new java.util.HashMap<>();
        for (VoteCopy copy : orderedCopies(included)) {
            AttestationData a = copy.att;
            if (a == null || a.getValidatorPubkey() == null) {
                continue;
            }
            String vkey = Utils.HEX.encode(a.getValidatorPubkey());
            copies.computeIfAbsent(vkey, k -> new ArrayList<>()).add(a);
            Sha256Hash target = a.getTargetCheckpoint();
            if (target == null || Sha256Hash.ZERO_HASH.equals(target)) {
                continue;
            }
            targets.computeIfAbsent(vkey, k -> new java.util.HashMap<>())
                    .computeIfAbsent(a.getTargetEpoch(), k -> new java.util.HashSet<>())
                    .add(target.toString());
        }
        java.util.Set<String> checkedValidators = new HashSet<>();
        for (Map.Entry<String, java.util.List<AttestationData>> entry : copies.entrySet()) {
            String vkey = entry.getKey();
            java.util.Map<Long, java.util.Set<String>> perEpoch = targets.get(vkey);
            if (perEpoch == null) {
                continue;
            }
            boolean conflicting = false;
            for (AttestationData a : entry.getValue()) {
                java.util.Set<String> seen = perEpoch.get(a.getTargetEpoch());
                if (seen != null && seen.size() >= 2) {
                    conflicting = true;
                    break;
                }
            }
            if (!conflicting) {
                // Same target epoch/checkpoint with different signed vote data
                // is also slashable, regardless of which copy counted.
                java.util.Map<Long, java.util.Set<Sha256Hash>> hashes = new java.util.HashMap<>();
                for (AttestationData a : entry.getValue()) {
                    if (a.getTargetCheckpoint() == null
                            || Sha256Hash.ZERO_HASH.equals(a.getTargetCheckpoint())) {
                        continue;
                    }
                    hashes.computeIfAbsent(a.getTargetEpoch(), k -> new java.util.HashSet<>())
                            .add(a.getMessageHash());
                }
                for (java.util.Set<Sha256Hash> hs : hashes.values()) {
                    if (hs.size() >= 2) {
                        conflicting = true;
                        break;
                    }
                }
            }
            if (!conflicting || !checkedValidators.add(vkey)) {
                continue;
            }
            for (AttestationData a : entry.getValue()) {
                try {
                    slashIfConflicting(a, vkey, store);
                } catch (Exception e) {
                    log.warn("On-chain slashing check failed for pubkey={} slot={}: {}",
                            vkey, a.getSlot(), e.getMessage());
                }
            }
        }
    }

    /**
     * H2 (2026-12-03 review): a SLASHING container that is unwound no longer
     * reports the offence, so this node must be allowed to propose it again.
     * Clearing the "already reported" marker keeps a reorg from permanently
     * suppressing the slashing block.
     */
    public void clearSlashingReport(Block slashingBlock) {
        if (slashingBlock == null || slashingBlock.getTransactions() == null
                || slashingBlock.getTransactions().isEmpty()) {
            return;
        }
        try {
            Transaction tx = slashingBlock.getTransactions().get(0);
            if (!StakeService.SLASHING_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
                return;
            }
            @SuppressWarnings("unchecked")
            java.util.Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), java.util.Map.class);
            Object raw = data.get("attestation1");
            if (!(raw instanceof java.util.Map)) {
                return;
            }
            Object pk = ((java.util.Map<?, ?>) raw).get("validatorPubkey");
            if (pk != null) {
                String rawPk = String.valueOf(pk);
                // C-3: markers are keyed by the validator's hex pubkey; the
                // serialized JSON field is base64, so the old direct lookup
                // never matched and the marker was never cleared.
                slashingReported.remove(rawPk);
                slashingReported.removeIf(k -> k.startsWith(rawPk + "|"));
                try {
                    String hex = Utils.HEX.encode(java.util.Base64.getDecoder().decode(rawPk));
                    slashingReported.remove(hex);
                    slashingReported.removeIf(k -> k.startsWith(hex + "|"));
                } catch (Exception notBase64) {
                    // already hex or another encoding
                }
            }
        } catch (Exception e) {
            log.debug("Could not clear slashing report for {}: {}",
                    slashingBlock.getHash(), e.getMessage());
        }
    }

    /**
     *
     * <p>K8 (sixth review): the upper bound is unconditional. It used to be
     * applied only after G5 activation, which left the shipped default able to
     * persist unbounded future targets in {@code casper/evotes_<pubkey>} (and in
     * the in-memory maps). The bound is chain-derived
     * ({@code currentChainEpoch + FAR_FUTURE_TARGET_SLACK_EPOCHS}), not
     * wall-clock, and is wide enough that a receiver lagging by the whole
     * inactivity/attestation window still retains a peer's live vote.
     */
    void persistEpochVotes(String vkey, long currentChainEpoch, BlockStoreInterface store) {
        try {
            // Node-local persistence pruning, not a consensus verdict: use the
            // ledger accessor so persisting votes never adds an extra chain read.
            Checkpoint fin = getLastFinalizedCheckpoint();
            long floor = fin != null ? fin.epoch - 1 : 0;
            long ceiling = currentChainEpoch + FAR_FUTURE_TARGET_SLACK_EPOCHS;
            ConcurrentHashMap<Long, Sha256Hash> tgts = epochVoteTargets.get(vkey);
            ConcurrentHashMap<Long, Sha256Hash> srcs = epochVoteSources.get(vkey);
            StringBuilder sb = new StringBuilder();
            if (tgts != null) {
                for (Map.Entry<Long, Sha256Hash> en : tgts.entrySet()) {
                    if (en.getKey() < floor || en.getKey() > ceiling) {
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
        // K8 (sixth review): bound the in-memory maps ABOVE too. The receive
        // path now rejects a far-future target, but an entry admitted before this
        // node caught up (or restored from an older build) must not live forever.
        long ceiling = currentEpoch + FAR_FUTURE_TARGET_SLACK_EPOCHS;
        for (ConcurrentHashMap<Long, Sha256Hash> m : epochVoteTargets.values()) {
            m.keySet().removeIf(e -> e < floor || e > ceiling);
        }
        for (ConcurrentHashMap<Long, Sha256Hash> m : epochVoteSources.values()) {
            m.keySet().removeIf(e -> e < floor || e > ceiling);
        }
        pruneEquivocationState(floor, store);
    }

    // ---- FFG equivocation: detection, durable markers, exclusion -----------

    /** Durable key for a per-(epoch, validator) equivocation marker. */
    static String equivocatorKey(long epoch, String vkey) {
        return "eq_" + String.format("%010d", epoch) + "_" + vkey;
    }

    /** Durable key for CHAIN-VISIBLE equivocation (M1 consensus exclusion). */
    static String chainEquivocatorKey(long epoch, String vkey) {
        return chainEquivocatorKey(epoch, null, vkey);
    }

    /**
     * 2026-12-09 review: branch-keyed form. Evidence seen while confirming one
     * branch must not exclude a validator from another branch's count; the
     * epoch-only key let a losing sibling's marker reduce the winning branch's
     * stake.
     */
    static String chainEquivocatorKey(long epoch, Sha256Hash anchor, String vkey) {
        String prefix = CHAIN_EQ_PREFIX + String.format("%010d", epoch) + "_";
        return anchor == null ? prefix + vkey : prefix + anchor + "_" + vkey;
    }

    /**
     * K12: the identity of the chain state a store reads. A database store is
     * keyed by catalog/schema (every {@code StoreService.getStore()} call
     * opens a new wrapper around the same database), any other store by its
     * own identity (test doubles, in-memory stores). A database store whose
     * identity cannot be read uses one shared fallback partition for that call
     * (never the wrapper instance). Null is one shared key so a caller that has
     * not resolved a store yet still has a place to record evidence.
     */
    public static Object storeKey(BlockStoreInterface store) {
        if (store == null) {
            return UNKNOWN_STORE_KEY;
        }
        if (!(store instanceof net.bigtai.store.DatabaseFullBlockStoreBase db)) {
            return store;
        }
        // The catalog/schema pair is stable for a database but reading it per
        // vote is avoidable; memoize it per store instance. (StoreService may
        // hand out a new wrapper per call, but each wrapper opens once.)
        Object cached = STORE_KEYS.get(store);
        if (cached != null) {
            return cached;
        }
        Object key;
        try {
            java.sql.Connection connection = db.getConnection();
            String catalog = connection.getCatalog();
            String schema = connection.getSchema();
            key = "db:" + (catalog == null ? "" : catalog) + "/"
                    + (schema == null ? "" : schema);
        } catch (Exception e) {
            // A shared fallback, NOT the wrapper instance: a fresh wrapper per
            // getStore() call would otherwise add a permanent registry entry
            // (and lose the evidence) on every call. Do NOT cache the fallback:
            // a transient read failure must not pin this store to the shared
            // partition for its whole lifetime — the next successful read
            // caches the real key.
            log.debug("store identity read failed; using the shared unknown-DB partition: {}",
                    e.getMessage());
            return UNKNOWN_DB_STORE_KEY;
        }
        STORE_KEYS.put(store, key);
        return key;
    }

    private static EquivocationState stateFor(BlockStoreInterface store) {
        return EQUIVOCATION_STATES.computeIfAbsent(storeKey(store), k -> new EquivocationState());
    }

    /** Clears the whole equivocation registry (idempotent reload + test isolation). */
    static void resetEquivocationState() {
        EQUIVOCATION_STATES.clear();
    }

    /** Clears only the registry of one store (K12 context isolation). */
    static void resetEquivocationState(BlockStoreInterface store) {
        EQUIVOCATION_STATES.remove(storeKey(store));
    }

    /**
     * Records a vote target for (epoch, validator). Returns {@code true} when
     * this vote is (or repeats) evidence of FFG equivocation: a second distinct
     * NON-ZERO target checkpoint for the same target epoch, or a validator
     * already condemned by a durable marker (e.g. detected before a restart).
     * Null/zero targets are malformed and never count as evidence.
     *
     * <p>The first detection persists {@code eq_<epoch>_<pubkey>} under the
     * {@code casper} service and logs once. The pair is slash evidence (form
     * (b) of {@link SlashingService#isDoubleVote}); consensus counting does not
     * consult this gossip-fed registry (the chain fold selects the first valid
     * embedded copy).
     */
    static boolean noteVoteTarget(long epoch, String vkey, Sha256Hash target,
            BlockStoreInterface store) {
        if (vkey == null || target == null || Sha256Hash.ZERO_HASH.equals(target)) {
            return false;
        }
        EquivocationState state = stateFor(store);
        if (!state.storeLoaded.contains(epoch)) {
            loadPersistedEquivocators(epoch, store);
        }
        Map<String, Set<Sha256Hash>> seen =
                state.seenVoteTargets.computeIfAbsent(epoch, k -> new ConcurrentHashMap<>());
        Set<Sha256Hash> targets = seen.computeIfAbsent(vkey, k -> ConcurrentHashMap.newKeySet());
        targets.add(target);
        if (targets.size() < 2) {
            // First target seen for this epoch — but a marker persisted before a
            // restart may already condemn this validator: its vote is evidence
            // of a conflict this in-memory view cannot see.
            return isEquivocator(epoch, vkey, store);
        }
        Set<String> eqs = state.equivocators.computeIfAbsent(epoch, k -> ConcurrentHashMap.newKeySet());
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
            log.warn("EQUIVOCATION EVIDENCE: pubkey={} signed {} conflicting target checkpoints "
                    + "for epoch {} {} — retained as slash evidence",
                    vkey, targets.size(), epoch, targets);
        }
        return true;
    }

    /** The equivocators for {@code epoch}, loading durable markers lazily once. */
    static Set<String> equivocatorsForEpoch(long epoch, BlockStoreInterface store) {
        EquivocationState state = stateFor(store);
        if (!state.storeLoaded.contains(epoch)) {
            loadPersistedEquivocators(epoch, store);
        }
        Set<String> eqs = state.equivocators.get(epoch);
        return eqs == null ? java.util.Collections.emptySet() : eqs;
    }

    /** Whether this validator signed conflicting targets for {@code epoch}. */
    static boolean isEquivocator(long epoch, String vkey, BlockStoreInterface store) {
        return vkey != null && equivocatorsForEpoch(epoch, store).contains(vkey);
    }

    /**
     * M1: whether a conflicting pair is visible in CHAIN evidence for
     * {@code epoch} (embedded attestations, or the durable marker written from
     * them). Consensus counting uses this, never {@link #isEquivocator}: a
     * gossip-only conflict must not remove stake from the chain-derived count.
     */
    static boolean isChainEquivocator(long epoch, String vkey, BlockStoreInterface store) {
        if (vkey == null) {
            return false;
        }
        EquivocationState state = stateFor(store);
        if (!state.chainStoreLoaded.contains(epoch)) {
            loadPersistedChainEquivocators(epoch, store);
        }
        Set<String> eqs = state.chainEquivocators.get(epoch);
        return eqs != null && eqs.contains(vkey);
    }

    /** Record the chain-visible equivocators of one ancestry view durably. */
    static void recordChainEquivocators(Map<Long, Set<String>> chainEquivocators,
            Sha256Hash anchor, BlockStoreInterface store) {
        if (chainEquivocators == null || chainEquivocators.isEmpty()) {
            return;
        }
        EquivocationState state = stateFor(store);
        for (Map.Entry<Long, Set<String>> e : chainEquivocators.entrySet()) {
            Long epoch = e.getKey();
            if (epoch == null || e.getValue() == null || e.getValue().isEmpty()) {
                continue;
            }
            Set<String> inMemory = state.chainEquivocators.computeIfAbsent(epoch,
                    k -> ConcurrentHashMap.newKeySet());
            for (String vkey : e.getValue()) {
                if (vkey == null) {
                    continue;
                }
                // F7 (2026-12-05 review): deduplicate on (epoch, anchor, vkey),
                // not on (epoch, vkey). Branch-keyed rows must be written for
                // every ancestry view; the epoch-only set only suppresses the
                // legacy marker write.
                boolean firstForEpoch = inMemory.add(vkey);
                if (store == null) {
                    continue;
                }
                try {
                    // Branch-keyed row (the consensus read) plus the legacy
                    // epoch-only row for non-finality readers.
                    store.savePosState("casper", chainEquivocatorKey(epoch, anchor, vkey),
                            "chain".getBytes(StandardCharsets.UTF_8));
                    if (firstForEpoch) {
                        store.savePosState("casper", chainEquivocatorKey(epoch, vkey),
                                "chain".getBytes(StandardCharsets.UTF_8));
                    }
                } catch (Exception ex) {
                    log.warn("Failed to persist chain equivocation marker for epoch {} pubkey={}",
                            epoch, vkey, ex);
                }
            }
        }
    }

    /**
     * The chain-visible equivocators recorded for {@code epoch} on the branch
     * identified by {@code anchor}. A store failure defers rather than silently
     * shrinking the count.
     */
    static Set<String> chainEquivocatorsForBranch(long epoch, Sha256Hash anchor,
            BlockStoreInterface store) {
        if (store == null || anchor == null) {
            return java.util.Collections.emptySet();
        }
        String prefix = CHAIN_EQ_PREFIX + String.format("%010d", epoch) + "_" + anchor + "_";
        try {
            Map<String, byte[]> rows = store.getPosStateByServicePrefix("casper", prefix);
            if (rows == null || rows.isEmpty()) {
                return java.util.Collections.emptySet();
            }
            Set<String> out = new java.util.HashSet<>();
            for (String key : rows.keySet()) {
                if (key != null && key.startsWith(prefix)) {
                    out.add(key.substring(prefix.length()));
                }
            }
            return out;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "chain equivocation markers are not readable", e);
        }
    }

    /** One-time (per epoch) lazy load of durable {@code ceq_} markers. */
    private static void loadPersistedChainEquivocators(long epoch, BlockStoreInterface store) {
        if (store == null) {
            return;
        }
        try {
            Map<String, byte[]> rows =
                    store.getPosStateByServicePrefix("casper", chainEquivocatorKey(epoch, ""));
            EquivocationState state = stateFor(store);
            if (rows != null && !rows.isEmpty()) {
                Set<String> eqs = state.chainEquivocators.computeIfAbsent(epoch,
                        k -> ConcurrentHashMap.newKeySet());
                for (String key : rows.keySet()) {
                    int sep = key.indexOf('_', CHAIN_EQ_PREFIX.length());
                    if (key.startsWith(CHAIN_EQ_PREFIX) && sep > 0 && sep + 1 < key.length()) {
                        eqs.add(key.substring(sep + 1));
                    }
                }
            }
            state.chainStoreLoaded.add(epoch);
        } catch (Exception e) {
            log.warn("Failed to load persisted chain equivocation markers for epoch {}", epoch, e);
        }
    }

    /** One-time (per epoch) lazy load of durable {@code eq_<epoch>_*} markers. */
    private static void loadPersistedEquivocators(long epoch, BlockStoreInterface store) {
        if (store == null) {
            return; // nothing to load; keep pending so a later store resolves it
        }
        try {
            Map<String, byte[]> rows =
                    store.getPosStateByServicePrefix("casper", equivocatorKey(epoch, ""));
            EquivocationState state = stateFor(store);
            if (rows != null && !rows.isEmpty()) {
                Set<String> eqs = state.equivocators.computeIfAbsent(epoch,
                        k -> ConcurrentHashMap.newKeySet());
                for (String key : rows.keySet()) {
                    int sep = key.indexOf('_', 3);
                    if (key.startsWith("eq_") && sep > 0 && sep + 1 < key.length()) {
                        eqs.add(key.substring(sep + 1));
                    }
                }
            }
            state.storeLoaded.add(epoch);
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
        EquivocationState state = stateFor(store);
        state.seenVoteTargets.keySet().removeIf(e -> e < floor);
        state.equivocators.keySet().removeIf(e -> e < floor);
        state.storeLoaded.removeIf(e -> e < floor);
        state.loggedEpochs.removeIf(e -> e < floor);
        state.chainEquivocators.keySet().removeIf(e -> e < floor);
        state.chainStoreLoaded.removeIf(e -> e < floor);
        if (store == null || floor <= 0) {
            return;
        }
        try {
            store.deletePosStateByServiceKeyRange("casper",
                    equivocatorKey(0, ""), equivocatorKey(floor, ""));
            store.deletePosStateByServiceKeyRange("casper",
                    chainEquivocatorKey(0, ""), chainEquivocatorKey(floor, ""));
        } catch (Exception e) {
            log.debug("Failed to prune equivocation markers below epoch {}", floor, e);
        }
    }

    /** Chain policy for the static embedded-attestation walks; unset outside Spring (plain signature check). */
    private static volatile NetworkParameters attestationPolicy;

    @jakarta.annotation.PostConstruct
    void initAttestationPolicy() {
        attestationPolicy = networkParameters;
    }

    /**
     * Sets the chain policy for the static attestation walks outside Spring
     * (tests, tools). Attestation signatures are chain-bound (L0-2), so with no
     * policy those walks verify nothing and fail closed.
     */
    public static void useAttestationPolicy(NetworkParameters params) {
        attestationPolicy = params;
    }

    static boolean authentic(AttestationData att) {
        NetworkParameters p = attestationPolicy;
        // L0-2: the signature is chain-bound, so it cannot be checked without
        // the chain parameters. No policy means no verdict: fail closed.
        // Slot assignment is validated against the frozen seat schedule on the
        // connect/intake paths; this signature-only gate keeps balanced votes
        // from being dropped from chain walks.
        return p != null && att != null && att.verifySignature(p);
    }

    /**
     * Verifies the attestation signature against its declared validator key.
     * Duty-slot assignment is validated separately against the frozen seat
     * schedule on the consensus and slashing-apply paths.
     */
    public boolean verifyAttestation(AttestationData att) {
        return att != null && att.verifySignature(networkParameters);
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
     * size (each attestation is a signed JSON payload of roughly 4.6 KB). 2026-12-22
     * review item 8: the old 1024 could exceed the 1 MiB transaction cap once
     * ~220 validators had un-embedded votes, making every honest beacon Invalid.
     * 180 keeps the SlotData transaction below the cap. Selection is deterministic (newest slots first, pubkey
     * tie-break) so the commitment root always matches the embedded set.
     */
    public static final int MAX_ATTESTATIONS_PER_BEACON = 180;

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
            byte[] json = net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(att);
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
                    AttestationData att = net.bigtai.utils.Json.jsonmapper()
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
     * C6 (2026-12-09 review): keep only the votes that
     * {@code ServiceBaseCheck.verifyEmbeddedAttestations} will accept for a
     * beacon at {@code beaconSlot}. A proposer that embeds a vote from a newly
     * activated validator (not in the {@code E-2} election set) or a vote past
     * the inclusion window makes the WHOLE beacon invalid, so one such vote can
     * wedge the chain during a finality stall.
     *
     * <p>The predicate mirrors validation: own-epoch vote, at or before the
     * beacon slot, not a far-future target, inside
     * {@link #voteEmbeddingWithinInclusionWindow} on the beacon's own
     * chainlength, and (when the election set is derivable) a member of it.
     */
    public static List<AttestationData> embeddableAttestations(List<AttestationData> candidates,
            long beaconSlot, long embeddingChainlength, long chainEpoch,
            java.util.Collection<StakeRecord> electionSet, NetworkParameters params) {
        List<AttestationData> out = new ArrayList<>();
        if (candidates == null || candidates.isEmpty()) {
            return out;
        }
        long slotsPerEpoch = params.getSlotsPerEpoch();
        Set<String> active = new HashSet<>();
        if (electionSet != null) {
            for (StakeRecord record : electionSet) {
                if (record != null && record.getPubkey() != null) {
                    active.add(Utils.HEX.encode(record.getPubkey()));
                }
            }
        }
        Set<Sha256Hash> seen = new HashSet<>();
        for (AttestationData a : candidates) {
            if (a == null || a.getValidatorPubkey() == null || a.getMessageHash() == null) {
                continue;
            }
            if (a.getSlot() < 0 || a.getSlot() > beaconSlot) {
                continue;
            }
            if (a.getEpoch() != params.getEpochForSlot(a.getSlot())) {
                continue;
            }
            if (chainEpoch >= 0 && a.getTargetEpoch() > chainEpoch + FAR_FUTURE_TARGET_SLACK_EPOCHS) {
                continue;
            }
            if (embeddingChainlength >= 0) {
                if (!voteEmbeddingWithinInclusionWindow(embeddingChainlength, a.getTargetEpoch(), slotsPerEpoch)) {
                    continue;
                }
            } else if (chainEpoch >= 0
                    && a.getTargetEpoch() < chainEpoch - ATTESTATION_LOOKBACK_EPOCHS) {
                continue;
            }
            // Consensus byte bounds are symmetric between proposer and
            // verifier: never embed a vote validation would reject.
            if (!a.withinByteBounds()) {
                continue;
            }
            if (!active.isEmpty() && !active.contains(Utils.HEX.encode(a.getValidatorPubkey()))) {
                continue;
            }
            if (!seen.add(a.getMessageHash())) {
                continue;
            }
            if (!a.verifySignature(params)) {
                continue;
            }
            out.add(a);
            if (out.size() >= MAX_ATTESTATIONS_PER_BEACON) {
                break;
            }
        }
        return out;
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
                net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                        .parseChecked(b.getTransactions().get(0).getData());
                cursor = ri.getPrevRewardHash();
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

    /**
     * The leak is VALUE-REAL since the 2026-12-01 H3 fix: a leaked validator's
     * bonded output(s) are burned and a replacement bond of the REDUCED value is
     * minted to the same chain-recorded withdrawal credentials, so the recorded
     * stake weight and the withdrawable bonded value agree at exit. It is
     * unconditionally enabled (fresh genesis; every node runs the same image).
     */
    public static final boolean INACTIVITY_LEAK_ENABLED = true;
    /** pos_state service namespace for the real inactivity leak bookkeeping. */
    public static final String LEAK_SERVICE = "leak";
    /** Output index of the store-level replacement bond minted by the leak. */
    static final long LEAK_MINT_OUTPUT_INDEX = 0L;
    /** Synthetic output index for the protocol reserve transfer of leaked value. */
    public static final long LEAK_SINK_OUTPUT_INDEX = 1L;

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
    private static final BigInteger TWO = BigInteger.valueOf(2);
    private static final BigInteger THREE = BigInteger.valueOf(3);

    /**
     * The strict Casper rule is {@code voted * 3 > total * 2} — MORE than two
     * thirds. The old {@code voted >= floor(2T/3)} comparison accepted exactly
     * 2/3 and rounded the bar down for most totals; it is gone.
     */
    static boolean isSupermajority(BigInteger votedStake, BigInteger totalStake) {
        if (votedStake == null || totalStake == null || totalStake.signum() <= 0) {
            return false;
        }
        return votedStake.multiply(THREE).compareTo(totalStake.multiply(TWO)) > 0;
    }

    /**
     * N3 (2026-11-30 review): the highest FINALIZED epoch within
     * {@code [chainEpoch - maxLagEpochs, chainEpoch]} as a pure function of
     * {@code beacon}'s reward ancestry.
     *
     * <p>Earlier versions read this node's persisted {@code casper/ckpt_<epoch>}
     * rows. Those rows are written only when the node itself counted enough
     * votes to finalize, so a node that had seen the finalizing attestations and
     * one that had not disagreed about the same beacon. This helper reads
     * neither the {@code ckpt_} rows nor {@code randao/fsep}: it takes the
     * embedded attestations carried by the beacon's own ancestry
     * ({@link #includedAttestationsFrom}), derives each epoch's boundary from
     * that same ancestry ({@link #epochBoundaryHash}), and applies the
     * consecutive-epoch FFG link against the ancestry-derived active set.
     *
     * <p>The consecutive-link certificate is deliberately conservative: it only
     * reports an epoch final when the chain itself carries votes for both the
     * target and its parent plus a supermajority source link. A missed link
     * keeps the bootstrap window open for another epoch (liveness-safe) instead
     * of trusting a node-local marker.
     *
     * @return the highest finalized epoch in the window, or {@code -1}
     */
    public static long finalizedEpochOnAncestry(Block beacon, BlockStoreInterface store,
            long slotsPerEpoch, long chainEpoch, long maxLagEpochs) {
        if (beacon == null || store == null || slotsPerEpoch <= 0 || chainEpoch < 0) {
            return -1L;
        }
        try {
            long beaconChainlength = chainlengthOfBlock(beacon, store);
            if (beaconChainlength < 0) {
                return -1L;
            }
            long lowest = Math.max(1L, chainEpoch - Math.max(0L, maxLagEpochs));
            Map<String, AttestationData> included = includedAttestationsFrom(beacon.getHash(), store,
                    slotsPerEpoch);
            if (included.isEmpty()) {
                return -1L;
            }
            Map<Long, Set<String>> equivocators = chainEquivocators(included);
            long best = -1L;
            for (long epoch = lowest; epoch <= chainEpoch; epoch++) {
                if (isEpochFinalizedOnAncestry(epoch, beacon, beaconChainlength, slotsPerEpoch, included,
                        equivocators, store)) {
                    best = epoch;
                }
            }
            return best;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            // FIN-4 (review 2026-12-05): an unreadable ancestry is missing chain
            // state, not "nothing finalized". Swallowing it released withdrawals
            // at a different height on this node than on its peers.
            throw e;
        } catch (Exception e) {
            if (e instanceof net.bigtai.exception.BlockStoreException) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "ancestry-derived finality is not readable for " + beacon.getHashAsString(), e);
            }
            log.debug("Ancestry-derived finality failed for beacon {}: {}", beacon.getHashAsString(),
                    e.getMessage());
            return -1L;
        }
    }

    /**
     * H10 (2026-12-01 review): has this ancestry EVER finalized an epoch?
     *
     * <p>The old bootstrap-window rule only looked at the last
     * {@code BOOTSTRAP_FINALITY_LAG_EPOCHS} epochs, so a finality stall longer
     * than that lag reopened a window the chain had already left. This helper
     * answers the one-way question — <em>is there a finalized epoch anywhere on
     * the ancestry?</em> — from the same embedded-attestation facts as
     * {@link #finalizedEpochOnAncestry}, never from a local
     * {@code casper/ckpt_<epoch>} row or {@code randao/fsep} marker.
     *
     * <p>It performs a single bounded ancestry walk that collects both the
     * embedded attestations and the epoch-boundary map, then tests only the
     * epochs that the collected votes actually name. Scanning every epoch from
     * genesis would be quadratic on a mature chain and is unnecessary: an
     * epoch with no vote targeting it or its successor cannot be final.
     *
     * <p>The walk is bounded by {@link #EVER_FINALIZED_MAX_STEPS}, matching the
     * process-wide ancestry-walk guards ({@code FORK_POINT_MAX_STEPS},
     * {@code MAX_ANCESTRY_WALK}). Within that horizon the answer is a pure
     * function of the ancestry; past it the chain itself is outside every
     * bounded replay path.
     *
     * @return the highest finalized epoch on the ancestry, or {@code -1}
     */
    public static long finalizedEpochAnywhereOnAncestry(Block beacon, BlockStoreInterface store,
            long slotsPerEpoch, long chainEpoch) {
        return finalityOnAncestry(beacon, store, slotsPerEpoch, chainEpoch).highestFinalizedEpoch;
    }

    /**
     * H10 (2026-12-02 review): the ever-finalized answer plus whether the walk
     * actually covered the ancestry.
     *
     * <p>A caller that closes the bootstrap window on "an epoch finalized"
     * cannot treat "I could not finish the walk" as "nothing finalized": the
     * walk is capped at {@link #EVER_FINALIZED_MAX_STEPS} and a missing block or
     * unreadable reward header stops it early, and both used to reopen the
     * bootstrap window on a mature chain. {@code complete == false} means the
     * absence of a finalized epoch is unproven, so the window must stay closed.
     */
    public static final class AncestryFinality {
        public final long highestFinalizedEpoch;
        public final boolean complete;
        /** True when the ONLY reason the walk is incomplete is the shared step cap. */
        public final boolean truncatedAtCap;

        public AncestryFinality(long highestFinalizedEpoch, boolean complete) {
            this(highestFinalizedEpoch, complete, false);
        }

        public AncestryFinality(long highestFinalizedEpoch, boolean complete, boolean truncatedAtCap) {
            this.highestFinalizedEpoch = highestFinalizedEpoch;
            this.complete = complete;
            this.truncatedAtCap = truncatedAtCap;
        }
    }

    /**
     * The highest epoch finalized on a tip's own reward ancestry, together
     * with the boundary block that carries it. No in-memory checkpoint table
     * or node-local vote cache is consulted: every node reading the same
     * ancestry derives the same anchor, or an incomplete read throws so the
     * caller defers instead of guessing.
     */
    public record ChainFinalityAnchor(long epoch, Sha256Hash blockHash, long chainlength) {
    }

    /** One bounded ancestry pass: embedded votes, epoch boundaries, finalized epoch. */
    private static final class AncestryFinalityScan {
        long highestFinalizedEpoch = -1L;
        /** False when the walk stopped early (cap, missing block, bad header). */
        boolean complete = true;
        boolean truncatedAtCap = false;
        final IncludedVotes included = new IncludedVotes();
        final Map<Long, Sha256Hash> boundaries = new HashMap<>();
        /** Verified floor baseline when the walk terminated at a floor terminator. */
        net.bigtai.store.VerifiedFloorBaseline floorBaseline;
    }

    /**
     * The ever-finalized scan with an explicit completeness flag. A chain too
     * young to have a boundary epoch is legitimately empty ({@code complete}),
     * while a truncated or failed walk is not.
     */
    public static AncestryFinality finalityOnAncestry(Block beacon, BlockStoreInterface store,
            long slotsPerEpoch, long chainEpoch) {
        return finalityOnAncestry(beacon, store, slotsPerEpoch, chainEpoch, (Long) null);
    }

    /** Era-aware body overload: validates a floor terminator against the configured era. */
    public static AncestryFinality finalityOnAncestry(Block beacon, BlockStoreInterface store,
            long slotsPerEpoch, long chainEpoch, long expectedEraId) {
        if (expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        return finalityOnAncestry(beacon, store, slotsPerEpoch, chainEpoch,
                Long.valueOf(expectedEraId));
    }

    private static AncestryFinality finalityOnAncestry(Block beacon, BlockStoreInterface store,
            long slotsPerEpoch, long chainEpoch, Long expectedEraId) {
        if (beacon == null) {
            return new AncestryFinality(-1L, true);
        }
        long cl = chainlengthOfBlock(beacon, store);
        return finalityOnAncestry(beacon.getHash(), cl, store, slotsPerEpoch, chainEpoch,
                expectedEraId);
    }

    /**
     * Chain-derived finalized anchor for fork-choice / confirmation gates.
     * Returns {@code null} when the tip is too young to have finalized an
     * epoch (epoch 0 is the shared genesis floor, not a competing branch
     * condition). An incomplete or unreadable ancestry scan throws
     * {@link net.bigtai.server.data.TransientCheckException}; absence of a
     * finality proof must never be read as "no finality exists".
     */
    public static ChainFinalityAnchor finalizedAnchorOnAncestry(Block tip, BlockStoreInterface store,
            long slotsPerEpoch) {
        return finalizedAnchorOnAncestry(tip, store, slotsPerEpoch, (Long) null);
    }

    /**
     * Era-aware variant: a persisted floor terminator is only accepted through
     * the verified floor baseline for {@code expectedEraId}; an explicit era
     * mismatch fails closed with
     * {@link net.bigtai.server.data.TransientCheckException}.
     */
    public static ChainFinalityAnchor finalizedAnchorOnAncestry(Block tip, BlockStoreInterface store,
            long slotsPerEpoch, long expectedEraId) {
        if (expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        return finalizedAnchorOnAncestry(tip, store, slotsPerEpoch, Long.valueOf(expectedEraId));
    }

    /**
     * Era-aware body overload with an optional locally configured era. A
     * {@code null} era keeps the deterministic-walk fallback for callers with
     * no established era instead of trusting a non-default-era floor.
     */
    public static ChainFinalityAnchor finalizedAnchorOnAncestry(Block tip, BlockStoreInterface store,
            long slotsPerEpoch, Long expectedEraId) {
        if (expectedEraId != null && expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        if (tip == null || store == null || slotsPerEpoch <= 0) {
            return null;
        }
        long tipChainlength = chainlengthOfBlock(tip, store);
        if (tipChainlength < 0 && tip.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
            tipChainlength = 0L; // the shared genesis floor has reward position 0
        }
        if (tipChainlength < 0) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "finality tip chainlength is unavailable for " + tip.getHash());
        }
        return finalizedAnchorOnAncestry(tip.getHash(), tipChainlength, store, slotsPerEpoch,
                expectedEraId);
    }

    /**
     * Body-free variant for a canonical confirmed tip identified by hash and
     * reward position. Unreadable or incomplete ancestry throws.
     */
    public static ChainFinalityAnchor finalizedAnchorOnAncestry(Sha256Hash tipHash,
            long tipChainlength, BlockStoreInterface store, long slotsPerEpoch) {
        return finalizedAnchorOnAncestry(tipHash, tipChainlength, store, slotsPerEpoch,
                (Long) null);
    }

    /**
     * Era-aware body-free variant: an explicit {@code expectedEraId} verifies a
     * persisted floor terminator against that configured era and fails closed
     * on mismatch.
     */
    public static ChainFinalityAnchor finalizedAnchorOnAncestry(Sha256Hash tipHash,
            long tipChainlength, BlockStoreInterface store, long slotsPerEpoch,
            long expectedEraId) {
        if (expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        return finalizedAnchorOnAncestry(tipHash, tipChainlength, store, slotsPerEpoch,
                Long.valueOf(expectedEraId));
    }

    /**
     * Era-aware body-free variant with an optional configured era. {@code null}
     * keeps the deterministic-walk fallback for a non-default-era floor.
     */
    public static ChainFinalityAnchor finalizedAnchorOnAncestry(Sha256Hash tipHash,
            long tipChainlength, BlockStoreInterface store, long slotsPerEpoch,
            Long expectedEraId) {
        if (expectedEraId != null && expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        if (tipHash == null || store == null || slotsPerEpoch <= 0) {
            return null;
        }
        if (tipChainlength < 0) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "finality tip chainlength is unavailable for " + tipHash);
        }
        long epoch = tipChainlength / slotsPerEpoch;
        if (epoch < 1) {
            return null;
        }
        AncestryFinalityScan[] scanOut = new AncestryFinalityScan[1];
        AncestryFinality fin = finalityOnAncestry(tipHash, tipChainlength, store, slotsPerEpoch,
                epoch, expectedEraId, scanOut);
        if (!fin.complete) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "finality ancestry is incomplete for " + tipHash);
        }
        long finalizedEpoch = fin.highestFinalizedEpoch;
        if (finalizedEpoch < 1) {
            return null;
        }
        // A verified floor's authenticated lookback finality fact is the chain
        // anchor for its highest finalized epoch, so a pruned store with no
        // pre-floor bodies need not walk below the floor.
        net.bigtai.store.VerifiedFloorBaseline floorBaseline =
                scanOut[0] == null ? null : scanOut[0].floorBaseline;
        Sha256Hash floorAnchor = floorBaseline != null
                && floorBaseline.finalizedEpoch() == finalizedEpoch
                        ? floorBaseline.finalizedBoundaryHash() : null;
        long floorAnchorChainlength = floorAnchor != null
                ? floorBaseline.finalizedBoundaryChainlength() : -1L;
        Sha256Hash anchor = floorAnchor != null ? floorAnchor
                : epochBoundaryHash(finalizedEpoch, tipHash, tipChainlength,
                        slotsPerEpoch, store);
        if (anchor == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "finalized boundary is unavailable at epoch " + finalizedEpoch
                            + " for " + tipHash);
        }
        long anchorChainlength = floorAnchorChainlength >= 0L ? floorAnchorChainlength
                : rewardChainlengthOf(anchor, store);
        if (anchorChainlength < 0) {
            try {
                anchorChainlength = Math.multiplyExact(finalizedEpoch, slotsPerEpoch);
            } catch (ArithmeticException overflow) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "finalized anchor position overflows at epoch " + finalizedEpoch, overflow);
            }
        }
        return new ChainFinalityAnchor(finalizedEpoch, anchor, anchorChainlength);
    }

    /**
     * R4 strict-below-epoch variant of {@link #finalizedAnchorOnAncestry}.
     *
     * <p>Returns the latest finalized checkpoint on this ancestry whose epoch is
     * strictly below {@code maxExclusiveEpoch}, or {@code null} before the first
     * finalized epoch. Unlike the bare helper (which derives its cap from
     * {@code tipChainlength / slotsPerEpoch}), this passes
     * {@code maxExclusiveEpoch - 1} to {@link #finalityOnAncestry} so a
     * non-multiple chainlength can never yield an anchor at or above the
     * caller's epoch. Incomplete/unreadable ancestry defers with
     * {@link net.bigtai.server.data.TransientCheckException}.</p>
     */
    public static ChainFinalityAnchor finalizedAnchorOnAncestryBelow(Sha256Hash tipHash,
            long tipChainlength, BlockStoreInterface store, long slotsPerEpoch,
            long maxExclusiveEpoch) {
        return finalizedAnchorOnAncestryBelow(tipHash, tipChainlength, store, slotsPerEpoch,
                maxExclusiveEpoch, (Long) null);
    }

    /**
     * Era-aware strict-below-epoch variant: an explicit {@code expectedEraId}
     * verifies a persisted floor terminator against that configured era and
     * fails closed on mismatch.
     */
    public static ChainFinalityAnchor finalizedAnchorOnAncestryBelow(Sha256Hash tipHash,
            long tipChainlength, BlockStoreInterface store, long slotsPerEpoch,
            long maxExclusiveEpoch, long expectedEraId) {
        if (expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        return finalizedAnchorOnAncestryBelow(tipHash, tipChainlength, store, slotsPerEpoch,
                maxExclusiveEpoch, Long.valueOf(expectedEraId));
    }

    /**
     * Era-aware strict-below-epoch variant with an optional configured era.
     * {@code null} keeps the deterministic-walk fallback for a non-default-era
     * floor.
     */
    public static ChainFinalityAnchor finalizedAnchorOnAncestryBelow(Sha256Hash tipHash,
            long tipChainlength, BlockStoreInterface store, long slotsPerEpoch,
            long maxExclusiveEpoch, Long expectedEraId) {
        if (expectedEraId != null && expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        if (tipHash == null || store == null || slotsPerEpoch <= 0) {
            return null;
        }
        if (tipChainlength < 0) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "finality tip chainlength is unavailable for " + tipHash);
        }
        if (maxExclusiveEpoch <= 1) {
            return null; // epoch 0 is the shared floor, not a finalized epoch
        }
        long chainEpochLimit = maxExclusiveEpoch - 1;
        AncestryFinalityScan[] scanOut = new AncestryFinalityScan[1];
        AncestryFinality fin = finalityOnAncestry(tipHash, tipChainlength, store, slotsPerEpoch,
                chainEpochLimit, expectedEraId, scanOut);
        if (!fin.complete) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "finality ancestry is incomplete for " + tipHash);
        }
        long finalizedEpoch = fin.highestFinalizedEpoch;
        if (finalizedEpoch < 1) {
            return null;
        }
        if (finalizedEpoch >= maxExclusiveEpoch) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "finalized epoch " + finalizedEpoch + " is not below requested epoch "
                            + maxExclusiveEpoch + " for " + tipHash);
        }
        // See the body-free variant: an authenticated floor finality fact
        // supplies the anchor without reading pre-floor bodies.
        net.bigtai.store.VerifiedFloorBaseline floorBaseline =
                scanOut[0] == null ? null : scanOut[0].floorBaseline;
        Sha256Hash floorAnchor = floorBaseline != null
                && floorBaseline.finalizedEpoch() == finalizedEpoch
                        ? floorBaseline.finalizedBoundaryHash() : null;
        long floorAnchorChainlength = floorAnchor != null
                ? floorBaseline.finalizedBoundaryChainlength() : -1L;
        Sha256Hash anchor = floorAnchor != null ? floorAnchor
                : epochBoundaryHash(finalizedEpoch, tipHash, tipChainlength,
                        slotsPerEpoch, store);
        if (anchor == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "finalized boundary is unavailable at epoch " + finalizedEpoch
                            + " for " + tipHash);
        }
        long anchorChainlength = floorAnchorChainlength >= 0L ? floorAnchorChainlength
                : rewardChainlengthOf(anchor, store);
        if (anchorChainlength < 0) {
            try {
                anchorChainlength = Math.multiplyExact(finalizedEpoch, slotsPerEpoch);
            } catch (ArithmeticException overflow) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "finalized anchor position overflows at epoch " + finalizedEpoch, overflow);
            }
        }
        return new ChainFinalityAnchor(finalizedEpoch, anchor, anchorChainlength);
    }

    /**
     * Body-free finality read: the beacon is identified by hash + position, and
     * the ancestry is read from branch facts when old block bytes are pruned.
     */
    public static AncestryFinality finalityOnAncestry(Sha256Hash beaconHash, long beaconChainlength,
            BlockStoreInterface store, long slotsPerEpoch, long chainEpoch) {
        return finalityOnAncestry(beaconHash, beaconChainlength, store, slotsPerEpoch, chainEpoch,
                (Long) null);
    }

    /**
     * Era-aware body-free finality read: a floor terminator is only accepted
     * through the verified floor baseline for {@code expectedEraId}. Without a
     * locally configured era the legacy overload leaves a non-default-era
     * floor unused so the deterministic walk remains the fallback.
     */
    public static AncestryFinality finalityOnAncestry(Sha256Hash beaconHash, long beaconChainlength,
            BlockStoreInterface store, long slotsPerEpoch, long chainEpoch, long expectedEraId) {
        if (expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        return finalityOnAncestry(beaconHash, beaconChainlength, store, slotsPerEpoch, chainEpoch,
                Long.valueOf(expectedEraId));
    }

    private static AncestryFinality finalityOnAncestry(Sha256Hash beaconHash, long beaconChainlength,
            BlockStoreInterface store, long slotsPerEpoch, long chainEpoch, Long expectedEraId) {
        return finalityOnAncestry(beaconHash, beaconChainlength, store, slotsPerEpoch, chainEpoch,
                expectedEraId, null);
    }

    private static AncestryFinality finalityOnAncestry(Sha256Hash beaconHash, long beaconChainlength,
            BlockStoreInterface store, long slotsPerEpoch, long chainEpoch, Long expectedEraId,
            AncestryFinalityScan[] scanOut) {
        if (beaconHash == null || store == null || slotsPerEpoch <= 0 || chainEpoch < 1) {
            return new AncestryFinality(-1L, true);
        }
        try {
            if (beaconChainlength < 0) {
                return new AncestryFinality(-1L, false);
            }
            // epochBoundaryHash(epoch) is only definable below the tip position.
            long lastBoundaryEpoch = (beaconChainlength - 1) / slotsPerEpoch;
            if (lastBoundaryEpoch < 1) {
                return new AncestryFinality(-1L, true); // too young for any finality
            }
            long highestEpoch = Math.min(chainEpoch, lastBoundaryEpoch);
            AncestryFinalityScan scan = new AncestryFinalityScan();
            if (scanOut != null) {
                scanOut[0] = scan;
            }
            // FIN-N12/FCX-2 (2026-12-17 review): initialise one epoch ABOVE the
            // highest epoch we may finalize. A link into e+1 finalizes e, so the
            // e+1 boundary must be collected too. Starting at highestEpoch left
            // boundaries.get(epoch + 1) null for every candidate, so the chain
            // finality proof could never succeed.
            long nextEpoch = highestEpoch + 1;
            Sha256Hash cursor = beaconHash;
            Set<Sha256Hash> visited = new HashSet<>();
            int steps = 0;
            while (cursor != null) {
                if (!visited.add(cursor)) {
                    scan.complete = false; // cycle: not a chain ancestry we can trust
                    break;
                }
                // Durable finalized-checkpoint shortcut: the checkpoint
                // snapshot recorded the chain-derived finality result for its
                // own ancestry, so a mature chain stops at a checkpoint
                // interval instead of hitting the block-step cap.
                AncestryCheckpointIndex.Fold checkpoint = AncestryCheckpointIndex.load(store, cursor);
                if (checkpoint != null && checkpoint.usableForLiveConsensus()) {
                    scan.highestFinalizedEpoch = Math.max(scan.highestFinalizedEpoch,
                            checkpoint.highestFinalizedEpoch());
                    if (!checkpoint.finalityComplete()) {
                        scan.complete = false;
                    }
                    break;
                }
                // R17/§5.2: a verified floor terminator seeded by snapshot import
                // terminates finality scanning at C without pre-floor bodies.
                AncestryCheckpointIndex.FloorBaseline floorLoad =
                        AncestryCheckpointIndex.loadFloorBaseline(store, cursor, slotsPerEpoch,
                                expectedEraId);
                if (floorLoad != null) {
                    scan.floorBaseline = floorLoad.baseline();
                    AncestryCheckpointIndex.FloorTerminator floor = floorLoad.terminator();
                    scan.highestFinalizedEpoch = Math.max(scan.highestFinalizedEpoch,
                            floor.highestFinalizedEpoch());
                    if (!floor.finalityComplete()) {
                        scan.complete = false;
                    }
                    break;
                }
                if (steps++ >= EVER_FINALIZED_MAX_STEPS) {
                    scan.complete = false; // cap hit with ancestry still uncovered
                    scan.truncatedAtCap = true;
                    break;
                }
                Block b = store.get(cursor);
                BranchFacts.BeaconFact fact = b == null ? BranchFacts.read(cursor, store) : null;
                if (b == null && fact == null) {
                    scan.complete = false; // missing block: absence unproven
                    break;
                }
                if (fact != null) {
                    long cl = fact.chainlength();
                    for (AttestationData att : fact.embeddedVotes()) {
                        if (att != null) {
                            scan.included.record(att, cl, cursor);
                        }
                    }
                    if (cl >= 0) {
                        while (nextEpoch >= 1 && nextEpoch * slotsPerEpoch >= cl) {
                            scan.boundaries.putIfAbsent(nextEpoch, cursor);
                            nextEpoch--;
                        }
                    }
                    cursor = fact.prevReward();
                    continue;
                }
                if (b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    for (long epoch = nextEpoch; epoch >= 1; epoch--) {
                        scan.boundaries.putIfAbsent(epoch, cursor);
                    }
                    break;
                }
                net.bigtai.core.RewardInfo ri;
                try {
                    ri = new net.bigtai.core.RewardInfo()
                            .parseChecked(b.getTransactions().get(0).getData());
                } catch (Exception e) {
                    scan.complete = false; // unreadable header: absence unproven
                    break;
                }
                if (ri == null) {
                    scan.complete = false;
                    break;
                }
                long cl = ri.getChainlength();
                for (AttestationData att : embeddedAttestationsOf(b)) {
                    if (att == null) {
                        continue;
                    }
                    scan.included.record(att, cl, cursor);
                }
                if (cl >= 0) {
                    // Walking down the reward chain: the first block at or below
                    // an epoch's slot boundary is that epoch's boundary hash.
                    while (nextEpoch >= 1 && nextEpoch * slotsPerEpoch >= cl) {
                        scan.boundaries.putIfAbsent(nextEpoch, b.getHash());
                        nextEpoch--;
                    }
                }
                cursor = ri.getPrevRewardHash();
            }
            if (scan.included.isEmpty()) {
                return new AncestryFinality(scan.highestFinalizedEpoch, scan.complete,
                        scan.truncatedAtCap);
            }
            Map<Long, Set<String>> equivocators = chainEquivocators(scan.included);
            java.util.TreeSet<Long> candidates = new java.util.TreeSet<>(java.util.Collections.reverseOrder());
            for (VoteCopy copy : orderedCopies(scan.included)) {
                AttestationData att = copy.att;
                if (att == null || att.getTargetCheckpoint() == null) {
                    continue;
                }
                // A supermajority link INTO epoch e+1 finalizes its source e.
                long epoch = att.getTargetEpoch() - 1;
                if (epoch >= 1 && epoch <= highestEpoch) {
                    candidates.add(epoch);
                }
            }
            for (long epoch : candidates) {
                Sha256Hash source = scan.boundaries.get(epoch);
                Sha256Hash target = scan.boundaries.get(epoch + 1);
                if (source == null || target == null) {
                    continue;
                }
                if (isEpochFinalized(epoch, source, target, beaconHash, beaconChainlength,
                        slotsPerEpoch, scan.included, equivocators, store)) {
                    scan.highestFinalizedEpoch = Math.max(scan.highestFinalizedEpoch, epoch);
                    return new AncestryFinality(scan.highestFinalizedEpoch, scan.complete,
                            scan.truncatedAtCap);
                }
            }
            return new AncestryFinality(scan.highestFinalizedEpoch, scan.complete, scan.truncatedAtCap);
        } catch (TransientCheckException e) {
            // LK-N6 (2026-12-13 review): a read failure is missing chain state.
            // Returning an incomplete result let the caller freeze a leak with
            // the un-leaked weights; abort the confirm batch so it retries.
            throw e;
        } catch (Exception e) {
            if (e instanceof net.bigtai.exception.BlockStoreException
                    || e.getCause() instanceof net.bigtai.exception.BlockStoreException) {
                throw new TransientCheckException(
                        "ancestry-derived ever-finalized scan is not readable for "
                                + beaconHash, e);
            }
            log.debug("Ancestry-derived ever-finalized scan failed for beacon {}: {}",
                    beaconHash, e.getMessage());
            return new AncestryFinality(-1L, false); // unreadable: absence unproven
        }
    }

    /**
     * H10: ancestry block-step bound for {@link #finalizedEpochAnywhereOnAncestry}.
     * Matches the other bounded ancestry walks in the codebase.
     */
    static final int EVER_FINALIZED_MAX_STEPS = 4096;

    /**
     * C-3: {@code epoch} is final on this ancestry only when a supermajority
     * link from {@code epoch} to {@code epoch + 1} exists. The link finalizes
     * its SOURCE; the target stays justified.
     */
    private static boolean isEpochFinalizedOnAncestry(long epoch, Block beacon, long beaconChainlength,
            long slotsPerEpoch, Map<String, AttestationData> included,
            Map<Long, Set<String>> equivocators, BlockStoreInterface store) throws Exception {
        Sha256Hash source = epochBoundaryHash(epoch, beacon.getHash(), beaconChainlength, slotsPerEpoch, store);
        Sha256Hash target = epochBoundaryHash(epoch + 1, beacon.getHash(), beaconChainlength, slotsPerEpoch,
                store);
        if (source == null || target == null) {
            return false;
        }
        return isEpochFinalized(epoch, source, target, beacon.getHash(), beaconChainlength, slotsPerEpoch,
                included, equivocators, store);
    }

    /**
     * Finality body shared by the lag-bounded and H10 ever-finalized scans: the
     * boundary checkpoints are supplied by the caller so a scan can reuse a
     * single ancestry walk.
     */
    private static boolean isEpochFinalized(long epoch, Sha256Hash source, Sha256Hash target,
            Sha256Hash ancestryTip, long ancestryChainlength, long slotsPerEpoch,
            Map<String, AttestationData> included,
            Map<Long, Set<String>> equivocators, BlockStoreInterface store) throws Exception {
        // C1 (F1/F2, 2026-12-17 review): read each set at ITS OWN checkpoint
        // (the start of that epoch), not at the scan tip. A tip later inside
        // epoch+1 would otherwise include an exit confirmed after the start and
        // un-finalize an epoch; it also disagreed with the local checkpoint path
        // (`votedStakeFromChain`, which reads at the checkpoint hash).
        List<StakeRecord> sourceActive = SlotService.seatValidatorsForEpoch(epoch, source, store,
                slotsPerEpoch);
        List<StakeRecord> targetActive = SlotService.seatValidatorsForEpoch(epoch + 1, target, store,
                slotsPerEpoch);
        if (sourceActive == null || sourceActive.isEmpty()
                || targetActive == null || targetActive.isEmpty()) {
            return false;
        }
        Map<String, BigInteger> sourceStake = new HashMap<>();
        BigInteger sourceTotal = BigInteger.ZERO;
        for (StakeRecord v : sourceActive) {
            BigInteger weight = StakeService.effectiveBalance(v);
            sourceStake.put(Utils.HEX.encode(v.getPubkey()), weight);
            sourceTotal = sourceTotal.add(weight);
        }
        Map<String, BigInteger> targetStake = new HashMap<>();
        BigInteger targetTotal = BigInteger.ZERO;
        for (StakeRecord v : targetActive) {
            BigInteger weight = StakeService.effectiveBalance(v);
            targetStake.put(Utils.HEX.encode(v.getPubkey()), weight);
            targetTotal = targetTotal.add(weight);
        }
        if (sourceTotal.signum() <= 0 || targetTotal.signum() <= 0) {
            return false;
        }
        VoteFoldResult fold = voteFoldOnAncestry(ancestryTip, ancestryChainlength, included,
                ancestryTip, slotsPerEpoch, store);
        BigInteger sourceVotes = votesForChosen(fold.chosen(epoch), null, sourceStake);
        BigInteger targetVotes = votesForChosen(fold.chosen(epoch + 1), null, targetStake);
        BigInteger link = votesForChosen(fold.chosen(epoch + 1), source, targetStake);
        return isSupermajority(sourceVotes, sourceTotal)
                && isSupermajority(targetVotes, targetTotal)
                && isSupermajority(link, targetTotal);
    }

    /** Weight of chosen votes, optionally restricted to a link from {@code requiredSource}. */
    private static BigInteger votesForChosen(Map<String, AttestationData> chosen, Sha256Hash requiredSource,
            Map<String, BigInteger> stakeByPubkey) {
        BigInteger votes = BigInteger.ZERO;
        if (chosen == null) {
            return votes;
        }
        for (Map.Entry<String, AttestationData> entry : chosen.entrySet()) {
            BigInteger weight = stakeByPubkey.getOrDefault(entry.getKey(), BigInteger.ZERO);
            if (weight.signum() <= 0) {
                continue;
            }
            if (requiredSource != null && !requiredSource.equals(entry.getValue().getSourceCheckpoint())) {
                continue;
            }
            votes = votes.add(weight);
        }
        return votes;
    }

    /**
     * How far ahead of this node's chain epoch an attestation target may be
     * before it is treated as malformed. Chain epochs advance with confirmed
     * reward chainlength, so a lagging receiver can legitimately see votes a few
     * epochs ahead; the leak window is the widest span any live checkpoint can
     * still consume, which makes it a safe, chain-derived bound. Using the
     * attestation lookback means a receiver up to ten chain epochs behind still
     * accepts (and stores) a vote it will be able to evaluate after catching up.
     */
    public static final long FAR_FUTURE_TARGET_SLACK_EPOCHS =
            Math.max(INACTIVITY_WINDOW_EPOCHS, ATTESTATION_LOOKBACK_EPOCHS);

    /**
     * True when {@code targetEpoch} is beyond any epoch this chain can reach.
     *
     * <p>K8 (sixth review): this is node-local hardening and is enforced
     * UNCONDITIONALLY, not as part of the G5 bootstrap-window activation.
     * {@code FAR_FUTURE_TARGET_SLACK_EPOCHS} is at least the inactivity/
     * attestation window, so a node that legitimately lags the signer by that
     * whole span still accepts and stores the vote; only an absurd target (e.g.
     * chain epoch + 1000) is rejected. Gating it on G5 made the shipped default
     * looser than HEAD and left the {@code evotes_} row unbounded.
     */
    static boolean isFarFutureTarget(long targetEpoch, long chainEpoch) {
        return chainEpoch >= 0
                && targetEpoch > chainEpoch + FAR_FUTURE_TARGET_SLACK_EPOCHS;
    }

    /** The stake a checkpoint must reach at least (display + logging). */
    private BigInteger justificationThreshold(BigInteger totalStake) {
        return totalStake.multiply(TWO).divide(THREE).add(BigInteger.ONE);
    }

    /**
     * Bouncing-attack defense, expressed as a CHAIN fact.
     *
     * <p>The previous rule opened the switch window during the first
     * {@link #SAFE_SLOTS_TO_UPDATE_JUSTIFIED} slots of the current epoch using
     * {@code System.currentTimeMillis()}, so two nodes with different clocks
     * (or one whose epoch base drifted) could accept different justified
     * checkpoints for the same chain position. The decision now depends only on
     * the two checkpoints and their ancestry:
     *
     * <ul>
     *   <li>advancing justification to a strictly LATER epoch is always allowed
     *       — that is the normal FFG progress the safe window existed to
     *       permit; and</li>
     *   <li>a competing checkpoint in the SAME epoch must descend from the
     *       current justified checkpoint.</li>
     * </ul>
     *
     * <p>An unresolvable ancestry is a fail-CLOSED answer: accepting a
     * non-descendant justification because a store read failed would let the
     * two nodes split on the same votes.
     */
    private boolean canSwitchJustification(Checkpoint target, Checkpoint source, BlockStoreInterface store) {
        if (target.epoch > source.epoch) {
            return true; // advancing to a later epoch
        }
        try {
            return descendsFrom(target.blockHash, source.blockHash, store);
        } catch (TransientCheckException e) {
            // A read failure is missing chain state, not "does not descend".
            // Returning false skipped a justification switch on this node only.
            throw e;
        } catch (Exception e) {
            log.debug("Justification descent check failed: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Total active stake for the justification denominator at {@code epoch},
     * read from the CHAIN at the checkpoint. {@code getActiveStakeDeposits}
     * filters this node's mutable {@code activated/slashed/exiting/confirmed}
     * columns, so two nodes at different confirm/apply positions computed
     * different denominators for the same checkpoint — and a non-voter's EXIT
     * applied locally could flip the 2/3 result. The ancestry read is a pure
     * function of the checkpoint block's branch. Recorded inactivity-leak
     * deltas are re-applied so a leak that already ran on one node keeps the
     * same weight on both.
     */
    private BigInteger leakedTotalStake(BlockStoreInterface store, long epoch, Sha256Hash checkpointHash) {
        try {
            List<StakeRecord> active = checkpointStakeSet(store, epoch, checkpointHash);
            BigInteger total = BigInteger.ZERO;
            for (StakeRecord v : active) {
                total = total.add(StakeService.effectiveBalance(v));
            }
            return total;
        } catch (TransientCheckException e) {
            // LK-N2/STK-N5 deferrals must not become "the stake is zero". The
            // justification caller would then silently return without a verdict,
            // while a peer that could read the same chain continued.
            throw e;
        } catch (Exception e) {
            log.debug("Failed to compute leaked total stake", e);
            throw new TransientCheckException(
                    "inactivity-leak stake set is not readable at epoch " + epoch, e);
        }
    }

    /**
     * The stake set of the checkpoint's OWN branch, with the recorded leak
     * deltas applied. The ancestry reader derives weights from confirmed bond
     * rows (which do not carry the weight-only leak); the leak delta records
     * are chain/epoch keyed, so subtracting them here reproduces the same
     * amounts on a store that applied the leak and one that did not.
     */
    private List<StakeRecord> checkpointStakeSet(BlockStoreInterface store, long epoch,
            Sha256Hash checkpointHash) throws Exception {
        long slotsPerEpoch = networkParameters != null && networkParameters.getSlotsPerEpoch() > 0
                ? networkParameters.getSlotsPerEpoch()
                : SlotService.SLOTS_PER_EPOCH_DEFAULT;
        List<StakeRecord> active = SlotService.seatValidatorsForEpoch(epoch, checkpointHash, store,
                slotsPerEpoch);
        if (active == null || active.isEmpty()) {
            return active == null ? new ArrayList<>() : active;
        }
        if (store.appliesLeakDeltasOnAncestry()) {
            // H3 (2026-12-09 review): the real store already applied the
            // weight-only deltas in this read. Subtracting again counted a
            // weight-only leak twice.
            return active;
        }
        java.util.Map<String, BigInteger> deducted = new java.util.HashMap<>();
        java.util.Map<Long, Boolean> visibleByEpoch = new java.util.HashMap<>();
        // 2026-12-12 review: apply the same position bound the store uses. The
        // old call passed -1 (walk the whole ancestry); the answer was the same
        // but it could drift from the store's fold and it walked needlessly.
        long positionBound = checkpointStakePositionBound(store, epoch, checkpointHash);
        for (String key : store.getPosStateKeysByServicePrefix(LEAK_SERVICE, "delta_")) {
            int sep = key.indexOf('_', "delta_".length());
            if (sep < 0) {
                continue;
            }
            long deltaEpoch;
            try {
                deltaEpoch = Long.parseLong(key.substring("delta_".length(), sep));
            } catch (NumberFormatException e) {
                continue;
            }
            if (deltaEpoch > epoch) {
                continue; // a leak after the checkpoint is not part of its stake set
            }
            // FIN-N1: only a reduction whose boundary is on THIS checkpoint's
            // ancestry may reduce its stake set.
            boolean visible = visibleByEpoch.computeIfAbsent(deltaEpoch,
                    e -> leakBoundaryVisibleOnStore(deltaEpoch, checkpointHash, positionBound, store));
            if (!visible) {
                continue;
            }
            byte[] raw = store.getPosState(LEAK_SERVICE, key);
            if (isValueRealLeakRecord(raw)) {
                // H7 (2026-12-03 review): a v3 leak already replaced the bonds
                // with a reduced one, so the reduction is already in `active`.
                continue;
            }
            BigInteger[] record = raw == null ? null : decodeLeakRecord(raw);
            if (record == null || record[2].signum() <= 0) {
                continue;
            }
            deducted.merge(key.substring(sep + 1), record[2], BigInteger::add);
        }
        if (deducted.isEmpty()) {
            return active;
        }
        for (StakeRecord r : active) {
            if (r == null || r.getPubkey() == null) {
                continue;
            }
            BigInteger delta = deducted.get(Utils.HEX.encode(r.getPubkey()));
            if (delta == null || delta.signum() <= 0) {
                continue;
            }
            BigInteger amount = r.getAmount() == null ? BigInteger.ZERO : r.getAmount();
            r.setAmount(amount.subtract(delta).max(BigInteger.ZERO));
        }
        return active;
    }

    /**
     * The position bound of the checkpoint's active set, matching the store's
     * {@link BlockStoreInterface#activeSetPositionBound}. A missing anchor block
     * falls back to the epoch end (the bound never exceeds it).
     */
    private long checkpointStakePositionBound(BlockStoreInterface store, long epoch,
            Sha256Hash checkpointHash) throws Exception {
        Block anchor = checkpointHash == null ? null : store.get(checkpointHash);
        long anchorChainlength = anchor == null ? -1L : chainlengthOfBlock(anchor, store);
        long slots = networkParameters != null ? networkParameters.getSlotsPerEpoch() : 1L;
        return BlockStoreInterface.activeSetPositionBound(anchorChainlength, epoch, slots);
    }

    /**
     * FIN-N1 (2026-12-11 review, tightened 2026-12-12): true only when the leak
     * epoch's recorded boundary is on {@code anchorHash}'s ancestry at or below
     * {@code positionBound}. Missing boundary metadata is NOT visible: every
     * leak applied on the fresh chain records {@code leakb_<epoch>}, so a delta
     * without one cannot be attributed to this anchor.
     *
     * <p>A boundary block this node has not stored yet is a MISSING DEPENDENCY,
     * not "off-branch". Returning {@code false} there made a lagging node skip a
     * reduction its peers applied, changing the stake weights that decide fork
     * choice and finality. The read therefore defers (retryable).
     */
    static boolean leakBoundaryVisibleOnStore(long epoch, Sha256Hash anchorHash,
            long positionBound, BlockStoreInterface store) {
        try {
            byte[] raw = store.getPosState(LEAK_SERVICE, "leakb_" + epoch);
            if (raw == null || raw.length != 32) {
                return false;
            }
            // positionBound is the HIGHEST allowed position. The old call passed
            // it as the ancestry walk's stop-below value, which inverted the
            // answer: an earlier epoch's boundary (below the bound) was reported
            // as off-branch. Resolve the boundary's own chainlength and use that
            // as the walk bound, rejecting only a boundary above positionBound.
            return net.bigtai.server.service.base.SettlementReferences
                    .beaconConfirmedOnAncestryAtOrBelow(Sha256Hash.wrap(raw), anchorHash,
                            positionBound, store);
        } catch (net.bigtai.exception.VerificationException.MissingDependencyException missing) {
            throw new TransientCheckException(
                    "inactivity-leak boundary block is not available for epoch " + epoch, missing);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException("inactivity-leak boundary is not readable", e);
        }
    }

    /**
     * Inactivity leak: when finality is stalled past the threshold, each active
     * validator that did NOT attest the just-ended epoch has its recorded
     * consensus stake reduced quadratically (stake.amount * 64 / (64 + delay^2)),
     * applied deterministically at the epoch boundary (the first beacon of the
     * following epoch confirms). Reorg-aware: the reductions are keyed to the
     * boundary beacon/epoch and reverted by {@link #revertInactivityLeak} on
     * unconfirm.
     *
     * <p>
     * <b>Value semantics (2026-12-01 H3 fix).</b> The leak is VALUE-REAL: for a
     * validator with a bond set the bonded output(s) are burned (spent by
     * {@link Sha256Hash#ZERO_HASH}, the C1 burn marker) and a replacement bond
     * equal to the reduced value is minted at a deterministic store-level
     * outpoint keyed to {@code (leak epoch, pubkey)} — the same lifecycle as the
     * slashing refund mint. The replacement pays the chain-recorded withdrawal
     * credentials (the burned bond's output script when the row carries none),
     * is written into {@code stake_bonds}, announced in the stake-confirmation
     * ledger (so the ancestry-derived election weight reads the reduced value),
     * and is the only value the validator can withdraw at exit. The recorded
     * weight and the bonded value therefore agree.
     *
     * <p>
     * <b>Value conservation.</b> Nothing is minted that the bond did not hold:
     * the reduction is clamped to the bonded total, and when the aggregate
     * carries value no bond output describes (a genesis/config base) only the
     * BONDED part is leaked — the same delta is applied to the aggregate, and
     * the non-bonded base is untouched. A row with no bond output at all (a
     * genesis seed) has nothing to withdraw, so its weight-only reduction
     * creates no value gap. A row that names a stake block but whose bond cannot
     * be read is NOT leaked: reducing weight without reducing value is exactly
     * the bug this fix removes.
     *
     * <p>
     * <b>Crash safety.</b> The delta record is written BEFORE any burn/mint and
     * carries the full swap plan (original outpoints/amounts, mint outpoint,
     * value, payee). A retry after a crash completes the swap idempotently
     * ({@link #recoverLeakRow}); the revert burns the replacement, restores the
     * original bond rows/UTXOs and credits the recorded delta exactly once
     * (guarded by a revert-intent marker).
     *
     * <p>The voter set is the deterministic chain-read set.
     */
    public void applyInactivityLeak(long epoch, Block boundaryBeacon, BlockStoreInterface store) {
        if (!INACTIVITY_LEAK_ENABLED || boundaryBeacon == null) {
            return;
        }
        // Sixth-review finding 1: the leak must be anchored to the epoch's
        // CANONICAL crossing beacon, never to "whichever beacon this confirm
        // batch happened to contain". A beacon at the start of the following
        // epoch and one at its end both map to the same leak epoch but see
        // different attestation sets; anchoring at the canonical boundary makes
        // the included view (and therefore the delay and the leaked amount) a
        // pure function of the chain. Every caller is normalized here, including
        // the pending-drain retry, so a deferred epoch cannot be re-anchored to a
        // later block.
        Block anchor = canonicalLeakBoundary(epoch, boundaryBeacon, store);
        if (anchor != null) {
            boundaryBeacon = anchor;
        }
        try {
            // Record ownership for EVERY beacon that confirms this epoch BEFORE
            // the applied check: a revert must be able to tell whether another
            // still-confirmed beacon of the same epoch owns the application
            // (second-review K3 residual). The first beacon still does the work;
            // later siblings only add an alias.
            String ownerKey = "owner_" + boundaryBeacon.getHashAsString();
            store.savePosState(LEAK_SERVICE, ownerKey,
                    String.valueOf(epoch).getBytes(StandardCharsets.UTF_8));
            // Idempotent PER EPOCH, not per confirming beacon: several beacons of
            // the same chain epoch can be confirmed in different batch shapes, and
            // the leak must still apply exactly once.
            String appliedKey = "applied_epoch_" + epoch;
            if (store.getPosState(LEAK_SERVICE, appliedKey) != null) {
                store.deletePosState(LEAK_SERVICE, "pending_" + epoch);
                deleteLeakBasis(epoch, boundaryBeacon, store);
                return;
            }
            long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
            // Per-epoch basis snapshot (fourth-review finding 2). The leak delta
            // must be a function of the stake as of THIS epoch boundary, not of
            // whatever the mutable aggregate happens to look like when a deferred
            // epoch is finally applied. Capture the basis before any deferral, so
            // a retry computes the same delta even after intervening top-ups or
            // slashes, and apply it as a DELTA to the current amount (never as an
            // absolute value) so those intervening transitions survive.
            // L0-5: the basis is the active set on the boundary beacon's chain,
            // not this node's mutable slashed/exiting/confirmed columns.
            List<StakeRecord> active = SlotService.seatValidatorsForEpoch(epoch, boundaryBeacon,
                    store, slotsPerEpoch);
            if (active == null) {
                active = new ArrayList<>();
            }
            Map<String, BigInteger> basis = readLeakBasis(epoch, boundaryBeacon, store);
            Block basisAnchor = boundaryBeacon;
            if (basis == null) {
                // A deferred application recorded its basis under the beacon it
                // saw at deferral time, which may precede the canonical crossing
                // beacon resolved on retry. Reuse that snapshot only when it is
                // still on the winning ancestry; a losing sibling's snapshot is
                // discarded and recomputed from this branch.
                Block pendingAnchor = pendingLeakAnchor(epoch, store);
                if (pendingAnchor != null
                        && !pendingAnchor.getHash().equals(boundaryBeacon.getHash())
                        && onBoundaryAncestry(boundaryBeacon, pendingAnchor.getHash(), store)) {
                    basis = readLeakBasis(epoch, pendingAnchor, store);
                    if (basis != null) {
                        basisAnchor = pendingAnchor;
                    }
                }
            }
            if (basis == null) {
                basis = new HashMap<>();
                for (StakeRecord v : active) {
                    basis.put(Utils.HEX.encode(v.getPubkey()), v.getAmount());
                }
                persistLeakBasis(epoch, boundaryBeacon, basis, store);
            } else {
                // A prior leak epoch may have been applied AFTER this basis was
                // captured (consecutive deferred epochs). The basis then still
                // contains that prior leak's weight; subtract its recorded delta
                // so this epoch is computed on the same post-prior-leak amount a
                // live, in-order node used.
                applyLaterLeakDeltasToBasis(epoch, basisAnchor, basis, store);
            }
            // Deterministic chain view: the shipped leak read
            // getLastFinalizedCheckpoint(), i.e. the per-process checkpoint map
            // advanced by the slot tick. A tick that was one or two epochs behind
            // (or a fresh store replaying history) therefore computed a DIFFERENT
            // delay than its peers, and applied_epoch_ froze that divergence.
            // Evaluate finality from the CONFIRMING BEACON'S ancestry instead:
            // every node that confirms the same beacon derives the same delay.
            Map<String, AttestationData> included = null;
            try {
                included = includedAttestationsFrom(
                        boundaryBeacon.getHash(), store, slotsPerEpoch);
            } catch (TransientCheckException e) {
                // C-5: a hole in the boundary ancestry is missing chain data.
                // Treated exactly like "finality is not a chain fact yet" below:
                // defer, never apply a partial reduction.
                log.debug("Inactivity leak epoch {} deferred: inclusion walk unavailable ({})",
                        epoch, e.getMessage());
            }
            LeakFinality finality = included == null ? null
                    : leakFinality(epoch, boundaryBeacon, included, store);
            if (finality == null) {
                // Finality is not yet a chain fact at this beacon (a boundary we
                // cannot derive, or a store that has not replayed far enough).
                // DEFER: do not write applied_epoch_, or the epoch could never be
                // re-evaluated once finality becomes known. A later confirm batch
                // retries through the pending drain. The basis is preserved so the
                // later application is identical to one made at the boundary.
                store.savePosState(LEAK_SERVICE, "pending_" + epoch,
                        boundaryBeacon.getHash().getBytes());
                log.debug("Inactivity leak for epoch {} deferred: finality is not a chain fact yet", epoch);
                return;
            }
            // H1: a validator with conflicting target votes for this epoch is
            // chain-visible slash evidence, not an online participant. Its
            // first valid copy would still be in the fold's chosen set, so
            // exclude it explicitly or it pays no inactivity leak.
            Set<String> epochEquivocators = included == null ? Set.of()
                    : chainEquivocators(included).getOrDefault(epoch, Set.of());
            Set<String> voters = votersInEpochWindow(epoch, boundaryBeacon, store, slotsPerEpoch,
                    epochEquivocators);
            long delay = epoch - finality.finalizedEpoch;
            if (delay <= inactivityPenaltyThresholdEpochs(slotsPerEpoch)) {
                store.savePosState(LEAK_SERVICE, appliedKey, new byte[] { 1 });
                store.deletePosState(LEAK_SERVICE, "pending_" + epoch);
                deleteLeakBasis(epoch, boundaryBeacon, store);
                deleteLeakBasis(epoch, basisAnchor, store);
                return; // no leak while finality is healthy
            }
            // Normalize the delay to canonical 32-slot epochs so the quadratic
            // drain keeps its wall-time shape at any epoch length (a hardcoded
            // delay^2 would drain 4× faster per wall-minute at 8-slot epochs).
            long delayCanonical = InactivityLeakMath.delayCanonical(delay, slotsPerEpoch);
            // Iterate the EPOCH-BOUNDARY set (basis), not the current active set:
            // a validator slashed or exited after the boundary must still receive
            // that epoch's leak, applied as a delta to its current row, exactly as
            // a node that applied the leak at the boundary would have done.
            for (Map.Entry<String, BigInteger> entry : basis.entrySet()) {
                String pubkeyHex = entry.getKey();
                if (voters.contains(pubkeyHex)) {
                    continue;
                }
                BigInteger pre = entry.getValue();
                if (pre == null || pre.signum() <= 0) {
                    continue;
                }
                byte[] pubkey;
                try {
                    pubkey = Utils.HEX.decode(pubkeyHex);
                } catch (Exception ignore) {
                    continue;
                }
                StakeRecord v = store.getStakeDeposit(pubkey);
                if (v == null) {
                    continue; // withdrawn: the row (and the weight) is already gone
                }
                String deltaKey = "delta_" + epoch + "_" + pubkeyHex;
                String doneKey = "done_" + epoch + "_" + pubkeyHex;
                byte[] previous = store.getPosState(LEAK_SERVICE, deltaKey);
                if (previous != null) {
                    // A retry after a crash between the intent record and the
                    // amount update (or anywhere inside the burn/mint swap).
                    // Recover exactly once; see recoverLeakRow for why an
                    // ambiguous current value is left alone rather than guessed.
                    recoverLeakRow(v, previous, doneKey, boundaryBeacon, store);
                    continue;
                }
                BigInteger delta = InactivityLeakMath.delta(pre, delayCanonical, slotsPerEpoch);
                if (delta.signum() <= 0) {
                    continue; // no reduction — nothing to record
                }
                // Subtract the boundary-basis delta from the CURRENT amount, so a
                // top-up or slash applied after the boundary survives and the
                // final value equals an in-order application (finding 2).
                BigInteger current = v.getAmount();
                BigInteger newAmount = current.subtract(delta);
                if (newAmount.signum() < 0) {
                    newAmount = BigInteger.ZERO;
                }
                // The amount actually deducted can be SMALLER than the nominal
                // delta when the current row is below it (a deferred leak whose
                // basis predates an intervening slash). Record that applied
                // reduction, not the nominal delta: the revert credits exactly
                // what was taken, so it cannot mint weight the in-order node
                // never held (seventh-review K7 residual).
                BigInteger applied = current.subtract(newAmount);
                if (applied.signum() <= 0) {
                    continue;
                }
                // H3: plan the value-real part BEFORE writing anything. The
                // reduction is clamped to the value the bonds actually hold, so
                // no weight is removed that the validator could still withdraw
                // (and no value is minted that the bond did not hold). A row
                // whose bonded value cannot be resolved is skipped entirely.
                LeakBondSwap swap = planLeakBondSwap(epoch, boundaryBeacon, v, pubkey, applied,
                        store);
                if (swap == null) {
                    continue; // cannot reduce value safely — do not reduce weight
                }
                newAmount = current.subtract(swap.reduction);
                if (newAmount.signum() < 0) {
                    newAmount = BigInteger.ZERO;
                }
                applied = current.subtract(newAmount);
                // Record the EXACT PRE/REDUCED/APPLIED (plus the bond swap plan
                // on the value-real path) before touching any UTXO, bond row or
                // amount. A top-up or a slash that lands between apply and
                // revert must survive the revert; adding the applied reduction
                // back preserves both.
                store.savePosState(LEAK_SERVICE, deltaKey,
                        encodeLeakRecord(pre, newAmount, applied, swap));
                applyLeakBondSwap(swap, boundaryBeacon, store);
                store.updateStakeDepositAmount(v.getPubkey(), newAmount.longValue(),
                        v.getBlockHash(), v.getTxHash(), v.getActivatedEpoch());
                store.savePosState(LEAK_SERVICE, doneKey, new byte[] { 1 });
                log.info("Inactivity leak: epoch={} reduced stake of {} {} -> {} (applied {}){}",
                        epoch, pubkeyHex, current, newAmount, applied,
                        swap.valueReal() ? ", burned " + swap.bondedTotal + " and re-bonded "
                                + swap.minted : " (no bonded value)");
            }
            store.savePosState(LEAK_SERVICE, appliedKey, new byte[] { 1 });
            // FIN-N1: record which boundary this reduction belongs to, so a
            // reader on another branch can refuse to subtract it.
            store.savePosState(LEAK_SERVICE, "leakb_" + epoch,
                    boundaryBeacon.getHash().getBytes());
            // LK-N6/VAL-N17 (2026-12-13 review): a snapshot frozen before this
            // epoch's leak applied carries the un-leaked weights. Drop the
            // boundary-keyed row so the next reader derives it from the boundary
            // (which now includes the reduction) on every node.
            //
            // 2026-12-15 review: the writer keys the row by the boundary
            // beacon's consumer epoch, which is not always the leak's epoch
            // argument. Drop the neighbouring keys too; an extra delete only
            // forces a deterministic re-derivation.
            for (long snapshotEpoch = Math.max(0L, epoch - 1); snapshotEpoch <= epoch + 1; snapshotEpoch++) {
                SlotService.deleteValidatorSnapshot(snapshotEpoch, boundaryBeacon.getHash(), store);
            }
            store.deletePosState(LEAK_SERVICE, "pending_" + epoch);
            deleteLeakBasis(epoch, boundaryBeacon, store);
            deleteLeakBasis(epoch, basisAnchor, store);
        } catch (Exception e) {
            // H2 (2026-12-09 review): a thrown failure is not a completed apply.
            // Swallowing it committed a half-applied leak (some validators
            // reduced, some not) on the node that read further, while a node that
            // failed earlier deferred — two different balances for one chain.
            // The deliberate "finality is not a chain fact yet" deferral is
            // handled above (pending_ + return); every other failure aborts the
            // caller's batch so its transaction rolls back.
            throw new TransientCheckException(
                    "inactivity leak application failed for epoch " + epoch
                            + " beacon " + boundaryBeacon.getHashAsString(), e);
        }
    }

    /** Boundary-keyed pre-leak basis, so sibling boundaries cannot clobber each other. */
    static String leakBasisKey(long epoch, Block boundary) {
        return "base_" + epoch + "_" + boundary.getHashAsString();
    }

    /** Boundary-keyed "leaks already applied when the basis was captured" marker. */
    static String leakBasisUptoKey(long epoch, Block boundary) {
        return "baseupto_" + epoch + "_" + boundary.getHashAsString();
    }

    /** Deletes one boundary's basis pair (and is a no-op for a null boundary). */
    private static void deleteLeakBasis(long epoch, Block boundary, BlockStoreInterface store)
            throws Exception {
        if (boundary == null) {
            return;
        }
        store.deletePosState(LEAK_SERVICE, leakBasisKey(epoch, boundary));
        store.deletePosState(LEAK_SERVICE, leakBasisUptoKey(epoch, boundary));
    }

    /** The beacon recorded for a deferred epoch, or null when none is pending. */
    private Block pendingLeakAnchor(long epoch, BlockStoreInterface store) {
        try {
            byte[] raw = store.getPosState(LEAK_SERVICE, "pending_" + epoch);
            if (raw == null || raw.length == 0) {
                return null;
            }
            return store.get(Sha256Hash.wrap(raw));
        } catch (Exception e) {
            return null;
        }
    }

    /** Reads the per-boundary pre-leak basis snapshot, or null when none is recorded. */
    private Map<String, BigInteger> readLeakBasis(long epoch, Block boundary, BlockStoreInterface store)
            throws Exception {
        byte[] raw = store.getPosState(LEAK_SERVICE, leakBasisKey(epoch, boundary));
        if (raw == null || raw.length == 0) {
            return null;
        }
        Map<String, BigInteger> out = new HashMap<>();
        for (String part : new String(raw, StandardCharsets.UTF_8).split(";")) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            try {
                out.put(part.substring(0, eq), new BigInteger(part.substring(eq + 1)));
            } catch (NumberFormatException ignore) {
                // skip malformed entry
            }
        }
        return out.isEmpty() ? null : out;
    }

    /**
     * Persists the stake amount of every active validator as of the epoch
     * boundary. Sorted by pubkey so the row is byte-identical on every node
     * (the map iteration order of a {@link HashMap} is not an ordering).
     *
     * <p>Also records {@code baseupto_<epoch>}: the highest leak epoch already
     * applied when the basis was captured. A later application subtracts only
     * the deltas recorded ABOVE that mark, so a prior leak applied after the
     * capture is not counted twice and a prior leak already reflected in the
     * basis is not subtracted again.
     */
    private void persistLeakBasis(long epoch, Block boundary, Map<String, BigInteger> basis,
            BlockStoreInterface store) {
        try {
            List<String> keys = new ArrayList<>(basis.keySet());
            java.util.Collections.sort(keys);
            StringBuilder sb = new StringBuilder();
            for (String key : keys) {
                sb.append(key).append('=').append(basis.get(key)).append(';');
            }
            store.savePosState(LEAK_SERVICE, leakBasisKey(epoch, boundary),
                    sb.toString().getBytes(StandardCharsets.UTF_8));
            try {
                long upto = highestAppliedLeakBelow(epoch, store);
                store.savePosState(LEAK_SERVICE, leakBasisUptoKey(epoch, boundary),
                        String.valueOf(upto).getBytes(StandardCharsets.UTF_8));
            } catch (UnsupportedOperationException unsupported) {
                // A store that cannot enumerate keys leaves baseupto_ absent:
                // the adjustment is skipped, exactly the legacy behaviour.
            } catch (TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                // 2026-12-12 review: a transient read/write failure is NOT
                // "this store cannot enumerate". Assuming the basis already
                // includes a later leak changes the leaked amount permanently.
                throw new TransientCheckException(
                        "inactivity-leak basis mark could not be persisted for epoch " + epoch, e);
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // 2026-12-12 review: applying a leak without its basis made a later
            // deferred epoch compute its delta from a different amount. Abort
            // the batch so the apply is retried.
            throw new TransientCheckException(
                    "inactivity-leak basis could not be persisted for epoch " + epoch, e);
        }
    }

    /**
     * Subtracts the deltas of leak epochs in {@code (baseupto_<epoch>, epoch)}
     * that have since been applied, turning a captured basis into the
     * post-prior-leak amount. The range is exactly the set of leaks that were
     * still outstanding when the basis was written.
     */
    private void applyLaterLeakDeltasToBasis(long epoch, Block boundary, Map<String, BigInteger> basis,
            BlockStoreInterface store) {
        try {
            byte[] raw = store.getPosState(LEAK_SERVICE, leakBasisUptoKey(epoch, boundary));
            if (raw == null) {
                // A store that cannot enumerate keys never wrote the mark; only
                // that legacy shape may skip the adjustment.
                return;
            }
            long from = Long.parseLong(new String(raw, StandardCharsets.UTF_8).trim());
            for (long e = from + 1; e < epoch; e++) {
                if (store.getPosState(LEAK_SERVICE, "applied_epoch_" + e) == null) {
                    continue;
                }
                for (Map.Entry<String, BigInteger> entry : basis.entrySet()) {
                    byte[] deltaRaw = store.getPosState(LEAK_SERVICE,
                            "delta_" + e + "_" + entry.getKey());
                    if (deltaRaw == null) {
                        continue;
                    }
                    BigInteger[] record = decodeLeakRecord(deltaRaw);
                    if (record != null && record[2].signum() > 0) {
                        entry.setValue(entry.getValue().subtract(record[2]));
                    }
                }
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // 2026-12-12 review: an unreadable/adjustment failure is not "the
            // basis already reflects prior leaks". Defer the apply.
            throw new TransientCheckException(
                    "inactivity-leak basis could not be adjusted for epoch " + epoch, e);
        }
    }

    /** Highest {@code applied_epoch_<e>} below {@code epoch}, or -1. */
    private static long highestAppliedLeakBelow(long epoch, BlockStoreInterface store) throws Exception {
        long best = -1;
        for (String key : store.getPosStateKeysByServicePrefix(LEAK_SERVICE, "applied_epoch_")) {
            if (!key.startsWith("applied_epoch_")) {
                continue;
            }
            try {
                long e = Long.parseLong(key.substring("applied_epoch_".length()));
                if (e < epoch && e > best) {
                    best = e;
                }
            } catch (NumberFormatException ignore) {
                // skip malformed key
            }
        }
        return best;
    }

    /** Chain-anchored finality state used only by the inactivity leak. */
    private static final class LeakFinality {
        final long finalizedEpoch;
        final boolean justified;
        final boolean finalized;
        final Sha256Hash blockHash;

        LeakFinality(long finalizedEpoch, boolean justified, boolean finalized, Sha256Hash blockHash) {
            this.finalizedEpoch = finalizedEpoch;
            this.justified = justified;
            this.finalized = finalized;
            this.blockHash = blockHash;
        }
    }

    /**
     * The canonical boundary beacon for {@code leakEpoch}'s application: the
     * FIRST reward-chain beacon at/below the boundary chainlength
     * {@code (leakEpoch + 1) * slotsPerEpoch}, derived from {@code reference}'s
     * ancestry.
     *
     * <p>Sixth-review finding 1: a leak epoch used to be evaluated at an
     * arbitrary beacon of the following epoch chosen by the confirm batch (and
     * even by {@code HashSet} order), so a late vote embedded after the crossing
     * beacon changed one node's delay but not another's. Walking back to the
     * canonical crossing beacon makes the included-attestation view, the FFG
     * replay and the applied amount identical on every node that confirms the
     * same chain.
     *
     * <p>FIN-N7 (2026-12-12 review): an unreadable reference position or an
     * unstored canonical boundary is <b>missing chain state</b>, not permission
     * to anchor the leak at whichever beacon this batch happened to contain.
     * The old fallback permanently froze a different leaked amount on the node
     * with the read gap. The read now defers; only a reference that has not yet
     * crossed the target position (derived boundary {@code null}) is itself the
     * canonical floor.
     */
    public Block canonicalLeakBoundary(long leakEpoch, Block reference, BlockStoreInterface store) {
        if (reference == null || store == null || networkParameters == null) {
            return reference;
        }
        long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
        if (slotsPerEpoch <= 0) {
            return reference;
        }
        long referenceChainlength = chainlengthOfBlock(reference, store);
        if (referenceChainlength < 0) {
            throw new TransientCheckException(
                    "inactivity-leak reference position is not readable for epoch " + leakEpoch);
        }
        Sha256Hash hash = epochBoundaryHash(leakEpoch + 1, reference.getHash(),
                referenceChainlength, store);
        if (hash == null) {
            // The reference has not crossed the target boundary yet: it is the
            // highest position at/below it and therefore the canonical floor.
            return reference;
        }
        try {
            Block canonical = store.get(hash);
            if (canonical == null) {
                throw new TransientCheckException(
                        "inactivity-leak canonical boundary " + hash
                                + " is not stored for epoch " + leakEpoch);
            }
            return canonical;
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "inactivity-leak canonical boundary is not readable for epoch " + leakEpoch, e);
        }
    }

    /**
     * The inactivity leak's finality as of {@code boundaryBeacon}'s reward
     * ancestry, or {@code null} when it cannot be derived yet.
     *
     * <p>This is deliberately NOT {@link #getLastFinalizedCheckpoint(BlockStoreInterface)}:
     * that map is per-process and advances on the slot tick, so a node whose
     * tick is one or two epochs behind (or a fresh store replaying history)
     * would compute a different delay for the same chain and freeze it in
     * {@code applied_epoch_}. Finality is a deterministic function of the
     * confirmed reward chain, so this method replays the FFG rules against the
     * chain view rooted at the confirming beacon. It is persisted as
     * {@code leak/fstate_<epoch>} so replay is incremental and a later batch
     * reaches the same answer instead of re-deriving node-local state.
     */
    private LeakFinality leakFinality(long epoch, Block boundaryBeacon,
            Map<String, AttestationData> included, BlockStoreInterface store) {
        if (epoch < 0 || boundaryBeacon == null || store == null) {
            return null;
        }
        try {
            long boundaryChainlength = chainlengthOfBlock(boundaryBeacon, store);
            if (boundaryChainlength < 0) {
                return null;
            }
            if (epoch == 0) {
                Sha256Hash genesis = epochBoundaryHash(0, boundaryBeacon.getHash(), boundaryChainlength, store);
                if (genesis == null) {
                    return null;
                }
                LeakFinality state = new LeakFinality(0, true, true, genesis);
                persistLeakFinality(0, state, boundaryBeacon, store);
                return state;
            }
            // Review of d843bc856: no incremental fast path. A persisted
            // fstate_ row was computed with the votes visible at ITS boundary,
            // while a re-derivation sees later votes and seeds with a different
            // finality convention; a node that missed the row (reorg sibling,
            // rebuilt pos_state) would compute a different leak amount. Every
            // node derives this from the boundary's own ancestry instead.
            LeakFinality state = null;
            long startEpoch;
            if (state != null) {
                startEpoch = epoch - 1;
            } else {
                // First evaluation after activation: seed from the highest
                // FINALIZED epoch of this beacon's own ancestry. The previous
                // seed read this node's persisted `ckpt_` rows (and the
                // `randao/fsep` marker as a fallback), which are written by
                // local finality progress: a node that had counted the
                // finalizing attestations and one that had not seeded the leak
                // at different epochs for the same beacon and then applied
                // different delays. The ancestry scan derives the same answer
                // from the embedded votes on both nodes.
                long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
                AncestryFinality ancestryFinality = finalityOnAncestry(boundaryBeacon, store,
                        slotsPerEpoch, epoch - 1);
                // Review of d843bc856: a walk cut short by a block missing on
                // THIS node is node-local; only the shared step cap is a common
                // truncation point every node reaches identically.
                if (!ancestryFinality.complete && !ancestryFinality.truncatedAtCap) {
                    return null;
                }
                long seedEpoch;
                long seedFinalizedEpoch;
                if (!ancestryFinality.complete && ancestryFinality.highestFinalizedEpoch < 0) {
                    // 2026-12-20 review item 8: the walk hit the shared step cap
                    // and found no finality inside it. Rescanning cannot help;
                    // carry the persisted finality state of the previous epoch
                    // forward instead of deferring forever — the leak is needed
                    // exactly when finality is this far behind. The row is keyed
                    // by the epoch boundary, so every node derives the same
                    // value; without it, defer as before.
                    LeakFinality persisted = readLeakFinality(epoch - 1, boundaryBeacon, store);
                    if (persisted == null || persisted.finalizedEpoch < 0) {
                        // Absence of finality is still unproven: defer instead of
                        // seeding at genesis, which would leak the whole history.
                        return null;
                    }
                    seedFinalizedEpoch = persisted.finalizedEpoch;
                    seedEpoch = seedFinalizedEpoch;
                } else {
                    seedEpoch = Math.max(0L, ancestryFinality.highestFinalizedEpoch);
                    seedFinalizedEpoch = seedEpoch;
                }
                // FIN-2 (review 2026-12-05): once the gap exceeds the vote
                // lookback the old code deferred forever — exactly when a stall
                // is long enough for the leak to matter. Votes in the gap are
                // not derivable from this boundary anyway; carry the last
                // finalized epoch forward and evaluate only this epoch, so the
                // leak delay keeps growing deterministically. A later pass
                // continues from the persisted fstate_<epoch>.
                if (epoch - seedEpoch > ATTESTATION_LOOKBACK_EPOCHS) {
                    Sha256Hash previousBoundary = epochBoundaryHash(epoch - 1,
                            boundaryBeacon.getHash(), boundaryChainlength, store);
                    if (previousBoundary == null) {
                        return null;
                    }
                    state = new LeakFinality(seedFinalizedEpoch, false, false, previousBoundary);
                    startEpoch = epoch - 1;
                } else {
                    Sha256Hash seedHash = epochBoundaryHash(seedEpoch, boundaryBeacon.getHash(),
                            boundaryChainlength, store);
                    if (seedHash == null) {
                        return null;
                    }
                    state = new LeakFinality(seedFinalizedEpoch, true,
                            seedEpoch == seedFinalizedEpoch, seedHash);
                    startEpoch = seedEpoch;
                }
            }
            Map<Long, Set<String>> equivocators = chainEquivocators(included);
            for (long e = startEpoch + 1; e <= epoch; e++) {
                LeakFinality next = evaluateLeakEpoch(e, boundaryBeacon, boundaryChainlength, state,
                        included, equivocators, store);
                if (next == null) {
                    return null;
                }
                state = next;
                persistLeakFinality(e, state, boundaryBeacon, store);
            }
            return state;
        } catch (TransientCheckException e) {
            // LK-N6: a store read failure must abort the batch, not defer with a
            // partial/un-leaked finality view that freezes different weights per
            // node.
            throw e;
        } catch (Exception e) {
            if (e instanceof net.bigtai.exception.BlockStoreException
                    || e.getCause() instanceof net.bigtai.exception.BlockStoreException) {
                throw new TransientCheckException(
                        "anchored inactivity-leak finality is not readable for epoch " + epoch, e);
            }
            log.debug("Anchored inactivity-leak finality failed for epoch {}: {}", epoch, e.getMessage());
            return null;
        }
    }

    private LeakFinality evaluateLeakEpoch(long epoch, Block boundaryBeacon, long boundaryChainlength,
            LeakFinality previous, Map<String, AttestationData> included,
            Map<Long, Set<String>> equivocators, BlockStoreInterface store) throws Exception {
        Sha256Hash target = epochBoundaryHash(epoch, boundaryBeacon.getHash(), boundaryChainlength, store);
        if (target == null) {
            return null;
        }
        // L0-5: chain-derived active set, as in isEpochFinalized.
        long slotsPerEpoch = networkParameters != null ? networkParameters.getSlotsPerEpoch() : 0L;
        List<StakeRecord> active = SlotService.seatValidatorsForEpoch(epoch, boundaryBeacon, store,
                slotsPerEpoch);
        if (active == null) {
            active = new ArrayList<>();
        }
        Map<String, BigInteger> stakeByPubkey = new HashMap<>();
        BigInteger total = BigInteger.ZERO;
        for (StakeRecord v : active) {
            BigInteger weight = StakeService.effectiveBalance(v);
            stakeByPubkey.put(Utils.HEX.encode(v.getPubkey()), weight);
            total = total.add(weight);
        }
        VoteFoldResult fold = voteFoldOnAncestry(boundaryBeacon.getHash(), boundaryChainlength,
                included, boundaryBeacon.getHash(), slotsPerEpoch, store, null, 0L,
                networkParameters);
        Set<Long> justifiedEpochs = fold.justified;
        BigInteger voted = BigInteger.ZERO;
        BigInteger link = BigInteger.ZERO;
        Map<String, AttestationData> chosen = fold.chosen(epoch);
        for (Map.Entry<String, AttestationData> entry : chosen.entrySet()) {
            BigInteger weight = stakeByPubkey.getOrDefault(entry.getKey(), BigInteger.ZERO);
            if (weight.signum() <= 0) {
                continue;
            }
            voted = voted.add(weight);
            Sha256Hash source = entry.getValue().getSourceCheckpoint();
            if (justifiedEpochs.contains(epoch - 1) && previous.blockHash != null
                    && previous.blockHash.equals(source)) {
                link = link.add(weight);
            }
        }
        boolean justified = total.signum() > 0 && isSupermajority(voted, total)
                && justifiedEpochs.contains(epoch);
        boolean finalized = false;
        long finalizedEpoch = previous.finalizedEpoch;
        if (justified && justifiedEpochs.contains(epoch - 1) && previous.blockHash != null
                && isSupermajority(link, total)) {
            // C4: the old shortcut marked an epoch finalized merely because its
            // parent was already finalized. Finality ALWAYS needs the
            // consecutive-epoch supermajority link.
            finalized = true;
            finalizedEpoch = epoch;
        }
        return new LeakFinality(finalizedEpoch, justified, finalized, target);
    }

    private boolean onBoundaryAncestry(Block boundaryBeacon, Sha256Hash hash, BlockStoreInterface store) {
        if (hash == null) {
            return false;
        }
        try {
            return descendsFrom(boundaryBeacon.getHash(), hash, store);
        } catch (TransientCheckException e) {
            // Used to decide whether a deferred leak basis may be reused. A read
            // failure is not "not on this ancestry": recomputing the basis from
            // the current branch would freeze a different leaked amount here.
            throw e;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 2026-12-09 review: {@code fstate_<epoch>} was validated only against
     * {@code boundary(epoch)}, which two branches can share while diverging
     * inside the inclusion window (the same collision F1 fixed for
     * {@code jstate_}). Key it by the epoch's freeze block when that block
     * exists; before the epoch freezes, key it by the evaluation beacon, which
     * is the branch prefix the state was actually computed from.
     */
    String leakFinalityKey(long epoch, Block boundaryBeacon, BlockStoreInterface store) {
        if (boundaryBeacon == null) {
            return "fstate_" + epoch + "_-";
        }
        Sha256Hash freeze = null;
        try {
            long chainlength = chainlengthOfBlock(boundaryBeacon, store);
            if (chainlength >= 0) {
                // FIN-2 (review 2026-12-05): key by the beacon that EVALUATES
                // this epoch, boundary(epoch+1). Every later caller derives the
                // same block from its own ancestry, so the fast path actually
                // hits. The old lookback freeze block (epoch+10) is in the
                // future for the epoch's own evaluation, so it always fell back
                // to the caller's beacon hash and no later pass could read it.
                freeze = epochBoundaryHash(epoch + 1,
                        boundaryBeacon.getHash(), chainlength, store);
            }
        } catch (TransientCheckException e) {
            // A read failure is missing chain state. Falling back to the
            // evaluation beacon hash here selected a node-local cache key and
            // froze a different leaked amount than every peer.
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "inactivity-leak finality key is not derivable for epoch " + epoch, e);
        }
        if (freeze == null) {
            freeze = boundaryBeacon.getHash();
        }
        return "fstate_" + epoch + "_" + freeze;
    }

    private void persistLeakFinality(long epoch, LeakFinality state, Block boundaryBeacon,
            BlockStoreInterface store) {
        try {
            String value = (state.blockHash == null ? "" : state.blockHash.toString())
                    + ":" + state.justified + ":" + state.finalized + ":" + state.finalizedEpoch;
            store.savePosState(LEAK_SERVICE, leakFinalityKey(epoch, boundaryBeacon, store),
                    value.getBytes(StandardCharsets.UTF_8));
            store.savePosState(LEAK_SERVICE, "cover_" + epoch, new byte[] { 1 });
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // 2026-12-21 review item 20: a swallowed write left this node on
            // pending_<e> forever while peers applied a different weight.
            throw new net.bigtai.server.data.TransientCheckException(
                    "chain-anchored leak finality could not be persisted for epoch " + epoch, e);
        }
    }

    private LeakFinality readLeakFinality(long epoch, Block boundaryBeacon, BlockStoreInterface store) {
        if (epoch < 0) {
            return null;
        }
        try {
            byte[] raw = store.getPosState(LEAK_SERVICE, leakFinalityKey(epoch, boundaryBeacon, store));
            if (raw == null || raw.length == 0) {
                return null;
            }
            String[] parts = new String(raw, StandardCharsets.UTF_8).split(":", -1);
            if (parts.length != 4) {
                return null;
            }
            Sha256Hash hash = parts[0].isEmpty() ? null : Sha256Hash.wrap(Utils.HEX.decode(parts[0]));
            long boundaryChainlength = chainlengthOfBlock(boundaryBeacon, store);
            if (boundaryChainlength < 0) {
                return null;
            }
            Sha256Hash expected = epochBoundaryHash(epoch, boundaryBeacon.getHash(),
                    boundaryChainlength, store);
            if (expected == null || !expected.equals(hash)) {
                return null; // reorged / stale key: re-derive from THIS ancestry
            }
            return new LeakFinality(Long.parseLong(parts[3]), Boolean.parseBoolean(parts[1]),
                    Boolean.parseBoolean(parts[2]), hash);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // 2026-12-21 review item 20: an unreadable row is missing chain
            // state; returning null silently deferred the epoch forever.
            throw new net.bigtai.server.data.TransientCheckException(
                    "chain-anchored leak finality is not readable for epoch " + epoch, e);
        }
    }

    /**
     * Read-only canonical leak finality for one epoch on a boundary beacon's
     * own reward ancestry (A.7 canonical snapshot rules). This mirrors
     * {@link #leakFinality} without persisting any {@code fstate_}/{@code cover_}
     * rows and without consulting node-local persisted finality state.
     */
    public record CanonicalLeakFinality(long finalizedEpoch, boolean justified, boolean finalized,
            Sha256Hash blockHash) {
    }

    /**
     * A.7 read-only leak processing view for one epoch. {@code available} is
     * false when the chain state needed to derive the epoch outcome is
     * unavailable (the caller must defer); {@code leakActive} is true only when
     * finality delay exceeds the inactivity penalty threshold and the epoch's
     * quadratic leak is applied.
     */
    public record CanonicalLeakBond(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex,
            BigInteger amount, long activatedEpoch) {
    }

    /** Exact canonical delta record written for one validator at one leak epoch. */
    public record CanonicalLeakDelta(String recordValue, BigInteger pre, BigInteger reduced,
            BigInteger applied, BigInteger minted, List<CanonicalLeakBond> burned,
            Sha256Hash mintBlock, Sha256Hash mintTx, long mintActivatedEpoch) {
        public boolean valueReal() {
            return burned != null && !burned.isEmpty();
        }
    }

    /**
     * One canonical STAKE/SLASHING/EXIT transition confirmed on the boundary
     * beacon's ancestry between the epoch basis position and the leak
     * boundary. These transitions run before the leak at the same chainlength
     * (PosTransitionService orders transitions before a leak), so the leak's
     * application-time current row includes them even though the epoch basis
     * {@code pre} (bounded at the epoch end) does not.
     */
    private record CanonicalBoundaryTransition(Sha256Hash blockHash, long position, char kind,
            Sha256Hash confirmingBeacon, StakeRecord stake) {
    }

    public record CanonicalLeakOutcome(boolean available, String deferReason,
            long finalizedEpoch, boolean justified, boolean finalized, Sha256Hash targetBoundary,
            long delay, long delayCanonical, boolean leakActive,
            Map<String, BigInteger> basis, Set<String> voters,
            Map<String, CanonicalLeakDelta> deltas, Map<String, String> deltaDeferReasons) {
        static CanonicalLeakOutcome unavailable(String reason) {
            return new CanonicalLeakOutcome(false,
                    reason == null || reason.isBlank() ? "leak-outcome-unavailable" : reason,
                    0L, false, false, null, 0L, 0L, false, Map.of(), Set.of(), Map.of(), Map.of());
        }

        /** The exact UTF-8 value persisted in {@code leak/fstate_<epoch>_<freeze>}. */
        public String fstateValue() {
            return (targetBoundary == null ? "" : targetBoundary.toString())
                    + ":" + justified + ":" + finalized + ":" + finalizedEpoch;
        }
    }

    /**
     * Computes the inert, chain-only leak outcome for {@code epoch} anchored on
     * {@code boundaryBeacon}. No state is written; missing/unreadable chain
     * state returns an unavailable outcome instead of fabricating a value.
     */
    public static CanonicalLeakOutcome canonicalLeakOutcome(long epoch, Block boundaryBeacon,
            BlockStoreInterface store, NetworkParameters params) {
        if (epoch < 0 || boundaryBeacon == null || store == null || params == null) {
            return CanonicalLeakOutcome.unavailable("leak-outcome-inputs-unavailable");
        }
        long slotsPerEpoch = params.getSlotsPerEpoch();
        if (slotsPerEpoch <= 0) {
            return CanonicalLeakOutcome.unavailable("leak-outcome-slots-unavailable");
        }
        try {
            long boundaryChainlength = chainlengthOfBlock(boundaryBeacon, store);
            if (boundaryChainlength < 0) {
                return CanonicalLeakOutcome.unavailable("leak-boundary-position-unavailable");
            }
            Map<String, AttestationData> included =
                    includedAttestationsFrom(boundaryBeacon.getHash(), store, slotsPerEpoch);
            CanonicalLeakFinality finality = canonicalLeakFinality(epoch, boundaryBeacon,
                    boundaryChainlength, included, slotsPerEpoch, params, store);
            if (finality == null) {
                return CanonicalLeakOutcome.unavailable("leak-finality-unavailable");
            }
            Set<String> equivocators = chainEquivocators(included).getOrDefault(epoch, Set.of());
            Set<String> voters;
            try {
                voters = votersInEpochWindow(epoch, boundaryBeacon, store, slotsPerEpoch,
                        equivocators);
            } catch (TransientCheckException e) {
                return CanonicalLeakOutcome.unavailable(
                        "leak-voters-unavailable:" + e.getMessage());
            }
            List<StakeRecord> active;
            try {
                active = SlotService.seatValidatorsForEpoch(epoch, boundaryBeacon, store,
                        slotsPerEpoch);
            } catch (TransientCheckException e) {
                return CanonicalLeakOutcome.unavailable(
                        "leak-basis-unavailable:" + e.getMessage());
            }
            Map<String, BigInteger> basis = new java.util.TreeMap<>();
            Map<String, StakeRecord> activeByPubkey = new java.util.HashMap<>();
            if (active != null) {
                for (StakeRecord v : active) {
                    if (v == null || v.getPubkey() == null || v.getAmount() == null) {
                        continue;
                    }
                    String pubHex = Utils.HEX.encode(v.getPubkey());
                    basis.put(pubHex, v.getAmount());
                    activeByPubkey.put(pubHex, v);
                }
            }
            long delay = epoch - finality.finalizedEpoch();
            long delayCanonical = InactivityLeakMath.delayCanonical(delay, slotsPerEpoch);
            boolean leakActive = delay > inactivityPenaltyThresholdEpochs(slotsPerEpoch);
            Map<String, CanonicalLeakDelta> deltas = new java.util.LinkedHashMap<>();
            Map<String, String> deltaDeferReasons = new java.util.LinkedHashMap<>();
            if (leakActive) {
                // Resolve the application-time basis identity from the chain
                // ancestry once for this boundary. The seat read / frozen
                // snapshot may be missing immutable fields (legacy rows) or
                // carry C-tip identity and lifecycle columns that changed after
                // the epoch basis; neither is safe to copy into the leak record.
                AncestryFold leakFold;
                AncestryFold.Derived basisDerived;
                try {
                    leakFold = AncestryFold.walk(boundaryBeacon.getHash(), boundaryChainlength,
                            store, params);
                    if (!leakFold.isComplete()) {
                        return CanonicalLeakOutcome.unavailable(
                                "leak-basis-ancestry-incomplete:" + boundaryBeacon.getHash());
                    }
                    basisDerived = leakFold.derive(store);
                } catch (TransientCheckException e) {
                    return CanonicalLeakOutcome.unavailable(
                            "leak-basis-ancestry-unavailable:" + e.getMessage());
                } catch (Exception e) {
                    return CanonicalLeakOutcome.unavailable(
                            "leak-basis-ancestry-unavailable:"
                                    + (e.getMessage() == null ? "unreadable" : e.getMessage()));
                }
                long basisBound = BlockStoreInterface.activeSetPositionBound(boundaryChainlength,
                        epoch, slotsPerEpoch);
                Map<String, List<CanonicalBoundaryTransition>> boundaryTransitions;
                try {
                    boundaryTransitions = canonicalBoundaryTransitions(epoch, boundaryBeacon,
                            boundaryChainlength, slotsPerEpoch, store, params, leakFold);
                } catch (TransientCheckException e) {
                    return CanonicalLeakOutcome.unavailable(
                            "leak-boundary-transitions-unavailable:" + e.getMessage());
                } catch (Exception e) {
                    return CanonicalLeakOutcome.unavailable(
                            "leak-boundary-transitions-unavailable:"
                                    + (e.getMessage() == null ? "unreadable" : e.getMessage()));
                }
                for (Map.Entry<String, BigInteger> entry : basis.entrySet()) {
                    String pubHex = entry.getKey();
                    if (voters.contains(pubHex)) {
                        continue;
                    }
                    BigInteger pre = entry.getValue();
                    if (pre == null || pre.signum() <= 0) {
                        continue;
                    }
                    byte[] pubkey;
                    try {
                        pubkey = Utils.HEX.decode(pubHex);
                    } catch (Exception ignore) {
                        continue;
                    }
                    try {
                        // Reconstruct the application-time row from the epoch
                        // basis and the same-boundary transitions. The basis row
                        // is built from the authoritative stake generation or
                        // seed identity at the basis bound with lifecycle flags
                        // cleared; raw seat rows are not trusted for immutable
                        // identity, activation or mutable C-tip flags.
                        StakeRecord basisRow = activeByPubkey.get(pubHex);
                        if (basisRow == null || basisRow.getAmount() == null) {
                            deltaDeferReasons.put(pubHex,
                                    "leak-basis-unavailable:" + pubHex);
                            continue;
                        }
                        StakeRecord canonicalBasis = canonicalBasisStake(pre, pubkey, pubHex,
                                basisRow, basisBound, basisDerived, store, params);
                        if (canonicalBasis == null) {
                            deltaDeferReasons.put(pubHex,
                                    "leak-basis-identity-unavailable:" + pubHex);
                            continue;
                        }
                        List<CanonicalBoundaryTransition> transitions =
                                boundaryTransitions.getOrDefault(pubHex, List.of());
                        CanonicalLeakDelta delta = canonicalLeakDelta(epoch, boundaryBeacon,
                                boundaryChainlength, pre, delayCanonical, slotsPerEpoch,
                                canonicalBasis, pubkey, transitions, store, params);
                        if (delta != null) {
                            deltas.put(pubHex, delta);
                        }
                    } catch (TransientCheckException e) {
                        deltaDeferReasons.put(pubHex, "leak-delta-unavailable:"
                                + (e.getMessage() == null ? pubHex : e.getMessage()));
                    } catch (Exception e) {
                        deltaDeferReasons.put(pubHex, "leak-delta-unavailable:"
                                + (e.getMessage() == null ? pubHex : e.getMessage()));
                    }
                }
            }
            return new CanonicalLeakOutcome(true, null, finality.finalizedEpoch(),
                    finality.justified(), finality.finalized(), finality.blockHash(),
                    delay, delayCanonical, leakActive, java.util.Collections.unmodifiableMap(basis),
                    java.util.Collections.unmodifiableSet(voters),
                    java.util.Collections.unmodifiableMap(deltas),
                    java.util.Collections.unmodifiableMap(deltaDeferReasons));
        } catch (TransientCheckException e) {
            return CanonicalLeakOutcome.unavailable(
                    e.getMessage() == null ? "leak-outcome-unavailable" : e.getMessage());
        } catch (Exception e) {
            return CanonicalLeakOutcome.unavailable(
                    "leak-outcome-unavailable:" + e.getMessage());
        }
    }

    /**
     * Collects the canonical transition stream that ran before the leak at
     * {@code boundaryChainlength}: accepted STAKE/SLASHING/EXIT references
     * confirmed on the boundary ancestry strictly above the epoch basis
     * position and at or below the leak boundary. Sorted exactly like
     * {@code PosTransitionService} (position, then block hash), so a
     * same-position top-up or slash is replayed in the order the live apply
     * used.
     */
    private static Map<String, List<CanonicalBoundaryTransition>> canonicalBoundaryTransitions(
            long epoch, Block boundaryBeacon, long boundaryChainlength, long slotsPerEpoch,
            BlockStoreInterface store, NetworkParameters params, AncestryFold precomputedFold)
            throws Exception {
        long basisBound = BlockStoreInterface.activeSetPositionBound(boundaryChainlength, epoch,
                slotsPerEpoch);
        if (boundaryChainlength <= basisBound) {
            return Map.of();
        }
        // Walk only the narrow reward-ancestry window above the epoch basis
        // first. Most boundaries confirm no transitions at all, so this avoids
        // folding or deriving the whole ancestry for every leak epoch.
        Map<Sha256Hash, WindowTransitionRef> windowRefs = new java.util.LinkedHashMap<>();
        Sha256Hash cursor = boundaryBeacon.getHash();
        Set<Sha256Hash> visited = new HashSet<>();
        int steps = 0;
        while (cursor != null && visited.add(cursor)) {
            if (++steps > 100_000) {
                throw new TransientCheckException(
                        "leak-boundary-window-walk-exhausted:" + boundaryBeacon.getHash());
            }
            Block block = store.get(cursor);
            long position = -1L;
            Sha256Hash prevReward = null;
            java.util.Collection<Sha256Hash> declared = null;
            if (block != null) {
                if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    break;
                }
                if (block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                    cursor = block.getPrevBlockHash();
                    continue;
                }
                if (block.getTransactions() != null && !block.getTransactions().isEmpty()
                        && block.getTransactions().get(0).getData() != null) {
                    try {
                        net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                                .parseChecked(block.getTransactions().get(0).getData());
                        if (ri != null) {
                            position = ri.getChainlength();
                            prevReward = ri.getPrevRewardHash();
                            declared = ri.getBlocks();
                        }
                    } catch (Exception ignore) {
                        // fall through to the durable branch fact
                    }
                }
            }
            if (position < 0) {
                BranchFacts.BeaconFact fact = BranchFacts.read(cursor, store);
                if (fact != null) {
                    position = fact.chainlength();
                    prevReward = fact.prevReward();
                    declared = fact.references();
                }
            }
            if (position < 0) {
                throw new TransientCheckException(
                        "leak-boundary-window-position-unavailable:" + cursor);
            }
            if (position <= basisBound) {
                break;
            }
            if (position <= boundaryChainlength && declared != null && !declared.isEmpty()) {
                Set<Sha256Hash> accepted = net.bigtai.server.service.base.ReferenceVerdicts
                        .acceptedReferencesOnBranch(store, cursor, declared);
                for (Sha256Hash ref : accepted) {
                    if (ref == null) {
                        continue;
                    }
                    WindowTransitionRef prior = windowRefs.get(ref);
                    if (prior == null || position < prior.position()) {
                        windowRefs.put(ref, new WindowTransitionRef(ref, position, cursor));
                    }
                }
            }
            if (prevReward == null || Sha256Hash.ZERO_HASH.equals(prevReward)) {
                break;
            }
            cursor = prevReward;
        }
        if (windowRefs.isEmpty()) {
            return Map.of();
        }
        // A reference confirmed in the window may also have an EARLIER
        // confirmation at or below the basis bound. Resolve the earliest
        // confirmation positions from the ancestry fold before replaying it.
        AncestryFold fold = precomputedFold != null ? precomputedFold
                : AncestryFold.walk(boundaryBeacon.getHash(), boundaryChainlength,
                        store, params);
        if (!fold.isComplete()) {
            throw new TransientCheckException(
                    "leak-boundary-ancestry-incomplete:" + boundaryBeacon.getHash());
        }
        Map<Sha256Hash, Long> confirmed = fold.confirmedBlocks();
        Map<Sha256Hash, Sha256Hash> confirmingBeacons = fold.confirmingBeacons();
        List<WindowTransitionRef> refs = new ArrayList<>();
        for (WindowTransitionRef candidate : windowRefs.values()) {
            Long earliest = confirmed.get(candidate.blockHash());
            long position = earliest != null ? earliest : candidate.position();
            if (position <= basisBound || position > boundaryChainlength) {
                continue;
            }
            Sha256Hash confirmingBeacon = confirmingBeacons.get(candidate.blockHash());
            if (confirmingBeacon == null) {
                confirmingBeacon = candidate.confirmingBeacon();
            }
            refs.add(new WindowTransitionRef(candidate.blockHash(), position, confirmingBeacon));
        }
        refs.sort(Comparator.comparingLong(WindowTransitionRef::position)
                .thenComparing(ref -> ref.blockHash().toString()));
        Map<String, List<CanonicalBoundaryTransition>> byPubkey = new java.util.LinkedHashMap<>();
        for (WindowTransitionRef ref : refs) {
            Block block = store.get(ref.blockHash());
            BranchFacts.ActionFact action = null;
            if (block == null) {
                action = BranchFacts.readAction(ref.blockHash(), store);
                if (action == null) {
                    throw new TransientCheckException(
                            "leak-boundary-transition-block-missing:" + ref.blockHash());
                }
            }
            BlockType type = block != null ? block.getBlockType() : actionBlockType(action);
            if (type != BlockType.BLOCKTYPE_STAKE && type != BlockType.BLOCKTYPE_SLASHING
                    && type != BlockType.BLOCKTYPE_EXIT) {
                continue;
            }
            long opPosition = block != null ? chainlengthOfBlock(block, store) : ref.position();
            if (opPosition < 0) {
                opPosition = ref.position();
            }
            if (opPosition > boundaryChainlength) {
                continue; // sorted after the leak at this boundary
            }
            String pubHex;
            char kind;
            StakeRecord stake = null;
            if (type == BlockType.BLOCKTYPE_STAKE) {
                if (block != null) {
                    stake = StakeService.stakeRecordFromBlock(block, store, params);
                } else if (action != null && action.pubkey() != null) {
                    stake = new StakeRecord(action.pubkey(), action.amount(),
                            action.withdrawalCredentials());
                    stake.setTxHash(action.txHash());
                    stake.setActivatedEpoch(action.activation());
                    stake.setBlockHash(ref.blockHash());
                }
                if (stake == null || stake.getPubkey() == null || stake.getAmount() == null) {
                    continue;
                }
                pubHex = Utils.HEX.encode(stake.getPubkey());
                kind = 'S';
            } else if (type == BlockType.BLOCKTYPE_SLASHING) {
                byte[] pubkey = canonicalTransitionPubkey(block, action, ref.blockHash(), store);
                if (pubkey == null) {
                    throw new TransientCheckException(
                            "leak-boundary-slash-pubkey-unavailable:" + ref.blockHash());
                }
                pubHex = Utils.HEX.encode(pubkey);
                kind = 'L';
            } else {
                byte[] pubkey = canonicalTransitionPubkey(block, action, ref.blockHash(), store);
                if (pubkey == null) {
                    // EXIT does not change the amount; an unidentifiable exit
                    // can only matter to a later same-window STAKE. Fail closed
                    // so the delta is deferred instead of guessing.
                    throw new TransientCheckException(
                            "leak-boundary-exit-pubkey-unavailable:" + ref.blockHash());
                }
                pubHex = Utils.HEX.encode(pubkey);
                kind = 'X';
            }
            byPubkey.computeIfAbsent(pubHex, k -> new ArrayList<>())
                    .add(new CanonicalBoundaryTransition(ref.blockHash(), opPosition, kind,
                            ref.confirmingBeacon(), stake));
        }
        return byPubkey;
    }

    private record WindowTransitionRef(Sha256Hash blockHash, long position,
            Sha256Hash confirmingBeacon) {
    }

    private static BlockType actionBlockType(BranchFacts.ActionFact action) {
        if (action == null) {
            return null;
        }
        return switch (action.kind()) {
            case 'S' -> BlockType.BLOCKTYPE_STAKE;
            case 'L' -> BlockType.BLOCKTYPE_SLASHING;
            case 'X' -> BlockType.BLOCKTYPE_EXIT;
            default -> null;
        };
    }

    private static byte[] canonicalTransitionPubkey(Block block, BranchFacts.ActionFact action,
            Sha256Hash blockHash, BlockStoreInterface store) {
        if (action != null && action.pubkey() != null) {
            return action.pubkey();
        }
        BranchFacts.ActionFact stored = BranchFacts.readAction(blockHash, store);
        if (stored != null && stored.pubkey() != null) {
            return stored.pubkey();
        }
        if (block == null || block.getTransactions() == null || block.getTransactions().isEmpty()
                || block.getTransactions().get(0).getData() == null) {
            return null;
        }
        try {
            if (block.getBlockType() == BlockType.BLOCKTYPE_EXIT) {
                @SuppressWarnings("unchecked")
                Map<String, Object> data = Json.jsonmapper().readValue(
                        block.getTransactions().get(0).getData(), Map.class);
                Object pub = data.get("pubkey");
                return pub == null ? null : Utils.HEX.decode(String.valueOf(pub));
            }
            if (block.getBlockType() == BlockType.BLOCKTYPE_SLASHING) {
                @SuppressWarnings("unchecked")
                Map<String, Object> data = Json.jsonmapper().readValue(
                        block.getTransactions().get(0).getData(), Map.class);
                Object att = data.get("attestation1");
                if (att == null) {
                    return null;
                }
                AttestationData parsed = Json.jsonmapper().convertValue(att,
                        AttestationData.class);
                return parsed == null ? null : parsed.getValidatorPubkey();
            }
        } catch (Exception ignore) {
            return null;
        }
        return null;
    }

    private static CanonicalLeakFinality canonicalLeakFinality(long epoch, Block boundaryBeacon,
            long boundaryChainlength, Map<String, AttestationData> included, long slotsPerEpoch,
            NetworkParameters params, BlockStoreInterface store) throws Exception {
        if (epoch < 0 || boundaryBeacon == null || store == null) {
            return null;
        }
        if (epoch == 0) {
            Sha256Hash genesis = epochBoundaryHash(0, boundaryBeacon.getHash(),
                    boundaryChainlength, slotsPerEpoch, store);
            if (genesis == null) {
                return null;
            }
            return new CanonicalLeakFinality(0, true, true, genesis);
        }
        AncestryFinality ancestryFinality = finalityOnAncestry(boundaryBeacon, store,
                slotsPerEpoch, epoch - 1);
        if (!ancestryFinality.complete && !ancestryFinality.truncatedAtCap) {
            return null;
        }
        long seedEpoch;
        long seedFinalizedEpoch;
        if (!ancestryFinality.complete && ancestryFinality.highestFinalizedEpoch < 0) {
            // The persisted fstate fallback is node-local; a pure chain replay
            // cannot reproduce a carried-forward row from truncated ancestry.
            return null;
        }
        seedEpoch = Math.max(0L, ancestryFinality.highestFinalizedEpoch);
        seedFinalizedEpoch = seedEpoch;
        CanonicalLeakFinality state;
        long startEpoch;
        if (epoch - seedEpoch > ATTESTATION_LOOKBACK_EPOCHS) {
            Sha256Hash previousBoundary = epochBoundaryHash(epoch - 1,
                    boundaryBeacon.getHash(), boundaryChainlength, slotsPerEpoch, store);
            if (previousBoundary == null) {
                return null;
            }
            state = new CanonicalLeakFinality(seedFinalizedEpoch, false, false, previousBoundary);
            startEpoch = epoch - 1;
        } else {
            Sha256Hash seedHash = epochBoundaryHash(seedEpoch, boundaryBeacon.getHash(),
                    boundaryChainlength, slotsPerEpoch, store);
            if (seedHash == null) {
                return null;
            }
            state = new CanonicalLeakFinality(seedFinalizedEpoch, true,
                    seedEpoch == seedFinalizedEpoch, seedHash);
            startEpoch = seedEpoch;
        }
        Map<Long, Set<String>> equivocators = chainEquivocators(included);
        for (long e = startEpoch + 1; e <= epoch; e++) {
            CanonicalLeakFinality next = evaluateCanonicalLeakEpoch(e, boundaryBeacon,
                    boundaryChainlength, state, included, equivocators, slotsPerEpoch, params,
                    store);
            if (next == null) {
                return null;
            }
            state = next;
        }
        return state;
    }

    private static CanonicalLeakFinality evaluateCanonicalLeakEpoch(long epoch, Block boundaryBeacon,
            long boundaryChainlength, CanonicalLeakFinality previous,
            Map<String, AttestationData> included, Map<Long, Set<String>> equivocators,
            long slotsPerEpoch, NetworkParameters params, BlockStoreInterface store)
            throws Exception {
        Sha256Hash target = epochBoundaryHash(epoch, boundaryBeacon.getHash(),
                boundaryChainlength, slotsPerEpoch, store);
        if (target == null) {
            return null;
        }
        List<StakeRecord> active = SlotService.seatValidatorsForEpoch(epoch, boundaryBeacon,
                store, slotsPerEpoch);
        if (active == null) {
            active = new ArrayList<>();
        }
        Map<String, BigInteger> stakeByPubkey = new HashMap<>();
        BigInteger total = BigInteger.ZERO;
        for (StakeRecord v : active) {
            BigInteger weight = StakeService.effectiveBalance(v);
            stakeByPubkey.put(Utils.HEX.encode(v.getPubkey()), weight);
            total = total.add(weight);
        }
        VoteFoldResult fold = voteFoldOnAncestry(boundaryBeacon.getHash(), boundaryChainlength,
                included, boundaryBeacon.getHash(), slotsPerEpoch, store, null, 0L, params);
        Set<Long> justifiedEpochs = fold.justified;
        BigInteger voted = BigInteger.ZERO;
        BigInteger link = BigInteger.ZERO;
        Map<String, AttestationData> chosen = fold.chosen(epoch);
        for (Map.Entry<String, AttestationData> entry : chosen.entrySet()) {
            BigInteger weight = stakeByPubkey.getOrDefault(entry.getKey(), BigInteger.ZERO);
            if (weight.signum() <= 0) {
                continue;
            }
            voted = voted.add(weight);
            Sha256Hash source = entry.getValue().getSourceCheckpoint();
            if (justifiedEpochs.contains(epoch - 1) && previous.blockHash() != null
                    && previous.blockHash().equals(source)) {
                link = link.add(weight);
            }
        }
        boolean justified = total.signum() > 0 && isSupermajority(voted, total)
                && justifiedEpochs.contains(epoch);
        boolean finalized = false;
        long finalizedEpoch = previous.finalizedEpoch();
        if (justified && justifiedEpochs.contains(epoch - 1) && previous.blockHash() != null
                && isSupermajority(link, total)) {
            finalized = true;
            finalizedEpoch = epoch;
        }
        return new CanonicalLeakFinality(finalizedEpoch, justified, finalized, target);
    }

    /** Public read-only wrapper for the deterministic leak mint tx hash. */
    public static Sha256Hash canonicalLeakMintTxHash(long epoch, byte[] pubkey) {
        return leakMintTxHash(epoch, pubkey);
    }

    private static long chainlengthOfBlock(Block block, BlockStoreInterface store) {
        if (block == null) {
            return -1;
        }
        long cl = rewardChainlengthOf(block.getHash(), store);
        if (cl >= 0) {
            return cl;
        }
        // Callers may hold the parsed block even when the store's synthetic
        // fixture key is not the block's content hash; its own reward header is
        // still the authoritative position. ONLY a beacon carries RewardInfo in
        // transaction 0 — parsing a genesis/action block here read garbage.
        if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
            try {
                net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                        .parseChecked(block.getTransactions().get(0).getData());
                if (ri != null && ri.getChainlength() >= 0) {
                    return ri.getChainlength();
                }
            } catch (Exception ignored) {
                // fall through to the evaluation row
            }
        }
        try {
            net.bigtai.core.BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(block.getHash());
            return evaluation != null ? evaluation.getChainlength() : -1;
        } catch (Exception e) {
            return -1;
        }
    }

    // C4: the ancestry-justified set is a pure function of (tip, chain view).
    // Memoize it per exact key; a confirmation batch asks for the same view
    // from finality, the bootstrap window and the leak evaluator.
    //
    // 2026-12-09 review: the old single volatile entry held only the LAST
    // (tip, inclusion view). Callers that alternate between two views of the
    // same tip evicted each other, so the cache effectively never hit. A
    // bounded exact-key map keeps each view and stays memory-bounded.
    private record JustifiedCacheKey(BlockStoreInterface store, Sha256Hash tip, long chainlength,
            long slots, Sha256Hash inclusionTip, Sha256Hash voteSetDigest, long requiredChosenEpoch) {
    }

    private static final int JUSTIFIED_CACHE_MAX = 64;
    private static final java.util.concurrent.ConcurrentHashMap<JustifiedCacheKey, VoteFoldResult>
            JUSTIFIED_CACHE = new java.util.concurrent.ConcurrentHashMap<>();

    /** Test/chain-reset hook. */
    public static void clearJustifiedOnAncestryCache() {
        JUSTIFIED_CACHE.clear();
    }

    /** Package-visible for the cache regression test. */
    static int justifiedCacheSize() {
        return JUSTIFIED_CACHE.size();
    }

    /**
     * C4 (2026-12-06 review): the epochs justified on {@code tipHash}'s reward
     * ancestry, evaluated in ASCENDING epoch order. A target counts only when
     * its source is the canonical epoch boundary on that same ancestry and the
     * source epoch is already in this set. Genesis (epoch 0) is justified by
     * definition. This is the single source rule used by finality, the
     * bootstrap-window counter and the inactivity-leak evaluator.
     */
    static Set<Long> justifiedOnAncestry(Sha256Hash tipHash, long tipChainlength,
            Map<String, AttestationData> included, long slotsPerEpoch, BlockStoreInterface store) {
        // The legacy entry point has no explicit inclusion tip; the caller's
        // included map is rooted at the tip it passed, so use it as the view.
        return justifiedOnAncestry(tipHash, tipChainlength, included, tipHash, slotsPerEpoch, store);
    }

    /**
     * C1: the justified set of {@code tipHash} using {@code inclusionTipHash} as
     * the upper bound for the chain votes that may be counted. The inclusion tip
     * is normally the confirmed tip (finality/bootstrap) or the confirming
     * beacon (inactivity leak); it is a chain fact, never local checkpoint
     * bookkeeping.
     */
    static Set<Long> justifiedOnAncestry(Sha256Hash tipHash, long tipChainlength,
            Map<String, AttestationData> included, Sha256Hash inclusionTipHash,
            long slotsPerEpoch, BlockStoreInterface store) {
        if (tipHash == null || store == null || slotsPerEpoch <= 0) {
            return Set.of(0L);
        }
        // R-7 (2026-12-15 review): the inclusion VIEW is derived from the chain
        // at inclusionTipHash. Keying on its digest made a re-derived view miss
        // after every batch; the inclusion tip is the stable identity.
        return voteFoldOnAncestry(tipHash, tipChainlength, included, inclusionTipHash,
                slotsPerEpoch, store).justified;
    }

    /** Cached ordered branch-local vote fold (justification + chosen copies + effects). */
    static VoteFoldResult voteFoldOnAncestry(Sha256Hash tipHash, long tipChainlength,
            Map<String, AttestationData> included, Sha256Hash inclusionTipHash,
            long slotsPerEpoch, BlockStoreInterface store) {
        return voteFoldOnAncestry(tipHash, tipChainlength, included, inclusionTipHash,
                slotsPerEpoch, store, null, 0L, null);
    }

    static VoteFoldResult voteFoldOnAncestry(Sha256Hash tipHash, long tipChainlength,
            Map<String, AttestationData> included, Sha256Hash inclusionTipHash,
            long slotsPerEpoch, BlockStoreInterface store,
            Map<Long, Set<String>> extraExcluded) {
        return voteFoldOnAncestry(tipHash, tipChainlength, included, inclusionTipHash,
                slotsPerEpoch, store, extraExcluded, 0L, null);
    }

    static VoteFoldResult voteFoldOnAncestry(Sha256Hash tipHash, long tipChainlength,
            Map<String, AttestationData> included, Sha256Hash inclusionTipHash,
            long slotsPerEpoch, BlockStoreInterface store,
            Map<Long, Set<String>> extraExcluded, long requiredChosenEpoch) {
        return voteFoldOnAncestry(tipHash, tipChainlength, included, inclusionTipHash,
                slotsPerEpoch, store, extraExcluded, requiredChosenEpoch, null);
    }

    static VoteFoldResult voteFoldOnAncestry(Sha256Hash tipHash, long tipChainlength,
            Map<String, AttestationData> included, Sha256Hash inclusionTipHash,
            long slotsPerEpoch, BlockStoreInterface store,
            Map<Long, Set<String>> extraExcluded, long requiredChosenEpoch,
            NetworkParameters params) {
        if (tipHash == null || store == null || slotsPerEpoch <= 0) {
            return VoteFoldResult.genesisOnly();
        }
        Map<Long, Set<String>> extras = normalizeExcluded(extraExcluded);
        if (!extras.isEmpty()) {
            // An ad-hoc exclusion set is not part of the persisted justified
            // state/cache key; compute it without writing frozen seed rows.
            return chainJustificationFold(tipHash, tipChainlength,
                    inclusionTipHash == null ? tipHash : inclusionTipHash,
                    included, slotsPerEpoch, store, extras, false, requiredChosenEpoch,
                    params);
        }
        JustifiedCacheKey key = new JustifiedCacheKey(store, tipHash, tipChainlength, slotsPerEpoch,
                inclusionTipHash == null ? tipHash : inclusionTipHash, voteSetDigest(included),
                requiredChosenEpoch);
        VoteFoldResult cached = JUSTIFIED_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        VoteFoldResult result = chainJustificationFold(tipHash, tipChainlength,
                inclusionTipHash == null ? tipHash : inclusionTipHash,
                included, slotsPerEpoch, store, null, true, requiredChosenEpoch, params);
        if (JUSTIFIED_CACHE.size() >= JUSTIFIED_CACHE_MAX) {
            JUSTIFIED_CACHE.clear();
        }
        JUSTIFIED_CACHE.put(key, result);
        return result;
    }

    private static Map<Long, Set<String>> normalizeExcluded(Map<Long, Set<String>> extraExcluded) {
        if (extraExcluded == null || extraExcluded.isEmpty()) {
            return Map.of();
        }
        Map<Long, Set<String>> out = new HashMap<>();
        for (Map.Entry<Long, Set<String>> e : extraExcluded.entrySet()) {
            if (e.getKey() == null || e.getValue() == null || e.getValue().isEmpty()) {
                continue;
            }
            out.put(e.getKey(), new HashSet<>(e.getValue()));
        }
        return out;
    }

    /**
     * C1 (2026-12-07 review): justification must be carried by the chain, not
     * by this node's {@code casper/ckpt_<epoch>} bookkeeping.
     *
     * <p>The seed is derived ONLY from votes embedded in the reward chain and
     * persisted as {@code casper/jstate_<epoch>_<freezeHash>}, where
     * {@code freezeHash} is the reward block at
     * {@code (epoch + W) * slotsPerEpoch} on this ancestry. A stored state is
     * usable only when its freeze hash IS this ancestry's freeze block, so a
     * sibling branch's row is refused even when the two branches share
     * {@code boundary(epoch)}.
     *
     * <p>With no usable state the chain is walked to derive the set from its
     * embedded votes. If that walk cannot reach the earliest needed epoch, the
     * answer is deferred with {@link TransientCheckException} instead of
     * guessing genesis-only justification.
     *
     * <p>A saved state is a snapshot at the block where its epoch becomes
     * FROZEN: the reward block at {@code (epoch + W) * slotsPerEpoch}. The seed
     * is keyed by that block's hash, not by {@code boundary(epoch)}. Two
     * branches can share {@code boundary(epoch)} and still carry different
     * votes in epochs {@code epoch..epoch+W}; using the boundary as the key made
     * the last writer win and let one branch inherit the other branch's
     * finality (the C-B follow-up finding).
     *
     * <p>The value contains the same freeze hash plus the justified epoch set.
     * A stored state is usable only when its freeze hash IS this ancestry's
     * freeze block, so a sibling branch's row can never be read. Every vote that
     * passes validation is embedded at or below the freeze block, so the set is
     * a pure function of that prefix.
     */
    static final int JUSTIFICATION_SEED_PROBES = 16;

    /**
     * P1 (2026-12-08 review): a vote may only be embedded for this many epochs
     * after its target. The validation rule in
     * {@code ServiceBaseCheck.verifyEmbeddedAttestations} enforces the same
     * bound, so the justified set of a frozen epoch is a pure function of the
     * chain at its boundary.
     */
    static final int JUSTIFICATION_INCLUSION_WINDOW_EPOCHS = ATTESTATION_LOOKBACK_EPOCHS;

    /**
     * The ONE inclusion-age predicate shared by block validation
     * ({@code ServiceBaseCheck.verifyEmbeddedAttestations}) and the
     * justification fold ({@link #scanJustificationChain}).
     *
     * <p>A vote for {@code targetEpoch} may only be embedded in a reward block
     * whose chainlength is at or below
     * {@code (targetEpoch + W) * slotsPerEpoch}. Validation must test the
     * EMBEDDING block's chainlength, not the parent's epoch: the parent can be
     * up to one epoch behind the embedding block, so a parent-epoch check
     * accepts votes the fold then drops (finality weight is lost and nodes can
     * disagree). An unknown position is not a valid vote position.
     */
    /**
     * 2026-12-21 review item 9: a vote that commits to the next epoch's RANDAO
     * secret must be embedded BEFORE the boundary it commits to. Otherwise the
     * proposer of the boundary's parent can back-date a vote after other reveals
     * are public and grind the seed.
     */
    public static boolean commitmentEmbeddingAllowed(long embeddingChainlength, long targetEpoch,
            boolean hasCommitment, long slotsPerEpoch) {
        if (!hasCommitment) {
            return true; // the reveal is bound by its own target vote
        }
        if (targetEpoch < 0 || slotsPerEpoch <= 0) {
            return false;
        }
        long boundary;
        try {
            boundary = Math.multiplyExact(Math.addExact(targetEpoch, 1L), slotsPerEpoch);
        } catch (ArithmeticException overflow) {
            return false;
        }
        return embeddingChainlength < 0 || embeddingChainlength < boundary;
    }

    public static boolean voteEmbeddingWithinInclusionWindow(long embeddingChainlength,
            long targetEpoch, long slotsPerEpoch) {
        if (embeddingChainlength < 0 || targetEpoch < 0 || slotsPerEpoch <= 0) {
            return false;
        }
        long latestEpoch;
        try {
            latestEpoch = Math.addExact(targetEpoch,
                    (long) JUSTIFICATION_INCLUSION_WINDOW_EPOCHS);
        } catch (ArithmeticException overflow) {
            return false;
        }
        long latest = safeMultiply(latestEpoch, slotsPerEpoch);
        return latest >= 0 && embeddingChainlength <= latest;
    }

    private static final String JUSTIFICATION_SERVICE = "casper";
    private static final String JUSTIFICATION_STATE_PREFIX = "jstate_";

    /** Stable digest of the complete materialized vote set (copies + positions). */
    static Sha256Hash voteSetDigest(Map<String, AttestationData> included) {
        IncludedVotes iv = materialized(included);
        try {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            java.io.DataOutputStream dos = new java.io.DataOutputStream(out);
            for (VoteCopy copy : iv.orderedCopies()) {
                dos.writeLong(copy.embeddingChainlength);
                dos.writeLong(copy.sequence);
                dos.writeLong(copy.embeddingAnchor == null ? -1L : 1L);
                if (copy.embeddingAnchor != null) {
                    dos.write(copy.embeddingAnchor.getBytes());
                }
                writeAttestationForDigest(dos, copy.att);
            }
            dos.flush();
            return Sha256Hash.of(out.toByteArray());
        } catch (Exception e) {
            return Sha256Hash.ZERO_HASH;
        }
    }

    private static void writeAttestationForDigest(java.io.DataOutputStream dos, AttestationData att)
            throws java.io.IOException {
        if (att == null) {
            dos.writeBoolean(false);
            return;
        }
        dos.writeBoolean(true);
        dos.writeLong(att.getSlot());
        dos.writeLong(att.getEpoch());
        dos.writeLong(att.getSourceEpoch());
        dos.writeLong(att.getTargetEpoch());
        writeHashForDigest(dos, att.getValidatorPubkey() == null ? null : Sha256Hash.of(att.getValidatorPubkey()));
        writeHashForDigest(dos, att.getBeaconBlockHash());
        writeHashForDigest(dos, att.getSourceCheckpoint());
        writeHashForDigest(dos, att.getTargetCheckpoint());
        writeHashForDigest(dos, att.getMessageHash());
        byte[] sig = att.getSignature();
        dos.writeInt(sig == null ? -1 : sig.length);
        if (sig != null) {
            dos.write(sig);
        }
        byte[] c = att.getRandaoCommitment();
        dos.writeInt(c == null ? -1 : c.length);
        if (c != null) dos.write(c);
        byte[] r = att.getRandaoReveal();
        dos.writeInt(r == null ? -1 : r.length);
        if (r != null) dos.write(r);
    }

    private static void writeHashForDigest(java.io.DataOutputStream dos, Sha256Hash h) throws java.io.IOException {
        if (h == null) {
            dos.writeBoolean(false);
        } else {
            dos.writeBoolean(true);
            dos.write(h.getBytes());
        }
    }

    /** One embedded vote copy with its validator, signed identity, target and branch position. */
    static final class VoteCopy {
        final AttestationData att;
        final long embeddingChainlength;
        final long sequence;
        /** Reward-chain block hash at the copy's embedding position. */
        final Sha256Hash embeddingAnchor;
        final String validatorHex;
        final Sha256Hash voteIdentity;
        final long targetEpoch;
        final Sha256Hash targetCheckpoint;

        VoteCopy(AttestationData att, long embeddingChainlength, long sequence) {
            this(att, embeddingChainlength, sequence, null);
        }

        VoteCopy(AttestationData att, long embeddingChainlength, long sequence, Sha256Hash embeddingAnchor) {
            this.att = att;
            this.embeddingChainlength = embeddingChainlength;
            this.sequence = sequence;
            this.embeddingAnchor = embeddingAnchor;
            this.validatorHex = att == null || att.getValidatorPubkey() == null ? null
                    : Utils.HEX.encode(att.getValidatorPubkey());
            this.voteIdentity = att == null ? null : att.getMessageHash();
            this.targetEpoch = att == null ? -1L : att.getTargetEpoch();
            this.targetCheckpoint = att == null ? null : att.getTargetCheckpoint();
        }
    }

    static String voteKey(AttestationData att) {
        return Utils.HEX.encode(att.getValidatorPubkey()) + ":" + att.getTargetEpoch()
                + ":" + (att.getTargetCheckpoint() == null ? "-" : att.getTargetCheckpoint());
    }

    /**
     * Ordered branch-local inclusion view. The legacy map API keeps the first
     * embedded copy per (validator, target epoch, target checkpoint); the full
     * ordered copy list is retained so the fold can apply "first valid copy
     * wins" without letting a later adversarial copy replace counted weight.
     */
    static final class IncludedVotes extends java.util.LinkedHashMap<String, AttestationData> {
        final List<VoteCopy> copies = new ArrayList<>();
        private long sequence;

        IncludedVotes() {
        }

        /** Exact copy: preserves every copy's position, sequence and embedding anchor. */
        IncludedVotes(IncludedVotes other) {
            if (other == null) {
                return;
            }
            for (VoteCopy copy : other.copies) {
                VoteCopy cloned = new VoteCopy(copy.att, copy.embeddingChainlength, copy.sequence,
                        copy.embeddingAnchor);
                copies.add(cloned);
                put(encodeCopyKey(cloned), cloned.att);
            }
            this.sequence = other.sequence;
        }

        IncludedVotes copy() {
            return new IncludedVotes(this);
        }

        void record(AttestationData att, long embeddingChainlength) {
            record(att, embeddingChainlength, null);
        }

        void record(AttestationData att, long embeddingChainlength, Sha256Hash embeddingAnchor) {
            if (att == null || att.getValidatorPubkey() == null) {
                return;
            }
            VoteCopy copy = new VoteCopy(att, embeddingChainlength, sequence++, embeddingAnchor);
            copies.add(copy);
            put(encodeCopyKey(copy), att);
        }

        /** Replace both views with the fold's exact selected copies (positions preserved). */
        void materialize(Map<Long, Map<String, VoteCopy>> chosenCopies) {
            clear();
            copies.clear();
            if (chosenCopies == null) {
                return;
            }
            for (Map<String, VoteCopy> chosen : chosenCopies.values()) {
                if (chosen == null) {
                    continue;
                }
                for (VoteCopy copy : chosen.values()) {
                    if (copy != null && copy.att != null) {
                        copies.add(copy);
                        put(encodeCopyKey(copy), copy.att);
                    }
                }
            }
        }

        List<VoteCopy> orderedCopies() {
            List<VoteCopy> ordered = new ArrayList<>(copies);
            // Branch order is embedding chainlength first. Within one beacon,
            // apply lower target epochs before higher ones so a source
            // justification achieved by the same beacon's votes is visible to
            // its dependent target votes; same-epoch copies keep list order.
            ordered.sort(java.util.Comparator
                    .comparingLong((VoteCopy c) -> c.embeddingChainlength)
                    .thenComparingLong(c -> c.att == null ? Long.MIN_VALUE : c.att.getTargetEpoch())
                    .thenComparingLong(c -> c.sequence));
            return ordered;
        }
    }

    private static String encodeCopyKey(VoteCopy copy) {
        return voteKey(copy.att) + "@" + copy.embeddingChainlength + "@" + copy.sequence + "@"
                + (copy.embeddingAnchor == null ? "-" : copy.embeddingAnchor);
    }

    /**
     * The only accepted vote representation is the materialized
     * {@link IncludedVotes} container. There is deliberately no map conversion
     * fallback: converting a plain map loses copy positions/anchors and could
     * resurrect a vote that was invalid at its embedding position.
     */
    static IncludedVotes materialized(Map<String, AttestationData> included) {
        if (included == null) {
            return new IncludedVotes();
        }
        if (included instanceof IncludedVotes iv) {
            return iv;
        }
        throw new IllegalArgumentException(
                "votes must be a materialized CasperService.IncludedVotes container");
    }

    static List<VoteCopy> orderedCopies(Map<String, AttestationData> included) {
        return materialized(included).orderedCopies();
    }

    static final class VoteFoldResult {
        final Set<Long> justified;
        final Map<Long, Map<String, AttestationData>> chosenByEpoch;
        final Map<Long, Sha256Hash> boundaries;
        final List<VoteCopy> evidence;
        /** Selected copies materialized from the fold, never the caller's input container. */
        final IncludedVotes selected;

        VoteFoldResult(Set<Long> justified, Map<Long, Map<String, AttestationData>> chosenByEpoch,
                Map<Long, Sha256Hash> boundaries) {
            this(justified, chosenByEpoch, boundaries, List.of(), new IncludedVotes());
        }

        VoteFoldResult(Set<Long> justified, Map<Long, Map<String, AttestationData>> chosenByEpoch,
                Map<Long, Sha256Hash> boundaries, List<VoteCopy> evidence) {
            this(justified, chosenByEpoch, boundaries, evidence, new IncludedVotes());
        }

        VoteFoldResult(Set<Long> justified, Map<Long, Map<String, AttestationData>> chosenByEpoch,
                Map<Long, Sha256Hash> boundaries, List<VoteCopy> evidence, IncludedVotes selected) {
            Set<Long> j = new HashSet<>(justified == null ? Set.of(0L) : justified);
            j.add(0L);
            this.justified = java.util.Collections.unmodifiableSet(j);
            this.chosenByEpoch = chosenByEpoch == null
                    ? java.util.Collections.emptyMap() : chosenByEpoch;
            this.boundaries = boundaries == null ? new HashMap<>() : boundaries;
            this.evidence = evidence == null ? List.of()
                    : java.util.Collections.unmodifiableList(new ArrayList<>(evidence));
            this.selected = selected == null ? new IncludedVotes() : selected.copy();
        }

        static VoteFoldResult genesisOnly() {
            return new VoteFoldResult(new HashSet<>(Set.of(0L)), new HashMap<>(), new HashMap<>());
        }

        Map<String, AttestationData> chosen(long epoch) {
            return chosenByEpoch.getOrDefault(epoch, java.util.Collections.emptyMap());
        }

        List<VoteCopy> evidence() {
            return evidence;
        }

        IncludedVotes selected() {
            return selected.copy();
        }
    }

    /**
     * Sequential branch-local transition rule for embedded votes.
     *
     * <p>Copies are applied in branch order (embedding chainlength, then
     * in-block sequence). For each (validator, target epoch), the FIRST copy
     * whose source is already justified and whose source/target checkpoints are
     * the canonical epoch boundaries on this branch counts; later copies never
     * replace it. Adding a later adversarial copy can therefore never remove
     * counted weight, and a copy that was invalid at its branch position cannot
     * be resurrected by later state. Every copy stays available as evidence for
     * equivocation/slashing.
     */
    static VoteFoldResult foldVotes(IncludedVotes included, Set<Long> seedJustified,
            Sha256Hash branchTip, long branchChainlength, long slotsPerEpoch,
            BlockStoreInterface store, Map<Long, Set<String>> extraExcluded,
            Map<Long, Sha256Hash> sharedBoundaries) {
        return foldVotes(included, seedJustified, branchTip, branchChainlength, slotsPerEpoch,
                store, extraExcluded, sharedBoundaries, null);
    }

    static VoteFoldResult foldVotes(IncludedVotes included, Set<Long> seedJustified,
            Sha256Hash branchTip, long branchChainlength, long slotsPerEpoch,
            BlockStoreInterface store, Map<Long, Set<String>> extraExcluded,
            Map<Long, Sha256Hash> sharedBoundaries, NetworkParameters params) {
        Set<Long> justified = new HashSet<>(seedJustified == null ? Set.of(0L) : seedJustified);
        justified.add(0L);
        Map<Long, Map<String, AttestationData>> chosenByEpoch = new java.util.LinkedHashMap<>();
        Map<Long, Map<String, VoteCopy>> chosenCopies = new java.util.LinkedHashMap<>();
        Map<Long, Set<String>> countedByEpoch = new HashMap<>();
        Map<Long, BigInteger> votedByEpoch = new HashMap<>();
        // C1: ONE immutable active-stake snapshot per target epoch, taken at the
        // epoch's fixed end position (not at each copy's embedding anchor). The
        // previous per-copy denominator let a later copy read a smaller total
        // after an exit/slash inside the epoch while earlier voted weight stayed
        // counted, so a small later vote could satisfy 3v > 2t against a
        // denominator the epoch's real stake never produced.
        Map<Long, StakeWeights> weightsByEpoch = new HashMap<>();
        Set<Long> epochSnapshotUnavailable = new HashSet<>();
        Map<Long, Sha256Hash> boundaries = sharedBoundaries == null
                ? new HashMap<>() : new HashMap<>(sharedBoundaries);
        Map<Long, Set<String>> excludedByEpoch = new HashMap<>();
        // A later conflicting copy is slash evidence, never a retroactive
        // removal of the first valid vote that already counted. The sequential
        // first-valid-copy rule below is the whole counting rule; any explicit
        // caller-supplied exclusion remains supported for targeted callers.
        if (extraExcluded != null) {
            for (Map.Entry<Long, Set<String>> e : extraExcluded.entrySet()) {
                if (e.getValue() != null) {
                    excludedByEpoch.computeIfAbsent(e.getKey(), k -> new HashSet<>()).addAll(e.getValue());
                }
            }
        }
        for (VoteCopy copy : orderedCopies(included)) {
            AttestationData att = copy.att;
            if (att == null || att.getValidatorPubkey() == null) {
                continue;
            }
            long targetEpoch = att.getTargetEpoch();
            if (targetEpoch <= 0 || att.getTargetCheckpoint() == null) {
                continue;
            }
            String voter = Utils.HEX.encode(att.getValidatorPubkey());
            if (countedByEpoch.getOrDefault(targetEpoch, java.util.Collections.emptySet()).contains(voter)) {
                continue;
            }
            if (excludedByEpoch.getOrDefault(targetEpoch, java.util.Collections.emptySet()).contains(voter)) {
                continue;
            }
            long sourceEpoch = att.getSourceEpoch();
            if (sourceEpoch < 0 || sourceEpoch >= targetEpoch) {
                continue;
            }
            // Source justification is evaluated at THIS branch position, not
            // against the final justified set of the whole scan.
            if (!justified.contains(sourceEpoch)) {
                continue;
            }
            Sha256Hash copyAnchor = copy.embeddingAnchor != null ? copy.embeddingAnchor : branchTip;
            long copyChainlength = copy.embeddingChainlength >= 0
                    ? copy.embeddingChainlength : branchChainlength;
            Sha256Hash targetBoundary = boundaryAtCopyPosition(targetEpoch, copyAnchor, copyChainlength,
                    branchTip, branchChainlength, slotsPerEpoch, store, boundaries);
            if (targetBoundary == null || !targetBoundary.equals(att.getTargetCheckpoint())) {
                continue;
            }
            Sha256Hash sourceBoundary = boundaryAtCopyPosition(sourceEpoch, copyAnchor, copyChainlength,
                    branchTip, branchChainlength, slotsPerEpoch, store, boundaries);
            if (sourceBoundary == null || !sourceBoundary.equals(att.getSourceCheckpoint())) {
                continue;
            }
            // H1/F4 (2026-12-25 review): cheap canonical checks run FIRST. A
            // vote for an invented or losing-fork target is simply skipped;
            // only a vote whose source/target are this branch's canonical
            // boundaries may consult the bridge sidecar, so missing target
            // data can defer only for a genuinely canonical boundary.
            if (!bridgeSidecarCountsForFinality(att, store, params)) {
                continue;
            }
            StakeWeights weights = weightsByEpoch.get(targetEpoch);
            if (weights == null) {
                if (epochSnapshotUnavailable.contains(targetEpoch)) {
                    // The fixed epoch-end stake snapshot is not derivable yet:
                    // do not justify this epoch on a partial denominator.
                    continue;
                }
                weights = stakeSnapshotAtEpochEnd(store, targetEpoch, branchTip, branchChainlength,
                        slotsPerEpoch);
                if (weights == null) {
                    epochSnapshotUnavailable.add(targetEpoch);
                    continue;
                }
                weightsByEpoch.put(targetEpoch, weights);
            }
            // Weight lookup uses the SAME fixed snapshot for every copy in
            // the epoch; a key outside it contributes zero weight (it remains
            // selected so witnesses/leak accounting still see the copy).
            countedByEpoch.computeIfAbsent(targetEpoch, k -> new HashSet<>()).add(voter);
            chosenByEpoch.computeIfAbsent(targetEpoch, k -> new java.util.LinkedHashMap<>())
                    .put(voter, att);
            chosenCopies.computeIfAbsent(targetEpoch, k -> new java.util.LinkedHashMap<>())
                    .put(voter, copy);
            BigInteger weight = weights.byPubkey.getOrDefault(voter, BigInteger.ZERO);
            if (weights.total.signum() > 0 && weight.signum() > 0) {
                BigInteger votes = votedByEpoch.getOrDefault(targetEpoch, BigInteger.ZERO).add(weight);
                votedByEpoch.put(targetEpoch, votes);
                if (isSupermajority(votes, weights.total)) {
                    justified.add(targetEpoch);
                }
            }
        }
        List<VoteCopy> evidence = new ArrayList<>(orderedCopies(included));
        // Materialize the selected copies into a NEW container. Mutating the
        // caller's/cached IncludedVotes dropped every unchosen and equivocating
        // copy, so a second fold of the same chain view saw reduced evidence.
        IncludedVotes selected = new IncludedVotes();
        selected.materialize(chosenCopies);
        return new VoteFoldResult(justified, chosenByEpoch, boundaries, evidence, selected);
    }

    /**
     * Epoch boundary as seen from a copy's own embedding position. When the
     * copy carries no anchor (legacy map view) or is at the final tip, use the
     * shared cache; otherwise derive from the branch prefix ending there.
     */
    private static Sha256Hash boundaryAtCopyPosition(long epoch, Sha256Hash copyAnchor,
            long copyChainlength, Sha256Hash branchTip, long branchChainlength,
            long slotsPerEpoch, BlockStoreInterface store, Map<Long, Sha256Hash> cache) {
        if (copyAnchor == null || copyAnchor.equals(branchTip) || copyChainlength < 0) {
            return boundaryCached(epoch, branchTip, branchChainlength, slotsPerEpoch, store, cache);
        }
        return epochBoundaryHash(epoch, copyAnchor, copyChainlength, slotsPerEpoch, store);
    }

    private static final class StakeWeights {
        final Map<String, BigInteger> byPubkey;
        final BigInteger total;

        StakeWeights(Map<String, BigInteger> byPubkey, BigInteger total) {
            this.byPubkey = byPubkey;
            this.total = total;
        }
    }

    /**
     * C1: ONE active-stake snapshot per target epoch for the whole fold. The
     * store clamps the active set to the fixed epoch-end bound on the branch
     * tip's ancestry, so every copy of an epoch's votes is counted against the
     * same denominator. Anchoring at each copy's embedding position let a
     * later copy read a smaller total after an exit/slash inside the epoch
     * while earlier voted weight stayed in the tally.
     */
    private static StakeWeights stakeSnapshotAtEpochEnd(BlockStoreInterface store, long targetEpoch,
            Sha256Hash branchTip, long branchChainlength, long slotsPerEpoch) {
        if (store == null || branchTip == null || targetEpoch <= 0 || slotsPerEpoch <= 0) {
            return null;
        }
        // C1 (follow-up): the snapshot belongs to the FIXED end position of the
        // target epoch, (targetEpoch + 1) * slotsPerEpoch - 1. The store clamps
        // the active set to min(branchTipChainlength, epochEnd), so while the
        // fold tip is still inside the target epoch that read is the current
        // tip, not the epoch-end set. Treat the snapshot as unavailable until
        // the branch has reached the fixed position; a vote can then never
        // justify an in-progress epoch against a moving denominator.
        long epochEnd;
        try {
            epochEnd = Math.addExact(
                    Math.multiplyExact(Math.addExact(targetEpoch, 1L), slotsPerEpoch), -1L);
        } catch (ArithmeticException overflow) {
            return null;
        }
        if (branchChainlength < epochEnd) {
            return null;
        }
        return loadStakeWeights(store, targetEpoch, branchTip, slotsPerEpoch);
    }

    private static StakeWeights loadStakeWeights(BlockStoreInterface store, long epoch,
            Sha256Hash anchor, long slotsPerEpoch) {
        List<StakeRecord> active;
        try {
            active = SlotService.seatValidatorsForEpoch(epoch, anchor, store, slotsPerEpoch);
        } catch (Exception e) {
            throw new TransientCheckException("justification stake read failed at epoch " + epoch, e);
        }
        Map<String, BigInteger> stakeByPubkey = new HashMap<>();
        BigInteger total = BigInteger.ZERO;
        if (active != null) {
            for (StakeRecord v : active) {
                if (v == null || v.getPubkey() == null) {
                    continue;
                }
                BigInteger weight = StakeService.effectiveBalance(v);
                stakeByPubkey.put(Utils.HEX.encode(v.getPubkey()), weight);
                total = total.add(weight);
            }
        }
        return new StakeWeights(stakeByPubkey, total);
    }

    /**
     * First copy, in branch embedding order, that is valid for the requested
     * target/source under the branch state at the point it is applied. At most
     * one copy per validator counts.
     */
    static Map<String, AttestationData> firstValidVotes(Map<String, AttestationData> included,
            long targetEpoch, Sha256Hash target, Set<String> excluded,
            Set<Long> justified, Sha256Hash ancestryTip, long ancestryChainlength,
            long slotsPerEpoch, BlockStoreInterface store, Map<Long, Sha256Hash> boundaries) {
        IncludedVotes ordered = materialized(included);
        Map<Long, Set<String>> extra = new HashMap<>();
        if (excluded != null && !excluded.isEmpty()) {
            extra.put(targetEpoch, excluded);
        }
        VoteFoldResult fold = foldVotes(ordered, justified, ancestryTip, ancestryChainlength,
                slotsPerEpoch, store, extra,
                boundaries == null ? new HashMap<>() : boundaries);
        Map<String, AttestationData> out = new java.util.LinkedHashMap<>();
        for (Map.Entry<String, AttestationData> e : fold.chosen(targetEpoch).entrySet()) {
            if (target != null && !target.equals(e.getValue().getTargetCheckpoint())) {
                continue;
            }
            out.put(e.getKey(), e.getValue());
        }
        return out;
    }

    private static final class JustificationSeed {
        final long epoch;
        final Set<Long> justified;

        JustificationSeed(long epoch, Set<Long> justified) {
            this.epoch = epoch;
            this.justified = justified;
        }

        static final JustificationSeed EMPTY = new JustificationSeed(-1L, Set.of(0L));
    }

    /** One chain read used to carry justification forward. */
    private static final class JustificationScan {
        final Map<Long, Sha256Hash> boundaries = new HashMap<>();
        final IncludedVotes votes = new IncludedVotes();
    }

    /**
     * The chain tip whose embedded votes may be counted for a finality decision
     * on an older checkpoint. Reading the confirmed tip is a chain fact; a read
     * failure defers rather than silently using the older target tip.
     */
    private static Sha256Hash currentInclusionTip(BlockStoreInterface store, Sha256Hash fallback) {
        try {
            TXReward tip = store.getMaxConfirmedReward();
            return tip != null ? tip.getBlockHash() : fallback;
        } catch (Exception e) {
            throw new TransientCheckException("confirmed inclusion tip is not readable", e);
        }
    }

    static Set<Long> chainJustificationState(Sha256Hash tipHash, long tipChainlength,
            Sha256Hash inclusionTipHash, Map<String, AttestationData> included,
            long slotsPerEpoch, BlockStoreInterface store) {
        return chainJustificationFold(tipHash, tipChainlength, inclusionTipHash, included,
                slotsPerEpoch, store).justified;
    }

    static VoteFoldResult chainJustificationFold(Sha256Hash tipHash, long tipChainlength,
            Sha256Hash inclusionTipHash, Map<String, AttestationData> included,
            long slotsPerEpoch, BlockStoreInterface store) {
        return chainJustificationFold(tipHash, tipChainlength, inclusionTipHash, included,
                slotsPerEpoch, store, null, true, 0L, null);
    }

    private static VoteFoldResult chainJustificationFold(Sha256Hash tipHash, long tipChainlength,
            Sha256Hash inclusionTipHash, Map<String, AttestationData> included,
            long slotsPerEpoch, BlockStoreInterface store,
            Map<Long, Set<String>> extraExcluded, boolean persistSeeds, long requiredChosenEpoch,
            NetworkParameters params) {
        Set<Long> genesis = new HashSet<>();
        genesis.add(0L);
        if (tipHash == null || store == null || slotsPerEpoch <= 0 || tipChainlength <= 0) {
            return VoteFoldResult.genesisOnly();
        }
        long lastEpoch = (tipChainlength - 1) / slotsPerEpoch;
        if (lastEpoch < 1) {
            return VoteFoldResult.genesisOnly();
        }
        long frozenEpoch = lastEpoch - JUSTIFICATION_INCLUSION_WINDOW_EPOCHS;
        Map<Long, Sha256Hash> boundaries = new HashMap<>();
        JustificationSeed seed = readJustificationSeed(tipHash, tipChainlength, lastEpoch,
                frozenEpoch, slotsPerEpoch, store, boundaries);
        if (requiredChosenEpoch > 0 && seed.epoch >= requiredChosenEpoch) {
            // A frozen seed above the requested epoch would skip the votes for
            // that epoch entirely. Re-fold from genesis for this view so the
            // consumer still receives the sequential chosen copies it needs.
            seed = JustificationSeed.EMPTY;
        }
        Set<Long> seedJustified = new HashSet<>(seed.justified);
        seedJustified.add(0L);
        long firstEpoch = seed.epoch >= 0 ? seed.epoch + 1 : 1L;

        JustificationScan scan = scanJustificationChain(tipHash, tipChainlength, inclusionTipHash,
                lastEpoch, firstEpoch - 1, slotsPerEpoch, store);
        for (Map.Entry<Long, Sha256Hash> entry : scan.boundaries.entrySet()) {
            boundaries.putIfAbsent(entry.getKey(), entry.getValue());
        }
        VoteFoldResult fold = foldVotes(scan.votes, seedJustified, tipHash, tipChainlength,
                slotsPerEpoch, store, extraExcluded, boundaries, params);
        Set<Long> justified = fold.justified;
        if (persistSeeds) {
            for (long epoch = Math.max(1L, firstEpoch); epoch <= Math.min(frozenEpoch, lastEpoch); epoch++) {
                if (seed.justified.contains(epoch)) {
                    continue;
                }
                long freezeEpoch = epoch + JUSTIFICATION_INCLUSION_WINDOW_EPOCHS;
                Sha256Hash freeze = boundaryCached(
                        freezeEpoch, tipHash, tipChainlength, slotsPerEpoch, store, boundaries);
                if (freeze != null && scan.boundaries.containsKey(freezeEpoch)) {
                    persistJustificationState(epoch, freeze, justified, store);
                }
            }
            long pruneFloor = frozenEpoch;
            long finalizedEpoch = highestPersistedFinalizedEpoch(store);
            if (finalizedEpoch >= 0) {
                pruneFloor = Math.min(pruneFloor,
                        Math.max(0L, finalizedEpoch - JUSTIFICATION_INCLUSION_WINDOW_EPOCHS - 1));
            }
            pruneJustificationStatesBelow(pruneFloor, store);
        }
        return new VoteFoldResult(justified, fold.chosenByEpoch, boundaries, fold.evidence(),
                fold.selected());
    }

    /**
     * The newest persisted frozen justification state that is valid for this
     * ancestry, or an epoch {@code -1} seed containing only genesis.
     *
     * <p>A state is keyed by epoch AND the hash of the reward block at
     * {@code (epoch + W) * slotsPerEpoch} on this ancestry (the freeze block).
     * That block is the last position at which a valid vote for the epoch can
     * appear. Sharing {@code boundary(epoch)} is NOT enough: two branches can
     * diverge inside the inclusion window and carry different late votes. Rows
     * without a freeze hash (the older {@code jstate_<epoch>} form) are ignored,
     * and rows written by the earlier boundary-keyed form do not match the
     * required freeze hash, so they are ignored too. Neither can be shown to
     * describe this branch.
     */
    private static JustificationSeed readJustificationSeed(Sha256Hash tipHash, long tipChainlength,
            long lastEpoch, long frozenEpoch, long slotsPerEpoch,
            BlockStoreInterface store, Map<Long, Sha256Hash> boundaries) {
        Set<String> keys;
        try {
            keys = store.getPosStateKeysByServicePrefix(JUSTIFICATION_SERVICE,
                    JUSTIFICATION_STATE_PREFIX);
        } catch (UnsupportedOperationException notSupported) {
            return JustificationSeed.EMPTY;
        } catch (Exception e) {
            throw new TransientCheckException("justification state ledger is not readable", e);
        }
        if (keys == null || keys.isEmpty() || frozenEpoch < 1) {
            return JustificationSeed.EMPTY;
        }
        // FIN-N3 (2026-12-11 review): read KEYS only, sort newest-first and
        // fetch at most JUSTIFICATION_SEED_PROBES values. Reading every
        // jstate_ value on each cache miss made finality slow down quadratically
        // with chain age.
        List<JustificationRow> candidates = new ArrayList<>();
        for (String key : keys) {
            if (key == null || !key.startsWith(JUSTIFICATION_STATE_PREFIX)) {
                continue;
            }
            String suffix = key.substring(JUSTIFICATION_STATE_PREFIX.length());
            int sep = suffix.indexOf('_');
            if (sep <= 0) {
                // Legacy row without a freeze hash. It cannot be validated for
                // this branch; deriving from chain data is always correct.
                continue;
            }
            long epoch;
            Sha256Hash freeze;
            try {
                epoch = Long.parseLong(suffix.substring(0, sep));
                freeze = Sha256Hash.wrap(Utils.HEX.decode(suffix.substring(sep + 1)));
            } catch (Exception ignore) {
                continue; // malformed key
            }
            if (epoch <= 0 || epoch > frozenEpoch) {
                continue;
            }
            candidates.add(new JustificationRow(epoch, freeze, key));
        }
        candidates.sort((left, right) -> Long.compare(right.epoch, left.epoch));
        int probes = 0;
        for (JustificationRow row : candidates) {
            if (probes++ >= JUSTIFICATION_SEED_PROBES) {
                break;
            }
            byte[] raw;
            try {
                raw = store.getPosState(JUSTIFICATION_SERVICE, row.key);
            } catch (UnsupportedOperationException notSupported) {
                return JustificationSeed.EMPTY;
            } catch (Exception e) {
                throw new TransientCheckException("justification state row is not readable", e);
            }
            if (raw == null) {
                continue;
            }
            Sha256Hash expected = boundaryCached(
                    row.epoch + JUSTIFICATION_INCLUSION_WINDOW_EPOCHS,
                    tipHash, tipChainlength, slotsPerEpoch, store, boundaries);
            if (expected == null || !expected.equals(row.freeze)) {
                continue;
            }
            StoredJustification stored = parseJustificationState(raw);
            if (stored == null || stored.freeze == null || !expected.equals(stored.freeze)) {
                continue;
            }
            Set<Long> justified = new HashSet<>();
            justified.add(0L);
            for (Long e : stored.justified) {
                if (e != null && e >= 0 && e <= row.epoch) {
                    justified.add(e);
                }
            }
            return new JustificationSeed(row.epoch, justified);
        }
        return JustificationSeed.EMPTY;
    }

    private static final class JustificationRow {
        final long epoch;
        final Sha256Hash freeze;
        final String key;

        JustificationRow(long epoch, Sha256Hash freeze, String key) {
            this.epoch = epoch;
            this.freeze = freeze;
            this.key = key;
        }
    }

    private static final class StoredJustification {
        final Sha256Hash freeze;
        final Set<Long> justified;

        StoredJustification(Sha256Hash freeze, Set<Long> justified) {
            this.freeze = freeze;
            this.justified = justified;
        }
    }

    private static StoredJustification parseJustificationState(byte[] raw) {
        if (raw == null) {
            return null;
        }
        try {
            String text = new String(raw, StandardCharsets.UTF_8);
            int comma = text.indexOf(',');
            String freezeText = comma >= 0 ? text.substring(0, comma) : text;
            String csv = comma >= 0 ? text.substring(comma + 1) : "";
            Sha256Hash freeze = freezeText.isEmpty() ? null
                    : Sha256Hash.wrap(Utils.HEX.decode(freezeText));
            Set<Long> justified = new HashSet<>();
            if (!csv.isEmpty()) {
                for (String token : csv.split(",")) {
                    try {
                        justified.add(Long.parseLong(token.trim()));
                    } catch (NumberFormatException ignore) {
                        // skip malformed token
                    }
                }
            }
            return new StoredJustification(freeze, justified);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * R4 (2026-12-05 review): a validation/check path runs inside a chain-write
     * batch. Writing a justification seed there adds a row lock to a read path
     * and lengthens the window in which the batch holds the monitor. The epoch
     * finality path (outside a batch) owns those writes.
     */
    private static boolean storeInBatchWrite(BlockStoreInterface store) {
        try {
            return store.isDatabaseBatchWrite();
        } catch (Exception e) {
            // Unknown batch state: skip the optional seed write rather than add
            // a lock to a check path.
            return true;
        }
    }

    private static void persistJustificationState(long epoch, Sha256Hash freeze,
            Set<Long> justified, BlockStoreInterface store) {
        if (epoch <= 0 || freeze == null) {
            return;
        }
        java.util.TreeSet<Long> sorted = new java.util.TreeSet<>(justified);
        StringBuilder csv = new StringBuilder();
        for (Long e : sorted) {
            if (e == null || e > epoch) {
                continue;
            }
            if (csv.length() > 0) {
                csv.append(',');
            }
            csv.append(e);
        }
        String value = freeze.toString() + "," + csv;
        try {
            store.savePosState(JUSTIFICATION_SERVICE,
                    JUSTIFICATION_STATE_PREFIX + epoch + "_" + freeze,
                    value.getBytes(StandardCharsets.UTF_8));
        } catch (UnsupportedOperationException notSupported) {
            // test / read-only store
        } catch (Exception e) {
            // Persisting the seed is an optimization; the walk still derives the
            // same state. Never turn a write failure into a consensus verdict.
            log.debug("Could not persist justification state at epoch {}: {}", epoch, e.getMessage());
        }
    }

    /**
     * FIN-N3: drop {@code jstate_} rows older than the current frozen floor.
     * Bounded and idempotent; a read/delete failure only leaves extra rows
     * (never changes a verdict).
     */
    /** Highest persisted finalized checkpoint epoch, or -1 when unreadable/none. */
    private static long highestPersistedFinalizedEpoch(BlockStoreInterface store) {
        if (store == null) {
            return -1L;
        }
        long highest = -1L;
        try {
            for (String key : store.getPosStateKeysByServicePrefix("casper", "ckpt_")) {
                if (key == null || !key.startsWith("ckpt_")) {
                    continue;
                }
                long epoch;
                try {
                    epoch = Long.parseLong(key.substring("ckpt_".length()));
                } catch (NumberFormatException ignore) {
                    continue;
                }
                byte[] raw = store.getPosState("casper", key);
                if (raw == null) {
                    continue;
                }
                String[] parts = new String(raw, StandardCharsets.UTF_8).split(",");
                if (parts.length >= 3 && Boolean.parseBoolean(parts[2].trim())) {
                    highest = Math.max(highest, epoch);
                }
            }
        } catch (Exception e) {
            return -1L;
        }
        return highest;
    }

    private static void pruneJustificationStatesBelow(long floorEpoch, BlockStoreInterface store) {
        if (floorEpoch <= 0 || store == null) {
            return;
        }
        try {
            Set<String> keys = store.getPosStateKeysByServicePrefix(JUSTIFICATION_SERVICE,
                    JUSTIFICATION_STATE_PREFIX);
            if (keys == null || keys.isEmpty()) {
                return;
            }
            for (String key : keys) {
                if (key == null || !key.startsWith(JUSTIFICATION_STATE_PREFIX)) {
                    continue;
                }
                String suffix = key.substring(JUSTIFICATION_STATE_PREFIX.length());
                int sep = suffix.indexOf('_');
                if (sep <= 0) {
                    continue; // legacy/malformed: left for the reader to ignore
                }
                try {
                    long epoch = Long.parseLong(suffix.substring(0, sep));
                    if (epoch < floorEpoch) {
                        store.deletePosState(JUSTIFICATION_SERVICE, key);
                    }
                } catch (NumberFormatException ignore) {
                    // malformed key: leave it
                }
            }
        } catch (UnsupportedOperationException notSupported) {
            // test / read-only store
        } catch (Exception e) {
            log.debug("Could not prune justification state below epoch {}: {}", floorEpoch, e.getMessage());
        }
    }

    /**
     * One walk from the inclusion tip down to the seed boundary collecting the
     * votes that may still count. A vote is ignored when it was embedded more
     * than {@link #JUSTIFICATION_INCLUSION_WINDOW_EPOCHS} after its target:
     * validation rejects such a vote, and ignoring it here makes a historical
     * bad inclusion harmless instead of forcing every node into a full,
     * permanently incomplete walk.
     *
     * <p>The walk ALWAYS starts at the descendant of the target and the
     * inclusion tip. The inclusion tip is normally the confirmed reward tip,
     * which is a strict ancestor of the target when the checkpoint beacon (the
     * target) is not confirmed yet. Starting at that ancestor used to record it
     * as {@code boundary(e)} for every epoch above its chainlength and to skip
     * every vote embedded between it and the target, so the justified set
     * depended on how far behind this node's confirmed tip was. Both anchors are
     * on the same reward ancestry; a different branch is deferred, never folded.
     */
    private static JustificationScan scanJustificationChain(Sha256Hash tipHash, long tipChainlength,
            Sha256Hash inclusionTipHash, long lastEpoch, long startEpoch,
            long slotsPerEpoch, BlockStoreInterface store) {
        JustificationScan scan = new JustificationScan();
        Sha256Hash cursor = justificationWalkStart(tipHash, tipChainlength, inclusionTipHash, store);
        long stopChainlength = startEpoch > 0 ? startEpoch * slotsPerEpoch : 0L;
        long nextEpoch = lastEpoch;
        Set<Sha256Hash> visited = new HashSet<>();
        boolean sawTarget = tipHash == null || tipHash.equals(cursor);
        while (cursor != null) {
            if (!visited.add(cursor)) {
                throw new TransientCheckException(
                        "justification walk cycle at " + cursor);
            }
            Block b;
            try {
                b = store.get(cursor);
            } catch (Exception e) {
                throw new TransientCheckException("justification walk read failed at " + cursor, e);
            }
            BranchFacts.BeaconFact fact = b == null ? BranchFacts.read(cursor, store) : null;
            if (b == null && fact == null) {
                throw new TransientCheckException("justification walk is missing block " + cursor);
            }
            if (cursor.equals(tipHash)) {
                sawTarget = true;
            }
            long cl;
            List<AttestationData> embedded;
            Sha256Hash prevReward;
            if (fact != null) {
                cl = fact.chainlength();
                embedded = fact.embeddedVotes();
                prevReward = fact.prevReward();
            } else {
                if (b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    for (long epoch = nextEpoch; epoch >= 1; epoch--) {
                        scan.boundaries.putIfAbsent(epoch, cursor);
                    }
                    break;
                }
                net.bigtai.core.RewardInfo ri;
                try {
                    ri = new net.bigtai.core.RewardInfo()
                            .parseChecked(b.getTransactions().get(0).getData());
                } catch (Exception e) {
                    throw new TransientCheckException(
                            "justification reward header is unreadable at " + cursor, e);
                }
                if (ri == null) {
                    throw new TransientCheckException(
                            "justification reward header is missing at " + cursor);
                }
                cl = ri.getChainlength();
                embedded = embeddedAttestationsOf(b);
                prevReward = ri.getPrevRewardHash();
            }
            for (AttestationData att : embedded) {
                if (att == null) {
                    continue;
                }
                long targetEpoch = att.getTargetEpoch();
                if (targetEpoch < 0 || targetEpoch > lastEpoch || targetEpoch <= startEpoch) {
                    continue;
                }
                // Use the SAME predicate as block validation. An unknown
                // embedding position is not a valid vote position, so the vote
                // is ignored rather than counted at a guessed height.
                if (!voteEmbeddingWithinInclusionWindow(cl, targetEpoch, slotsPerEpoch)) {
                    continue;
                }
                scan.votes.record(att, cl, cursor);
            }
            if (cl >= 0) {
                while (nextEpoch >= 1 && nextEpoch * slotsPerEpoch >= cl) {
                    // Use the chain KEY we walked to (the child's prev-reward
                    // pointer), matching epochBoundaryHash. A test/relay store
                    // may key a block differently from getHash(); consensus uses
                    // the reward-chain hash, never the local row identity.
                    scan.boundaries.putIfAbsent(nextEpoch, cursor);
                    nextEpoch--;
                }
                if (cl <= stopChainlength) {
                    // Below the seed boundary: no vote for an epoch after the
                    // seed can still be embedded here.
                    break;
                }
            }
            cursor = prevReward;
        }
        if (!sawTarget) {
            // The start was validated as on the target's ancestry (at or
            // below/above it), so failing to reach the target means the reward
            // links are broken. Defer instead of returning boundaries derived
            // from a prefix that never included the target.
            throw new TransientCheckException(
                    "justification walk did not reach target " + tipHash);
        }
        return scan;
    }

    /**
     * The block the justification fold must start from: the descendant of
     * {@code {tipHash, inclusionTipHash}} on the target's reward ancestry.
     *
     * <p>If the inclusion tip is at/below the target it contributes nothing the
     * target does not already cover (and starting there loses votes embedded
     * above it). If it is above the target it is the intended upper bound for
     * countable votes. The two must be on one ancestry; anything else is a
     * missing or competing chain view and is deferred.
     */
    private static Sha256Hash justificationWalkStart(Sha256Hash tipHash, long tipChainlength,
            Sha256Hash inclusionTipHash, BlockStoreInterface store) {
        if (inclusionTipHash == null || inclusionTipHash.equals(tipHash)) {
            return tipHash;
        }
        // Compare reward heights first: it avoids a full ancestry walk on the
        // common path (confirmed tip at or above an older checkpoint beacon).
        long inclusionChainlength;
        try {
            inclusionChainlength = store.getRewardChainLength(inclusionTipHash);
        } catch (Exception e) {
            throw new TransientCheckException(
                    "inclusion tip height is not readable at " + inclusionTipHash, e);
        }
        if (inclusionChainlength >= 0 && tipChainlength >= 0
                && inclusionChainlength != tipChainlength) {
            if (inclusionChainlength < tipChainlength) {
                // Inclusion tip is below the target: it must be an ancestor;
                // the target is the descendant and the only correct start.
                if (isOnRewardAncestry(inclusionTipHash, tipHash, store)) {
                    return tipHash;
                }
            } else {
                // Inclusion tip is above the target on the same ancestry.
                if (isOnRewardAncestry(tipHash, inclusionTipHash, store)) {
                    return inclusionTipHash;
                }
            }
            throw new TransientCheckException(
                    "inclusion tip " + inclusionTipHash + " is not on " + tipHash);
        }
        // Equal or unknown heights: only the same block can be an ancestor, and
        // the equality case was handled above.
        if (isOnRewardAncestry(inclusionTipHash, tipHash, store)) {
            return tipHash;
        }
        if (isOnRewardAncestry(tipHash, inclusionTipHash, store)) {
            return inclusionTipHash;
        }
        throw new TransientCheckException(
                "inclusion tip " + inclusionTipHash + " is not on " + tipHash);
    }

    private static long safeMultiply(long left, long right) {
        try {
            return Math.multiplyExact(left, right);
        } catch (ArithmeticException overflow) {
            return -1L;
        }
    }

    /**
     * Chain-anchored ancestry check that defers on an unreadable store instead
     * of treating a missing block as "different branch".
     */
    private static boolean isOnRewardAncestry(Sha256Hash candidate, Sha256Hash anchor,
            BlockStoreInterface store) {
        if (candidate == null || anchor == null) {
            return false;
        }
        if (candidate.equals(anchor)) {
            return true;
        }
        try {
            return net.bigtai.server.service.base.SettlementReferences.confirmedOnAncestry(
                    candidate, anchor, store);
        } catch (Exception e) {
            throw new TransientCheckException(
                    "justification ancestry check failed for " + candidate, e);
        }
    }

    private static Sha256Hash boundaryCached(long epoch, Sha256Hash tipHash, long tipChainlength,
            long slotsPerEpoch, BlockStoreInterface store, Map<Long, Sha256Hash> cache) {
        if (cache.containsKey(epoch)) {
            return cache.get(epoch);
        }
        Sha256Hash boundary = epochBoundaryHash(epoch, tipHash, tipChainlength, slotsPerEpoch, store);
        cache.put(epoch, boundary);
        return boundary;
    }

    /** The highest epoch justified on {@code tip}'s ancestry, or 0. */
    public long highestJustifiedEpochOnAncestry(Block tip, BlockStoreInterface store) {
        return highestJustifiedEpochOnAncestry(tip, Long.MAX_VALUE, store);
    }

    /** The highest epoch strictly below {@code below} justified on the ancestry. */
    public long highestJustifiedEpochOnAncestry(Block tip, long below, BlockStoreInterface store) {
        if (tip == null || store == null) {
            return 0L;
        }
        long tipChainlength = chainlengthOfBlock(tip, store);
        if (tipChainlength < 0) {
            return 0L;
        }
        Set<Long> justified = justifiedOnAncestry(tip.getHash(), tipChainlength,
                includedAttestationsFrom(tip.getHash(), store, networkParameters.getSlotsPerEpoch()),
                tip.getHash(), networkParameters.getSlotsPerEpoch(), store);
        long best = 0L;
        for (Long epoch : justified) {
            if (epoch != null && epoch < below && epoch > best) {
                best = epoch;
            }
        }
        return best;
    }

    /** The canonical epoch boundary for {@code epoch} on {@code tip}'s ancestry. */
    public Sha256Hash boundaryOnAncestry(Block tip, long epoch, BlockStoreInterface store) {
        if (tip == null || store == null) {
            return null;
        }
        long tipChainlength = chainlengthOfBlock(tip, store);
        if (tipChainlength < 0) {
            return null;
        }
        return epochBoundaryHash(epoch, tip.getHash(), tipChainlength,
                networkParameters.getSlotsPerEpoch(), store);
    }

    /** Chain-visible equivocators: two distinct non-zero targets for one epoch. */
    static Map<Long, Set<String>> chainEquivocators(Map<String, AttestationData> included) {
        Map<Long, Map<String, Set<Sha256Hash>>> seen = new HashMap<>();
        for (VoteCopy copy : orderedCopies(included)) {
            AttestationData att = copy.att;
            if (att == null || att.getValidatorPubkey() == null || att.getTargetCheckpoint() == null
                    || Sha256Hash.ZERO_HASH.equals(att.getTargetCheckpoint())) {
                continue;
            }
            seen.computeIfAbsent(att.getTargetEpoch(), k -> new HashMap<>())
                    .computeIfAbsent(Utils.HEX.encode(att.getValidatorPubkey()), k -> new HashSet<>())
                    .add(att.getTargetCheckpoint());
        }
        Map<Long, Set<String>> out = new HashMap<>();
        for (Map.Entry<Long, Map<String, Set<Sha256Hash>>> epoch : seen.entrySet()) {
            Set<String> excluded = new HashSet<>();
            for (Map.Entry<String, Set<Sha256Hash>> validator : epoch.getValue().entrySet()) {
                if (validator.getValue().size() > 1) {
                    excluded.add(validator.getKey());
                }
            }
            if (!excluded.isEmpty()) {
                out.put(epoch.getKey(), excluded);
            }
        }
        return out;
    }

    /**
     * The chain-read inclusion set rooted at an EXPLICIT tip, for the
     * inactivity leak. Unlike {@link #collectIncludedAttestations} it does not
     * feed the process-wide equivocation registry: the leak's finality must be a
     * pure function of the confirming beacon's ancestry, not of votes this node
     * happened to receive out of band.
     */
    static Map<String, AttestationData> includedAttestationsFrom(Sha256Hash tipHash, BlockStoreInterface store,
            long slotsPerEpoch) {
        return includedAttestationsFrom(tipHash, null, store, slotsPerEpoch);
    }

    /**
     * Same body-free included-vote walk, with an in-hand tip block for the
     * caller that has not persisted the beacon yet. Everything below the tip
     * is read from BranchFacts when its body is absent/pruned; physical pruning
     * therefore never truncates the vote window.
     */
    static IncludedVotes includedAttestationsFrom(Block tipBlock, BlockStoreInterface store,
            long slotsPerEpoch) {
        if (tipBlock == null) {
            return new IncludedVotes();
        }
        return materialized(includedAttestationsFrom(tipBlock.getHash(), tipBlock, store, slotsPerEpoch));
    }

    private static IncludedVotes includedAttestationsFrom(Sha256Hash tipHash, Block tipBlock,
            BlockStoreInterface store, long slotsPerEpoch) {
        IncludedVotes latest = new IncludedVotes();
        if (tipHash == null) {
            return latest;
        }
        try {
            Sha256Hash cursor = tipHash;
            Set<Sha256Hash> visited = new HashSet<>();
            int count = 0;
            long limit = (long) ATTESTATION_LOOKBACK_EPOCHS * Math.max(1, slotsPerEpoch);
            while (cursor != null && visited.add(cursor) && count < limit) {
                count++;
                Block b = store.get(cursor);
                BranchFacts.BeaconFact fact = null;
                if (b == null) {
                    fact = BranchFacts.read(cursor, store);
                }
                if (b == null && fact == null && count == 1 && tipBlock != null
                        && cursor.equals(tipBlock.getHash())) {
                    b = tipBlock;
                }
                if (b == null && fact == null) {
                    // VAL-N16 (2026-12-13 review): a hole in the CONFIRMED
                    // ancestry is missing chain data, not the window's end. Only
                    // a block this node has PRUNED, the walk's own start (the
                    // beacon under validation is not stored yet), or the lookback
                    // limit below ends the walk; an intermediate ancestor this
                    // node has not confirmed defers so a partial vote set never
                    // decides finality.
                    if (store.isBlockPruned(cursor) || count == 1) {
                        break;
                    }
                    throw new TransientCheckException(
                            "anchored-attestation walk is missing confirmed block " + cursor);
                }
                if (fact != null) {
                    for (AttestationData att : fact.embeddedVotes()) {
                        if (att != null) {
                            latest.record(att, fact.chainlength(), cursor);
                        }
                    }
                    cursor = fact.prevReward();
                    continue;
                }
                if (b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    break;
                }
                net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                        .parseChecked(b.getTransactions().get(0).getData());
                long cl = ri.getChainlength();
                for (AttestationData att : embeddedAttestationsOf(b)) {
                    latest.record(att, cl, cursor);
                }
                cursor = ri.getPrevRewardHash();
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException("anchored-attestation walk failed from " + tipHash, e);
        }
        return latest;
    }

    /**
     * Retries leak epochs that were deferred because finality was not yet a
     * chain fact. The LIVE confirm path drains them through
     * {@code PosTransitionService.drainPendingLeaks}, merged into the
     * chainlength-ordered stream; this standalone entry point is retained for
     * tests and any external caller and keeps the same ordering guarantee.
     * Idempotent, so a record whose epoch has since become derivable is applied
     * exactly once.
     *
     * <p>Fourth-review finding 2: drain in ASCENDING epoch order. The leak is a
     * cumulative reduction, so applying a deferred epoch after a newer one would
     * truncate against a different base than a node that applied in epoch order.
     * The live path merges these retries into the chainlength-ordered confirm
     * stream ({@code PosTransitionService}); this standalone entry point keeps
     * the same ordering guarantee for any other caller.
     */
    public void retryPendingInactivityLeaks(BlockStoreInterface store) {
        if (!INACTIVITY_LEAK_ENABLED || store == null) {
            return;
        }
        try {
            Map<String, byte[]> pending = store.getPosStateByServicePrefix(LEAK_SERVICE, "pending_");
            List<Long> epochs = new ArrayList<>();
            for (String key : pending.keySet()) {
                try {
                    epochs.add(Long.parseLong(key.substring("pending_".length())));
                } catch (NumberFormatException ignore) {
                    // skip malformed keys
                }
            }
            java.util.Collections.sort(epochs);
            for (long epoch : epochs) {
                byte[] value = pending.get("pending_" + epoch);
                if (value == null) {
                    continue;
                }
                Sha256Hash hash;
                try {
                    hash = Sha256Hash.wrap(value);
                } catch (Exception ignore) {
                    continue;
                }
                Block boundary = store.get(hash);
                if (boundary != null) {
                    applyInactivityLeak(epoch, boundary, store);
                }
            }
        } catch (TransientCheckException e) {
            // FIN-N7: the canonical boundary is not readable yet. Leave the
            // pending rows in place and let the next drain retry; swallowing it
            // here would hide a deferred application from the caller.
            throw e;
        } catch (Exception e) {
            log.debug("Retrying pending inactivity leaks failed: {}", e.getMessage());
        }
    }

    /**
     * Encodes {@code v2:pre:reduced:applied}. The last field is the reduction
     * actually deducted (which can be below the nominal delta when the row was
     * clamped at zero), so a revert credits exactly what was taken.
     *
     * <p>With a bond swap (H3) the record becomes
     * {@code v4:pre:reduced:applied:mintBlock:mintTx:minted:mintActivated:
     * scriptHex:address:sinkScriptHex:sinkAddress:n:bond...}, where every
     * {@code bond} is {@code blockHex|txHex|index|amount|activatedEpoch}. The
     * full plan is part of the intent, so a retry after a crash can complete
     * the swap and a revert can restore the exact original bond rows without
     * re-deriving them. The sink fields route the leaked value to the
     * deterministic protocol reserve instead of burning it; {@code v3} records
     * remain readable for older fixtures and carry no sink.
     */
    private static byte[] encodeLeakRecord(BigInteger pre, BigInteger reduced, BigInteger applied,
            LeakBondSwap swap) {
        if (swap == null || !swap.valueReal()) {
            return ("v2:" + pre + ":" + reduced + ":" + applied).getBytes(StandardCharsets.UTF_8);
        }
        StringBuilder sb = new StringBuilder("v4:");
        sb.append(pre).append(':').append(reduced).append(':').append(applied).append(':')
                .append(swap.mintBlockHash).append(':').append(swap.mintTxHash).append(':')
                .append(swap.minted).append(':').append(swap.mintActivatedEpoch).append(':')
                .append(swap.mintScriptHex).append(':').append(swap.mintAddress).append(':')
                .append(swap.sinkScriptHex).append(':').append(swap.sinkAddress).append(':')
                .append(swap.burned.size());
        for (net.bigtai.core.StakeBond bond : swap.burned) {
            sb.append(':').append(bond.getBlockHash()).append('|').append(bond.getTxHash())
                    .append('|').append(bond.getOutputIndex()).append('|')
                    .append(bond.getAmount()).append('|').append(bond.getActivatedEpoch());
        }
        return sb.toString().getBytes(StandardCharsets.UTF_8);
    }

    /** H7: a v3/v4 delta record is value-real (the bonds were already replaced). */
    static boolean isValueRealLeakRecord(byte[] raw) {
        return raw != null && raw.length >= 3 && raw[0] == 'v'
                && (raw[1] == '3' || raw[1] == '4') && raw[2] == ':';
    }

    /** Decoded {@code v2:pre:reduced:applied}, or null for a legacy delta record. */
    private static BigInteger[] decodeLeakRecord(byte[] raw) {
        BigInteger[] parsed = parseLeakRecord(raw);
        if (parsed == null) {
            return null;
        }
        return new BigInteger[] { parsed[0], parsed[1], parsed[2] };
    }

    /** The pre/reduced/applied fields of a v2 or v3 leak record. */
    private static BigInteger[] parseLeakRecord(byte[] raw) {
        if (raw == null) {
            return null;
        }
        String text;
        try {
            text = new String(raw, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
        if (!text.startsWith("v2:") && !text.startsWith("v3:") && !text.startsWith("v4:")) {
            return null;
        }
        String[] parts = text.split(":", -1);
        if (parts.length < 4) {
            return null;
        }
        try {
            return new BigInteger[] { new BigInteger(parts[1]), new BigInteger(parts[2]),
                    new BigInteger(parts[3]) };
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Rebuilds the bond swap recorded in a v3 leak record, or null when the
     * record carries no bond swap ({@code v2}, a legacy delta, or a genesis row
     * with no bonded value). The mint payee (script/address) is part of the
     * record so a retry can mint without re-reading the burned outputs.
     */
    private static LeakBondSwap decodeLeakSwap(byte[] raw, byte[] pubkey) {
        if (raw == null) {
            return null;
        }
        String text;
        try {
            text = new String(raw, StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
        boolean v4 = text.startsWith("v4:");
        if (!text.startsWith("v3:") && !v4) {
            return null;
        }
        String[] parts = text.split(":", -1);
        int countIndex = v4 ? 12 : 10;
        int bondIndex = countIndex + 1;
        if (parts.length < bondIndex) {
            return null;
        }
        try {
            BigInteger applied = new BigInteger(parts[3]);
            Sha256Hash mintBlock = Sha256Hash.wrap(Utils.HEX.decode(parts[4]));
            Sha256Hash mintTx = Sha256Hash.wrap(Utils.HEX.decode(parts[5]));
            BigInteger minted = new BigInteger(parts[6]);
            long mintActivated = Long.parseLong(parts[7]);
            byte[] script = Utils.HEX.decode(parts[8]);
            String address = parts[9];
            byte[] sinkScript = v4 ? Utils.HEX.decode(parts[10]) : null;
            String sinkAddress = v4 ? parts[11] : "";
            int count = Integer.parseInt(parts[countIndex]);
            List<net.bigtai.core.StakeBond> burned = new ArrayList<>();
            for (int i = 0; i < count && bondIndex + i < parts.length; i++) {
                String[] fields = parts[bondIndex + i].split("\\|", -1);
                if (fields.length < 5) {
                    return null;
                }
                burned.add(new net.bigtai.core.StakeBond(
                        Sha256Hash.wrap(Utils.HEX.decode(fields[0])),
                        Sha256Hash.wrap(Utils.HEX.decode(fields[1])),
                        Long.parseLong(fields[2]),
                        pubkey,
                        new BigInteger(fields[3]),
                        Long.parseLong(fields[4])));
            }
            // bondedTotal = minted + the reduction that was applied.
            return new LeakBondSwap(burned, minted.add(applied), minted, applied,
                    mintBlock, mintTx, mintActivated, script, address, sinkScript, sinkAddress);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * The planned value-real leg of one leak: which bonded outputs are burned,
     * what replaces them, and the reduction actually applied to the aggregate.
     * For a row with no bonded value ({@code burned} empty) the plan is a pure
     * weight reduction, which is value-safe because there is no output the
     * validator could withdraw.
     */
    private static final class LeakBondSwap {
        final List<net.bigtai.core.StakeBond> burned;
        final BigInteger bondedTotal;
        final BigInteger minted;
        final BigInteger reduction;
        final Sha256Hash mintBlockHash;
        final Sha256Hash mintTxHash;
        final long mintActivatedEpoch;
        final String mintScriptHex;
        final String mintAddress;
        final String sinkScriptHex;
        final String sinkAddress;

        LeakBondSwap(List<net.bigtai.core.StakeBond> burned, BigInteger bondedTotal,
                BigInteger minted, BigInteger reduction, Sha256Hash mintBlockHash,
                Sha256Hash mintTxHash, long mintActivatedEpoch, byte[] mintScript,
                String mintAddress, byte[] sinkScript, String sinkAddress) {
            this.burned = burned;
            this.bondedTotal = bondedTotal;
            this.minted = minted;
            this.reduction = reduction;
            this.mintBlockHash = mintBlockHash;
            this.mintTxHash = mintTxHash;
            this.mintActivatedEpoch = mintActivatedEpoch;
            this.mintScriptHex = mintScript == null ? "" : Utils.HEX.encode(mintScript);
            this.mintAddress = mintAddress == null ? "" : mintAddress;
            this.sinkScriptHex = sinkScript == null ? "" : Utils.HEX.encode(sinkScript);
            this.sinkAddress = sinkAddress == null ? "" : sinkAddress;
        }

        boolean valueReal() {
            return !burned.isEmpty();
        }
    }

    /** Deterministic store-level mint tx hash for one (leak epoch, validator). */
    static Sha256Hash leakMintTxHash(long epoch, byte[] pubkey) {
        return Sha256Hash.of(("leak-mint:" + epoch + ":" + Utils.HEX.encode(pubkey))
                .getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Plans the value-real leg of a leak for one validator. Returns null when
     * the validator must NOT be leaked: a row that names a stake block but whose
     * bonded output cannot be read would otherwise lose weight while keeping its
     * full withdrawable value (the exact H3 bug).
     */
    private LeakBondSwap planLeakBondSwap(long epoch, Block boundaryBeacon, StakeRecord v,
            byte[] pubkey, BigInteger nominalApplied, BlockStoreInterface store) throws Exception {
        List<net.bigtai.core.StakeBond> burned = store.getStakeBonds(pubkey);
        if (burned == null) {
            burned = new ArrayList<>();
        }
        if (burned.isEmpty() && v.getBlockHash() != null) {
            net.bigtai.core.StakeBond legacy = legacyBond(v, store);
            if (legacy == null) {
                log.warn("Inactivity leak: pubkey={} names stake block {} but no bonded output "
                        + "can be read; refusing a weight-only reduction",
                        Utils.HEX.encode(pubkey), v.getBlockHash());
                return null;
            }
            burned = new ArrayList<>(List.of(legacy));
        }
        // H10 (2026-12-03 review): a bond that is ALREADY spent (a slashing
        // confiscation marks it spent with ZERO_HASH; a withdrawal spends it
        // with the real block) has no value left to burn. Re-minting it would
        // recreate value the slash already destroyed. Keep only bonds whose
        // output is still unspent and readable.
        List<net.bigtai.core.StakeBond> burnable = new ArrayList<>(burned.size());
        for (net.bigtai.core.StakeBond bond : burned) {
            net.bigtai.core.UTXO out = store.getTransactionOutput(bond.getBlockHash(),
                    bond.getTxHash(), bond.getOutputIndex());
            // A missing UTXO row is missing data, not evidence of a burn: keep
            // the bond. Only a KNOWN spent output (a slash/withdrawal/prior
            // leak) is skipped.
            if (out == null || !out.isSpent()) {
                burnable.add(bond);
            } else {
                log.debug("Inactivity leak: bond {}:{} of pubkey={} is already spent/burned; "
                                + "not re-minting it",
                        bond.getBlockHash(), bond.getOutputIndex(), Utils.HEX.encode(pubkey));
            }
        }
        return planLeakBondSwapWithBonds(epoch, boundaryBeacon, v, pubkey, nominalApplied,
                burnable, store, networkParameters != null ? networkParameters : store.getParams());
    }

    /**
     * Builds the application-time basis row for one validator from the
     * authoritative stake generation or genesis-seed identity active at the
     * epoch basis bound. Immutable identity is hydrated from the chain when a
     * legacy snapshot or mutated C-tip row omitted or replaced it, and mutable
     * lifecycle flags are cleared.
     */
    private static StakeRecord canonicalBasisStake(BigInteger pre, byte[] pubkey, String pubHex,
            StakeRecord basisRow, long basisBound, AncestryFold.Derived derived,
            BlockStoreInterface store, NetworkParameters params) throws Exception {
        return EpochBasisStakeIdentity.canonical(pre, pubkey, pubHex, basisRow, basisBound,
                derived, store, params);
    }

    /**
     * The STAKE generation active at the epoch basis position: the latest
     * generation whose confirmation entry position is at or below the basis
     * bound. Same-boundary transitions (confirmation position above the basis)
     * are replayed separately, never folded into the basis identity.
     */
    private static AncestryFold.BranchGeneration basisGenerationAt(
            AncestryFold.Derived derived, String pubHex, long basisBound) {
        return EpochBasisStakeIdentity.generationAt(derived, pubHex, basisBound);
    }

    /**
     * Read-only canonical delta replay for one validator at the epoch boundary.
     * Mirrors the arithmetic in {@link #applyInactivityLeak} without mutating
     * any row: same basis, quadratic delta, clamp and bond-swap plan.
     */
    private static CanonicalLeakDelta canonicalLeakDelta(long epoch, Block boundaryBeacon,
            long boundaryChainlength, BigInteger pre, long delayCanonical, long slotsPerEpoch,
            StakeRecord v, byte[] pubkey, List<CanonicalBoundaryTransition> transitions,
            BlockStoreInterface store, NetworkParameters params) throws Exception {
        if (v == null || v.getAmount() == null || pre == null || pre.signum() <= 0) {
            return null;
        }
        BigInteger delta = InactivityLeakMath.delta(pre, delayCanonical,
                Math.max(1L, slotsPerEpoch));
        if (delta.signum() <= 0) {
            return null;
        }
        // Canonical in-order replay of the application-time row: start from
        // the epoch basis `pre`, then apply the same-position STAKE/SLASHING/
        // EXIT transitions that PosTransitionService runs before the leak.
        // Using the C-tip row under-counts earlier consecutive leak epochs;
        // using the bare basis ignores a top-up/slash confirmed by the leak
        // boundary beacon itself (its confirmation position is the boundary, so
        // the epoch-end basis excludes it). The quadratic delta itself is
        // always computed from `pre`.
        StakeRecord application = new StakeRecord(pubkey, pre, v.getWithdrawalCredentials());
        application.setBlockHash(v.getBlockHash());
        application.setTxHash(v.getTxHash());
        application.setActivatedEpoch(v.getActivatedEpoch());
        application.setRandaoCommitment(v.getRandaoCommitment());
        // Like the live in-order apply, the basis row is a plain active
        // membership record. Lifecycle mutations come only from the replayed
        // same-boundary transitions below.
        application.setSlashed(false);
        application.setExiting(false);
        application.setWithdrawableEpoch(-1L);
        if (transitions != null) {
            for (CanonicalBoundaryTransition transition : transitions) {
                if (transition == null) {
                    continue;
                }
                if (transition.kind() == 'S') {
                    StakeRecord stake = transition.stake();
                    if (stake == null || stake.getAmount() == null) {
                        continue;
                    }
                    if (application.isSlashed() || application.isExiting()) {
                        // applyStakeBlockChanged rejects a slashed/exited key
                        // (except a finalized-release re-stake, which would be
                        // a new generation rather than an active basis row).
                        continue;
                    }
                    if (StakeService.isGenesisSeed(application)) {
                        // The first real STAKE replaces a configured seed.
                        application.setAmount(stake.getAmount());
                        application.setBlockHash(transition.blockHash());
                        application.setTxHash(stake.getTxHash());
                        application.setWithdrawalCredentials(stake.getWithdrawalCredentials());
                    } else {
                        application.setAmount(application.getAmount().add(stake.getAmount()));
                    }
                } else if (transition.kind() == 'L') {
                    Boolean applied = StakeService.slashAppliedOnBranch(
                            transition.confirmingBeacon(), transition.blockHash(), store);
                    if (applied == null) {
                        // Every confirmed slashing writes its terminal branch
                        // outcome. Missing outcome state cannot prove an
                        // applied slash; defer instead of fabricating one.
                        throw new TransientCheckException(
                                "leak-boundary-slash-outcome-unavailable:"
                                        + transition.blockHash());
                    }
                    if (Boolean.FALSE.equals(applied)) {
                        continue;
                    }
                    StakeRecord materialized = canonicalSlashMaterializedStake(transition, pubkey,
                            application, store, params);
                    if (materialized != null && materialized.getAmount() != null) {
                        application.setAmount(materialized.getAmount());
                        application.setBlockHash(materialized.getBlockHash());
                        application.setTxHash(materialized.getTxHash());
                        application.setActivatedEpoch(materialized.getActivatedEpoch());
                        application.setWithdrawalCredentials(
                                materialized.getWithdrawalCredentials());
                    }
                    application.setSlashed(true);
                } else if (transition.kind() == 'X') {
                    application.setExiting(true);
                }
            }
        }
        BigInteger current = application.getAmount();
        if (current == null || current.signum() <= 0) {
            return null;
        }
        BigInteger newAmount = current.subtract(delta).max(BigInteger.ZERO);
        BigInteger applied = current.subtract(newAmount);
        if (applied.signum() <= 0) {
            return null;
        }
        List<net.bigtai.core.StakeBond> burnable = canonicalLeakBondsAtBoundary(application, pubkey,
                boundaryBeacon, boundaryChainlength, store, params);
        if (burnable == null) {
            return null; // apply refuses a row whose bond cannot be resolved
        }
        LeakBondSwap swap = planLeakBondSwapWithBonds(epoch, boundaryBeacon, application, pubkey,
                applied, burnable, store, params);
        if (swap == null) {
            return null;
        }
        newAmount = current.subtract(swap.reduction).max(BigInteger.ZERO);
        applied = current.subtract(newAmount);
        if (applied.signum() <= 0) {
            return null;
        }
        byte[] encoded = encodeLeakRecord(pre, newAmount, applied, swap);
        List<CanonicalLeakBond> burned = new ArrayList<>();
        for (net.bigtai.core.StakeBond bond : swap.burned) {
            burned.add(new CanonicalLeakBond(bond.getBlockHash(), bond.getTxHash(),
                    bond.getOutputIndex(), bond.getAmount(), bond.getActivatedEpoch()));
        }
        return new CanonicalLeakDelta(new String(encoded, StandardCharsets.UTF_8), pre, newAmount,
                applied, swap.minted, List.copyOf(burned), swap.mintBlockHash, swap.mintTxHash,
                swap.mintActivatedEpoch);
    }

    /**
     * The stake row a SLASHING transition materializes before a same-boundary
     * leak. Mirrors the recorded slash outcome: the generation active at the
     * confirming beacon's parent position, whose amount is the canonical
     * STAKE-event total of that generation. Falls back to summing the
     * branch-confirmed STAKE bonds at the evidence anchor when the windowed
     * fold cannot reconstruct a pre-floor generation. Returns null when no
     * canonical materialized stake can be derived, leaving the current row.
     */
    private static StakeRecord canonicalSlashMaterializedStake(
            CanonicalBoundaryTransition transition, byte[] pubkey, StakeRecord current,
            BlockStoreInterface store, NetworkParameters params) throws Exception {
        if (transition == null || transition.confirmingBeacon() == null) {
            return null;
        }
        Sha256Hash evidenceAnchor = canonicalRewardPrev(transition.confirmingBeacon(), store);
        if (evidenceAnchor == null) {
            return null;
        }
        long anchorChainlength = canonicalPositionOfHash(evidenceAnchor, store);
        String pubHex = Utils.HEX.encode(pubkey);
        try {
            AncestryFold fold = AncestryFold.walk(evidenceAnchor,
                    anchorChainlength < 0 ? -1L : anchorChainlength, store, params);
            AncestryFold.Derived derived = fold.derive(store);
            StakeRecord found = derived == null ? null : derived.stakes().get(pubHex);
            if (found != null && found.getAmount() != null) {
                StakeRecord out = new StakeRecord(pubkey, found.getAmount(),
                        found.getWithdrawalCredentials());
                out.setBlockHash(found.getBlockHash());
                out.setTxHash(found.getTxHash());
                out.setActivatedEpoch(found.getActivatedEpoch());
                return out;
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (net.bigtai.exception.BlockStoreException e) {
            throw new TransientCheckException(
                    "leak-boundary-slash-generation-unavailable:" + transition.blockHash(), e);
        }
        // Pre-floor generation fallback: sum STAKE-created bonds that existed
        // at the evidence anchor on this ancestry.
        List<net.bigtai.core.StakeBond> bonds = store.getStakeBondsIncludingBurned(pubkey);
        if (bonds == null || bonds.isEmpty()) {
            return null;
        }
        BigInteger sum = BigInteger.ZERO;
        net.bigtai.core.StakeBond first = null;
        for (net.bigtai.core.StakeBond bond : bonds) {
            if (bond == null || bond.getBlockHash() == null || bond.getAmount() == null) {
                continue;
            }
            Block creation = store.get(bond.getBlockHash());
            if (creation != null && creation.getBlockType() != BlockType.BLOCKTYPE_STAKE) {
                continue; // leak replacement bond, not a STAKE generation event
            }
            if (creation == null && BranchFacts.read(bond.getBlockHash(), store) != null) {
                continue; // pruned beacon block that minted a replacement bond
            }
            if (!StakeService.stakeConfirmedOnAncestry(bond.getBlockHash(), evidenceAnchor,
                    anchorChainlength, store)) {
                continue;
            }
            sum = sum.add(bond.getAmount());
            if (first == null) {
                first = bond;
            }
        }
        if (first != null && sum.signum() > 0) {
            StakeRecord out = new StakeRecord(pubkey, sum, current.getWithdrawalCredentials());
            out.setBlockHash(first.getBlockHash());
            out.setTxHash(first.getTxHash());
            out.setActivatedEpoch(current.getActivatedEpoch());
            return out;
        }
        return null;
    }

    private static Sha256Hash canonicalRewardPrev(Sha256Hash beaconHash, BlockStoreInterface store)
            throws Exception {
        if (beaconHash == null) {
            return null;
        }
        Block block = store.get(beaconHash);
        if (block != null && block.getBlockType() == BlockType.BLOCKTYPE_BEACON
                && block.getTransactions() != null && !block.getTransactions().isEmpty()
                && block.getTransactions().get(0).getData() != null) {
            try {
                net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                        .parseChecked(block.getTransactions().get(0).getData());
                if (ri != null && ri.getPrevRewardHash() != null) {
                    return ri.getPrevRewardHash();
                }
            } catch (Exception ignore) {
                // fall through to the durable branch fact
            }
        }
        BranchFacts.BeaconFact fact = BranchFacts.read(beaconHash, store);
        return fact == null ? null : fact.prevReward();
    }

    private static long canonicalPositionOfHash(Sha256Hash hash, BlockStoreInterface store)
            throws Exception {
        if (hash == null) {
            return -1L;
        }
        Block block = store.get(hash);
        if (block != null) {
            long position = chainlengthOfBlock(block, store);
            if (position >= 0) {
                return position;
            }
            if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return 0L;
            }
        }
        BranchFacts.BeaconFact fact = BranchFacts.read(hash, store);
        return fact == null ? -1L : fact.chainlength();
    }

    /**
     * Canonical bond set as it stood at the leak boundary on this branch:
     * live bonds plus bonds burned by THIS boundary, excluding bonds visibly
     * burned (slash/withdrawal/earlier leak) before or at the boundary.
     * Returns null when the apply path would refuse the row because it names a
     * stake block whose bonded output cannot be resolved.
     */
    private static List<net.bigtai.core.StakeBond> canonicalLeakBondsAtBoundary(StakeRecord v,
            byte[] pubkey, Block boundaryBeacon, long boundaryChainlength,
            BlockStoreInterface store, NetworkParameters params) throws Exception {
        List<net.bigtai.core.StakeBond> all = store.getStakeBondsIncludingBurned(pubkey);
        if (all == null || all.isEmpty()) {
            List<net.bigtai.core.StakeBond> live = store.getStakeBonds(pubkey);
            if (live != null && !live.isEmpty()) {
                all = live;
            }
        }
        if (all == null || all.isEmpty()) {
            if (v.getBlockHash() != null) {
                Block bondBlock = store.get(v.getBlockHash());
                if (bondBlock == null) {
                    throw new TransientCheckException("leak-bond-block-missing:"
                            + v.getBlockHash());
                }
                net.bigtai.core.StakeBond legacy = legacyBond(v, store);
                if (legacy == null) {
                    return null; // apply refuses a weight-only reduction
                }
                all = List.of(legacy);
            } else {
                return new ArrayList<>();
            }
        }
        List<net.bigtai.core.StakeBond> burnable = new ArrayList<>();
        Sha256Hash boundaryHash = boundaryBeacon.getHash();
        for (net.bigtai.core.StakeBond bond : all) {
            if (bond == null) {
                continue;
            }
            if (boundaryHash != null && boundaryHash.equals(bond.getBurnedBy())) {
                burnable.add(bond); // burned by the very leak being replayed
                continue;
            }
            if (!bondExistsAtBoundary(bond, boundaryHash, boundaryChainlength, store)) {
                continue;
            }
            if (StakeService.burnVisibleOnAncestry(bond, boundaryHash, boundaryChainlength,
                    store)) {
                continue;
            }
            if (StakeService.bondSpentOnAncestry(bond, boundaryHash, boundaryChainlength, store)) {
                continue;
            }
            burnable.add(bond);
        }
        return burnable;
    }

    /**
     * True when {@code bond} was already issued at or before the leak
     * boundary. A replacement bond minted by THIS boundary (or a later leak
     * epoch) did not exist when this leak applied: including it would inflate
     * {@code bondedTotal} and the recorded burn list when replaying consecutive
     * leak epochs from the C-tip bond table.
     *
     * <p>A pruned creating block is resolved from the branch facts and the
     * branch-keyed confirmation ledger. If the creation kind or confirmation
     * position cannot be established, the check fails closed so the leak delta
     * defers instead of admitting the bond into an earlier epoch.</p>
     */
    private static boolean bondExistsAtBoundary(net.bigtai.core.StakeBond bond,
            Sha256Hash boundaryHash, long boundaryChainlength, BlockStoreInterface store)
            throws Exception {
        if (bond.getBlockHash() == null) {
            throw new TransientCheckException("leak-bond-creation-unavailable:null");
        }
        if (boundaryChainlength < 0) {
            throw new TransientCheckException("leak-boundary-position-unavailable");
        }
        Block creation = store.get(bond.getBlockHash());
        if (creation != null) {
            if (creation.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
                return beaconBondExistsAtBoundary(bond.getBlockHash(), boundaryHash,
                        boundaryChainlength, store);
            }
            if (creation.getBlockType() == BlockType.BLOCKTYPE_STAKE) {
                // Production confirmation writes only the branch-keyed
                // <stakeHash>:<beaconHash> row; the legacy single-key reader sees
                // -1 for every chain-confirmed STAKE and wrongly admitted a bond
                // confirmed after this leak boundary into an earlier epoch's burn
                // list and bonded total. Use the branch-aware confirmation fact.
                return StakeService.stakeConfirmedOnAncestry(bond.getBlockHash(), boundaryHash,
                        boundaryChainlength, store);
            }
            throw new TransientCheckException(
                    "leak-bond-creation-kind-unavailable:" + bond.getBlockHash()
                            + ":" + creation.getBlockType());
        }
        // Creating block pruned: recover the kind and recorded confirmation
        // position from durable branch facts/ledger rows.
        BranchFacts.ActionFact action = BranchFacts.readAction(bond.getBlockHash(), store);
        if (action != null) {
            if (action.kind() != 'S') {
                throw new TransientCheckException(
                        "leak-bond-creation-kind-unavailable:" + bond.getBlockHash());
            }
            return StakeService.stakeConfirmedOnAncestry(bond.getBlockHash(), boundaryHash,
                    boundaryChainlength, store);
        }
        BranchFacts.BeaconFact beaconFact = BranchFacts.read(bond.getBlockHash(), store);
        if (beaconFact != null) {
            return beaconBondExistsAtBoundary(bond.getBlockHash(), boundaryHash,
                    boundaryChainlength, store);
        }
        // A replacement bond minted by a pruned beacon records a
        // self-confirmation row keyed <beaconHash>:<beaconHash>. A STAKE block
        // is confirmed by a different beacon, so the row distinguishes them
        // even when no beacon fact is retained.
        if (StakeService.selfStakeConfirmationPosition(bond.getBlockHash(), store) >= 0) {
            return beaconBondExistsAtBoundary(bond.getBlockHash(), boundaryHash,
                    boundaryChainlength, store);
        }
        if (StakeService.hasStakeConfirmationRecord(bond.getBlockHash(), store)) {
            return StakeService.stakeConfirmedOnAncestry(bond.getBlockHash(), boundaryHash,
                    boundaryChainlength, store);
        }
        throw new TransientCheckException(
                "leak-bond-creation-unavailable:" + bond.getBlockHash());
    }

    /**
     * True when a bond minted by {@code creationBeacon} existed before the
     * leak boundary. The minting beacon must sit strictly below the boundary
     * (a replacement minted by the boundary itself did not exist when that
     * leak applied) and on the boundary's reward ancestry.
     */
    private static boolean beaconBondExistsAtBoundary(Sha256Hash creationBeacon,
            Sha256Hash boundaryHash, long boundaryChainlength, BlockStoreInterface store)
            throws Exception {
        if (creationBeacon == null || boundaryHash == null) {
            throw new TransientCheckException(
                    "leak-bond-creation-ancestry-unavailable:null");
        }
        long position;
        Block creation = store.get(creationBeacon);
        if (creation != null) {
            position = chainlengthOfBlock(creation, store);
        } else {
            BranchFacts.BeaconFact fact = BranchFacts.read(creationBeacon, store);
            position = fact != null ? fact.chainlength()
                    : StakeService.selfStakeConfirmationPosition(creationBeacon, store);
        }
        if (position < 0) {
            throw new TransientCheckException(
                    "leak-bond-creation-position-unavailable:" + creationBeacon);
        }
        if (position >= boundaryChainlength) {
            return false;
        }
        return beaconOnBoundaryAncestry(creationBeacon, boundaryHash, store);
    }

    /** True when {@code candidate} is an ancestor beacon of {@code boundaryHash}. */
    private static boolean beaconOnBoundaryAncestry(Sha256Hash candidate, Sha256Hash boundaryHash,
            BlockStoreInterface store) throws Exception {
        if (candidate == null || boundaryHash == null) {
            throw new TransientCheckException(
                    "leak-bond-creation-ancestry-unavailable:null");
        }
        if (candidate.equals(boundaryHash)) {
            return true;
        }
        Sha256Hash cursor = boundaryHash;
        Set<Sha256Hash> visited = new HashSet<>();
        while (cursor != null) {
            if (!visited.add(cursor)) {
                throw new TransientCheckException(
                        "leak-bond-creation-ancestry-cycle:" + boundaryHash);
            }
            if (cursor.equals(candidate)) {
                return true;
            }
            net.bigtai.server.service.base.SettlementReferences.RewardStep step =
                    net.bigtai.server.service.base.SettlementReferences.rewardStep(cursor, store);
            if (step == null) {
                throw new TransientCheckException(
                        "leak-bond-creation-ancestry-step-missing:" + cursor);
            }
            if (step.terminal()) {
                throw new TransientCheckException(
                        "leak-bond-creation-ancestry-terminal:" + cursor);
            }
            cursor = step.prevRewardHash();
            if (visited.size() > 200_000) {
                throw new TransientCheckException(
                        "leak-bond-creation-ancestry-exhausted:" + boundaryHash);
            }
        }
        return false;
    }

    private static LeakBondSwap planLeakBondSwapWithBonds(long epoch, Block boundaryBeacon,
            StakeRecord v, byte[] pubkey, BigInteger nominalApplied,
            List<net.bigtai.core.StakeBond> burned, BlockStoreInterface store,
            NetworkParameters params) throws Exception {
        if (burned == null) {
            burned = new ArrayList<>();
        }
        if (burned.isEmpty()) {
            // No bonded value at all (genesis/config seed): nothing is
            // withdrawable, so reducing the weight creates no value gap.
            return new LeakBondSwap(new ArrayList<>(), BigInteger.ZERO, BigInteger.ZERO,
                    nominalApplied, null, null, -1L, null, null, null, null);
        }
        BigInteger bondedTotal = BigInteger.ZERO;
        for (net.bigtai.core.StakeBond bond : burned) {
            bondedTotal = bondedTotal.add(bond.getAmount() == null ? BigInteger.ZERO : bond.getAmount());
        }
        // Never take more than the bonds hold: the non-bonded part of the
        // aggregate (a genesis base) is not withdrawable value.
        BigInteger reduction = nominalApplied.min(bondedTotal);
        if (reduction.signum() <= 0) {
            return null;
        }
        String[] payee = leakMintPayee(v, burned, store, params);
        if (payee == null) {
            log.warn("Inactivity leak: no withdrawal credentials/script for pubkey={}; "
                    + "refusing a value-unsafe leak", Utils.HEX.encode(pubkey));
            return null;
        }
        BigInteger minted = bondedTotal.subtract(reduction);
        byte[] sinkScript = null;
        String sinkAddress = "";
        try {
            if (params != null) {
                sinkScript = PenaltySink.script(params).getProgram();
                sinkAddress = PenaltySink.addressBase58(params);
            }
        } catch (Exception e) {
            log.debug("Inactivity leak: no penalty sink parameters: {}", e.getMessage());
        }
        return new LeakBondSwap(burned, bondedTotal, minted, reduction, boundaryBeacon.getHash(),
                leakMintTxHash(epoch, pubkey), v.getActivatedEpoch(),
                Utils.HEX.decode(payee[0]), payee[1], sinkScript, sinkAddress);
    }

    /**
     * The single bonded output of a pre-C6 row (block set, bond set empty):
     * the first BIG output of the named STAKE transaction. Null when the block
     * or the output is not readable.
     */
    private static net.bigtai.core.StakeBond legacyBond(StakeRecord v, BlockStoreInterface store)
            throws Exception {
        Block block = store.get(v.getBlockHash());
        if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_STAKE) {
            return null;
        }
        // Mirror {@code getStakeBonds}: a bond only exists for a CONFIRMED
        // container. Burning an unconfirmed deposit's output would destroy value
        // the active set never counted.
        if (!CanonicalConfirmation.isBlockConfirmedOnCanonicalBranch(block.getHash(), store)) {
            return null;
        }
        for (Transaction tx : block.getTransactions()) {
            if (v.getTxHash() != null && !v.getTxHash().equals(tx.getHash())) {
                continue;
            }
            for (int i = 0; i < tx.getOutputs().size(); i++) {
                net.bigtai.core.TransactionOutput out = tx.getOutput(i);
                if (out.getValue() != null && out.getValue().isBIG()
                        && out.getValue().getValue().compareTo(StakeService.MIN_STAKE) >= 0) {
                    return new net.bigtai.core.StakeBond(block.getHash(), tx.getHash(), i,
                            v.getPubkey(), out.getValue().getValue(), v.getActivatedEpoch());
                }
            }
        }
        return null;
    }

    /**
     * The payee of the replacement bond: the chain-recorded withdrawal
     * credentials, else the SCRIPT OF THE BURNED BOND OUTPUT itself (which is
     * what actually controlled the value, and is who could have withdrawn it),
     * else the validator's own key hash. Never output 0 of the STAKE tx. This
     * is the same payee rule as the slashing refund (M3): when the aggregate
     * carries credentials, the whole bonded value is re-bonded to them, so a
     * top-up deposited to the same recorded owner keeps one owner at the leak.
     */
    private static String[] leakMintPayee(StakeRecord v, List<net.bigtai.core.StakeBond> burned,
            BlockStoreInterface store, NetworkParameters params) throws Exception {
        byte[] credentials = v.getWithdrawalCredentials();
        if (params != null && credentials != null && credentials.length > 0) {
            byte[] ownerHash = credentials.length == 20 ? credentials : Utils.sha256hash160(credentials);
            net.bigtai.core.Address owner = net.bigtai.core.Address.fromHash160(params, ownerHash);
            return new String[] {
                    Utils.HEX.encode(net.bigtai.script.ScriptBuilder.createOutputScript(owner).getProgram()),
                    owner.toBase58() };
        }
        for (net.bigtai.core.StakeBond bond : burned) {
            net.bigtai.core.UTXO out = store.getTransactionOutput(bond.getBlockHash(),
                    bond.getTxHash(), bond.getOutputIndex());
            if (out != null && out.getScript() != null && out.getScript().getProgram() != null) {
                return new String[] { Utils.HEX.encode(out.getScript().getProgram()), out.getAddress() };
            }
        }
        if (params != null && v.getPubkey() != null) {
            net.bigtai.core.Address owner = net.bigtai.core.Address
                    .fromHash160(params, Utils.sha256hash160(v.getPubkey()));
            return new String[] {
                    Utils.HEX.encode(net.bigtai.script.ScriptBuilder.createOutputScript(owner).getProgram()),
                    owner.toBase58() };
        }
        return null;
    }

    /**
     * Applies (idempotently) the bond swap of one leak: burn every recorded
     * original outpoint with the C1 {@link Sha256Hash#ZERO_HASH} marker, drop
     * those bond rows, record the reduced replacement bond and mint its UTXO.
     * Re-running after a crash converges on the same state.
     */
    private static void applyLeakBondSwap(LeakBondSwap swap, Block mintBlock, BlockStoreInterface store)
            throws Exception {
        if (swap == null || !swap.valueReal()) {
            return;
        }
        long position = mintBlock != null ? chainlengthOfBlock(mintBlock, store) : -1L;
        Sha256Hash burnedBy = mintBlock != null ? mintBlock.getHash() : null;
        for (net.bigtai.core.StakeBond bond : swap.burned) {
            // C2 (2026-12-06 review): DO NOT delete the row. An anchor before
            // the burn must still weigh it, and an anchor on a competing branch
            // must not see the burn. Keep the position + burning beacon on the
            // row; historicalBondWeight applies both ancestry rules.
            recordLeakBurn(bond, position, store);
            store.updateTransactionOutputSpent(bond.getBlockHash(), bond.getTxHash(),
                    bond.getOutputIndex(), true, Sha256Hash.ZERO_HASH);
            store.markStakeBondBurned(bond.getBlockHash(), bond.getTxHash(), bond.getOutputIndex(),
                    position, burnedBy);
        }
        store.saveStakeBond(new net.bigtai.core.StakeBond(swap.mintBlockHash, swap.mintTxHash,
                LEAK_MINT_OUTPUT_INDEX, swap.burned.get(0).getPubkey(), swap.minted,
                swap.mintActivatedEpoch));
        ensureLeakMintUtxo(swap, store);
        // H12/N4: the ancestry-derived election weight sums the bonds whose
        // STAKE container is confirmed on the anchor. The replacement's
        // container is the boundary beacon, so record it as a confirmed bond
        // position; without this the weight would fall back to the original
        // (pre-leak) deposit output.
        if (position >= 0) {
            // NEW-5 (2026-12-15 review): the replacement bond is confirmed by
            // the boundary beacon, not by a legacy branch-less key. A null
            // beacon made it look confirmed on every branch.
            StakeService.recordStakeConfirmation(mintBlock, mintBlock, position, store);
        }
    }

    /** pos_state service prefix for bonds burned by an inactivity leak. */
    static final String LEAK_BURN_PREFIX = "leakburn_";

    private static String leakBurnKey(net.bigtai.core.StakeBond bond) {
        return LEAK_BURN_PREFIX + bond.getBlockHash() + "_" + bond.getTxHash() + "_" + bond.getOutputIndex();
    }

    private static void recordLeakBurn(net.bigtai.core.StakeBond bond, long position,
            BlockStoreInterface store) {
        try {
            String value = Utils.HEX.encode(bond.getPubkey()) + "|"
                    + (bond.getAmount() == null ? "0" : bond.getAmount().toString()) + "|" + position;
            store.savePosState(LEAK_SERVICE, leakBurnKey(bond),
                    value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            log.debug("leak burn ledger write failed for {}:{}:{}: {}", bond.getBlockHash(),
                    bond.getTxHash(), bond.getOutputIndex(), e.getMessage());
        }
    }

    private static void clearLeakBurns(java.util.List<net.bigtai.core.StakeBond> bonds,
            BlockStoreInterface store) {
        if (bonds == null) {
            return;
        }
        for (net.bigtai.core.StakeBond bond : bonds) {
            try {
                store.deletePosState(LEAK_SERVICE, leakBurnKey(bond));
            } catch (Exception e) {
                log.debug("leak burn ledger delete failed: {}", e.getMessage());
            }
        }
    }

    /**
     * B0/C-9: weight of {@code pubkey}'s bonds that were burned by an
     * inactivity leak AFTER {@code anchorChainlength}. Those rows are deleted
     * from {@code stake_bonds}, so an anchor before the burn must read this
     * ledger to recover the pre-burn weight.
     */
    public static BigInteger burnedBondWeightBefore(byte[] pubkey, long anchorChainlength,
            BlockStoreInterface store) {
        if (pubkey == null) {
            return BigInteger.ZERO;
        }
        String pk = Utils.HEX.encode(pubkey);
        BigInteger sum = BigInteger.ZERO;
        try {
            for (Map.Entry<String, byte[]> e : store.getPosStateByServicePrefix(LEAK_SERVICE,
                    LEAK_BURN_PREFIX).entrySet()) {
                String raw = new String(e.getValue(), StandardCharsets.UTF_8);
                String[] parts = raw.split("\\|");
                if (parts.length < 3 || !pk.equals(parts[0])) {
                    continue;
                }
                long position;
                try {
                    position = Long.parseLong(parts[2]);
                } catch (NumberFormatException ignore) {
                    continue;
                }
                if (anchorChainlength >= 0 && position <= anchorChainlength) {
                    continue; // the burn is already reflected by the replacement bond
                }
                try {
                    sum = sum.add(new BigInteger(parts[1]));
                } catch (NumberFormatException ignore) {
                    // malformed entry: skip
                }
            }
        } catch (Exception e) {
            log.debug("leak burn ledger read failed: {}", e.getMessage());
        }
        return sum;
    }

    /** Mints (or resurrects) the replacement bond and protocol-sink UTXOs. */
    private static void ensureLeakMintUtxo(LeakBondSwap swap, BlockStoreInterface store) throws Exception {
        List<net.bigtai.core.UTXO> pending = new ArrayList<>();
        if (swap.minted != null && swap.minted.signum() > 0 && !swap.mintScriptHex.isEmpty()) {
            ensureLeakOutputUtxo(swap, LEAK_MINT_OUTPUT_INDEX, swap.minted,
                    swap.mintScriptHex, swap.mintAddress, "replacement", pending, store);
        }
        if (swap.reduction != null && swap.reduction.signum() > 0
                && !swap.sinkScriptHex.isEmpty()) {
            ensureLeakOutputUtxo(swap, LEAK_SINK_OUTPUT_INDEX, swap.reduction,
                    swap.sinkScriptHex, swap.sinkAddress, "protocol reserve", pending, store);
        }
        if (!pending.isEmpty()) {
            store.addUnspentTransactionOutput(pending);
        }
    }

    /** Builds or resurrects one store-level leak output. */
    private static void ensureLeakOutputUtxo(LeakBondSwap swap, long index, BigInteger value,
            String scriptHex, String address, String label,
            List<net.bigtai.core.UTXO> pending, BlockStoreInterface store)
            throws Exception {
        net.bigtai.core.UTXO existing = store.getTransactionOutput(swap.mintBlockHash,
                swap.mintTxHash, index);
        if (existing == null) {
            net.bigtai.core.UTXO utxo = new net.bigtai.core.UTXO();
            utxo.setHash(swap.mintTxHash);
            utxo.setIndex(index);
            utxo.setValue(new net.bigtai.core.Coin(value,
                    NetworkParameters.BIGT_AI_TOKENID));
            utxo.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
            utxo.setScript(new net.bigtai.script.Script(Utils.HEX.decode(scriptHex)));
            utxo.setAddress(address == null || address.isEmpty() ? null : address);
            utxo.setCoinbase(true);
            utxo.setBlockHash(swap.mintBlockHash);
            // Mirror the slashing-refund mint: the output rides the boundary
            // block's confirmation state (confirmed in production, because the
            // canonical crossing beacon is a confirmed chain fact).
            utxo.setConfirmed(CanonicalConfirmation.isConfirmed(swap.mintBlockHash, store));
            utxo.setSpent(false);
            pending.add(utxo);
            return;
        }
        Sha256Hash spender = existing.getSpenderBlockHash();
        if (spender == null || Sha256Hash.ZERO_HASH.equals(spender)) {
            if (existing.isSpent()) {
                // Cancelled by a previous revert: resurrect it, never pay twice.
                store.updateTransactionOutputSpent(swap.mintBlockHash, swap.mintTxHash,
                        index, false, null);
            }
            return;
        }
        log.warn("Inactivity leak: {} mint {}:{} was already spent by {}; "
                + "leaving it alone", label, swap.mintBlockHash, swap.mintTxHash, spender);
    }

    /**
     * Undoes the bond swap of one leak: cancel the replacement (burn + drop its
     * bond row) and restore the recorded original bond rows and unspent UTXOs.
     * Idempotent, so a crash mid-revert converges.
     */
    private void revertLeakBondSwap(LeakBondSwap swap, BlockStoreInterface store) throws Exception {
        if (swap == null || !swap.valueReal()) {
            return;
        }
        store.updateTransactionOutputSpent(swap.mintBlockHash, swap.mintTxHash,
                LEAK_MINT_OUTPUT_INDEX, true, Sha256Hash.ZERO_HASH);
        store.deleteStakeBond(swap.mintBlockHash, swap.mintTxHash, LEAK_MINT_OUTPUT_INDEX);
        if (swap.reduction != null && swap.reduction.signum() > 0
                && !swap.sinkScriptHex.isEmpty()) {
            store.updateTransactionOutputSpent(swap.mintBlockHash, swap.mintTxHash,
                    LEAK_SINK_OUTPUT_INDEX, true, Sha256Hash.ZERO_HASH);
        }
        for (net.bigtai.core.StakeBond bond : swap.burned) {
            store.updateTransactionOutputSpent(bond.getBlockHash(), bond.getTxHash(),
                    bond.getOutputIndex(), false, null);
            // C2: undo only this leak's burn; a burn of the same bond on a
            // competing branch is a chain fact of that branch.
            store.clearStakeBondBurnedBy(bond.getBlockHash(), bond.getTxHash(), bond.getOutputIndex(),
                    swap.mintBlockHash);
            if (store.getStakeBondByOutput(bond.getBlockHash(), bond.getTxHash(),
                    bond.getOutputIndex()) == null) {
                store.saveStakeBond(bond); // legacy store that deleted on burn
            }
        }
        clearLeakBurns(swap.burned, store);
        StakeService.clearStakeConfirmation(swap.mintBlockHash, store);
    }

    /**
     * Completes a leak row whose intent was recorded but whose bond swap and/or
     * amount update may not have committed. The swap is idempotent, so it is
     * always (re-)applied first; the amount is then the witness:
     * <ul>
     *   <li>{@code reduced} — the update landed; write the done marker.</li>
     *   <li>{@code pre} (or {@code reduced + applied}) — the update did not
     *       land; apply it now.</li>
     *   <li>anything else — a concurrent top-up/slash made the row ambiguous.
     *       Preserve the current value and do NOT mark it done: the revert then
     *       skips the credit instead of adding a delta that may never have been
     *       deducted (value conservation beats applying a weight-only leak).</li>
     * </ul>
     */
    private static void recoverLeakRow(StakeRecord v, byte[] previous, String doneKey,
            Block boundaryBeacon, BlockStoreInterface store) throws Exception {
        BigInteger[] record = decodeLeakRecord(previous);
        if (record == null) {
            // Legacy delta-only record: the old build completed its update in
            // the same call, so it is treated as applied and skipped.
            return;
        }
        if (store.getPosState(LEAK_SERVICE, doneKey) != null) {
            return;
        }
        LeakBondSwap swap = decodeLeakSwap(previous, v.getPubkey());
        if (swap != null && swap.valueReal()) {
            // A crash between the burn and the mint left the intent in place.
            // Complete the swap exactly once (every leg is outpoint-keyed and
            // idempotent); a partially applied swap must never survive.
            applyLeakBondSwap(swap, boundaryBeacon, store);
        }
        BigInteger current = v.getAmount();
        if (current.equals(record[1])) {
            store.savePosState(LEAK_SERVICE, doneKey, new byte[] { 1 });
            return;
        }
        // The pre-update amount is reduced + applied. That is more robust than
        // comparing with the boundary basis `pre`: a deferred leak may have
        // started from a smaller row after an intervening slash (the clamp
        // case), while `record[1] + record[2]` still names exactly the amount
        // this intent was written against.
        if (current.equals(record[1].add(record[2])) || current.equals(record[0])) {
            store.updateStakeDepositAmount(v.getPubkey(), record[1].longValue(),
                    v.getBlockHash(), v.getTxHash(), v.getActivatedEpoch());
            store.savePosState(LEAK_SERVICE, doneKey, new byte[] { 1 });
        }
    }

    /**
     * Reverts the inactivity leak applied by a boundary beacon that was
     * unconfirmed. Each leaked validator's recorded DELTA is added back, so a
     * concurrent top-up survives and a later slash stays in force. Idempotent —
     * a beacon that never owned an application has nothing to revert.
     *
     * <p>Reverts only when NO confirmed beacon of the same chain epoch remains
     * (second-review K3 residual): a sibling beacon that also confirmed the
     * epoch still needs the leak applied, and deleting {@code applied_epoch_}
     * would make it unrecoverable because siblings are idempotent no-ops.
     */
    /**
     * STK-1 (review 2026-12-05): a later burn marks the mint bond instead of
     * deleting it (C2), so "row missing" alone never detected a newer leak.
     */
    static boolean leakMintSuperseded(net.bigtai.core.StakeBond mint) {
        return mint == null || mint.getBurnedAt() >= 0 || mint.getBurnedBy() != null;
    }

    public void revertInactivityLeak(Block boundaryBeacon, BlockStoreInterface store) {
        if (boundaryBeacon == null) {
            return;
        }
        try {
            String ownerKey = "owner_" + boundaryBeacon.getHashAsString();
            byte[] owner;
            try {
                owner = store.getPosState(LEAK_SERVICE, ownerKey);
            } catch (TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                // Unreadable local state is missing chain state: abort before
                // any destructive write so the unconfirm batch can retry.
                throw new TransientCheckException(
                        "inactivity-leak owner row is not readable for beacon "
                                + boundaryBeacon.getHashAsString(), e);
            }
            long derivedEpoch = leakEpochOfBeacon(boundaryBeacon, store);
            if (owner == null) {
                // F-4 (2026-12-23 review): the owner_ row is only a local alias.
                // Derive the leak epoch from the beacon's own chain position first;
                // when that is available, a missing alias is recoverable state and
                // must be judged by the canonical chain, not silently treated as
                // ambiguity or permission to accept a local-only view.
                if (derivedEpoch < 0) {
                    if (leakStateAmbiguousWithoutOwner(boundaryBeacon, store)) {
                        throw new TransientCheckException(
                                "inactivity-leak owner row is missing for beacon "
                                        + boundaryBeacon.getHashAsString()
                                        + " while durable leak state exists");
                    }
                    log.debug("Reorg: no inactivity-leak owner row for beacon {}; nothing to revert",
                            boundaryBeacon.getHashAsString());
                    return;
                }
                if (!hasLeakStateForEpoch(derivedEpoch, store)) {
                    log.debug("Reorg: no inactivity-leak owner row or durable state for beacon {} epoch {}; "
                            + "nothing to revert", boundaryBeacon.getHashAsString(), derivedEpoch);
                    return;
                }
            }
            long epoch = derivedEpoch;
            if (owner != null) {
                try {
                    long ownerEpoch = Long.parseLong(new String(owner, StandardCharsets.UTF_8).trim());
                    if (ownerEpoch < 0) {
                        throw new NumberFormatException("negative epoch");
                    }
                    epoch = ownerEpoch;
                } catch (NumberFormatException malformed) {
                    // Deterministic local corruption: retrying can never repair it
                    // and would wedge the unconfirm batch forever. Drop only the
                    // corrupt alias; every other epoch's state stays untouched.
                    log.warn("Reorg: dropping malformed inactivity-leak owner row {}: {}", ownerKey,
                            new String(owner, StandardCharsets.UTF_8));
                    store.deletePosState(LEAK_SERVICE, ownerKey);
                    if (epoch < 0) {
                        return;
                    }
                }
            }
            if (epoch < 0) {
                log.debug("Reorg: inactivity-leak epoch is not derivable for beacon {}; nothing to revert",
                        boundaryBeacon.getHashAsString());
                return;
            }
            if (anotherConfirmedOwner(epoch, boundaryBeacon, store)) {
                // This beacon is unconfirmed, but a sibling that confirmed the
                // same epoch is still on the winning branch: keep the leak and
                // drop only this alias.
                if (owner != null) {
                    store.deletePosState(LEAK_SERVICE, ownerKey);
                }
                log.info("Reorg: keeping inactivity leak for epoch {} (another confirmed beacon owns it)",
                        epoch);
                return;
            }
            // FIN-N7 (2026-12-12 review): resolve the canonical boundary BEFORE
            // any destructive write. A deferred read here must abort the whole
            // revert; doing it after deleting owner_/applied_/pending_ would
            // leave a partial revert that a retry can no longer finish.
            Block canonical = canonicalLeakBoundary(epoch, boundaryBeacon, store);
            String appliedKey = "applied_epoch_" + epoch;
            // Capture the deferred anchor BEFORE deleting pending_<epoch> below;
            // otherwise the lookup reads the row this method just removed and the
            // pending basis is never deleted (seventh-review finding 2).
            Block pendingAnchor = pendingLeakAnchor(epoch, store);
            String prefix = "delta_" + epoch + "_";
            // Prefix-scoped read: only THIS epoch's deltas are loaded, not the
            // whole leak namespace (every other epoch's records stay untouched).
            Map<String, byte[]> deltaRows = store.getPosStateByServicePrefix(LEAK_SERVICE, prefix);
            // C3: prove every missing stake row is a withdrawal on the unwound
            // branch BEFORE any destructive write. A node whose local row is
            // absent for any other reason (fresh sync, partial unwind, state
            // loss) must defer with the leak state intact, exactly like a peer
            // that still has the row.
            for (Map.Entry<String, byte[]> e : deltaRows.entrySet()) {
                String pubkeyHex = e.getKey().substring(prefix.length());
                byte[] pubkey;
                try {
                    pubkey = Utils.HEX.decode(pubkeyHex);
                } catch (Exception malformed) {
                    continue;
                }
                if (store.getStakeDeposit(pubkey) == null
                        && !stakeRowWithdrawnOnBranch(boundaryBeacon, pubkey, store)) {
                    throw new TransientCheckException(
                            "leak epoch " + epoch + " stake row for " + pubkeyHex
                                    + " is missing without a branch withdrawal proof");
                }
            }
            for (Map.Entry<String, byte[]> e : deltaRows.entrySet()) {
                String pubkeyHex = e.getKey().substring(prefix.length());
                byte[] pubkey;
                try {
                    pubkey = Utils.HEX.decode(pubkeyHex);
                } catch (Exception malformed) {
                    continue;
                }
                BigInteger[] record = decodeLeakRecord(e.getValue());
                BigInteger applied;
                boolean landed;
                String doneKey = "done_" + epoch + "_" + pubkeyHex;
                if (record != null) {
                    applied = record[2];
                    landed = store.getPosState(LEAK_SERVICE, doneKey) != null
                            || leakUpdateLanded(store, pubkey, record);
                } else {
                    // Legacy delta-only record: the old build completed its
                    // update in the same call.
                    applied = new BigInteger(new String(e.getValue(), StandardCharsets.UTF_8));
                    landed = true;
                }
                StakeRecord v = store.getStakeDeposit(pubkey);
                LeakBondSwap swap = decodeLeakSwap(e.getValue(), pubkey);
                if (v == null) {
                    // Proven above: the row was withdrawn on the unwound branch.
                    // Never resurrect the original full-value bond for a row that
                    // no longer exists — that would create value. Drop any stale
                    // revert-intent marker from an earlier interrupted unwind.
                    log.info("Reorg: leak epoch {} for {} cannot restore a bond withdrawn on the unwound branch",
                            epoch, pubkeyHex);
                    store.deletePosState(LEAK_SERVICE, "brevert_" + epoch + "_" + pubkeyHex);
                } else {
                    boolean valueRealSwap = swap != null && swap.valueReal();
                    String bondRevertKey = "brevert_" + epoch + "_" + pubkeyHex;
                    if (valueRealSwap) {
                        byte[] bondRevert = store.getPosState(LEAK_SERVICE, bondRevertKey);
                        if (bondRevert == null
                                && leakMintSuperseded(store.getStakeBondByOutput(swap.mintBlockHash,
                                        swap.mintTxHash, LEAK_MINT_OUTPUT_INDEX))) {
                            // LK-N5 (2026-12-13 review): now that leaks and
                            // transitions are reverted in one descending stream,
                            // a newer leak cannot supersede this mint. If it
                            // does, the unwind is not the exact inverse of
                            // apply: abort instead of skipping the restore and
                            // deleting the delta rows (which split the UTXO set
                            // from every peer).
                            throw new net.bigtai.server.data.TransientCheckException(
                                    "leak epoch " + epoch + " for " + pubkeyHex
                                            + " is superseded by a newer leak during an unwind");
                        }
                        // Intent before the destructive bond delete: a crash
                        // after revertLeakBondSwap removes the mint row must
                        // not make the retry mistake our own cancellation for
                        // a superseding newer leak.
                        if (bondRevert == null) {
                            store.savePosState(LEAK_SERVICE, bondRevertKey, new byte[] { 1 });
                        }
                    }
                    // H3: restore the bonded value FIRST (idempotent), then
                    // credit the recorded weight delta exactly once.
                    if (valueRealSwap) {
                        revertLeakBondSwap(swap, store);
                    }
                    if (landed) {
                        String revertKey = "revert_" + epoch + "_" + pubkeyHex;
                        byte[] pending = store.getPosState(LEAK_SERVICE, revertKey);
                        BigInteger current = v.getAmount();
                        BigInteger target = current.add(applied);
                        if (pending == null) {
                            // Intent first, then the exact post-credit amount is
                            // the witness: a retry after a crash between the
                            // write and the credit applies it, and a retry after
                            // the credit skips it.
                            store.savePosState(LEAK_SERVICE, revertKey,
                                    target.toString().getBytes(StandardCharsets.UTF_8));
                            store.updateStakeDepositAmount(pubkey, target.longValue(),
                                    v.getBlockHash(), v.getTxHash(), v.getActivatedEpoch());
                        } else {
                            BigInteger expected = new BigInteger(
                                    new String(pending, StandardCharsets.UTF_8).trim());
                            if (current.equals(expected)) {
                                // already credited by the interrupted revert
                            } else if (current.add(applied).equals(expected)) {
                                store.updateStakeDepositAmount(pubkey, expected.longValue(),
                                        v.getBlockHash(), v.getTxHash(), v.getActivatedEpoch());
                            } else {
                                log.warn("Reorg: leak revert for {} is ambiguous "
                                        + "(current {} expected {}); leaving the row alone",
                                        pubkeyHex, current, expected);
                            }
                        }
                        store.deletePosState(LEAK_SERVICE, revertKey);
                    }
                }
                store.deletePosState(LEAK_SERVICE, e.getKey());
                store.deletePosState(LEAK_SERVICE, doneKey);
                if (v != null) {
                    boolean valueRealSwap = swap != null && swap.valueReal();
                    if (valueRealSwap) {
                        // Delete the intent marker only after the delta/done rows
                        // it protects are gone, so a crash anywhere earlier can
                        // finish idempotently instead of looking superseded.
                        store.deletePosState(LEAK_SERVICE, "brevert_" + epoch + "_" + pubkeyHex);
                    }
                }
            }
            store.deletePosState(LEAK_SERVICE, appliedKey);
            store.deletePosState(LEAK_SERVICE, "leakb_" + epoch);
            store.deletePosState(LEAK_SERVICE, ownerKey);
            store.deletePosState(LEAK_SERVICE, "pending_" + epoch);
            // Sixth-review finding 2: the basis is boundary-keyed, so a losing
            // sibling can no longer clobber the winner's pre-leak amounts, and
            // the boundary that actually applied can drop its own basis on
            // revert. The legacy epoch-only keys are cleared too so an upgraded
            // store does not keep a misleading row.
            if (canonical != null) {
                deleteLeakBasis(epoch, canonical, store);
            }
            if (pendingAnchor != null && !pendingAnchor.getHash().equals(boundaryBeacon.getHash())) {
                deleteLeakBasis(epoch, pendingAnchor, store);
            }
            deleteLeakBasis(epoch, boundaryBeacon, store);
            store.deletePosState(LEAK_SERVICE, "base_" + epoch);
            store.deletePosState(LEAK_SERVICE, "baseupto_" + epoch);
            log.info("Reorg: reverted inactivity leak for epoch {} (beacon {})",
                    epoch, boundaryBeacon.getHashAsString());
        } catch (TransientCheckException e) {
            // FIN-N7: a leak boundary that cannot be resolved is a retryable
            // dependency. Abort the revert instead of deleting part of the state.
            throw e;
        } catch (Exception e) {
            // H2 (2026-12-09 review): a half-applied revert must not commit.
            // Rethrow so the unconfirm batch aborts and retries.
            throw new TransientCheckException(
                    "inactivity leak revert failed for beacon "
                            + boundaryBeacon.getHashAsString(), e);
        }
    }

    /**
     * C3: true when durable leak state exists that could belong to this beacon:
     * an applied marker for its epoch (or any applied marker when the beacon's
     * epoch cannot be derived), or a pending/leakb/basis row naming its hash.
     * Read failures defer; an unreadable store is not proof of "never applied".
     */
    private boolean leakStateAmbiguousWithoutOwner(Block beacon, BlockStoreInterface store) {
        if (beacon == null || beacon.getHash() == null) {
            throw new TransientCheckException(
                    "inactivity-leak owner row is missing and the beacon is unknown");
        }
        String hash = beacon.getHashAsString();
        byte[] hashBytes = beacon.getHash().getBytes();
        try {
            for (String prefix : new String[] { "pending_", "leakb_" }) {
                Map<String, byte[]> rows = store.getPosStateByServicePrefix(LEAK_SERVICE, prefix);
                if (rows == null) {
                    continue;
                }
                for (Map.Entry<String, byte[]> row : rows.entrySet()) {
                    if (row.getValue() != null && java.util.Arrays.equals(row.getValue(), hashBytes)) {
                        return true;
                    }
                }
            }
            for (String prefix : new String[] { "base_", "baseupto_" }) {
                Map<String, byte[]> rows = store.getPosStateByServicePrefix(LEAK_SERVICE, prefix);
                if (rows == null) {
                    continue;
                }
                for (String key : rows.keySet()) {
                    if (key != null && key.endsWith("_" + hash)) {
                        return true;
                    }
                }
            }
            long epoch = leakEpochOfBeacon(beacon, store);
            if (epoch >= 0) {
                if (store.getPosState(LEAK_SERVICE, "applied_epoch_" + epoch) != null) {
                    return true;
                }
            } else {
                Map<String, byte[]> applied =
                        store.getPosStateByServicePrefix(LEAK_SERVICE, "applied_epoch_");
                if (applied != null && !applied.isEmpty()) {
                    return true;
                }
            }
            // 2026-12-22 review: an orphaned delta/done/revert/brevert row for
            // this epoch proves a leak may have been applied here even when the
            // applied marker was lost. Treating that as an idempotent no-op
            // left the leak applied on this node while peers reverted it.
            for (String prefix : new String[] { "delta_", "done_", "revert_", "brevert_" }) {
                Map<String, byte[]> rows = store.getPosStateByServicePrefix(LEAK_SERVICE, prefix);
                if (rows == null || rows.isEmpty()) {
                    continue;
                }
                if (epoch < 0) {
                    return true;
                }
                String epochPrefix = prefix + epoch + "_";
                for (String key : rows.keySet()) {
                    if (key != null && key.startsWith(epochPrefix)) {
                        return true;
                    }
                }
            }
            return false;
        } catch (TransientCheckException e) {
            throw e;
        } catch (UnsupportedOperationException unsupported) {
            // A minimal store that cannot enumerate cannot refine the no-op;
            // it has no durable leak state to prove ambiguity either.
            return false;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "inactivity-leak state is not readable while checking owner row for "
                            + hash, e);
        }
    }

    /** Chain epoch whose leak this beacon would apply, or -1 when not derivable. */
    private long leakEpochOfBeacon(Block beacon, BlockStoreInterface store) {
        long slotsPerEpoch = networkParameters != null ? networkParameters.getSlotsPerEpoch() : 0L;
        if (slotsPerEpoch <= 0) {
            return -1L;
        }
        long chainlength = chainlengthOfBlock(beacon, store);
        if (chainlength <= 0) {
            return -1L;
        }
        return chainlength / slotsPerEpoch - 1L;
    }

    /**
     * C3: prove a missing local stake row was withdrawn on the unwound branch.
     * The LATEST accepted generation for the key must be ended (exit/slash) and
     * its deterministic withdrawal release epoch must be finalized on the
     * boundary beacon's ancestry. An earlier released generation followed by a
     * live re-stake is not proof, and neither is an unfinalized release;
     * anything unreadable or unproven defers.
     */
    private boolean stakeRowWithdrawnOnBranch(Block boundaryBeacon, byte[] pubkey,
            BlockStoreInterface store) {
        if (boundaryBeacon == null || boundaryBeacon.getHash() == null || pubkey == null
                || store == null) {
            throw new TransientCheckException(
                    "inactivity-leak withdrawal proof context is unavailable");
        }
        long slotsPerEpoch = networkParameters != null ? networkParameters.getSlotsPerEpoch() : 0L;
        if (slotsPerEpoch <= 0) {
            throw new TransientCheckException(
                    "inactivity-leak withdrawal proof slot schedule is unavailable");
        }
        AncestryFold fold;
        AncestryFold.Derived derived;
        try {
            fold = StakeService.branchFoldFor(boundaryBeacon.getHash(), store);
            derived = fold.derive(store);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "inactivity-leak withdrawal proof ancestry is not derivable for "
                            + boundaryBeacon.getHashAsString(), e);
        }
        String pubHex = Utils.HEX.encode(pubkey);
        AncestryFold.BranchGeneration latest = null;
        boolean hasLiveGeneration = false;
        for (AncestryFold.BranchGeneration g : derived.generations()) {
            if (g == null || !pubHex.equals(g.pubkeyHex())) {
                continue;
            }
            if (g.exitPosition() < 0 && g.slashPosition() < 0) {
                hasLiveGeneration = true;
            }
            if (latest == null || g.startPosition() > latest.startPosition()
                    || (g.startPosition() == latest.startPosition()
                            && String.valueOf(g.originStakeBlock())
                                    .compareTo(String.valueOf(latest.originStakeBlock())) > 0)) {
                latest = g;
            }
        }
        if (latest == null || hasLiveGeneration) {
            return false;
        }
        // A live (not ended) latest generation is a current bond, not a
        // withdrawal: the missing local row is missing state and must defer.
        if (latest.exitPosition() < 0 && latest.slashPosition() < 0) {
            return false;
        }
        if (latest.releaseEpoch() < 0) {
            return false;
        }
        return AncestryFold.releaseFinalizedBefore(boundaryBeacon.getHash(), latest.releaseEpoch(),
                slotsPerEpoch, store, derived.generations());
    }

    /**
     * True when durable leak state exists for {@code epoch}. Used when the local
     * owner row was lost: an empty epoch is an idempotent no-op, while any row
     * means the canonical chain facts must decide the revert.
     */
    private static boolean hasLeakStateForEpoch(long epoch, BlockStoreInterface store)
            throws Exception {
        try {
            if (store.getPosState(LEAK_SERVICE, "applied_epoch_" + epoch) != null
                    || store.getPosState(LEAK_SERVICE, "pending_" + epoch) != null
                    || store.getPosState(LEAK_SERVICE, "leakb_" + epoch) != null) {
                return true;
            }
            for (String prefix : new String[] { "delta_", "done_", "revert_", "brevert_",
                    "base_", "baseupto_" }) {
                Map<String, byte[]> rows;
                try {
                    rows = store.getPosStateByServicePrefix(LEAK_SERVICE, prefix);
                } catch (UnsupportedOperationException unsupported) {
                    continue; // minimal store cannot enumerate this prefix
                }
                if (rows == null || rows.isEmpty()) {
                    continue;
                }
                String epochPrefix = prefix + epoch + "_";
                for (String key : rows.keySet()) {
                    if (key != null && key.startsWith(epochPrefix)) {
                        return true;
                    }
                }
            }
            return false;
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "inactivity-leak state is not readable while checking epoch " + epoch, e);
        }
    }

    /**
     * F-4: true when the canonical confirmed chain has another beacon at this
     * leak epoch's boundary chainlength. This reads the canonical confirmed row
     * directly and never trusts a node-local owner_ alias; read failures defer.
     */
    private boolean anotherConfirmedOwner(long epoch, Block boundaryBeacon, BlockStoreInterface store)
            throws Exception {
        if (boundaryBeacon == null || boundaryBeacon.getHash() == null || store == null) {
            throw new TransientCheckException(
                    "inactivity-leak owner comparison context is unavailable");
        }
        long slotsPerEpoch = networkParameters != null ? networkParameters.getSlotsPerEpoch() : 0L;
        if (slotsPerEpoch <= 0) {
            throw new TransientCheckException(
                    "inactivity-leak owner comparison slot schedule is unavailable");
        }
        long boundaryChainlength;
        try {
            boundaryChainlength = Math.multiplyExact(epoch + 1L, slotsPerEpoch);
        } catch (ArithmeticException overflow) {
            throw new TransientCheckException(
                    "inactivity-leak owner comparison boundary overflows for epoch " + epoch, overflow);
        }
        TXReward confirmed;
        try {
            confirmed = store.getRewardConfirmedAtHeight(boundaryChainlength);
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "canonical confirmed owner is unreadable at chainlength "
                            + boundaryChainlength + " for epoch " + epoch, e);
        }
        if (confirmed == null || confirmed.getBlockHash() == null) {
            return false;
        }
        return !confirmed.getBlockHash().equals(boundaryBeacon.getHash());
    }

    /** True when a v2 leak row's reduction is present on the current record. */
    private static boolean leakUpdateLanded(BlockStoreInterface store, byte[] pubkey, BigInteger[] record)
            throws Exception {
        StakeRecord current = store.getStakeDeposit(pubkey);
        return current != null && current.getAmount().equals(record[1]);
    }

    /** Pubkeys (hex) that attested the given target epoch, from on-chain embedded
     *  attestations — the basis for per-attestation rewards.
     */
    public static Set<String> votersForEpoch(long epoch, BlockStoreInterface store, long slotsPerEpoch) {
        if (store == null) {
            return new HashSet<>();
        }
        try {
            net.bigtai.core.TXReward tip = store.getMaxConfirmedReward();
            if (tip == null || tip.getBlockHash() == null) {
                return new HashSet<>();
            }
            return votersForEpoch(epoch, tip.getBlockHash(), store, slotsPerEpoch);
        } catch (Exception e) {
            throw new TransientCheckException("voter-set tip is not readable", e);
        }
    }

    /**
     * H1 (2026-12-01 review): the voter set over the ANCESTRY of
     * {@code ancestryTip} — the chain the block under evaluation descends from,
     * normally its reward parent.
     *
     * <p>The other overload walks {@code getMaxConfirmedReward()}, which is this
     * node's local tip. Two nodes that confirmed a different number of beacons
     * then read different voter sets for the SAME beacon, so the epoch reward
     * split derived by the proposer is rejected by every lagging node. The
     * parent-anchored walk is the chain fact both sides can agree on.
     */
    public static Set<String> votersForEpoch(long epoch, Sha256Hash ancestryTip,
            BlockStoreInterface store, long slotsPerEpoch) {
        if (ancestryTip == null || store == null || slotsPerEpoch <= 0) {
            return new HashSet<>();
        }
        Block tipBlock;
        try {
            tipBlock = store.get(ancestryTip);
        } catch (Exception e) {
            throw new TransientCheckException("voter-set ancestry block is not readable", e);
        }
        long tipChainlength = tipBlock != null ? chainlengthOfBlock(tipBlock, store)
                : rewardChainlengthOf(ancestryTip, store);
        if (tipChainlength < 0) {
            // Missing chain position is a deferred dependency, not an empty
            // voter set: a node that cannot position the ancestry tip must not
            // compute a split (or accept a verdict) different from a full node.
            throw new TransientCheckException(
                    "voter-set ancestry chainlength is unavailable for " + ancestryTip);
        }
        IncludedVotes included = materialized(includedAttestationsFrom(ancestryTip, store, slotsPerEpoch));
        if (epoch <= 0) {
            // Epoch 0 has no earlier justified source checkpoint; keep the
            // bootstrap/genesis-epoch voter attribution while positive epochs
            // come from the strict ordered fold below.
            Set<String> bootstrap = new HashSet<>();
            for (VoteCopy copy : orderedCopies(included)) {
                AttestationData att = copy.att;
                if (att != null && att.getValidatorPubkey() != null
                        && att.getTargetEpoch() == epoch) {
                    bootstrap.add(Utils.HEX.encode(att.getValidatorPubkey()));
                }
            }
            return bootstrap;
        }
        // Voter sets come from the SAME ordered branch-local fold as finality:
        // canonical checkpoints, justified source, and first-valid-copy rule.
        VoteFoldResult fold = voteFoldOnAncestry(ancestryTip, tipChainlength, included,
                ancestryTip, slotsPerEpoch, store, null, epoch);
        return new HashSet<>(fold.chosen(epoch).keySet());
    }


    /**
     * Voter set over an explicit chain view. The inactivity leak uses the view
     * anchored at the confirming beacon, so its voter set does not depend on the
     * node's current tip.
     */
    static Set<String> votersForEpoch(long epoch, Map<String, AttestationData> included) {
        return votersForEpoch(epoch, included, null);
    }

    /**
     * Voter set over an explicit chain view, minus validators whose conflicting
     * target votes make them equivocators for this epoch.
     *
     * <p>Sixth-review finding 3: finality already refuses to count a target
     * equivocator, but the leak's "online" set only checked
     * {@code targetEpoch == epoch}. The equivocator was therefore counted as
     * online and paid no inactivity penalty — exactly the actor the leak must
     * drain when it is stalling finality. Excluding it here makes the leak
     * penalty consistent with the finality count.
     */
    /**
     * 2026-12-20 review item 1: the leak's online set, on the CHAIN axis.
     *
     * <p>The 2026-12-19 fix compared the vote's SLOT against the chain epoch
     * window. Honest votes carry a wall-clock slot counted from the 2018 origin
     * ({@code SlotService.getCurrentSlot()}), while a chain epoch is
     * {@code chainlength / slotsPerEpoch}; on a re-cut chain the two ranges
     * never intersect, so every validator was treated as offline and the whole
     * active set leaked at the same rate. The chain fact that decides whether a
     * validator participated in epoch {@code e} is the CHAINLENGTH of the beacon
     * that embeds its vote: chain epoch {@code e} spans chainlengths
     * {@code [e*slotsPerEpoch, (e+1)*slotsPerEpoch - 1]}.
     *
     * <p>H1 (latest review): the online set is exactly the fold's chosen voters
     * for TARGET epoch {@code e}, with the same canonical-boundary and
     * justified-source predicate finality uses. Adjacent target epochs are
     * different votes and must not substitute for E; otherwise a validator that
     * skips E could stay "online" for E while refusing to produce the
     * supermajority links needed to finalize it. A hole in the confirmed
     * ancestry defers rather than silently shrinking the online set.
     */
    static Set<String> votersInEpochWindow(long epoch, Block boundaryBeacon,
            BlockStoreInterface store, long slotsPerEpoch, Set<String> excludedEquivocators) {
        Set<String> voters = new HashSet<>();
        if (boundaryBeacon == null || store == null || slotsPerEpoch <= 0 || epoch < 0) {
            return voters;
        }
        try {
            long boundaryChainlength = chainlengthOfBlock(boundaryBeacon, store);
            if (boundaryChainlength < 0) {
                throw new TransientCheckException("leak voter window cannot read the confirming position");
            }
            // Collect the chain's votes first from the SAME body-free
            // branch-fact/IncludedVotes view the finality fold consumes. A
            // pruned beacon keeps its chainlength and embedded votes in its
            // branch fact, so pruning never truncates the voter window and a
            // pruned node counts the same online validators as a full node.
            IncludedVotes included = includedAttestationsFrom(boundaryBeacon, store, slotsPerEpoch);
            Map<Long, Set<String>> extraExcluded = new HashMap<>();
            // H1: derive the chain-visible target equivocators here too, so no
            // caller can count a conflicting voter as online by passing null.
            java.util.Set<String> excludedForEpoch = new java.util.HashSet<>();
            if (excludedEquivocators != null) {
                excludedForEpoch.addAll(excludedEquivocators);
            }
            java.util.Set<String> chainVisible = chainEquivocators(included).get(epoch);
            if (chainVisible != null) {
                excludedForEpoch.addAll(chainVisible);
            }
            if (!excludedForEpoch.isEmpty()) {
                extraExcluded.put(epoch, excludedForEpoch);
            }
            // H1: online for leak epoch E means a canonical, justified-source
            // vote for target epoch E counts in the fold for E. Adjacent target
            // epochs (E-1/E+1) are different votes and must not substitute: a
            // validator that signs every other target epoch could otherwise
            // stay "online" for the epochs it skips while refusing to produce
            // the supermajority links needed to finalize them.
            long requiredChosenEpoch = epoch > 0 ? epoch : 0L;
            VoteFoldResult fold = voteFoldOnAncestry(boundaryBeacon.getHash(), boundaryChainlength,
                    included, boundaryBeacon.getHash(), slotsPerEpoch, store, extraExcluded,
                    requiredChosenEpoch);
            voters.addAll(fold.chosen(epoch).keySet());
        } catch (TransientCheckException e) {
            throw e;
        } catch (java.util.concurrent.CompletionException e) {
            if (e.getCause() instanceof TransientCheckException) {
                throw (TransientCheckException) e.getCause();
            }
            throw new TransientCheckException(
                    "leak voter window walk failed from " + boundaryBeacon.getHashAsString(), e);
        } catch (Exception e) {
            throw new TransientCheckException(
                    "leak voter window walk failed from " + boundaryBeacon.getHashAsString(), e);
        }
        return voters;
    }

    static Set<String> votersForEpoch(long epoch, Map<String, AttestationData> included,
            Set<String> excludedEquivocators) {
        // Map-only callers have no store/anchor to evaluate the canonical
        // checkpoints. Still apply the ordered first-copy rule and the basic
        // validity fields (positive target, source < target, non-zero target
        // checkpoint) so malformed/later adversarial copies never add a voter.
        Set<String> voters = new HashSet<>();
        Set<String> seen = new HashSet<>();
        for (VoteCopy copy : orderedCopies(included)) {
            AttestationData att = copy.att;
            if (att == null || att.getValidatorPubkey() == null || att.getTargetEpoch() != epoch) {
                continue;
            }
            if (epoch <= 0 || att.getSourceEpoch() < 0 || att.getSourceEpoch() >= epoch) {
                continue;
            }
            if (att.getTargetCheckpoint() == null
                    || Sha256Hash.ZERO_HASH.equals(att.getTargetCheckpoint())
                    || att.getSourceCheckpoint() == null) {
                continue;
            }
            String pubkeyHex = Utils.HEX.encode(att.getValidatorPubkey());
            if (excludedEquivocators != null && excludedEquivocators.contains(pubkeyHex)) {
                continue;
            }
            if (seen.add(pubkeyHex)) {
                voters.add(pubkeyHex);
            }
        }
        return voters;
    }

    /**
     * H-9: one lock guards every checkpoint mutation. The cached
     * {@link Checkpoint} is re-rooted IN PLACE by
     * {@link #repairStaleCheckpoint} and the map is mutated by
     * {@link #invalidateCheckpointsFrom}; an evaluation that counted votes for
     * block A must never commit justification onto block B (or onto a
     * checkpoint object another thread replaced). Evaluations are serialised
     * by this single lock, and the counted hash is re-checked immediately
     * before the commit.
     */
    private final Object checkpointLock = ChainStateLock.get();

    public void finalizeCheckpoint(long epoch, BlockStoreInterface store) throws Exception {
        synchronized (checkpointLock) {
            finalizeCheckpointLocked(epoch, store);
        }
    }

    private void finalizeCheckpointLocked(long epoch, BlockStoreInterface store) throws Exception {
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
        Checkpoint finalizedAnchor = getLastFinalizedCheckpoint();
        if (finalizedAnchor != null && finalizedAnchor.epoch > 0
            && !CanonicalConfirmation.isConfirmed(finalizedAnchor.blockHash, store)) {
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
        if (epoch > 0 && notOnConfirmedChain(store, target.blockHash)) {
            log.warn("Checkpoint epoch={} block={} is not on the confirmed chain; "
                    + "skipping justification/finalization", epoch, target.blockHash);
            return;
        }
        ensureCheckpoint(epoch - 1, store);
        Checkpoint parent = checkpoints.get(epoch - 1);
        Block targetBlockForAncestry = store.get(target.blockHash);
        long targetChainlengthForAncestry = targetBlockForAncestry == null
                ? -1L : chainlengthOfBlock(targetBlockForAncestry, store);

        // One chain-read inclusion set per evaluation: justification and both
        // finalization rules read the same confirmed tip, so the 320-slot walk
        // must not repeat per vote sum (memoized per tip — see
        // {@link #includedAttestations}).
        Map<String, AttestationData> included;
        try {
            included = includedAttestations(store, networkParameters.getSlotsPerEpoch());
        } catch (TransientCheckException e) {
            // C-5: the chain view for this evaluation is not derivable yet.
            // Defer; the next confirmed beacon re-evaluates. Do not finalize
            // from a partial set.
            log.debug("Finality for epoch {} deferred: inclusion set unavailable ({})",
                    epoch, e.getMessage());
            return;
        }
        // Persist the CHAIN-VISIBLE conflicting-target pairs as slash evidence.
        // A conflict is evidence for slashing; it never removes a first valid
        // vote that already counted (sequential first-valid-copy fold below).
        Map<Long, Set<String>> chainEq = chainEquivocators(included);
        recordChainEquivocators(chainEq, target.blockHash, store);
        if (!chainEq.isEmpty() && stateFor(store).loggedEpochs.add(epoch)) {
            log.warn("Chain-visible equivocation evidence recorded for {} validator/epoch pair(s) at epoch {}",
                    chainEq.size(), epoch);
        }

        // C-3: an equivocation that exists only INSIDE confirmed blocks (never
        // gossiped) must still be slashable. Scan the chain-visible latest vote
        // per (validator, target epoch); when the chain itself shows two
        // different targets, run the same slashing gate gossip uses.
        slashChainVisibleConflicts(included, store);

        // F-01: MORE than 2/3, evaluated on the CHECKPOINT's chain epoch, so
        // every node decides a given epoch the same way regardless of local tip.
        // H-8: the denominator is the stake set of the CHECKPOINT's branch, not
        // this node's live/confirmed table.
        BigInteger totalStake = leakedTotalStake(store, epoch, target.blockHash);
        if (totalStake.compareTo(BigInteger.ZERO) <= 0) {
            if (log.isDebugEnabled()) {
                log.debug("Finality diagnostics: targetEpoch={} targetBlock={} no active stake ({}); skipping",
                        epoch, target.blockHash, totalStake);
            }
            return;
        }
        BigInteger twoThirds = justificationThreshold(totalStake);
        // H-9: everything below counted votes for this exact block/parent.
        Sha256Hash countedBlockHash = target.blockHash;
        Sha256Hash countedParentHash = parent != null ? parent.blockHash : null;

        if (log.isDebugEnabled()) {
            Checkpoint localJustified = getJustifiedCheckpoint();
            Checkpoint localFinalized = getLastFinalizedCheckpoint();
            long chainEpoch = targetChainlengthForAncestry >= 0
                    ? targetChainlengthForAncestry / Math.max(1L, networkParameters.getSlotsPerEpoch())
                    : -1L;
            log.debug("Finality diagnostics: targetEpoch={} targetBlock={} targetChainEpoch={} "
                    + "localJustifiedEpoch={} localJustifiedBlock={} localFinalizedEpoch={} "
                    + "localFinalizedBlock={} targetJustified={} parentEpoch={} parentJustified={} "
                    + "parentFinalized={} totalStake={} includedVotes={} voteSources={}",
                    epoch, target.blockHash, chainEpoch,
                    localJustified == null ? null : localJustified.epoch,
                    localJustified == null ? null : localJustified.blockHash,
                    localFinalized == null ? null : localFinalized.epoch,
                    localFinalized == null ? null : localFinalized.blockHash,
                    target.justified, parent == null ? null : parent.epoch,
                    parent != null && parent.justified, parent != null && parent.finalized,
                    totalStake, included.size(), voteSourceDistribution(included, epoch));
        }

        // FIN-N5 (2026-12-15 review): finality must use the chain-derived
        // justified set on the target's ancestry, not the node-local
        // `parent.justified` flag. Compute it once for both justification and
        // the finalization link.
        Set<Long> justifiedOnTargetAncestry = null;
        if (!target.justified) {
            // C4 (latest review): the source base is the highest epoch JUSTIFIED
            // ON THE TARGET'S ANCESTRY, never this node's checkpoint map. A node
            // whose local map lagged or ran ahead then reaches the same verdict
            // as `isEpochFinalized` and the leak evaluator.
            Block targetBlock = targetBlockForAncestry;
            long targetChainlength = targetChainlengthForAncestry;
            Set<Long> ancestryJustified = targetChainlength < 0 ? Set.of(0L)
                    : justifiedOnAncestry(target.blockHash, targetChainlength, included,
                            currentInclusionTip(store, target.blockHash),
                            networkParameters.getSlotsPerEpoch(), store);
            justifiedOnTargetAncestry = ancestryJustified;
            long sourceEpoch = -1L;
            for (Long justifiedEpoch : ancestryJustified) {
                if (justifiedEpoch != null && justifiedEpoch < target.epoch && justifiedEpoch > sourceEpoch) {
                    sourceEpoch = justifiedEpoch;
                }
            }
            Sha256Hash sourceHash = sourceEpoch < 0 ? null : epochBoundaryHash(sourceEpoch,
                    target.blockHash, targetChainlength, networkParameters.getSlotsPerEpoch(), store);
            Checkpoint justifySource = sourceHash == null ? null : new Checkpoint(sourceHash, sourceEpoch);
            if (justifySource != null) {
                // A vote for the target counts if it came from ANY justified
                // source, so an advancing justified checkpoint cannot orphan
                // pending votes. Counting is per (validator, target-epoch):
                // later votes in newer epochs never erase this epoch's votes.
                BigInteger votedStake = votedStakeFor(target, null, store, included);
                if (log.isDebugEnabled()) {
                    log.debug("Justification diagnostics: targetEpoch={} sourceEpoch={} "
                            + "ancestryJustified={} votedStake={}/{} need={} voteSources={}",
                            epoch, sourceEpoch, new java.util.TreeSet<>(ancestryJustified),
                            votedStake, totalStake, twoThirds,
                            voteSourceDistribution(included, epoch));
                }
                if (isSupermajority(votedStake, totalStake)
                        && canSwitchJustification(target, justifySource, store)) {
                    if (!checkpointStillCounted(target, epoch, countedBlockHash)) {
                        log.warn("Checkpoint epoch={} was re-rooted while counting (counted {}, now {}); "
                                + "dropping this evaluation and retrying on the next pass",
                                epoch, countedBlockHash, target.blockHash);
                        return;
                    }
                    target.justified = true;
                    if (!persistCheckpoint(target, store)) {
                        // FIN-N9: never leave the in-memory flag set when the
                        // durable checkpoint write failed; the next pass retries.
                        target.justified = false;
                        return;
                    }
                    log.info("Checkpoint justified: epoch={}, block={}, votedStake={}/{}",
                            epoch, target.blockHash, votedStake, totalStake);
                } else {
                    log.debug("Checkpoint not justified: epoch={}, block={}, votedStake={}/{} (need {})",
                            epoch, target.blockHash, votedStake, totalStake, twoThirds);
                }
            }
        }

		// C-3 (Casper FFG): a supermajority link source->target FINALIZES THE
		// SOURCE and justifies the target. The old code also finalized the
		// target immediately, one epoch ahead of the certificate. The target
		// finalizes only when a later link from it is justified.
		if (justifiedOnTargetAncestry == null) {
			justifiedOnTargetAncestry = targetChainlengthForAncestry < 0 ? Set.of(0L)
					: justifiedOnAncestry(target.blockHash, targetChainlengthForAncestry, included,
							currentInclusionTip(store, target.blockHash),
							networkParameters.getSlotsPerEpoch(), store);
		}
		if (log.isDebugEnabled() && target.justified && parent != null && !parent.finalized) {
			log.debug("Finalization diagnostics: targetEpoch={} parentEpoch={} parentJustified={} "
					+ "parentOnTargetAncestry={} voteSources={}",
					epoch, parent.epoch, parent.justified,
					justifiedOnTargetAncestry.contains(parent.epoch),
					voteSourceDistribution(included, epoch));
		}
		if (target.justified && parent != null && !parent.finalized
				&& justifiedOnTargetAncestry.contains(parent.epoch)) {
			BigInteger link = votedStakeFor(target, parent.blockHash, store, included);
			if (log.isDebugEnabled()) {
				log.debug("Finalization link: targetEpoch={} parentEpoch={} parentBlock={} "
						+ "linkWeight={}/{} voteSources={}",
						epoch, parent.epoch, parent.blockHash, link, totalStake,
						voteSourceDistribution(included, epoch));
			}
			if (isSupermajority(link, totalStake)) {
				if (!checkpointStillCounted(target, epoch, countedBlockHash)
						|| !checkpointStillCounted(parent, parent.epoch, countedParentHash)) {
					log.warn("Checkpoint epoch={} or its parent was re-rooted while counting the "
							+ "consecutive-epoch link; dropping this evaluation", epoch);
					return;
				}
				parent.finalized = true;
				if (!persistCheckpoint(parent, store)) {
					// FIN-N9: roll the in-memory flag back with the failed write.
					parent.finalized = false;
					return;
				}
				log.info("Checkpoint FINALIZED via consecutive-epoch link: epoch={}, block={}",
						parent.epoch, parent.blockHash);
				pruneEpochVotes(parent.epoch, store);
			}
		}
	}

	/**
	 * C1 diagnostic (review: consensus critic): only reads the in-memory
	 * inclusion map to describe the vote-source distribution for one target
	 * epoch. Never mutates state; used exclusively behind debug logging so a
	 * stalled finality run can be diagnosed from node logs.
	 */
	static String voteSourceDistribution(Map<String, AttestationData> included, long targetEpoch) {
		if (included == null || included.isEmpty()) {
			return "{}";
		}
		java.util.Map<Long, Integer> counts = new java.util.TreeMap<>();
		for (AttestationData att : included.values()) {
			if (att != null && att.getTargetEpoch() == targetEpoch) {
				counts.merge(att.getSourceEpoch(), 1, Integer::sum);
			}
		}
		return counts.toString();
	}

    /**
     * H-9: true only when the checkpoint object/hash that was COUNTED is still
     * the one that would be committed. A cached checkpoint is re-rooted in
     * place by {@link #repairStaleCheckpoint} and the map can be swept by
     * {@link #invalidateCheckpointsFrom}, so the hash is captured before the
     * vote sums and re-checked immediately before justification/finalization.
     */
    static boolean checkpointStillCounted(Checkpoint cp, long epoch, Sha256Hash countedHash) {
        return cp != null && countedHash != null && cp.epoch == epoch
                && countedHash.equals(cp.blockHash);
    }

    private boolean persistCheckpoint(Checkpoint cp, BlockStoreInterface store) {
        String val = cp.blockHash.toString() + "," + cp.justified + "," + cp.finalized;
        if (store != null) {
            try {
                // M-2: this is an autocommit write after the confirm batch. If
                // the caller still owns the chain lock and it was lost, refuse
                // the write instead of letting a stale owner advance finality.
                net.bigtai.store.BlockStoreService.assertChainLockStillHeldForWrite(store);
                store.savePosState("casper", "ckpt_" + cp.epoch, val.getBytes(StandardCharsets.UTF_8));
                if (cp.finalized && cp.blockHash != null) {
                    persistFinalizedSelectionSeed(cp, store);
                }
                return true;
            } catch (Exception e) {
                log.warn("Failed to persist checkpoint epoch={} block={}",
                        cp.epoch, cp.blockHash, e);
                return false;
            }
        }
        // Store is only null during ensureCheckpoint creation; persist lazily
        // at the next store-bearing call (finalizeCheckpoint/processEpoch).
        log.debug("Checkpoint {} created (persist deferred)", cp.epoch);
        return true;
    }

    /**
     * Persists the FINALIZED checkpoint's block hash as the proposer-election
     * seed ({@code randao/fseed}, with its epoch in {@code randao/fsep}). Every
     * node finalizes the same checkpoint, so the seed is identical mesh-wide and
     * election no longer depends on the local tip — see
     * {@link net.bigtai.server.service.RandaoService#selectionMixForSlot}.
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
        synchronized (checkpointLock) {
            invalidateCheckpointsFromLocked(epoch, store);
        }
    }

    private void invalidateCheckpointsFromLocked(long epoch, BlockStoreInterface store) {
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
     * Stake that has attested the target checkpoint, counted from the ON-CHAIN
     * embedded attestations. When {@code requiredSource} is null the vote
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
        Map<String, AttestationData> inc = included != null ? included
                : includedAttestations(store, networkParameters.getSlotsPerEpoch());
        return votedStakeFromChain(target, requiredSource, store, inc);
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
    // F-09 (review K12): the memo is also scoped to the STORE it was computed
    // from. Two Spring contexts sharing one JVM (or two chains in a test) can
    // both sit on the same tip hash — genesis especially — and the old cache
    // would then answer one store's walk from the other's chain data.
    private static volatile BlockStoreInterface includedCacheStore;
    private static volatile Map<String, AttestationData> includedCache = new java.util.LinkedHashMap<>();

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
            // C-5: the confirmed tip could not be read; do not fall back to a
            // second walk that would report a different (partial) failure mode.
            throw new TransientCheckException("confirmed tip read failed", e);
        }
        if (tip == null) {
            return new IncludedVotes();
        }
        Map<String, AttestationData> cached = includedCache;
        if (store == includedCacheStore && tip.equals(includedCacheTip)
                && includedCacheLookback == slotsPerEpoch && cached != null) {
            // The cache is shared process-wide: return a copy so a caller can
            // never mutate the memoized chain view.
            if (cached instanceof IncludedVotes iv) {
                return iv.copy();
            }
            return new java.util.LinkedHashMap<>(cached);
        }
        Map<String, AttestationData> fresh = collectIncludedAttestations(store, slotsPerEpoch);
        synchronized (INCLUDED_CACHE_LOCK) {
            includedCacheTip = tip;
            includedCacheLookback = slotsPerEpoch;
            includedCacheStore = store;
            includedCache = fresh;
        }
        if (fresh instanceof IncludedVotes iv) {
            return iv.copy();
        }
        return new java.util.LinkedHashMap<>(fresh);
    }

    /**
     * The latest ON-CHAIN embedded attestation per (validator, target-epoch),
     * walked from the confirmed tip back through the reward chain. This is the
     * deterministic inclusion set every node derives identically from the
     * confirmed chain — the source of truth for justification.
     */
    static Map<String, AttestationData> collectIncludedAttestations(BlockStoreInterface store, long slotsPerEpoch) {
        IncludedVotes latest = new IncludedVotes();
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
                if (b == null) {
                    // C-5/R5/R8: a missing row in the MIDDLE of the walk is not
                    // the end of the window — it is chain data this node has not
                    // replayed yet. A pruned boundary, or a hash that is not
                    // confirmed on this node at all (we have walked past the
                    // confirmed ancestry), is a legitimate stop; a hole in the
                    // CONFIRMED ancestry must not be treated as "no more
                    // attestations", because the partial set would then be
                    // cached and used for finality and the reward split.
                    if (store.isBlockPruned(cursor)
                            || !CanonicalConfirmation.isConfirmed(cursor, store)) {
                        break;
                    }
                    throw new TransientCheckException(
                            "included-attestation walk is missing confirmed block " + cursor);
                }
                if (b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    break;
                }
                net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                        .parseChecked(b.getTransactions().get(0).getData());
                long embeddingCl = ri.getChainlength();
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
                    latest.record(att, embeddingCl, cursor);
                }
                cursor = ri.getPrevRewardHash();
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // Never return a partially walked set: every consumer treats the
            // result as the complete chain view for the confirmed tip.
            throw new TransientCheckException("included-attestation walk failed", e);
        }
        return latest;
    }

    /** The attestations embedded in a beacon's SlotData, or empty. */
    static List<AttestationData> embeddedAttestationsOf(Block b) {
        return signatureValid(rawEmbeddedAttestationsOf(b));
    }

    /** The raw embedded attestations, BEFORE any signature verification. */
    static List<AttestationData> rawEmbeddedAttestationsOf(Block b) {
        if (b == null || b.getTransactions() == null) {
            return List.of();
        }
        for (Transaction tx : b.getTransactions()) {
            if (net.bigtai.core.SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
                try {
                    net.bigtai.core.SlotData sd = net.bigtai.core.SlotDataCodec.decode(tx);
                    if (sd != null && sd.getAttestations() != null) {
                        return sd.getAttestations();
                    }
                } catch (net.bigtai.core.PubkeyLookupException e) {
                    // VAL-4: a failed key lookup is missing state. Returning
                    // empty dropped this beacon's votes from justification and
                    // fork choice on this node only.
                    throw new TransientCheckException("embedded attestation key lookup failed", e);
                } catch (Exception e) {
                    return List.of();
                }
            }
        }
        return List.of();
    }

    /**
     * Signature-verdict cache for embedded votes, keyed by message hash. Embedded
     * attestations are proposer-supplied content: without this gate a
     * Byzantine proposer could fabricate OTHER validators' votes inside its
     * own beacon and forge majority weight for its fork — poisoning GHOST,
     * justification and reconciliation alike. Verdicts are immutable per
     * attestation content, so caching is safe; the cache bounds the signature cost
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
            NetworkParameters policy = attestationPolicy;
            if (policy == null) {
                continue; // no chain parameters: cannot verify a chain-bound signature
            }
            Sha256Hash key = att.verdictKey(policy);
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

    private static long chainlengthOfInclusionTip(Sha256Hash tipHash, BlockStoreInterface store) {
        if (tipHash == null || store == null) {
            return -1L;
        }
        try {
            long cl = store.getRewardChainLength(tipHash);
            if (cl >= 0) {
                return cl;
            }
        } catch (Exception e) {
            throw new TransientCheckException(
                    "inclusion tip chainlength is not readable at " + tipHash, e);
        }
        Block b = null;
        try {
            b = store.get(tipHash);
        } catch (Exception e) {
            throw new TransientCheckException(
                    "inclusion tip block is not readable at " + tipHash, e);
        }
        if (b != null) {
            long cl = chainlengthOfBlock(b, store);
            if (cl >= 0) {
                return cl;
            }
            if (b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return 0L;
            }
        }
        BranchFacts.BeaconFact fact = BranchFacts.read(tipHash, store);
        if (fact != null) {
            return fact.chainlength();
        }
        return -1L;
    }

    private BigInteger votedStakeFromChain(Checkpoint target, Sha256Hash requiredSource,
            BlockStoreInterface store, Map<String, AttestationData> included) throws Exception {
        // Stake is counted only for validators active at the TARGET epoch: a
        // deposit still in its activation-delay window has zero weight.
        List<StakeRecord> validators = checkpointStakeSet(store, target.epoch, target.blockHash);
        Map<String, BigInteger> stakeByPubkey = new HashMap<>();
        for (StakeRecord v : validators) {
            stakeByPubkey.put(Utils.HEX.encode(v.getPubkey()), StakeService.effectiveBalance(v));
        }
        IncludedVotes votes = materialized(included);
        // Consume the SAME materialized fold as finality/leak/voters: first
        // valid copy at its branch position, canonical checkpoints, justified
        // source. There is no second reconstruction path.
        Block targetBlock = store.get(target.blockHash);
        long targetChainlength = targetBlock == null ? -1L : chainlengthOfBlock(targetBlock, store);
        long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
        // Same branch-local justified fold as finality/leak/voters (persisted
        // justification seeds, canonical boundaries, first-valid-copy). The
        // fold is rooted at the inclusion tip, which carries the votes for the
        // target epoch; using the epoch boundary itself would stop below them.
        Sha256Hash inclusionTip = currentInclusionTip(store, target.blockHash);
        long inclusionChainlength = chainlengthOfInclusionTip(inclusionTip, store);
        if (inclusionChainlength < 0) {
            for (VoteCopy copy : votes.copies) {
                if (copy != null && copy.embeddingChainlength > inclusionChainlength) {
                    inclusionChainlength = copy.embeddingChainlength;
                }
            }
        }
        if (inclusionChainlength < 0) {
            inclusionChainlength = targetChainlength;
        }
        VoteFoldResult fold = voteFoldOnAncestry(inclusionTip, inclusionChainlength, votes,
                inclusionTip, slotsPerEpoch, store, null, target.epoch, networkParameters);
        BigInteger voted = BigInteger.ZERO;
        for (Map.Entry<String, AttestationData> entry : fold.chosen(target.epoch).entrySet()) {
            AttestationData att = entry.getValue();
            if (att == null || att.getTargetCheckpoint() == null
                    || !att.getTargetCheckpoint().equals(target.blockHash)) {
                continue;
            }
            if (requiredSource != null && !requiredSource.equals(att.getSourceCheckpoint())) {
                continue;
            }
            BigInteger weight = stakeByPubkey.getOrDefault(entry.getKey(), BigInteger.ZERO);
            if (weight.signum() > 0) {
                voted = voted.add(weight);
            }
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
        return isCountableJustificationSource(target, source, -1L, store);
    }

    /**
     * K3/C3 (2026-12-05 review): the source must be the CANONICAL epoch boundary
     * for its declared epoch on the TARGET's ancestry. The old rule accepted any
     * ancestor, or any hash this node happened to have justified in its local
     * checkpoint map — both are node-local choices, and the local-map shortcut
     * let a source justify a target it does not actually bind to.
     *
     * <p>The walk starts at the target and stops at the first block whose chain
     * epoch is at or below the source epoch: that block is the boundary for the
     * epoch. It must BE the declared source.
     */
    boolean isCountableJustificationSource(Checkpoint target, Sha256Hash source,
            long sourceEpoch, BlockStoreInterface store) {
        if (source == null || target == null || target.blockHash == null || sourceEpoch < 0) {
            return false;
        }
        Block targetBlock;
        try {
            targetBlock = store.get(target.blockHash);
        } catch (Exception e) {
            return false;
        }
        if (targetBlock == null) {
            return false;
        }
        long targetChainlength = chainlengthOfBlock(targetBlock, store);
        if (targetChainlength < 0) {
            return false;
        }
        long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
        // C4 (latest review): no local-checkpoint top-up. All three counters
        // must use exactly `justifiedOnAncestry` on the target, or they can
        // disagree about the same chain.
        Set<Long> justified = justifiedOnAncestry(target.blockHash, targetChainlength,
                includedAttestationsFrom(target.blockHash, store, slotsPerEpoch),
                target.blockHash, slotsPerEpoch, store);
        if (!justified.contains(sourceEpoch)) {
            return false;
        }
        Sha256Hash boundary = epochBoundaryHash(sourceEpoch, target.blockHash, targetChainlength,
                slotsPerEpoch, store);
        return boundary != null && boundary.equals(source)
                && sourceEpochMatches(sourceEpoch, chainEpochOfCheckpoint(source, store));
    }

    private boolean isJustifiedCheckpointHash(Sha256Hash hash) {
        for (Checkpoint cp : checkpoints.values()) {
            if (cp.justified && hash.equals(cp.blockHash)) {
                return true;
            }
        }
        return false;
    }

    /**
     * C-2: the chain epoch of a checkpoint block, or {@code -1} when this node
     * cannot read it (the vote is then not counted, never guessed).
     */
    private long chainEpochOfCheckpoint(Sha256Hash hash, BlockStoreInterface store) {
        if (hash == null || store == null) {
            return -1L;
        }
        try {
            Block block = store.get(hash);
            if (block == null) {
                return -1L;
            }
            return net.bigtai.server.service.SlotService.chainEpochOfAnchor(block, store,
                    networkParameters.getSlotsPerEpoch());
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // FIN-N6: a read failure is not a bogus source. Defer the pass
            // rather than silently dropping the vote from the 2/3 sum. A
            // genuinely absent block still returns -1 above and is dropped.
            throw new net.bigtai.server.data.TransientCheckException(
                    "checkpoint block is not readable: " + hash, e);
        }
    }

    /** C-2: a declared source epoch must equal the source block's chain epoch. */
    static boolean sourceEpochMatches(long declared, long actual) {
        // K3/A2 (2026-12-04 review): an unreadable source block is NOT evidence
        // that the declared source is correct. A vote whose source this node
        // cannot place on its chain is not counted; the next pass re-reads it.
        return actual >= 0 && declared == actual;
    }
}
