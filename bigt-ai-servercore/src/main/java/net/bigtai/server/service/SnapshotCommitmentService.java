package net.bigtai.server.service;

import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.store.SnapshotComputation;
import net.bigtai.store.SnapshotRootCache;
import net.bigtai.store.SnapshotStateRowSource;
import net.bigtai.store.SnapfloorState;
import net.bigtai.store.VerifiedFloorBaseline;

/**
 * R4/R12/R13 epoch-boundary snapshot commitment production.
 *
 * <p>The service selects the committed snapshot checkpoint {@code C} strictly
 * below the beacon's chain epoch from the beacon's own reward ancestry, derives
 * the deterministic snapshot body at {@code C} through
 * {@link SnapshotComputation} and returns
 * {@code SHA256("BIGT-FSS-COMMIT-V1" || snapshotBodyHash)}. It is the single
 * production and validation path, so proposer and verifier compute the same
 * commitment by construction.</p>
 *
 * <p>Configured-chain gate: an all-zero {@code moduleSetAuthorityPubkey} is
 * the pre-protocol default and every method returns {@link Sha256Hash#ZERO_HASH}
 * without touching the provider. Existing unconfigured chains and tests keep
 * their zero-commitment behaviour.</p>
 *
 * <p>Failure semantics (R5): missing/unreadable retained slot/floor metadata,
 * incomplete/unreadable ancestry, absent snapshot state and provider deferrals
 * raise {@link TransientCheckException} (defer/retry), never a fabricated
 * value. A wrong nonzero commitment is rejected by the caller, never deferred
 * here.</p>
 */
@Component
public class SnapshotCommitmentService {

    private static final Logger log = LoggerFactory.getLogger(SnapshotCommitmentService.class);

    private static final int CACHE_MAX_ENTRIES = 64;

    /** Derives the snapshot body commitment at the selected checkpoint C. */
    @FunctionalInterface
    public interface CommitmentProvider {
        /**
         * @param witness the reward-ancestry witness the selector used to
         *        resolve {@code checkpoint} as the canonical boundary of
         *        {@code epoch}; required when {@code epoch} is a missed-slot
         *        boundary (may be {@code null} for an exact chainlength boundary)
         */
        byte[] snapshotCommitment(BlockStoreInterface store, NetworkParameters params,
                Sha256Hash checkpoint, long chainlength, long slot, long epoch,
                SnapshotSelector.Witness witness) throws Exception;

        /**
         * Era-aware commitment derivation. The configured era is part of the
         * snapshot body identity and cache key; a provider that does not
         * override this fails closed when a non-default era is configured
         * rather than silently computing an era-0 commitment.
         */
        default byte[] snapshotCommitment(BlockStoreInterface store, NetworkParameters params,
                Sha256Hash checkpoint, long chainlength, long slot, long epoch,
                SnapshotSelector.Witness witness, long eraId) throws Exception {
            if (eraId != 0L) {
                throw new TransientCheckException(
                        "snapshot commitment provider cannot compute era " + eraId);
            }
            return snapshotCommitment(store, params, checkpoint, chainlength, slot, epoch,
                    witness);
        }
    }

    /** Resolves a finalized checkpoint anchor on an ancestry. */
    @FunctionalInterface
    public interface AncestryProvider {
        /**
         * Latest finalized checkpoint with epoch {@code <= maxEpoch} on the
         * ancestry of {@code tipHash}, or null before the first finalized epoch.
         * Missing/incomplete ancestry must throw a defer exception.
         */
        SnapshotSelector.Anchor finalizedAtOrBelow(BlockStoreInterface store,
                NetworkParameters params, Sha256Hash tipHash, long tipChainlength,
                long maxEpoch);
    }

    /**
     * Selects the committed checkpoint for a beacon. Exactly one of
     * {@code rewardParentHash} (candidate path: a newly proposed/validated
     * beacon not yet in the store) or a stored {@code beaconHash} identifies
     * the ancestry.
     */
    @FunctionalInterface
    public interface Selector {
        SnapshotSelector.Selection select(BlockStoreInterface store, NetworkParameters params,
                Sha256Hash beaconHash, long beaconChainlength, long validatedBeaconSlot,
                Sha256Hash rewardParentHash);
    }

    private final CommitmentProvider provider;
    private final Selector selector;
    /** Configured snapshot era (defaults to the runtime settings, else era 0). */
    private volatile long expectedEraId = 0L;
    private volatile boolean expectedEraIdExplicit;
    private final Map<String, byte[]> cache = new LinkedHashMap<>(16, 0.75f, true) {
        private static final long serialVersionUID = 1L;

        @Override
        protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
            return size() > CACHE_MAX_ENTRIES;
        }
    };

    public SnapshotCommitmentService() {
        this.provider = new CommitmentProvider() {
            @Override
            public byte[] snapshotCommitment(BlockStoreInterface store, NetworkParameters params,
                    Sha256Hash checkpoint, long chainlength, long slot, long epoch,
                    SnapshotSelector.Witness witness) throws Exception {
                return SnapshotRootCache.shared().snapshotCommitment(store, params, checkpoint,
                        chainlength, slot, epoch, witness, 0L);
            }

            @Override
            public byte[] snapshotCommitment(BlockStoreInterface store, NetworkParameters params,
                    Sha256Hash checkpoint, long chainlength, long slot, long epoch,
                    SnapshotSelector.Witness witness, long eraId) throws Exception {
                return SnapshotRootCache.shared().snapshotCommitment(store, params, checkpoint,
                        chainlength, slot, epoch, witness, eraId);
            }
        };
        this.selector = defaultSelector(
                defaultAncestryProvider(() -> this.expectedEraId),
                () -> this.expectedEraId);
    }

    public SnapshotCommitmentService(CommitmentProvider provider, Selector selector) {
        this(provider, selector, null);
    }

    /** Service with an explicit configured snapshot era. */
    public SnapshotCommitmentService(CommitmentProvider provider, Selector selector,
            Long expectedEraId) {
        if (provider == null || selector == null) {
            throw new IllegalArgumentException("provider and selector are required");
        }
        this.provider = provider;
        this.selector = selector;
        if (expectedEraId != null) {
            setExpectedEraId(expectedEraId);
        }
    }

    /** Spring-configured snapshot runtime settings (era/schema/rule). */
    @Autowired(required = false)
    public void setRuntimeSettings(SnapshotRuntimeSettings settings) {
        if (settings != null && !expectedEraIdExplicit) {
            setExpectedEraId(settings.getEraId());
        }
    }

    /** Sets the configured snapshot era used for commitment computation and caching. */
    public void setExpectedEraId(long eraId) {
        if (eraId < 0L) {
            throw new IllegalArgumentException("eraId must be >= 0");
        }
        this.expectedEraId = eraId;
        this.expectedEraIdExplicit = true;
    }

    /** The configured snapshot era this service computes commitments for. */
    public long expectedEraId() {
        return expectedEraId;
    }

    // ------------------------------------------------------------------
    // Public production/validation entry points
    // ------------------------------------------------------------------

    /**
     * Expected commitment for a newly proposed/validated beacon: epoch-start
     * is decided from the validated SlotData slot (falling back to the retained
     * {@code blocks.slot} when a stored row exists), and finalized ancestry is
     * read on the beacon's reward ancestry below the candidate. The candidate's
     * own not-yet-stored hash is never used.
     */
    public Sha256Hash expectedCommitmentForCandidate(BlockStoreInterface store,
            NetworkParameters params, long validatedBeaconSlot, long beaconChainlength,
            Sha256Hash rewardParentHash) {
        if (params == null) {
            throw new IllegalArgumentException("network parameters are required");
        }
        if (!params.isModuleSetAuthorityPubkeyConfigured()) {
            return Sha256Hash.ZERO_HASH;
        }
        SnapshotSelector.Selection selection;
        try {
            selection = selector.select(store, params, null, beaconChainlength,
                    validatedBeaconSlot, rewardParentHash);
        } catch (SnapshotSelector.DeferredSelectionException e) {
            throw new TransientCheckException(
                    "snapshot checkpoint selection deferred: " + e.getMessage(), e);
        }
        if (selection == null) {
            return Sha256Hash.ZERO_HASH;
        }
        return Sha256Hash.wrap(commitmentForSelection(store, params, selection));
    }

    /**
     * Expected commitment for a stored/persisted beacon identified by hash and
     * reward chainlength (retained {@code blocks.slot} or {@code snapfloor/floor}
     * supplies the checkpoint slot).
     */
    public Sha256Hash expectedCommitmentForStored(BlockStoreInterface store,
            NetworkParameters params, Sha256Hash beaconHash, long beaconChainlength,
            long validatedBeaconSlot) {
        if (params == null) {
            throw new IllegalArgumentException("network parameters are required");
        }
        if (!params.isModuleSetAuthorityPubkeyConfigured()) {
            return Sha256Hash.ZERO_HASH;
        }
        SnapshotSelector.Selection selection;
        try {
            selection = selector.select(store, params, beaconHash, beaconChainlength,
                    validatedBeaconSlot, null);
        } catch (SnapshotSelector.DeferredSelectionException e) {
            throw new TransientCheckException(
                    "snapshot checkpoint selection deferred: " + e.getMessage(), e);
        }
        if (selection == null) {
            return Sha256Hash.ZERO_HASH;
        }
        return Sha256Hash.wrap(commitmentForSelection(store, params, selection));
    }

    /** Clears the per-checkpoint commitment cache (tests/restarts). */
    public synchronized void clearCache() {
        cache.clear();
    }

    // ------------------------------------------------------------------
    // Commitment cache + provider
    // ------------------------------------------------------------------

    private synchronized byte[] cached(String key) {
        byte[] hit = cache.get(key);
        return hit == null ? null : hit.clone();
    }

    private synchronized void remember(String key, byte[] value) {
        cache.put(key, value.clone());
    }

    private byte[] commitmentForSelection(BlockStoreInterface store, NetworkParameters params,
            SnapshotSelector.Selection selection) {
        if (selection.checkpointHash() == null || selection.checkpointHash().length != 32
                || selection.chainlength() < 0 || selection.slot() < 0
                || selection.epoch() < 0) {
            throw new TransientCheckException(
                    "snapshot checkpoint selection is incomplete: " + selection);
        }
        String key = cacheKey(params, selection, expectedEraId);
        byte[] cached = cached(key);
        if (cached != null) {
            return cached;
        }
        byte[] computed;
        try {
            computed = provider.snapshotCommitment(store, params,
                    Sha256Hash.wrap(selection.checkpointHash()), selection.chainlength(),
                    selection.slot(), selection.epoch(), selection.witness(), expectedEraId);
        } catch (TransientCheckException e) {
            throw e;
        } catch (SnapshotSelector.DeferredSelectionException e) {
            throw new TransientCheckException(
                    "snapshot commitment deferred: " + e.getMessage(), e);
        } catch (SnapshotSelector.InvalidSelectionException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "snapshot commitment state unavailable at checkpoint "
                            + Sha256Hash.wrap(selection.checkpointHash()), e);
        }
        if (computed == null || computed.length != 32 || allZero(computed)) {
            throw new TransientCheckException(
                    "snapshot provider produced no usable commitment at checkpoint "
                            + Sha256Hash.wrap(selection.checkpointHash()));
        }
        remember(key, computed);
        return computed.clone();
    }

    private static String cacheKey(NetworkParameters params, SnapshotSelector.Selection s,
            long eraId) {
        return Utils.HEX.encode(params.consensusDigest()) + "|"
                + Utils.HEX.encode(s.checkpointHash()) + "|" + s.chainlength() + "|"
                + s.slot() + "|" + s.epoch() + "|" + eraId;
    }

    /**
     * Default production provider: computes the real state-at-C body through
     * {@link SnapshotComputation} against a PostgreSQL row source. A non-
     * PostgreSQL store, unreadable state or absent genesis defers.
     */
    public static byte[] computePostgreSqlSnapshotCommitment(BlockStoreInterface store,
            NetworkParameters params, Sha256Hash checkpoint, long chainlength, long slot,
            long epoch) throws Exception {
        return computePostgreSqlSnapshotCommitment(store, params, checkpoint, chainlength, slot,
                epoch, null);
    }

    /**
     * Same provider with the reward-ancestry {@code witness} that proves a
     * missed-slot logical checkpoint epoch boundary.
     */
    public static byte[] computePostgreSqlSnapshotCommitment(BlockStoreInterface store,
            NetworkParameters params, Sha256Hash checkpoint, long chainlength, long slot,
            long epoch, SnapshotSelector.Witness witness) throws Exception {
        return computePostgreSqlSnapshotCommitment(store, params, checkpoint, chainlength, slot,
                epoch, witness, 0L);
    }

    /**
     * Same provider with the explicitly configured snapshot era; the era is
     * part of the snapshot body identity and must be threaded into the
     * computation rather than assumed to be 0.
     */
    public static byte[] computePostgreSqlSnapshotCommitment(BlockStoreInterface store,
            NetworkParameters params, Sha256Hash checkpoint, long chainlength, long slot,
            long epoch, SnapshotSelector.Witness witness, long eraId) throws Exception {
        if (!(store instanceof PostgreSQLFullBlockStore pg)) {
            throw new TransientCheckException(
                    "snapshot commitment requires a PostgreSQLFullBlockStore state source");
        }
        if (eraId < 0L) {
            throw new IllegalArgumentException("eraId must be >= 0");
        }
        byte[] genesisHash = resolveGenesisHash(pg, params);
        if (genesisHash == null || genesisHash.length != 32) {
            throw new TransientCheckException("genesis hash unavailable for snapshot commitment");
        }
        try {
            SnapshotComputation.Result result = SnapshotComputation.compute(pg, params,
                    checkpoint, eraId, genesisHash, SnapshotFloor.FLOOR_SOURCE_LOCAL, epoch,
                    witness);
            byte[] commitment = result.body().body().snapshotCommitment();
            if (commitment == null || commitment.length != 32 || allZero(commitment)) {
                throw new TransientCheckException(
                        "snapshot body produced a zero commitment at " + checkpoint);
            }
            return commitment;
        } catch (TransientCheckException e) {
            throw e;
        } catch (BlockStoreException e) {
            throw new TransientCheckException(
                    "snapshot state is not readable at " + checkpoint, e);
        } catch (SnapshotStateRowSource.RowSourceException e) {
            throw new TransientCheckException(
                    "snapshot state row source failed at " + checkpoint, e);
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new TransientCheckException(
                    "snapshot computation deferred at " + checkpoint, e);
        }
    }

    private static byte[] resolveGenesisHash(BlockStoreInterface store, NetworkParameters params)
            throws BlockStoreException {
        TXReward genesisReward = store.getRewardConfirmedAtHeight(0);
        if (genesisReward != null && genesisReward.getBlockHash() != null) {
            return genesisReward.getBlockHash().getBytes();
        }
        if (params == null) {
            return null;
        }
        return UtilGeneseBlock.createGenesis(params).getHash().getBytes();
    }

    // ------------------------------------------------------------------
    // R4 selector (default implementation)
    // ------------------------------------------------------------------

    /** Default R4 selector: retained-slot epoch-start + strict-below-epoch anchor. */
    public static Selector defaultSelector(AncestryProvider ancestry) {
        return defaultSelector(ancestry, () -> 0L);
    }

    /** Era-aware default selector (retained slots bind the configured era). */
    public static Selector defaultSelector(AncestryProvider ancestry,
            java.util.function.LongSupplier expectedEra) {
        if (ancestry == null) {
            throw new IllegalArgumentException("ancestry provider is required");
        }
        if (expectedEra == null) {
            throw new IllegalArgumentException("expected era supplier is required");
        }
        return (store, params, beaconHash, beaconChainlength, validatedBeaconSlot,
                rewardParentHash) -> {
            if (params == null || store == null) {
                throw new SnapshotSelector.DeferredSelectionException(
                        "store and parameters are required for snapshot selection");
            }
            long slots = params.getSlotsPerEpoch();
            if (slots <= 0) {
                throw new SnapshotSelector.InvalidSelectionException(
                        "slotsPerEpoch must be positive");
            }
            long retained = -1L;
            if (beaconHash != null) {
                Long retainedSlot = retainedSlotOrNull(store, beaconHash,
                        expectedEra.getAsLong());
                if (retainedSlot != null) {
                    retained = retainedSlot;
                }
            }
            long beaconSlot = retained >= 0 ? retained : validatedBeaconSlot;
            if (beaconSlot < 0) {
                throw new SnapshotSelector.DeferredSelectionException(
                        "missing retained/validated beacon slot");
            }
            if (!SnapshotSelector.isEpochStart(beaconSlot, slots)) {
                return null;
            }
            if (beaconChainlength < 0) {
                throw new SnapshotSelector.DeferredSelectionException(
                        "missing beacon chainlength");
            }
            long epoch = beaconChainlength / slots;
            if (epoch <= 0) {
                return null; // epoch 0 is the shared floor, not a finalized checkpoint
            }
            // R4 single rule for candidate and stored beacons: the committed
            // checkpoint is the latest finalized checkpoint strictly below the
            // beacon's chain epoch e = chainlength / slotsPerEpoch. Both paths
            // use the same inclusive upper bound e - 1, so an exact-boundary
            // beacon and its stored counterpart select the same checkpoint.
            long maxFinalizedEpoch = epoch - 1;
            if (maxFinalizedEpoch < 1) {
                return null;
            }
            Sha256Hash ancestryTip;
            if (rewardParentHash != null) {
                ancestryTip = rewardParentHash;
            } else if (beaconHash != null) {
                ancestryTip = beaconHash;
            } else {
                throw new SnapshotSelector.DeferredSelectionException(
                        "beacon ancestry anchor is unavailable");
            }
            // Candidate path: ancestryTip is the stored reward parent, whose
            // chain-state chainlength is NOT the candidate's declared
            // chainlength (an honest candidate is one above its parent). The
            // ancestry read and the missed-slot witness must both use the
            // tip's real chain state; a witness whose claimed chainlength
            // disagrees with the parent's actual chainlength is refused by
            // CasperService.witnessedEpochBoundaryHash.
            long ancestryTipChainlength = beaconChainlength;
            if (rewardParentHash != null) {
                ancestryTipChainlength = rewardParentChainlength(store, rewardParentHash);
            }
            SnapshotSelector.Anchor anchor = ancestry.finalizedAtOrBelow(store, params,
                    ancestryTip, ancestryTipChainlength, maxFinalizedEpoch);
            return toSelection(anchor, epoch, ancestryTip, ancestryTipChainlength, slots);
        };
    }

    /**
     * Canonical chain-state chainlength of the reward parent named by a
     * candidate beacon. Missing/unreadable parent state defers rather than
     * fabricating a witness.
     */
    private static long rewardParentChainlength(BlockStoreInterface store,
            Sha256Hash parentHash) {
        long chainlength;
        try {
            chainlength = CanonicalConfirmation.rewardChainlengthOf(parentHash, store);
        } catch (TransientCheckException e) {
            throw new SnapshotSelector.DeferredSelectionException(
                    "reward parent chainlength is unreadable at " + parentHash + ": "
                            + e.getMessage());
        } catch (RuntimeException e) {
            throw new SnapshotSelector.DeferredSelectionException(
                    "reward parent chainlength is unreadable at " + parentHash + ": "
                            + e.getMessage());
        }
        if (chainlength < 0) {
            throw new SnapshotSelector.DeferredSelectionException(
                    "reward parent chainlength is unavailable at " + parentHash);
        }
        return chainlength;
    }

    private static SnapshotSelector.Selection toSelection(SnapshotSelector.Anchor anchor,
            long beaconEpoch, Sha256Hash witnessHash, long witnessChainlength,
            long slotsPerEpoch) {
        if (anchor == null) {
            return null;
        }
        if (anchor.epoch() >= beaconEpoch) {
            throw new SnapshotSelector.DeferredSelectionException(
                    "finalized anchor epoch " + anchor.epoch()
                            + " is not below beacon epoch " + beaconEpoch);
        }
        if (anchor.slot() < 0) {
            throw new SnapshotSelector.DeferredSelectionException(
                    "checkpoint slot is not retained");
        }
        if (anchor.chainlength() < 0) {
            throw new SnapshotSelector.DeferredSelectionException(
                    "checkpoint chainlength is not retained");
        }
        SnapshotSelector.Witness witness = witnessForAnchor(anchor, witnessHash,
                witnessChainlength, slotsPerEpoch);
        return new SnapshotSelector.Selection(anchor.checkpointHash(), anchor.chainlength(),
                anchor.slot(), anchor.epoch(), witness);
    }

    /**
     * Builds the reward-ancestry witness for a selected checkpoint. The
     * witness tip (the stored beacon, or the candidate's reward parent) must
     * cross the checkpoint's own logical epoch boundary
     * ({@code anchor.epoch() * slotsPerEpoch}) and report its actual chain
     * state chainlength. A missed-slot boundary with a tip that does not cross
     * its boundary cannot be proven and defers; an exact/mid-epoch checkpoint
     * does not need a witness and gets {@code null} when the tip is
     * inconsistent with the boundary.
     */
    private static SnapshotSelector.Witness witnessForAnchor(SnapshotSelector.Anchor anchor,
            Sha256Hash witnessHash, long witnessChainlength, long slotsPerEpoch) {
        long boundary;
        try {
            boundary = Math.multiplyExact(anchor.epoch(), slotsPerEpoch);
        } catch (ArithmeticException overflow) {
            throw new SnapshotSelector.DeferredSelectionException(
                    "checkpoint epoch " + anchor.epoch() + " overflows its chainlength boundary");
        }
        if (witnessChainlength > boundary) {
            return new SnapshotSelector.Witness(witnessHash.getBytes(), witnessChainlength);
        }
        if (anchor.chainlength() < boundary) {
            throw new SnapshotSelector.DeferredSelectionException(
                    "reward-ancestry witness at chainlength " + witnessChainlength
                            + " does not cross the epoch " + anchor.epoch()
                            + " boundary at " + boundary);
        }
        return null;
    }

    /** Default ancestry reader backed by {@link CasperService} + retained slots. */
    public static AncestryProvider defaultAncestryProvider() {
        return defaultAncestryProvider(() -> 0L);
    }

    /** Era-aware default ancestry reader (retained slots bind the configured era). */
    public static AncestryProvider defaultAncestryProvider(
            java.util.function.LongSupplier expectedEra) {
        if (expectedEra == null) {
            throw new IllegalArgumentException("expected era supplier is required");
        }
        return (store, params, tipHash, tipChainlength, maxEpoch) -> {
            if (maxEpoch < 1) {
                return null;
            }
            long eraId = expectedEra.getAsLong();
            if (eraId < 0L) {
                throw new TransientCheckException(
                        "configured snapshot era " + eraId + " is invalid");
            }
            long slots = params.getSlotsPerEpoch();
            CasperService.ChainFinalityAnchor anchor;
            try {
                anchor = CasperService.finalizedAnchorOnAncestryBelow(tipHash, tipChainlength,
                        store, slots, maxEpoch + 1, eraId);
            } catch (TransientCheckException e) {
                throw e;
            } catch (RuntimeException e) {
                throw new TransientCheckException(
                        "finalized anchor below epoch " + maxEpoch + " is unreadable", e);
            }
            if (anchor == null) {
                return null;
            }
            Long slot = retainedSlotOrNull(store, anchor.blockHash(), eraId);
            if (slot == null || slot < 0) {
                throw new TransientCheckException(
                        "checkpoint slot is not retained for " + anchor.blockHash());
            }
            return new SnapshotSelector.Anchor(anchor.blockHash().getBytes(),
                    anchor.chainlength(), slot, anchor.epoch());
        };
    }

    /**
     * R4 retained checkpoint slot: the additive {@code blocks.slot} header
     * column first, else a verified {@code snapfloor/floor} record whose
     * checkpoint hash matches. Returns {@code null} when neither source exists;
     * unreadable/corrupt metadata defers with {@link TransientCheckException}.
     * Never decodes a prunable block body.
     */
    public static Long retainedSlotOrNull(BlockStoreInterface store, Sha256Hash blockHash) {
        return retainedSlotOrNull(store, blockHash, 0L);
    }

    /** Era-aware retained slot resolution; the persisted floor must match the configured era. */
    public static Long retainedSlotOrNull(BlockStoreInterface store, Sha256Hash blockHash,
            long expectedEraId) {
        if (store == null || blockHash == null) {
            return null;
        }
        if (expectedEraId < 0L) {
            throw new IllegalArgumentException("expectedEraId must be >= 0");
        }
        try {
            long slot = store.getBlockSlot(blockHash);
            if (slot >= 0) {
                return slot;
            }
        } catch (BlockStoreException e) {
            throw new TransientCheckException("blocks.slot is unreadable for " + blockHash, e);
        }
        try {
            SnapshotFloor floor = new SnapfloorState(store).loadFloor();
            if (floor == null) {
                return null;
            }
            if (!java.util.Arrays.equals(floor.checkpointHash, blockHash.getBytes())) {
                return null;
            }
            // R21: a persisted floor is only trusted through the centralized
            // fail-closed baseline (identity, parameters, genesis, schema/rule,
            // era, membership images, anchor, terminator, authenticated lookback
            // evidence and the completion evidence).
            NetworkParameters params = store.getParams();
            if (params == null) {
                throw new TransientCheckException(
                        "snapfloor metadata requires chain parameters for " + blockHash);
            }
            long slots = params.getSlotsPerEpoch();
            if (slots <= 0) {
                throw new TransientCheckException(
                        "snapfloor metadata requires positive slotsPerEpoch for " + blockHash);
            }
            long floorCl = floor.checkpointChainlength;
            VerifiedFloorBaseline baseline = VerifiedFloorBaseline.load(store, params, blockHash,
                    floorCl, SnapshotSelector.confirmedWindowStart(floorCl, slots),
                    expectedEraId);
            if (baseline == null) {
                return null;
            }
            if (baseline.floor.checkpointSlot < 0) {
                throw new TransientCheckException(
                        "verified snapfloor checkpointSlot is missing for " + blockHash);
            }
            return baseline.floor.checkpointSlot;
        } catch (TransientCheckException e) {
            throw e;
        } catch (BlockStoreException e) {
            throw new TransientCheckException("snapfloor metadata is unreadable", e);
        }
    }

    /**
     * Optional proposal helper: returns true when the commitment was assigned
     * (zero for unconfigured/non-boundary/pre-finality, provider value for a
     * boundary), false when production explicitly deferred. Callers must skip
     * the proposal on false rather than commit a wrong/zero boundary value.
     */
    public boolean assignProposalCommitment(net.bigtai.core.SlotData slotData,
            BlockStoreInterface store, NetworkParameters params, long slot,
            long beaconChainlength, Sha256Hash rewardParentHash) {
        if (slotData == null) {
            throw new IllegalArgumentException("slotData is required");
        }
        if (params == null || !params.isModuleSetAuthorityPubkeyConfigured()) {
            slotData.setSnapshotCommitment(Sha256Hash.ZERO_HASH);
            return true;
        }
        try {
            Sha256Hash commitment = expectedCommitmentForCandidate(store, params, slot,
                    beaconChainlength, rewardParentHash);
            slotData.setSnapshotCommitment(commitment);
            return true;
        } catch (TransientCheckException e) {
            log.warn("snapshot commitment deferred at slot {} chainlength {}: {}",
                    slot, beaconChainlength, e.getMessage());
            slotData.setSnapshotCommitment(Sha256Hash.ZERO_HASH);
            return false;
        }
    }

    private static boolean allZero(byte[] bytes) {
        for (byte b : bytes) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }
}
