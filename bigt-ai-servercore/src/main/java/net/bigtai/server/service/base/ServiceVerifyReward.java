package net.bigtai.server.service.base;

import java.util.Collection;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.core.MemoInfo;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TXReward;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.core.ConflictCandidate;
import net.bigtai.server.data.OrderMatchingResult;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.data.TransactionStatus;
import net.bigtai.server.data.TransactionStatusRecord;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.MempoolService;
import net.bigtai.store.BlockStoreInterface;

/*
 * ServiceVerifyReward can accept new reward with referenced blocks with no change of the referenced blocks
 */
public class ServiceVerifyReward extends ServiceBaseConnect {

	private volatile java.util.function.Supplier<BlockStoreInterface> solidifyStoreSupplier;
	public void setSolidifyStoreSupplier(java.util.function.Supplier<BlockStoreInterface> s) {
		this.solidifyStoreSupplier = s;
	}
	private java.util.function.Supplier<BlockStoreInterface> getSolidifyStoreSupplier() {
		return solidifyStoreSupplier;
	}

	private final MempoolService mempoolService;

	/**
	 * ORDER-only mempool work collected while unconfirming a superseded marker
	 * or an abandoned branch. It runs only after the surrounding batch commits,
	 * so a rollback never leaves the old branch's transactions queued.
	 */
	private final java.util.List<Block> deferredMempool = new java.util.ArrayList<>();

	private boolean defersMempoolToCommit() {
		// The reorg/confirm batch holds a database transaction; re-admitting a
		// transaction into the in-memory pool inside it can leave the pool on a
		// branch that then rolls back. Defer on EVERY chain, not only ORDER; the
		// confirm and reorg callers both drain the action after COMMIT.
		return true;
	}

	/**
	 * The post-commit action for work collected by the supersession gates, or
	 * null when there is nothing to re-admit.
	 */
	public Runnable deferredMempoolAction(BlockStoreInterface store) {
		java.util.List<Block> blocks = new java.util.ArrayList<>(deferredMempool);
		deferredMempool.clear();
		java.util.Set<Long> epochs = new java.util.TreeSet<>(deferredCheckpointEpochs);
		deferredCheckpointEpochs.clear();
		java.util.List<Long> rootInvalidations =
				new java.util.ArrayList<>(deferredRootInvalidations);
		deferredRootInvalidations.clear();
		if (blocks.isEmpty() && epochs.isEmpty() && rootInvalidations.isEmpty()) {
			return null;
		}
		net.bigtai.server.service.CasperService casper =
				casperServiceProvider != null ? casperServiceProvider.getIfAvailable() : null;
		return () -> {
			for (Block block : blocks) {
				reMempool(block, store);
			}
			if (casper != null && !epochs.isEmpty()) {
				synchronized (net.bigtai.server.service.ChainStateLock.get()) {
					for (long epoch : epochs) {
						try {
							casper.invalidateCheckpointsFrom(epoch, store);
						} catch (Exception e) {
							logger.warn("Failed to invalidate checkpoints from epoch {} after unconfirm: {}",
									epoch, e.getMessage());
						}
					}
				}
			}
			if (!rootInvalidations.isEmpty()) {
				synchronized (net.bigtai.server.service.ChainStateLock.get()) {
					for (long boundary : rootInvalidations) {
						try {
							if (boundary < 0) {
								net.bigtai.store.SnapshotRootCache.shared().invalidateAll();
							} else {
								net.bigtai.store.SnapshotRootCache.shared()
										.invalidateOnUnconfirmFrom(boundary);
							}
						} catch (Exception e) {
							logger.warn("Failed to invalidate snapshot root cache at chainlength {}: {}",
									boundary, e.getMessage());
						}
					}
				}
			}
		};
	}

	/** FC-2: true while handleNewBestChain re-confirms the winning branch. */
	private boolean inReorgReconnect;

	/**
	 * C-10 (review 2026-12-05): epochs whose cached checkpoints must be dropped
	 * because an unconfirm removed their boundary. Collected by every
	 * {@code unconfirmBlocks} caller (reorg unwind AND the same-slot /
	 * same-chainlength supersession gates) and applied only after commit by
	 * {@link #deferredMempoolAction}.
	 */
	private final java.util.Set<Long> deferredCheckpointEpochs = new java.util.HashSet<>();

	/**
	 * Post-commit authenticated-root invalidation boundaries for unconfirmed
	 * blocks. Empty means no pending invalidation; a {@code -1} entry means the
	 * unwind position was unavailable and the root cache must be cleared
	 * conservatively.
	 */
	private final java.util.List<Long> deferredRootInvalidations =
			new java.util.ArrayList<>();

	/**
	 * Lazily-resolved CasperService for the monotone-finality guard; optional
	 * because this class is constructed manually in several places (tests,
	 * tools) where no Spring context exists — the guard then simply no-ops.
	 */
	private volatile org.springframework.beans.factory.ObjectProvider<net.bigtai.server.service.CasperService> casperServiceProvider;

	public void setCasperServiceProvider(
			org.springframework.beans.factory.ObjectProvider<net.bigtai.server.service.CasperService> p) {
		this.casperServiceProvider = p;
	}

	/**
	 * Validator-snapshot service for the PoS confirm path. The per-epoch
	 * selection state (validators_) is written when a beacon CONFIRMS; in PoS
	 * mode confirmation runs here (verifyRewardChainConfirmReferenced), not via
	 * confirmDo, so this path must freeze the epoch snapshots or proposer
	 * selection falls back to the node-local live set.
	 */
	private volatile org.springframework.beans.factory.ObjectProvider<net.bigtai.server.service.SlotService> slotServiceProvider;

	public void setSlotServiceProvider(
			org.springframework.beans.factory.ObjectProvider<net.bigtai.server.service.SlotService> p) {
		this.slotServiceProvider = p;
	}

	/**
	 * How far below the confirming beacon's chain epoch finality may sit while
	 * still bounding a release. Matches the embedded-attestation lookback: an
	 * older finalized epoch is not derivable from the beacon's own ancestry.
	 */
	private static final long WITHDRAWAL_FINALITY_LAG_EPOCHS =
			net.bigtai.server.service.CasperService.ATTESTATION_LOOKBACK_EPOCHS;

	/**
	 * H2 (2026-12-01 review): the finalized chain epoch ON THE CONFIRMING
	 * BEACON'S ANCESTRY, or {@code -1} when it is not a chain fact yet.
	 *
	 * <p>Bond release deletes stake rows and bonds, which no unwind restores, so
	 * it is bounded by finality. The old bound was
	 * {@code getLastFinalizedCheckpoint(store)} — THIS node's counted finality.
	 * Two nodes confirming the same beacon with different local vote views then
	 * released at different heights (one withheld a release the other made, so
	 * the same spend validated differently). The ancestry-derived epoch is a
	 * function of the beacon alone; no local checkpoint row is read.
	 */
	private long finalizedChainEpoch(BlockStoreInterface store, Block confirmingBeacon) {
		if (confirmingBeacon == null || store == null) {
			return -1L;
		}
		try {
			long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
			long chainEpoch = net.bigtai.server.service.SlotService.chainEpochOfAnchor(
					confirmingBeacon, store, slotsPerEpoch);
			return net.bigtai.server.service.SlotService.finalizedEpochNearChainEpoch(
					confirmingBeacon, store, slotsPerEpoch, chainEpoch, WITHDRAWAL_FINALITY_LAG_EPOCHS);
		} catch (net.bigtai.server.data.TransientCheckException e) {
			// FIN-4/FC-7 (review 2026-12-05): an unreadable ancestry must abort
			// the batch. Returning -1 means "no release", which differs from a
			// peer that could read the same beacon.
			throw e;
		} catch (Exception e) {
			if (e instanceof net.bigtai.exception.BlockStoreException) {
				throw new net.bigtai.server.data.TransientCheckException(
						"withdrawal finality is not readable for the confirming beacon", e);
			}
			return -1L;
		}
	}

	/**
	 * C1b: stake/slash/exit transitions applied at CONFIRM and reverted at
	 * UNCONFIRM. Optional for the same reason as the providers above: this class
	 * is also constructed without a Spring context.
	 */
	private volatile org.springframework.beans.factory.ObjectProvider<net.bigtai.server.service.StakeService> stakeServiceProvider;

	public void setStakeServiceProvider(
			org.springframework.beans.factory.ObjectProvider<net.bigtai.server.service.StakeService> p) {
		this.stakeServiceProvider = p;
	}

	private net.bigtai.server.service.StakeService stakeServiceOrNull() {
		return stakeServiceProvider == null ? null : stakeServiceProvider.getIfAvailable();
	}

	/**
	 * Test-only synchronization hook for the solidity/reconnect boundary in
	 * {@link #handleNewBestChain}: receives phase events
	 * ({@code "materialize-probe-pass"}, {@code "deferred-unsolid:<hash>"},
	 * {@code "unwind-start"}, {@code "reconnect-block"},
	 * {@code "reconnect-failed:<hash>"}) so tests
	 * can assert ordering (e.g. no unwind before the probe passes, no unwind
	 * at all on the retryable path) without random sleeps. Null (default) =
	 * no reporting. Never set on production nodes.
	 */
	private volatile java.util.function.Consumer<String> reconnectHook;

	public void setReconnectHook(java.util.function.Consumer<String> hook) {
		this.reconnectHook = hook;
	}

	private void fireReconnectHook(String event) {
		java.util.function.Consumer<String> hook = reconnectHook;
		if (hook != null) {
			try {
				hook.accept(event);
			} catch (Exception ignored) {
				// Test reporting must never disturb consensus.
			}
		}
	}

	public ServiceVerifyReward(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper) {
		this(serverConfiguration, networkParameters, cacheBlockService, jsonmapper, null);
	}

	public ServiceVerifyReward(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper, MempoolService mempoolService) {
		super(serverConfiguration, networkParameters, cacheBlockService, jsonmapper);
		this.mempoolService = mempoolService;
		setMempoolService(mempoolService);
	}

	public ServiceVerifyReward(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper, MempoolService mempoolService,
			net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry sharedHandlerRegistry) {
		super(serverConfiguration, networkParameters, cacheBlockService, jsonmapper, sharedHandlerRegistry);
		this.mempoolService = mempoolService;
		setMempoolService(mempoolService);
	}

	private static final Logger logger = LoggerFactory.getLogger(ServiceVerifyReward.class);

	/** Log the per-beacon connect breakdown when a beacon references this many blocks. */
	private static final int PERF_CONNECT_LOG_MIN_REFS = Integer.getInteger("perf.connectLogMinRefs", 20);

	/** pos_state service holding the one-confirmed-beacon-per-slot markers. */
	private static final String SLOTMAP_SERVICE = "slotmap";

	/**
	 * ONE CONFIRMED BEACON PER SLOT (plan/fix-pos-beacon-forks.md §6.2). Two
	 * beacons for the same slot can only exist as equivocation: during the
	 * pre-snapshot bootstrap window every node elects from its own deposit-view
	 * (SlotService.selectionValidators falls back to the node-local active set
	 * until validators_&lt;epoch&gt; is written), so parallel first-stakes let two
	 * validators each believe they won the same slot. Both are authentic
	 * (bootstrapProposerOk accepts any registered deposit key), both connect —
	 * and the mesh forks from chainlength 1: each side keeps extending its own
	 * head, reorg latency (~solidify, measured &gt; slot interval) cannot keep
	 * up with dual production, attestations split so no finality ever forms,
	 * and the cross-branch spend conflicts wedge the reference sweep
	 * (skipConflict=118 / deadlock-break on a dead sibling).
	 *
	 * <p>The elected proposer is unknowable pre-snapshot (identity checks
	 * stalled prod as image 0.6.8 — see bootstrapProposerOk), but slot
	 * uniqueness is knowable: the slot is signed in the beacon's SlotData.
	 * The rule is arrival-order independent so every node converges on the
	 * same single confirmed beacon per slot:
	 * <ul>
	 * <li>no marker → this beacon may connect and records the marker;</li>
	 * <li>marker == this → idempotent retry;</li>
	 * <li>this &gt; marker (hex order = GhostService's equal-weight tie-break
	 * direction, higher hash wins) → this supersedes: the old marker block is
	 * unconfirmed in the same batch, then this records the marker;</li>
	 * <li>this &lt; marker and the marker block is confirmed → REFUSED
	 * (non-retryable VerificationException → fork-choice quarantine): the
	 * losing lineage can never confirm, so its later children cannot rebuild
	 * a parallel branch and the winner's chain grows alone. This refusal is
	 * what converges the mesh — measured: with refusal heads unify and
	 * finality advances (0→16); letting GHOST supersede in both directions
	 * re-admits the loser, the branches re-flap (~55 reorgs) and finality
	 * stalls at 0;</li>
	 * <li>this &lt; marker but the marker block is unconfirmed/absent (stale
	 * marker after a reorg rewind) → the slot reopens and this records.</li>
	 * </ul>
	 *
	 * <p>Callers that already unwound the old chain must not hit the refusal
	 * (it would throw mid-reconnect and collapse the confirmed chain) — the
	 * pre-unwind probe in {@code handleNewBestChainInternal} defers such reorgs.
	 *
	 * @return a two-phase gate: entry-phase result held until confirm
	 *         succeeds (see the call sites in
	 *         {@link #verifyRewardChainConfirmReferenced})
	 */
	private Sha256Hash sameSlotGateEntry(Block beacon, BlockStoreInterface store)
			throws BlockStoreException, VerificationException {
		if (beacon.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
			return null; // only beacons are slot-proposed; reward/mined blocks may share slot numbers
		}
		net.bigtai.core.SlotData sd = slotDataOf(beacon);
		if (sd == null || sd.getSlot() < 0) {
			return null; // genesis — no slot to key on
		}
		Sha256Hash mine = beacon.getHash();
		// F-2 (2026-12-23 review): the canonical confirmed reward row at the
		// candidate's own reward chainlength is the source of truth. The
		// node-local slotmap alias is only a cache: a missing alias must not
		// accept a second confirmed sibling at the slot/height.
		long candidateChainlength = beaconRewardChainlengthForGate(beacon);
		Sha256Hash marker = canonicalSlotMarker(beacon, sd.getSlot(), candidateChainlength, store);
		if (marker == null) {
			return mine;
		}
		if (marker.equals(mine)) {
			return null; // already recorded — idempotent
		}
		net.bigtai.server.service.GhostService.AdoptDecision slotDecision =
				siblingDecision(beacon, marker, true, false, store);
		if (slotDecision == net.bigtai.server.service.GhostService.AdoptDecision.KEEP) {
			throw new VerificationException.ForkChoiceLossException(" .sameSlot is failed: beacon " + mine
					+ " loses slot " + sd.getSlot() + " to confirmed " + marker);
		}
		if (slotDecision != net.bigtai.server.service.GhostService.AdoptDecision.ADOPT) {
			throw new VerificationException.MissingDependencyException(
					" .sameSlot is undecided for slot " + sd.getSlot());
		}
		// Supersede the confirmed marker in the SAME batch as our confirm:
		// never leave two confirmed rows for one slot across a commit.
		unconfirmBeaconAndInterval(store, marker);
		return mine;
	}
	/**
	 * VAL-N18 (2026-12-13 review): when a beacon at the same slot/height is
	 * replaced, unconfirm the whole chainlength interval it owns, not only the
	 * beacon. Its referenced blocks were confirmed at that interval too; leaving
	 * them confirmed kept a branch this node had already abandoned.
	 */
	private void unconfirmBeaconAndInterval(BlockStoreInterface store, Sha256Hash marker)
			throws BlockStoreException {
		long chainlength = store.getRewardChainLength(marker);
		if (chainlength < 0) {
			unconfirmBlocks(store, List.of(marker));
			return;
		}
		// Only blocks whose confirmation provenance is THIS marker belong to
		// this beacon. The height interval itself can contain rows confirmed by
		// another beacon (a competing branch, or a same-height supersession in
		// progress); unconfirming by height alone could revert state on a branch
		// this node is keeping. Legacy rows with no provenance still unconfirm
		// through the marker itself, never by position guesswork.
		List<Sha256Hash> interval = new ArrayList<>();
		interval.add(marker);
		for (Sha256Hash candidate : getBlocksInChainlengthInterval(chainlength, chainlength, store)) {
			if (candidate == null || candidate.equals(marker)) {
				continue;
			}
			if (marker.equals(store.getConfirmingBeacon(candidate))) {
				interval.add(candidate);
			}
		}
		unconfirmBlocks(store, interval);
	}

	/**
	 * Canonical reward-chain confirmation test derived from the block's OWN
	 * RewardInfo chainlength and the unique confirmed-at-height row. This is
	 * independent of a node's mutable per-hash {@code txreward.confirmed} flag.
	 */
	private boolean rewardConfirmedOnCanonicalChain(BlockStoreInterface store, Sha256Hash hash,
			long chainlengthHint) throws BlockStoreException {
		return net.bigtai.server.service.CanonicalConfirmation.isConfirmed(
				hash, store, chainlengthHint);
	}

	/**
	 * F-2: derive the confirmed beacon occupying {@code slot} from canonical
	 * state. The canonical row at the candidate's own reward height is checked
	 * first; a remaining different-height sibling is located through the
	 * canonically-verified local alias or a bounded walk of the confirmed reward
	 * chain. Missing chain state defers rather than opening the slot.
	 */
	private Sha256Hash canonicalSlotMarker(Block beacon, long slot, long candidateChainlength,
			BlockStoreInterface store) throws BlockStoreException {
		if (slot < 0 || store == null) {
			return null;
		}
		if (candidateChainlength >= 0) {
			Sha256Hash sameHeight = canonicalGateMarker(store, candidateChainlength);
			if (sameHeight != null) {
				Block atHeight = store.get(sameHeight);
				net.bigtai.core.SlotData sd = null;
				if (atHeight != null) {
					try {
						sd = net.bigtai.core.SlotDataCodec.of(atHeight);
					} catch (java.io.IOException ignored) {
						// unreadable slot data: do not treat this height as a slot match
					}
				}
				if (sd != null && sd.getSlot() == slot) {
					return sameHeight;
				}
			}
		}
		// Local slotmap alias is only a locator/cache; its marker is accepted
		// only when the canonical confirmed row at the marker's own height names it.
		byte[] raw = store.getPosState(SLOTMAP_SERVICE, "beacon_" + slot);
		if (raw != null && raw.length == 32) {
			try {
				Sha256Hash hint = Sha256Hash.wrap(raw);
				if (rewardConfirmedOnCanonicalChain(store, hint, -1L)) {
					return hint;
				}
			} catch (IllegalArgumentException malformed) {
				// malformed alias: ignore and derive from chain facts
			}
		}
		// Locate the confirmed same-slot beacon by walking the confirmed reward
		// chain. Slots strictly increase along the reward chain, so the walk stops
		// as soon as it passes below the target slot. Incomplete state defers.
		TXReward tip;
		try {
			tip = store.getMaxConfirmedReward();
		} catch (TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			throw new TransientCheckException("confirmed reward tip is unreadable while locating slot "
					+ slot, e);
		}
		if (tip == null || tip.getBlockHash() == null) {
			return null;
		}
		Sha256Hash cursor = tip.getBlockHash();
		int steps = 0;
		while (cursor != null) {
			if (steps++ >= MAX_SLOT_MARKER_WALK) {
				throw new TransientCheckException(
						"confirmed reward walk exceeded bound while locating slot " + slot);
			}
			Block block;
			try {
				block = store.get(cursor);
			} catch (TransientCheckException e) {
				throw e;
			} catch (Exception e) {
				throw new TransientCheckException(
						"confirmed reward block is unreadable while locating slot " + slot, e);
			}
			if (block == null) {
				if (store.isBlockPruned(cursor)) {
					return null;
				}
				throw new TransientCheckException(
						"confirmed reward block is missing while locating slot " + slot);
			}
			if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
				return null;
			}
			net.bigtai.core.SlotData bsd;
			try {
				bsd = net.bigtai.core.SlotDataCodec.of(block);
			} catch (Exception e) {
				throw new TransientCheckException(
						"confirmed reward SlotData is unreadable while locating slot " + slot, e);
			}
			if (bsd != null) {
				if (bsd.getSlot() == slot) {
					return cursor.equals(beacon.getHash()) ? null : cursor;
				}
				if (bsd.getSlot() < slot) {
					return null;
				}
			}
			RewardInfo ri;
			try {
				ri = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
			} catch (Exception e) {
				throw new TransientCheckException(
						"confirmed reward header is unreadable while locating slot " + slot, e);
			}
			if (ri == null || ri.getPrevRewardHash() == null
					|| ri.getPrevRewardHash().equals(cursor)) {
				return null;
			}
			cursor = ri.getPrevRewardHash();
		}
		return null;
	}

	private static final int MAX_SLOT_MARKER_WALK = 4096;

	/**
	 * F-2: the canonical confirmed block at {@code chainlength}, or null when no
	 * confirmed row occupies the height. Read failures defer (transient), never
	 * look like an empty height that would admit a second sibling.
	 */
	private Sha256Hash canonicalGateMarker(BlockStoreInterface store, long chainlength)
			throws BlockStoreException {
		if (store == null || chainlength < 0) {
			return null;
		}
		TXReward row;
		try {
			row = store.getRewardConfirmedAtHeight(chainlength);
		} catch (net.bigtai.server.data.TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			throw new net.bigtai.server.data.TransientCheckException(
					"canonical confirmed reward row is unreadable at chainlength " + chainlength, e);
		}
		return row == null ? null : row.getBlockHash();
	}

	/** Reward chainlength declared by a beacon's own canonical RewardInfo, or -1. */
	private long beaconRewardChainlengthForGate(Block beacon) {
		if (beacon == null || beacon.getTransactions() == null
				|| beacon.getTransactions().isEmpty()
				|| beacon.getTransactions().get(0) == null
				|| beacon.getTransactions().get(0).getData() == null) {
			return -1L;
		}
		try {
			RewardInfo ri = new RewardInfo()
					.parseChecked(beacon.getTransactions().get(0).getData());
			return ri == null ? -1L : ri.getChainlength();
		} catch (Exception e) {
			return -1L;
		}
	}

	/** pos_state service holding the one-confirmed-beacon-per-chainlength markers. */
	private static final String CHAINLENMAP_SERVICE = "chainlen";

	/** Key prefix for a chainlength marker (the reward height, a positive number). */
	private static final String CHAINLEN_KEY_PREFIX = "cl_";

	// sameHeightGateDecision outcomes.
	static final int HEIGHT_GATE_IDEMPOTENT = 0;
	static final int HEIGHT_GATE_RECORD = 1;
	static final int HEIGHT_GATE_SUPERSEDE = 2;
	static final int HEIGHT_GATE_REFUSE = 3;

	/**
	 * ONE CONFIRMED BEACON PER CHAINLENGTH (reward height). The same-slot gate
	 * ({@link #sameSlotGateEntry}) keys on {@code SlotData.slot}, so it cannot
	 * see two beacons that sit at the SAME reward height but occupy DIFFERENT
	 * slots — exactly what happens when a proposer builds on the confirmed tip
	 * it last saw while the previous slot's beacon has not solidified yet: both
	 * beacons carry the same {@code prevRewardHash} and therefore the same
	 * {@code chainlength}. Each node then confirms whichever it received first
	 * (the extend-head fast path), so two nodes report different confirmed heads
	 * at the same chainlength ("head hash mismatch at cl=N").
	 *
	 * <p>The rule is the same deterministic, arrival-order-independent order
	 * used by the slot gate and GHOST's equal-weight tie-break — the HIGHER hash
	 * wins — so every node converges on the same single confirmed beacon per
	 * height:
	 * <ul>
	 * <li>no marker → this beacon may connect and records the marker;</li>
	 * <li>marker == this → idempotent retry;</li>
	 * <li>this &gt; marker and the marker block is confirmed → supersede: the old
	 * marker is unconfirmed in the same batch, then this records;</li>
	 * <li>this &lt; marker and the marker block is confirmed → REFUSED
	 * (non-retryable VerificationException → fork-choice quarantine), so the
	 * losing sibling can never become a second confirmed head at this height;</li>
	 * <li>this &lt; marker but the marker block is unconfirmed/absent (stale
	 * marker after a reorg rewind) → the height reopens and this records.</li>
	 * </ul>
	 *
	 * @return the block hash to record once this beacon confirms, or null when
	 *         nothing must be recorded (non-beacon, genesis/heightless beacon, or
	 *         an idempotent re-confirm).
	 */
	private Sha256Hash sameChainlengthGateEntry(Block beacon, long chainlength, BlockStoreInterface store)
			throws BlockStoreException, VerificationException {
		if (beacon.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
			return null; // only beacons are slot-proposed reward blocks
		}
		if (chainlength <= 0) {
			return null; // genesis / heightless (non-chain) beacon — no height to key on
		}
		Sha256Hash mine = beacon.getHash();
		// F-2: derive the one-confirmed-beacon-per-chainlength marker from the
		// canonical confirmed row, never the node-local cache alias.
		Sha256Hash marker = canonicalGateMarker(store, chainlength);
		if (marker == null) {
			return mine;
		}
		if (marker.equals(mine)) {
			return null; // HEIGHT_GATE_IDEMPOTENT
		}
		net.bigtai.server.service.GhostService.AdoptDecision heightDecision =
				siblingDecision(beacon, marker, true, false, store);
		if (heightDecision == net.bigtai.server.service.GhostService.AdoptDecision.KEEP) {
			throw new VerificationException.ForkChoiceLossException(" .sameChainlength is failed: beacon " + mine
					+ " loses chainlength " + chainlength + " to confirmed " + marker);
		}
		if (heightDecision != net.bigtai.server.service.GhostService.AdoptDecision.ADOPT) {
			throw new VerificationException.MissingDependencyException(
					" .sameChainlength is undecided for chainlength " + chainlength);
		}
		// Supersede the confirmed marker in the SAME batch as our confirm:
		// never leave two confirmed rows for one height across a commit.
		unconfirmBeaconAndInterval(store, marker);
		return mine;
	}

	/**
	 * True when the one-confirmed-beacon-per-chainlength gate would REFUSE this
	 * beacon: a DIFFERENT, already-CONFIRMED beacon with a higher hash owns
	 * {@code chainlength}. Side-effect free and cheap (one {@code pos_state} read
	 * + a hash compare + a confirmed lookup).
	 *
	 * <p>Used to skip the full {@code connect+GHOST} fork choice for a losing
	 * sibling during replay: a REFUSED beacon can never become a confirmed head,
	 * so the fork-choice walk (measured ~2.35 s per beacon, invoked for every one
	 * of the dozens of siblings a storm height carries) is pure waste. The block's
	 * bytes are stored by the caller regardless, so nothing is lost.
	 */
	public boolean chainlengthGateRefuses(Block beacon, long chainlength, BlockStoreInterface store)
			throws BlockStoreException {
		if (beacon.getBlockType() != BlockType.BLOCKTYPE_BEACON || chainlength <= 0) {
			return false;
		}
		Sha256Hash marker = canonicalGateMarker(store, chainlength);
		if (marker == null || marker.equals(beacon.getHash())) {
			return false;
		}
		// A local reconnect optimization may only skip a proven loser. An
		// UNKNOWN fork-choice comparison (incomplete vote walk / missing state)
		// must still run the full connect path (which defers), never quarantine
		// the candidate here.
		return siblingDecision(beacon, marker, true, true, store)
				== net.bigtai.server.service.GhostService.AdoptDecision.KEEP;
	}

	/**
	 * The one equal-length sibling rule shared by confirmation gates and fork
	 * choice. Only a positive ADOPT is permission to supersede a confirmed
	 * marker; KEEP or UNKNOWN must defer/reject, never reorg.
	 */
	private boolean siblingSupersedes(Block candidate, Sha256Hash markerHash, boolean markerConfirmed,
			boolean sameSlot, BlockStoreInterface store) throws BlockStoreException {
		return siblingDecision(candidate, markerHash, markerConfirmed, true, store)
				== net.bigtai.server.service.GhostService.AdoptDecision.ADOPT;
	}

	/**
	 * The one equal-length sibling decision shared by the confirmation gates
	 * and fork choice. Package-visible for the regression test that verifies an
	 * unreadable active-count read is UNKNOWN, never a zero-weight verdict.
	 */
	net.bigtai.server.service.GhostService.AdoptDecision siblingDecision(Block candidate,
			Sha256Hash markerHash, boolean markerConfirmed, boolean validationCounts,
			BlockStoreInterface store) throws BlockStoreException {
		if (!markerConfirmed) {
			return net.bigtai.server.service.GhostService.AdoptDecision.ADOPT;
		}
		// Only a POSITIVE fork-choice decision may supersede/unconfirm a
		// confirmed sibling. An undecided comparison (incomplete votes, missing
		// finality anchor, unreadable auxiliary state) is NOT permission to
		// reorg; defer instead so both nodes keep the same marker.
		Block marker = markerHash == null ? null : store.get(markerHash);
		if (marker == null || candidate == null || store.get(candidate.getHash()) == null) {
			return net.bigtai.server.service.GhostService.AdoptDecision.UNKNOWN;
		}
		long total;
		try {
			total = Math.max(activeValidatorCount(store, markerHash, validationCounts),
					activeValidatorCount(store, candidate.getHash(), validationCounts));
		} catch (RuntimeException e) {
			// M2: an unreadable active-validator count is missing chain state,
			// not zero validators. Returning 0 lowered the majority gate to
			// "tally > 0" and let a transient read failure supersede a
			// confirmed marker. Stay UNKNOWN so the caller defers.
			return net.bigtai.server.service.GhostService.AdoptDecision.UNKNOWN;
		}
		try {
			return net.bigtai.server.service.GhostService.decideSiblingPreference(store,
					markerHash, candidate.getHash(), total, networkParameters);
		} catch (net.bigtai.server.data.TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			return net.bigtai.server.service.GhostService.AdoptDecision.UNKNOWN;
		}
	}

	private long activeValidatorCount(BlockStoreInterface store, Sha256Hash tip,
			boolean validationCounts) {
		if (store == null || tip == null || networkParameters == null) {
			throw new net.bigtai.server.data.TransientCheckException(
					"active validator count inputs are unavailable");
		}
		Block block;
		try {
			block = store.get(tip);
		} catch (net.bigtai.server.data.TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			throw new net.bigtai.server.data.TransientCheckException(
					"active validator count tip is not readable at " + tip, e);
		}
		if (block == null) {
			throw new net.bigtai.server.data.TransientCheckException(
					"active validator count tip block is unavailable at " + tip);
		}
		long slots = networkParameters.getSlotsPerEpoch();
		long epoch;
		try {
			epoch = net.bigtai.server.service.SlotService.chainEpochOfAnchor(block, store, slots);
		} catch (net.bigtai.server.data.TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			throw new net.bigtai.server.data.TransientCheckException(
					"active validator count epoch is not derivable at " + tip, e);
		}
		if (epoch < 0) {
			throw new net.bigtai.server.data.TransientCheckException(
					"active validator count epoch is not derivable at " + tip);
		}
		BlockStoreInterface readStore = validationCounts
				? ReferenceVerdicts.validationView(store, this) : store;
		java.util.List<net.bigtai.core.StakeRecord> active;
		try {
			active = net.bigtai.server.service.SlotService.seatValidatorsForEpoch(epoch, tip,
					readStore, networkParameters.getSlotsPerEpoch());
		} catch (net.bigtai.server.data.TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			throw new net.bigtai.server.data.TransientCheckException(
					"active validator set is not readable at " + tip, e);
		}
		if (active == null) {
			throw new net.bigtai.server.data.TransientCheckException(
					"active validator set is missing at " + tip);
		}
		return active.size();
	}

	/**
	 * Pure decision core of {@link #sameChainlengthGateEntry}, split out so it can
	 * be unit-tested without a store. Direction matches the slot gate and GHOST's
	 * equal-weight tie-break: the HIGHER hash wins. A marker that is not on the
	 * confirmed chain (stale after a reorg rewind) is reopenable in either
	 * direction.
	 */
	static int sameHeightGateDecision(Sha256Hash mine, Sha256Hash marker, boolean markerConfirmed) {
		if (marker == null || mine == null || marker.equals(mine)) {
			return HEIGHT_GATE_IDEMPOTENT;
		}
		boolean mineHigher = mine.toString().compareTo(marker.toString()) > 0;
		if (mineHigher) {
			return markerConfirmed ? HEIGHT_GATE_SUPERSEDE : HEIGHT_GATE_RECORD;
		}
		return markerConfirmed ? HEIGHT_GATE_REFUSE : HEIGHT_GATE_RECORD;
	}

	/**
	 * Solidity probe for the beacon under confirmation. Extracted so a test can
	 * exercise the empty-accepted-set contract without a full chain fixture.
	 */
	/**
	 * Call-scoped reference verdict for the current confirmation. Kept in a
	 * ThreadLocal rather than an instance field so concurrent confirmations (or
	 * nested validation) can never observe another beacon's verdict, while the
	 * protected 2-arg hook remains overridable for test/extension subclasses.
	 */
	private static final ThreadLocal<ReferenceVerdicts.Result> referenceVerdictForSolidity =
			new ThreadLocal<>();

	protected SolidityState checkBeaconSolidity(Block beacon, BlockStoreInterface store)
			throws BlockStoreException {
		return checkBeaconSolidity(beacon, store, referenceVerdictForSolidity.get());
	}

	private SolidityState checkBeaconSolidity(Block beacon, BlockStoreInterface store,
			ReferenceVerdicts.Result current) throws BlockStoreException {
		// Branch-recorded references are already decided on this ancestry; they
		// need neither their old block bodies nor a repeated predecessor check.
		// Declared-but-deferred and newly vetoed references are not confirmed by
		// this beacon either, so they must not be required to solidify (a
		// deferred reference's unavailable dependency must not stall a valid
		// beacon). Newly accepted references still have to be solid.
		java.util.Set<Sha256Hash> recordedReferences = new java.util.LinkedHashSet<>();
		try {
			RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
			if (ri != null && ri.getPrevRewardHash() != null && ri.getBlocks() != null
					&& !ri.getBlocks().isEmpty()) {
				ReferenceVerdicts.BranchRecorded recorded =
						ReferenceVerdicts.recordedOnBranch(store, ri.getPrevRewardHash());
				recordedReferences.addAll(recorded.accepted());
				recordedReferences.addAll(recorded.vetoed());
				if (current != null) {
					for (Sha256Hash deferred : recorded.deferred()) {
						// A previously deferred reference that this beacon explicitly
						// accepted is newly confirmed and still needs solidity.
						if (current.isDeferred(deferred) || current.isVetoed(deferred)) {
							recordedReferences.add(deferred);
						}
					}
					recordedReferences.addAll(current.vetoed());
					recordedReferences.addAll(current.deferred());
				}
			}
		} catch (net.bigtai.exception.VerificationException.MissingDependencyException e) {
			throw e;
		} catch (net.bigtai.exception.VerificationException e) {
			// The normal solidity check reports the malformed reward header.
		} catch (Exception e) {
			throw new net.bigtai.server.data.TransientCheckException(
					"beacon reference summary is not readable", e);
		}
		return newServiceBaseCheck()
				.checkSolidity(beacon, false, ReferenceVerdicts.strictView(store), false, false,
						recordedReferences);
	}

	/**
	 * VX-1 (2026-12-17 review): full re-validation of a block named by a
	 * confirming beacon. Extracted so a membership-focused test can isolate the
	 * accepted-set logic from the block's own content checks.
	 */
	protected SolidityState checkReferencedSolidity(Block block, BlockStoreInterface store)
			throws BlockStoreException {
		return checkReferencedSolidity(block, store, null);
	}

	protected SolidityState checkReferencedSolidity(Block block, BlockStoreInterface store,
			Sha256Hash slashingBranchAnchor) throws BlockStoreException {
		return newServiceBaseCheck()
				.withReferenceSlashAnchor(slashingBranchAnchor)
				.checkReferencedBlockSolidity(block, ReferenceVerdicts.strictView(store));
	}

	/**
	 * R-2 (2026-12-15 review): the authorization carried inside a referenced
	 * block, re-checked at the point of confirmation. Batch-saved blocks take a
	 * producer shortcut that skips this, and an EXIT with no inputs has no
	 * scriptSig for {@link ServiceBaseCheck#transactionSignaturesValid} to
	 * verify. Only the types with embedded authorization need the extra pass.
	 */
	private boolean embeddedAuthorizationValid(Block block, BlockStoreInterface store)
			throws BlockStoreException {
		if (block == null) {
			return false;
		}
		BlockType type = block.getBlockType();
		if (type != BlockType.BLOCKTYPE_EXIT && type != BlockType.BLOCKTYPE_STAKE) {
			return true;
		}
		SolidityState state;
		try {
			state = newServiceBaseCheck()
					.checkFormalBlockSolidity(block, false, ReferenceVerdicts.strictView(store));
		} catch (VerificationException e) {
			// A malformed payload is an invalid block, not a retryable gap.
			return false;
		}
		if (state == null || !state.notSuccessState()) {
			return true;
		}
		if (isRetryableMissingDependency(state)) {
			throw new net.bigtai.exception.VerificationException.MissingDependencyException(
					"referenced " + type + " authorization is not decidable yet: " + block.getHash());
		}
		return false;
	}

	public void verifyRewardChainConfirmReferenced(Block newChainlengthBlock, BlockStoreInterface store)
			throws BlockStoreException {
		// The reference-outcome summary, the branch fact and the confirmed
		// block rows are one atomic commit. Production callers already own a
		// transaction (saveChainConnected / adoptBranchInOwnedBatch); a direct
		// caller gets its own batch so a crash between confirmation and outcome
		// recording can never leave one without the other.
		boolean ownBatch = false;
		try {
			ownBatch = !store.isDatabaseBatchWrite();
		} catch (Exception unsupportedStore) {
			ownBatch = false; // minimal fixture store with no transaction API
		}
		if (ownBatch) {
			store.beginDatabaseBatchWrite();
		}
		try {
			verifyRewardChainConfirmReferencedBody(newChainlengthBlock, store);
			if (ownBatch) {
				store.commitDatabaseBatchWrite();
				ownBatch = false;
			}
		} catch (BlockStoreException | RuntimeException | Error failure) {
			if (ownBatch) {
				try {
					store.abortDatabaseBatchWrite();
				} catch (Exception abortFailure) {
					failure.addSuppressed(abortFailure);
				}
			}
			throw failure;
		} finally {
			if (ownBatch) {
				try {
					store.defaultDatabaseBatchWrite();
				} catch (Exception ignored) {
					// best effort after abort
				}
			}
		}
	}

	private void verifyRewardChainConfirmReferencedBody(Block newChainlengthBlock, BlockStoreInterface store)
			throws BlockStoreException {

		long perfStart = System.currentTimeMillis();
		long perfRequirementsMs = 0, perfSolidifyMs = 0, perfConflictMs = 0, perfSolidifyBlockMs = 0;

		RewardInfo currRewardInfo = new RewardInfo().parseChecked(newChainlengthBlock.getTransactions().get(0).getData());
		Set<Sha256Hash> referrencedBlocks = currRewardInfo.getBlocks();
		// VX-8 (2026-12-17 review): bound the reference set BEFORE any per-hash
		// read/solidify work. The connect-time check exists, but the confirm path
		// is reachable from the sync queue and must not do unbounded I/O for a
		// beacon that was never validated (or was crafted to bypass connect).
		if (referrencedBlocks != null
				&& referrencedBlocks.size() > SettlementReferences.MAX_PER_CYCLE) {
			throw new VerificationException("Referenced block set exceeds the per-cycle limit of "
					+ SettlementReferences.MAX_PER_CYCLE);
		}
		long cutoffHeight = getRewardCutoffHeight(currRewardInfo.getPrevRewardHash(), store);

		// C-2: the chainlength is the reward parent's chainlength + 1. The parent
		// row PROVES the value; the embedded claim must have matched it at
		// connect. Never take a max: a stale/collapsed row must not keep the
		// adopted chain at an arbitrary height, and an embedded claim must not
		// raise it above the parent.
		long parentChainlength = store.getRewardChainLength(currRewardInfo.getPrevRewardHash());
		if (parentChainlength < 0) {
			throw new net.bigtai.exception.VerificationException.MissingDependencyException(
					"reward parent row missing for " + currRewardInfo.getPrevRewardHash());
		}
		long chainlength = parentChainlength + 1;

		// Refuse a known-losing same-slot sibling before any confirm work.
		Sha256Hash slotMarkerToRecord = sameSlotGateEntry(newChainlengthBlock, store);

		// Refuse a known-losing same-CHAINLENGTH sibling before any confirm work
		// (cross-slot proposer race on one reward parent). See
		// sameChainlengthGateEntry — this is what makes an equal-height split
		// structurally impossible instead of relying on the reconcile sweep.
		Sha256Hash chainlenMarkerToRecord = sameChainlengthGateEntry(newChainlengthBlock, chainlength, store);

		// The branch view is the CONFIRMING beacon's reward parent, fixed before
		// this candidate was chosen. Read the recorded outcomes once, before any
		// body-dependent reference check: a pruned node must reach the same
		// accept/veto verdict without loading old block bytes.
		Sha256Hash referenceSlashAnchor = currRewardInfo.getPrevRewardHash();
		ReferenceVerdicts.BranchRecorded recorded = (referrencedBlocks == null || referrencedBlocks.isEmpty())
				? ReferenceVerdicts.recordedOnBranch(store, null)
				: ReferenceVerdicts.recordedOnBranch(store, referenceSlashAnchor);

		// ORDER chains settle a deterministic bounded set (shared with the
		// matcher, virtual payout generation, validation and proposal). The rule
		// is bound to the chain parameters, not to a process-wide handler
		// registry, so two contexts sharing a JVM cannot select it for a
		// non-ORDER chain. A chain without an order book keeps the historical L0
		// selection. Every declared reference that selection omits is carried as
		// explicitly deferred (not vetoed and not accepted).
		final SettlementReferences.BeaconSettlement settlement = SettlementReferences.resolveForBeacon(
				referrencedBlocks, networkParameters.orderSettlementChain(), chainlength,
				referenceSlashAnchor, store, this, recorded);
		final List<Sha256Hash> settlementReferences = settlement.selectedReferences();
		// 2026-12-23 review item 4/8/9: ONE reference verdict at the beacon's
		// chainlength is consumed by reward enforcement, confirmation and the
		// PoS transition set. Evaluate it before the body-dependent checks so a
		// recorded outcome can short-circuit them.
		final ReferenceVerdicts.Result referenceVerdict = settlement.verdict();

		// Check all referenced blocks have their requirements
		long t = System.currentTimeMillis();
		SolidityState solidityState = checkReferencedBlockRequirements(newChainlengthBlock, cutoffHeight,
				store, referenceVerdict, recorded);
		if (solidityState.notSuccessState()) {
			// H7 (2026-12-04 review): a missing referenced block OR a missing
			// prerequisite of one is retryable on EVERY chain, not only ORDER.
			// On L0 the old ORDER-only boundary turned a valid-but-not-yet-local
			// winner into a non-retryable VerificationException, so the fork
			// choice quarantined it until restart. Only a real Invalid verdict is
			// non-retryable.
			if (isRetryableMissingDependency(solidityState)) {
				throw new net.bigtai.exception.VerificationException.MissingDependencyException(
						"checkReferencedBlockRequirements is failed: " + solidityState);
			}
			throw new VerificationException(" checkReferencedBlockRequirements is failed: " + solidityState);
		}
		perfRequirementsMs = System.currentTimeMillis() - t;

		// Solidify only references this beacon will actually confirm. A
		// declared-but-deferred or vetoed reference is not confirmed; touching
		// it here made its missing dependency/unsolid state fail the solidity
		// check (via getAllRequiredBlockHashes) and stalled a valid beacon.
		t = System.currentTimeMillis();
		java.util.Set<Sha256Hash> solidifyHashes = new java.util.LinkedHashSet<>();
		for (Sha256Hash hash : referenceVerdict.accepted()) {
			if (!recorded.isAccepted(hash) && !recorded.isVetoed(hash)) {
				solidifyHashes.add(hash);
			}
		}
		RewardInfo solidifyInfo = rewardInfoWithBlocks(currRewardInfo, solidifyHashes);
		ReferenceVerdicts.Result previousSolidityVerdict = referenceVerdictForSolidity.get();
		referenceVerdictForSolidity.set(referenceVerdict);
		try {
			// FC-2 (review 2026-12-05): during a reorg RECONNECT a pooled connection
			// sees the still-committed old branch, so a parallel solidify would judge
			// referenced blocks against state the unwind has already changed. Stay
			// on the batch connection there. The ordinary extend-head path keeps the
			// parallel path (its parity guard covers state pooled readers can't see).
			solidifyBlocks(solidifyInfo, store, inReorgReconnect ? null : getSolidifyStoreSupplier());

			// Sanity check: No reward blocks are approved
			checkContainsNoRewardBlocks(newChainlengthBlock, store, referenceVerdict, recorded);

			// Check: At this point, predecessors must be solid
			solidityState = checkBeaconSolidity(newChainlengthBlock, store);
		} finally {
			if (previousSolidityVerdict == null) {
				referenceVerdictForSolidity.remove();
			} else {
				referenceVerdictForSolidity.set(previousSolidityVerdict);
			}
		}
		perfSolidifyMs = System.currentTimeMillis() - t;

		if (solidityState.notSuccessState()) {
			// A non-success solidity state means the beacon is not yet
			// materializable on this node: a DAG parent (prevBlockHash /
			// prevBranchBlockHash) or a referenced block is missing
			// (MissingPredecessor), or a required predecessor is present but has
			// not reached solid=2 yet (MissingCalculation). The beacon is VALID —
			// it connects once its dependencies arrive/solidify — so EVERY
			// missing-dependency state is retryable, not only the directly-missing
			// one: the queue wrapper then keeps the beacon queued (and requests
			// the missing parent) instead of rejecting it.
			//
			// Rejecting a merely-unsolid winner is the L0 wedge: a node whose
			// winning beacon is valid but locally solid=1 (its predecessor branch
			// not yet solidified) threw a non-retryable VerificationException; in
			// builds carrying the fork-choice quarantine this then permanently
			// quarantined the block and froze the node behind a beacon the rest of
			// the mesh had already confirmed (observed: a node stuck at cl 50484
			// with winning beacon 3ebb6b5b… solid=1 while its peers had solid=2).
			//
			// Only a genuine Invalid state (a real consensus failure with no
			// missing dependency to fetch) stays non-retryable.
			if (isRetryableMissingDependency(solidityState)) {
				throw new net.bigtai.exception.VerificationException.MissingDependencyException(
						"beacon dependency not solid yet: " + solidityState);
			}
			throw new VerificationException(
					" .checkSolidity is failed: " + solidityState + "\n with block = " + newChainlengthBlock);
		}

		// Reuse the proposal's conflict resolutions when the confirmed head is
		// unchanged (same token) so the batched prefetch does not re-read the
		// ~50k UTXOs; a moved confirmed head yields a different token and a
		// fresh resolution.
		// FC-1 (review 2026-12-05): the JVM-wide CacheBlockService key can be
		// repopulated by another thread/connection from the still-committed old
		// head while a reorg batch is open, so this lookup must read the batch
		// connection. Otherwise conflict verdicts from the old branch answer the
		// new one and the canonical beacon is dropped as invalid.
		TXReward confirmed = store.getMaxConfirmedReward();
		if (confirmed == null) {
			// Fixtures and an empty chain: the batch connection has no head, so
			// the cache is the only value available. On a real reconnect the
			// batch read above always answers.
			confirmed = cacheBlockService.getMaxConfirmedReward(store);
		}
		String conflictCacheToken = confirmed.getBlockHash() + ":" + confirmed.getChainLength();
		// Base state from the token-keyed cache, then overlay the proposal
		// sweep's resolutions only when they were gathered under the SAME
		// confirmed head (H-4). Reusing them across a head movement would let a
		// stale "no conflict" verdict answer a spend whose outpoint was already
		// claimed.
		loadConflictCache(conflictCacheToken);
		net.bigtai.server.service.base.ServiceBaseConfirmation.mergeConflictCache(
				net.bigtai.server.service.base.ServiceBaseConfirmation.loadLatestSweep(conflictCacheToken));

		// Find conflicts in the dependency set.
		// Bounded per cycle: parse/confirm at most MAX_PER_CYCLE
		// referenced blocks. Under sustained overload the
		// unconfirmed backlog — and therefore each beacon's reference list —
		// grows without limit; materializing ALL referenced blocks as parsed
		// objects here made peak memory O(lag) and OOM'd the node. Skipped
		// blocks are simply confirmed by a LATER beacon: every new proposal
		// sweeps all still-unconfirmed blocks into its own reference set
		// (SlotService.addAllUnconfirmedBlocks), so nothing is orphaned.
		HashSet<BlockWrap> allApprovedNewBlocks = new HashSet<>();
		for (Sha256Hash hash : settlementReferences) {
			if (referenceVerdict.isVetoed(hash)) {
				if (!recorded.isVetoed(hash)) {
					// Newly vetoed on this pass: keep the body for the
					// confirmation-time veto effects (durable claim release) if
					// it is available; a recorded/pruned loser needs no body.
					BlockWrap vetoedWrap = getBlockWrap(hash, store);
					if (vetoedWrap != null) {
						allApprovedNewBlocks.add(vetoedWrap);
					}
				}
				continue;
			}
			if (recorded.isAccepted(hash)) {
				// Already accepted and confirmed on this branch. Its old body
				// needs neither validation nor re-confirmation; the verdict
				// carries its fee for reward enforcement.
				continue;
			}
			BlockWrap blockWrap = getBlockWrap(hash, store);
			// VAL-N2 (2026-12-11 review): the accepted set is built from CHAIN
			// facts only. The old `solid < 0` gate consulted this node's local
			// parked flag, so after a reorg one node dropped a reference while a
			// peer kept it and the fee totals (checked against this set) parted
			// ways. A node-local verdict never decides membership here: the
			// signature check below and the spender scan / conflict marker after
			// this loop are the deterministic gates.
			if (blockWrap == null) {
				// A reference this node has not stored is a MISSING DEPENDENCY, not
				// an implicit "drop". Dropping it changed the accepted set (and the
				// fee total) on whichever node happened to lag.
				throw new net.bigtai.exception.VerificationException.MissingDependencyException(
						"reward reference " + hash + " is not stored");
			}
			if (!newServiceBaseCheck()
					.transactionSignaturesValid(blockWrap.getBlock(),
							ReferenceVerdicts.strictView(store))) {
				// N1/M4b: a batch save takes the producer shortcut and is
				// remembered as validated, so the confirmation sweep normally
				// never runs the script check. Re-check the signatures here,
				// where it can still prevent the output from being marked spent
				// by a forged transfer.
				//
				// VX-1/VX-2 (2026-12-17 review): a reference that fails
				// validation makes the BEACON Invalid. Dropping it here let the
				// beacon confirm the rest, and the dropped block still counted
				// as "confirmed" to ancestry readers for the confirmation
				// window (censorship + silent set divergence).
				throw new VerificationException("beacon " + newChainlengthBlock.getHash()
						+ " names a referenced block with an invalid transaction signature: " + hash);
			}
			// R-2 (2026-12-15 review): the batch-save producer shortcut skips
			// the full validation, so a referenced EXIT/STAKE can reach the
			// confirm pass with no embedded authorization (a forged EXIT has no
			// inputs, so the signature check above cannot catch it). Re-check
			// the type-specific authorization on the beacon's own chain here.
			if (!embeddedAuthorizationValid(blockWrap.getBlock(), store)) {
				// VX-1: same Invalid-beacon rule as above.
				throw new VerificationException("beacon " + newChainlengthBlock.getHash()
						+ " names a referenced block with no valid embedded authorization: " + hash);
			}
			// VX-1/VX-2 (2026-12-17 review): re-run the FULL per-block
			// validation (value conservation, conflict/order rules and the
			// type-specific handler) for every reference. The producer
			// shortcut otherwise lets a block that failed validation be
			// confirmed — e.g. a STAKE minting an arbitrary bonded stake.
			// Missing state is a retryable deferral; only a genuine rule
			// failure makes the beacon Invalid. The local `solid` flag is
			// never consulted.
			SolidityState referenceState = checkReferencedSolidity(
					blockWrap.getBlock(), store, referenceSlashAnchor);
			if (referenceState.isFailState()) {
				throw new VerificationException("beacon " + newChainlengthBlock.getHash()
						+ " names an invalid referenced block: " + hash);
			}
			if (referenceState.notSuccessState()) {
				throw new net.bigtai.exception.VerificationException.MissingDependencyException(
						"referenced block " + hash + " is not fully validatable yet: " + referenceState);
			}
			allApprovedNewBlocks.add(blockWrap);
		}

		// The beacon itself is in hand — never re-read it through the cache for
		// membership. If the store read comes back null anyway, build the wrap
		// from the parsed block and the authoritative evaluation row.
		BlockWrap beaconWrap = getBlockWrap(newChainlengthBlock.getHash(), store);
		if (beaconWrap == null) {
			net.bigtai.core.BlockEvaluation eval = store
					.getBlockEvaluationsByhashs(newChainlengthBlock.getHash());
			if (eval == null) {
				eval = net.bigtai.core.BlockEvaluation.buildInitial(newChainlengthBlock);
			}
			beaconWrap = new BlockWrap(newChainlengthBlock, eval, networkParameters);
		}
		allApprovedNewBlocks.add(beaconWrap);

		// R4-VETO (2026-12-16 review): funding closure must be judged on the
		// ACCEPTED set, not the beacon's listed set. The ONE reference verdict
		// already evaluated above is that set: vetoed references confirm
		// nothing and recorded winners stay accepted without a body load.
		Set<Sha256Hash> acceptedReferences = new java.util.LinkedHashSet<>(referenceVerdict.accepted());

		// If anything is already spent, remove those blocks and continue
		// with the rest.  This handles the case where reward blocks are
		// created faster than UpdateChain processes them — the second reward
		// block may reference blocks already confirmed by the first.
		// VAL-N5 (2026-12-12 review): reference membership is a CHAIN fact.
		// The old gate filtered the accepted set with hasSpentInputs(), which
		// reads THIS node's outputs.spenderblockhash; a block spent on a
		// competing branch was dropped here and the F1 fee check then rejected
		// the beacon as non-retryable on this node only. Decide the set from the
		// beacon's own ancestry instead: validateDeclared() is false only for a
		// conflict this ancestry proves, and it raises a dependency for missing
		// state (never "drop a reference").
		t = System.currentTimeMillis();
		java.util.Set<Sha256Hash> newlyAcceptedReferences = new java.util.LinkedHashSet<>(acceptedReferences);
		newlyAcceptedReferences.removeIf(recorded::isAccepted);
		if (!SettlementReferences.validateDeclared(newlyAcceptedReferences,
				currRewardInfo.getPrevRewardHash(), newChainlengthBlock.getHash(), store)) {
			solidityState = SolidityState.getFailState();
			throw new VerificationException(
					"settlement references conflict on the beacon's own ancestry");
		}
		perfConflictMs = System.currentTimeMillis() - t;
		// If any conflicts exist between the current set of
		// blocks, no-go
		boolean anyCandidateConflicts = allApprovedNewBlocks.stream()
				.filter(w -> !referenceVerdict.isVetoed(w.getBlockHash()))
				.map(BlockWrap::toConflictCandidates)
				.flatMap(Collection::stream).collect(Collectors.groupingBy(ConflictCandidate::getConflictPoint))
				.values().stream().anyMatch(l -> l.size() > 1);
		if (anyCandidateConflicts) {
			solidityState = SolidityState.getFailState();
			throw new VerificationException("conflicts exist between the current set of ");
		}

		// Derive the settlement decision ONCE, before solidification can
		// materialise virtual payout outputs. The acceptedReferences computed
		// above is that single set.
		// F1 (2026-12-04 review): the beacon pays fees for every block it NAMES,
		// but the conflict gate above can drop a reference. The fee for a dropped
		// block was still minted with nothing behind it. Re-check the payout
		// against the set that will actually confirm.
		enforceAcceptedReferenceReward(newChainlengthBlock, acceptedReferences, store, referenceVerdict);
		recordSettlementReferences(newChainlengthBlock.getHash(), acceptedReferences, store);
		try {
			// Otherwise, all predecessors exist and were at least
			// solid > 0, so we should be able to confirm everything
			t = System.currentTimeMillis();
			solidifyBlock(newChainlengthBlock, solidityState, true, store);
			perfSolidifyBlockMs = System.currentTimeMillis() - t;

			confirmBlocksSortedWithContext(store, chainlength, newChainlengthBlock.getHash(),
					allApprovedNewBlocks, new HashSet<>(), referenceVerdict);
			// Record accepted AND rejected reference outcomes only after every
			// validation and confirmation write above succeeded, in the SAME
			// transaction as confirmation. A crash rolls both back; a rejected
			// or unconfirmed beacon never leaves a branch summary behind.
			ReferenceVerdicts.recordOutcomes(store, newChainlengthBlock.getHash(), referenceSlashAnchor,
					referenceVerdict);
			// H4: persist only this beacon's confirmed-reference delta after
			// the branch summary exists, so light-client roots derive
			// incrementally without full reward-ancestry body walks.
			net.bigtai.server.service.BridgeLightClientCommitments
					.recordConfirmedReferences(newChainlengthBlock, acceptedReferences,
							networkParameters, store);
			// C1b: apply the PoS transitions of the blocks this beacon just
			// confirmed, in chainlength order, at the confirming beacon's chain
			// epoch. Vetoed references take no transition.
			java.util.List<net.bigtai.server.core.BlockWrap> transitionBlocks =
					allApprovedNewBlocks.stream()
							.filter(w -> !referenceVerdict.isVetoed(w.getBlockHash()))
							.collect(Collectors.toList());
			net.bigtai.server.service.PosTransitionService.applyConfirmed(stakeServiceOrNull(),
					casperServiceProvider != null ? casperServiceProvider.getIfAvailable() : null,
					transitionBlocks, chainlength / networkParameters.getSlotsPerEpoch(),
					networkParameters.getSlotsPerEpoch(),
					finalizedChainEpoch(store, newChainlengthBlock), newChainlengthBlock, store);
		} finally {
			clearSettlementReferences(newChainlengthBlock.getHash());
		}
		// H4: snapshot AFTER recordOutcomes/confirmation writes, never before.
		net.bigtai.server.service.base.handler.BridgeBeaconSnapshotHookRegistry
				.onBeaconConfirmed(newChainlengthBlock, true, store);

		// Record the per-slot marker only after this beacon actually confirmed:
		// a failed confirm must leave the slot reopenable (see sameSlotGateEntry).
		if (slotMarkerToRecord != null) {
			net.bigtai.core.SlotData gateSd = slotDataOf(newChainlengthBlock);
			if (gateSd != null && gateSd.getSlot() >= 0) {
				store.savePosState(SLOTMAP_SERVICE, "beacon_" + gateSd.getSlot(),
						slotMarkerToRecord.getBytes());
			}
		}
		// Record the per-chainlength marker only after this beacon actually
		// confirmed, for the same reason: a failed confirm must leave the height
		// reopenable (see sameChainlengthGateEntry).
		if (chainlenMarkerToRecord != null && chainlength > 0) {
			store.savePosState(CHAINLENMAP_SERVICE, CHAINLEN_KEY_PREFIX + chainlength,
					chainlenMarkerToRecord.getBytes());
		}

		// PoS per-epoch selection state: freeze the just-ended epoch's
		// active-validator snapshot. This is the PoS-mode replacement for the
		// identical block in BlockStoreService.confirmDo (which is never reached
		// because updateChain() runs updateChain(false)). Without it proposer
		// selection has no validators_ and degrades to each node's live
		// validator set.
		processConfirmedPosState(allApprovedNewBlocks, store);

		int referenced = currRewardInfo.getBlocks() == null ? 0 : currRewardInfo.getBlocks().size();
		long totalMs = System.currentTimeMillis() - perfStart;
		if (referenced >= PERF_CONNECT_LOG_MIN_REFS || totalMs > 1000) {
			logger.info(
					"beacon connect: refs={} chainlength={} requirements={}ms solidify={}ms conflict={}ms "
							+ "solidifyBlock={}ms total={}ms",
					referenced, chainlength, perfRequirementsMs, perfSolidifyMs, perfConflictMs, perfSolidifyBlockMs,
					totalMs);
		}

	}

	/**
	 * PoS per-epoch selection state on confirmation: freeze the just-ended
	 * epoch's active-validator snapshot at the epoch boundary. Called from the
	 * PoS confirm path because confirmDo is not reached when updateChain runs
	 * with confirmTimebox=false. Without it proposer selection has no
	 * validators_ and degrades to each node's live validator set.
	 */
	/**
	 * Diagnostics counters for the PoS selection-state fold (plan
	 * plan/fix-pos-beacon-forks.md §2). They make a regression in the write path
	 * observable instead of silently degrading proposer selection to the
	 * node-local fallbacks.
	 */
	private static final java.util.concurrent.atomic.AtomicLong POS_STATE_SNAPSHOTS =
			new java.util.concurrent.atomic.AtomicLong();
	private static final java.util.concurrent.atomic.AtomicLong POS_STATE_SLOTDATA_MISSING =
			new java.util.concurrent.atomic.AtomicLong();

	/** Epoch boundaries where validators_ were (re)computed. */
	public static long posStateSnapshots() {
		return POS_STATE_SNAPSHOTS.get();
	}

	/** Confirmed non-genesis beacons with no SlotData (should stay 0). */
	public static long posStateSlotDataMissing() {
		return POS_STATE_SLOTDATA_MISSING.get();
	}

	/**
	 * C7: revert the validator snapshots a reorg takes back. Only the rows this
	 * branch froze are touched (gated by the same epoch rule as the writer).
	 */
	private void deleteValidatorSnapshots(java.util.Collection<BlockWrap> unconfirmed, BlockStoreInterface store) {
		net.bigtai.server.service.SlotService slotService = slotServiceProvider == null ? null
				: slotServiceProvider.getIfAvailable();
		if (slotService == null) {
			return;
		}
		for (BlockWrap bw : unconfirmed) {
			Block blk = bw.getBlock();
			if (blk.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
				continue;
			}
			net.bigtai.core.SlotData sd = slotDataOf(blk);
			if (sd == null) {
				continue;
			}
			long boundaryEpoch = networkParameters.getEpochForSlot(sd.getSlot()) - 1;
			Long boundaryChainEpoch = null;
			try {
				RewardInfo ri = new RewardInfo().parseChecked(blk.getTransactions().get(0).getData());
				if (ri != null && networkParameters.getSlotsPerEpoch() > 0) {
					boundaryChainEpoch = ri.getChainlength() / networkParameters.getSlotsPerEpoch();
				}
			} catch (Exception e) {
				boundaryChainEpoch = null;
			}
			try {
				net.bigtai.server.service.SlotService.deleteValidatorSnapshot(boundaryEpoch, blk.getHash(),
						boundaryChainEpoch, store);
			} catch (Exception e) {
				logger.debug("Could not delete validator snapshot for {}: {}", blk.getHashAsString(), e.getMessage());
			}
		}
	}

	private void processConfirmedPosState(java.util.Collection<BlockWrap> blocks, BlockStoreInterface store)
			throws BlockStoreException {
		net.bigtai.server.service.SlotService slotService = slotServiceProvider == null ? null
				: slotServiceProvider.getIfAvailable();
		if (logger.isDebugEnabled()) {
			logger.debug("PCC-POS called blocks={} slotService={}", blocks.size(), slotService != null);
		}
		if (slotService == null) {
			return;
		}
		java.util.List<Object[]> chainBeacons = new java.util.ArrayList<>();
		for (BlockWrap b : blocks) {
			Block blk = b.getBlock();
			if (blk.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
				continue;
			}
			Long chainlength = null;
			try {
				RewardInfo ri = new RewardInfo().parseChecked(blk.getTransactions().get(0).getData());
				if (ri != null) {
					chainlength = ri.getChainlength();
				}
			} catch (Exception e) {
				logger.warn("Skipping beacon with unparseable reward info {}: {}", blk.getHashAsString(),
						e.getMessage());
			}
			if (chainlength != null) {
				chainBeacons.add(new Object[] { chainlength, b });
			}
		}
		// Reward-chainlength order so the epoch-boundary beacon (the first
		// confirmed beacon crossing into the next epoch) is the same chain
		// position on every node -> identical validators_ snapshot.
		chainBeacons.sort(java.util.Comparator.comparingLong(o -> (Long) o[0]));
		for (Object[] entry : chainBeacons) {
			Block blk = ((BlockWrap) entry[1]).getBlock();
			long beaconChainlength = (Long) entry[0];
			net.bigtai.core.SlotData sd = slotDataOf(blk);
			if (logger.isDebugEnabled()) {
				logger.debug("PCC-POS beacon={} cl={} slotData={}", blk.getHashAsString(),
						beaconChainlength, sd != null);
			}
			if (sd != null) {
				long boundaryEpoch = networkParameters.getEpochForSlot(sd.getSlot()) - 1;
				// F-04: the boundary beacon's reward chainlength is the CHAIN
				// position of the crossing (the same source
				// SlotService.currentChainEpoch uses). Passing it lets the
				// snapshot derive its active set from chain state instead of
				// treating a wall-clock slot epoch as a chain epoch.
				long boundaryChainEpoch = networkParameters.getSlotsPerEpoch() > 0
						? beaconChainlength / networkParameters.getSlotsPerEpoch()
						: -1L;
				// C7: key the frozen set by the beacon that confirmed the
				// boundary crossing, so a reorg can delete exactly this branch's
				// snapshot instead of leaving a losing branch's set in force.
				slotService.snapshotValidatorsForEpoch(boundaryEpoch, blk.getHash(), store,
						networkParameters.getSlotsPerEpoch(), boundaryChainEpoch);
				POS_STATE_SNAPSHOTS.incrementAndGet();
			} else if (beaconChainlength > 0) {
				// Every non-genesis beacon MUST carry signed SlotData
				// (verifyBeaconSlotData rejects it otherwise). Reaching
				// here means the per-epoch selection state was NOT frozen for
				// this boundary — proposer election would fall back to the
				// node-local set, so make it loud instead of silent.
				POS_STATE_SLOTDATA_MISSING.incrementAndGet();
				logger.warn("Confirmed beacon {} (cl={}) carries no SlotData — "
						+ "validator snapshot not frozen for its epoch boundary",
						blk.getHashAsString(), beaconChainlength);
			}
		}
	}

	private net.bigtai.core.SlotData slotDataOf(Block blk) {
		try {
			for (Transaction tx : blk.getTransactions()) {
				if (net.bigtai.core.SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
					return net.bigtai.core.SlotDataCodec.decode(tx);
				}
			}
		} catch (Exception e) {
			return null;
		}
		return null;
	}

	/** Max referenced blocks parsed+confirmed per beacon-connect cycle. */

	/**
	 * Oldest-first subset of the referenced blocks, bounded to
	 * {@code limit} entries. Ordering uses only evaluation rows (cheap);
	 * blocks with unknown height sort last. Bounds confirm-path memory to
	 * O(limit) parsed blocks regardless of how far confirmation lags.
	 */


	/*
	 * check blocks are in not in chainlength
	 */
	private SolidityState checkReferencedBlockRequirements(Block newChainlengthBlock, long cutoffHeight,
			BlockStoreInterface store, ReferenceVerdicts.Result referenceVerdict,
			ReferenceVerdicts.BranchRecorded recorded) throws BlockStoreException {

		RewardInfo currRewardInfo = new RewardInfo().parseChecked(newChainlengthBlock.getTransactions().get(0).getData());

		for (Sha256Hash hash : currRewardInfo.getBlocks()) {
			if (referenceVerdict.isVetoed(hash) || referenceVerdict.isDeferred(hash)
					|| recorded.isVetoed(hash) || recorded.isAccepted(hash)) {
				// Vetoed and deferred references confirm nothing; already-recorded
				// accepted references were fully checked on this branch. None
				// needs a body load on a pruned node.
				continue;
			}
			BlockWrap block = getBlockWrap(hash, store);
			if (block == null)
				return SolidityState.fromReferenced(hash, true);
			if (block.getBlock().getHeight() < cutoffHeight)
				throw new VerificationException("Referenced blocks are below cutoff height.");

			Set<Sha256Hash> requiredBlocks = getAllRequiredBlockHashes(block.getBlock());
			for (Sha256Hash reqHash : requiredBlocks) {
				// Existence check only: loading the full block here
				// deserialized megabytes per required hash for no benefit.
				if (store.getBlockEvaluationsByhashs(reqHash) == null)
					return SolidityState.from(reqHash, true);
			}
		}

		return SolidityState.getSuccessState();
	}

	private void checkContainsNoRewardBlocks(Block newChainlengthBlock, BlockStoreInterface store,
			ReferenceVerdicts.Result referenceVerdict, ReferenceVerdicts.BranchRecorded recorded)
			throws BlockStoreException {

		RewardInfo currRewardInfo = new RewardInfo().parseChecked(newChainlengthBlock.getTransactions().get(0).getData());
		for (Sha256Hash hash : currRewardInfo.getBlocks()) {
			if (referenceVerdict.isVetoed(hash) || referenceVerdict.isDeferred(hash)
					|| recorded.isVetoed(hash) || recorded.isAccepted(hash)) {
				continue;
			}
			BlockWrap block = getBlockWrap(hash, store);
			if (block == null) {
				throw new net.bigtai.exception.VerificationException.MissingDependencyException(
						"reward reference " + hash + " is not stored");
			}
			if (block.getBlock().getBlockType() == BlockType.BLOCKTYPE_BEACON)
				throw new VerificationException("Reward block referenced block has other reward blocks" + block);
		}
	}

	/**
	 * Computes RewardBuilderResult here for new reward blocks.
	 * 
	 */
	public RewardBuilderResult calcRewardInfo(boolean contractExecute, BlockWrap prevTrunk, BlockWrap prevBranch,
			Sha256Hash prevRewardHash, long currentTime, Set<Sha256Hash> referenced, BlockStoreInterface store)
			throws BlockStoreException {

		// Read previous reward block's data
		long prevChainLength = store.getRewardChainLength(prevRewardHash);
		// Build transaction for block
		Transaction tx = new Transaction(networkParameters);
		// Build the type-specific tx data
		RewardInfo rewardInfo = new RewardInfo(prevRewardHash, referenced, prevChainLength + 1);
		tx.setData(rewardInfo.toByteArray());
		tx.setMemo(new MemoInfo("Reward"));
		return new RewardBuilderResult(tx);
	}

	/**
	 * True when a non-success solidity state means the beacon is merely not yet
	 * materializable on this node — a missing/unsolid dependency to fetch or wait
	 * for — so the caller must signal a RETRYABLE
	 * {@code MissingDependencyException} (keep queued) rather than reject the
	 * beacon. This covers {@code MissingPredecessor} (directly or indirectly
	 * missing DAG parent / referenced block) and {@code MissingCalculation}
	 * (dependency present but not yet solid=2), plus any state that names a
	 * dependency to fetch. Only a genuine {@code Invalid} (a real consensus
	 * failure with no dependency to fetch) is non-retryable.
	 */
	public static boolean isRetryableMissingDependency(SolidityState solidityState) {
		return solidityState.getState() != SolidityState.State.Invalid
				|| solidityState.getMissingDependency() != null;
	}

	/**
	 * Explicit classification of a verification failure. Only
	 * {@link FailureVerdict#CONSENSUS_INVALID} may be persisted as a permanent
	 * verdict on the exact block: missing dependencies, unsolid state, transient
	 * store/transport failures, fork-choice losses tied to currently confirmed
	 * markers, and generic {@code new VerificationException(cause)} wrappers are
	 * all retryable or unsubstantiated and must never quarantine a block.
	 */
	public enum FailureVerdict {
		/** An explicit, deterministic, intrinsic verdict that this block is invalid. */
		CONSENSUS_INVALID,
		/** A sibling/fork-choice gate loss tied to currently confirmed chain state. */
		FORK_CHOICE_LOSS,
		/** Missing/unsolid dependency or transient store/transport interruption. */
		RETRYABLE,
		/** An unsubstantiated failure (e.g. a generic wrapper), not a verdict. */
		UNCLASSIFIED;

		public boolean isConsensusInvalid() {
			return this == CONSENSUS_INVALID;
		}
	}

	public static FailureVerdict classifyFailure(Throwable failure) {
		if (failure == null) {
			return FailureVerdict.UNCLASSIFIED;
		}
		// An explicit BlockInvalidException is a deterministic intrinsic block
		// verdict even when a generic wrapper (e.g. MissingDependencyException
		// from a catch-all solidity path) or a plain BlockStoreException wraps
		// it. Scan the whole cause chain first so a plain checked store wrapper
		// cannot downgrade it to retryable.
		boolean sawBlockInvalid = false;
		boolean sawForkChoice = false;
		Throwable scan = failure;
		for (int depth = 0; scan != null && depth < 16; depth++) {
			if (scan instanceof VerificationException.ForkChoiceLossException) {
				sawForkChoice = true;
			}
			if (scan instanceof net.bigtai.exception.BlockInvalidException) {
				sawBlockInvalid = true;
			}
			if (scan.getCause() == null || scan.getCause() == scan) {
				break;
			}
			scan = scan.getCause();
		}
		if (sawForkChoice) {
			return FailureVerdict.FORK_CHOICE_LOSS;
		}
		if (sawBlockInvalid) {
			return FailureVerdict.CONSENSUS_INVALID;
		}
		boolean sawExplicitVerification = false;
		boolean sawForkChoiceLoss = false;
		Throwable current = failure;
		for (int depth = 0; current != null && depth < 16; depth++) {
			if (current instanceof VerificationException.ForkChoiceLossException) {
				sawForkChoiceLoss = true;
			}
			if (current instanceof net.bigtai.exception.VerificationException.MissingDependencyException
					|| current instanceof net.bigtai.exception.VerificationException.UnsolidException
					|| current instanceof net.bigtai.exception.VerificationException.InfeasiblePrototypeException
					|| current instanceof net.bigtai.server.data.TransientCheckException
					|| current instanceof net.bigtai.exception.BlockStoreException
					|| current instanceof java.sql.SQLException
					|| current instanceof java.io.IOException
					|| current instanceof InterruptedException
					|| current instanceof java.util.concurrent.CancellationException
					|| current instanceof java.util.concurrent.TimeoutException
					|| current instanceof net.bigtai.core.PubkeyLookupException
					|| current instanceof Error) {
				return FailureVerdict.RETRYABLE;
			}
			if (current instanceof VerificationException) {
				// A plain `new VerificationException(e)` wrapper is not itself an
				// explicit verdict: inspect the cause chain instead of trusting the
				// wrapper class. A message-only exception (or a typed subclass) is
				// an explicit verdict.
				boolean genericWrapper = current.getClass() == VerificationException.class
						&& current.getCause() != null;
				if (!genericWrapper) {
					String message = current.getMessage();
					if (current.getClass() == VerificationException.class
							&& message != null
							&& (message.contains(".sameSlot is failed")
									|| message.contains(".sameChainlength is failed"))) {
						// Compatibility for legacy/in-flight fork-choice loss
						// messages predating ForkChoiceLossException.
						sawForkChoiceLoss = true;
					} else {
						sawExplicitVerification = true;
					}
				}
			}
			if (current.getCause() == current) {
				break;
			}
			current = current.getCause();
		}
		if (sawForkChoiceLoss) {
			return FailureVerdict.FORK_CHOICE_LOSS;
		}
		return sawExplicitVerification ? FailureVerdict.CONSENSUS_INVALID
				: FailureVerdict.UNCLASSIFIED;
	}

	/**
	 * Compatibility predicate: true only when {@link #classifyFailure} returns
	 * {@link FailureVerdict#CONSENSUS_INVALID}.
	 */
	public static boolean isDeterministicConsensusInvalid(Throwable failure) {
		return classifyFailure(failure).isConsensusInvalid();
	}

	/**
	 * Called as part of connecting a block when the new block results in a
	 * different chain having higher total work as longest reward chain.
	 * 
	 */
	/**
	 * Reward-branch blocks whose reorg was deferred on a missing input, mapped to
	 * that input. Every later block extending such a branch re-ran the full fork
	 * choice + reorg probe (~1.4 s) only to defer again on the same hole — on a
	 * cold replay through an abandoned fork whose input no peer serves, that
	 * dominated the connect loop.
	 */
	private static final java.util.concurrent.ConcurrentHashMap<Sha256Hash, Sha256Hash> branchAwaiting =
			new java.util.concurrent.ConcurrentHashMap<>();
	private static final int BRANCH_AWAITING_MAX = 65_536;

	static void clearBranchAwaiting() {
		branchAwaiting.clear();
	}

	private void markBranchAwaiting(Block head, Block winning, Sha256Hash missing) {
		if (branchAwaiting.size() >= BRANCH_AWAITING_MAX) {
			branchAwaiting.clear();
		}
		branchAwaiting.put(winning.getHash(), missing);
		branchAwaiting.put(head.getHash(), missing);
	}

	/**
	 * True when {@code block} extends a reward branch whose reorg is known to be
	 * blocked on an input that is still absent: fork choice would defer again.
	 * Re-arms (returns false) as soon as the missing input is stored.
	 */
	public boolean branchAwaitsMissingInput(Block block, BlockStoreInterface store) {
		if (branchAwaiting.isEmpty()) {
			return false;
		}
		try {
			// Walk the unconfirmed branch back to a marked block; siblings that took
			// the no-reorg path were never marked themselves.
			java.util.List<Sha256Hash> walked = new java.util.ArrayList<>();
			Sha256Hash cursor = block.getHash();
			Sha256Hash missing = null;
			for (int i = 0; i < 256 && cursor != null; i++) {
				missing = branchAwaiting.get(cursor);
				if (missing != null) {
					break;
				}
				Block b = cursor.equals(block.getHash()) ? block : store.get(cursor);
				if (b == null) {
					break;
				}
				long cursorChainlength = getRewardInfo(b).getChainlength();
				if (rewardConfirmedOnCanonicalChain(store, cursor, cursorChainlength)) {
					break;
				}
				walked.add(cursor);
				cursor = getRewardInfo(b).getPrevRewardHash();
			}
			if (missing == null) {
				return false;
			}
			if (store.get(missing) != null) {
				final Sha256Hash arrived = missing;
				branchAwaiting.values().removeIf(arrived::equals);
				return false;
			}
			for (Sha256Hash h : walked) {
				branchAwaiting.put(h, missing);
			}
			return true;
		} catch (Exception e) {
			return false;
		}
	}

	public void handleNewBestChain(Block newChainHead, BlockStoreInterface store)
			throws BlockStoreException, VerificationException {
		handleNewBestChain(newChainHead, store, null);
	}

	/**
	 * The explicit result of a reorg attempt. A caller that owns the database
	 * transaction must inspect {@link #status()}:
	 * <ul>
	 * <li>{@link Status#DEFERRED}: nothing was unwound or adopted (a missing
	 * parent, unsolid winner, finality veto, ...). The current head is intact.</li>
	 * <li>{@link Status#ADOPTED}: the old branch was unwound and every winner
	 * block reconnected.</li>
	 * <li>{@link Status#RECONNECT_FAILED}: the old branch was unwound but the
	 * winner could not reconnect; a transaction owner must abort.</li>
	 * </ul>
	 * The historical {@code rejected} return alone could not distinguish these
	 * (all can be a normal return with {@code null}).
	 */
	public enum ReorgStatus {
		DEFERRED, ADOPTED, RECONNECT_FAILED
	}

	public record ReorgOutcome(Sha256Hash rejected, ReorgStatus status, Runnable afterCommit,
			String rejectionReason) {
		public static final ReorgOutcome DEFERRED = new ReorgOutcome(null, ReorgStatus.DEFERRED, null, null);

		public ReorgOutcome(Sha256Hash rejected, ReorgStatus status) {
			this(rejected, status, null, null);
		}

		public ReorgOutcome(Sha256Hash rejected, ReorgStatus status, Runnable afterCommit) {
			this(rejected, status, afterCommit, null);
		}

		/** True when the old branch was left unwound without adopting a winner. */
		public boolean reconnectFailed() {
			return status == ReorgStatus.RECONNECT_FAILED;
		}

		/** True when no branch was unwound (a missing dependency, veto, no-op). */
		public boolean deferred() {
			return status == ReorgStatus.DEFERRED;
		}

		/** True only when the winner was fully reconnected. */
		public boolean adopted() {
			return status == ReorgStatus.ADOPTED;
		}

		/** Run work that is only safe after the adoption's database commit. */
		public void settle() {
			if (afterCommit != null) {
				afterCommit.run();
			}
		}
	}

	/**
	 * @param prewarmWorkerStores optional extra store connections (opened and
	 *        closed by the caller) used to fan beacon-crypto verification out
	 *        across cores before the serial walk; {@code null} keeps the fully
	 *        serial path.
	 */
	public Sha256Hash handleNewBestChain(Block newChainHead, BlockStoreInterface store,
			java.util.List<BlockStoreInterface> prewarmWorkerStores)
			throws BlockStoreException, VerificationException {
		return handleNewBestChainAttempt(newChainHead, store, prewarmWorkerStores, false).rejected();
	}

	/**
	 * Runs a reorg attempt and returns both the quarantine candidate and whether
	 * the reconnect failed after the old branch was unwound.
	 *
	 * @param atomicReconnect when true the caller owns (or will abort) the
	 *        surrounding database batch: the reconnect walk must not commit
	 *        part-way through, or a later failure cannot be rolled back.
	 */
	public ReorgOutcome handleNewBestChainAttempt(Block newChainHead, BlockStoreInterface store,
			java.util.List<BlockStoreInterface> prewarmWorkerStores, boolean atomicReconnect)
			throws BlockStoreException, VerificationException {
		deferredMempool.clear();
		deferredCheckpointEpochs.clear();
		deferredRootInvalidations.clear();
		// C-8: reorg adoption no longer relaxes the elected-proposer check. The
		// winning branch's beacons must be signed by the proposer elected under
		// THAT branch's ancestry; an authentic-but-unelected signer is deferred,
		// never accepted, so a heavier fork cannot be adopted by a staker who was
		// not elected for its slots.
		//
		// H9: hold the same chain-state monitor finality uses. The guard,
		// unwind and reconnect below move the confirmed view; a finality write
		// for one of these blocks must not interleave with it. The monitor is
		// reentrant, so the per-block unwind (unconfirmBlocksSorted) re-enters.
		synchronized (net.bigtai.server.service.ChainStateLock.get()) {
			return handleNewBestChainInternal(newChainHead, store, prewarmWorkerStores, atomicReconnect);
		}
	}

	/**
	 * Pre-unwind proof that a winning block is materializable. Extracted so a
	 * test/extension can isolate the unwind/reconnect transaction contract from
	 * the (expensive) full consensus solidity probe.
	 */
	protected SolidityState probeWinnerSolidity(Block winning, BlockStoreInterface store)
			throws BlockStoreException {
		return newServiceBaseCheck()
				.checkSolidity(winning, false, store, false);
	}

	private ReorgOutcome handleNewBestChainInternal(Block newChainHead, BlockStoreInterface store,
			java.util.List<BlockStoreInterface> prewarmWorkerStores, boolean atomicReconnect)
			throws BlockStoreException, VerificationException {
		// Set ONLY for an explicit deterministic consensus-invalid verdict on the
		// winning block; the caller records a context-bound persistent proof.
		Sha256Hash rejected = null;
		String rejectionReason = null;
		// checkState(lock.isHeldByCurrentThread());
		// This chain has overtaken the one we currently believe is best.
		// Reorganize is required.
		//
		// Firstly, calculate the block at which the chain diverged. We only
		// need to examine the
		// chain from beyond this block to find differences.
		Block head = getChainHead(store);
		if (head == null) {
			logger.info(" reorg deferred: this node has no confirmed reward head yet");
			return ReorgOutcome.DEFERRED;
		}
		final Block splitPoint = findSplit(newChainHead, head, store);
		if (splitPoint == null) {
			logger.info(" splitPoint is null, the chain ist not complete: {} ", newChainHead);
			return ReorgOutcome.DEFERRED;
		}
		// NO-OP REORG GUARD.
		// findSplit returns a block that is an ancestor-or-self of newChainHead.
		// When it returns newChainHead itself, the "winning" branch is ALREADY
		// the confirmed chain: either the caller's haveNewBestChain decision
		// went stale while another chain driver (pos-chain-driver vs. the cold
		// pre-sync worker) connected it, or the incoming block is an ancestor of
		// the current tip. getPartialChain's strict "higher > lower"
		// precondition below would then compare a block against itself and abort
		// with IllegalArgumentException "higher and lower are reversed"
		// (observed ~400x/hour on social-eu2 during catch-up, aborting
		// connectRewardBlock before anything was unwound). Nothing to unwind and
		// nothing to reconnect, so report "no reorg" exactly like the
		// splitPoint==null path above.
		if (splitPoint.getHash().equals(newChainHead.getHash())) {
			logger.info("reorg no-op: split point {} is already the confirmed chain tip; nothing to unwind",
					newChainHead.getHash());
			return ReorgOutcome.DEFERRED;
		}

		logger.info("Re-organize after split at height {}", splitPoint.getHeight());
		// MONOTONE FINALITY GUARD: never unwind chain history BELOW the
		// highest LIVE finalized checkpoint. resetChainlengthSolid + unconfirm
		// on a finalized block zeroes its reward-chain row, which (a) violates
		// "once finalized, never reverted" and (b) makes the advertised
		// finalizedChainLength collapse to 0 even though an older finality is
		// perfectly intact. A conflicting-finality reorg must go through the
		// gated sibling-fork reconciliation instead.
		//
		// A split exactly AT the finalized checkpoint is safe and must be
		// allowed: getPartialChain(head, splitPoint) includes the head and each
		// block down to (but NOT including) the split point, so the finalized
		// block itself is never reset — only unfinalized descendants of the
		// losing branch are. Refusing splitCl == finLen pinned a node whose
		// local justified checkpoint sat on the losing branch at the shared
		// finalized block (2026-09-26 L0); the material-lead convergence could
		// decide but never execute. Only splitCl < finLen actually unwinds
		// finalized history.
		//
		// SCALE: the split MUST be measured in reward-chainlength units, the
		// same scale as finLen and the same scale the unwind below operates on
		// (it resets txreward rows by claimed chainlength). Block.getHeight()
		// is the DAG height, which lags the chainlength whenever beacons build
		// on stale DAG tips — comparing it against finLen misfires: a reorg
		// splitting ABOVE finality in reward terms is refused when the split
		// block's DAG height happens to sit at/below finLen, freezing the
		// canonical chain while the winning branch grows unconfirmable
		// (observed on prod L0: reward-split at cl 2272, DAG height 2263,
		// finLen 2264 — every reorg refused, chain stalled with a 150-block
		// unconfirmed branch).
		try {
			net.bigtai.server.service.CasperService.ChainFinalityAnchor fin =
					net.bigtai.server.service.CasperService.finalizedAnchorOnAncestry(
							head, store, networkParameters.getSlotsPerEpoch());
			if (fin != null && fin.blockHash() != null) {
				long finLen = fin.chainlength();
				long splitCl;
				try {
					splitCl = getExecuteChainlength(splitPoint);
				} catch (RuntimeException e) {
					// Non-beacon split carries no RewardInfo: fall back to the
					// legacy DAG-height scale (fail-closed direction).
					splitCl = splitPoint.getHeight();
				}
				if (finLen > 0 && splitCl < finLen) {
					// FC-N12 (2026-12-13 review): the height alone is not the
					// question. A node that confirmed a conflicting branch before it
					// stored the weak-subjectivity checkpoint has a split below the
					// checkpoint height even when the new branch CONTAINS the
					// finalized block. Refuse only when that block is on the branch
					// being unwound (an ancestor of the old head but not of the new
					// head).
					boolean finalizedOnUnwindBranch = net.bigtai.server.service.CasperService
							.descendsFrom(head.getHash(), fin.blockHash(), store)
							&& !net.bigtai.server.service.CasperService.descendsFrom(
									newChainHead.getHash(), fin.blockHash(), store);
					if (finalizedOnUnwindBranch) {
						logger.warn("Reorg REFUSED: reward-split at cl {} would unwind finalized checkpoint epoch={} "
								+ "(block {}, cl={})", splitCl, fin.epoch(), fin.blockHash(), finLen);
						return ReorgOutcome.DEFERRED;
					}
				}
			}
		} catch (Exception e) {
			// M7: if the finalized checkpoint cannot be read, this reorg cannot
			// be proven to stay above finality. Refuse (defer) instead of
			// treating the failed guard as "allowed" and unwinding history.
			logger.warn("Reorg DEFERRED: monotone-finality guard could not read the finalized checkpoint: {}",
					e.toString());
			return ReorgOutcome.DEFERRED;
		}
		logger.info("Old chain head: \n {}", head);
		logger.info("New chain head: \n {}", newChainHead);
		logger.info("Split at block: \n {}", splitPoint);
		// Then build a list of all blocks in the old part of the chain and the
		// new part.
		LinkedList<Block> oldBlocks = new LinkedList<>();
		if (!head.getHash().equals(splitPoint.getHash())) {
			oldBlocks = getPartialChain(head, splitPoint, store);
		}
		final LinkedList<Block> newBlocks = getPartialChain(newChainHead, splitPoint, store);
		// MATERIALIZE-BEFORE-UNWIND GUARD.
		//
		// The unwind below resets the old chain's chainlength rows
		// (resetChainlengthSolid + unconfirmBlocks) and THEN reconnects the
		// winning chain via verifyRewardChainConfirmReferenced. If a winning
		// beacon's required inputs (its prevRewardHash, its referenced blocks,
		// or the outpoint blocks its txs spend) are NOT yet present locally —
		// the concurrent-proposer / sync race — the reconnect throws AFTER the
		// unwind is committed and the node's confirmed chain collapses to ~0.
		// That is the observed live wedge: a node on a minority fork whose
		// GhostService adoption fires, handleNewBestChain unwinds, the reconnect
		// hits a missing block, the chain resets to genesis, and the node can
		// never catch up or adopt the peers' later finalized checkpoint.
		//
		// Fix: BEFORE unwinding any old block, verify every winning block's
		// required inputs are present in the local store. This is a pure
		// PRESENCE check (getAllRequiredBlockHashes) — NOT a solidity-inheritance
		// check, so legitimate chain reorgs whose new blocks reference each other
		// (all present in the store) are NOT deferred. A missing input defers the
		// reorg: the node keeps its current best chain, the periodic sync loop
		// fetches the missing winner inputs, and a later slot retries the reorg.
		// We never unwind into a hole.
		for (Block winning : newBlocks) {
			if (winning.getHash().equals(UtilGeneseBlock.createGenesis(networkParameters).getHash())) {
				continue;
			}
			try {
				// DAG parents (trunk/branch) are NOT part of
				// getAllRequiredBlockHashes for a beacon, but they are equally
				// required to reconnect it: a winning beacon whose DAG parent is
				// absent is not connectable, and unwinding for it collapses the
				// confirmed chain to ~0 (NodeWedgeReorgIT). Defer instead.
				if (store.get(winning.getPrevBlockHash()) == null
						|| store.get(winning.getPrevBranchBlockHash()) == null) {
					logger.warn("Reorg deferred: winning block {} DAG parent not yet local; "
							+ "keeping current chain until sync delivers it", winning.getHash());
					markBranchAwaiting(newChainHead, winning,
							store.get(winning.getPrevBlockHash()) == null ? winning.getPrevBlockHash()
									: winning.getPrevBranchBlockHash());
					return ReorgOutcome.DEFERRED;
				}
				for (Sha256Hash required : getAllRequiredBlockHashes(winning, true)) {
					if (store.get(required) == null) {
						logger.warn("Reorg deferred: winning block {} requires {} which is not yet local; "
								+ "keeping current chain until sync delivers it", winning.getHash(), required);
						markBranchAwaiting(newChainHead, winning, required);
						return ReorgOutcome.DEFERRED;
					}
				}
			} catch (Exception e) {
				// Unparseable reward info / unusual block: let the normal
				// reconnect path handle it rather than pre-empting here.
				logger.debug("Reorg materialize probe skipped for {}: {}", winning.getHash(), e.getMessage());
			}
		}
		logger.debug("Reorg proceeding: winning chain ({}) inputs fully local", newBlocks.size());
		fireReconnectHook("materialize-probe-pass");
		// UNSOLID-WINNER DEFERRAL. The presence probe above only checks the
		// winning blocks EXIST locally — not that they are solid. A winner
		// whose dependency is present but not yet solid (MissingCalculation)
		// is VALID and connects once the dependency solidifies; unwinding for
		// it now would collapse the confirmed chain and then fail the
		// reconnect. Defer instead: keep the current chain, let sync/solidify
		// finish, retry on a later slot. Genuine Invalid states still proceed
		// to the unwind+reconnect below (and then to quarantine).
		for (Block winning : newBlocks) {
			if (winning.getHash().equals(UtilGeneseBlock.createGenesis(networkParameters).getHash())) {
				continue;
			}
			try {
				SolidityState st = probeWinnerSolidity(winning, store);
				if (st != null && st.notSuccessState() && isRetryableMissingDependency(st)) {
					logger.warn("Reorg deferred: winning block {} not yet solid ({}); "
							+ "keeping current chain until sync solidifies it", winning.getHash(), st);
					fireReconnectHook("deferred-unsolid:" + winning.getHash().toString());
					return ReorgOutcome.DEFERRED;
				}
			} catch (Exception e) {
				logger.debug("Reorg solidity probe skipped for {}: {}", winning.getHash(), e.getMessage());
			}
		}
		// Parallel crypto pre-verification of the incoming beacons: proposer and
		// attestation PQ signatures dominate catch-up reorgs serially. Fan them
		// out first so the serial walk below reads memoized results instead.
		try {
			if (prewarmWorkerStores != null && !prewarmWorkerStores.isEmpty()) {
				new net.bigtai.server.service.base.ServiceBaseCheck(serverConfiguration, networkParameters,
						cacheBlockService, jsonmapper)
						.prewarmBeaconCrypto(newBlocks, prewarmWorkerStores);
			}
		} catch (Exception e) {
			logger.debug("crypto prewarm skipped: {}", e.getMessage());
		} finally {
			// Prewarm stores are only needed for the fan-out above. The serial
			// walk below uses the main `store`. Holding the extras across a
			// multi-minute reconnect trips Hikari leak detection (5 min) even
			// though the caller would close them later — release them now.
			if (prewarmWorkerStores != null) {
				for (BlockStoreInterface s : prewarmWorkerStores) {
					try {
						s.close();
					} catch (Exception ignore) {
					}
				}
				prewarmWorkerStores.clear();
			}
		}
		// SAME-SLOT PRE-UNWIND DEFERRAL.
		//
		// sameSlotGateEntry throws when the winning chain contains a beacon
		// whose same-slot marker is confirmed and lower-hashed — but that
		// throw is only safe BEFORE the unwind (fresh connect → quarantine,
		// chain intact). Thrown mid-reconnect it fires AFTER the unwind
		// committed, leaving the confirmed chain collapsed until the periodic
		// sync loop re-materializes it (observed: "Reorg reconnect failed ...
		// after unwinding old chain").
		//
		// Pre-empt it here, following the materialize/unsolid defer pattern:
		// if a winning beacon loses its slot to a marker the unwind will NOT
		// remove (marker not on the old chain path — an orphaned confirmed
		// sibling), defer the whole reorg: keep the current chain, retry on a
		// later slot once the marker goes stale. If the marker IS on the old
		// chain (oldBlocks), the unwind unconfirms it and the stale-marker
		// rule reopens the slot — no deferral needed. A winning beacon that
		// supersedes (higher hash) proceeds; the gate unconfirms the marker
		// in-batch.
		{
			java.util.Set<Sha256Hash> oldHashes = new java.util.HashSet<>();
			for (Block oldB : oldBlocks) {
				oldHashes.add(oldB.getHash());
			}
			for (Block winning : newBlocks) {
				if (winning.getHash().equals(UtilGeneseBlock.createGenesis(networkParameters).getHash())) {
					continue;
				}
				net.bigtai.core.SlotData wsd = slotDataOf(winning);
				if (wsd == null || wsd.getSlot() < 0) {
					continue;
				}
				long winningChainlength = beaconRewardChainlengthForGate(winning);
				if (winningChainlength < 0) {
					continue;
				}
				Sha256Hash marker = canonicalGateMarker(store, winningChainlength);
				if (marker == null) {
					continue;
				}
				if (marker.equals(winning.getHash())) {
					continue; // this very block is the marker — idempotent
				}
				if (oldHashes.contains(marker)) {
					continue; // the unwind below unconfirms it — stale rule applies
				}
				if (!siblingSupersedes(winning, marker, true, true, store)) {
					logger.warn("Reorg deferred: winning beacon {} loses slot {} to confirmed marker {} "
							+ "outside the unwind set; keeping current chain until the marker goes stale",
							winning.getHash(), wsd.getSlot(), marker);
					fireReconnectHook("deferred-same-slot:" + winning.getHash().toString());
					return ReorgOutcome.DEFERRED;
				}
				// winning > marker: gate supersedes the marker in-batch — safe.
			}
			// SAME-CHAINLENGTH PRE-UNWIND DEFERRAL (mirror of the same-slot block
			// above). A winning beacon whose reward height already has a confirmed
			// marker OUTSIDE the unwind set cannot record: sameChainlengthGateEntry
			// would throw after the unwind committed and collapse the confirmed
			// chain. Defer the reorg instead and let the stale-marker rule reopen
			// the height once the marker goes stale. A marker on the old chain
			// (oldBlocks) is unconfirmed by the unwind, so the height reopens and
			// no deferral is needed.
			for (Block winning : newBlocks) {
				if (winning.getHash().equals(UtilGeneseBlock.createGenesis(networkParameters).getHash())) {
					continue;
				}
				long wcl = beaconRewardChainlengthForGate(winning);
				if (wcl <= 0) {
					continue;
				}
				Sha256Hash clMarker = canonicalGateMarker(store, wcl);
				if (clMarker == null) {
					continue;
				}
				if (clMarker.equals(winning.getHash())) {
					continue; // this very block is the marker — idempotent
				}
				if (oldHashes.contains(clMarker)) {
					continue; // the unwind below unconfirms it — stale rule applies
				}
				if (!siblingSupersedes(winning, clMarker, true, false, store)) {
					logger.warn("Reorg deferred: winning beacon {} loses chainlength {} to confirmed marker {} "
							+ "outside the unwind set; keeping current chain until the marker goes stale",
							winning.getHash(), wcl, clMarker);
					fireReconnectHook("deferred-same-chainlength:" + winning.getHash().toString());
					return ReorgOutcome.DEFERRED;
				}
				// winning > marker: gate supersedes the marker in-batch — safe.
			}
		}
		// Disconnect each block in the previous best chain that is no
		// longer in the new best chain. H6 (2026-12-01 review): unwind
		// HIGHEST-FIRST on EVERY chain, L0 included — not only on the ORDER
		// chain. An ascending L0 walk undid a parent before its child, so the
		// child's rollback ran against state the parent had already released.
		// The same rule covers side/batch chains: the DAG height order is the
		// dependency order regardless of which chain a block carries.
		oldBlocks.sort(Comparator
				.comparingLong((Block w) -> w.getHeight()).reversed()
				.thenComparing(w -> w.getHash().toString()));
		// REORG-KEPT (2026-12-16 review): unconfirm the WHOLE losing interval,
		// including blocks the winning branch happens to reference. Keeping them
		// confirmed at the losing branch's chainlength made the reconnect's
		// stablecoin/policy reads see a stale position; the reconnect below
		// confirms them again at the winning position.
		fireReconnectHook("unwind-start");
		for (Block oldBlock : oldBlocks) {
			// Sanity check:
			if (!oldBlock.getHash().equals(UtilGeneseBlock.createGenesis(networkParameters ).getHash())) {
				// Unset the chainlength (Chain length) of this one
				long chainlength = getRewardInfo(oldBlock).getChainlength();
				List<Sha256Hash> blocksInChainlengthInterval = getBlocksInChainlengthInterval(chainlength,
						chainlength, store);
				List<Sha256Hash> toUnconfirm = new ArrayList<>(blocksInChainlengthInterval);
				// all conflicts to this chainlength will reset to initial
				store.resetChainlengthSolid(chainlength);
				// Unconfirm anything in chainlength that is not still confirmed
				// by the winning branch.
				unconfirmBlocks(store, toUnconfirm);
			}
			// store.commitDatabaseBatchWrite();
			// store.beginDatabaseBatchWrite();
		}
		Block cursor = null;
		boolean reconnectFailed = false;
		// Walk in ascending chronological order.
		inReorgReconnect = true;
		try {
			for (Iterator<Block> it = newBlocks.descendingIterator(); it.hasNext();) {
				cursor = it.next();
				fireReconnectHook("reconnect-block");
				verifyRewardChainConfirmReferenced(cursor, store);
				// if we build a chain longer than head, do a commit, even it may be
				// failed after this.
				//
				// NOT when the caller owns an atomic batch: that commit would make
				// the unwind (and this partial progress) durable, so a later
				// reconnect failure could no longer be rolled back.
				if (!atomicReconnect
						&& getRewardInfo(cursor).getChainlength() > getRewardInfo(head).getChainlength()) {
					store.commitDatabaseBatchWrite();
					store.beginDatabaseBatchWrite();
				}
			}
		} catch (Throwable t) {
			// RECONNECT-FAILURE RECOVERY. The unwind above already reset the old
			// chain's chainlength rows; if confirming a new-chain block now throws
			// (missing/invalid referenced block, intra-chain conflict), the node
			// would be left with a collapsed confirmed chain (~0) — the live wedge:
			// a node that fell behind, reconciled to the majority branch, then had
			// handleNewBestChain unwind its fork and fail to reconnect, resetting
			// it to genesis where it could never catch up or adopt the peers'
			// later finalized checkpoint.
			//
			// Recovery: report the failure explicitly so a transaction-owning
			// caller can abort instead of committing the unwind. A caller without
			// an owned batch still relies on the independent periodic sync loop
			// (SyncBlockService.startSingleProcessDo, runs every ~50 s) to pull the
			// winning chain from the peers and retry the reorg cleanly.
			reconnectFailed = true;
			logger.warn("Reorg reconnect failed at {} after unwinding old chain; the periodic sync loop "
					+ "will re-materialize the winning chain and retry the reorg. Do not restart with a "
					+ "collapsed chain: {}",
					cursor == null ? "?" : cursor.getHash(),
					String.valueOf(t.getMessage()).replace('\n', ' '), t);
			fireReconnectHook(
					"reconnect-failed:" + (cursor == null ? "?" : cursor.getHash().toString()));
		// A verification failure means the CHOSEN winner is invalid and can
		// never connect. Hand it back so the caller quarantines it from fork
		// choice; otherwise GHOST re-selects the same block every tick and
		// never adopts the valid sibling (the live order-chain wedge).
		//
		// Retryable failures (MissingDependencyException: the winner is VALID
		// but a dependency is missing or not yet solid) must NEVER be handed
		// back: the caller quarantines whatever is returned, and quarantining
		// a merely-unsolid winner permanently wedges the node behind a beacon
		// the rest of the mesh already confirmed (observed L0: stuck at cl
		// 50484 with winning beacon solid=1 while peers had solid=2). The
		// queue wrapper keeps retryable winners queued and re-materializes
		// them; quarantine is reserved for genuine consensus failures.
		if (classifyFailure(t) == FailureVerdict.CONSENSUS_INVALID) {
			rejected = cursor != null ? cursor.getHash() : newChainHead.getHash();
			rejectionReason = t.getClass().getSimpleName() + ": " + t.getMessage();
		}
		} finally {
			inReorgReconnect = false;
		}

		// Update the pointer to the best known block.
		// setChainHead(storedNewHead);
		// C-10/FIN-5 (review 2026-12-05): checkpoint invalidation and mempool
		// re-admission run only after the adoption commits. A failed reconnect
		// drops both: the rolled-back batch keeps the restored branch's
		// checkpoints.
		Runnable afterCommit;
		if (reconnectFailed) {
			deferredMempool.clear();
			deferredCheckpointEpochs.clear();
			deferredRootInvalidations.clear();
			afterCommit = null;
		} else {
			afterCommit = deferredMempoolAction(store);
		}
		return new ReorgOutcome(rejected,
				reconnectFailed ? ReorgStatus.RECONNECT_FAILED : ReorgStatus.ADOPTED, afterCommit,
				rejectionReason);
	}

	private java.util.Set<Long> unconfirmBlocks(BlockStoreInterface store,
			List<Sha256Hash> blocksInChainlengthInterval) throws BlockStoreException {
		return unconfirmBlocks(store, blocksInChainlengthInterval,
				defersMempoolToCommit() ? deferredMempool : null);
	}

	/**
	 * @param deferredMempool when non-null, transactions are NOT re-submitted
	 *        here. The caller runs {@link ReorgOutcome#settle()} only after the
	 *        adoption commits, so a failed reconnect leaves the confirmed
	 *        branch's transactions out of the in-memory pool.
	 */
	private java.util.Set<Long> unconfirmBlocks(BlockStoreInterface store,
			List<Sha256Hash> blocksInChainlengthInterval,
			List<Block> deferredMempool) throws BlockStoreException {
		HashSet<BlockWrap> blocksToRemoveBlocks = new HashSet<>();
		for (Sha256Hash b : blocksInChainlengthInterval) {
			BlockWrap bw = getBlockWrap(b, store);
			if (bw != null) {
				blocksToRemoveBlocks.add(bw);
			} else if (store.isBlockPruned(b)) {
				// N21 (2026-12-14 review): a pruned spender has no body, so the
				// transaction-driven unconfirm cannot run. Release its captured
				// outputs and index rows by hash.
				store.releaseSpendsByBlock(b);
				// R-10 (2026-12-15 review): releasing only its INPUTS left its
				// own outputs confirmed on the unwound branch, which created
				// value. Unconfirm the no-body block's outputs as well.
				store.updateAllTransactionOutputsConfirmed(b, false);
				store.updateBlockEvaluationConfirmed(b, false);
			}
		}
		// C-10 (2026-12-04 review): a checkpoint cached once must not pin a
		// now-reverted boundary hash. Capture each unconfirmed beacon's CHAIN
		// epoch BEFORE the unwind clears its reward row, then invalidate after.
		// The wall-clock slot is a different axis (~10^5× larger), so using it
		// invalidated nothing and left stale checkpoints cached.
		net.bigtai.server.service.CasperService casper =
				casperServiceProvider != null ? casperServiceProvider.getIfAvailable() : null;
		java.util.Set<Long> checkpointEpochsToInvalidate = new java.util.HashSet<>();
		if (casper != null) {
			long slotsPerEpoch = Math.max(1L, networkParameters.getSlotsPerEpoch());
			for (BlockWrap bw : blocksToRemoveBlocks) {
				Block blk = bw.getBlock();
				if (blk.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
					continue;
				}
				long chainlength = store.getRewardChainLength(blk.getHash());
				if (chainlength < 0) {
					net.bigtai.core.RewardInfo own = getRewardInfo(blk);
					chainlength = own != null ? own.getChainlength() : -1L;
				}
				if (chainlength >= 0) {
					checkpointEpochsToInvalidate.add(net.bigtai.server.service.StakeService
							.chainEpochOfChainlength(chainlength, slotsPerEpoch));
				}
			}
		}
		// R-11 (2026-12-15 review): the unconfirm pass writes chainlength = -1
		// before the PoS transitions are reverted. Record the real positions
		// first so the one-stream unwind (LK-N5) keeps its chainlength order.
		java.util.Map<Block, Long> unwindPositions = new java.util.HashMap<>();
		long minRootInvalidationPosition = Long.MAX_VALUE;
		for (BlockWrap bw : blocksToRemoveBlocks) {
			long position = unwindPosition(bw.getBlock(), store);
			unwindPositions.put(bw.getBlock(), position);
			if (position >= 0 && position < minRootInvalidationPosition) {
				minRootInvalidationPosition = position;
			}
		}
		// Any unconfirmed Include row can invalidate state-at-C for C at or
		// above its chain position. Record the earliest position; defer the
		// in-memory cache invalidation to the post-commit action below.
		deferredRootInvalidations.add(minRootInvalidationPosition == Long.MAX_VALUE
				? -1L : minRootInvalidationPosition);
		unconfirmBlocksSorted(store, blocksToRemoveBlocks, new HashSet<>());
		// C-10 (2026-12-05 review): invalidation is IN-MEMORY and survives a
		// rolled-back batch, so it runs only after commit, through
		// deferredMempoolAction. Every caller (reorg unwind and the
		// supersession gates) is covered by recording here.
		deferredCheckpointEpochs.addAll(checkpointEpochsToInvalidate);
		deleteValidatorSnapshots(blocksToRemoveBlocks, store);
		// C1b: revert exactly the transitions confirmation applied on this
		// branch, in reverse chainlength order. Without this the live unwind path
		// removed blocks but left their stake/slash/exit state applied.
		net.bigtai.server.service.PosTransitionService.applyUnconfirmed(stakeServiceOrNull(),
				casperServiceProvider != null ? casperServiceProvider.getIfAvailable() : null,
				blocksToRemoveBlocks, networkParameters.getSlotsPerEpoch(), unwindPositions, store);
		// Dropped by reorg: mark transactions as DROPPED and put them back into
		// the mempool so they retry on the winner chain. Status writes use the
		// same store/connection as the reorg to avoid cross-connection lock
		// contention with the in-flight batch write.
		for (BlockWrap bw : blocksToRemoveBlocks) {
			try {
				TransactionStatusRecord.markBlock(store, bw.getBlock(), TransactionStatus.DROPPED, null,
						networkParameters);
			} catch (Exception e) {
				logger.debug("Failed to record DROPPED status for block {}: {}", bw.getBlockHash(), e.getMessage());
			}
			if (deferredMempool != null) {
				deferredMempool.add(bw.getBlock());
			} else {
				reMempool(bw.getBlock(), store);
			}
		}
		return checkpointEpochsToInvalidate;
	}

	/** R-11: the block's chain position as recorded before the unwind clears it. */
	private long unwindPosition(Block block, BlockStoreInterface store) {
		if (block == null) {
			return -1L;
		}
		if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
			try {
				long chainlength = store.getRewardChainLength(block.getHash());
				if (chainlength >= 0) {
					return chainlength;
				}
			} catch (Exception ignored) {
				// Fall back to the beacon header below.
			}
			RewardInfo info = getRewardInfo(block);
			return info != null ? info.getChainlength() : -1L;
		}
		try {
			net.bigtai.core.BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(block.getHash());
			return evaluation != null ? evaluation.getChainlength() : -1L;
		} catch (Exception e) {
			return -1L;
		}
	}

	/**
	 * F1 (2026-12-04 review): the epoch beacon may only pay the fee surplus of
	 * the references that actually CONFIRM. The validation pass sums every
	 * {@code RewardInfo.blocks} entry; the conflict gate can drop some, and the
	 * fee for a dropped block was minted with no value behind it.
	 *
	 * <p>Runs AFTER the accepted set is known, before any state is applied.
	 */
	private void enforceAcceptedReferenceReward(Block beacon, Set<Sha256Hash> accepted,
			BlockStoreInterface store, ReferenceVerdicts.Result referenceVerdict)
			throws BlockStoreException, net.bigtai.exception.VerificationException {
		if (beacon == null || beacon.getTransactions() == null || beacon.getTransactions().size() <= 1) {
			return; // carries no reward outputs
		}
		net.bigtai.core.RewardInfo ri = getRewardInfo(beacon);
		if (ri == null) {
			return;
		}
		if (!net.bigtai.server.service.SlotService.isEpochStartBeacon(beacon, ri,
				networkParameters.getSlotsPerEpoch())) {
			return; // only the epoch-start beacon mints fees
		}
		java.math.BigInteger expected = java.math.BigInteger.ZERO;
		for (Sha256Hash hash : accepted) {
			java.math.BigInteger fee = referenceVerdict == null ? null : referenceVerdict.feeSurplus(hash);
			if (fee == null) {
				Block referenced = store.get(hash);
				if (referenced == null) {
					throw new net.bigtai.exception.VerificationException.MissingDependencyException(
							"reward reference " + hash + " is not stored");
				}
				try {
					fee = net.bigtai.server.service.SlotService.computeFeeSurplus(
							referenced, store, networkParameters, ri.getChainlength());
				} catch (Exception e) {
					throw new net.bigtai.exception.VerificationException.MissingDependencyException(
							"fee surplus of reward reference " + hash + " is not derivable: " + e.getMessage());
				}
			}
			expected = expected.add(fee);
		}
		java.math.BigInteger rewardTotal = java.math.BigInteger.ZERO;
		for (int i = 1; i < beacon.getTransactions().size(); i++) {
			for (net.bigtai.core.TransactionOutput out : beacon.getTransactions().get(i).getOutputs()) {
				if (out.getValue().isBIG()) {
					rewardTotal = rewardTotal.add(out.getValue().getValue());
				}
			}
		}
		if (!rewardMatchesAccepted(rewardTotal, expected)) {
			throw new net.bigtai.exception.VerificationException(
					"Epoch reward does not match the references this beacon confirms: paid "
							+ rewardTotal + ", confirmed fee pool " + expected);
		}
	}

	/** F1: exact match, factored out so the rule itself is unit-tested. */
	static boolean rewardMatchesAccepted(java.math.BigInteger rewardTotal, java.math.BigInteger acceptedFee) {
		return rewardTotal != null && rewardTotal.equals(acceptedFee);
	}

	private void reMempool(Block block, BlockStoreInterface store) {
		MempoolService pool = mempool();
		if (pool == null || block.getTransactions() == null) {
			return;
		}
		for (Transaction tx : block.getTransactions()) {
			if (tx.isCoinBase() || tx.getInputs() == null || tx.getInputs().isEmpty()) {
				continue;
			}
			try {
				// reSubmit (not submitTransaction): this is recovery, not a
				// client retry. The tx must bypass the seenTxIds dedup, its own
				// outpoint guard must be released, and fee-relaxed verification
				// lets whole-UTXO locks the chain already accepted re-enter.
				// Only a transaction actually admitted may be relabelled; a tx
				// already sealed in the winning branch is refused and keeps its
				// confirmed status.
				if (pool.reSubmit(tx, store)) {
					TransactionStatusRecord.mark(store, tx, TransactionStatus.MEMPOOL, null, null, networkParameters);
				}
			} catch (Exception e) {
				logger.debug("re-mempool failed for tx {}: {}", tx.getHash(), e.getMessage());
			}
		}
	}

	private Block getChainHead(BlockStoreInterface store) throws BlockStoreException {
		// R1 (2026-12-05 review): the confirmed head is a chain fact. A cached
		// value can name a reward row a rolled-back batch removed, so read the
		// store directly on the reward path.
		net.bigtai.core.TXReward tip = store.getMaxConfirmedReward();
		return tip == null || tip.getBlockHash() == null ? null : store.get(tip.getBlockHash());
	}

}
