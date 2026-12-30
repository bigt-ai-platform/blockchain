package net.bigtai.server.service;


import java.math.BigInteger;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.EpochRewardService;
import net.bigtai.server.service.base.ServiceBaseConnect;
import net.bigtai.server.service.base.ServiceBaseReward;
import net.bigtai.server.service.base.SettlementReferences;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.state.SnapshotSelector;

import com.fasterxml.jackson.databind.ObjectMapper;
import net.bigtai.utils.Json;

@Service
public class SlotService {

	@Autowired(required = false)
	protected net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry handlerRegistry;

    /**
     * Chain-scoped single-proposer election, mirrored from the consensus
     * {@link NetworkParameters#isSingleProposer()} flag at startup. Static
     * because {@link #selectProposerForSlot} is a pure static function shared by
     * proposing ({@link #selectProposer}) and beacon validation
     * (ServiceBaseCheck) — both must derive the same proposer for a slot.
     */
    private static volatile boolean SINGLE_PROPOSER = false;

    /**
     * Consensus single-proposer election, read from {@code pos.singleProposer}
     * (Node-local read of a chain-scoped value; every node of the chain must set
     * it identically).
     */
    /**
     * M5 (2026-12-03 review): the election flag is a CHAIN fact. Read it from
     * {@link NetworkParameters} only; a node-local property may confirm it but
     * must not override it.
     */
    @org.springframework.beans.factory.annotation.Value("${pos.singleProposer:}")
    private String singleProposerProperty;

    /** Copies the consensus flags into the static mirrors (once, at startup). */
    @jakarta.annotation.PostConstruct
    public void initSingleProposer() {
        boolean fromParams = networkParameters != null && networkParameters.isSingleProposer();
        if (singleProposerProperty != null && !singleProposerProperty.isBlank()) {
            boolean fromProperty = Boolean.parseBoolean(singleProposerProperty.trim());
            if (fromProperty != fromParams) {
                throw new IllegalStateException("pos.singleProposer=" + fromProperty
                        + " disagrees with the network parameter " + fromParams);
            }
        }
        SINGLE_PROPOSER = fromParams;
        log.info("SlotService: single-proposer election = {} (chain={})",
                SINGLE_PROPOSER, networkParameters != null ? networkParameters.getChainId() : "?");
    }

    public static boolean isSingleProposer() {
        return SINGLE_PROPOSER;
    }

    private static volatile long SINGLE_PROPOSER_ROTATION_SLOTS = 0L;

    static void setSingleProposerRotationSlots(long slots) {
        SINGLE_PROPOSER_ROTATION_SLOTS = Math.max(0L, slots);
    }

    public static void setSingleProposer(boolean v) {
        SINGLE_PROPOSER = v;
    }

    private static final Logger log = LoggerFactory.getLogger(SlotService.class);

    public static final long SLOT_DURATION_MS = 12_000L;
    /**
     * Default slots per epoch (32) when no NetworkParameters are available.
     * The consensus value comes from
     * {@link NetworkParameters#getSlotsPerEpoch()} — per-network, identical on
     * every node; never node-local config.
     */
    public static final long SLOTS_PER_EPOCH_DEFAULT = 32L;

    /** Log the beacon propose sweep when it collects at least this many references. */
    private static final int PERF_SWEEP_LOG_MIN_BLOCKS = Integer.getInteger("perf.sweepLogMinBlocks", 50);

    /**
     * Blocks referenced by the most recent (possibly still unconfirmed) beacon.
     * Passed to the next sweep as a skip set: re-running the O(tx) conflict
     * resolution on already-referenced blocks every slot dominates beacon
     * latency under batch load, and the connect re-validates the full set anyway.
     */
    private java.util.Set<Sha256Hash> lastBeaconRefs = new java.util.HashSet<>();

    /** Max consecutive proposal skips while a pending child of the confirmed tip exists. */
    private static final int MAX_PENDING_PROPOSAL_SKIPS = 2;

    /** Proposal-serialization window state (bounded skips per confirmed tip). */
    private Sha256Hash pendingSkipTip;
    private int pendingSkipStreak;

    /**
     * PROPOSAL SERIALIZATION. While an unconfirmed child of the confirmed tip
     * exists, another beacon on that same parent is only a same-chainlength
     * sibling: GHOST ignores zero-weight children, so the confirmed-parent gate
     * inside {@link #proposeBeaconBlock} never fires for this shape and every
     * elected proposer adds one more sibling until one of them confirms (the
     * observed 4-8 sibling bursts at a single chainlength). Skip instead —
     * attesting continues, the pending child confirms within a slot or two,
     * and the next proposer extends it linearly.
     *
     * <p>The skip is BOUNDED per confirmed tip: after
     * {@link #MAX_PENDING_PROPOSAL_SKIPS} turns this validator proposes anyway
     * and a fresh window starts, so a stuck child can throttle but never
     * freeze proposal production. A moved confirmed tip or the disappearance
     * of the pending child resets the window.
     *
     * <p>Package-visible for unit tests.
     */
    boolean shouldSerializeProposal(BlockStoreInterface store, Sha256Hash confirmedTip, long nextChainlength) {
        if (store == null || confirmedTip == null) {
            return false;
        }
        try {
            boolean pendingChild = store.hasUnconfirmedRewardChild(confirmedTip, nextChainlength);
            synchronized (this) {
                if (!confirmedTip.equals(pendingSkipTip)) {
                    pendingSkipTip = confirmedTip;
                    pendingSkipStreak = 0;
                }
                if (!pendingChild) {
                    pendingSkipStreak = 0;
                    return false;
                }
                if (pendingSkipStreak < MAX_PENDING_PROPOSAL_SKIPS) {
                    pendingSkipStreak++;
                    return true;
                }
                // Bounded: propose now and start a fresh window.
                pendingSkipStreak = 0;
                return false;
            }
        } catch (Exception e) {
            log.debug("proposal serialization check failed: {}", e.getMessage());
            return false;
        }
    }

    /** Configurable slot-tick interval (pos.slotIntervalMs); the EPOCH length is per-network (slotsPerEpoch, default 32). */
    @org.springframework.beans.factory.annotation.Value("${pos.slotIntervalMs:12000}")
    private long slotIntervalMs = SLOT_DURATION_MS;

    /**
     * Node-global copy of the configured clock parameters, for static consensus
     * checks ({@code ServiceBaseCheck}) that do not hold this bean. One chain per
     * JVM in production; tests that build SlotService directly keep the defaults.
     */
    private static volatile long CONFIGURED_SLOT_INTERVAL_MS = SLOT_DURATION_MS;
    private static volatile long CONFIGURED_MAX_CLOCK_SKEW_MS = SLOT_DURATION_MS;

    @jakarta.annotation.PostConstruct
    void publishClockConfiguration() {
        if (networkParameters == null) {
            throw new IllegalStateException("SlotService requires NetworkParameters");
        }
        // M5 (2026-12-03 review): consensus reads the CHAIN's slot interval and
        // clock skew from NetworkParameters only. A node-local property that
        // disagrees would make this node accept/reject different slots, so
        // refuse to start instead of silently diverging.
        long chainInterval = networkParameters.getSlotIntervalMs();
        if (chainInterval <= 0) {
            chainInterval = SLOT_DURATION_MS;
        }
        if (chainInterval > networkParameters.getMaxSlotIntervalMs()) {
            throw new IllegalStateException("network slot interval " + chainInterval
                    + " exceeds the network's maximum " + networkParameters.getMaxSlotIntervalMs());
        }
        if (slotIntervalMs > 0 && slotIntervalMs != chainInterval) {
            throw new IllegalStateException("pos.slotIntervalMs=" + slotIntervalMs
                    + " disagrees with the network parameter " + chainInterval);
        }
        long chainSkew = networkParameters.getBeaconClockSkewMs();
        // pos.maxClockSkewMs is node-local duty/gossip timing; the CONSENSUS
        // skew is the parameter and is not required to equal it.
        SINGLE_PROPOSER_ROTATION_SLOTS = networkParameters.getSingleProposerRotationSlots();
        CONFIGURED_SLOT_INTERVAL_MS = chainInterval;
        CONFIGURED_MAX_CLOCK_SKEW_MS = chainSkew;
    }

    /** The wall-clock slot at {@code timeMs} using the configured interval. */
    public static long slotAt(long timeMs) {
        return (timeMs - 1532896109000L) / CONFIGURED_SLOT_INTERVAL_MS;
    }

    /** The highest slot this node can accept now, including the bounded clock skew. */
    public static long slotUpperBound() {
        return slotAt(System.currentTimeMillis() + CONFIGURED_MAX_CLOCK_SKEW_MS);
    }

    /** The configured slot-tick interval in ms (static mirror for consensus checks). */
    public static long configuredSlotIntervalMs() {
        return CONFIGURED_SLOT_INTERVAL_MS;
    }

    /** The configured bounded clock skew in ms (static mirror for consensus checks). */
    public static long configuredMaxClockSkewMs() {
        return CONFIGURED_MAX_CLOCK_SKEW_MS;
    }

    /**
     * Fraction of the slot window a beacon proposal may consume before the
     * expensive full reference collection (addAllUnconfirmedBlocks) is skipped.
     * Under submit load a slow DB can push a proposal past its window; a late
     * beacon built on a stale head forks the chain and resets confirmation for
     * everyone. Skipping the extra reference sweep keeps the proposal on time —
     * the DAG-tip walk still references the recent blocks, and the skipped
     * siblings are referenced by the next beacon.
     */
    @org.springframework.beans.factory.annotation.Value("${pos.proposalDeadlineFraction:0.6}")
    private double proposalDeadlineFraction = 0.6;

    @Autowired
    private NetworkParameters networkParameters;

    @Autowired
    private EpochRewardService epochRewardService;

    @Autowired
    private BlockSaveService blockSaveService;

    @Autowired
    private CacheBlockService cacheBlockService;

    @Autowired
    private RandaoService randaoService;

    @Autowired
    private GhostService ghostService;

    @Autowired
    private CasperService casperService;

    @Autowired(required = false)
    private SnapshotCommitmentService snapshotCommitmentService;

    /** Explicit test/module wiring seam for the snapshot commitment service. */
    public void setSnapshotCommitmentService(SnapshotCommitmentService service) {
        this.snapshotCommitmentService = service;
    }

    private SnapshotCommitmentService snapshotCommitmentService() {
        SnapshotCommitmentService service = snapshotCommitmentService;
        if (service == null) {
            synchronized (this) {
                service = snapshotCommitmentService;
                if (service == null) {
                    service = new SnapshotCommitmentService();
                    snapshotCommitmentService = service;
                }
            }
        }
        return service;
    }

    /**
     * R12 proposal commitment: assigns ZERO for unconfigured/non-boundary/
     * pre-finality beacons and the computed commitment on a configured
     * epoch-start boundary. Returns false on an explicit state deferral so the
     * caller skips the proposal instead of committing a wrong/zero boundary
     * value.
     */
    boolean setSnapshotCommitmentForProposal(SlotData slotData, long slot, long chainlength,
            Sha256Hash rewardParentHash, BlockStoreInterface store) {
        if (slotData == null) {
            return false;
        }
        return snapshotCommitmentService().assignProposalCommitment(slotData, store,
                networkParameters, slot, chainlength, rewardParentHash);
    }

    @Autowired
    private StakeService stakeService;

    @Autowired
    private ServerConfiguration serverConfiguration;

    @Autowired
    private ObjectMapper jsonmapper;

    /**
     * Bounded clock-skew tolerance ({@code pos.maxClockSkewMs}, default one
     * slot). Slot derivation is wall-clock based (the chain has no block
     * timestamps to anchor the "current" slot), so a node whose clock drifts by
     * up to this much must still behave identically to a well-synced node.
     * Consensus gates that must NOT reject valid input under a behind clock use
     * {@link #nowSkewed()}; gates that must not over-restrict under an ahead
     * clock subtract the skew. Operators should run NTP; this window absorbs
     * the residual drift. See plan/pos-production-readiness.md Phase 5.1.
     */
    @org.springframework.beans.factory.annotation.Value("${pos.maxClockSkewMs:0}")
    private long maxClockSkewMs = 0;

    /** The configured bounded clock-skew tolerance in ms (0 = disabled). */
    public long maxClockSkewMs() {
        return maxClockSkewMs > 0 ? maxClockSkewMs : slotIntervalMs;
    }

    /**
     * The latest plausible wall-clock time given the bounded skew. A node whose
     * clock is behind by up to {@link #maxClockSkewMs()} must use this upper
     * bound when rejecting far-future input, so valid traffic for the real
     * current slot is never mistaken for future traffic.
     */
    public long nowSkewed() {
        return System.currentTimeMillis() + maxClockSkewMs();
    }

    /** The consensus slots-per-epoch value (per-network), default 32. */
    public long slotsPerEpoch() {
        return networkParameters != null ? networkParameters.getSlotsPerEpoch() : SLOTS_PER_EPOCH_DEFAULT;
    }

    public long getCurrentSlot() {
        return (System.currentTimeMillis() - 1532896109000L) / slotIntervalMs;
    }

    /** The wall-clock slot's position within its epoch, for the given interval. */
    public static long currentSlotInEpoch(long slotIntervalMs, long slotsPerEpoch) {
        long slot = (System.currentTimeMillis() - 1532896109000L) / slotIntervalMs;
        return slot % slotsPerEpoch;
    }

    /**
     * Wall-clock slot-in-epoch for an ABSOLUTE time (used to tolerate clock
     * skew on gates that must not over-restrict under an ahead clock: the
     * caller passes the EARLIEST plausible time).
     */
    public static long currentSlotInEpoch(long timeMs, long slotIntervalMs, long slotsPerEpoch) {
        long slot = (timeMs - 1532896109000L) / slotIntervalMs;
        return slot % slotsPerEpoch;
    }

    public long getCurrentEpoch() {
        return getCurrentSlot() / slotsPerEpoch();
    }

    /**
     * The CHAIN-derived current epoch (max confirmed reward chainlength /
     * slotsPerEpoch). Deterministic from chain state (unlike the wall-clock
     * {@link #getCurrentEpoch()}), used for activation/weighting comparisons
     * so all nodes agree.
     */
    public static long currentChainEpoch(BlockStoreInterface store, long slotsPerEpoch) {
        try {
            TXReward tip = store.getMaxConfirmedReward();
            return tip != null ? tip.getChainLength() / slotsPerEpoch : 0;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // STK-N18 (2026-12-13 review): a read failure is not "epoch 0". It
            // changed activation/weight decisions on this node only.
            throw new net.bigtai.server.data.TransientCheckException(
                    "current chain epoch is not derivable", e);
        }
    }

    /**
     * Chain epoch at a block already on the branch (the election anchor itself).
     *
     * <p>N3/N4 (2026-11-30 review): a consensus decision must not read this
     * node's confirmed tip. Two nodes at different tips, or a node replaying
     * history, must judge the same block the same way. The reward row is the
     * chain-derived position; the block's own {@link RewardInfo} is the
     * fallback when the row is not materialised (cold start/genesis).
     */
    public static long chainEpochOfAnchor(Block anchor, BlockStoreInterface store, long slotsPerEpoch) {
        if (anchor != null && store != null && slotsPerEpoch > 0) {
            try {
                long chainlength = store.getRewardChainLength(anchor.getHash());
                if (chainlength >= 0) {
                    return chainlength / slotsPerEpoch;
                }
            } catch (Exception e) {
                // fall through to the block's own reward data
            }
            long declared = rewardChainlengthOf(anchor);
            if (declared >= 0) {
                return declared / slotsPerEpoch;
            }
        }
        // M-2 (2026-12-06 review): an unknown anchor is NOT this node's tip
        // epoch. Falling back to the local tip made two nodes derive different
        // epochs for the same block; -1 is explicitly unknown/deferrable.
        return -1L;
    }

    /**
     * Chain epoch of a block's reward parent. Validity of a block is a function
     * of its parent state, so a verifier must use this rather than its own tip.
     */
    public static long parentChainEpoch(Block block, BlockStoreInterface store, long slotsPerEpoch) {
        if (block == null || store == null || slotsPerEpoch <= 0) {
            return currentChainEpoch(store, slotsPerEpoch);
        }
        Block parent = rewardParent(block, store);
        if (parent != null) {
            if (parent.getHeight() == 0) {
                return 0;
            }
            return chainEpochOfAnchor(parent, store, slotsPerEpoch);
        }
        return currentChainEpoch(store, slotsPerEpoch);
    }

    /**
     * The nearest STORED block on {@code block}'s reward ancestry: its reward
     * parent, or {@code block} itself when the parent is unavailable. A block
     * being validated is not necessarily persisted yet, so chain-derived
     * predicates (finality/snapshots) must anchor on the parent state.
     */
    public static Block storedAncestryAnchor(Block block, BlockStoreInterface store) {
        Block parent = rewardParent(block, store);
        return parent != null ? parent : block;
    }

    /**
     * C2: the STORED reward parent of {@code block}, or {@code null} when it is
     * not local yet. An out-of-order beacon must defer on this answer instead of
     * being verified against an election set that cannot be derived from a
     * parent this node does not have.
     */
    public static Block storedRewardParent(Block block, BlockStoreInterface store) {
        return rewardParent(block, store);
    }

    private static Block rewardParent(Block block, BlockStoreInterface store) {        if (block == null || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return null;
        }
        try {
            RewardInfo ri = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
            Sha256Hash prev = ri == null ? null : ri.getPrevRewardHash();
            return prev == null ? null : store.get(prev);
        } catch (TransientCheckException e) {
            throw e;
        } catch (BlockStoreException e) {
            // C-5: the parent row could not be read. That is missing chain
            // state, not "this block has no parent": callers must DEFER.
            throw new TransientCheckException("reward parent read failed", e);
        } catch (Exception e) {
            return null;
        }
    }

    private static long rewardChainlengthOf(Block block) {
        if (block == null || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return -1L;
        }
        try {
            RewardInfo ri = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
            return ri == null ? -1L : ri.getChainlength();
        } catch (Exception e) {
            return -1L;
        }
    }

    /**
     * N4 (2026-11-30 review): the bootstrap election set as a function of the
     * chain the election anchor descends from.
     *
     * <p>An empty snapshot used to fall back to {@code getActiveStakeDeposits},
     * which filters on this node's {@code blocks.confirmed} flags and then drops
     * the confirmation filter entirely when that leaves the set empty. At
     * genesis every snapshot is empty, so that node-local query picked the first
     * proposers. This read instead includes only deposits whose STAKE block was
     * confirmed by a beacon on the anchor's reward ancestry — on its prev chain
     * or in its {@code RewardInfo.blocks} — or whose record is a genesis seed
     * (no block), with no unconfirmed fallback. Two nodes holding the same anchor
     * therefore see the same set regardless of their own tips or confirmation
     * progress.
     */
    public static List<StakeRecord> activeStakeDepositsAtAnchor(long epoch, Block anchor,
            BlockStoreInterface store) throws BlockStoreException {
        if (anchor == null || store == null) {
            return new java.util.ArrayList<>();
        }
        return store.getActiveStakeDepositsOnAncestry(epoch, anchor.getHash());
    }

    /**
     * The seat set for chain epoch {@code epoch} on the branch ending at
     * {@code anchorHash}.
     *
     * <p>A frozen snapshot is keyed by the writing beacon's slot election
     * epoch ({@code slotEpoch - 1}), while its active set is the chain state at
     * that beacon's reward position. Resolve the last beacon at or below the
     * end position of chain epoch {@code E} on the requested branch, then read
     * the row keyed by that beacon's slot epoch. A missing row is lazily
     * derived by the same lease/churn transition the writer uses (never the
     * shared {@code validators_<E>} row), so consensus consumers see the same
     * seated set as proposer election and attestation duties. Only when no
     * chain-derived boundary exists (bootstrap fixtures or a store without
     * slot data) does this fall back to the capped active set.
     *
     * <p>Consumers of the active set (finality and inactivity weights, reward
     * recipients, slashing correlation denominators, churn counts and fork
     * choice) must call this instead of {@code getActiveStakeDepositsOnAncestry}
     * directly. That older read applies stake ranking but not seat leases or
     * hysteresis, so it can disagree with the election set.
     */
    public static List<StakeRecord> seatValidatorsForEpoch(long epoch, Sha256Hash anchorHash,
            BlockStoreInterface store, long slotsPerEpoch) throws BlockStoreException {
        if (store == null || anchorHash == null || epoch < 0) {
            return new java.util.ArrayList<>();
        }
        long spe = slotsPerEpoch > 0 ? slotsPerEpoch : SLOTS_PER_EPOCH_DEFAULT;
        Block anchor = store.get(anchorHash);
        if (anchor != null && epoch > 0) {
            long epochEnd;
            try {
                epochEnd = Math.addExact(Math.multiplyExact(Math.addExact(epoch, 1L), spe), -1L);
            } catch (ArithmeticException overflow) {
                return new java.util.ArrayList<>();
            }
            Sha256Hash boundary = beaconAtOrBelowChainlength(anchor, epochEnd, store);
            if (boundary != null) {
                long snapshotEpoch = epoch - 1;
                Block boundaryBlock = store.get(boundary);
                if (boundaryBlock != null) {
                    try {
                        net.bigtai.core.SlotData sd = net.bigtai.core.SlotDataCodec
                                .of(boundaryBlock);
                        if (sd != null && sd.getSlot() >= 0) {
                            long slotEpoch = sd.getSlot() / spe;
                            if (slotEpoch > 0) {
                                snapshotEpoch = slotEpoch - 1;
                            }
                        }
                    } catch (Exception ignore) {
                        // No signed SlotData (genesis/legacy fixture): the
                        // chain-epoch key below still derives the same seats.
                    }
                }
                if (snapshotEpoch >= 0) {
                    List<StakeRecord> snap = getBoundaryValidatorSnapshot(snapshotEpoch,
                            boundary, store, spe);
                    if (snap != null && !snap.isEmpty()) {
                        return snap;
                    }
                }
            }
        }
        // The ancestry read filters branch membership at the epoch bound but
        // returns the live mutable stake rows, whose slashed/exiting columns
        // describe this node's confirmation tip rather than the epoch basis.
        // Seat consumers must see the same branch-only membership view as a
        // frozen snapshot, so canonicalize the identity and clear those mutable
        // lifecycle flags here too.
        List<StakeRecord> active = store.getActiveStakeDepositsOnAncestry(epoch, anchorHash);
        return active != null
                ? canonicalSeatCopies(active, epoch, anchorHash, anchor, store, spe)
                : new java.util.ArrayList<>();
    }

    /**
     * Last beacon on {@code anchor}'s reward ancestry whose chain position is
     * at or below {@code maxChainlength}. Used to locate the snapshot writer for
     * a chain epoch when the slot clock has raced ahead of the chain.
     */
    private static Sha256Hash beaconAtOrBelowChainlength(Block anchor, long maxChainlength,
            BlockStoreInterface store) throws BlockStoreException {
        if (anchor == null || store == null || maxChainlength < 0) {
            return null;
        }
        Sha256Hash cursor = anchor.getHash();
        Set<Sha256Hash> visited = new HashSet<>();
        while (cursor != null && visited.add(cursor)) {
            Block block = store.get(cursor);
            long chainlength = -1L;
            Sha256Hash prev = null;
            if (block != null) {
                if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    return cursor;
                }
                if (block.getTransactions() != null && !block.getTransactions().isEmpty()) {
                    try {
                        RewardInfo ri = new RewardInfo()
                                .parseChecked(block.getTransactions().get(0).getData());
                        if (ri != null) {
                            chainlength = ri.getChainlength();
                            prev = ri.getPrevRewardHash();
                        }
                    } catch (Exception ignore) {
                        // Fall through to the durable branch fact.
                    }
                }
            }
            if (chainlength < 0) {
                BranchFacts.BeaconFact fact = BranchFacts.read(cursor, store);
                if (fact != null) {
                    chainlength = fact.chainlength();
                    prev = fact.prevReward();
                }
            }
            if (chainlength < 0) {
                return null;
            }
            if (chainlength <= maxChainlength) {
                return cursor;
            }
            if (prev == null || Sha256Hash.ZERO_HASH.equals(prev)) {
                return null;
            }
            cursor = prev;
        }
        return null;
    }

    /** Block-anchor overload of {@link #seatValidatorsForEpoch(long, Sha256Hash, BlockStoreInterface, long)}. */
    public static List<StakeRecord> seatValidatorsForEpoch(long epoch, Block anchor,
            BlockStoreInterface store, long slotsPerEpoch) throws BlockStoreException {
        return anchor == null ? new java.util.ArrayList<>()
                : seatValidatorsForEpoch(epoch, anchor.getHash(), store, slotsPerEpoch);
    }

    /**
     * N3 (2026-11-30 review): the highest FINALIZED checkpoint epoch at or near
     * {@code chainEpoch} that is a pure function of {@code beacon}'s reward
     * ancestry.
     *
     * <p>This used to read the persisted {@code casper/ckpt_<epoch>} rows, but
     * those rows are written only when THIS node counted enough votes to
     * finalize. Two nodes that had seen different attestation subsets therefore
     * disagreed about the same beacon. Finality is now derived from the
     * embedded attestations carried by the beacon's own ancestry — see
     * {@link CasperService#finalizedEpochOnAncestry}. No {@code ckpt_} row and
     * no {@code randao/fsep} marker is consulted.
     *
     * @return the finalized epoch within the lag window, or {@code -1} when
     *         there is none (the caller must keep the bootstrap window open)
     */
    public static long finalizedEpochNearChainEpoch(Block beacon, BlockStoreInterface store,
            long slotsPerEpoch, long chainEpoch, long maxLagEpochs) {
        return CasperService.finalizedEpochOnAncestry(beacon, store, slotsPerEpoch, chainEpoch,
                maxLagEpochs);
    }

    /**
     * Chain-derived epoch for an absolute wall-clock time (genesis-aligned).
     * Uses the CONFIGURED slot interval ({@code pos.slotIntervalMs}) so it stays
     * consistent with {@link #getCurrentSlot()}: when the interval is shorter
     * than the canonical {@link #SLOT_DURATION_MS} (e.g. 2000ms in test), slots
     * advance faster and their epochs must use the same base, otherwise every
     * attestation looks like it targets a far-future epoch and is rejected.
     */
    public long epochAt(long timeMs) {
        return ((timeMs - 1532896109000L) / slotIntervalMs) / slotsPerEpoch();
    }

    /** Static variant for consumers that inject the slot interval themselves. */
    public static long epochAt(long timeMs, long slotIntervalMs, long slotsPerEpoch) {
        return ((timeMs - 1532896109000L) / slotIntervalMs) / slotsPerEpoch;
    }

    public long getSlotInEpoch(long slot) {
        return slot % slotsPerEpoch();
    }

    public long getEpochForSlot(long slot) {
        return slot / slotsPerEpoch();
    }

    /** Epoch-start (rewarding) beacons are proposed at slot % slotsPerEpoch == 0. */
    public static boolean isEpochStartSlot(long slot, long slotsPerEpoch) {
        return slot % slotsPerEpoch == 0;
    }

    /**
     * Chain-derived slot sanity for a beacon: the declared epoch must equal
     * slot/slotsPerEpoch (self-consistent signed data) and slots must strictly
     * increase along the reward chain ({@code prevSlot} of the prev beacon,
     * -1 when the prev beacon carries no SlotData, e.g. legacy or genesis).
     * This anchors the declared slot to the chain WITHOUT binding it to the
     * reward chainlength — a missed slot must never make the next epoch's
     * beacons invalid (chainlength lags behind the slot after any miss).
     */
    public static boolean slotSequenceValid(long slot, long epoch, long prevSlot, long slotsPerEpoch) {
        if (epoch != slot / slotsPerEpoch) {
            return false;
        }
        return prevSlot < 0 || slot > prevSlot;
    }

    /**
     * Epoch-start classification is SLOT-based: a beacon is epoch-start iff its
     * signed SlotData slot % slotsPerEpoch == 0; without SlotData it never is.
     */
    public static boolean isEpochStartBeacon(Block beacon, RewardInfo ri, long slotsPerEpoch) {
        if (beacon == null || beacon.getTransactions() == null) {
            return false;
        }
        try {
            for (Transaction tx : beacon.getTransactions()) {
                if (net.bigtai.core.SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
                    SlotData sd = net.bigtai.core.SlotDataCodec.decode(tx);
                    if (sd != null) {
                        return isEpochStartSlot(sd.getSlot(), slotsPerEpoch);
                    }
                }
            }
        } catch (Exception e) {
            return false;
        }
        return false;
    }

    /**
     * The validator set governing {@code slot}: the SNAPSHOTTED active set from
     * two epochs earlier,
     * falling back to the live set only before the snapshot exists (bootstrap).
     * Proposer selection, beacon validation and the epoch-reward split must all
     * use this exact list so they agree on every node.
     */
    public static List<StakeRecord> selectionValidators(long slot, BlockStoreInterface store, long slotsPerEpoch)
            throws Exception {
        return selectionValidators(slot, (Block) null, store, slotsPerEpoch);
    }

    /**
     * K6 (2026-11-29 review): boundary-aware selection. Both the proposer
     * (building on its confirmed tip) and the verifier (walking the beacon's own
     * ancestry) resolve the SAME boundary beacon with
     * {@link RandaoService#boundaryHashForSnapshot} and read the same
     * {@code validators_<epoch>_<beacon>_chain} row.
     */
    public static List<StakeRecord> selectionValidators(long slot, Block ancestryAnchor,
            BlockStoreInterface store, long slotsPerEpoch) throws Exception {
        return selectionValidators(slot, () -> ancestryAnchor, store, slotsPerEpoch);
    }

    /**
     * Sixth-review finding 5: the ancestry anchor is resolved LAZILY, so a
     * caller that already holds the confirmed tip does not issue a second
     * {@code getMaxConfirmedReward()} query.
     */
    public static List<StakeRecord> selectionValidators(long slot,
            java.util.function.Supplier<Block> ancestryAnchor, BlockStoreInterface store,
            long slotsPerEpoch) throws Exception {
        Block resolved = ancestryAnchor != null ? ancestryAnchor.get() : null;
        return selectionValidators(slot / slotsPerEpoch - 2, slot, resolved, store, slotsPerEpoch);
    }

    /**
     * H4/B10 (2026-12-04 review): explicit-source-epoch variant. The epoch part
     * of the snapshot key must be the CHAIN epoch both sides derive
     * ({@code parent chainlength / slotsPerEpoch - 2}), never the slot epoch.
     * A proposer lagging behind its slot used to write/read
     * {@code validators_<slotEpoch>_...} while the verifier read
     * {@code validators_<chainEpoch>_...}, so an honest beacon's exact split
     * could not be reproduced and was marked Invalid.
     */
    public static List<StakeRecord> selectionValidators(long sourceEpoch, long slot, Block resolved,
            BlockStoreInterface store, long slotsPerEpoch) throws Exception {
        List<StakeRecord> validators = null;
        if (resolved != null) {
            // Resolve the boundary from the beacon's ancestry, never from this
            // node's current tip.
            Sha256Hash boundary = net.bigtai.server.service.RandaoService.boundaryHashForSnapshot(resolved,
                    slot, slotsPerEpoch, store);
            if (chainDomainBoundary(boundary, store, slotsPerEpoch)) {
                validators = getValidatorSnapshot(sourceEpoch, boundary, store, slotsPerEpoch);
            }
        }
        // An EMPTY snapshot is treated as missing: freezing an empty set would
        // select no proposer for every slot of the epoch — and since snapshots
        // are only written by confirming beacons, the chain could never recover.
        if (validators == null || validators.isEmpty()) {
            // Bootstrap fallback: the LIVE set of validators active as of the
            // election anchor's CHAIN epoch (activation-delay aware), so a
            // not-yet-active deposit can never be selected as proposer. The
            // anchor is the block being extended, never this node's own
            // confirmed tip: two nodes at different tips must fall back to the
            // same set.
            long fallbackEpoch = chainEpochOfAnchor(resolved, store, slotsPerEpoch);
            // Chain-only bootstrap set: no local confirmation flags and no
            // unconfirmed fallback. With no anchor — or an unknown anchor
            // epoch (-1) — there is no chain fact to read, so the caller sees
            // an empty set (bootstrap handles it) instead of a set at -1.
            validators = fallbackEpoch < 0 ? new java.util.ArrayList<>()
                    : activeStakeDepositsAtAnchor(fallbackEpoch, resolved, store);
        }
        return validators;
    }

    public long selectProposer(long slot, BlockStoreInterface store) throws Exception {
        // Selection uses the SNAPSHOTTED active validator set from two epochs
        // earlier, never the node's live, locally-confirmed set — otherwise
        // nodes at different confirmation heights derive different proposers
        // for the same slot.
        //
        // C2: the seed comes from the ancestry of the block this node would
        // extend (its confirmed tip), not from the local finalized row. The
        // verifier derives it from the beacon's own prevRewardHash, so the two
        // agree on the same ancestry; a node whose finalized tip differs no
        // longer elects a different proposer.
        Block[] confirmedTip = new Block[1];
        java.util.function.Supplier<Block> tip = () -> {
            if (confirmedTip[0] == null) {
                confirmedTip[0] = confirmedTip(store);
            }
            return confirmedTip[0];
        };
        byte[] mix = net.bigtai.server.service.RandaoService.seedForAncestry(tip.get(), slot,
                slotsPerEpoch(), store);
        return selectProposerForSlot(slot, selectionValidators(slot, tip, store, slotsPerEpoch()),
                mix);
    }

    /**
     * C8: the epoch whose attesters are rewarded by a beacon.
     *
     * <p>Attestations carry a CHAIN epoch ({@code AttestationData.targetEpoch} is
     * {@code currentChainEpoch}), but the reward code compared against the
     * beacon's SLOT epoch ({@code getEpochForSlot(slot) - 2}). With wall-clock
     * slots those differ by orders of magnitude, so the voter set was always
     * empty and the fee pool was silently burned.
     *
     * <p>Chain domain: the reward chainlength of the block's parent is a chain
     * fact every node computes identically. Slot domain (legacy): the beacon's
     * own slot epoch.
     */
    public static long rewardVoterEpoch(long slot, long parentChainlength, long slotsPerEpoch,
            boolean chainDomain) {
        if (slotsPerEpoch <= 0) {
            return -2;
        }
        return chainDomain ? parentChainlength / slotsPerEpoch - 2 : slot / slotsPerEpoch - 2;
    }

    /**
     * {@link #rewardVoterEpoch} for a concrete block: resolves the parent
     * chainlength from chain state and uses the chain domain.
     */
    public static long rewardVoterEpoch(Block block, BlockStoreInterface store, long slotsPerEpoch) {
        if (block == null) {
            return -2;
        }
        long slot = -1;
        try {
            net.bigtai.core.SlotData sd = net.bigtai.core.SlotDataCodec.of(block);
            if (sd != null) {
                slot = sd.getSlot();
            }
        } catch (java.io.IOException e) {
            return -2;
        }
        if (slot < 0) {
            return -2;
        }
        long parentChainlength = -1;
        net.bigtai.core.Sha256Hash prevReward = null;
        try {
            net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                    .parseChecked(block.getTransactions().get(0).getData());
            prevReward = ri.getPrevRewardHash();
            parentChainlength = store.getRewardChainLength(prevReward);
        } catch (Exception e) {
            // H1 (2026-12-09 review): an unreadable parent chainlength is missing
            // chain state, not a reason to switch to the slot domain (the two
            // derive different voter sets).
            throw new net.bigtai.server.data.TransientCheckException(
                    "reward voter epoch is not derivable for " + block.getHashAsString(), e);
        }
        if (parentChainlength < 0) {
            // VAL-N11 (2026-12-15 review): a wall-clock slot epoch is a
            // different domain from the chain epoch and elects a different
            // voter set. Only a genesis parent is a real 0; anything else is
            // missing chain state and must defer.
            try {
                Block parent = prevReward == null ? null : store.get(prevReward);
                if (parent != null && parent.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    parentChainlength = 0L;
                }
            } catch (Exception e) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "reward voter epoch parent is not readable for " + block.getHashAsString(), e);
            }
            if (parentChainlength < 0) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "reward voter epoch parent row is missing for " + block.getHashAsString());
            }
        }
        return rewardVoterEpoch(slot, parentChainlength, slotsPerEpoch, true);
    }

    /**
     * H1: the voter set that pays the fee pool of {@code beacon}, anchored on
     * the beacon's PARENT chain.
     *
     * <p>The epoch whose attesters are rewarded is fixed by the parent's
     * chainlength ({@link #rewardVoterEpoch(Block, BlockStoreInterface, long)}),
     * and the votes that count are the ones embedded on the parent's reward
     * ancestry. Walking this node's confirmed tip instead lets a node that has
     * confirmed one more beacon pay a validator who attested only after the
     * parent — the proposer's split is then rejected by every lagging node.
     */
    public static Set<String> rewardVotersFor(Block beacon, BlockStoreInterface store, long slotsPerEpoch) {
        long epoch = rewardVoterEpoch(beacon, store, slotsPerEpoch);
        // The parent HASH (plus the durable reward row used above) is enough to
        // anchor the voter walk. Requiring the parent's block body made a
        // pruned node return an empty voter set while an archive node computed
        // the real split for the same beacon.
        Sha256Hash parentHash = rewardParentHash(beacon);
        if (parentHash == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "reward voter parent is not derivable for "
                            + (beacon == null ? "null" : beacon.getHashAsString()));
        }
        return CasperService.votersForEpoch(epoch, parentHash, store, slotsPerEpoch);
    }

    /** The reward parent hash named by the beacon's reward header, or null when malformed/absent. */
    private static Sha256Hash rewardParentHash(Block beacon) {
        if (beacon == null || beacon.getTransactions() == null || beacon.getTransactions().isEmpty()) {
            return null;
        }
        try {
            RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
            return ri == null ? null : ri.getPrevRewardHash();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * C3: how far ahead of its parent's chainlength a slot may sit. Slots track
     * chainlength; a beacon claiming a slot far beyond the chain it descends from
     * is the "publish at now + 3 epochs" attack that makes honest proposers fail
     * {@code slot > prevSlot} and halts production.
     *
     * <p>Chain-derived, not wall-clock: no node's clock can move the verdict, and
     * the answer is identical on every node that has the parent. Two epochs of
     * slack absorb ordinary slot drift after missed slots.
     */
    public static final long MAX_SLOT_AHEAD_EPOCHS = 2L;

    /**
     * True when {@code slot} is within {@code maxEpochs} epochs of
     * {@code parentChainlength}. A negative parent chainlength means "not known
     * here" and never refuses: a node that cannot see the parent defers on the
     * missing dependency anyway, and refusing would turn its lag into a fork.
     */
    public static boolean slotWithinChainHorizon(long slot, long parentChainlength, long slotsPerEpoch,
            long maxEpochs) {
        if (parentChainlength < 0 || slotsPerEpoch <= 0) {
            return true;
        }
        return slot <= parentChainlength + maxEpochs * slotsPerEpoch;
    }

    /**
     * The confirmed reward tip block, for callers that must feed the SAME
     * ancestry anchor into {@link #selectionValidators(long, Block, BlockStoreInterface, long)}
     * that {@link #selectProposer(long, BlockStoreInterface)} uses.
     */
    public Block confirmedTipBlock(BlockStoreInterface store) {
        return confirmedTip(store);
    }

    /** The confirmed reward tip block, or null when it cannot be read. */
    private Block confirmedTip(BlockStoreInterface store) {
        try {
            TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
            return tip == null ? null : store.get(tip.getBlockHash());
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Snapshots the active validator set into an immutable {@code validators_}
     * record at the epoch boundary (first beacon of the following epoch
     * confirms). Selection and validation read
     * it two epochs later, so the expected proposer for a slot is a fixed chain
     * fact, identical on every node.
     */
    public static void snapshotValidatorsForEpoch(long epoch, BlockStoreInterface store, long slotsPerEpoch)
            throws BlockStoreException {
        snapshotValidatorsForEpoch(epoch, null, store, slotsPerEpoch);
    }

    /**
     * pos_state key of the boundary-keyed snapshot (C7).
     *
     * <p>
     * The key carries a {@code _chain} domain suffix: "this row was derived from
     * the boundary beacon's CHAIN epoch". The suffix makes the chain-derived
     * derivations disjoint from any legacy wall-clock row, so a reader never
     * consumes the wrong domain.
     */
    public static String boundarySnapshotKey(long epoch, Sha256Hash boundaryBeacon) {
        return legacyBoundarySnapshotKey(epoch, boundaryBeacon) + "_chain";
    }

    /** The pre-chain-domain key, retained so a reorg unwind can drop an old row too. */
    private static String legacyBoundarySnapshotKey(long epoch, Sha256Hash boundaryBeacon) {
        return "validators_" + epoch + "_" + boundaryBeacon;
    }

    /**
     * Boundary snapshots are always derived from the boundary beacon's CHAIN
     * epoch.
     */
    static boolean chainScopedSnapshot(Long boundaryChainEpoch) {
        return true;
    }

    /**
     * The chain epoch that consumes a snapshot written by {@code boundary}, or
     * -1 when the beacon/reward info cannot be read. The writer keys the set for
     * the epoch AFTER its own chain position, so this is the epoch the reader
     * must compare with the G2 activation.
     */
    static long boundaryConsumerChainEpoch(Sha256Hash boundary, BlockStoreInterface store, long slotsPerEpoch) {
        if (boundary == null || store == null || slotsPerEpoch <= 0) {
            return -1L;
        }
        try {
            Block beacon = store.get(boundary);
            if (beacon == null || beacon.getTransactions() == null || beacon.getTransactions().isEmpty()) {
                return -1L;
            }
            RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
            return ri == null ? -1L : ri.getChainlength() / slotsPerEpoch + 1;
        } catch (Exception e) {
            // H1 (2026-12-09 review): an unreadable boundary header is missing
            // chain state, not "no chain-domain boundary".
            throw new net.bigtai.server.data.TransientCheckException(
                    "boundary consumer epoch is not derivable for " + boundary, e);
        }
    }

    /** True when the snapshot written by {@code boundary} has a chain-derived consumer epoch. */
    public static boolean chainDomainBoundary(Sha256Hash boundary, BlockStoreInterface store, long slotsPerEpoch) {
        return boundaryConsumerChainEpoch(boundary, store, slotsPerEpoch) >= 0;
    }

    /**
     * Copy records that already passed branch lifecycle filtering so seat
     * selection sees plain membership facts. The store's mutable
     * {@code exiting}/{@code slashed} columns describe this node's local apply
     * position, not the branch, and must not remove a validator from a frozen
     * seat snapshot.
     */
    private static List<StakeRecord> chainMembershipCopies(List<StakeRecord> records) {
        List<StakeRecord> copies = new java.util.ArrayList<>(records.size());
        for (StakeRecord record : records) {
            if (record == null) {
                continue;
            }
            StakeRecord copy = new StakeRecord(record.getPubkey(), record.getAmount(),
                    record.getWithdrawalCredentials());
            copy.setActivatedEpoch(record.getActivatedEpoch());
            copy.setWithdrawableEpoch(record.getWithdrawableEpoch());
            copy.setRandaoCommitment(record.getRandaoCommitment());
            copy.setBlockHash(record.getBlockHash());
            copy.setTxHash(record.getTxHash());
            copy.setLeaseEndEpoch(record.getLeaseEndEpoch());
            copy.setRefundLock(record.isRefundLock());
            copies.add(copy);
        }
        return copies;
    }

    /**
     * Canonical seat copies for a non-snapshot read: same immutable identity,
     * seed restoration and cleared lifecycle flags a frozen snapshot or the
     * canonical leak replay uses at the epoch basis.
     */
    private static List<StakeRecord> canonicalSeatCopies(List<StakeRecord> records, long epoch,
            Sha256Hash anchorHash, Block anchor, BlockStoreInterface store, long slotsPerEpoch)
            throws BlockStoreException {
        List<StakeRecord> copies = new java.util.ArrayList<>(records.size());
        long anchorChainlength = -1L;
        try {
            anchorChainlength = store.getRewardChainLength(anchorHash);
        } catch (UnsupportedOperationException unsupported) {
            // Lightweight fixture/proxy stores fall back to the block header.
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "seat basis chainlength is not readable for " + anchorHash, e);
        }
        if (anchorChainlength < 0 && anchor != null) {
            anchorChainlength = rewardChainlengthOf(anchor);
        }
        NetworkParameters params = null;
        try {
            params = store.getParams();
        } catch (UnsupportedOperationException unsupported) {
            params = null;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "seat basis parameters are not readable for " + anchorHash, e);
        }
        AncestryFold.Derived derived = null;
        if (anchorHash != null && anchorChainlength >= 0 && params != null
                && hasRewardAncestryLink(anchor)) {
            try {
                AncestryFold fold = AncestryFold.walk(anchorHash, anchorChainlength, store,
                        params);
                if (fold != null && fold.isComplete()) {
                    derived = fold.derive(store);
                }
            } catch (UnsupportedOperationException unsupported) {
                derived = null;
            } catch (TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                throw new TransientCheckException(
                        "seat basis ancestry is not readable for " + anchorHash, e);
            }
        }
        long basisBound = anchorChainlength >= 0
                ? BlockStoreInterface.activeSetPositionBound(anchorChainlength, epoch,
                        slotsPerEpoch)
                : -1L;
        for (StakeRecord record : records) {
            if (record == null || record.getPubkey() == null) {
                continue;
            }
            try {
                copies.add(EpochBasisStakeIdentity.canonical(record.getAmount(),
                        record.getPubkey(), Utils.HEX.encode(record.getPubkey()), record,
                        basisBound, derived, store, params));
            } catch (TransientCheckException e) {
                throw e;
            } catch (Exception e) {
                throw new TransientCheckException(
                        "seat basis identity is unavailable for "
                                + Utils.HEX.encode(record.getPubkey()), e);
            }
        }
        return copies;
    }

    /**
     * True when {@code anchor} carries a reward header that names an earlier
     * reward position. Minimal fixture and bootstrap beacons may have a
     * readable chainlength without an ancestry link (or no reward header at
     * all); the seat read still canonicalizes their rows from local identity,
     * but must not turn those synthetic anchors into a fail-closed ancestry
     * read. A real anchor with a linked header still fails closed on a hole.
     */
    private static boolean hasRewardAncestryLink(Block anchor) {
        if (anchor == null || anchor.getBlockType() == BlockType.BLOCKTYPE_INITIAL
                || anchor.getTransactions() == null || anchor.getTransactions().isEmpty()
                || anchor.getTransactions().get(0).getData() == null) {
            return false;
        }
        try {
            RewardInfo ri = new RewardInfo().parseChecked(
                    anchor.getTransactions().get(0).getData());
            if (ri == null || ri.getChainlength() < 0) {
                return false;
            }
            Sha256Hash prev = ri.getPrevRewardHash();
            return prev != null && !Sha256Hash.ZERO_HASH.equals(prev);
        } catch (Exception unreadable) {
            return false;
        }
    }

    private static byte[] encodeValidatorSnapshot(List<StakeRecord> active) {
        StringBuilder sb = new StringBuilder();
        for (StakeRecord v : active) {
            if (sb.length() > 0) {
                sb.append(';');
            }
            // F1: the snapshot is the election set, so it must carry the
            // proposer-identity facts the reveal check uses. Encoding only
            // pubkey:amount turned every snapshotted committed validator into
            // an "uncommitted" seed on the proposer/verifier path. The block
            // hash lets a reader recover the commitment from STAKE ancestry
            // when the inline field is absent.
            Sha256Hash txHash = v.getTxHash();
            boolean seed = v.getBlockHash() == null
                    && (txHash != null
                            || net.bigtai.store.GenesisValidatorSeeds
                                    .configuredSeed(v.getPubkey()) != null);
            if (seed && txHash == null) {
                txHash = net.bigtai.store.GenesisValidatorSeeds.seedMarker(v.getPubkey());
            }
            // The freeze also preserves the immutable stake identity the
            // canonical leak replay and bond/payee rules need: credentials, the
            // origin tx hash (or synthetic seed marker), the activation epoch
            // and an explicit seed flag. Encoding only the election fields
            // reconstructed a credential-less, negative-activation record whose
            // leak record bytes and seed-replacement arithmetic disagreed with
            // the live stake row.
            sb.append(Utils.HEX.encode(v.getPubkey())).append(':').append(v.getAmount().longValue())
                    .append(':').append(v.getBlockHash() == null ? ""
                            : Utils.HEX.encode(v.getBlockHash().getBytes()))
                    .append(':').append(v.getRandaoCommitment() == null ? ""
                            : Utils.HEX.encode(v.getRandaoCommitment()))
                    .append(':').append(v.getLeaseEndEpoch())
                    .append(':').append(v.getWithdrawalCredentials() == null ? ""
                            : Utils.HEX.encode(v.getWithdrawalCredentials()))
                    .append(':').append(txHash == null ? "" : txHash)
                    .append(':').append(v.getActivatedEpoch())
                    .append(':').append(seed ? '1' : '0');
        }
        return sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * C7: freeze the validator set for {@code epoch}, keyed by the beacon that
     * confirmed the boundary crossing.
     *
     * <p>When the election epoch is active the set is derived from the chain AS
     * OF that epoch ({@code getActiveStakeDeposits(epoch)}), not from "the epoch
     * this node has reached" — the old input made two nodes at different
     * confirmation heights freeze different sets for the same epoch.
     *
     * <p>The shared {@code validators_<epoch>} row is refreshed from chain state
     * on every write (it is a bootstrap/evidence fallback, and a losing
     * sibling's row must be replaced by the winner's); the boundary-keyed row
     * is the one the ancestry-bound read path prefers.
     */
    public static void snapshotValidatorsForEpoch(long epoch, Sha256Hash boundaryBeacon,
            BlockStoreInterface store, long slotsPerEpoch) throws BlockStoreException {
        // The boundary's CHAIN epoch is its reward chainlength / slotsPerEpoch;
        // deriving it here keeps every caller chain-scoped instead of silently
        // skipping the write.
        Long boundaryChainEpoch = null;
        if (boundaryBeacon != null) {
            long chainlength = store.getRewardChainLength(boundaryBeacon);
            if (chainlength < 0) {
                Block boundary = store.get(boundaryBeacon);
                chainlength = boundary != null ? rewardChainlengthOf(boundary) : -1L;
            }
            if (chainlength >= 0) {
                boundaryChainEpoch = chainlength / Math.max(1L, slotsPerEpoch);
            }
        }
        snapshotValidatorsForEpoch(epoch, boundaryBeacon, store, slotsPerEpoch, boundaryChainEpoch);
    }

    /**
     * {@code boundaryChainEpoch} is the boundary beacon's CHAIN epoch (its
     * reward chainlength / slotsPerEpoch), not a wall-clock slot epoch. The
     * active set is queried with that chain epoch so a deposit still inside its
     * activation delay cannot be frozen into the election. The boundary-keyed
     * row carries a {@code _chain} domain suffix.
     *
     * <p>
     * K6 follow-up (second review): the boundary row is ALWAYS derived from
     * chain state on the writer's branch, never copied from the shared
     * {@code validators_<epoch>} row. The shared row is written once, so after a
     * reorg it can still hold the losing branch's set; copying it into the
     * winner's boundary key froze that stale set into the winner's election.
     * The boundary row is also OVERWRITTEN, because a losing sibling may already
     * have written the same key from a different stake table.
     */
    public static void snapshotValidatorsForEpoch(long epoch, Sha256Hash boundaryBeacon,
            BlockStoreInterface store, long slotsPerEpoch, Long boundaryChainEpoch) throws BlockStoreException {
        if (epoch < 0 || boundaryChainEpoch == null) {
            // No chain epoch: the reader derives the set lazily from the
            // boundary beacon's reward position instead.
            return;
        }
        // N4: freeze the set from the boundary beacon's own ancestry, never from
        // this node's confirmed-tip flags (and with no unconfirmed fallback). A
        // node that has confirmed fewer sibling blocks must not freeze a smaller
        // set for the same boundary.
        List<StakeRecord> eligible;
        if (store instanceof net.bigtai.store.StakeEligibilityReader reader) {
            eligible = boundaryBeacon != null
                    ? reader.getEligibleStakeDepositsOnAncestry(boundaryChainEpoch, boundaryBeacon)
                    : reader.getEligibleStakeDeposits(boundaryChainEpoch);
        } else {
            // Lightweight fixture/proxy stores only expose the capped view.
            eligible = boundaryBeacon != null
                    ? store.getActiveStakeDepositsOnAncestry(boundaryChainEpoch, boundaryBeacon)
                    : store.getActiveStakeDeposits(boundaryChainEpoch);
        }
        if (eligible == null || eligible.isEmpty()) {
            return;
        }
        if (boundaryBeacon != null) {
            // The ancestry read already excluded branch exits/slashes. Clear
            // this node's mutable lifecycle flags on the copies so seat
            // eligibility depends only on that branch membership, never on a
            // locally-applied (possibly unconfirmed) exit/slash column.
            eligible = chainMembershipCopies(eligible);
        }
        // Seat selection is a branch-keyed state machine: the seat/lease list
        // frozen for epoch-1 on this ancestry is the previous state, and the
        // eligible stake at this boundary is the candidate/incumbent input.
        // On a cold start (or a test boundary with no prior beacon) bootstrap
        // seats with uniform staggered leases.
        List<StakeRecord> seated;
        Block boundaryBlock = boundaryBeacon == null ? null : store.get(boundaryBeacon);
        Sha256Hash previousBoundary = boundaryBlock == null ? null
                : RandaoService.boundaryHashAtOrBelowSlotEpoch(boundaryBlock, epoch,
                        slotsPerEpoch, store);
        List<StakeRecord> previousSeats = previousBoundary == null ? null
                : readFrozenSeatSnapshot(epoch - 1, previousBoundary, store);
        if (epoch <= 0 || previousSeats == null || previousSeats.isEmpty()) {
            seated = net.bigtai.core.StakeWeights.bootstrapSeats(epoch, eligible);
        } else {
            seated = net.bigtai.core.StakeWeights.deriveSeats(epoch, previousSeats, eligible);
        }
        // Never freeze an EMPTY set: with no fallback the epoch two epochs later
        // would have no proposer for any slot, no beacons would confirm, no new
        // snapshot would be written — an unrecoverable halt.
        if (seated.isEmpty()) {
            return;
        }
        byte[] encoded = encodeValidatorSnapshot(seated);
        if (boundaryBeacon != null) {
            store.savePosState("posvalidators", boundarySnapshotKey(epoch, boundaryBeacon), encoded);
        }
        // The shared row is a bootstrap/evidence fallback. It must describe THIS
        // branch (the one being confirmed), not whatever losing sibling happened
        // to write first: a reorg unwind deliberately keeps the shared row, so
        // "write once" left it stale for the evidence path. The winner's writer
        // refreshes it from chain state (second-review K6 residual).
        store.savePosState("posvalidators", "validators_" + epoch, encoded);
    }

    /**
     * Read the exact branch-keyed seat snapshot frozen for {@code epoch}.
     * Unlike the historical validator-set fallback this does not recompute a
     * stateless set, because the next lease transition needs the exact
     * incumbent lease ends from this branch. Returns null when absent.
     */
    private static List<StakeRecord> readFrozenSeatSnapshot(long epoch, Sha256Hash boundary,
            BlockStoreInterface store) throws BlockStoreException {
        if (epoch < 0 || boundary == null) {
            return null;
        }
        byte[] raw = store.getPosState("posvalidators", boundarySnapshotKey(epoch, boundary));
        if (raw == null) {
            // Legacy pre-chain-domain key, retained only for a warm-up row.
            raw = store.getPosState("posvalidators", legacyBoundarySnapshotKey(epoch, boundary));
        }
        return raw == null ? null : decodeSnapshot(raw);
    }

    /**
     * C7: drop the snapshots frozen for {@code epoch} when its boundary beacon is
     * unconfirmed by a reorg. Without this a snapshot taken on a losing branch
     * permanently changes this node's expected proposers.
     */
    public static void deleteValidatorSnapshot(long epoch, Sha256Hash boundaryBeacon, BlockStoreInterface store)
            throws BlockStoreException {
        deleteValidatorSnapshot(epoch, boundaryBeacon, null, store);
    }

    /**
     * K6 (2026-11-29 review): only the LOSING branch's boundary-keyed row is
     * removed. The shared {@code validators_<epoch>} row is kept (it is a
     * bootstrap/evidence fallback and may describe the winning branch).
     */
    public static void deleteValidatorSnapshot(long epoch, Sha256Hash boundaryBeacon, Long boundaryChainEpoch,
            BlockStoreInterface store) throws BlockStoreException {
        if (epoch < 0) {
            return;
        }
        if (boundaryBeacon != null) {
            store.deletePosState("posvalidators", boundarySnapshotKey(epoch, boundaryBeacon));
            // Drop the pre-chain-domain row as well so a stale sibling row does
            // not linger.
            store.deletePosState("posvalidators", legacyBoundarySnapshotKey(epoch, boundaryBeacon));
        }
    }

    /**
     * C7: the snapshot frozen by the beacon that confirmed {@code epoch}'s
     * boundary.
     */
    public static List<StakeRecord> getValidatorSnapshot(long epoch, Sha256Hash boundary,
            BlockStoreInterface store) {
        return getValidatorSnapshot(epoch, boundary, store, SLOTS_PER_EPOCH_DEFAULT);
    }

    /**
     * C7 + K6 follow-up: boundary-aware read.
     *
     * <p>
     * The reader only trusts the {@code _chain} boundary row. If that row is
     * missing its writer has not run yet, the set is derived from the boundary
     * beacon's OWN reward chainlength — the same chain epoch the writer would
     * have used. It is never taken from the shared {@code validators_<epoch>}
     * row, whose derivation domain is ambiguous and which may still hold a
     * losing branch's set.
     */
    public static List<StakeRecord> getValidatorSnapshot(long epoch, Sha256Hash boundary,
            BlockStoreInterface store, long slotsPerEpoch) {
        return getBoundaryValidatorSnapshot(epoch, boundary, store, slotsPerEpoch);
    }

    /**
     * Boundary-only snapshot read used by consensus verification. There is no
     * fallback to the node-local shared {@code validators_<epoch>} row: an
     * absent boundary or an underivable/empty boundary set is an empty chain
     * fact, and callers must fail closed / defer instead of reading local state.
     */
    public static List<StakeRecord> getBoundaryValidatorSnapshot(long epoch, Sha256Hash boundary,
            BlockStoreInterface store, long slotsPerEpoch) {
        // N3 (2026-11-30 review): the shared `validators_<epoch>` row is never a
        // fallback. It is a node-local write with an ambiguous derivation (and
        // can hold a losing branch's set), so including it made the same
        // beacon's snapshot depend on this node's local confirmation progress.
        // An absent boundary or an underivable/empty boundary set is an empty
        // chain fact; callers fall back to the ancestry-derived live set.
        if (epoch < 0 || boundary == null) {
            return new java.util.ArrayList<>();
        }
        try {
            byte[] raw = store.getPosState("posvalidators", boundarySnapshotKey(epoch, boundary));
            if (raw != null) {
                return decodeSnapshot(raw);
            }
            List<StakeRecord> derived = deriveBoundarySnapshot(epoch, boundary, store, slotsPerEpoch);
            return derived != null ? derived : new java.util.ArrayList<>();
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // H1 (2026-12-09 review): an unreadable snapshot is missing chain
            // state. An empty list made the caller fall back to a different set.
            throw new net.bigtai.server.data.TransientCheckException(
                    "validator snapshot is not derivable for epoch " + epoch, e);
        }
    }

    /**
     * Derives a boundary snapshot from the boundary beacon's chain position.
     * Returns null when the beacon, its reward info, or the active set cannot
     * be read — the caller must then fall back to the shared row (bootstrap).
     *
     * <p>H-12 (phase-2 review): this is a READ path. It must never persist the
     * derived set: a verification/evidence read (or a replay on a store that is
     * not the election writer) would otherwise mutate the node's election state
     * as a side effect. Only the confirm-time writer
     * ({@link #snapshotValidatorsForEpoch}) saves a snapshot.
     */
    private static List<StakeRecord> deriveBoundarySnapshot(long epoch, Sha256Hash boundary,
            BlockStoreInterface store, long slotsPerEpoch) {
        if (slotsPerEpoch <= 0) {
            return null;
        }
        try {
            Block beacon = store.get(boundary);
            if (beacon == null || beacon.getTransactions() == null || beacon.getTransactions().isEmpty()) {
                return null;
            }
            RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
            if (ri == null) {
                return null;
            }
            long boundaryChainEpoch = ri.getChainlength() / slotsPerEpoch;
            // N4: the derived set is the anchor's chain view, not this node's
            // confirmed-tip view. getActiveStakeDeposits would exclude deposits
            // whose STAKE block this node has not marked confirmed yet and then
            // fall back to the unconfirmed rows when the filter empties the set.
            List<StakeRecord> eligible;
            if (store instanceof net.bigtai.store.StakeEligibilityReader reader) {
                eligible = reader.getEligibleStakeDepositsOnAncestry(boundaryChainEpoch, boundary);
            } else {
                eligible = activeStakeDepositsAtAnchor(boundaryChainEpoch, beacon, store);
            }
            if (eligible == null || eligible.isEmpty()) {
                return null;
            }
            // See snapshotValidatorsForEpoch: the ancestry read is the branch
            // membership fact; mutable local lifecycle columns must not remove
            // a seated validator from the derived set.
            eligible = canonicalSeatCopies(eligible, epoch, boundary, beacon, store,
                    slotsPerEpoch);
            // The derived read must produce the SAME seat state the writer
            // would freeze: a lease-aware transition from the prior epoch's
            // branch-keyed snapshot, or a staggered-lease bootstrap when there
            // is no prior snapshot (cold start/tests). Returning the raw
            // eligible list here dropped leaseEndEpoch and let a missing row
            // silently change the active set/proposer order.
            Sha256Hash previousBoundary = RandaoService.boundaryHashAtOrBelowSlotEpoch(beacon, epoch,
                    slotsPerEpoch, store);
            List<StakeRecord> previousSeats = previousBoundary == null ? null
                    : readFrozenSeatSnapshot(epoch - 1, previousBoundary, store);
            List<StakeRecord> seated;
            if (epoch <= 0 || previousSeats == null || previousSeats.isEmpty()) {
                seated = net.bigtai.core.StakeWeights.bootstrapSeats(epoch, eligible);
            } else {
                seated = net.bigtai.core.StakeWeights.deriveSeats(epoch, previousSeats, eligible);
            }
            if (seated.isEmpty()) {
                return null;
            }
            // Deliberately no savePosState here: see this method's javadoc (H-12).
            return seated;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // H1 (2026-12-09 review): a read failure is missing chain state, not
            // "no snapshot". Returning null let the caller use a different set.
            throw new net.bigtai.server.data.TransientCheckException(
                    "boundary snapshot is not derivable for epoch " + epoch, e);
        }
    }

    private static List<StakeRecord> decodeSnapshot(byte[] raw) {
        String t = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
        List<StakeRecord> list = new java.util.ArrayList<>();
        if (t.isEmpty()) {
            return list;
        }
        for (String part : t.split(";")) {
            String[] fields = part.split(":", -1);
            if (fields.length == 2) {
                // F1: a legacy pubkey:amount row carries no STAKE block hash
                // and no RANDAO commitment. Decoding it as a record with both
                // fields absent turned a committed validator into an
                // "uncommitted" genesis seed, so this node accepted the
                // deterministic bootstrap reveal while a node deriving the
                // same boundary from chain state required the committed
                // preimage. Fail closed (defer) until the row is regenerated
                // by a writer that carries the proposer-identity facts.
                throw new TransientCheckException(
                        "legacy validator snapshot record lacks proposer identity fields");
            }
            if ((fields.length != 4 && fields.length != 5 && fields.length != 9)
                    || fields[0].isEmpty()) {
                throw new TransientCheckException("malformed validator snapshot record");
            }
            StakeRecord record = new StakeRecord(Utils.HEX.decode(fields[0]),
                    java.math.BigInteger.valueOf(Long.parseLong(fields[1])), null);
            if (!fields[2].isEmpty()) {
                try {
                    record.setBlockHash(Sha256Hash.wrap(fields[2]));
                } catch (Exception e) {
                    throw new TransientCheckException("malformed validator snapshot stake block", e);
                }
            }
            if (!fields[3].isEmpty()) {
                byte[] commitment;
                try {
                    commitment = Utils.HEX.decode(fields[3]);
                } catch (Exception e) {
                    throw new TransientCheckException("malformed validator snapshot commitment", e);
                }
                if (commitment.length != AttestationData.MAX_RANDAO_FIELD_BYTES) {
                    // Never downgrade a malformed commitment to "uncommitted".
                    throw new TransientCheckException(
                            "validator snapshot commitment has invalid length " + commitment.length);
                }
                record.setRandaoCommitment(commitment);
            }
            if (fields.length == 5 || fields.length == 9) {
                try {
                    record.setLeaseEndEpoch(Long.parseLong(fields[4]));
                } catch (NumberFormatException e) {
                    throw new TransientCheckException("malformed validator snapshot lease", e);
                }
            }
            if (fields.length == 9) {
                if (!fields[5].isEmpty()) {
                    try {
                        record.setWithdrawalCredentials(Utils.HEX.decode(fields[5]));
                    } catch (Exception e) {
                        throw new TransientCheckException(
                                "malformed validator snapshot credentials", e);
                    }
                }
                if (!fields[6].isEmpty()) {
                    try {
                        record.setTxHash(Sha256Hash.wrap(fields[6]));
                    } catch (Exception e) {
                        throw new TransientCheckException(
                                "malformed validator snapshot stake tx hash", e);
                    }
                }
                try {
                    record.setActivatedEpoch(Long.parseLong(fields[7]));
                } catch (NumberFormatException e) {
                    throw new TransientCheckException(
                            "malformed validator snapshot activation epoch", e);
                }
                boolean seed;
                if ("1".equals(fields[8])) {
                    seed = true;
                } else if ("0".equals(fields[8])) {
                    seed = false;
                } else {
                    throw new TransientCheckException(
                            "malformed validator snapshot seed marker");
                }
                if (seed) {
                    if (record.getBlockHash() != null) {
                        throw new TransientCheckException(
                                "genesis-seed validator snapshot carries a stake block");
                    }
                    if (record.getTxHash() == null) {
                        record.setTxHash(net.bigtai.store.GenesisValidatorSeeds
                                .seedMarker(record.getPubkey()));
                    }
                    if (record.getActivatedEpoch() < 0) {
                        record.setActivatedEpoch(0L);
                    }
                }
            }
            list.add(record);
        }
        return list;
    }

    /** The immutable active-validator snapshot for {@code epoch}, or null if not yet written. */
    public static List<StakeRecord> getValidatorSnapshot(long epoch, BlockStoreInterface store) {
        try {
            byte[] raw = epoch >= 0 ? store.getPosState("posvalidators", "validators_" + epoch) : null;
            if (raw == null) {
                return null;
            }
            return decodeSnapshot(raw);
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            // H1 (2026-12-09 review): an unreadable shared snapshot is missing
            // chain state, not "not yet written".
            throw new net.bigtai.server.data.TransientCheckException(
                    "shared validator snapshot is not derivable for epoch " + epoch, e);
        }
    }

    /**
     * Pure, deterministic stake-weighted proposer selection over the full
     * 32-byte selection seed mixed with the slot. Also used by beacon validation to
     * verify that a beacon's signer is the actual slot proposer.
     */
    public static long selectProposerForSlot(long slot, List<StakeRecord> validators, byte[] mix) {
        if (validators.isEmpty()) return -1;

        // Single-proposer election (chain-scoped): the FIRST (lowest-pubkey)
        // snapshot validator proposes EVERY slot; the rest attest only. Keeps a
        // one-proposer deployment from leaving half the slots empty (and removes
        // the transient cross-node selection disagreement that forks the slot).
        if (SINGLE_PROPOSER) {
            // 2026-12-21 review item 16: a deterministic rotation keeps a
            // one-proposer chain alive when its validator is offline, without
            // deriving the sole slot from key order (a staker could grind a
            // lower key). 0 keeps the legacy behaviour.
            if (SINGLE_PROPOSER_ROTATION_SLOTS <= 0) {
                return 0;
            }
            return (int) Math.floorMod(slot / SINGLE_PROPOSER_ROTATION_SLOTS, validators.size());
        }

        BigInteger totalStake = BigInteger.ZERO;
        for (StakeRecord v : validators) {
            totalStake = totalStake.add(StakeService.effectiveBalance(v));
        }
        if (totalStake.signum() <= 0) return -1;

        byte[] mixBytes = mix != null ? mix : new byte[32];
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(mixBytes.length + 8);
        buf.put(mixBytes);
        buf.putLong(slot);
        byte[] seedBytes = Sha256Hash.of(buf.array()).getBytes();
        BigInteger seed = new BigInteger(1, seedBytes);

        // Weighted selection: the proposer is chosen with probability
        // proportional to effective (capped) stake, not uniformly per validator.
        BigInteger pick = seed.mod(totalStake);
        BigInteger acc = BigInteger.ZERO;
        for (int i = 0; i < validators.size(); i++) {
            acc = acc.add(StakeService.effectiveBalance(validators.get(i)));
            if (pick.compareTo(acc) < 0) {
                return i;
            }
        }
        return validators.size() - 1;
    }

    /**
     * Deterministic fee surplus of a block: sum over non-coinbase transactions
     * of (BIG input value − BIG output value) where positive. Used to compute
     * the epoch reward from the CONFIRMED blocks a beacon references, so both
     * the proposer and every validator derive the same expected payout from
     * chain state instead of trusting a declaration.
     */
    /**
     * 2026-12-19 review: {@link NetworkParameters#equals} compares only the
     * concrete class and id, so two parameter instances that differ in
     * {@code hardeningChainlength}, an overridden {@code isHardeningActive},
     * {@code orderSettlementChain} or {@code defaultFee} compared equal and
     * reused each other's cached fee across a rule boundary. The key is now an
     * immutable snapshot of every fact the calculation reads, plus the
     * parameter instance identity (compared with {@code ==}) for any other
     * parameter-derived rule such as genesis classification.
     */
    private static final class FeeSurplusKey {
        private final Sha256Hash blockHash;
        private final long settlementChainlength;
        private final boolean orderSettlementChain;
        private final boolean hardeningActive;
        private final long defaultFee;
        private final String feeSchedule;
        private final NetworkParameters paramsIdentity;

        private FeeSurplusKey(Sha256Hash blockHash, long settlementChainlength, NetworkParameters params) {
            this.blockHash = blockHash;
            this.settlementChainlength = settlementChainlength;
            this.paramsIdentity = params;
            this.orderSettlementChain = params != null && params.orderSettlementChain();
            this.hardeningActive = params != null && params.isHardeningActive(settlementChainlength);
            this.defaultFee = params != null ? params.getDefaultFee() : 0L;
            this.feeSchedule = params != null && params.isFeeScheduleActive()
                    ? params.getFeeSchedule().canonicalString() : "";
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof FeeSurplusKey other)) {
                return false;
            }
            return settlementChainlength == other.settlementChainlength
                    && orderSettlementChain == other.orderSettlementChain
                    && hardeningActive == other.hardeningActive
                    && defaultFee == other.defaultFee
                    && java.util.Objects.equals(feeSchedule, other.feeSchedule)
                    && paramsIdentity == other.paramsIdentity
                    && java.util.Objects.equals(blockHash, other.blockHash);
        }

        @Override
        public int hashCode() {
            return java.util.Objects.hash(blockHash, settlementChainlength,
                    orderSettlementChain, hardeningActive, defaultFee, feeSchedule,
                    System.identityHashCode(paramsIdentity));
        }
    }

    private static final java.util.Map<FeeSurplusKey, java.math.BigInteger> FEE_SURPLUS_CACHE =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Legacy/test convenience overload. Production callers must pass the
     * confirming beacon's chainlength via
     * {@link #computeFeeSurplus(Block, BlockStoreInterface, NetworkParameters, long)};
     * a node-local confirmed tip must never decide whether the escrow split is
     * active (2026-12-22 review item 24).
     */
    public static java.math.BigInteger computeFeeSurplus(Block block, BlockStoreInterface store,
            NetworkParameters params) throws Exception {
        return computeFeeSurplus(block, store, params, 0L);
    }

    /**
     * Deterministic fee surplus evaluated at the beacon's settlement
     * chainlength. The settlement height is a chain fact supplied by the
     * proposer/verifier/confirmation call site; it is never derived from this
     * node's current confirmed tip. The cache key includes the settlement
     * height and parameters so a value computed before an activation boundary
     * (or with different chain parameters) can never be reused across it.
     */
    public static java.math.BigInteger computeFeeSurplus(Block block, BlockStoreInterface store,
            NetworkParameters params, long settlementChainlength) throws Exception {
        if (block == null || block.getTransactions() == null) {
            return java.math.BigInteger.ZERO;
        }
        FeeSurplusKey key = new FeeSurplusKey(block.getHash(), settlementChainlength, params);
        java.math.BigInteger cached = FEE_SURPLUS_CACHE.get(key);
        if (cached != null) {
            return cached;
        }
        java.math.BigInteger surplus = java.math.BigInteger.ZERO;
        for (Transaction tx : block.getTransactions()) {
            if (tx.isCoinBase() || tx.getInputs() == null) {
                continue;
            }
            java.math.BigInteger txIn = java.math.BigInteger.ZERO;
            java.math.BigInteger txOut = java.math.BigInteger.ZERO;
            for (TransactionOutput out : tx.getOutputs()) {
                if (out.getValue().isBIG()) {
                    txOut = txOut.add(out.getValue().getValue());
                }
            }
            for (TransactionInput in : tx.getInputs()) {
                Coin inValue = null;
                TransactionOutput connected = in.getOutpoint().getConnectedOutput();
                if (connected != null) {
                    inValue = connected.getValue();
                } else {
                    UTXO utxo = store.getTransactionOutput(
                            in.getOutpoint().getBlockHash(), in.getOutpoint().getTxHash(),
                            in.getOutpoint().getIndex());
                    if (utxo == null) {
                        // A bootstrap UTXO of a FOREIGN chain (genesis-CSV
                        // distribution) lives under that chain's genesis
                        // outpoint. When the input's containing block is a
                        // known INITIAL block that is NOT this chain's own
                        // genesis, the input belongs to the foreign chain: its
                        // fees can never resolve here, so skip it instead of
                        // failing the epoch-fee computation. Deterministic:
                        // every node on
                        // this chain classifies the same outpoint identically.
                        Sha256Hash inBlockHash = in.getOutpoint().getBlockHash();
                        Block inBlock = inBlockHash == null ? null : store.get(inBlockHash);
                        boolean foreignRoot = inBlock != null
                                && inBlock.getBlockType() == BlockType.BLOCKTYPE_INITIAL
                                && !inBlockHash.equals(UtilGeneseBlock.createGenesis(params).getHash());
                        if (foreignRoot) {
                            continue;
                        }
                        // An unresolvable input of a LOCALLY known block must
                        // PROPAGATE (fail closed), never contribute zero —
                        // otherwise nodes with different UTXO availability
                        // would compute different fee totals and disagree on
                        // the same beacon.
                        throw new net.bigtai.exception.BlockStoreException(
                                "Cannot resolve input UTXO for fee computation: " + in.getOutpoint());
                    }
                    inValue = utxo.getValue();
                }
                if (inValue != null && inValue.isBIG()) {
                    txIn = txIn.add(inValue.getValue());
                }
            }
            // One canonical surplus rule shared with block validation, mempool
            // admission and BlockSaveService: subtract declared escrow and
            // bridge burn before treating the remainder as fee revenue.
            java.math.BigInteger s = net.bigtai.server.fee.TransactionFeeAccounting
                    .feeSurplus(tx, txIn, txOut, params, settlementChainlength);
            if (s.signum() > 0) {
                surplus = surplus.add(s);
            }
        }
        if (FEE_SURPLUS_CACHE.size() > 8192) {
            FEE_SURPLUS_CACHE.clear();
        }
        FEE_SURPLUS_CACHE.put(key, surplus);
        return surplus;
    }

    /**
     * The set of blocks already rewarded by a previous EPOCH-START beacon within
     * the reward window, walked back the reward chain. Only epoch-start beacons
     * (signed slot % SLOTS_PER_EPOCH == 0, see {@link #isEpochStartBeacon})
     * reward blocks, so only their reference sets count — a block
     * referenced/confirmed by a mid-epoch beacon is NOT yet rewarded and remains
     * eligible for this epoch's payout.
     */
    /**
     * 2026-12-22 review item 29: a re-reward is a permanent verifier rejection,
     * so an unreadable predecessor must FAIL CLOSED (the caller then proposes
     * with no references) instead of silently returning a partial set that
     * re-rewards a block. A PRUNED predecessor is the normal end of the walk.
     */
    static java.util.Set<Sha256Hash> previousEpochRewarded(Sha256Hash prevRewardHash,
            BlockStoreInterface store, long slotsPerEpoch) throws BlockStoreException {
        java.util.Set<Sha256Hash> rewarded = new java.util.HashSet<>();
        Sha256Hash cursor = prevRewardHash;
        java.util.Set<Sha256Hash> visited = new java.util.HashSet<>();
        int walkCount = 0;
        while (cursor != null && visited.add(cursor)
                && walkCount < net.bigtai.params.NetworkParameters.CHAINLENGTH_CUTOFF) {
            walkCount++;
            if (Sha256Hash.ZERO_HASH.equals(cursor)) {
                break;
            }
            Block prevBeacon = store.get(cursor);
            if (prevBeacon == null) {
                if (store.isBlockPruned(cursor)) {
                    break; // a pruned node cannot prove the older set
                }
                throw new BlockStoreException(
                        "previous epoch reward beacon is unavailable: " + cursor);
            }
            if (prevBeacon.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                break;
            }
            RewardInfo prevRi;
            try {
                prevRi = new RewardInfo().parseChecked(prevBeacon.getTransactions().get(0).getData());
            } catch (Exception e) {
                throw new BlockStoreException(
                        "previous epoch reward header is unreadable: " + cursor, e);
            }
            if (prevRi == null) {
                throw new BlockStoreException(
                        "previous epoch reward header is empty: " + cursor);
            }
            if (prevRi.getBlocks() != null && isEpochStartBeacon(prevBeacon, prevRi, slotsPerEpoch)) {
                // Only references actually accepted on that beacon's branch were
                // rewarded; a declared-but-vetoed reference must stay eligible.
                rewarded.addAll(net.bigtai.server.service.base.ReferenceVerdicts
                        .acceptedReferencesOnBeacon(store, cursor, prevRi.getBlocks()));
            }
            cursor = prevRi.getPrevRewardHash();
        }
        return rewarded;
    }

    /**
     * 2026-12-22 review item 29: keep only references this node can PROVE. The
     * verifier defers a reference whose block or evaluation row is missing, so
     * a proposer that includes one builds a beacon every peer defers.
     */
    static List<Sha256Hash> resolvableReferences(List<Sha256Hash> selected, BlockStoreInterface store)
            throws BlockStoreException {
        if (selected == null || selected.isEmpty()) {
            return List.of();
        }
        List<Sha256Hash> out = new java.util.ArrayList<>(selected.size());
        for (Sha256Hash hash : selected) {
            if (store.get(hash) == null || store.getBlockEvaluationsByhashs(hash) == null) {
                continue;
            }
            out.add(hash);
        }
        return out;
    }

    public Block proposeBeaconBlock(long slot, PQKey proposerKey, BlockStoreInterface store) throws Exception {
        long epoch = getEpochForSlot(slot);

        // PROPOSAL SERIALIZATION: while an unconfirmed child of the confirmed
        // tip waits to confirm, another beacon on that same parent is only a
        // same-chainlength sibling. GHOST ignores zero-weight children, so the
        // confirmed-parent gate further below never fires for this shape and
        // every elected proposer adds one more sibling until one confirms (the
        // observed 4-8 sibling bursts). Skip instead — attesting continues, the
        // pending child confirms within a slot or two, and the next proposer
        // extends it linearly. Bounded per confirmed tip so a stuck child can
        // never freeze proposals (see shouldSerializeProposal).
        TXReward tipReward = cacheBlockService.getMaxConfirmedReward(store);
        if (tipReward != null
                && shouldSerializeProposal(store, tipReward.getBlockHash(), tipReward.getChainLength() + 1)) {
            log.info("propose: an unconfirmed child of the confirmed tip {} is pending — skipping slot {} "
                    + "to serialize proposals", tipReward.getBlockHash(), slot);
            return null;
        }

        // ONE fork-choice snapshot for the whole proposal: the GHOST root, its
        // head (the reward parent) and the two DAG tips are captured from a
        // single walk. Reading GHOST three times (tips, reward parent, signed
        // dagStateRoot) let a concurrent state change make them disagree — the
        // beacon's reward parent then did not match its DAG parents, so peers
        // whose walk could not reach prevRewardHash left it non-chain.
        // The fork-choice snapshot is rooted at the highest LIVE justified
        // checkpoint (fallback finalized, then genesis). When justification is
        // stalled that root is far behind the confirmed tip and the walk returns
        // a stale head. The old code then forced the REWARD parent to the
        // confirmed tip while keeping the stale DAG parents (trunk/branch), a
        // reward/DAG parent mismatch peers cannot connect (the beacon lands
        // non-chain), and consecutive slots re-proposed on the same confirmed
        // parent as siblings (mesh fork). Re-root the WHOLE snapshot at the
        // confirmed tip when the justified root is behind it, so the reward
        // parent and the DAG tips come from ONE consistent view and the next
        // beacon EXTENDS the fork-choice winner instead of forking it.
        TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(store);
        Sha256Hash ghostRoot;
        Sha256Hash ghostHead;
        Block trunk;
        Block branch;
        try {
            ghostRoot = ghostService.getDagRoot(store);
            try {
                if (ghostRoot == null
                        || store.getRewardChainLength(ghostRoot) < maxConfirmedReward.getChainLength()) {
                    ghostRoot = maxConfirmedReward.getBlockHash();
                }
            } catch (Exception e) {
                ghostRoot = maxConfirmedReward.getBlockHash();
            }
            List<Sha256Hash> tips = ghostService.getTwoTips(ghostRoot, store);
            if (tips.isEmpty()) return null;
            ghostHead = tips.get(0);
            trunk = store.get(tips.get(0));
            branch = tips.size() > 1 ? store.get(tips.get(1)) : trunk;
        } catch (Exception e) {
            log.debug("Fork-choice tip selection failed: {}", e.getMessage());
            return null;
        }
        if (trunk == null || branch == null) return null;

        Block beaconBlock = Block.createBlock(networkParameters, trunk, branch);
        beaconBlock.setBlockType(BlockType.BLOCKTYPE_BEACON);
        // PoS fork choice: use the SAME captured GHOST head as the DAG tips
        // above, so the reward parent and the DAG parents name one fork-choice
        // view. The head may be an unconfirmed beacon (no txreward row yet);
        // its chainlength is read from its own RewardInfo below.
        Sha256Hash prevRewardHash = ghostHead != null ? ghostHead : maxConfirmedReward.getBlockHash();
        // RECOVERY GUARD: never build BELOW the confirmed tip. When the
        // justified/finalized checkpoints are absent or stale, the GHOST walk
        // can wander into an old reward branch and return a head far behind the
        // confirmed chain (observed on the prod L0 mesh: proposals at
        // chainlength 9405 while the confirmed tip was 17328, so every proposal
        // was built on the stale branch and could never confirm — the chain
        // froze). Anchoring on the confirmed tip is always valid and lets the
        // chain advance again.
        try {
            long ghostCl = store.getRewardChainLength(prevRewardHash);
            if (ghostCl < maxConfirmedReward.getChainLength()) {
                log.warn("propose: GHOST head cl={} is behind the confirmed tip cl={} — building on the confirmed tip",
                        ghostCl, maxConfirmedReward.getChainLength());
                prevRewardHash = maxConfirmedReward.getBlockHash();
            }
        } catch (Exception e) {
            log.debug("propose: ghost/confirmed tip comparison failed: {}", e.getMessage());
        }
        // CONFIRMED-PARENT GATE. txreward.chainlength is raise-only: a beacon
        // unwound by a reorg keeps its old (>= tip) length with confirmed=false,
        // so the comparison above cannot distinguish a live GHOST head from an
        // orphaned sibling. Building on an unconfirmed parent (or racing other
        // lagging proposers to build siblings on it) is exactly the stale-head
        // fan that starves confirmation: only one child can ever confirm, the
        // rest become chain-queue backlog the driver must drain, and the
        // proposer's next turn is again stale. Skip the slot instead — attesting
        // still happens, the parent confirms within a slot or two, and the next
        // proposer extends it linearly (measured: confirmed length 12 in 900s
        // vs ~1 beacon per slot once proposals serialize).
        try {
            if (prevRewardHash != null
                    && !net.bigtai.server.service.CanonicalConfirmation.isConfirmed(prevRewardHash, store)) {
                log.warn("propose: GHOST head {} is not confirmed locally yet — skipping slot {} "
                        + "until it confirms (confirmed tip cl={})",
                        prevRewardHash, slot, maxConfirmedReward.getChainLength());
                return null;
            }
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            log.debug("propose: confirmed-head check failed: {}", e.getMessage());
            return null;
        }
        // 2026-12-09 review: derive the elected proposer from the reward parent
        // the beacon will actually name. Reading the set/index/seed from the
        // confirmed tip (or the DAG trunk) made a tip that advanced during this
        // proposal produce a beacon whose parent-based verifier elects a
        // different proposer, so the honest beacon is rejected.
        Block electionParent = store.get(prevRewardHash);
        if (electionParent == null) {
            return null;
        }
        List<StakeRecord> validators = selectionValidators(slot, electionParent, store, slotsPerEpoch());
        byte[] proposerMix = net.bigtai.server.service.RandaoService.seedForAncestry(electionParent,
                slot, slotsPerEpoch(), store);
        if (proposerMix == null) {
            return null;
        }
        long proposerIdx = selectProposerForSlot(slot, validators, proposerMix);
        if (proposerIdx < 0 || proposerIdx >= validators.size()) {
            return null;
        }
        // chainlength from the parent's own RewardInfo (works for unconfirmed
        // GHOST heads that have no txreward row yet), falling back to the
        // confirmed-chain length.
        long chainlength = store.getRewardChainLength(prevRewardHash) + 1;
        if (chainlength <= 0) {
            try {
                Block prevBlock = store.get(prevRewardHash);
                if (prevBlock != null && prevBlock.getTransactions() != null && !prevBlock.getTransactions().isEmpty()) {
                    net.bigtai.core.RewardInfo prevRi = new net.bigtai.core.RewardInfo()
                            .parseChecked(prevBlock.getTransactions().get(0).getData());
                    chainlength = prevRi != null ? prevRi.getChainlength() + 1 : maxConfirmedReward.getChainLength() + 1;
                } else {
                    chainlength = maxConfirmedReward.getChainLength() + 1;
                }
            } catch (Exception e) {
                chainlength = maxConfirmedReward.getChainLength() + 1;
            }
        }
        RewardInfo rewardInfo = new RewardInfo();
        rewardInfo.setChainlength(chainlength);
        rewardInfo.setPrevRewardHash(prevRewardHash);
        if (net.bigtai.server.service.BridgeLightClientCommitments
                .isCheckpointChainlength(chainlength, networkParameters.getSlotsPerEpoch())) {
            try {
                rewardInfo.setValidatorSetHash(
                        net.bigtai.server.service.BridgeLightClientCommitments
                                .validatorSetHashForBoundary(store,
                                        chainlength / networkParameters.getSlotsPerEpoch(),
                                        prevRewardHash, chainlength));
            } catch (Exception e) {
                log.warn("Propose: could not derive bridge validator-set commitment at chainlength {}: {}",
                        chainlength, e.getMessage());
            }
            if (networkParameters != null && networkParameters.isBridgeLightClientEnabled()
                    && rewardInfo.getValidatorSetHash() == null) {
                log.warn("Propose: skipping boundary beacon at chainlength {} because its bridge "
                        + "validator-set commitment is unavailable", chainlength);
                return null;
            }
        }
        net.bigtai.server.service.base.ReferenceVerdicts.Result proposalVerdict = null;
        try {
            // Reference the DAG blocks (token creation, orders, transfers, ...)
            // so they are confirmed on the reward chain — matching the reward
            // service's block collection.
            ServiceBaseConnect serviceBase = new ServiceBaseConnect(serverConfiguration, networkParameters,
                    cacheBlockService, jsonmapper, handlerRegistry);
            // Per-cycle conflict cache: a beacon must not reuse conflict results
            // from a previous slot on this thread once the confirmed state moved
            // on. The reference collection fills it incrementally per candidate.
            // The token binds this cycle's results to the confirmed head so the
            // paired connect reuses them (same token) instead of re-reading the
            // UTXO set; a moved confirmed head yields a different token and a
            // fresh resolution.
            String conflictCacheToken = maxConfirmedReward.getBlockHash() + ":" + maxConfirmedReward.getChainLength();
            // Keep this thread's conflict resolutions while the confirmed head
            // is unchanged (see retainConflictCache) instead of re-resolving
            // every unconfirmed outpoint against the DB each slot.
            net.bigtai.server.service.base.ServiceBaseConfirmation.retainConflictCache(conflictCacheToken);
            long prevChainLength = store.getRewardChainLength(prevRewardHash);
            long cutoffheight = serviceBase.getRewardCutoffHeight(prevRewardHash, store);
            Set<net.bigtai.server.core.BlockWrap> blocks = new HashSet<>();
            List<BlockType> ordertypes = ServiceBaseReward.rewardEligibleBlockTypes(networkParameters);
            // The epoch-start beacon must REWARD every block confirmed during its
            // epoch (a block may already be confirmed by a mid-epoch beacon that
            // referenced it), so it collects already-confirmed blocks too and then
            // subtracts the blocks a previous epoch-start beacon already rewarded.
            boolean epochStart = getSlotInEpoch(slot) == 0;
            long refStartMs = System.currentTimeMillis();
            // Wall-clock deadline for this proposal: the first proposalDeadlineFraction
            // of the slot window. Past it we drop the expensive full sweep so the
            // beacon still gets out on time instead of forking the chain.
            long deadlineMs = slotIntervalMs > 0
                    ? (long) (slotIntervalMs * Math.min(Math.max(proposalDeadlineFraction, 0.05), 0.95))
                    : SLOT_DURATION_MS / 2;
            long trunkStart = System.currentTimeMillis();
            serviceBase.dagBlockHashesFrom(blocks, serviceBase.getBlockWrap(trunk.getHash(), store), cutoffheight,
                    prevChainLength, ordertypes, true, true, epochStart, store);
            long trunkMs = System.currentTimeMillis() - trunkStart;
            long branchStart = System.currentTimeMillis();
            serviceBase.dagBlockHashesFrom(blocks, serviceBase.getBlockWrap(branch.getHash(), store), cutoffheight,
                    prevChainLength, ordertypes, true, true, epochStart, store);
            long branchMs = System.currentTimeMillis() - branchStart;
            // Reference EVERY eligible unconfirmed block above the cutoff (not
            // just the trunk/branch tip paths), so sibling batch blocks from all
            // producers are confirmed instead of orphaned forever.
            long refElapsedMs = System.currentTimeMillis() - refStartMs;
            long allUnconfirmedMs = 0;
            if (refElapsedMs < deadlineMs) {
                long allStart = System.currentTimeMillis();
                serviceBase.addAllUnconfirmedBlocks(blocks, cutoffheight, ordertypes, true, store,
                        lastBeaconRefs, rewardInfo.getChainlength(), prevRewardHash);
                allUnconfirmedMs = System.currentTimeMillis() - allStart;
            } else {
                log.warn(
                        "Beacon proposal reference sweep over deadline ({}ms >= {}ms) at slot {}; skipping addAllUnconfirmedBlocks",
                        refElapsedMs, deadlineMs, slot);
            }
            long sweepMs = System.currentTimeMillis() - refStartMs;
            // DIAG (temporarily unconditional): the proposer's reference-set
            // size is the exact number the beacon will carry; a ~0 here is
            // invisible in every other metric and directly explains stalled
            // confirmations.
            log.info("Beacon propose diag: slot={} refs={} sweep={}ms trunk={}ms branch={}ms allUnconfirmed={}ms "
                    + "addAllUnconfirmed={}", slot, blocks.size(), sweepMs, trunkMs, branchMs, allUnconfirmedMs,
                    refElapsedMs < deadlineMs);
            // Publish this cycle's conflict resolutions for the connect to reuse.
            net.bigtai.server.service.base.ServiceBaseConfirmation.publishConflictCache(conflictCacheToken);
            // Head-independent hand-off: the paired connect may run after the
            // confirmed head moved (multi-validator meshes), which misses the
            // token-keyed cache above and forces a full 300-900ms re-scan.
            net.bigtai.server.service.base.ServiceBaseConfirmation
                    .publishLatestSweep(conflictCacheToken, net.bigtai.server.service.base.ServiceBaseConfirmation
                            .snapshotConflictCache());
            if (epochStart) {
                java.util.Set<Sha256Hash> prevRewarded = previousEpochRewarded(prevRewardHash, store,
                        slotsPerEpoch());
                blocks.removeIf(bw -> prevRewarded.contains(bw.getBlock().getHash()));
            }
            // K2 (2026-12-04 review): the beacon must carry the SAME bounded,
            // deterministic reference set the confirmation pass settles. The
            // sweep can produce hundreds of references; paying fees for all of
            // them while confirmation settles at most MAX_PER_CYCLE made the
            // F1 payout check fail at confirm on loaded epoch-start beacons.
            java.util.Set<Sha256Hash> candidateRefs = serviceBase.getHashSet(blocks);
            java.util.List<Sha256Hash> selectedRefs;
            try {
                // C1: resolve the proposal's declaration through the SAME
                // ordered pre-confirm verdict the verifier and confirmation
                // consume, applying the veto BEFORE the 40-reference cap so
                // vetoed candidates cannot starve a valid candidate behind
                // them. An omitted declared reference is deferred, not counted
                // in the fee total.
                SettlementReferences.BeaconSettlement proposal = SettlementReferences.resolveForProposal(
                        candidateRefs, networkParameters.orderSettlementChain(),
                        rewardInfo.getChainlength(), rewardInfo.getPrevRewardHash(), store, serviceBase,
                        null);
                proposalVerdict = proposal.verdict();
                selectedRefs = new java.util.ArrayList<>(proposal.selectedReferences());
            } catch (net.bigtai.server.data.TransientCheckException
                    | net.bigtai.exception.VerificationException.MissingDependencyException
                    | BlockStoreException resolutionFailure) {
                // Missing state for the rank/verdict: fall back to the same
                // deterministic hash bound, then apply the shared verdict once.
                // If that also cannot be evaluated, propose no unproven
                // reference rather than a beacon every peer would defer.
                java.util.List<Sha256Hash> fallback = candidateRefs.stream()
                        .map(Sha256Hash::toString)
                        .sorted().limit(SettlementReferences.MAX_PER_CYCLE)
                        .map(Sha256Hash::wrap).collect(java.util.stream.Collectors.toList());
                try {
                    fallback = resolvableReferences(fallback, store);
                    proposalVerdict = SettlementReferences.evaluateForBeacon(fallback, candidateRefs,
                            rewardInfo.getChainlength(), rewardInfo.getPrevRewardHash(), store, serviceBase);
                    selectedRefs = new java.util.ArrayList<>(proposalVerdict.accepted());
                } catch (Exception evaluationFailure) {
                    selectedRefs = java.util.List.of();
                }
            }
            selectedRefs = resolvableReferences(selectedRefs, store);
            rewardInfo.setBlocks(new java.util.HashSet<>(selectedRefs));
            lastBeaconRefs = new java.util.HashSet<>(rewardInfo.getBlocks());
        } catch (Exception e) {
            log.debug("Beacon block reference collection failed, using empty set: {}", e.getMessage());
            rewardInfo.setBlocks(new HashSet<>());
        }

        Transaction tx = new Transaction(networkParameters);
        tx.setData(rewardInfo.toByteArray());
        beaconBlock.setLastMiningRewardBlock(rewardInfo.getChainlength());
        beaconBlock.addTransaction(tx);

        // The epoch's fee pool is paid out by the PROPOSER in the first beacon
        // of the epoch — never in a competing beacon from every node. The pool
        // is recomputed from the CONFIRMED blocks this beacon references
        // (RewardInfo.getBlocks), so validators derive the same expected payout
        // deterministically from chain state instead of trusting a declaration.
        java.math.BigInteger epochFeePool = java.math.BigInteger.ZERO;
        if (getSlotInEpoch(slot) == 0) {
            for (Sha256Hash h : rewardInfo.getBlocks()) {
                // Use the SAME verdict fee the verifier enforces. The final
                // fallback for legacy summaries must fail closed instead of
                // silently omitting an accepted reference's fee (which would
                // propose a beacon the verifier rejects as underpaid).
                java.math.BigInteger fee = proposalVerdict == null ? null : proposalVerdict.feeSurplus(h);
                if (fee == null) {
                    Block referenced = store.get(h);
                    if (referenced == null) {
                        throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                                "reward reference body is missing for fee pool: " + h);
                    }
                    fee = computeFeeSurplus(referenced, store, networkParameters,
                            rewardInfo.getChainlength());
                }
                epochFeePool = epochFeePool.add(fee);
            }
            if (epochFeePool.compareTo(java.math.BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
                throw new net.bigtai.exception.VerificationException.InvalidTransactionException(
                        "Epoch fee pool exceeds the bounded SlotData.feePool value: " + epochFeePool);
            }
            if (epochFeePool.compareTo(java.math.BigInteger.ZERO) > 0) {
                // The split is computed over the epoch's SELECTION SNAPSHOT,
                // restricted to the validators that actually attested the
                // rewarded epoch (two epochs back — fully confirmed, matching the
                // snapshot lag), so the outputs are a deterministic
                // function of chain state.
                // C8: the voter set is keyed by CHAIN epoch (what attestations
                // carry), not by the beacon's wall-clock slot epoch.
                // H1: both the election set and the voter set come from the
                // beacon's PARENT, never from a fresh confirmed-tip read: a tip
                // that advanced during this proposal would otherwise make the
                // payout differ from what every verifier recomputes.
                Block rewardParent = storedRewardParent(beaconBlock, store);
                long splitEpoch = rewardVoterEpoch(beaconBlock, store, slotsPerEpoch());
                List<StakeRecord> splitValidators = rewardParent != null
                        ? selectionValidators(splitEpoch, slot, rewardParent, store, slotsPerEpoch())
                        : new java.util.ArrayList<>();
                for (Transaction rewardTx : epochRewardService.buildEpochRewardTransactions(
                        epochFeePool,
                        splitValidators,
                        rewardVotersFor(beaconBlock, store, slotsPerEpoch()))) {
                    beaconBlock.addTransaction(rewardTx);
                }
                log.info("Epoch reward pool of {} embedded in proposer beacon at slot {}", epochFeePool, slot);
            }
        }

        SlotData slotData = new SlotData(slot, epoch, proposerIdx, trunk.getHash());
        // R12: the epoch-start boundary beacon commits
        // SHA256("BIGT-FSS-COMMIT-V1" || snapshotBodyHash) for the finalized
        // checkpoint strictly below this beacon's chain epoch. Non-boundary and
        // pre-first-finality beacons keep ZERO; an unconfigured chain keeps the
        // pre-protocol ZERO. A missing/unreadable snapshot state defers and we
        // skip this proposal rather than emit a value validation will reject.
        if (!setSnapshotCommitmentForProposal(slotData, slot, chainlength, prevRewardHash, store)) {
            log.warn("propose: snapshot commitment deferred at slot {} chainlength {} — skipping proposal",
                    slot, chainlength);
            return null;
        }
        // 2026-12-23 decision 3: every beacon carries its elected proposer's
        // mandatory RANDAO reveal. It is covered by the beacon commitment and
        // cheap for verifiers to bind to the stake record's committed value.
        StakeRecord electedProposer = proposerIdx >= 0 && proposerIdx < validators.size()
                ? validators.get((int) proposerIdx) : null;
        byte[] proposerReveal = RandaoService.proposerRevealForProposal(electedProposer,
                proposerKey, slot, store);
        if (proposerReveal == null) {
            log.warn("propose: no valid RANDAO proposer reveal for validator index {} at slot {}",
                    proposerIdx, slot);
            return null;
        }
        slotData.setProposerReveal(proposerReveal);
        // The SAME captured root as the tips/reward parent above (single
        // fork-choice snapshot), never a fresh walk.
        slotData.setDagStateRoot(ghostRoot);
        // Inclusion commitment: commit the full attestation set the proposer
        // includes, plus a deterministic root over it in the signed SlotData.
        // C6 (2026-12-09 review): never embed a vote that validation will
        // reject. A newly activated validator (not in the E-2 election set) or
        // a vote past the inclusion window makes the WHOLE beacon invalid, so
        // one such vote can wedge the chain during a finality stall.
        Block attestationParent = storedRewardParent(beaconBlock, store);
        long attestationChainEpoch = attestationParent != null
                ? chainEpochOfAnchor(attestationParent, store, slotsPerEpoch()) : -1L;
        List<StakeRecord> attestationElectionSet = attestationParent != null
                ? selectionValidators(epoch - 2, slot, attestationParent, store, slotsPerEpoch())
                : new java.util.ArrayList<>();
        // 2026-12-23 review item 17: filter the already-embedded votes BEFORE
        // the 180 cap. The old order let a backlog of newest votes fill the cap
        // every beacon while older, still-unembedded votes expired. The
        // survivors are ordered oldest-first so the cap cannot starve them.
        java.util.List<AttestationData> notEmbedded = casperService.notYetEmbedded(
                casperService.getAttestationsForSlot(slot, store), prevRewardHash, store);
        notEmbedded.sort(java.util.Comparator.comparingLong(AttestationData::getSlot));
        List<AttestationData> includedAttestations = CasperService.embeddableAttestations(
                notEmbedded, slot, beaconBlock.getLastMiningRewardBlock(), attestationChainEpoch,
                attestationElectionSet, networkParameters);
        if (attestationParent != null && !includedAttestations.isEmpty()) {
            java.util.Map<Long, AttestationScheduleService.View> schedules = new java.util.HashMap<>();
            java.util.Iterator<AttestationData> it = includedAttestations.iterator();
            while (it.hasNext()) {
                AttestationData candidate = it.next();
                AttestationScheduleService.View view = schedules.get(candidate.getEpoch());
                if (view == null) {
                    view = AttestationScheduleService.forSlot(candidate.getSlot(), attestationParent,
                            store, slotsPerEpoch());
                    schedules.put(candidate.getEpoch(), view);
                }
                if (!view.authentic(candidate, networkParameters)) {
                    it.remove();
                }
            }
        }
        // 2026-12-23 review item 2: the proposer must respect the same
        // transaction byte cap the verifier enforces. Drop the newest votes
        // (the list is oldest-first) until the SlotData transaction fits, with
        // room for the proposer signature added below.
        slotData.setAttestations(includedAttestations);
        fitSlotDataTransaction(networkParameters, slotData);
        includedAttestations = slotData.getAttestations();
        if (getSlotInEpoch(slot) == 0) {
            // Snapshot the fee pool that funded the reward outputs so validators
            // can recompute the exact expected payout deterministically.
            if (epochFeePool.compareTo(java.math.BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
                throw new net.bigtai.exception.VerificationException.InvalidTransactionException(
                        "Epoch fee pool exceeds SlotData.feePool bound: " + epochFeePool);
            }
            slotData.setFeePool(epochFeePool.longValue());
        }
        // Commit the slot data on-chain so validators can scope minting to
        // epoch-start beacons. Added BEFORE signing so the commitment's header
        // (merkle root) covers this transaction with the signature zeroed.
        Transaction slotTx = net.bigtai.core.SlotDataCodec.toTransaction(networkParameters,
                slotData);
        beaconBlock.addTransaction(slotTx);

        if (proposerKey != null) {
            // C-9: the proposer signs the whole-beacon commitment (header with
            // this signature zeroed + RewardInfo), not only the SlotData
            // message hash: the block time and the referenced block set are
            // authenticated too.
            slotData.setProposerSignature(proposerKey
                    .sign(net.bigtai.core.BeaconCommitment.compute(beaconBlock, slotData)).serialize());
            slotTx.setData(net.bigtai.core.SlotDataCodec.encodeCompact(slotData));
            slotTx.resetHash();
            beaconBlock.invalidateTransactionHashes();
        }

        blockSaveService.saveBlock(beaconBlock, store);

        // Register the full signed attestations embedded in this beacon (the
        // same list the proposer committed) so remote validators' votes enter
        // the local GHOST fork-choice weight — the attestation_votes-table
        // read-back carries no signature and would be rejected as
        // unauthenticated, leaving each node's GHOST blind to every other
        // validator's vote and permanently forking the beacon chain.
        casperService.processSlot(slot, beaconBlock.getHash(), includedAttestations, store);

        log.info("Beacon block proposed at slot {} by validator {} (epoch {}, chainlength {})",
                slot, proposerIdx, epoch, chainlength);
        return beaconBlock;
    }

    /**
     * Trims the newest attestations until the SlotData transaction fits the
     * verifier's transaction cap WITH room for the largest canonical proposer
     * signature bundle. The verifier accepts any canonical bundle up to
     * the maximum canonical proposer PQ signature bundle, so the
     * old hardcoded 16 KiB reserve let a signed beacon exceed the cap and be
     * rejected by every honest peer.
     */
    /** Largest canonical PQ proposer SignatureBundle wire size (ML-DSA-87 + SLH-DSA-SHA2-256s). */
    public static final int MAX_PROPOSER_SIGNATURE_BYTES = 2
            + (3 + net.bigtai.crypto.pq.PQConstants.ML_DSA_87_SIGNATURE_BYTES)
            + (3 + net.bigtai.crypto.pq.PQConstants.SLH_DSA_256S_SIGNATURE_BYTES);
    /** Largest canonical PQ validator key wire size (prefixed dual-suite KeyBundle). */
    public static final int MAX_VALIDATOR_PUBKEY_BYTES = 1 + 2
            + (3 + net.bigtai.crypto.pq.PQConstants.ML_DSA_87_PUBKEY_BYTES)
            + (3 + net.bigtai.crypto.pq.PQConstants.SLH_DSA_256S_PUBKEY_BYTES);

    static void fitSlotDataTransaction(NetworkParameters params, SlotData slotData) throws java.io.IOException {
        long budget = Math.max(0L,
                NetworkParameters.MAX_TX_BYTES - MAX_PROPOSER_SIGNATURE_BYTES);
        while (true) {
            slotData.setAttestationRoot(
                    CasperService.computeAttestationRoot(slotData.getAttestations()));
            Transaction probe = net.bigtai.core.SlotDataCodec.toTransaction(params, slotData);
            if (probe.bitcoinSerialize().length <= budget
                    || slotData.getAttestations() == null
                    || slotData.getAttestations().isEmpty()) {
                break;
            }
            List<AttestationData> trimmed = new java.util.ArrayList<>(slotData.getAttestations());
            trimmed.remove(trimmed.size() - 1);
            slotData.setAttestations(trimmed);
        }
    }

    public void processEpoch(long epoch, BlockStoreInterface store) throws Exception {
        reevaluateFinality(epoch, store);

        // Withdrawals are NOT processed here: bond release must happen at the
        // same chain position on every node, so it is driven by the confirm
        // batch (BlockStoreService.confirmDo), never by this wall-clock tick —
        // bond-spend validation reads the stake table, and a wall-clock release
        // would diverge between nodes that ticked at different times.

        prunePosState(store);

        log.info("Epoch {} ({}) processed: finality updated", epoch, networkParameters.getChainId());
    }

    /**
     * Re-evaluates finality for an already-completed epoch without re-running
     * the prune sweep. Used by the F-11 retry loop: a vote included after its
     * epoch's first tick must still be able to justify it. Idempotent and
     * monotonic ({@code finalizeCheckpoint} never lowers a checkpoint), so the
     * extra evaluations are safe.
     */
    public void reevaluateFinality(long epoch, BlockStoreInterface store) throws Exception {
        casperService.finalizeCheckpoint(epoch, store);
    }

    /**
     * Bounds pos_state growth: records older than the read horizon can no
     * longer influence selection, finality or slashing and are deleted. Runs at
     * each epoch tick, so the node-local side tables (validator
     * snapshots/used slots/checkpoints) never grow unboundedly with chain age.
     *
     * <p>There are two independent floors because pos_state keys live in two
     * domains:
     * <ul>
     *   <li>{@code chainFloor} — the finalized CHAIN epoch (max confirmed reward
     *       chainlength / slotsPerEpoch, ~11k on a live L0). {@code ckpt_<epoch>}
     *       is written with a chain epoch and {@code cl_<chainlength>} with a
     *       chainlength, so both compare against it.</li>
     *   <li>{@code wallFloor} — the WALL-CLOCK epoch
     *       ({@link #getCurrentEpoch()} ≈ 2.7M). {@code validators_} is written
     *       with {@code getEpochForSlot(slot)} and
     *       {@code usedslot_}/{@code slotsight_}/{@code beacon_} with the raw
     *       wall-clock slot. Comparing those against the chain-epoch floor (a
     *       value ~250× smaller) never matched, so they grew without bound.</li>
     * </ul>
     */
    private void prunePosState(BlockStoreInterface store) throws Exception {
        long slotsPerEpoch = slotsPerEpoch();
        net.bigtai.server.service.CasperService.Checkpoint fin =
                casperService == null ? null : casperService.getLastFinalizedCheckpoint(store);
        long chainFloor = 0;
        if (fin != null) {
            chainFloor = Math.max(0, fin.getEpoch() - 1); // node-local casper lookback
        }
        // Node-local caches (Appendix B B7/B7a): not in the root, keep the
        // local lookback needed to serve consensus.
        long wallFloor = pruneFloor(getCurrentEpoch(), CasperService.ATTESTATION_LOOKBACK_EPOCHS);
        pruneSlotKeys(store, "pos", "usedslot_", wallFloor);
        pruneSlotKeys(store, "pos", "slotsight_", wallFloor);
        // chainlen: Derived-recompute marker (one confirmed beacon per
        // chainlength); prune against the node-local finalized floor.
        pruneSlotKeys(store, "chainlen", "cl_", chainFloor);
        // casper: per-epoch checkpoints below the floor (genesis is retained).
        pruneEpochKeys(store, "casper", "ckpt_", chainFloor);
        // The in-memory checkpoint map must be bounded too, not only its rows.
        if (casperService != null) {
            casperService.pruneCheckpointsBelow(chainFloor);
        }

        // R15/R7: every Include-row cleanup is bounded by the finalized
        // checkpoint C's deterministic window, never by the wall clock or the
        // confirmed tip. Missing headers/slots are kept (defer), never guessed.
        if (fin != null && fin.getBlockHash() != null) {
            long finalizedChainlength = store.getRewardChainLength(fin.getBlockHash());
            if (finalizedChainlength > 0) {
                long chainEpochFloor = fin.getEpoch() - SnapshotSelector.epochWindow();
                long checkpointSlot = store.getBlockSlot(fin.getBlockHash());
                if (checkpointSlot >= 0) {
                    long slotEpochFloor = checkpointSlot / slotsPerEpoch
                            - SnapshotSelector.epochWindow();
                    // posvalidators: validators_<slotEpoch>_<boundaryBeacon>[_chain]
                    pruneEpochKeys(store, "posvalidators", "validators_", slotEpochFloor);
                    // slotmap: beacon_<slot>, slot >= C.slot - W_slot
                    long slotFloor = checkpointSlot
                            - SnapshotSelector.slotWindow(slotsPerEpoch);
                    pruneSlotNumberKeys(store, "slotmap", "beacon_", slotFloor);
                }
                // withdraw epoch-keyed rel_/relb_/wep_ and leak epoch keys:
                // epoch >= E_chain(C) - W_epoch.
                pruneWithdrawEpochKeys(store, chainEpochFloor);
                long confirmedBoundary = SnapshotSelector.confirmedWindowStart(
                        finalizedChainlength, slotsPerEpoch);
                pruneLeakKeys(store, chainEpochFloor, confirmedBoundary);
            }
        }
        // attestation: full signed attestations persisted per slot (chain-read).
        pruneAttestationKeys(store);
    }

    /**
     * Prunes persisted full attestations outside the chain-read lookback.
     *
     * <p>Keys are {@code "att_<zero-padded slot>_<pubkeyhex>"} (see
     * {@link CasperService#attestationKey}), where {@code slot} is the
     * wall-clock slot ({@link #getCurrentSlot()}) — NOT an epoch-derived slot.
     * The old bound was {@code finalizedEpoch * slotsPerEpoch}, an epoch-scale
     * value (~88k on a live L0) compared against slot-scale keys (~21.5M), so
     * the range never matched and {@code pos_state} attestations grew without
     * bound. Keep exactly the window the read path can still ask for and drop
     * everything older (lexicographic order == slot order, one statement).
     */
    private void pruneAttestationKeys(BlockStoreInterface store) throws Exception {
        long currentSlot = getCurrentSlot();
        long lookbackSlots = attestationLookbackSlots();
        long floor = pruneFloor(currentSlot, lookbackSlots);
        // F3a: let the bridge capture supermajority link certificates before
        // deleting the votes they are built from, and retain votes for links
        // whose capture failed.
        long retainFrom = net.bigtai.server.service.base.handler
                .BridgeVoteRetentionHookRegistry.retainFromSlot(store, currentSlot, floor);
        if (retainFrom != Long.MAX_VALUE && retainFrom < floor) {
            floor = Math.max(0L, retainFrom);
        }
        store.deletePosStateByServiceKeyRange("attestation", "att_",
                "att_" + String.format("%020d", floor) + "_");
    }

    /** Slots the chain-read attestation lookback ({@code ATTESTATION_LOOKBACK_EPOCHS}) spans. */
    long attestationLookbackSlots() {
        return (long) CasperService.ATTESTATION_LOOKBACK_EPOCHS * slotsPerEpoch();
    }

    /**
     * A prune floor {@code max(0, current - lookback)}, clamped so a fresh
     * chain (or a negative lookback) never underflows into deleting live keys.
     * Static + pure so each floor's scale contract is unit-tested.
     */
    static long pruneFloor(long current, long lookback) {
        return Math.max(0, current - Math.max(0, lookback));
    }

    /**
     * Exclusive upper key bound {@code "att_<slot>_"} below which attestations
     * are pruned. Static + pure so the scale contract is unit-tested.
     */
    static String attestationPruneBeforeKey(long currentSlot, long lookbackSlots) {
        return "att_" + String.format("%020d", pruneFloor(currentSlot, lookbackSlots)) + "_";
    }

    private void pruneEpochKeys(BlockStoreInterface store, String service, String prefix, long floor)
            throws Exception {
        for (String key : store.getPosStateKeysByServicePrefix(service, prefix)) {
            Long epoch = epochFromKey(prefix, key);
            if (epoch != null && epoch < floor) {
                store.deletePosState(service, key);
            }
        }
    }

    /**
     * Leading numeric epoch of an epoch-scoped pos_state key, or null when the
     * key does not start with {@code prefix + digits}.
     *
     * <p>
     * Boundary snapshots are {@code validators_<epoch>_<beacon>_chain}, so the
     * old "parse the whole suffix" rule left every one of them forever. Parsing
     * the leading digits prunes both the shared and the boundary-keyed shapes
     * with one rule.
     */
    static Long epochFromKey(String prefix, String key) {
        if (prefix == null || key == null || !key.startsWith(prefix)) {
            return null;
        }
        int end = prefix.length();
        while (end < key.length() && Character.isDigit(key.charAt(end))) {
            end++;
        }
        if (end == prefix.length()) {
            return null;
        }
        try {
            return Long.parseLong(key.substring(prefix.length(), end));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /**
     * Prunes the inactivity-leak side tables. Epoch-keyed rows use the R15
     * chain-epoch window {@code E_chain(C) - W_epoch}; block-keyed
     * {@code owner_<beacon>} and {@code leakburn_<blockHash>_<txHash>_<index>}
     * rows use the referenced {@code blocks} header chainlength against
     * {@code C.cl - W_confirmed}. A missing header/key is kept (defer), never
     * guessed from the value.
     *
     * <p>C-1 (2026-12-04 review): {@code delta_} rows are NEVER pruned. The
     * chain-derived finality read ({@code CasperService.checkpointStakeSet})
     * reconstructs an anchor's stake by subtracting every v2 (weight-only)
     * leak delta at or before the anchor epoch from the CURRENT amount. A delta
     * older than the finalized epoch is still part of that sum for every
     * reachable anchor above it, so deleting it made the penalty invisible to
     * chain-computed finality and the reconstructed weight too high. They are
     * one row per validator per leak epoch, and leaks are rare.
     *
     * <p>Fourth-review finding 2: {@code pending_<e>} is NEVER pruned either. It
     * is the only record that an application is still owed; deleting it once
     * finality advanced past the epoch would silently skip the leak forever.
     * The basis snapshot for an epoch with a pending marker is likewise
     * retained, because a later retry must compute the same delta.
     */
    private void pruneLeakKeys(BlockStoreInterface store, long chainFloor) throws Exception {
        // Legacy/test hook without a confirmed boundary: prune only epoch keys.
        pruneLeakKeys(store, chainFloor, Long.MIN_VALUE);
    }

    private void pruneLeakKeys(BlockStoreInterface store, long epochFloor, long confirmedBoundary)
            throws Exception {
        for (String key : store.getPosStateKeysByServicePrefix(CasperService.LEAK_SERVICE, "")) {
            if (key == null) {
                continue;
            }
            if (key.startsWith("delta_")) {
                continue; // C-1: still subtracted by every reachable anchor at/after its epoch
            }
            if (key.startsWith("pending_")) {
                continue; // still owed: never pruned (Node-local marker, B21)
            }
            if (key.startsWith("owner_")) {
                if (confirmedBoundary != Long.MIN_VALUE) {
                    Long position = blockHeaderChainlength(store,
                            key.substring("owner_".length()));
                    if (position != null && position < confirmedBoundary) {
                        store.deletePosState(CasperService.LEAK_SERVICE, key);
                    }
                }
                continue;
            }
            if (key.startsWith("leakburn_")) {
                if (confirmedBoundary != Long.MIN_VALUE) {
                    String rest = key.substring("leakburn_".length());
                    int sep = rest.indexOf('_');
                    if (sep > 0) {
                        Long position = blockHeaderChainlength(store, rest.substring(0, sep));
                        if (position != null && position < confirmedBoundary) {
                            store.deletePosState(CasperService.LEAK_SERVICE, key);
                        }
                    }
                }
                continue;
            }
            Long epoch = epochFromKey("applied_epoch_", key);
            if (epoch == null) {
                epoch = epochFromKey("done_", key);
            }
            if (epoch == null) {
                epoch = epochFromKey("fstate_", key);
            }
            if (epoch == null) {
                epoch = epochFromKey("cover_", key);
            }
            if (epoch == null) {
                epoch = epochFromKey("leakb_", key);
            }
            if (epoch == null) {
                epoch = epochFromKey("revert_", key);
            }
            if (epoch == null) {
                epoch = epochFromKey("brevert_", key);
            }
            if (epoch == null) {
                epoch = epochFromKey("baseupto_", key);
                if (epoch != null
                        && store.getPosState(CasperService.LEAK_SERVICE, "pending_" + epoch) != null) {
                    continue;
                }
            }
            if (epoch == null) {
                epoch = epochFromKey("base_", key);
                if (epoch != null
                        && store.getPosState(CasperService.LEAK_SERVICE, "pending_" + epoch) != null) {
                    continue; // still owed: its basis must survive until it applies
                }
            }
            if (epoch != null && epoch < epochFloor) {
                store.deletePosState(CasperService.LEAK_SERVICE, key);
            }
        }
    }

    /**
     * Resolve the {@code blocks} header chainlength of a hash named in a leak
     * key. Missing/unreadable headers return null so the row is kept (defer;
     * R15/B15 never guesses a position).
     */
    private static Long blockHeaderChainlength(BlockStoreInterface store, String blockHashText) {
        if (store == null || blockHashText == null || blockHashText.isEmpty()) {
            return null;
        }
        try {
            Sha256Hash hash = Sha256Hash.wrap(blockHashText);
            net.bigtai.core.BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(hash);
            if (evaluation == null) {
                return null;
            }
            long chainlength = evaluation.getChainlength();
            return chainlength >= 0 ? chainlength : null;
        } catch (Exception missingHeader) {
            return null;
        }
    }

    /**
     * Prunes withdraw epoch-keyed rows ({@code rel_<epoch>},
     * {@code relb_<beaconHash>_<epoch>}, {@code wep_<beaconHex>_<epoch>}) below
     * the R15 chain-epoch window {@code E_chain(C) - W_epoch}. Block-keyed rows
     * and the node-local {@code cursor} are not pruned here.
     */
    private void pruneWithdrawEpochKeys(BlockStoreInterface store, long epochFloor) throws Exception {
        for (String key : store.getPosStateKeysByServicePrefix(
                net.bigtai.server.service.StakeService.WITHDRAW_SERVICE, "")) {
            Long epoch = withdrawEpochFromKey(key);
            if (epoch != null && epoch < epochFloor) {
                store.deletePosState(net.bigtai.server.service.StakeService.WITHDRAW_SERVICE, key);
            }
        }
    }

    /**
     * Leading epoch of an epoch-keyed withdraw row, or null for block-keyed /
     * malformed keys (left alone). {@code rel_<epoch>} carries it after the
     * prefix; {@code relb_<hash>_<epoch>} and {@code wep_<hex>_<epoch>} carry
     * it as the final underscore-separated field.
     */
    static Long withdrawEpochFromKey(String key) {
        if (key == null) {
            return null;
        }
        if (key.startsWith("rel_")) {
            return epochFromKey("rel_", key);
        }
        if (key.startsWith("relb_") || key.startsWith("wep_")) {
            int sep = key.lastIndexOf('_');
            if (sep <= 0 || sep + 1 >= key.length()) {
                return null;
            }
            String tail = key.substring(sep + 1);
            for (int i = 0; i < tail.length(); i++) {
                if (!Character.isDigit(tail.charAt(i))) {
                    return null;
                }
            }
            try {
                return Long.parseLong(tail);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    /** Deletes numeric slot-keyed rows {@code <prefix><slot>} with slot < floor. */
    private void pruneSlotNumberKeys(BlockStoreInterface store, String service, String prefix, long floor)
            throws Exception {
        for (String key : store.getPosStateKeysByServicePrefix(service, prefix)) {
            if (key == null || !key.startsWith(prefix)) {
                continue;
            }
            try {
                long slot = Long.parseLong(key.substring(prefix.length()));
                if (slot < floor) {
                    store.deletePosState(service, key);
                }
            } catch (NumberFormatException ignored) {
                // non-numeric key — leave it
            }
        }
    }

    private void pruneSlotKeys(BlockStoreInterface store, String service, String prefix, long floor)
            throws Exception {
        for (String key : store.getPosStateKeysByServicePrefix(service, prefix)) {
            if (!key.startsWith(prefix)) {
                continue;
            }
            try {
                long slot = Long.parseLong(key.substring(prefix.length()));
                if (slot / slotsPerEpoch() < floor) {
                    store.deletePosState(service, key);
                }
            } catch (NumberFormatException ignored) {
                // non-numeric key — leave it
            }
        }
    }
}
