/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/

package net.bigtai.store;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.base.Stopwatch;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;
import net.bigtai.exception.VerificationException.GenericInvalidityException;
import net.bigtai.exception.VerificationException.MissingDependencyException;
import net.bigtai.exception.VerificationException.UnsolidException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.ChainBlockQueue;
import net.bigtai.server.data.LockObject;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.data.SolidityState.State;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.StoreService;
import net.bigtai.server.service.MempoolService;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.server.service.base.ServiceBaseConnect;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.server.service.schedule.BlockPruneService;

/**
 * <p>
 * A FullBlockStoreImpl works in conjunction with a
 * {@link DatabaseFullBlockStore} to verify all the rules of the BigTangle
 * system. Chain block as reward block is added first into ChainBlockQueue as
 * other blocks will be added in parallel. The process of ChainBlockQueue by
 * update chain is locked by database. Chain block will add to chain if there is
 * no exception. if the reward block is unsolid as missing previous block, then
 * it will trigger a sync and be deleted.
 * <p>
 * </p>
 */
@Service
public class BlockStoreService {

	@Autowired(required = false)
	protected net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry handlerRegistry;

	private static final Logger log = LoggerFactory.getLogger(BlockStoreService.class);

	@Autowired
	protected NetworkParameters networkParameters;

	@Autowired
	ServerConfiguration serverConfiguration;

	@Autowired
	private StoreService storeService;
	@Autowired
	protected MempoolService mempoolService;
	@Autowired
	protected CacheBlockService cacheBlockService;
	@Autowired
	protected ObjectMapper jsonmapper;

	// Resolved lazily to break the blockStoreService -> stakeService ->
	// blockSaveService -> blockStoreService cycle.
	@Autowired
	protected org.springframework.beans.factory.ObjectProvider<net.bigtai.server.service.StakeService> stakeServiceProvider;

	@Autowired
	protected org.springframework.beans.factory.ObjectProvider<net.bigtai.server.service.CasperService> casperServiceProvider;
	/**
	 * Optional configured snapshot runtime settings. Its configured era is
	 * threaded into the history-window cleanup so an era-N verified floor
	 * terminator covers the brfact window; absent settings keep era 0.
	 */
	@Autowired(required = false)
	protected net.bigtai.server.service.SnapshotRuntimeSettings snapshotRuntimeSettings;
	@Autowired
	protected org.springframework.beans.factory.ObjectProvider<net.bigtai.server.service.SlotService> slotServiceProvider;

	@Autowired
	protected org.springframework.beans.factory.ObjectProvider<net.bigtai.server.service.GhostService> ghostServiceProvider;

	@Autowired
	protected org.springframework.beans.factory.ObjectProvider<net.bigtai.server.service.SyncBlockService> syncBlockServiceProvider;

	@Autowired
	protected org.springframework.beans.factory.ObjectProvider<net.bigtai.server.config.ScheduleConfiguration> scheduleConfigurationProvider;

	// Init-sync replays canonical pages in order, so only a longer beacon can matter; ties reconcile after init-sync.
	private boolean initSyncSkipsNonLonger(long candidateCl, long tipCl) {
		net.bigtai.server.config.ScheduleConfiguration sc = scheduleConfigurationProvider.getIfAvailable();
		return sc != null && sc.isInitSyncRunning() && candidateCl >= 0 && tipCl >= 0 && candidateCl <= tipCl;
	}

	// Test-only escape hatch: some test harnesses deliberately seed token blocks
	// onto an L1 chain whose production params exclude TOKEN_CREATION. The
	// allow-set gate below is the real production enforcement; this switch lets
	// that setup bypass it in a scoped manner (a counter, so the HTTP request
	// thread of a test's signToken call also sees it). NEVER used by production
	// code. Reset in every test's setUp.
	private static final java.util.concurrent.atomic.AtomicInteger skipAllowedBlockTypeCheck =
			new java.util.concurrent.atomic.AtomicInteger(0);

	/** Test-only: scoped bypass of the layer block-type allow-set gate. */
	public static AutoCloseable skipAllowedBlockTypeCheckForTest() {
		skipAllowedBlockTypeCheck.incrementAndGet();
		return () -> skipAllowedBlockTypeCheck.decrementAndGet();
	}

	/** Test-only: clears any stray bypass so a failed test cannot leak it. */
	public static void resetAllowedBlockTypeCheckForTest() {
		skipAllowedBlockTypeCheck.set(0);
	}

	/**
	 * Minimum interval between automatic parallel-branch reconciles in
	 * {@link #updateChainConnected}. {@code <= 0} disables the gated sweep
	 * entirely (tests set it to 0 in setUp so their assertions see a frozen
	 * confirmed chain; they still call the public
	 * {@link #reconcileParallelBranches} directly when they want a pass).
	 */
	@org.springframework.beans.factory.annotation.Value("${pos.reconcileMinIntervalMs:15000}")
	private long reconcileMinIntervalMs = 15000;

	private volatile long lastReconcileMs = 0L;

	/**
	 * FC-N2 (2026-12-11 review): consecutive connect deferrals per queued hash.
	 * A row whose parent never arrives must not occupy the work window forever;
	 * once it crosses the bound it is archived (bytes preserved) and dropped.
	 */
	private final java.util.concurrent.ConcurrentHashMap<Sha256Hash, Integer> connectDeferrals =
			new java.util.concurrent.ConcurrentHashMap<>();
	private static final int CONNECT_DEFERRAL_EVICT =
			Integer.getInteger("pos.chainQueueDeferralEvict", 240);

	/**
	 * Rotating start index into the reconcile seed list so a work-budgeted
	 * pass still covers every divergent seed over successive intervals.
	 */
	private volatile int reconcileSeedOffset = 0;
	/**
	 * FC-4 (review 2026-12-05): the candidate the reconcile pass is working on,
	 * and the seed offset that follows it. Any failure that escapes the
	 * candidate (unwind, fork-choice read, store) backs it off and advances the
	 * seed, so the next pass does not re-run the same failing unwind first.
	 */
	private Sha256Hash reconcileInFlightCandidate;
	private int reconcileInFlightNextOffset = -1;

	/**
	 * R2 (2026-12-05 review): a retryable reorg abort used to re-enter the same
	 * failing seed on every pass, holding {@link net.bigtai.server.service.ChainStateLock}
	 * through a full unwind each time. Back the candidate off and advance the
	 * rotating seed offset so the next pass makes progress on another branch.
	 */
	private final java.util.concurrent.ConcurrentHashMap<Sha256Hash, Long> reconcileBackoffUntil =
			new java.util.concurrent.ConcurrentHashMap<>();

	private static final long RECONCILE_RETRY_BACKOFF_MS =
			Long.getLong("pos.reconcileRetryBackoffMs", 30_000L);

	/**
	 * R1 (2026-12-05 review): the reward/BlockEvaluation caches are populated
	 * while a batch is still open. An abort rolls the database back but not the
	 * cache, so a later read can name a reward/block that no longer exists on
	 * the confirmed chain. Clear them after BOTH commit and rollback.
	 */
	private void evictChainCachesAfterWrite(boolean clearEvaluations) {
		try {
			cacheBlockService.evictMaxConfirmedReward();
			if (clearEvaluations) {
				cacheBlockService.evictBlockEvaluation();
			}
		} catch (Exception e) {
			log.debug("chain cache eviction after write failed: {}", e.getMessage());
		}
	}

	/** Test/config hook: {@code <= 0} disables the automatic (gated) sweep. */
	public void setReconcileMinIntervalMs(long ms) {
		this.reconcileMinIntervalMs = ms;
	}

	@FunctionalInterface
	public interface BlockStoreAction {
		void run() throws Exception;
	}

	/**
	 * Run {@code action} in a database batch owned by this call unless an
	 * enclosing batch already exists. A failure aborts the owned batch so a
	 * partially applied unwind is not committed; an enclosing transaction is
	 * left to its owner.
	 */
	public static void runInOwnedBatch(BlockStoreInterface store, BlockStoreAction action) throws Exception {
		boolean ownBatch = !store.isDatabaseBatchWrite();
		try {
			if (ownBatch) {
				store.beginDatabaseBatchWrite();
				store.boundChainWriteLockWait();
			}
			action.run();
			if (ownBatch) {
				// C3: the commit is the point of no return. Refuse it when the
				// lease heartbeat has lost the chain lock, so a stale owner
				// cannot keep writing after another driver took over. The row
				// is locked FOR UPDATE in THIS transaction, so a reaper cannot
				// slip between the check and the commit.
				assertChainLockStillHeldInTransaction(store, CHAIN_LOCK_ID);
				store.commitDatabaseBatchWrite();
				ownBatch = false;
			}
		} catch (Exception e) {
			if (ownBatch) {
				try {
					store.abortDatabaseBatchWrite();
				} catch (Exception abortFailure) {
					log.warn("owned batch abort failed: {}", abortFailure.getMessage());
				}
			}
			throw e;
		} finally {
			if (ownBatch) {
				try {
					store.defaultDatabaseBatchWrite();
				} catch (Exception ignore) {
				}
			}
		}
	}

	/**
	 * A reorg attempt that unwound the old branch and then failed to reconnect
	 * the winner. The caller must abort its transaction; the fields carry the
	 * quarantine candidate (when the failure was a consensus invalidity rather
	 * than a retryable missing dependency).
	 */
	public static final class ReorgAbortedException extends VerificationException {
		private static final long serialVersionUID = 1L;
		private final Sha256Hash rejected;
		private final String rejectionReason;

		public ReorgAbortedException(Sha256Hash rejected) {
			this(rejected, null);
		}

		public ReorgAbortedException(Sha256Hash rejected, String rejectionReason) {
			super("reorg reconnect failed after unwinding the old branch"
					+ (rejectionReason == null ? "" : ": " + rejectionReason));
			this.rejected = rejected;
			this.rejectionReason = rejectionReason;
		}

		public Sha256Hash rejected() {
			return rejected;
		}

		public String rejectionReason() {
			return rejectionReason;
		}
	}

	/**
	 * Adopt a reconciled branch with the production transaction contract.
	 *
	 * <p>Every chain gets the atomic wrapper. A reorg first unwinds the old
	 * branch (resetting chainlength rows and unconfirming blocks) and only then
	 * reconnects the winner; if that reconnect fails part-way, the unwind and
	 * the partial reconnect must not become durable. On L0 that is the
	 * {@code NodeWedgeReorgIT} collapse (the confirmed chain falls to ~0 and the
	 * node cannot catch up); on ORDER the unwind additionally clears order
	 * spends and trade/ticker rows. A failed reconnect is therefore reported
	 * through {@link ServiceVerifyReward.ReorgOutcome#reconnectFailed()} and
	 * aborts the owned batch (or is rethrown for an enclosing owner to abort)
	 * instead of committing the old branch's unwind. When no enclosing batch
	 * exists this call owns one, so the old head and every row the attempt
	 * touched stay unchanged.</p>
	 */
	public static ServiceVerifyReward.ReorgOutcome adoptBranchInOwnedBatch(BlockStoreInterface store,
			NetworkParameters params, ServiceVerifyReward verifier, Block candidate,
			List<BlockStoreInterface> prewarmWorkerStores) throws BlockStoreException, VerificationException {
		ServiceVerifyReward.ReorgOutcome[] outcome = new ServiceVerifyReward.ReorgOutcome[1];
		boolean ownsBatch = !store.isDatabaseBatchWrite();
		try {
			// 2026-12-09 review: hold the chain-state monitor across the reorg's
			// data change AND the owned batch's commit. handleNewBestChainAttempt
			// releases it when it returns, which used to leave a window before
			// runInOwnedBatch committed.
			synchronized (net.bigtai.server.service.ChainStateLock.get()) {
				runInOwnedBatch(store, () -> {
					outcome[0] = verifier.handleNewBestChainAttempt(candidate, store, prewarmWorkerStores, true);
					if (outcome[0] != null && outcome[0].reconnectFailed()) {
						throw new ReorgAbortedException(outcome[0].rejected(),
								outcome[0].rejectionReason());
					}
				});
			}
		} catch (ReorgAbortedException e) {
			throw e;
		} catch (BlockStoreException | VerificationException e) {
			throw e;
		} catch (RuntimeException e) {
			throw e;
		} catch (Exception e) {
			// runInOwnedBatch is generic over its action; the reorg itself only
			// throws these two checked families.
			throw new BlockStoreException(e);
		}
		if (ownsBatch && outcome[0] != null) {
			// The owned batch has committed; only now is it safe to put the
			// abandoned branch's transactions back into the mempool.
			outcome[0].settle();
		}
		return outcome[0];
	}

	/**
	 * Translate an ordered-batch reorg abort for the incoming-connect queue.
	 * A retryable winner (no consensus-invalid block identified) must stay a
	 * {@link MissingDependencyException} so {@code processChainConnected}
	 * retains it; an identified invalid winner is quarantined and delivered as
	 * a non-retryable verification failure so its queue row is dropped.
	 */
	static VerificationException reorgFailureForConnect(ReorgAbortedException e,
			net.bigtai.server.service.GhostService ghost) {
		if (e.rejected() != null) {
			if (ghost != null) {
				ghost.rejectBlock(e.rejected());
			}
			return new VerificationException(
					"reorg reconnect failed for invalid block " + e.rejected(), e);
		}
		return new MissingDependencyException(
				"reorg reconnect failed after unwind; keeping the winner queued for retry");
	}

	/** Gated entry used by {@link #updateChainConnected}; honors the interval. */
	private void maybeReconcileParallelBranches(BlockStoreInterface store) throws BlockStoreException {
		if (reconcileMinIntervalMs <= 0) {
			return;
		}
		long now = System.currentTimeMillis();
		if (now - lastReconcileMs < reconcileMinIntervalMs) {
			return;
		}
		lastReconcileMs = now;
		reconcileParallelBranches(store);
	}

	/**
	 * Deferred non-chain blocks (solid = 0) get one solidity re-check per
	 * sweep. They were stored while their predecessor was not yet solid; the
	 * bytes then made every re-delivery look like an echo
	 * (BlockService.addConnectedBlock) and the reference sweep cannot use
	 * them, so without this pass they never confirm — observed 2026-10-29 as
	 * token creations stuck at solid=0 on all three ORDER nodes while their
	 * parents had been solid for minutes.
	 *
	 * <p>
	 * Bounded per pass and gated by an interval: each candidate re-runs the
	 * normal connect path (checkSolidity + solidifyBlock), which is cheap for
	 * a handful of blocks. {@code <= 0} disables the sweep.
	 */
	@org.springframework.beans.factory.annotation.Value("${pos.deferredRecheckMs:30000}")
	private long deferredRecheckMinIntervalMs = 30000;

	private volatile long lastDeferredRecheckMs = 0L;

	/** Max candidates re-checked per pass; the rest wait for the next one. */
	private static final int DEFERRED_RECHECK_LIMIT = Integer.getInteger("pos.deferredRecheckLimit", 200);

	/** Give up on a block after this many re-checks (it can never be solid). */
	private static final int DEFERRED_RECHECK_MAX_ATTEMPTS = Integer.getInteger("pos.deferredRecheckAttempts", 120);

	private final java.util.concurrent.ConcurrentHashMap<Sha256Hash, Integer> deferredRecheckCounts =
			new java.util.concurrent.ConcurrentHashMap<>();

	/** Test/config hook: {@code <= 0} disables the automatic (gated) sweep. */
	public void setDeferredRecheckMinIntervalMs(long ms) {
		this.deferredRecheckMinIntervalMs = ms;
	}

	private void maybeRecheckDeferredBlocks(BlockStoreInterface store) {
		if (deferredRecheckMinIntervalMs <= 0) {
			return;
		}
		long now = System.currentTimeMillis();
		if (now - lastDeferredRecheckMs < deferredRecheckMinIntervalMs) {
			return;
		}
		lastDeferredRecheckMs = now;
		try {
			recheckDeferredBlocks(store);
		} catch (Exception e) {
			// Never let a repair sweep abort the chain-connect pass.
			log.debug("deferred re-check sweep failed: {}", e.getMessage());
		}
	}

	/**
	 * Re-runs the connect check for stored non-chain blocks that were deferred
	 * as MissingPredecessor. A block whose predecessor has since become solid
	 * is promoted here (solid=2) and becomes referenceable/confirmable again.
	 */
	public void recheckDeferredBlocks(BlockStoreInterface store) throws BlockStoreException {
		ServiceBaseConnect serviceBase = newConnector();
		TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(store);
		long cutoffHeight = serviceBase.getCurrentCutoffHeight(maxConfirmedReward, store);
		List<Sha256Hash> hashes = store.deferredNonChainHashes(cutoffHeight, DEFERRED_RECHECK_LIMIT);
		if (hashes.isEmpty()) {
			return;
		}
		int promoted = 0, stillDeferred = 0, exhausted = 0;
		for (Sha256Hash hash : hashes) {
			int attempts = deferredRecheckCounts.merge(hash, 1, Integer::sum);
			if (attempts > DEFERRED_RECHECK_MAX_ATTEMPTS) {
				exhausted++;
				continue;
			}
			try {
				Block block = store.get(hash);
				if (block == null) {
					continue;
				}
				// allowUnsolid: this is a repair, never a rejection path.
				addBlock(block, true, store);
				net.bigtai.core.BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(hash);
				if (evaluation != null && evaluation.getSolid() >= 1) {
					promoted++;
					deferredRecheckCounts.remove(hash);
				} else {
					stillDeferred++;
				}
			} catch (Exception e) {
				stillDeferred++;
				log.debug("deferred re-check failed for {}: {}", hash, e.getMessage());
			}
		}
		if (promoted > 0) {
			log.info("deferred re-check: promoted {} of {} deferred non-chain block(s) ({} still waiting, {} exhausted)",
					promoted, hashes.size(), stillDeferred, exhausted);
		}
		if (deferredRecheckCounts.size() > 50_000) {
			// Bound memory; only unconfirmed blocks matter.
			deferredRecheckCounts.clear();
		}
	}

	/**
	 * Layer scoping gate: a node only accepts the block types its
	 * {@link NetworkParameters} allow. This is the enforcement point that used to
	 * be dead code in {@code checkBlockBeforeSave} — every ingestion path
	 * (gossip, sync, batch, local save) funnels through {@link #addNonChain} /
	 * {@link #addChain}, so the allow-set is now consulted everywhere. L0-only
	 * types (e.g. TOKEN_CREATION) cannot be smuggled onto an L1 chain.
	 */
	private void checkAllowedBlockType(Block block) throws BlockStoreException {
		if (skipAllowedBlockTypeCheck.get() > 0) {
			return;
		}
		if (block.getBlockType() == null
				|| !networkParameters.getAllowedBlockTypes().contains(block.getBlockType())) {
			throw new VerificationException("Block type " + block.getBlockType() + " is not allowed on chain "
					+ networkParameters.getChainId());
		}
	}

	public boolean addBlock(Block block, boolean allowUnsolid, BlockStoreInterface store) throws BlockStoreException {
		boolean added;
		if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
			added = addChain(block, store);
		} else {
			added = addNonChain(block, allowUnsolid, store);
		}
		// Spend-pending tracking is unnecessary in PoS mode: double-spend
		// prevention is handled by the mempool and validator consensus
		// (GHOST/Casper) rather than UTXO-level flags.  Re-enable for PoW
		// chains by adding a configuration flag.

		return added;
	}

	/*
	 * speedup of sync without updateTransactionOutputSpendPending.
	 */
	public void addFromSync(Block block, boolean allowUnsolid, BlockStoreInterface store) throws BlockStoreException {
		checkAllowedBlockType(block);
		if (alreadyPruned(block, store)) {
			return;
		}
		if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
			// R7 (2026-12-04 review): only THIS chain's root may be stored as a
			// genesis. The old path accepted any INITIAL block from any peer,
			// wrote it as solid=2 and confirmed=true — an unauthenticated remote
			// could inject a block the node never validated and have it treated
			// as a chain root. A foreign root that is genuinely needed as a
			// referenced predecessor must be stored as an unconfirmed non-chain
			// block, not as our genesis.
			// FC-N11 (2026-12-15 review): use the genesis this store was
			// actually created with, not one derived from current parameters. A
			// parameter change would otherwise install a second cl-0 root.
			List<byte[]> storedGenesis;
			try {
				storedGenesis = store.blocksFromChainLength(0, 0);
			} catch (Exception e) {
				log.warn("Refusing genesis-type block {}: stored chain identity is unreadable",
						block.getHashAsString());
				return;
			}
			Sha256Hash localGenesis = net.bigtai.server.service.SyncBlockService
					.genesisIdentity(networkParameters, storedGenesis);
			if (!localGenesis.equals(block.getHash())) {
				log.warn("Refusing foreign genesis-type block {} from sync", block.getHashAsString());
				return;
			}
			// A BLOCKTYPE_INITIAL block is a chain root: it is created locally
			// at store init (createNewStore) without verification, and by
			// definition it carries THE coinbase that verifyTransactions
			// rejects (BLOCKTYPE_INITIAL disallows coinbase).
			store.put(block);
			store.updateBlockEvaluationChainlength(block.getHash(), 0);
			store.updateBlockEvaluationSolid(block.getHash(), 2);
			store.updateBlockEvaluationConfirmed(block.getHash(), true);
			return;
		}
		if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
			// Sync ingest queues BYTES ONLY (header-validated). addChain runs
			// verifyTransactions against the local UTXO set, which rejects a
			// legitimate PARALLEL beacon whose inputs are unknown/already spent
			// on this node's branch — observed on a cold social replay: the
			// ancestor beacons at cl 184/185 were served by the peer yet every
			// fetch dropped them (swallowed at debug), so every descendant
			// deferred with dependency=absent-local and the replay froze at
			// cl 386. Connect re-validates each beacon in context (fork choice
			// decides canonical vs parallel), so queueing unverified is safe
			// and is what this path's "speedup of sync" contract intends.
			block.verifyHeader();
			// V6 (2026-12-05 review): a body-tampered block must not take a
			// beacon's queue slot ahead of the valid one. verifyTransactions is
			// body-only (merkle root + transaction structure); it does not need
			// the local UTXO set, so a legitimate parallel beacon still queues.
			block.verifyTransactions();
			saveChainBlockQueue(block, store, false);
		} else {
			addNonChain(block, allowUnsolid, store, true);
		}

	}

	public boolean addChain(Block block, BlockStoreInterface store) throws BlockStoreException {

		// Layer scoping: only accept block types allowed on this chain.
		checkAllowedBlockType(block);
		if (alreadyPruned(block, store)) {
			return false;
		}

		// Check the block is formally valid
		block.verifyHeader();
		block.verifyTransactions();
		// no more check add data
		saveChainBlockQueue(block, store, false);

		return true;
	}

	public void updateChain() throws BlockStoreException {
		updateChain(false);
	}

	/*
	 * updateChainConnected and updateConfirmed can not run in parallel
	 */
public void updateChain(boolean confirmTimebox) throws BlockStoreException {
		updateChainConnected();
		// PoS mode — block confirmation is handled by Casper finality,
		// not PoW-style reward-chain confirmation.  Skipping the full
		// DAG scan in updateConfirmed() avoids a ~50 s bottleneck on
		// 50 k-block chains.
		// updateUnConfirmedDo is likewise skipped inside
		// updateChainConnected — see the comment there.
		if (confirmTimebox)
			updateConfirmedTimeBoxed();
	}

	/** Persisted lock row that serialises every chain-driver pass. */
	public static final String CHAIN_LOCK_ID = "chain";

	/**
	 * K2 (2026-12-07 review): the lease is short and renewed by a heartbeat.
	 *
	 * <p>The previous 6-hour lease was a crash-recovery dead end: a row left by
	 * a kill -9 / OOM / docker stop kept every chain pass skipped for up to six
	 * hours, and when the whole mesh restarted at once the chain stalled. The
	 * row now expires 60 s after its owner stops renewing it. A live owner
	 * renews it every 15 s from a dedicated connection, so a long initial sync
	 * is still protected. A restarted node re-acquires within one lease.
	 */
	public static final long CHAIN_LOCK_LEASE_MS = 60_000L;

	/**
	 * Backwards-compatible name for the lease. Kept because external callers
	 * and tests refer to it; it no longer means "six hours".
	 */
	public static final long CHAIN_LOCK_TIME_MS = CHAIN_LOCK_LEASE_MS;

	/** How often a held lease is renewed. Must be well below the lease. */
	static final long CHAIN_LOCK_RENEW_MS = 15_000L;

	/**
	 * Chain locks held by THIS thread. The persisted row is not reentrant, but
	 * the initial-sync driver holds it for its whole body and calls
	 * {@link #updateChain()} (which takes it again) inside; without this the
	 * nested pass would silently skip and the cold node would never connect.
	 *
	 * <p>Each entry carries the lease object whose token is renewed in place by
	 * the heartbeat. Release reads the CURRENT token, so a renewal never makes
	 * the owner's own release a no-op.
	 */
	private static final ThreadLocal<java.util.Map<String, HeldChainLock>> HELD_CHAIN_LOCKS =
			ThreadLocal.withInitial(java.util.HashMap::new);

	/** Supplies a store on its own connection for the lease heartbeat. */
	@FunctionalInterface
	public interface HeartbeatStoreSupplier {
		BlockStoreInterface get() throws Exception;
	}

	/** One persisted lease held by this JVM. Token changes on every renewal. */
	private static final class ChainLease {
		final String lockId;
		volatile long token;
		volatile boolean lost;
		/** M-1: set under the monitor before release; a late heartbeat must stop. */
		volatile boolean released;
		/** Null for test/static callers: lease expires instead of heartbeating. */
		final HeartbeatStoreSupplier heartbeatStore;

		ChainLease(String lockId, long token, HeartbeatStoreSupplier heartbeatStore) {
			this.lockId = lockId;
			this.token = token;
			this.heartbeatStore = heartbeatStore;
		}
	}

	/** Every lease this JVM must keep alive, renewed by one daemon thread. */
	private static final java.util.Set<ChainLease> ACTIVE_LEASES =
			java.util.concurrent.ConcurrentHashMap.newKeySet();

	private static final java.util.concurrent.ScheduledExecutorService LEASE_HEARTBEAT =
			java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
				Thread t = new Thread(r, "chain-lock-heartbeat");
				t.setDaemon(true);
				return t;
			});

	static {
		LEASE_HEARTBEAT.scheduleWithFixedDelay(BlockStoreService::renewActiveLeases,
				CHAIN_LOCK_RENEW_MS, CHAIN_LOCK_RENEW_MS, TimeUnit.MILLISECONDS);
	}

	/**
	 * Renew every lease that has a heartbeat supplier. A renewal that loses the
	 * compare-and-swap means another owner reaped the lease: mark it lost so the
	 * stale owner's release cannot delete the new owner's row. A transient store
	 * error is NOT a lost lease; the next tick retries.
	 */
	private static void renewActiveLeases() {
		for (ChainLease lease : ACTIVE_LEASES) {
			if (lease.lost || lease.released || lease.heartbeatStore == null) {
				continue;
			}
			BlockStoreInterface store = null;
			try {
				store = lease.heartbeatStore.get();
				long now = System.currentTimeMillis();
				boolean renewedOk = true;
				boolean skip = false;
				// Serialize the token update with the commit fence and with
				// release, so a renewal can never race a release's token read.
				synchronized (lease) {
					if (lease.released || lease.lost) {
						skip = true;
					} else {
						long expected = lease.token;
						long renewed = now;
						if (renewed <= expected) {
							renewed = expected + 1;
						}
						renewedOk = store.updateLockobject(lease.lockId, expected, renewed);
						if (renewedOk) {
							lease.token = renewed;
						} else {
							lease.lost = true;
						}
					}
				}
				if (skip) {
					ACTIVE_LEASES.remove(lease);
					continue;
				}
				if (!renewedOk) {
					ACTIVE_LEASES.remove(lease);
					log.warn("chain lock '{}' was reaped by another owner; this process no longer holds it",
							lease.lockId);
				}
			} catch (Throwable e) {
				// M-4: never let one thrown Error kill the scheduled heartbeat
				// forever. A transient DB failure keeps the lease for the next tick.
				log.debug("chain lock heartbeat failed for '{}': {}", lease.lockId, e.getMessage());
			} finally {
				if (store != null) {
					try {
						store.close();
					} catch (Throwable ignored) {
						// best effort
					}
				}
			}
		}
	}


	private static final class HeldChainLock {
		final ChainLease lease;
		int depth;

		HeldChainLock(ChainLease lease) {
			this.lease = lease;
			this.depth = 1;
		}

		long token() {
			return lease.token;
		}
	}

	/**
	 * Acquire the persisted chain lock ({@code lockobject} row). Returns the
	 * owner token (the lease timestamp this call wrote), or -1 when another
	 * live operation owns it. A lock this same thread already holds is
	 * reentrant and returns the existing token.
	 */
	static long acquireChainLockToken(BlockStoreInterface store, String lockId, long lockTimeMs)
			throws BlockStoreException {
		return acquireChainLockToken(store, lockId, lockTimeMs, null);
	}

	/**
	 * Acquire with a heartbeat supplier. {@code heartbeatStore} (when non-null)
	 * opens the connection used to renew the lease while the action runs.
	 */
	static long acquireChainLockToken(BlockStoreInterface store, String lockId, long lockTimeMs,
			HeartbeatStoreSupplier heartbeatStore) throws BlockStoreException {
		java.util.Map<String, HeldChainLock> held = HELD_CHAIN_LOCKS.get();
		HeldChainLock current = held.get(lockId);
		if (current != null) {
			current.depth++;
			return current.token();
		}
		LockObject lock = store.selectLockobject(lockId);
		long now = System.currentTimeMillis();
		if (lock == null) {
			try {
				store.insertLockobject(new LockObject(lockId, now));
				held.put(lockId, registerLease(lockId, now, heartbeatStore));
				return now;
			} catch (Exception e) {
				// Another driver inserted it first — that driver owns it.
				return -1L;
			}
		}
		Long stored = lock.getLocktime();
		// H8: a lease older than the window is stale, and a timestamp further in
		// the future than the whole window is impossible (clock skew/corruption).
		// Treating the future value as live made `locktime < now - lease` false
		// forever, so one bad row wedged every chain pass permanently.
		boolean stale = stored == null
				|| stored.longValue() < now - lockTimeMs
				|| stored.longValue() > now + lockTimeMs;
		if (stale) {
			long token = now;
			if (stored != null && stored.longValue() == token) {
				token++;
			}
			// R4: CAS the stale token. The old delete-then-insert let two
			// drivers both decide the row was stale; the second delete removed
			// the first driver's fresh row and both then believed they owned
			// the lock. Only one CAS can win.
			if (stored != null) {
				try {
					if (!store.updateLockobject(lockId, stored.longValue(), token)) {
						return -1L; // another driver took over first
					}
					held.put(lockId, registerLease(lockId, token, heartbeatStore));
					return token;
				} catch (UnsupportedOperationException unsupported) {
					// Non-CAS store (test fake): fall through to the legacy path.
				}
			}
			store.deleteLockobject(lockId);
			store.insertLockobject(new LockObject(lockId, token));
			held.put(lockId, registerLease(lockId, token, heartbeatStore));
			return token;
		}
		return -1L;
	}

	private static HeldChainLock registerLease(String lockId, long token,
			HeartbeatStoreSupplier heartbeatStore) {
		ChainLease lease = new ChainLease(lockId, token, heartbeatStore);
		if (heartbeatStore != null) {
			ACTIVE_LEASES.add(lease);
		}
		return new HeldChainLock(lease);
	}

	/**
	 * Turns a stale lease into a fresh one without a driver change. Used by
	 * callers that only need the "is it free?" answer.
	 */
	static void stopLeaseHeartbeat(HeldChainLock heldLock) {
		if (heldLock != null && heldLock.lease != null) {
			ACTIVE_LEASES.remove(heldLock.lease);
		}
	}

	/** Boolean form for callers that only need to know whether they now own it. */
	static boolean acquireChainLock(BlockStoreInterface store, String lockId, long lockTimeMs)
			throws BlockStoreException {
		return acquireChainLockToken(store, lockId, lockTimeMs) >= 0;
	}

	/**
	 * Release one depth of a lock owned by {@code token}. Returns false when
	 * this caller is not the owner (or the token is not the held one): a foreign
	 * release is a no-op, never a delete.
	 */
	static boolean releaseChainLock(BlockStoreInterface store, String lockId, long token) {
		java.util.Map<String, HeldChainLock> held = HELD_CHAIN_LOCKS.get();
		HeldChainLock current = held.get(lockId);
		if (current == null) {
			return false; // this operation does not own the lock
		}
		if (current.depth > 1) {
			current.depth--;
			return true;
		}
		held.remove(lockId);
		ChainLease lease = current.lease;
		if (store == null) {
			lease.released = true;
			ACTIVE_LEASES.remove(lease);
			return true;
		}
		// M-1: perform the whole release under the lease monitor and mark it
		// released first. A heartbeat that was already selected by the scheduler
		// re-checks the flag inside the same monitor and cannot renew a token we
		// have decided to release.
		synchronized (lease) {
			lease.released = true;
			ACTIVE_LEASES.remove(lease);
			if (lease.lost) {
				// Another owner reaped and replaced the row; never delete it.
				log.warn("chain lock '{}' was lost to another owner; this release is a no-op", lockId);
				return true;
			}
			long ownedToken = lease.token;
			try {
				// Delete atomically only when the row still holds OUR token. A
				// read followed by an unconditional delete could remove a new
				// owner's row after an in-flight renewal. Test proxies that do not
				// implement the capability keep the read/delete path.
				boolean conditional = false;
				try {
					conditional = store.supportsConditionalLockDelete();
				} catch (UnsupportedOperationException notSupported) {
					// legacy/test store
				}
				if (conditional && store.deleteLockobject(lockId, ownedToken)) {
					return true;
				}
				LockObject row = store.selectLockobject(lockId);
				if (row != null && row.getLocktime() != null
						&& row.getLocktime().longValue() == ownedToken) {
					store.deleteLockobject(lockId);
					return true;
				}
				if (row != null) {
					// Our lease was reaped and another owner wrote a new one. Leave
					// it alone; deleting it would release a lock we no longer own.
					log.warn("chain lock '{}' was re-acquired by another owner; this release is a no-op",
							lockId);
				}
			} catch (Exception e) {
				log.warn("chain lock release failed: {}", e.getMessage());
				// K2: a failed delete must not strand the row until the lease
				// expires. Expire it in place (CAS on our own token) so the next
				// pass reaps it immediately instead of waiting a whole lease.
				try {
					store.updateLockobject(lockId, ownedToken, 0L);
				} catch (Exception ignored) {
					// The lease is short; the next owner will still recover it.
				}
			}
		}
		return true;
	}

	/** Release using the token held by this thread, if any. */
	static void releaseChainLock(BlockStoreInterface store, String lockId) {
		HeldChainLock current = HELD_CHAIN_LOCKS.get().get(lockId);
		if (current != null) {
			releaseChainLock(store, lockId, current.token());
		}
	}

	/**
	 * Run {@code action} while holding the persisted chain lock and ALWAYS
	 * release it, including on an Error or a failure inside the action. Without
	 * the finally, one failed connect pass left the lock row behind for
	 * {@code LockTime} (16+ minutes) while the connect queue grew.
	 *
	 * <p>Also the initial-sync transaction boundary: the whole history pull runs
	 * under the same lock the chain driver uses, so a per-page connect cannot
	 * race a reconcile. The nested {@link #updateChain()} call is reentrant.
	 */
	public static void runWithChainLock(BlockStoreInterface store, String lockId, long lockTimeMs,
			BlockStoreAction action) throws BlockStoreException {
		runWithChainLock(store, lockId, lockTimeMs, null, action);
	}

	/**
	 * Same as {@link #runWithChainLock(BlockStoreInterface, String, long,
	 * BlockStoreAction)} but keeps the short lease alive through
	 * {@code heartbeatStore}. Production callers pass a supplier that opens a
	 * dedicated pooled connection; tests and short static passes pass null.
	 */
	public static void runWithChainLock(BlockStoreInterface store, String lockId, long lockTimeMs,
			HeartbeatStoreSupplier heartbeatStore, BlockStoreAction action) throws BlockStoreException {
		long token = heartbeatStore == null
				? acquireChainLockToken(store, lockId, lockTimeMs)
				: acquireChainLockToken(store, lockId, lockTimeMs, heartbeatStore);
		if (token < 0) {
			// K2: never skip silently. A held lock is normal contention, but an
			// operator must be able to see that a pass did nothing.
			log.info("chain pass skipped: lock '{}' is held by another owner", lockId);
			return;
		}
		try {
			action.run();
		} catch (BlockStoreException e) {
			throw e;
		} catch (RuntimeException e) {
			throw e;
		} catch (Exception e) {
			throw new BlockStoreException(e);
		} finally {
			releaseChainLock(store, lockId, token);
		}
	}

	/**
	 * Heartbeat supplier for production passes. Returns null when the service is
	 * used without a {@link StoreService} (unit tests); the short lease then
	 * simply expires instead of being renewed.
	 */
	private HeartbeatStoreSupplier chainLockHeartbeat() {
		return chainLockHeartbeat(storeService);
	}

	/**
	 * M-3: the shared heartbeat supplier. Every chain-lock holder (driver,
	 * sync, anchor watcher) must draw from the dedicated consensus pool, not the
	 * submit/API pool, which can be exhausted under load and has a 30 s acquire
	 * timeout longer than the lease.
	 */
	public static HeartbeatStoreSupplier chainLockHeartbeat(
			net.bigtai.server.service.StoreService storeService) {
		if (storeService == null) {
			return null;
		}
		return () -> {
			net.bigtai.server.service.StoreService.enterPosContext();
			try {
				return storeService.getStore();
			} finally {
				net.bigtai.server.service.StoreService.exitPosContext();
			}
		};
	}

	/** Thrown when a pass discovers that its chain-lock lease was reaped. */
	public static final class ChainLockLostException extends BlockStoreException {
		private static final long serialVersionUID = 1L;

		public ChainLockLostException(String message) {
			super(message);
		}
	}

	/**
	 * C3 fencing inside the committing transaction: the lock row is read
	 * {@code FOR UPDATE}, so the reaper's compare-and-swap either happened
	 * before this read (the token differs and the commit is refused) or waits
	 * for our commit. This closes the check-then-commit window of
	 * {@link #assertChainLockStillHeld}. Call only while a database batch is
	 * open; stores without transactional rows fall back to a plain read.
	 */
	static void assertChainLockStillHeldInTransaction(BlockStoreInterface store, String lockId)
			throws BlockStoreException {
		HeldChainLock current = HELD_CHAIN_LOCKS.get().get(lockId);
		if (current == null || store == null) {
			return;
		}
		ChainLease lease = current.lease;
		if (lease.heartbeatStore == null) {
			// Static/test lease without a heartbeat: the row is authoritative,
			// and these callers do not model a concurrent reaper.
			return;
		}
		synchronized (lease) {
			if (lease.lost) {
				throw new ChainLockLostException("chain lock '" + lockId
						+ "' was lost before commit; refusing to write");
			}
			LockObject row;
			try {
				row = store.selectLockobjectForUpdate(lockId);
			} catch (UnsupportedOperationException notTransactional) {
				// Test/legacy store without a transactional lock row: keep the
				// old read-only fence rather than failing the commit.
				try {
					row = store.selectLockobject(lockId);
				} catch (Exception e) {
					throw new net.bigtai.server.data.TransientCheckException(
							"chain-lock commit fence could not be verified", e);
				}
			} catch (Exception e) {
				throw new net.bigtai.server.data.TransientCheckException(
						"chain-lock commit fence could not be verified", e);
			}
			if (row == null || row.getLocktime() == null
					|| row.getLocktime().longValue() != lease.token) {
				lease.lost = true;
				ACTIVE_LEASES.remove(lease);
				throw new ChainLockLostException("chain lock '" + lockId
						+ "' is now owned by another driver; refusing to commit");
			}
		}
	}

	/**
	 * M-2: fence an AUTOCOMMIT write (a checkpoint row written after the
	 * owned batch committed). If this thread holds the chain lock, a lost lease
	 * refuses the write; outside a lock this is a no-op. Callers persist only
	 * after this returns.
	 */
	public static void assertChainLockStillHeldForWrite(BlockStoreInterface store)
			throws BlockStoreException {
		assertChainLockStillHeld(store, CHAIN_LOCK_ID);
	}

	/**
	 * C3 fencing: if this thread holds the chain lock, verify the persisted row
	 * still contains OUR token before allowing a commit. A lease reaped by
	 * another driver fails closed (the transaction is aborted by the caller).
	 * Calls outside a held lock are a no-op so legacy paths keep their old
	 * transaction boundary.
	 */
	static void assertChainLockStillHeld(BlockStoreInterface store, String lockId)
			throws BlockStoreException {
		HeldChainLock current = HELD_CHAIN_LOCKS.get().get(lockId);
		if (current == null || store == null) {
			return;
		}
		ChainLease lease = current.lease;
		if (lease.heartbeatStore == null) {
			// Static/test lease without a heartbeat: the row is authoritative,
			// but there is no long-running owner to protect here.
			return;
		}
		synchronized (lease) {
			if (lease.lost) {
				throw new ChainLockLostException("chain lock '" + lockId
						+ "' was lost before commit; refusing to write");
			}
			// Read through a FRESH consensus-pool session, not the caller's
			// possibly-still-open batch transaction (which may not see a
			// concurrent renewal at a stronger isolation level).
			BlockStoreInterface checkStore = store;
			boolean closeCheck = false;
			LockObject row;
			try {
				if (lease.heartbeatStore != null) {
					checkStore = lease.heartbeatStore.get();
					closeCheck = true;
				}
				row = checkStore.selectLockobject(lockId);
			} catch (Exception e) {
				throw new net.bigtai.server.data.TransientCheckException(
						"chain-lock fence could not be verified", e);
			} finally {
				if (closeCheck && checkStore != null) {
					try {
						checkStore.close();
					} catch (Exception ignored) {
						// best effort
					}
				}
			}
			if (row == null || row.getLocktime() == null
					|| row.getLocktime().longValue() != lease.token) {
				lease.lost = true;
				ACTIVE_LEASES.remove(lease);
				throw new ChainLockLostException("chain lock '" + lockId
						+ "' is now owned by another driver; refusing to commit");
			}
		}
	}

	public void updateChainConnected() throws BlockStoreException {
		String LOCKID = CHAIN_LOCK_ID;
		long LockTime = CHAIN_LOCK_LEASE_MS;
		BlockStoreInterface store = storeService.getStore();
		try {
			runWithChainLock(store, LOCKID, LockTime, chainLockHeartbeat(), () -> {
				Stopwatch watch = Stopwatch.createStarted();
				// PoS mode — updateUnConfirmedDo (which scans and updates
				// every unconfirmed block) is skipped because block
				// confirmation is handled by Casper finality, not by
				// reward chainlengths.  processChainConnected still runs
				// to connect blocks into the DAG.
				processChainConnected(store, false, true);
				// Fork-tip sweep while the chain lock is held: a parallel
				// branch that arrived earlier (or whose proposer was stalled)
				// may never see another arrival of its tip, so one-shot
				// shouldAdoptBranch at connect time is not enough to converge
				// after a first-wins split. Re-evaluate any local divergent
				// tips against fork choice on an interval instead.
				maybeReconcileParallelBranches(store);
				// Repair pass: non-chain blocks deferred at ingest while their
				// predecessor was still unsolid are otherwise invisible to both
				// re-delivery and the reference sweep, so they never confirm.
				maybeRecheckDeferredBlocks(store);
				if (watch.elapsed(TimeUnit.MILLISECONDS) > 1000) {
					log.info("updateChain time {} ms.", watch.elapsed(TimeUnit.MILLISECONDS));
				}
				watch.stop();
			});
		} finally {
			if (store != null) {
				store.close();
			}
		}

	}

	/**
	 * Durable definitive-failure cache (survives restart).
	 *
	 * <p>The key is the exact encoded wire bytes, never the semantic beacon
	 * identity. The beacon identity deliberately excludes the proposer
	 * signature, so a copy with a corrupted/missing signature must not poison
	 * the valid copy of the same semantic beacon for the life of the node.
	 */
	public static final String REJECT_SERVICE = "reject";
	/**
	 * Durable consensus-invalid verdicts bound to the exact block + chain context
	 * and wire artifact (reason + proof), never an unconditional in-memory hash.
	 */
	public static final String CONSENSUS_INVALID_SERVICE = "consensusinvalid";

	private static String rejectionKey(byte[] wireBytes) {
		return Sha256Hash.twiceOf(wireBytes).toString();
	}

	/**
	 * Exact chain context for a verdict: the block's semantic identity, its
	 * reward parent (or DAG parents for non-beacons) and reward chainlength.
	 */
	private static String consensusInvalidKey(Block block) {
		try {
			if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON
					&& block.getTransactions() != null && !block.getTransactions().isEmpty()) {
				RewardInfo ri = new RewardInfo().parseChecked(
						block.getTransactions().get(0).getData());
				if (ri != null) {
					return block.getHash() + "|" + ri.getPrevRewardHash() + "|" + ri.getChainlength();
				}
			}
		} catch (Exception ignore) {
			// fall through to the DAG/height context
		}
		return block.getHash() + "|" + block.getPrevBlockHash() + "|"
				+ block.getPrevBranchBlockHash() + "|" + block.getHeight();
	}

	/** Durable verdict value carrying the reason and exact wire proof. */
	private static byte[] consensusInvalidValue(Block block, String reason) {
		String safe = reason == null ? "invalid" : reason.replace('\n', ' ').replace('\r', ' ');
		if (safe.length() > 1024) {
			safe = safe.substring(0, 1024);
		}
		return ("wire=" + block.validationArtifactKey() + ";reason=" + safe)
				.getBytes(java.nio.charset.StandardCharsets.UTF_8);
	}

	/**
	 * Archive the wire bytes of an invalid non-beacon block without treating it
	 * as a valid connected block. A referencing beacon may need to read the
	 * bytes to classify the reference; the exact-wire rejection verdict keeps
	 * it from being re-admitted/queued after restart.
	 */
	private void archiveInvalidBytes(Block block, BlockStoreInterface store) {
		if (block == null || store == null
				|| block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
			return;
		}
		try {
			if (store.get(block.getHash()) == null) {
				store.put(block);
			}
		} catch (Exception e) {
			log.debug("could not archive invalid block bytes {}: {}", block.getHash(), e.getMessage());
		}
	}

	/** Record a deterministic, context-bound consensus-invalid verdict. */
	public static void markConsensusInvalid(Block block, BlockStoreInterface store, String reason) {
		if (block == null || store == null) {
			return;
		}
		try {
			store.savePosState(CONSENSUS_INVALID_SERVICE, consensusInvalidKey(block),
					consensusInvalidValue(block, reason));
		} catch (Exception e) {
			log.debug("could not persist consensus-invalid verdict for {}: {}",
					block.getHash(), e.getMessage());
		}
		// Keep the exact-wire admission cache in sync (survives restart and
		// never poisons a different wire encoding of the same semantic beacon).
		markRejected(block, store, reason);
	}

	/** Record a deterministic verdict for a block already stored locally. */
	public static void markConsensusInvalid(Sha256Hash hash, BlockStoreInterface store, String reason) {
		if (hash == null || store == null) {
			return;
		}
		try {
			Block block = store.get(hash);
			if (block != null) {
				markConsensusInvalid(block, store, reason);
				return;
			}
			// The block bytes may not be readable yet; keep only the legacy
			// hashless key out of fork choice rather than fabricating context.
			log.debug("not recording context-bound verdict: block {} is unreadable", hash);
		} catch (Exception e) {
			log.debug("could not load block {} for consensus-invalid verdict: {}",
					hash, e.getMessage());
		}
	}

	/** True only for the same block, chain context and exact wire proof. */
	public static boolean isConsensusInvalid(Block block, BlockStoreInterface store) {
		if (block == null || store == null) {
			return false;
		}
		byte[] raw;
		try {
			raw = store.getPosState(CONSENSUS_INVALID_SERVICE, consensusInvalidKey(block));
		} catch (UnsupportedOperationException notSupported) {
			return false;
		} catch (Exception e) {
			// A store read failure is missing data, not "no proof": GHOST must
			// defer instead of silently treating the block as valid.
			throw new net.bigtai.server.data.TransientCheckException(
					"could not read consensus-invalid verdict for " + block.getHash(), e);
		}
		if (raw == null || raw.length == 0) {
			return false;
		}
		String stored = new String(raw, java.nio.charset.StandardCharsets.UTF_8);
		return stored.contains("wire=" + block.validationArtifactKey() + ";");
	}

	/** True when the stored block has a context-bound consensus-invalid proof. */
	public static boolean isConsensusInvalid(Sha256Hash hash, BlockStoreInterface store) {
		if (hash == null || store == null) {
			return false;
		}
		Block block;
		try {
			block = store.get(hash);
		} catch (UnsupportedOperationException notSupported) {
			return false;
		} catch (Exception e) {
			throw new net.bigtai.server.data.TransientCheckException(
					"could not read block for consensus-invalid verdict " + hash, e);
		}
		return block != null && isConsensusInvalid(block, store);
	}

	public static boolean isRejected(Block block, BlockStoreInterface store) {
		if (block == null || store == null) {
			return false;
		}
		try {
			return isRejected(block.unsafeBitcoinSerialize(), store);
		} catch (RuntimeException e) {
			return false;
		}
	}

	public static boolean isRejected(byte[] wireBytes, BlockStoreInterface store) {
		if (wireBytes == null || wireBytes.length == 0 || store == null) {
			return false;
		}
		try {
			return store.getPosState(REJECT_SERVICE, rejectionKey(wireBytes)) != null;
		} catch (UnsupportedOperationException notSupported) {
			return false;
		} catch (Exception e) {
			return false;
		}
	}

	public static void markRejected(Block block, BlockStoreInterface store, String reason) {
		if (block == null || store == null) {
			return;
		}
		try {
			markRejected(block.unsafeBitcoinSerialize(), store, reason);
		} catch (RuntimeException e) {
			log.debug("could not serialize rejected block: {}", e.getMessage());
		}
	}

	public static void markRejected(byte[] wireBytes, BlockStoreInterface store, String reason) {
		if (wireBytes == null || wireBytes.length == 0 || store == null) {
			return;
		}
		String key = rejectionKey(wireBytes);
		try {
			store.savePosState(REJECT_SERVICE, key,
					(reason == null ? "invalid" : reason).getBytes(java.nio.charset.StandardCharsets.UTF_8));
		} catch (Exception e) {
			log.debug("could not persist rejection for {}: {}", key, e.getMessage());
		}
	}

	/**
	 * Local queue classification for a beacon. Priority 0 is ONLY an actually
	 * elected proposer (chain-derived selection set + seed + signature); an
	 * active key that is not elected is demoted to priority 3 instead of being
	 * treated as validator-derived. Unknown signatures stay priority 1/2 so the
	 * connect window can reserve capacity for them.
	 */
	private static final class QueueProposer {
		final byte[] pubkey;
		final boolean elected;

		QueueProposer(byte[] pubkey, boolean elected) {
			this.pubkey = pubkey;
			this.elected = elected;
		}
	}

	private QueueProposer classifyQueueProposer(Block block, BlockStoreInterface store) {
		if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_BEACON
				|| block.getTransactions() == null) {
			return null;
		}
		try {
			net.bigtai.core.SlotData sd = net.bigtai.core.SlotDataCodec.of(block);
			if (sd == null || sd.getProposerSignature() == null || sd.getProposerSignature().length == 0) {
				return null;
			}
			Sha256Hash parentHash = rewardParentOf(block);
			Block parent = parentHash == null ? null : store.get(parentHash);
			List<StakeRecord> active = new java.util.ArrayList<>();
			if (parent != null) {
				active = net.bigtai.server.service.SlotService.selectionValidators(sd.getSlot(), parent, store,
						networkParameters.getSlotsPerEpoch());
				if (active == null) {
					active = new java.util.ArrayList<>();
				}
			}
			if (active.isEmpty()) {
				try {
					active = store.getActiveStakeDeposits();
				} catch (Exception ignore) {
					active = new java.util.ArrayList<>();
				}
			}
			if (active == null || active.isEmpty()) {
				return null;
			}
			net.bigtai.core.Sha256Hash commitment = net.bigtai.core.BeaconCommitment.compute(block, sd);
			// Actual election validity: the signed proposer must be the expected
			// proposer for this slot/parent, not merely any locally-active key.
			if (parent != null) {
				try {
					byte[] mix = net.bigtai.server.service.RandaoService.seedForAncestry(parent,
							sd.getSlot(), networkParameters.getSlotsPerEpoch(), store);
					long expectedIdx = net.bigtai.server.service.SlotService.selectProposerForSlot(
							sd.getSlot(), active, mix);
					if (expectedIdx >= 0 && expectedIdx < active.size()) {
						byte[] expected = active.get((int) expectedIdx).getPubkey();
						if (expected != null && net.bigtai.crypto.pq.PQScriptUtils.verifyPQ(expected,
								sd.getProposerSignature(), commitment)) {
							return new QueueProposer(expected, true);
						}
					}
				} catch (Exception ignore) {
					// Missing election inputs: fall through to active-signer check.
				}
			}
			for (StakeRecord r : active) {
				byte[] pub = r == null ? null : r.getPubkey();
				if (pub != null && net.bigtai.crypto.pq.PQScriptUtils.verifyPQ(pub,
						sd.getProposerSignature(), commitment)) {
					return new QueueProposer(pub, false);
				}
			}
		} catch (Exception ignore) {
			// Priority is best-effort local hardening only.
		}
		return null;
	}

	/**
	 * Reserved source bucket for a proposer this node cannot validate against a
	 * chain-registered key. Never derive a source from attacker-chosen
	 * signature bytes: all unverified candidates share this bounded bucket so
	 * distinct signatures/missing signatures cannot fill a chainlength bucket.
	 */
	private static final byte[] UNVERIFIED_PROPOSER_SOURCE =
			Sha256Hash.of("unverified-proposer-queue-source".getBytes(java.nio.charset.StandardCharsets.UTF_8))
					.getBytes();

	private void saveChainBlockQueue(Block block, BlockStoreInterface store, boolean orphan)
			throws BlockStoreException {
		if (isRejected(block, store)) {
			return;
		}
		// save the block
		try {
			store.beginDatabaseBatchWrite();
			// 2026-12-23 review item 7: queue order is by LOCAL receive time, not
			// a submitter-declared timestamp. A block time of 0 otherwise won
			// the window ordering for an attacker's junk at tip+1.
			ChainBlockQueue chainBlockQueue = new ChainBlockQueue(block.getHash().getBytes(),
					block.unsafeBitcoinSerialize(), block.getLastMiningRewardBlock(), orphan,
					System.currentTimeMillis() / 1000L);
			Sha256Hash parent = rewardParentOf(block);
			QueueProposer proposer = classifyQueueProposer(block, store);
			boolean parentKnown = parent != null && store.get(parent) != null;
			byte[] source = proposer != null ? proposer.pubkey : UNVERIFIED_PROPOSER_SOURCE;
			chainBlockQueue.setParent(parent != null ? parent.getBytes() : null);
			chainBlockQueue.setSource(source);
			int priority;
			if (proposer == null) {
				priority = parentKnown ? 1 : 2;
			} else if (proposer.elected) {
				priority = 0;
			} else {
				// An active key that is NOT the elected proposer for this slot is
				// a self-signed junk candidate: deprioritise, never reserve the
				// validator bucket for it.
				priority = 3;
			}
			chainBlockQueue.setPriority(priority);
			store.insertChainBlockQueue(chainBlockQueue);
			store.commitDatabaseBatchWrite();
		} catch (Exception e) {
			if (store != null) {
				store.abortDatabaseBatchWrite();
			}
			throw e;
		} finally {
			if (store != null) {
				store.defaultDatabaseBatchWrite();
			}
		}
	}

	/*
	 *  
	 */
	public void processChainConnected(BlockStoreInterface store, boolean updatelowchain, boolean throwException)
			throws VerificationException, BlockStoreException {
		int limit = serverConfiguration.getSyncblocks();
		// DEAD-WEIGHT PRUNE FIRST. A queued row that is ALREADY in the reward
		// chain can never extend the confirmed tip, and on a lagging node those
		// rows dominate the head of the queue (observed 2026-09-26 L0 eu2: the
		// first 1000 rows by chainlength were 1000/1000 connected, so every pass
		// pruned that same dead prefix and never reached the 5059 queued rows
		// ABOVE the tip — the queue looked full, the batch producer paused behind
		// it, and neither this connect pass nor the missing-referenced fetch ever
		// touched a block that would advance the chain). Archive their bytes
		// before deleting: the queue row is often the ONLY mesh-wide copy (peers
		// purge independently at the same height), and later beacons still
		// reference purged hashes.
		try {
			for (ChainBlockQueue staleCb : store.selectChainblockqueueConnected(false, limit)) {
				guardedDeleteChainQueue(staleCb, store);
			}
		} catch (Exception e) {
			log.debug("connected queue rows could not be pruned: {}", e.getMessage());
		}
		// Work window: rows NOT yet in the reward chain, ascending by chainlength
		// (a parent is therefore always offered before its child). Sub-tip
		// unrewarded entries are retained — a block at/below the confirmed tip is
		// only dead weight when it is ALREADY connected; when it is not, it may
		// be an ancestor of a competing, GHOST-winning branch about to win the
		// fork choice, and dropping it would leave that branch's later beacons
		// dangling with no reward parent so GHOST can never walk from genesis to
		// their head (observed: a synced node never reorgs onto the winning
		// chain). They connect on this pass, in ascending order.
		TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(store);
		long tip = maxConfirmedReward.getChainLength();
		// Sub-tip rows get at most half the window: sync re-queues dead siblings
		// at the tip faster than they are rejected, and an ascending window full of
		// them never reached tip+1 (ORDER ordereu2, 2026-10-28: 2585 at cl 12760).
		List<ChainBlockQueue> cbs = new ArrayList<>(
				store.selectChainblockqueueUnrewarded(false, Math.max(1, limit / 2), tip, false));
		int aboveLimit = Math.max(1, limit - cbs.size());
		// FC-N2 (2026-12-11 review): self-signed tip+1 beacons share the
		// honest beacon's chainlength and, ordered only by chainlength, can fill
		// the whole above-tip window forever. Fetch a wider window and put rows
		// whose parent is ALREADY stored first, with a deterministic tie-break,
		// so a connectable honest beacon is always in the first page.
		// 2026-12-23 review item 7: prioritisation happens BEFORE the LIMIT in
		// the store query; no larger unprioritised page can be flooded.
		List<ChainBlockQueue> above = new ArrayList<>(
				store.selectChainblockqueueUnrewardedPrioritized(false, aboveLimit, tip, true));
		prioritizeConnectable(above, store);
		cbs.addAll(above.subList(0, Math.min(aboveLimit, above.size())));
		if (!cbs.isEmpty()) {
			Stopwatch watch = Stopwatch.createStarted();
			log.info("selectChainblockqueue with size  {}", cbs.size());
			// Do NOT early-return when the confirmed tip is ahead of the highest
			// queued chainlength. A sub-tip entry is RETAINED when it is not yet
			// in the reward chain (it may be an ancestor of a competing,
			// GHOST-winning branch — see the work window above). Returning here
			// because those retained entries sit below the tip meant the pass
			// never reached the connect loop, so a single stale entry (observed:
			// maxQueuedCl=9405 against a tip of ~17k) froze the entire chain —
			// the production stall. The per-entry loop below is safe for sub-tip
			// entries: it reconnects stored-but-unrewarded ones and archives +
			// removes the rest. The true queue maximum is still logged for
			// diagnostics.
			try {
				long maxQueuedCl = store.getMaxChainblockqueueChainlength(false);
				if (maxConfirmedReward.getChainLength() > maxQueuedCl) {
					log.info("connect pass: maxQueuedCl={} < confirmed {} (continuing: retained sub-tip entries)",
							maxQueuedCl, maxConfirmedReward.getChainLength());
				}
			} catch (Exception e) {
				log.debug("queue max chainlength unavailable: {}", e.getMessage());
			}
			// PARALLEL CRYPTO PREWARM FOR THIS WINDOW. The connect walk below is
			// serial and every beacon pays the proposer-PQ (~0.3-0.9s) plus
			// attestation checks; on a cold replay that dominated
			// init-sync (measured: extendHead verifyReferenced≈1.4s per beacon,
			// with check/connect at ~1-3ms — ~40 min per 1000-entry window).
			// SyncBlockService warms the blocks a page just FETCHED, but this
			// pass connects the queue's OLDEST window, which is a different set,
			// and the bounded positive-verdict caches have long since evicted it
			// — so nearly every beacon was re-verified serially here. Warm the
			// exact window first, in parallel, so the walk hits the caches.
			try {
				List<Block> windowBeacons = new ArrayList<>();
				for (ChainBlockQueue cb : cbs) {
					try {
						Block b = networkParameters.getDefaultSerializer().makeBlock(cb.getBlock());
						if (b.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
							windowBeacons.add(b);
						}
					} catch (Exception ignore) {
						// malformed entry: isolated (and archived) by the loop below
					}
				}
				if (!windowBeacons.isEmpty()) {
					int workers = Math.max(1,
							Math.min(8, Runtime.getRuntime().availableProcessors() - 1));
					List<BlockStoreInterface> prewarmStores = new ArrayList<>(workers);
					for (int i = 0; i < workers; i++) {
						try {
							prewarmStores.add(storeService.getStore());
						} catch (Exception e2) {
							break;
						}
					}
					try {
						if (!prewarmStores.isEmpty()) {
							newSolidityChecker().prewarmBeaconCrypto(windowBeacons, prewarmStores);
						}
					} finally {
						for (BlockStoreInterface ws : prewarmStores) {
							try {
								ws.close();
							} catch (Exception ignore) {
							}
						}
					}
				}
			} catch (Exception e) {
				log.debug("window crypto prewarm skipped: {}", e.getMessage());
			}
			// NOTE: do NOT break on MissingDependency — sibling fork blocks can
			// share a chainlength while only some are canonical, so later
			// entries may still connect. Skip-and-keep queued for retry.
			int deferred = 0;
			int evictedStale = 0;
			for (ChainBlockQueue chainBlockQueue : cbs) {
				// A block whose bytes were already stored (synced/archived) is
				// re-verified when it has no reward-chain row yet. Its failure is
				// NOT a fresh-ingest failure and must never abort the whole
				// connect pass — a single bad stored block (e.g. an invalid
				// filler) would otherwise stall the queue for every other block.
				boolean alreadyStored = false;
				try {
					Block block = networkParameters.getDefaultSerializer().makeBlock(chainBlockQueue.getBlock());
					// Idempotence: gossip/sync re-delivers blocks this node
					// already stored. But bytes being present is NOT enough:
					// GHOST/fork choice walk the txreward chain, so a block whose
					// bytes were synced or archived but which never entered the
					// reward chain would be deleted here and could never be
					// (re-)adopted — orphaning it and every descendant from the
					// walk. Only skip when it is ALREADY in the reward chain;
					// otherwise fall through to saveChainConnected so the fork
					// choice is re-evaluated.
					if (store.get(block.getHash()) != null) {
						alreadyStored = true;
						boolean inRewardChain = false;
						try {
							inRewardChain = store.getRewardChainLength(block.getHash()) >= 0;
						} catch (Exception ignore) {
							// treat as not in the reward chain: reconnect it
						}
						if (inRewardChain) {
							guardedDeleteChainQueue(chainBlockQueue, store);
							continue;
						}
					}
					saveChainConnected(block, store);
					guardedDeleteChainQueue(chainBlockQueue, store);
				} catch (net.bigtai.exception.VerificationException.InfeasiblePrototypeException
						| net.bigtai.exception.VerificationException.MissingDependencyException e) {
					// The beacon references DAG blocks this node has not synced
					// yet. Dropping it would fork the chain: keep it queued and
					// let SyncBlockService request the missing parents.
					//
					// EXCEPT when the entry can never extend the confirmed tip:
					// a parallel-branch beacon whose reward-chainlength is more
					// than CHAINLENGTH_CUTOFF below the confirmed tip is not on
					// (and cannot become) the canonical reward chain — this is
					// the same staleness rule tryConnectingOrphans already
					// prunes by. Such rows are NOT transient, but they sit at
					// the LOWEST chainlengths, so — because the work window is
					// "unrewarded ORDER BY chainlength ASC LIMIT syncblocks" —
					// they permanently occupy the head of the queue. Once they
					// fill the window the connect pass examines only dead rows
					// and the chain freezes (observed on the social cold start:
					// a dead parallel beacon at chainlength 2924 whose
					// prevBranchBlockHash exists on NO mesh node, while the
					// deferral count climbed 118→945 of 1000 as the tip passed
					// 3867). Archive the bytes (they are still referenced) and
					// evict the row so the window reaches the live entries.
					if (evictDeferredBelowCutoff(chainBlockQueue, store, maxConfirmedReward)) {
						evictedStale++;
						continue;
					}
					deferred++;
					if (deferred <= 3) {
						log.info("chain-connect deferral sample {}: {}", Sha256Hash.wrap(chainBlockQueue.getHash()),
								e.getMessage());
					}
				} catch (net.bigtai.server.data.TransientCheckException e) {
					// A wrapped lease loss is still loss of ownership: abort
					// the pass before any later row can be archived/deleted.
					ChainLockLostException wrappedLockLoss = chainLockLossOf(e);
					if (wrappedLockLoss != null) {
						log.warn("chain-connect aborted: {} (all queued rows retained)",
								wrappedLockLoss.getMessage());
						throw wrappedLockLoss;
					}
					// Medium/K6: a transient store read is NOT a bad block. Keep
					// the row queued so the next pass retries it; dropping it
					// archived the bytes and lost the winner.
					// H-6 (2026-12-08 review): a row that is already below the
					// chainlength cutoff can never become canonical. Evict it so a
					// permanently deferred row cannot occupy the whole window.
					if (evictDeferredBelowCutoff(chainBlockQueue, store, maxConfirmedReward)) {
						evictedStale++;
						continue;
					}
					deferred++;
					if (deferred <= 3) {
						log.info("chain-connect transient deferral {}: {}",
								Sha256Hash.wrap(chainBlockQueue.getHash()), e.getMessage());
					}
				} catch (ChainLockLostException e) {
					// C3 (latest review): losing the lease is not a verdict on
					// this entry OR on any later one. Abort the whole pass, leave
					// every queue row in place, and let the next owner connect
					// them. The old generic path archived and deleted each row.
					log.warn("chain-connect aborted: {} (all queued rows retained)", e.getMessage());
					throw e;
				} catch (Exception e) {
					// C4 (2026-12-07 review): a dropped connection / deadlock /
					// serialization failure / statement timeout says nothing about
					// the block. Keep it queued and retry; only a genuine
					// verification failure may be archived below.
					ConnectFailureDisposition disposition = connectFailureDisposition(e);
					if (disposition == ConnectFailureDisposition.ABORT_PASS) {
						// A wrapped lease loss (e.g. through a transaction wrapper)
						// is still a loss of ownership, not a verdict on this block
						// or any later row. Stop the pass and keep every entry.
						ChainLockLostException lockLoss = chainLockLossOf(e);
						log.warn("chain-connect aborted: {} (all queued rows retained)",
								lockLoss != null ? lockLoss.getMessage() : e.getMessage());
						throw lockLoss != null ? lockLoss
								: new BlockStoreException("chain-connect aborted", e);
					}
					if (disposition == ConnectFailureDisposition.CONFIGURATION_ERROR) {
						// A missing/no-op connect handler cannot be fixed by
						// retrying the queue row. Abort the pass with one clear
						// error and the readiness signal, not endless DEFER.
						log.error("chain-connect aborted: local configuration error: {}", e.getMessage());
						throw new BlockStoreException(
								"chain-connect local configuration error: " + e.getMessage(), e);
					}
					if (disposition == ConnectFailureDisposition.DEFER) {
						if (evictDeferredBelowCutoff(chainBlockQueue, store, maxConfirmedReward)) {
							evictedStale++;
							continue;
						}
						deferred++;
						if (deferred <= 3) {
							log.info("chain-connect retryable store failure {}: {}",
									Sha256Hash.wrap(chainBlockQueue.getHash()), e.getMessage());
						}
						continue;
					}
					// A single queue entry whose referenced blocks were purged or
					// fall below the cutoff (e.g. a wrapped
					// "checkRewardReferencedBlocks not completed") is re-delivered
					// by the gossip/kafka stream every cycle; rethrowing here made
					// every pass die before confirming the valid beacons and
					// livelocked the chain (observed: prod frozen for minutes on
					// both 0.6.9 and, once the bad entry existed, 0.6.6). The
					// batch was aborted inside saveChainConnected; archive the
					// bytes so they are never lost, drop the row, and continue.
					// 2026-12-23 review item 7: a definitive verification
					// rejection is cached by exact wire bytes + context and the
					// queue row is dropped WITHOUT archiving, so redelivery and
					// restart cannot resurrect it.
					try {
						Block rejectedBlock = networkParameters.getDefaultSerializer()
								.makeBlock(chainBlockQueue.getBlock());
						if (rejectedBlock != null
								&& rejectedBlock.getHash() != null
								&& net.bigtai.server.service.base.ServiceVerifyReward
										.classifyFailure(e)
										.isConsensusInvalid()) {
							markConsensusInvalid(rejectedBlock, store, e.getMessage());
							deleteChainQueue(chainBlockQueue, store);
							log.info("rejected invalid {} {} (context-bound verdict + wire bytes, not archived)",
									rejectedBlock.getBlockType(), rejectedBlock.getHash());
							continue;
						}
					} catch (Exception ignore) {
						// fall through to legacy handling
					}
					if (alreadyStored) {
						// 2026-12-09 review: the bytes are already stored but the
						// block never entered the reward chain. Archiving and
						// dropping the row made a rejection on THIS node permanent:
						// GHOST walks txreward, so the block (and every descendant)
						// could never be re-adopted. Keep it queued for retry; the
						// cutoff eviction still drops it when it can never become
						// canonical.
						if (evictDeferredBelowCutoff(chainBlockQueue, store, maxConfirmedReward)) {
							evictedStale++;
							continue;
						}
						deferred++;
						log.info("stored block still lacks a reward row; keeping it queued: {} ({})",
								chainBlockQueue.toString(), e.getMessage());
						continue;
					}
					archiveQueueBytes(chainBlockQueue, store);
					deleteChainQueue(chainBlockQueue, store);
					log.info("saveChainConnected failed (alreadyStored={})  {}", alreadyStored,
							chainBlockQueue.toString(), e);
				}
			}
			if (deferred > 0 || evictedStale > 0) {
				log.info("chain-connect deferred {} of {} queue entries awaiting referenced blocks"
						+ " (evicted {} stale parallel)", deferred, cbs.size(), evictedStale);
			}
			log.info("saveChainConnected time {} ms.", watch.elapsed(TimeUnit.MILLISECONDS));
		}

	}

	/**
	 * True when a failure is a temporary database condition, not a verdict on
	 * the block: connection loss (08xxx), serialization/deadlock (40001 /
	 * 40P01) or statement timeout (57014). Those entries must stay queued.
	 */
	static boolean isRetryableStoreFailure(Throwable failure) {
		Throwable current = failure;
		for (int depth = 0; current != null && depth < 8; depth++) {
			if (current instanceof java.sql.SQLException sql) {
				String state = sql.getSQLState();
				// FC-3 (review 2026-12-05): 25P02 is the follow-on of an earlier
				// statement failure inside the batch (e.g. a swallowed 55P03 under
				// the R4 lock_timeout); the original cause is not chained, so
				// treat the aborted transaction itself as temporary.
				if (state != null && (state.startsWith("08") || "40001".equals(state)
						|| "40P01".equals(state) || "57014".equals(state)
						|| "55P03".equals(state) || "25P02".equals(state))) {
					return true;
				}
			}
			current = current.getCause();
		}
		return false;
	}

	/** How a failed queue entry must be handled by the connect loop. */
	enum ConnectFailureDisposition {
		/** Keep the row queued and retry on the next pass. */
		DEFER,
		/** Stop the whole pass; every remaining row stays queued. */
		ABORT_PASS,
		/** An explicit consensus-invalid verdict: record rejection and drop the row. */
		ARCHIVE,
		/** A local node configuration error (e.g. missing connect handler): abort and alert. */
		CONFIGURATION_ERROR
	}

	static ConnectFailureDisposition connectFailureDisposition(Throwable failure) {
		// H-7 (2026-12-08 review): inspect the whole cause chain, not only the
		// outer wrapper. A wrapped lock-loss must abort the pass, and a wrapped
		// transient read must keep the row queued. Test lock-loss FIRST so a
		// wrapper carrying both is not archived as a bad block.
		if (chainLockLossOf(failure) != null) {
			return ConnectFailureDisposition.ABORT_PASS;
		}
		Throwable config = failure;
		for (int depth = 0; config != null && depth < 8; depth++) {
			if (config instanceof net.bigtai.server.service.base.ConnectConfigurationException) {
				return ConnectFailureDisposition.CONFIGURATION_ERROR;
			}
			config = config.getCause();
		}
		Throwable current = failure;
		for (int depth = 0; current != null && depth < 8; depth++) {
			if (current instanceof net.bigtai.server.data.TransientCheckException) {
				return ConnectFailureDisposition.DEFER;
			}
			current = current.getCause();
		}
		if (isRetryableStoreFailure(failure)) {
			return ConnectFailureDisposition.DEFER;
		}
		// FC-N13/2026-12-23 review: only an explicit deterministic consensus
		// verdict may archive/delete the row. A fork-choice loss tied to a
		// currently confirmed marker, a missing dependency, a transient failure,
		// or a generic VerificationException wrapper stays queued for retry.
		ServiceVerifyReward.FailureVerdict verdict = ServiceVerifyReward.classifyFailure(failure);
		if (verdict == ServiceVerifyReward.FailureVerdict.CONSENSUS_INVALID) {
			return ConnectFailureDisposition.ARCHIVE;
		}
		// Checked retryable failures (IOException, TimeoutException,
		// InterruptedException, plain BlockStoreException) and all other
		// unsubstantiated failures must stay queued just like runtime ones.
		return ConnectFailureDisposition.DEFER;
	}

	/** The first lease-loss cause in the wrapper chain, or null. */
	static ChainLockLostException chainLockLossOf(Throwable failure) {
		Throwable current = failure;
		for (int depth = 0; current != null && depth < 16; depth++) {
			if (current instanceof ChainLockLostException lockLoss) {
				return lockLoss;
			}
			if (current.getCause() == current) {
				break;
			}
			current = current.getCause();
		}
		return null;
	}

	private void observeConnectedBeacon(Block block) {
		if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
			return;
		}
		net.bigtai.server.service.GhostService ghost = ghostServiceProvider.getIfAvailable();
		if (ghost == null) {
			return;
		}
		try {
			ghost.observeBeacon(block);
		} catch (Exception e) {
			log.debug("observeBeacon after connect failed: {}", e.getMessage());
		}
	}

	private void saveChainConnected(Block block, BlockStoreInterface store)
			throws VerificationException, BlockStoreException {
		// R4 (2026-12-05 review): take the chain-state monitor BEFORE the first
		// transaction write (solidify/check write checkpoint and state rows), not
		// just around connectRewardBlock. The other order — row lock first, then
		// the monitor — is the deadlock the lock-ordering rule forbids.
		synchronized (net.bigtai.server.service.ChainStateLock.get()) {
			saveChainConnectedLocked(block, store);
		}
	}

	private void saveChainConnectedLocked(Block block, BlockStoreInterface store)
			throws VerificationException, BlockStoreException {
		try {
			store.beginDatabaseBatchWrite();
			store.boundChainWriteLockWait();
			long phaseStart = System.currentTimeMillis();

			// Check the block is formally valid
			block.verifyHeader();
			block.verifyTransactions();
			long verifyMs = System.currentTimeMillis() - phaseStart;

			// Solidify referenced blocks
			RewardInfo currRewardInfo = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
			ServiceBaseCheck checker = newSolidityChecker();

			// Solidify only the references the shared selection will actually
			// settle; a declared-but-deferred reference may have an unavailable
			// dependency and must not affect this beacon's solidity.
			RewardInfo solidifyInfo = currRewardInfo;
			if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON
					&& currRewardInfo.getBlocks() != null
					&& !currRewardInfo.getBlocks().isEmpty()
					&& currRewardInfo.getPrevRewardHash() != null) {
				net.bigtai.server.service.base.ServiceBaseCheck referenceBase = checker;
				net.bigtai.server.service.base.ReferenceVerdicts.BranchRecorded recorded =
						net.bigtai.server.service.base.ReferenceVerdicts.recordedOnBranchForValidation(
								store, currRewardInfo.getPrevRewardHash(), referenceBase);
				net.bigtai.server.service.base.SettlementReferences.BeaconSettlement settlement =
						net.bigtai.server.service.base.SettlementReferences.resolveForValidation(
								currRewardInfo.getBlocks(), networkParameters.orderSettlementChain(),
								currRewardInfo.getChainlength(), currRewardInfo.getPrevRewardHash(),
								store, referenceBase, recorded);
				java.util.Set<Sha256Hash> solidifyHashes = new java.util.LinkedHashSet<>(
						settlement.verdict().accepted());
				solidifyHashes.removeIf(recorded::isAccepted);
				solidifyInfo = ServiceBaseConnect.rewardInfoWithBlocks(currRewardInfo, solidifyHashes);
			}

			// Solidify referenced blocks
			try {
				checker.newServiceBaseConnect()
						.solidifyBlocks(solidifyInfo, store);
			} catch (MissingDependencyException e) {
				// Propagate so the queue wrapper keeps this beacon for retry once
				// the missing referenced blocks have synced.
				throw e;
			}
			long solidifyMs = System.currentTimeMillis() - phaseStart - verifyMs;
			SolidityState solidityState = checker.checkChainSolidity(block, true, store);
			long checkMs = System.currentTimeMillis() - phaseStart - verifyMs - solidifyMs;

			if (solidityState.isDirectlyMissing()) {
				// The beacon's reward-chain parent (prevRewardHash) or a referenced
				// DAG block has not been synced yet (multi-node gossip/sync lag).
				// Previously this returned normally, so the queue wrapper deleted
				// the beacon from ChainBlockQueue forever — a node that fell behind
				// the proposer could never rejoin the canonical chain, permanently
				// forking the network. Throw MissingDependencyException instead so
				// the queue wrapper keeps the beacon queued, requests the missing
				// parent from a peer, and retries on the next tick.
				//
				// Log whether the dependency is actually present locally: a
				// deferral on a block the store already holds (present-local)
				// points at the sync walk, not at a genuinely absent block, and
				// was indistinguishable in the old log line (2026-09-28 social
				// cold-start triage).
				Sha256Hash dep = solidityState.getMissingDependency();
				String depInfo = "dependency=absent-local";
				if (dep != null) {
					try {
						Block depBlock = checker.newServiceBaseConnect().getBlock(dep, store);
						depInfo = depBlock == null ? "dependency=absent-local"
								: "dependency=present-local type=" + depBlock.getBlockType();
					} catch (Exception e) {
						depInfo = "dependency=unreadable-local " + e.getMessage();
					}
				}
				log.info("Beacon isDirectlyMissing ({}), deferring for sync: {} [{}]", solidityState,
						block.getHash(), depInfo);
				throw new MissingDependencyException(
						"beacon parent/reference not synced yet: " + block.getHash());
			}

			if (solidityState.isFailState()) {
				// M-2: even the no-op early return must not delete the queue row
				// after the lease was lost. Fence, then abort this pass's batch.
				assertChainLockStillHeldInTransaction(store, CHAIN_LOCK_ID);
				store.abortDatabaseBatchWrite();
				// FC-6 (review 2026-12-05): a STORED block whose rejection came
				// from a local stale reward row must stay queued (the 12-09 P2-6
				// rule). Returning here made the caller delete the row, orphaning
				// the block and every descendant on this node only.
				try {
					if (store.get(block.getHash()) != null) {
						throw new net.bigtai.server.data.TransientCheckException(
								"stored block is not confirmable yet: " + block.getHash());
					}
				} catch (net.bigtai.server.data.TransientCheckException e) {
					throw e;
				} catch (Exception e) {
					throw new net.bigtai.server.data.TransientCheckException(
							"could not read the stored block while rejecting it: " + block.getHash(), e);
				}
				// A definitive rejection is context-bound + exact-wire keyed and
				// never resurrected after restart. Non-beacon invalid blocks must
				// be recorded too: returning without a verdict made the caller
				// archive/delete the row as if it had completed. Preserve the
				// archived bytes a referencing beacon may need to inspect, but
				// never as a valid connected block (the exact-wire verdict rejects
				// re-delivery).
				archiveInvalidBytes(block, store);
				markConsensusInvalid(block, store, "invalid chain solidity");
				log.warn("Block isFailState. remove it from ChainBlockQueue.{}", block);
				return;
			}
			// C-8: a beacon that is not fully successful (e.g. a future-slot
			// deferral, or a proposer-election deferral on this node) must stay
			// QUEUED, never connected: connect() would store it and GHOST would
			// count it in fork choice before the full check passes. An Invalid
			// state was already dropped above.
			if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON && solidityState.notSuccessState()) {
				log.info("Beacon full check not successful ({}), deferring for retry: {}",
						solidityState, block.getHash());
				throw new MissingDependencyException(
						"beacon not solid yet: " + block.getHash() + " " + solidityState);
			}
			// Inherit solidity from predecessors if they are not solid
			// solidityState = serviceBase.getMinPredecessorSolidity(block, false, store);

			// Sanity check
			if (solidityState.getState() == State.MissingPredecessor) {
				assertChainLockStillHeldInTransaction(store, CHAIN_LOCK_ID);
				store.abortDatabaseBatchWrite();
				// A non-solid predecessor is a retryable missing dependency, not
				// a completed connect: returning here let the caller delete the
				// queue row and lose the retry state.
				throw new MissingDependencyException(
						"block predecessor is not solid yet: " + block.getHash());
			}
			if (solidityState.isFailState()) {
				assertChainLockStillHeldInTransaction(store, CHAIN_LOCK_ID);
				store.abortDatabaseBatchWrite();
				archiveInvalidBytes(block, store);
				markConsensusInvalid(block, store, "invalid full solidity");
				log.debug("Block isFailState. remove it from ChainBlockQueue.{}", block);
				return;
			}
			long connectStart = System.currentTimeMillis();
			ServiceVerifyReward.ReorgOutcome adoption;
			// 2026-12-09 review: hold the chain-state monitor across the reorg's
			// data change AND the commit. Releasing it when the attempt returned
			// let a finality write land between the unwind and the commit.
			synchronized (net.bigtai.server.service.ChainStateLock.get()) {
				adoption = connectRewardBlock(block, solidityState, store, checker.newServiceBaseConnect());
				// C3: fence the commit against a lease that was reaped while this
				// pass was connecting. FOR UPDATE holds the row to the commit.
				assertChainLockStillHeldInTransaction(store, CHAIN_LOCK_ID);
				store.commitDatabaseBatchWrite();
			}
			// R1: reads inside the open batch may have repopulated the reward /
			// evaluation caches from uncommitted rows. Refresh them only after
			// the commit is durable.
			evictChainCachesAfterWrite(adoption != null);
			long connectRewardMs = System.currentTimeMillis() - connectStart;
			if (adoption != null) {
				// Mempool re-admission of the abandoned branch's transactions is
				// deferred until the adoption is durable.
				adoption.settle();
			}
			// C-2: fork-choice observation happens only after a beacon is
			// committed into the stored reward DAG. Fed at ingest instead, a
			// beacon that was merely queued or later rejected changed GHOST
			// weights on the nodes that happened to see it first.
			observeConnectedBeacon(block);
			long commitMs = System.currentTimeMillis() - connectStart - connectRewardMs;
			long totalMs = System.currentTimeMillis() - phaseStart;
			if (totalMs > 1000) {
				log.info("saveChainConnected phases: verify={}ms solidify={}ms check={}ms connect={}ms"
						+ " (connectReward={}ms commit={}ms) total={}ms",
						verifyMs, solidifyMs, checkMs, totalMs - verifyMs - solidifyMs - checkMs,
						connectRewardMs, commitMs, totalMs);
			}
		} catch (ReorgAbortedException e) {
			// Roll back the unwind FIRST, then quarantine the identified invalid
			// block. A retryable winner stays a MissingDependencyException so the
			// queue keeps it; an invalid one becomes non-retryable and is dropped.
			store.abortDatabaseBatchWrite();
			cacheBlockService.evictBlock(block, store);
			evictChainCachesAfterWrite(true);
			if (e.rejected() != null) {
				markConsensusInvalid(e.rejected(), store, e.rejectionReason());
			}
			throw reorgFailureForConnect(e, ghostServiceProvider.getIfAvailable());
		} catch (Error e) {
			// R1 (2026-12-17 review): an OutOfMemory/StackOverflow during the
			// unwind must roll the batch back. Without this the Error skipped the
			// catch below, the finally committed a half-switched reorg, and the
			// node was left with old blocks unconfirmed and the new branch absent.
			store.abortDatabaseBatchWrite();
			cacheBlockService.evictBlock(block, store);
			evictChainCachesAfterWrite(true);
			throw e;
		} catch (Exception e) {
			store.abortDatabaseBatchWrite();
			cacheBlockService.evictBlock(block, store);
			evictChainCachesAfterWrite(true);
			throw e;
		} finally {

			store.defaultDatabaseBatchWrite();
		}
	}

	/**
	 * FC-N2: order the above-tip work window so a row whose parent block is
	 * already stored comes first. Same-chainlength junk (self-signed beacons
	 * excluded only by missing state) then cannot starve the connectable honest
	 * row. The remaining keys are deterministic so every node scans the same
	 * order.
	 */
	private void prioritizeConnectable(List<ChainBlockQueue> rows, BlockStoreInterface store) {
		if (rows == null || rows.size() < 2) {
			return;
		}
		java.util.Map<ChainBlockQueue, Boolean> parentKnown = new java.util.HashMap<>();
		for (ChainBlockQueue row : rows) {
			boolean known = false;
			try {
				Block b = networkParameters.getDefaultSerializer().makeBlock(row.getBlock());
				Sha256Hash parent = rewardParentOf(b);
				known = parent != null && store.get(parent) != null;
			} catch (Exception ignore) {
				// malformed / unreadable row: sorts last, isolated by the loop
			}
			parentKnown.put(row, known);
		}
		rows.sort((a, b) -> {
			boolean ka = Boolean.TRUE.equals(parentKnown.get(a));
			boolean kb = Boolean.TRUE.equals(parentKnown.get(b));
			if (ka != kb) {
				return ka ? -1 : 1;
			}
			int c = Long.compare(a.getChainlength(), b.getChainlength());
			if (c != 0) {
				return c;
			}
			c = Long.compare(a.getInserttime(), b.getInserttime());
			if (c != 0) {
				return c;
			}
			return java.util.Arrays.compareUnsigned(a.getHash(), b.getHash());
		});
	}

	/** The parent a queued block must connect to: a beacon's reward parent, else prevBlock. */
	private Sha256Hash rewardParentOf(Block block) {
		if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON
				&& block.getTransactions() != null && !block.getTransactions().isEmpty()) {
			try {
				RewardInfo ri = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
				if (ri != null && ri.getPrevRewardHash() != null) {
					return ri.getPrevRewardHash();
				}
			} catch (Exception ignore) {
				// fall through to the DAG parent
			}
		}
		return block.getPrevBlockHash();
	}

	private void deleteChainQueue(ChainBlockQueue chainBlockQueue, BlockStoreInterface store)
			throws BlockStoreException {
		try {
			connectDeferrals.remove(Sha256Hash.wrap(chainBlockQueue.getHash()));
		} catch (Exception ignore) {
			// non-32-byte hash: nothing was tracked
		}
		List<ChainBlockQueue> l = new ArrayList<>();
		l.add(chainBlockQueue);
		store.deleteChainBlockQueue(l);
	}

	/**
	 * Drops a queue row, but only after making sure the bytes survive in the
	 * blocks table. The queue is frequently the ONLY copy of a beacon on this
	 * node (peers hold their own copies independently); deleting a row whose
	 * block was never stored turned every later reference into a permanent
	 * MissingReferenced with no recovery source.
	 */
	private void guardedDeleteChainQueue(ChainBlockQueue chainBlockQueue, BlockStoreInterface store)
			throws BlockStoreException {
		try {
			Sha256Hash h = Sha256Hash.wrap(chainBlockQueue.getHash());
			if (isRejected(chainBlockQueue.getBlock(), store)) {
				deleteChainQueue(chainBlockQueue, store);
				return;
			}
			if (!store.existBlock(h)) {
				store.put(networkParameters.getDefaultSerializer().makeBlock(chainBlockQueue.getBlock()));
				log.info("archived queue-only block {} before delete", h);
			}
		} catch (Exception e) {
			// FC-N9 (2026-12-15 review): the queue row is the only copy of these
			// bytes. If archiving failed, keep the row so the next pass retries;
			// deleting it here lost the block permanently.
			log.warn("archive before queue delete failed; keeping queue row: {}", e.getMessage());
			return;
		}
		deleteChainQueue(chainBlockQueue, store);
	}

	/**
	 * H-6: evict a row that can no longer become canonical. A deferred row whose
	 * reward chainlength is more than {@link NetworkParameters#CHAINLENGTH_CUTOFF}
	 * below the confirmed tip may stay deferred forever; because the work window
	 * is ordered ascending, a few such rows freeze the whole connect pass.
	 * The bytes are archived before the row is dropped, exactly as for a stale
	 * missing-dependency row.
	 */
	private boolean evictDeferredBelowCutoff(ChainBlockQueue chainBlockQueue,
			BlockStoreInterface store, TXReward maxConfirmedReward) {
		if (chainBlockQueue == null || maxConfirmedReward == null) {
			return false;
		}
		Block stale;
		try {
			stale = networkParameters.getDefaultSerializer()
					.makeBlock(chainBlockQueue.getBlock());
		} catch (Exception e) {
			// Cannot identify the row: keep it queued.
			log.debug("stale deferred queue check failed: {}", e.getMessage());
			return false;
		}
		try {
			long tipChainlength = maxConfirmedReward.getChainLength();
			long staleChainlength = stale.getLastMiningRewardBlock();
			if (staleChainlength >= 0
					&& staleChainlength < tipChainlength - NetworkParameters.CHAINLENGTH_CUTOFF) {
				archiveQueueBytes(chainBlockQueue, store);
				deleteChainQueue(chainBlockQueue, store);
				log.info("chain-connect evicted stale deferred beacon {} (cl={} < tip {} - {})",
						stale.getHash(), staleChainlength, tipChainlength,
						NetworkParameters.CHAINLENGTH_CUTOFF);
				return true;
			}
			// FC-N2: a beacon whose parent never arrives (junk tip+1 evidence)
			// is deferred on every pass and would otherwise occupy the window
			// forever. Archive its bytes and drop the row after repeated
			// deferrals. Connected rows and rows with a known parent are never
			// counted.
			Sha256Hash parent = rewardParentOf(stale);
			boolean parentKnown = parent == null || store.get(parent) != null;
			Sha256Hash h = Sha256Hash.wrap(chainBlockQueue.getHash());
			if (parentKnown) {
				connectDeferrals.remove(h);
				return false;
			}
			int deferrals = connectDeferrals.merge(h, 1, Integer::sum);
			if (deferrals >= CONNECT_DEFERRAL_EVICT) {
				archiveQueueBytes(chainBlockQueue, store);
				deleteChainQueue(chainBlockQueue, store);
				// FC-N10 (2026-12-15 review): keep the bytes reachable as an
				// ORPHAN row instead of dropping the block entirely. It no longer
				// occupies the main work window, but connectingOrphans retries it
				// when the missing parent finally arrives.
				try {
					if (!isRejected(chainBlockQueue.getBlock(), store)) {
						store.insertChainBlockQueue(new ChainBlockQueue(chainBlockQueue.getHash(),
								chainBlockQueue.getBlock(), chainBlockQueue.getChainlength(), true,
								chainBlockQueue.getInserttime()));
					}
				} catch (Exception e) {
					// The bytes are already archived; losing the retry marker is
					// not data loss.
					log.debug("could not requeue deferred beacon {} as orphan: {}", h, e.getMessage());
				}
				connectDeferrals.remove(h);
				log.info("chain-connect evicted deferred beacon {} after {} passes "
								+ "(parent {} never arrived; kept as orphan)",
						h, deferrals, parent);
				return true;
			}
		} catch (Exception e) {
			// Cannot identify the row as stale: keep it queued.
			log.debug("stale deferred queue check failed: {}", e.getMessage());
		}
		return false;
	}

	/** Preserves a queue entry's bytes without deleting the row. */
	private void archiveQueueBytes(ChainBlockQueue chainBlockQueue, BlockStoreInterface store) {
		try {
			Sha256Hash h = Sha256Hash.wrap(chainBlockQueue.getHash());
			if (isRejected(chainBlockQueue.getBlock(), store)) {
				return;
			}
			if (!store.existBlock(h)) {
				store.put(networkParameters.getDefaultSerializer().makeBlock(chainBlockQueue.getBlock()));
				log.info("archived queue-only block {} after failed connect", h);
			}
		} catch (Exception e) {
			log.debug("archive of failed-connect block failed: {}", e.getMessage());
		}
	}

	/** A pruned block is finalized history; re-connecting it could re-insert pruned outputs. */
	private boolean alreadyPruned(Block block, BlockStoreInterface store) throws BlockStoreException {
		return serverConfiguration.isPrunedServermode() && store.isBlockPruned(block.getHash());
	}

	/** Overridable so a regression test can force the solidity check to throw. */
	protected ServiceBaseCheck newSolidityChecker() {
		return new ServiceBaseCheck(serverConfiguration, networkParameters, cacheBlockService, jsonmapper,
				handlerRegistry);
	}

	/** Overridable connect entry point sharing the layer's scoped handler registry. */
	protected ServiceBaseConnect newConnector() {
		return new ServiceBaseConnect(serverConfiguration, networkParameters, cacheBlockService, jsonmapper,
				handlerRegistry);
	}

	public boolean addNonChain(Block block, boolean allowUnsolid, BlockStoreInterface blockStore)
			throws BlockStoreException {
		return addNonChain(block, allowUnsolid, blockStore, false);
	}

	public boolean addNonChain(Block block, boolean allowUnsolid, BlockStoreInterface blockStore,
			boolean allowMissingPredecessor) throws BlockStoreException {
		return addNonChain(block, allowUnsolid, blockStore, allowMissingPredecessor, false);
	}

	public boolean addNonChain(Block block, boolean allowUnsolid, BlockStoreInterface blockStore,
			boolean allowMissingPredecessor, boolean batch) throws BlockStoreException {
		return addNonChain(block, allowUnsolid, blockStore, allowMissingPredecessor, batch, true);
	}

	/**
	 * @param manageTransaction when false the caller already owns the database
	 *            transaction and must commit it. Used by the order publication
	 *            path, which has to commit the block together with its
	 *            action-admission claim; committing here would release the
	 *            claim-row lock and announce/persist the block before the claim
	 *            is durable.
	 */
	public boolean addNonChain(Block block, boolean allowUnsolid, BlockStoreInterface blockStore,
			boolean allowMissingPredecessor, boolean batch, boolean manageTransaction) throws BlockStoreException {
	 	log.debug("addNonChain hash={}", block.getHashAsString());
		// Layer scoping: only accept block types allowed on this chain. Every
		// ingestion path (gossip, sync, batch, local save) reaches this method,
		// so the allow-set gate is enforced on all of them.
		checkAllowedBlockType(block);
		if (isRejected(block, blockStore)) {
			// A durable exact-wire consensus-invalid verdict must survive
			// redelivery and restart through every ingest path, including the
			// sync path that bypasses BlockService's admission check.
			return false;
		}
		if (alreadyPruned(block, blockStore)) {
			return false;
		}
		if (!batch) {
			block.verifyHeader();
			block.verifyTransactions();
		}

		// CROSSTANGLE blocks carry cross-chain value/messages (anchors, peg-in/out):
		// they MUST pass real consensus validation (L0AnchorHandler), so a failure —
		// whether reported as a fail state or thrown as an exception — is rejected
		// regardless of allowUnsolid. The gossip/Kafka/batch receive paths use
		// allowUnsolid=true; without this guard an invalid block would be swallowed
		// and saved solid with zero validation.
		boolean crosstangle = BlockType.BLOCKTYPE_CROSSTANGLE == block.getBlockType();
		// C1 (2026-12-09 review): a thrown check is NOT a verdict. Swallowing it
		// left the default Success in place, so the block was stored as fully
		// valid and confirmation skipped re-checking it — one node deferred, the
		// other accepted, and balances split. Propagate the failure on every
		// path (gossip, sync, Kafka, batch); the caller retries/defers instead
		// of storing an unvalidated block as valid. Genuine missing-state
		// results are returned as SolidityState, not thrown, so this does not
		// break first-sync ordering.
		ServiceBaseCheck checker = newSolidityChecker();
		SolidityState solidityState = checker
				.checkSolidity(block, !allowUnsolid, blockStore, allowMissingPredecessor, batch);
		if (crosstangle && solidityState.isFailState()) {
			throw new VerificationException("CROSSTANGLE block failed consensus validation: "
					+ solidityState.getState() + " " + block.getHashAsString());
		}
		// C-8: a beacon that failed the FULL check must never be stored, even on
		// an allowUnsolid (sync/gossip/batch) path. MissingPredecessor and
		// MissingCalculation still defer so sync can deliver ancestors first,
		// but an Invalid beacon (unelected proposer, bad slot sequence, invalid
		// embedded attestations) is final and must not become a fork-choice
		// candidate.
		if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON && solidityState.isFailState()) {
			throw new VerificationException("BEACON block failed consensus validation: "
					+ solidityState.getState() + " " + block.getHashAsString());
		}
		// 2026-12-22 review: the producer batch shortcut must never persist a
		// fail-state block. The batch validator enforces the size/sigop/coinbase
		// ceilings explicitly, so a FailState here means every non-producer peer
		// rejects the block. Reject it before connect/store.put/broadcast instead
		// of logging it and storing an Invalid block that this node then
		// announces to the mesh.
		if (batch && solidityState.isFailState()) {
			throw new VerificationException("batch block failed consensus validation: "
					+ solidityState.getState() + " " + block.getHashAsString());
		}
		if (solidityState.isFailState()) {
			// log.debug("{} block {}", solidityState, block);
		}
		// If explicitly wanted (e.g. new block from local clients), this
		// block must strictly be solid now.
		if (!allowUnsolid) {
			switch (solidityState.getState()) {
			case MissingPredecessor:
				if (!allowMissingPredecessor)
					throw new UnsolidException(solidityState.toString() + block.toString()	);
			case MissingCalculation:
			case Success:
				break;
			case Invalid:
				throw new GenericInvalidityException();
			}
		}

		// Accept the block
		try {
			if (manageTransaction) {
				blockStore.beginDatabaseBatchWrite();
			}
			connect(block, solidityState, blockStore, checker.newServiceBaseConnect());
			if (manageTransaction) {
				blockStore.commitDatabaseBatchWrite();
			}
		} catch (Exception e) {
			if (manageTransaction) {
				blockStore.abortDatabaseBatchWrite();
			}
			cacheBlockService.evictBlock(block, blockStore);
			throw e;
		} finally {
			if (manageTransaction) {
				blockStore.defaultDatabaseBatchWrite();
			}
		}
		// Only a block whose FULL content check passed may skip re-verification
		// at beacon connect. In particular, do NOT mark MissingCalculation:
		// checkSolidity returns it from the predecessor gate BEFORE
		// checkFullBlockSolidity (and therefore before any full type-specific
		// handler such as the stablecoin policy) runs. Marking it would let the
		// confirmation sweep solidify a block whose transactions were never
		// fully validated. An Invalid block must also stay unmarked so rejected
		// outputs are never connected.
		if (SolidityState.State.Success.equals(solidityState.getState())) {
			cacheBlockService.markTxValidated(block);
		}

		return true;
	}

	private ServiceVerifyReward.ReorgOutcome connectRewardBlock(final Block block, SolidityState solidityState,
			BlockStoreInterface store, ServiceBaseConnect connector)
			throws BlockStoreException, VerificationException {

		if (solidityState.isFailState()) {
			connect(block, solidityState, store, connector);
			return null;
		}
		net.bigtai.core.TXReward confirmedTip = store.getMaxConfirmedReward();
		if (confirmedTip == null || confirmedTip.getBlockHash() == null) {
			throw new net.bigtai.server.data.TransientCheckException(
					"confirmed reward parent is not available yet");
		}
		Block head = store.get(confirmedTip.getBlockHash());
		if (head == null) {
			throw new net.bigtai.server.data.TransientCheckException(
					"confirmed reward parent is not present locally");
		}
		if (!net.bigtai.server.service.CanonicalConfirmation.isConfirmed(head.getHash(), store)) {
			// R1: a cached tip could name a reward row the database rolled back.
			// Never build on an unconfirmed parent — that is a permanent fork.
			throw new net.bigtai.server.data.TransientCheckException(
					"confirmed reward parent " + head.getHash() + " is not confirmed");
		}
		ServiceVerifyReward serviceVerifyReward = new ServiceVerifyReward(serverConfiguration, networkParameters,
				cacheBlockService, jsonmapper, mempoolService, connector.handlerRegistry());
		serviceVerifyReward.setSolidifyStoreSupplier(() -> {
			try { return storeService.getStore(); } catch (Exception e) { return null; }
		});
		serviceVerifyReward.setCasperServiceProvider(casperServiceProvider);
		serviceVerifyReward.setSlotServiceProvider(slotServiceProvider);
		serviceVerifyReward.setStakeServiceProvider(stakeServiceProvider);
		long cbStart = System.currentTimeMillis();
		RewardInfo rewardInfo = serviceVerifyReward.getRewardInfo(block);
		if (rewardInfo.getPrevRewardHash().equals(head.getHash())) {
			connect(block, solidityState, store, connector);
			long connectMs = System.currentTimeMillis() - cbStart;
			serviceVerifyReward.verifyRewardChainConfirmReferenced(block, store);
			long verifyRefMs = System.currentTimeMillis() - cbStart - connectMs;
			if (connectMs + verifyRefMs > 1000) {
				log.info("extendHead breakdown: connect={}ms verifyReferenced={}ms {}", connectMs, verifyRefMs,
						block.getHash());
			}
			logConnectPhase("extendHead", block, cbStart);
			// A slot/height supersession may have unconfirmed an old marker and
			// deferred its transactions. If so, the caller settles after commit;
			// an ordinary extension with no supersession returns null.
			Runnable afterCommit = serviceVerifyReward.deferredMempoolAction(store);
			return afterCommit == null ? null
					: new ServiceVerifyReward.ReorgOutcome(null, ServiceVerifyReward.ReorgStatus.ADOPTED,
							afterCommit);
		} else {
			// This block connects to somewhere other than the top of the best
			// known chain. We treat these differently.
			// PoS fork choice: the canonical chain is the LMD-GHOST head
			// (attestation-weighted) from the highest justified checkpoint, NOT
			// the longest chain. A competing fork wins only when its tip is the
			// GHOST winner — raw chain length is meaningless in PoS.
			// Connect the block FIRST so the GHOST walk can see it as a child
			// (store.put happens in connect; executeGhost reads the blocks
			// table via getBlocksByPrevHash).
			connect(block, solidityState, store, connector);
			// MONOTONICITY: a reorg must not move the confirmed chain onto an
			// older branch. When the justified/finalized checkpoints are missing
			// or stale, the GHOST walk can wander into a very old branch and
			// "win", which reverted ~8,000 confirmed blocks on the live L0 mesh
			// (confirmed cl 17361 -> ~9415). The veto is applied AFTER fork
			// choice below, not here: a shorter branch that WINS attestation-
			// weighted fork choice and descends from a KNOWN justified
			// checkpoint IS the canonical chain (e.g. the 2/3-stake branch after
			// a node forked ahead on its own), and refusing it permanently is
			// what let a forked node outrun the mesh. See the shorterBranch veto
			// after the finalized/justified descent guards.
			long incomingCl = block.getLastMiningRewardBlock();
			net.bigtai.core.TXReward confirmedTipForComparisons = store.getMaxConfirmedReward();
			long tipCl = confirmedTipForComparisons != null
					? confirmedTipForComparisons.getChainLength() : -1L;
			boolean shorterBranch = incomingCl >= 0 && tipCl >= 0 && incomingCl < tipCl;

			// LOSING-SIBLING SHORT-CIRCUIT. The one-confirmed-beacon-per-
			// chainlength gate (ServiceVerifyReward.sameChainlengthGateEntry)
			// REFUSES a beacon whose hash is lower than an already-CONFIRMED
			// sibling at the same reward height: such a beacon can never become a
			// confirmed head, so the full connect+GHOST fork choice below is pure
			// waste. In the sibling-storm heights this is ~75% of replay time
			// (measured ~2.35s per beacon, only ~1 winner per height). The bytes
			// are already stored by connect() above, so just stop here. The
			// supersede case (this hash HIGHER than the marker) is NOT
			// short-circuited and still runs fork choice.
			if (incomingCl > 0) {
				try {
					// C-2: the gate height is parent + 1, not a max of the
					// embedded claim and a possibly-collapsed stored row.
					long parentCl = store.getRewardChainLength(rewardInfo.getPrevRewardHash());
					long gateCl = parentCl >= 0 ? parentCl + 1 : incomingCl;
					if (serviceVerifyReward.chainlengthGateRefuses(block, gateCl, store)) {
						logConnectPhase("refusedSibling", block, cbStart);
						return null;
					}
				} catch (Exception e) {
					log.debug("chainlength-gate short-circuit skipped: {}", e.getMessage());
				}
			}

			long ghostStart = System.currentTimeMillis();
			if (serviceVerifyReward.branchAwaitsMissingInput(block, store)) {
				logConnectPhase("awaitingMissingInput", block, cbStart);
				return null;
			}
			if (initSyncSkipsNonLonger(incomingCl, tipCl)) {
				logConnectPhase("initSyncSibling", block, cbStart);
				return null;
			}
			boolean haveNewBestChain = ghostWinsForkChoice(block, store);
			logConnectPhase("connect+ghost", block, cbStart);
			// BOOTSTRAP-FORK RECONCILIATION. ghostWinsForkChoice compares
			// against fork-choice weights derived ONLY from this node's own
			// confirmed chain — so after an early first-wins split every side
			// believes its own branch wins and the mesh never reconciles,
			// even though the competing branch (with its 2/3-stake embedded
			// attestation proof) is already stored locally. Weigh BOTH
			// branches by their own embedded votes; adopt the strictly
			// heavier one. The finalized-anchor and justified-descent guards
			// below still vet the decision.
			boolean reconciled = false;
			if (!haveNewBestChain && casperServiceProvider.getIfAvailable() != null
					&& ghostServiceProvider.getIfAvailable() != null && head != null
					&& !head.getHash().equals(block.getHash())) {
				try {
					net.bigtai.server.service.GhostService ghost = ghostServiceProvider.getIfAvailable();
					long totalValidators = forkChoiceDenominator(store, head.getHash(), block.getHash());
					if (totalValidators > 0
							&& ghost.shouldAdoptBranch(store, head.getHash(), block.getHash(), totalValidators)) {
						haveNewBestChain = true;
						reconciled = true;
					}
				} catch (net.bigtai.server.data.TransientCheckException e) {
					// H-5 (2026-12-08 review): an unreadable denominator is not
					// "the candidate loses". Propagate so the queue row is kept
					// and the same fork choice is retried.
					throw e;
				} catch (Exception e) {
					log.debug("branch-weight reconciliation failed: {}", e.getMessage());
				}
			}
			// R3 (2026-12-04 review): a branch switch decided by THIS node's own
			// GHOST view must be confirmed in BOTH directions. When the new block
			// simply extends the current head there is nothing to compare; for a
			// competing branch, require the symmetric decision so two nodes
			// cannot each adopt the other's tip and flip back and forth.
			if (haveNewBestChain && ghostServiceProvider.getIfAvailable() != null && head != null
					&& !head.getHash().equals(block.getHash())) {
				try {
					net.bigtai.core.RewardInfo newRi = serviceVerifyReward.getRewardInfo(block);
					boolean extendsHead = newRi != null && head.getHash().equals(newRi.getPrevRewardHash());
					if (!extendsHead) {
						net.bigtai.server.service.GhostService ghost = ghostServiceProvider.getIfAvailable();
						long totalValidators = forkChoiceDenominator(store, head.getHash(), block.getHash());
						if (totalValidators <= 0) {
							haveNewBestChain = false;
						} else {
							net.bigtai.server.service.GhostService.AdoptDecision forward =
									ghost.decideAdoptBranch(store, head.getHash(),
											block.getHash(), totalValidators);
							net.bigtai.server.service.GhostService.AdoptDecision reverse =
									ghost.decideAdoptBranch(store, block.getHash(),
											head.getHash(), totalValidators);
							if (forward == net.bigtai.server.service.GhostService.AdoptDecision.UNKNOWN
									|| reverse == net.bigtai.server.service.GhostService.AdoptDecision.UNKNOWN) {
								// FC-N1: an incomplete/read-failed walk is not a
								// one-sided win. Keep the block queued.
								haveNewBestChain = false;
							} else {
								haveNewBestChain = symmetricPreference(
										forward == net.bigtai.server.service.GhostService.AdoptDecision.ADOPT,
										reverse == net.bigtai.server.service.GhostService.AdoptDecision.ADOPT,
										block.getHash(), head.getHash());
							}
						}
					}
				} catch (net.bigtai.server.data.TransientCheckException e) {
					// H-5: keep the winning block queued instead of deleting its
					// row after a one-sided, unreadable symmetry check.
					throw e;
				} catch (Exception e) {
					// A failed symmetry check must not adopt on a one-sided view.
					haveNewBestChain = false;
					log.debug("branch symmetry check failed: {}", e.getMessage());
				}
			}
			// TODO check this
			// block.getRewardInfo().moreWorkThan(head.getRewardInfo());
			// FINALITY: a reorg may only replace the head if the winning chain
			// descends from the last FINALIZED checkpoint. Any chain that does
			// not is a competing fork and is saved unconfirmed — finalized
			// history can never be reverted ("Once finalized, never reverted").
			net.bigtai.server.service.CasperService casper = casperServiceProvider.getIfAvailable();
			// The justified anchor must be on THIS node's CONFIRMED chain: a
			// boundary sibling that lost the race keeps its block bytes (so a
			// bare store.get() presence check passes) yet sits on no chain —
			// which would both admit a shorter reorg against a dead anchor and
			// veto every forward one that does not descend from it.
			net.bigtai.server.service.CasperService.Checkpoint justified = casper != null
					? casper.getJustifiedCheckpoint(store) : null;
			boolean justifiedKnown = justified != null && store.get(justified.getBlockHash()) != null;
			if (haveNewBestChain && casper != null) {
				net.bigtai.server.service.CasperService.Checkpoint finalized = casper.getLastFinalizedCheckpoint(store);
				// Only enforce the anchor when the finalized block is actually in
				// this store: on a fresh/reset node the checkpoint belongs to a
				// prior chain and there is nothing to anchor yet. On the live
				// chain it is always present, so a reorg that would cross it is
				// refused.
				boolean anchorKnown = finalized != null
						&& store.get(finalized.getBlockHash()) != null;
				if (finalized != null && !anchorKnown) {
					// FC-N12 (2026-12-13 review): the pinned finalized checkpoint
					// belongs to this chain but its block is not stored yet. Treating
					// it as "no anchor" let this node adopt a conflicting branch it
					// could never leave. Defer until the checkpoint is available.
					throw new net.bigtai.server.data.TransientCheckException(
							"pinned finalized checkpoint is not stored yet: "
									+ finalized.getBlockHash());
				}
				// Walk from the new block's prevRewardHash: the tip itself is not
				// yet connected (store.put happens in connect below), so starting
				// at block.getHash() would resolve nothing and refuse every reorg.
				if (anchorKnown && !casper.descendsFrom(
						serviceVerifyReward.getRewardInfo(block).getPrevRewardHash(),
						finalized.getBlockHash(), store)) {
					log.info("Reorg refused: new chain does not descend from finalized checkpoint epoch {} ({})",
							finalized.getEpoch(), finalized.getBlockHash());
					haveNewBestChain = false;
				}
				// ATTESTATION-WEIGHTED fork choice: the canonical reward chain
				// must extend the highest JUSTIFIED checkpoint (justification is
				// stake-weighted via Casper). A longer fork that does NOT descend
				// from the highest justified checkpoint cannot win — this is what
				// gives attestations influence over which reward chain is best.
				//
				// ...unless the decision already came from shouldAdoptBranch
				// (reconciled=true) or the incoming chain is materially longer.
				// Justification is pre-finality and revertible, and after a split
				// the local justified checkpoint can live on the LOSING branch,
				// where this veto pins the node forever (2026-09-26 L0: split cl
				// 63957, finalized cl 63952 shared, eu1 justified cl 64688 on its
				// own branch → "Reorg refused … epoch 8086" every ~24 s while
				// eu2/eu3 ran 400+ blocks ahead). shouldAdoptBranch already
				// enforces the stake supermajority, the material-shortfall guard
				// and a complete ancestry walk; the FINALIZED veto above is
				// untouched and still protects finality.
				boolean materialLead = incomingCl >= 0 && tipCl >= 0
						&& (incomingCl - tipCl) >= net.bigtai.server.service.GhostService
								.forkOrderLengthLead(networkParameters);
				if (haveNewBestChain && justified != null && !reconciled && !materialLead
						&& store.get(justified.getBlockHash()) != null
						&& !casper.descendsFrom(
								serviceVerifyReward.getRewardInfo(block).getPrevRewardHash(),
								justified.getBlockHash(), store)) {
					log.info("Reorg refused: new chain does not descend from justified checkpoint epoch {} ({})",
							justified.getEpoch(), justified.getBlockHash());
					haveNewBestChain = false;
				}
			}
			// A shorter branch may displace the confirmed tip ONLY when it ALSO
			// wins the attestation-weighted fork choice on its own embedded
			// votes. haveNewBestChain on its own is not proof: GHOST falls back
			// to a hash tie-break when both branches weigh the same, and that
			// 50/50 coin flipped a 3-block sibling over a 6-block confirmed
			// chain (SyncForkTest.shorterCompetingBranchNeverReorgsConfirmedChain,
			// intermittent) — while a lagging branch that merely embedded fresher
			// gossip attestations rolled 2026-09-26 L0 eu1 back 440 blocks
			// (cl 65139 → 64699). shouldAdoptBranch is the strict test: stake
			// supermajority, refusal of a material length shortfall, and a
			// complete ancestry walk. The finalized/justified anchors above still
			// veto whatever survives it.
			if (shorterBranch && (!haveNewBestChain || !justifiedKnown
					|| !shorterBranchWinsVotes(store, head.getHash(), block.getHash()))) {
				// No attestation-weighted win, or no known justified checkpoint
				// to anchor it: refuse the backward reorg as before (stale-GHOST
				// protection). The block stays stored as a parallel branch.
				log.info("fork branch: incoming cl={} < confirmed tip cl={} — saved unconfirmed, backward reorg refused",
						incomingCl, tipCl);
				logConnectPhase("connect+belowTip", block, cbStart);
				return null;
			}
			if (shorterBranch) {
				// Won fork choice AND anchored on a known justified checkpoint:
				// the shorter branch is the justified canonical chain — adopt it.
				log.info("fork branch: adopting shorter justified canonical branch (incoming cl={} < tip cl={})",
						incomingCl, tipCl);
			}
			ServiceVerifyReward.ReorgOutcome adoptionOutcome = null;
			if (haveNewBestChain) {
				log.info("Block is causing a re-organize");
				// Open a few extra pooled connections so the reorg's beacon
				// crypto checks (proposer + attestation PQ sigs, serial) run in parallel; closed again right after.
				java.util.List<BlockStoreInterface> prewarmStores = new java.util.ArrayList<>();
				try {
					int n = Math.min(4, Math.max(1, Runtime.getRuntime().availableProcessors() - 1));
					for (int i = 0; i < n; i++) {
						prewarmStores.add(storeService.getStore());
					}
				} catch (Exception e) {
					log.debug("prewarm store open failed: {}", e.getMessage());
					prewarmStores.clear();
				}
				try {
					// Route the incoming ORDER beacon through the same
					// outcome-aware adoption used by scheduled reconciliation.
					// saveChainConnected owns the surrounding batch; a reconnect
					// failure must propagate out of here so its catch aborts the
					// old branch's unwind instead of committing it.
					adoptionOutcome = adoptBranchInOwnedBatch(store,
							networkParameters, serviceVerifyReward, block, prewarmStores);
					Sha256Hash rejectedBlock = adoptionOutcome == null ? null : adoptionOutcome.rejected();
					if (rejectedBlock != null) {
						// The chosen winner failed reward verification with a
						// deterministic consensus-invalid verdict. Persist the
						// context-bound proof so fork choice ignores it across
						// restarts and on every node that validates it.
						markConsensusInvalid(rejectedBlock, store,
								adoptionOutcome.rejectionReason());
						net.bigtai.server.service.GhostService ghost = ghostServiceProvider.getIfAvailable();
						if (ghost != null) {
							ghost.rejectBlock(rejectedBlock);
							log.warn("fork choice: recorded invalid block {} (reward reconnect failed); "
									+ "falling back to a valid sibling", rejectedBlock);
						}
					}
				} finally {
					for (BlockStoreInterface s : prewarmStores) {
						try {
							s.close();
						} catch (Exception ignore) {
						}
					}
				}
				boolean adoptedAfterUnwind = adoptionOutcome != null && adoptionOutcome.adopted();
				// H1/Medium: only a REAL adoption may drop the abandoned
				// branch's checkpoints — on L0 as well as ORDER. A deferred or
				// rejected attempt left the old branch in place; invalidating
				// in-memory checkpoints there wrote them back over the restored
				// rows on the next pass.
				boolean cleanupAbandoned = adoptedAfterUnwind && reconciled;
				if (cleanupAbandoned) {
					// The abandoned minority branch may carry cached/persisted
					// checkpoints above the justified anchor. Drop only those —
					// NOT everything down to genesis: a sweep from epoch 1 wiped
					// the justified checkpoint itself and collapsed fork choice
					// back to genesis (the justifiedEpoch 7993<->0 flip). The
					// adopted chain is guaranteed to descend from the justified
					// checkpoint (the finalized/justified guards above), so the
					// justified anchor is valid on the adopted branch and must be
					// kept; invalidateCheckpointsFrom additionally never drops a
					// finalized checkpoint.
					//
					// R3 (2026-12-05 review): the invalidation is IN-MEMORY and
					// survives a rolled-back reorg. Run it only after the batch
					// commits, attached to the adoption outcome's after-commit
					// work; otherwise a failed reconnect drops checkpoints the
					// restored branch still needs.
					net.bigtai.server.service.CasperService casperSvc = casperServiceProvider.getIfAvailable();
					if (casperSvc != null) {
						long keepFrom = 1L;
						net.bigtai.server.service.CasperService.Checkpoint j = casperSvc
								.getJustifiedCheckpoint();
						if (j != null) {
							keepFrom = j.getEpoch() + 1;
						}
						final long cleanupFrom = keepFrom;
						Runnable cleanup = () -> {
							try {
								casperSvc.invalidateCheckpointsFrom(cleanupFrom, store);
							} catch (Exception e) {
								log.debug("checkpoint invalidation after reconciliation failed: {}",
										e.getMessage());
							}
						};
						if (adoptionOutcome != null) {
							Runnable existing = adoptionOutcome.afterCommit();
							Runnable combined = existing == null ? cleanup
									: () -> {
										existing.run();
										cleanup.run();
									};
							adoptionOutcome = new ServiceVerifyReward.ReorgOutcome(
									adoptionOutcome.rejected(), adoptionOutcome.status(), combined,
									adoptionOutcome.rejectionReason());
						}
					}
				}
			} else {
				// parallel chain, save as unconfirmed
			}
			// A reorg may have abandoned the branch that carried this node's
			// justified checkpoint (material lead / fork-order adoption). Demote
			// it now so validators stop voting from an off-chain source; the
			// finalized anchor below it survives and is shared by both sides.
			boolean repairCheckpoints = adoptionOutcome != null && adoptionOutcome.adopted();
			if (repairCheckpoints && casper != null) {
				// The adopted chain may have changed WHICH sibling sits at an
				// epoch boundary: re-root any checkpoint (including a finalized
				// one) that now names an orphaned sibling, then demote the
				// justified ones below it.
				//
				// FIN-5/FC-5 (review 2026-12-05): both steps rewrite the
				// in-memory checkpoint map. Run them only after the batch
				// commits, like the R3 invalidation; a rolled-back batch must not
				// leave checkpoints re-rooted to (and demoted for) a branch that
				// never committed.
				final net.bigtai.server.service.CasperService repairCasper = casper;
				Runnable repair = () -> {
					synchronized (net.bigtai.server.service.ChainStateLock.get()) {
						try {
							repairCasper.repairStaleCheckpoints(store);
							repairCasper.demoteOrphanedJustified(store);
						} catch (Exception e) {
							log.debug("justified demotion after reorg failed: {}", e.getMessage());
						}
					}
				};
				Runnable existing = adoptionOutcome.afterCommit();
				Runnable combined = existing == null ? repair : () -> {
					existing.run();
					repair.run();
				};
				adoptionOutcome = new ServiceVerifyReward.ReorgOutcome(adoptionOutcome.rejected(),
						adoptionOutcome.status(), combined, adoptionOutcome.rejectionReason());
			}
			return adoptionOutcome;
		}
	}

	/** Confirmed blocks walked back from the tip when collecting divergent seeds. */
	static final int RECONCILE_LOOKBACK = 64;

	/** Max reward-chain steps walked from a seed to its branch tip. */
	static final int RECONCILE_BRANCH_TIP_MAX = 256;

	/**
	 * Background sweep over local divergent reward-chain tips: after a
	 * first-wins split, losing siblings are stored once and never re-delivered,
	 * so a node can stay on the wrong branch indefinitely even though it has
	 * both branches and GHOST would prefer the other. Seeds are (a) the current
	 * GHOST head when it is not the confirmed tip, and (b) non-canonical reward
	 * children of the last {@link #RECONCILE_LOOKBACK} confirmed blocks. Each
	 * seed is walked to its branch tip; a tip is adopted when it is the GHOST
	 * head or wins {@code shouldAdoptBranch}, subject to the same
	 * finalized/justified/shorter-branch guards as {@link #connectRewardBlock}.
	 * At most one adoption per pass. All failures are swallowed — the next
	 * interval retries. Public so tests can invoke a pass without the gate.
	 */
	public void reconcileParallelBranches(BlockStoreInterface store) throws BlockStoreException {
		// H-2: the sweep mutates chain state (adoption unwinds/reconnects and
		// invalidates abandoned checkpoints), so it runs under the persisted
		// chain lock. The scheduled caller already holds it (reentrant); a
		// direct caller (anchor watcher/tests) gets the same serialisation and
		// the lock is released even when a candidate is adopted and the method
		// returns early.
		try {
			BlockStoreService.runWithChainLock(store, BlockStoreService.CHAIN_LOCK_ID,
					BlockStoreService.CHAIN_LOCK_LEASE_MS, chainLockHeartbeat(),
					() -> reconcileParallelBranchesDo(store));
		} catch (ChainLockLostException e) {
			// M-2 (2026-12-08 review): a lost lease is not a harmless reconcile
			// no-op. Propagate it so the caller aborts its pass instead of
			// continuing to write after another driver owns the chain.
			throw e;
		} catch (Exception e) {
			log.debug("reconcile chain-lock pass failed: {}", e.getMessage());
		}
	}

	private void reconcileParallelBranchesDo(BlockStoreInterface store) throws BlockStoreException {
		try {
			net.bigtai.server.service.GhostService ghost = ghostServiceProvider.getIfAvailable();
			net.bigtai.server.service.CasperService casper = casperServiceProvider.getIfAvailable();
			if (ghost == null || casper == null || store == null) {
				return;
			}
			// Heal an orphaned justified checkpoint from an earlier reorg
			// before weighing candidates: a justified checkpoint whose block
			// is no longer confirmed would pin fork choice and fragment the
			// validators' vote sources (peers cannot recognize an off-chain
			// source as justified, so 2/3 can never form).
			try {
				casper.repairStaleCheckpoints(store);
				casper.demoteOrphanedJustified(store);
			} catch (Exception e) {
				log.debug("justified demotion sweep failed: {}", e.getMessage());
			}
			TXReward confirmed = cacheBlockService.getMaxConfirmedReward(store);
			if (confirmed == null) {
				return;
			}
			Block head = store.get(confirmed.getBlockHash());
			if (head == null) {
				return;
			}
			long headValidators = forkChoiceDenominator(store, head.getHash(), head.getHash());
			if (headValidators <= 0) {
				return;
			}
			Sha256Hash ghostHead = null;
			try {
				Sha256Hash root = ghost.getDagRoot(store);
				ghostHead = ghost.executeGhost(root, store);
			} catch (Exception e) {
				log.debug("ghost head for reconcile failed: {}", e.getMessage());
			}
			java.util.LinkedHashSet<Sha256Hash> seeds = new java.util.LinkedHashSet<>();
			if (ghostHead != null && !ghostHead.equals(head.getHash())) {
				seeds.add(ghostHead);
			}
			// Divergent reward children of the recent confirmed path: at each
			// node, skip the child we came from (the canonical continuation)
			// and seed every sibling recorded in txreward.
			Sha256Hash cursor = head.getHash();
			Sha256Hash pathChild = null;
			for (int i = 0; i <= RECONCILE_LOOKBACK && cursor != null; i++) {
				try {
					for (Sha256Hash child : store.getRewardChainChildren(cursor)) {
						if (child.equals(pathChild)) {
							continue;
						}
						// H1 (2026-12-04 review): a reward row already proves the
						// proposer was accepted. Do not skip solid<2: every
						// unconfirmed side branch has solid=1 and must stay
						// visible to the reconcile sweep.
						seeds.add(child);
					}
					Block b = store.get(cursor);
					if (b == null || b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
						break;
					}
					RewardInfo ri = new RewardInfo().parseChecked(b.getTransactions().get(0).getData());
					Sha256Hash prev = ri != null ? ri.getPrevRewardHash() : null;
					if (prev == null || Sha256Hash.ZERO_HASH.equals(prev)) {
						break;
					}
					pathChild = cursor;
					cursor = prev;
				} catch (Exception e) {
					log.debug("reconcile seed walk failed at {}: {}", cursor, e.getMessage());
					break;
				}
			}
			if (seeds.isEmpty()) {
				return;
			}
			ServiceVerifyReward serviceVerifyReward = new ServiceVerifyReward(serverConfiguration,
					networkParameters, cacheBlockService, jsonmapper, mempoolService, handlerRegistry);
			serviceVerifyReward.setSolidifyStoreSupplier(() -> {
				try {
					return storeService.getStore();
				} catch (Exception e) {
					return null;
				}
			});
			serviceVerifyReward.setCasperServiceProvider(casperServiceProvider);
			serviceVerifyReward.setSlotServiceProvider(slotServiceProvider);
			serviceVerifyReward.setStakeServiceProvider(stakeServiceProvider);
			// WORK-BUDGETED SEED SWEEP. This pass runs on the chain driver
			// (updateChainConnected); one candidate measured ~10 s on the order
			// chain, so an unbudgeted pass over ~100 divergent seeds held the
			// driver for tens of minutes while the connect queue grew and no
			// block confirmed (the 2026-09 ordermatch stall). Seeds are
			// chain-derived and stable within a pass, so a rotating start
			// offset covers every seed over successive intervals; memoized
			// latestEmbeddedVotes makes already-evaluated candidates free.
			java.util.List<Sha256Hash> seedList = new java.util.ArrayList<>(seeds);
			int seedCount = seedList.size();
			long reconcileBudgetMs = Long.getLong("pos.reconcileMaxMs", 3000L);
			long reconcileStartedMs = System.currentTimeMillis();
			int seedBegin = (int) Math.floorMod(reconcileSeedOffset, seedCount);
			int seedsProcessed = 0;
			for (int seedIdx = 0; seedIdx < seedCount; seedIdx++) {
				if (reconcileBudgetMs > 0 && seedIdx > 0
						&& System.currentTimeMillis() - reconcileStartedMs > reconcileBudgetMs) {
					log.info("reconcile: work budget {}ms reached after {} of {} seeds; remainder next interval",
							reconcileBudgetMs, seedsProcessed, seedCount);
					break;
				}
				Sha256Hash seed = seedList.get((seedBegin + seedIdx) % seedCount);
				seedsProcessed++;
				reconcileInFlightCandidate = null;
				// FC-4: advance past this seed even when walkBranchTip itself fails.
				reconcileInFlightNextOffset = (seedBegin + seedIdx + 1) % seedCount;
				Sha256Hash candidate = walkBranchTip(seed, store, ghost);
				if (candidate == null || candidate.equals(head.getHash())) {
					continue;
				}
				reconcileInFlightCandidate = candidate;
				reconcileInFlightNextOffset = (seedBegin + seedIdx + 1) % seedCount;
				Long backoffUntil = reconcileBackoffUntil.get(candidate);
				if (backoffUntil != null) {
					if (backoffUntil > System.currentTimeMillis()) {
						continue;
					}
					reconcileBackoffUntil.remove(candidate);
				}
				// Candidate already on the confirmed chain (ancestor/equal): nothing to adopt.
				if (casper.descendsFrom(head.getHash(), candidate, store)) {
					continue;
				}
				// Only a durable context-bound proof of consensus invalidity may
				// skip a candidate; a local reconnect hint never decides fork choice.
				if (isConsensusInvalid(candidate, store)) {
					continue;
				}
				Block candidateBlock = store.get(candidate);
				if (candidateBlock != null && serviceVerifyReward.branchAwaitsMissingInput(candidateBlock, store)) {
					continue;
				}
				try {
					if (initSyncSkipsNonLonger(store.getRewardChainLength(candidate),
							store.getRewardChainLength(head.getHash()))) {
						continue;
					}
				} catch (Exception e) {
					log.debug("reconcile length read failed: {}", e.getMessage());
				}
				// Order/tally first: both directions are antisymmetric, so two
				// passes cannot flip. The GHOST-head short-circuit alone is NOT
				// safe: pass N may adopt the GHOST head while order elects the
				// current tip, then pass N+1 adopts by order — a permanent
				// oscillation. GHOST only breaks ties when order is inconclusive.
				// R3 (2026-12-17 review): the denominator must be the set eligible
				// at the FORK POINT of the two branches, not at this node's own
				// tip. Two nodes with different local tips otherwise count
				// different validator sets and can decide opposite directions.
				long totalValidators = forkChoiceDenominator(store, head.getHash(), candidate);
				if (totalValidators <= 0) {
					continue;
				}
				boolean adoptedViaShouldAdoptBranch = ghost.decideAdoptBranch(
						store, head.getHash(), candidate, totalValidators)
						== net.bigtai.server.service.GhostService.AdoptDecision.ADOPT;
				boolean adopt = adoptedViaShouldAdoptBranch;
				if (!adopt) {
					continue;
				}
				Block candBlock = store.get(candidate);
				if (candBlock == null) {
					continue;
				}
				long candCl;
				long headCl;
				try {
					candCl = store.getRewardChainLength(candidate);
					headCl = store.getRewardChainLength(head.getHash());
				} catch (Exception e) {
					log.debug("reconcile chainlength read failed: {}", e.getMessage());
					continue;
				}
				boolean shorterBranch = candCl >= 0 && headCl >= 0 && candCl < headCl;
				// GHOST naming a shorter tip alone must never discard confirmed
				// length (the candidate=ghostHead path above sets adopt=true with
				// no length check, and justified=genesis makes the veto below a
				// no-op). Only a shouldAdoptBranch win — a stake supermajority on
				// the shorter branch — may reorg downward; that is the attested
				// shorter-branch case mirrored from connectRewardBlock.
				if (shorterBranch && !adoptedViaShouldAdoptBranch) {
					log.debug("reconcile refuse {}: cl {} < tip cl {} (ghost-head path cannot discard length)",
							candidate, candCl, headCl);
					continue;
				}
				net.bigtai.server.service.CasperService.Checkpoint finalized = casper
						.getLastFinalizedCheckpoint(store);
				boolean anchorKnown = finalized != null && store.get(finalized.getBlockHash()) != null;
				if (finalized != null && !anchorKnown) {
					// FC-N12: same rule as the connect path — a pinned checkpoint
					// whose block is not stored yet is a deferral, not "no anchor".
					log.debug("reconcile defer {}: pinned finalized checkpoint {} is not stored",
							candidate, finalized.getBlockHash());
					continue;
				}
				if (anchorKnown && !casper.descendsFrom(candidate, finalized.getBlockHash(), store)) {
					log.debug("reconcile refuse {}: does not descend from finalized epoch {}",
							candidate, finalized.getEpoch());
					continue;
				}
				net.bigtai.server.service.CasperService.Checkpoint justified = casper
						.getJustifiedCheckpoint(store);
				boolean justifiedKnown = justified != null && store.get(justified.getBlockHash()) != null;
				// Same override as connectRewardBlock: a stake-weighted
				// shouldAdoptBranch win, or a candidate at least
				// forkOrderLengthLead blocks longer, is judged against finality
				// alone — a branch-local justified checkpoint on the losing side
				// must not veto convergence (the finalized gate above always
				// still applies).
				boolean materialLead = candCl >= 0 && headCl >= 0
						&& (candCl - headCl) >= net.bigtai.server.service.GhostService
								.forkOrderLengthLead(networkParameters);
				// B2 (2026-12-16 review): use the candidate's REWARD PARENT, the
				// same anchor the connect path uses. A not-yet-connected tip's
				// own hash is not the chain the veto should test.
				Sha256Hash justifiedAnchor = candidate;
				Block vetoCandidateBlock = store.get(candidate);
				if (vetoCandidateBlock != null) {
					net.bigtai.core.RewardInfo cri = serviceVerifyReward.getRewardInfo(vetoCandidateBlock);
					if (cri != null && cri.getPrevRewardHash() != null) {
						justifiedAnchor = cri.getPrevRewardHash();
					}
				}
				if (justifiedKnown && !materialLead && !adoptedViaShouldAdoptBranch
						&& !casper.descendsFrom(justifiedAnchor, justified.getBlockHash(), store)) {
					log.debug("reconcile refuse {}: does not descend from justified epoch {}",
							candidate, justified.getEpoch());
					continue;
				}
				if (shorterBranch && !justifiedKnown) {
					log.debug("reconcile refuse {}: cl {} < tip cl {} without known justified checkpoint",
							candidate, candCl, headCl);
					continue;
				}
				java.util.List<BlockStoreInterface> prewarmStores = new java.util.ArrayList<>();
				try {
					int n = Math.min(4, Math.max(1, Runtime.getRuntime().availableProcessors() - 1));
					for (int i = 0; i < n; i++) {
						prewarmStores.add(storeService.getStore());
					}
				} catch (Exception e) {
					log.debug("prewarm store open failed: {}", e.getMessage());
					prewarmStores.clear();
				}
				// The scheduled caller does not hold a transaction. Without one,
				// an ORDER unwind that clears spend records and then hits a
				// missing cancellation dependency would abort the retry with
				// those rows already committed. adoptBranchInOwnedBatch owns a
				// batch only for the ORDER settlement chain so a failed unwind
				// (or a winner that cannot reconnect) is rolled back atomically;
				// an enclosing transaction (sync path) is left to its owner and
				// L0 keeps its historical transaction boundary.
				try {
					ServiceVerifyReward.ReorgOutcome outcome = adoptBranchInOwnedBatch(store,
							networkParameters, serviceVerifyReward, candBlock, prewarmStores);
					// H1 (2026-12-07 review): a DEFERRED adoption did NOT change
					// the head, on L0 as well as ORDER. Treating it as success
					// dropped checkpoints, logged an adoption and skipped the
					// seed advance, leaving the node on a minority branch and
					// returning to the same seed forever.
					if (outcome == null || outcome.deferred()) {
						log.debug("reconcile: adoption deferred for {}; keeping current head", candidate);
						continue;
					}
					if (!outcome.adopted()) {
						// The helper throws on a reconnect failure; this covers
						// any future non-throwing reject path.
						if (outcome.rejected() != null) {
							markConsensusInvalid(outcome.rejected(), store,
									outcome.rejectionReason());
							ghost.rejectBlock(outcome.rejected());
						}
						log.warn("reconcile: reconnect failed for {}; keeping the current head", candidate);
						continue;
					}
					Sha256Hash rejectedBlock = outcome.rejected();
					if (rejectedBlock != null) {
						markConsensusInvalid(rejectedBlock, store,
								outcome.rejectionReason());
						ghost.rejectBlock(rejectedBlock);
						log.warn("reconcile: recorded invalid block {} (reward reconnect failed); "
								+ "trying next seed", rejectedBlock);
						continue;
					}
				} catch (ReorgAbortedException e) {
					// The owned batch was aborted by runInOwnedBatch, restoring
					// the unwound order spends, ticker and confirmed head.
					evictChainCachesAfterWrite(true);
					Long until = reconcileBackoffUntil.get(candidate);
					long nowMs = System.currentTimeMillis();
					if (until == null || until <= nowMs) {
						reconcileBackoffUntil.put(candidate,
								nowMs + Math.max(1_000L, RECONCILE_RETRY_BACKOFF_MS));
					}
					reconcileSeedOffset = (seedBegin + seedIdx + 1) % seedCount;
					if (e.rejected() != null) {
						markConsensusInvalid(e.rejected(), store, e.rejectionReason());
						ghost.rejectBlock(e.rejected());
						log.warn("reconcile: recorded invalid block {} (reward reconnect failed)",
								e.rejected());
					} else {
						log.info("reconcile: retryable abort for {}; backing off and advancing the seed",
								candidate);
					}
					continue;
				} finally {
					for (BlockStoreInterface s : prewarmStores) {
						try {
							s.close();
						} catch (Exception ignore) {
						}
					}
				}
				if (adoptedViaShouldAdoptBranch) {
					// Mirror connectRewardBlock: drop checkpoints on the abandoned
					// minority branch only — never below the justified anchor and
					// never a finalized checkpoint (see CasperService).
					try {
						long keepFrom = 1L;
						if (justified != null) {
							keepFrom = justified.getEpoch() + 1L;
						}
						casper.invalidateCheckpointsFrom(keepFrom, store);
						// 2026-12-19 review: the connect path re-roots a
						// checkpoint that names an orphaned sibling and demotes
						// the justified ones below it; reconcile only invalidated
						// from the justified epoch, so stale checkpoints survived
						// until the next pass.
						casper.repairStaleCheckpoints(store);
						casper.demoteOrphanedJustified(store);
					} catch (Exception e) {
						log.debug("checkpoint repair after reconcile failed: {}", e.getMessage());
					}
				}
				log.info("reconcile: adopted divergent tip {} (cl {}) over confirmed {} (cl {})",
						candidate, candCl, head.getHash(), headCl);
				reconcileBackoffUntil.remove(candidate);
				evictChainCachesAfterWrite(true);
				return; // one adoption per pass
			}
			reconcileSeedOffset = (seedBegin + seedsProcessed) % seedCount;
		} catch (ChainLockLostException e) {
			// 2026-12-09 review: the inner sweep used to swallow the lost lease,
			// so the M-2 rethrow in the wrapper never ran and the pass kept
			// writing after another driver owned the chain.
			//
			// 2026-12-19 review: another driver may have committed a different
			// tip while this pass held stale cache entries. Evict before
			// propagating, or the next reader serves the abandoned head.
			evictChainCachesAfterWrite(true);
			throw e;
		} catch (Exception e) {
			backOffInFlightReconcileCandidate(e);
		} finally {
			reconcileInFlightCandidate = null;
			reconcileInFlightNextOffset = -1;
		}
	}

	/** FC-4: the shared retryable-abort handling for a failure outside the owned batch. */
	void backOffInFlightReconcileCandidate(Exception e) {
		Sha256Hash candidate = reconcileInFlightCandidate;
		long nowMs = System.currentTimeMillis();
		// Bound the back-off map: expired entries are dropped here.
		reconcileBackoffUntil.values().removeIf(until -> until <= nowMs);
		if (candidate == null) {
			if (reconcileInFlightNextOffset >= 0) {
				reconcileSeedOffset = reconcileInFlightNextOffset;
			}
			log.debug("reconcileParallelBranches failed: {}", e.getMessage());
			return;
		}
		evictChainCachesAfterWrite(true);
		Long until = reconcileBackoffUntil.get(candidate);
		if (until == null || until <= nowMs) {
			reconcileBackoffUntil.put(candidate, nowMs + Math.max(1_000L, RECONCILE_RETRY_BACKOFF_MS));
		}
		if (reconcileInFlightNextOffset >= 0) {
			reconcileSeedOffset = reconcileInFlightNextOffset;
		}
		log.info("reconcile: candidate {} failed ({}); backing off and advancing the seed",
				candidate, e.getMessage());
	}

	/**
	 * Follow the highest-hash reward-chain child from {@code start} up to
	 * {@link #RECONCILE_BRANCH_TIP_MAX} steps, skipping only children with a
	 * durable context-bound consensus-invalid proof; returns {@code start} when
	 * it is already a tip.
	 */
	private Sha256Hash walkBranchTip(Sha256Hash start, BlockStoreInterface store,
			net.bigtai.server.service.GhostService ghost) throws BlockStoreException {
		Sha256Hash cur = start;
		for (int i = 0; i < RECONCILE_BRANCH_TIP_MAX; i++) {
			// getRewardChainChildren is ORDER BY blockhash DESC: first match wins.
			Sha256Hash best = null;
			for (Sha256Hash c : store.getRewardChainChildren(cur)) {
				if (isConsensusInvalid(c, store)) {
					continue;
				}
				// H1 (2026-12-04 review): a reward row already proves the
				// proposer was accepted. Do not skip solid<2: every unconfirmed
				// side branch has solid=1 and must stay walkable.
				best = c;
				break;
			}
			if (best == null) {
				return cur;
			}
			cur = best;
		}
		return cur;
	}

	private void logConnectPhase(String phase, Block block, long startMs) {
		long ms = System.currentTimeMillis() - startMs;
		if (ms > 1000) {
			log.info("connectRewardBlock[{}] {}ms {}", phase, ms, block.getHash());
		}
	}

	/**
	 * PoS fork choice: does the incoming beacon's chain win the LMD-GHOST
	 * attestation-weight vote? The GHOST head is the tip with the most
	 * accumulated validator attestation weight, walked from the highest
	 * justified checkpoint (never genesis once a checkpoint exists). A competing
	 * fork wins only when its head IS the GHOST winner. Falls back to the
	 * longest-chain rule when GHOST state is unavailable (no attestation
	 * service), which keeps pre-PoS / test behavior intact.
	 */
	/**
	 * TRUE only when the candidate branch beats {@code currentTip} on the
	 * attestation-weighted fork choice by itself — i.e.
	 * {@link net.bigtai.server.service.GhostService#shouldAdoptBranch} for a
	 * strictly shorter candidate, which reduces to a stake supermajority of the
	 * embedded latest-votes plus the material-length and ancestry-completeness
	 * guards. Used as the extra condition for a BACKWARD reorg, so a GHOST hash
	 * tie-break (equal weights, 50/50) can never move the confirmed chain down.
	 *
	 * @return false when the answer is unknown (no ghost service, no active
	 *         validators, evaluation error): a backward reorg is refused rather
	 *         than guessed.
	 */
	private boolean shorterBranchWinsVotes(BlockStoreInterface store, Sha256Hash currentTip,
			Sha256Hash candidateTip) {
		net.bigtai.server.service.GhostService ghost = ghostServiceProvider.getIfAvailable();
		if (ghost == null) {
			return false;
		}
		try {
			long totalValidators = forkChoiceDenominator(store, currentTip, candidateTip);
			if (totalValidators <= 0) {
				return false;
			}
			return ghost.shouldAdoptBranch(store, currentTip, candidateTip, totalValidators);
		} catch (net.bigtai.server.data.TransientCheckException e) {
			// H3: an unreadable fork-point denominator is retryable, not a
			// "candidate loses" verdict.
			throw e;
		} catch (Exception e) {
			log.debug("shorter-branch vote check failed: {}", e.getMessage());
			return false;
		}
	}

	/**
	 * R3: the symmetric branch decision. {@code forward} = adopt the candidate
	 * over the current tip; {@code reverse} = adopt the current tip over the
	 * candidate. Adopt only when the candidate wins and the current tip does
	 * not; when BOTH directions claim a win (a cycle), use a deterministic hash
	 * order so every node picks the same branch.
	 */
	static boolean symmetricPreference(boolean forward, boolean reverse, Sha256Hash candidate,
			Sha256Hash current) {
		if (!forward) {
			return false;
		}
		if (!reverse) {
			return true;
		}
		return candidate.toString().compareTo(current.toString()) < 0;
	}

	/**
	 * L9: the supermajority denominator must be the set that was ELIGIBLE at the
	 * branches' common position, not every deposit this node can see now.
	 *
	 * <p>
	 * The denominator is the active set at the split point's epoch:
	 * {@code getActiveStakeDeposits()} passes {@code Long.MAX_VALUE}, so a
	 * deposit whose activation epoch is still in the future would count and
	 * raise the bar the winning branch must clear. Uses the SHORTER of the two
	 * tips as the position bound — a deterministic function of the two branches
	 * both sides hold, rather than of the local tip.
	 */
	long forkChoiceDenominator(BlockStoreInterface store, Sha256Hash a, Sha256Hash b) {
		try {
			long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
			long aLen = store.getRewardChainLength(a);
			long bLen = store.getRewardChainLength(b);
			// H2 (2026-12-07 review): anchor the denominator at the FORK POINT,
			// not at one of the two tips. With equal-length siblings the old
			// `aLen <= bLen ? a : b` picked whichever tip the caller passed
			// first, so the two nodes in the reconcile compared different
			// stake sets. The fork point is a pure function of the two branches
			// both sides hold.
			Sha256Hash anchor = null;
			long position;
			net.bigtai.server.service.GhostService.ForkPoint fp =
					net.bigtai.server.service.GhostService.findForkPoint(a, b,
							h -> safeRewardChainLength(store, h),
							h -> previousRewardHash(store, h),
							net.bigtai.server.service.GhostService.FORK_POINT_MAX_STEPS);
			if (fp != null && fp.getSplit() != null) {
				anchor = fp.getSplit();
				long splitLen = store.getRewardChainLength(anchor);
				position = splitLen >= 0 ? splitLen
						: Math.max(0L, Math.min(Math.max(aLen, 0L), Math.max(bLen, 0L)));
			} else if (a != null && a.equals(b)) {
				anchor = a;
				position = Math.max(0L, aLen);
			} else if (aLen >= 0 && bLen >= 0 && aLen != bLen) {
				// One tip is an ancestor of the other: the ancestor IS the
				// common point, identical for both call orders.
				anchor = aLen < bLen ? a : b;
				position = Math.min(aLen, bLen);
			} else {
				// Unknown / equal without a derivable split: make the choice
				// depend on the hashes, never on the argument order.
				anchor = compareHashes(a, b) <= 0 ? a : b;
				position = Math.max(0L, Math.min(Math.max(aLen, 0L), Math.max(bLen, 0L)));
			}
			if (anchor == null) {
				return -1L;
			}
			long epoch = slotsPerEpoch > 0 ? position / slotsPerEpoch : 0L;
			// R2 (2026-12-04 review): the denominator is the active set on the
			// BRANCH at the common position, not this node's local table (which
			// differs between nodes and made the supermajority threshold
			// node-local). Count only keys with non-zero weight: a zero-weight
			// key must not raise the bar.
			BlockStoreInterface readStore = net.bigtai.server.service.base.ReferenceVerdicts
					.validationView(store, newSolidityChecker());
			java.util.List<StakeRecord> active = net.bigtai.server.service.SlotService
					.seatValidatorsForEpoch(epoch, anchor, readStore, slotsPerEpoch);
			long count = 0L;
			if (active != null) {
				for (StakeRecord r : active) {
					if (r != null && r.getPubkey() != null
							&& r.getAmount() != null && r.getAmount().signum() > 0) {
						count++;
					}
				}
			}
			return count;
		} catch (net.bigtai.server.data.TransientCheckException e) {
			// H3 (2026-12-07 review): an unreadable branch means the threshold is
			// UNKNOWN. Passing the retry up lets the connect pass defer instead
			// of adopting/refusing with a denominator that only this node saw.
			throw e;
		} catch (Exception e) {
			throw new net.bigtai.server.data.TransientCheckException(
					"fork-choice denominator could not be derived", e);
		}
	}

	private static long safeRewardChainLength(BlockStoreInterface store, Sha256Hash hash) {
		try {
			return store.getRewardChainLength(hash);
		} catch (Exception e) {
			throw new net.bigtai.server.data.TransientCheckException(
					"fork-point chainlength is not readable for " + hash, e);
		}
	}

	private static Sha256Hash previousRewardHash(BlockStoreInterface store, Sha256Hash hash) {
		try {
			Block b = store.get(hash);
			if (b == null || b.getBlockType() == BlockType.BLOCKTYPE_INITIAL
					|| b.getTransactions() == null || b.getTransactions().isEmpty()) {
				return null;
			}
			RewardInfo ri = new RewardInfo().parseChecked(b.getTransactions().get(0).getData());
			Sha256Hash prev = ri != null ? ri.getPrevRewardHash() : null;
			return prev == null || Sha256Hash.ZERO_HASH.equals(prev) ? null : prev;
		} catch (Exception e) {
			throw new net.bigtai.server.data.TransientCheckException(
					"fork-point reward parent is not readable for " + hash, e);
		}
	}

	private static int compareHashes(Sha256Hash a, Sha256Hash b) {
		if (a == null) {
			return b == null ? 0 : -1;
		}
		if (b == null) {
			return 1;
		}
		return java.util.Arrays.compareUnsigned(a.getBytes(), b.getBytes());
	}

	private boolean ghostWinsForkChoice(Block block, BlockStoreInterface store) throws BlockStoreException {
		net.bigtai.server.service.GhostService ghost = ghostServiceProvider.getIfAvailable();
		if (ghost == null) {
			return block.getLastMiningRewardBlock() > store
					.get(cacheBlockService.getMaxConfirmedReward(store).getBlockHash()).getLastMiningRewardBlock();
		}
		try {
			Sha256Hash root = ghost.getDagRoot(store);
			Sha256Hash ghostHead = ghost.executeGhost(root, store);
			if (ghostHead == null) {
				return false;
			}
			// Only the block that IS the GHOST head triggers a reorg. A block
			// that is merely an ANCESTOR of the GHOST head must NOT reorg: it
			// will be adopted when the head itself connects (handleNewBestChain
			// treats its argument as the new TIP, so reorging to an ancestor
			// would crash getPartialChain's "higher and lower are reversed"
			// guard). The tip is connected later and fires the reorg then.
			if (!ghostHead.equals(block.getHash())) {
				return false;
			}
			// A re-add of a block that is already an ancestor of the current
			// confirmed head must not reorg either: findSplit(block, head)
			// returns the block itself and getPartialChain(block, block)
			// violates "higher and lower are reversed". Only a block that is
			// NOT yet part of the best chain can be a new best.
			Block head = store.get(cacheBlockService.getMaxConfirmedReward(store).getBlockHash());
			if (head != null && head.getHash().equals(block.getHash())) {
				return false;
			}
			net.bigtai.server.service.CasperService casper = casperServiceProvider.getIfAvailable();
			if (head != null && casper != null
					&& casper.descendsFrom(head.getHash(), block.getHash(), store)) {
				return false;
			}
			return true;
		} catch (net.bigtai.server.data.TransientCheckException e) {
			// FC-N6 (2026-12-16 review): a transient read failure must propagate
			// so the caller retries. Returning false silently dropped the branch.
			throw e;
		} catch (Exception e) {
			// A longest-chain fallback is a PoW rule and can itself NPE/archive
			// the wrong branch. If GHOST cannot decide, do not reorg.
			log.warn("ghost fork choice failed; refusing the reorg instead of falling back to longest chain: {}",
					e.getMessage());
			return false;
		}
	}

	/**
	 * Inserts the specified block into the DB
	 * 
	 * @param block the block
	 */
	private void connect(final Block block, SolidityState solidityState, BlockStoreInterface store)
			throws BlockStoreException, VerificationException {
		connect(block, solidityState, store, newConnector());
	}

	private void connect(final Block block, SolidityState solidityState, BlockStoreInterface store,
			ServiceBaseConnect connector)
			throws BlockStoreException, VerificationException {
		store.put(block);
		if (!net.bigtai.store.DatabaseFullBlockStoreBase.isCacheSkipped()) {
			cacheBlockService.cachePutBlock(block, store);
		}
		connector.solidifyBlock(block, solidityState, false, store);
		// F7: a remotely connected unconfirmed block spends its inputs too.
		// Mark them spend-pending on the same timeout semantics as the local
		// save path so a wallet/mempool cannot reuse them before confirmation.
		// Confirmed re-connects already have spent=true and are skipped.
		try {
			net.bigtai.core.BlockEvaluation connectEval = store.getBlockEvaluationsByhashs(block.getHash());
			if (connectEval == null
					|| (!connectEval.isConfirmed() && connectEval.getSolid() >= 0)) {
				updateTransactionOutputSpendPending(block, store);
			}
		} catch (BlockStoreException e) {
			throw e;
		}
		// M2: ONLY after solidifyBlock succeeded may included transactions
		// leave the mempool. Evicting before connect meant a handler failure
		// rolled back the DB batch while the pending transactions and their
		// evicted-inclusion record were already gone.
		if (mempoolService != null) {
			try {
				mempoolService.evictIncluded(block);
			} catch (Exception e) {
				log.warn("Mempool eviction after connect failed for {}: {}", block.getHashAsString(), e.getMessage());
			}
		}
		// Connect-time application of chain-derived state. This is what makes a
		// STAKE/SLASHING/EXIT block received via sync/gossip apply on EVERY node:
		// the local-save path (BlockSaveService.notifyChainDerived) and the
		// confirm batch (confirmDo) only cover locally-created blocks and
		// confirmed ones, so a synced-but-unconfirmed deposit would otherwise
		// never enter the validator set and the network could not converge on a
		// shared active set. Idempotent with both.
		net.bigtai.server.service.StakeService stakeService = stakeServiceProvider.getIfAvailable();
		BlockType connectedType = block.getBlockType();
		boolean posBlock = connectedType == BlockType.BLOCKTYPE_STAKE
				|| connectedType == BlockType.BLOCKTYPE_SLASHING || connectedType == BlockType.BLOCKTYPE_EXIT;
		if (stakeService != null && posBlock && !stakeService.stateTransitionActive(block, store)) {
			// C1b: at or after the state-transition activation, a block's PoS
			// state is applied when it is CONFIRMED (PosTransitionService), not
			// when it merely connects. Below the activation the legacy path is
			// preserved so a replay stays byte-identical.
			try {
				if (block.getBlockType() == BlockType.BLOCKTYPE_STAKE) {
					stakeService.applyStakeBlock(block, store);
				} else if (block.getBlockType() == BlockType.BLOCKTYPE_SLASHING) {
					// STK-N2: replay the save half only; the mint waits for confirmation.
					stakeService.applySlashingBlockDeferred(block, store);
				} else if (block.getBlockType() == BlockType.BLOCKTYPE_EXIT) {
					stakeService.applyExitBlock(block, store);
				}
			} catch (Exception e) {
				// A single inapplicable block must not halt connection; genuine
				// storage failures still abort at the enclosing batch commit.
				log.warn("Skipping chain-derived state for connected block {}: {}",
						block.getHashAsString(), e.getMessage());
			}
		}
	}

	// TODO update other output data can be deadlock, as non chain block
	// run in parallel
	private void updateTransactionOutputSpendPending(Block block) {
		ExecutorService executor = Executors.newSingleThreadExecutor();
		@SuppressWarnings({ "unchecked", "rawtypes" })
		final Future<String> handler = executor.submit((Callable) () -> updateTransactionOutputSpendPendingDo(block));
		try {
			handler.get(2000L, TimeUnit.MILLISECONDS);
		} catch (TimeoutException e) {
			log.info("TimeoutException cancel updateTransactionOutputSpendPending ");
			handler.cancel(true);
		} catch (Exception e) {
			// ignore
			log.info("updateTransactionOutputSpendPending", e);
		} finally {
			executor.shutdownNow();
		}

	}

	public String updateTransactionOutputSpendPendingDo(Block block) throws BlockStoreException {
		BlockStoreInterface blockStore = storeService.getStore();
		try {
			updateTransactionOutputSpendPendingForBlock(block, blockStore);
		} finally {
			if (blockStore != null)
				blockStore.close();
		}
		return "";
	}

	/**
	 * Update spend-pending and evict caches using the caller's store. Use this
	 * from a nested save that already runs inside an enclosing database batch:
	 * opening a second connection here waits forever on the row locks held by
	 * the outer transaction.
	 */
	public void updateTransactionOutputSpendPendingForBlock(Block block, BlockStoreInterface blockStore)
			throws BlockStoreException {
		updateTransactionOutputSpendPending(block, blockStore);
		newConnector().evictTransactionsAndBlockEva(block, blockStore);
	}

	private void updateTransactionOutputSpendPending(Block block, BlockStoreInterface blockStore)
			throws BlockStoreException {
		for (final Transaction tx : block.getTransactions()) {
			boolean isCoinBase = tx.isCoinBase();
			List<UTXO> spendPending = new ArrayList<>();
			if (!isCoinBase) {
				for (int index = 0; index < tx.getInputs().size(); index++) {
					TransactionInput in = tx.getInputs().get(index);
					UTXO prevOut = blockStore.getTransactionOutput(in.getOutpoint().getBlockHash(),
							in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
					if (prevOut != null) {
						spendPending.add(prevOut);
					}
				}
			}

			blockStore.updateTransactionOutputSpendPending(spendPending);

		}
	}

	/**
	 * @deprecated UNREACHABLE in production: nothing calls this method (its only
	 *             would-be caller is commented out in {@code updateChainConnected}
	 *             because PoS confirmation is driven by Casper finality). The live
	 *             PoS state transitions run in
	 *             {@code ServiceVerifyReward.verifyRewardChainConfirmReferenced}
	 *             and {@code ServiceVerifyReward.unconfirmBlocks} via
	 *             {@code PosTransitionService}. Do not add logic here: the live
	 *             path already applies every STAKE/SLASHING/EXIT transition, so
	 *             adding it here would double-apply them.
	 */
	@Deprecated
	public void updateUnConfirmedDo(BlockStoreInterface blockStore) throws BlockStoreException {
		ServiceBaseConnect serviceBase = newConnector();
		TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(blockStore);
		long cutoffHeight = serviceBase.getCurrentCutoffHeight(maxConfirmedReward, blockStore);
		long maxHeight = serviceBase.getCurrentMaxHeight(maxConfirmedReward, blockStore);
		unconfirmDo(blockStore, cutoffHeight, maxHeight);
	}

	public void confirmDo(BlockStoreInterface blockStore) throws BlockStoreException {
		ServiceBaseConnect serviceBase = newConnector();
		TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(blockStore);
		long cutoffHeight = serviceBase.getCurrentCutoffHeight(maxConfirmedReward, blockStore);
		long maxHeight = serviceBase.getCurrentMaxHeight(maxConfirmedReward, blockStore);

		confirmDo(blockStore, cutoffHeight, maxHeight, maxConfirmedReward.getChainLength());
	}

	public void confirmDo(BlockStoreInterface blockStore, long cutoffHeight, long maxHeight, long prevChainlength)
			throws BlockStoreException {

		confirmDo(blockStore, cutoffHeight, blockStore.getBlocksToConfirm(cutoffHeight, maxHeight), true,
				prevChainlength);
	}

	/**
	 * @deprecated UNREACHABLE in production: {@code updateChain()} calls
	 *             {@code updateChain(false)} and only {@code confirmTimebox}
	 *             reaches here. The live confirm path is
	 *             {@code ServiceVerifyReward.verifyRewardChainConfirmReferenced}
	 *             (which applies PoS transitions via {@code PosTransitionService}).
	 *             Kept only because store-level tests drive it directly.
	 */
	@Deprecated
	public void confirmDo(BlockStoreInterface blockStore, long cutoffHeight, Set<BlockWrap> blocksToAdd,
			boolean resolveConflict, long prevChainlength) throws BlockStoreException {
		ServiceBaseConnect serviceBase = newConnector();
		try {
			blockStore.beginDatabaseBatchWrite();
			Set<BlockWrap> blocks = new HashSet<>();
			// use the add to filter and check
			for (BlockWrap b : blocksToAdd) {
				serviceBase.dagBlockHashesFrom(blocks, b, cutoffHeight, prevChainlength, null, true, false,
						blockStore);
			}
			// Execute must be chained for confirm
			serviceBase.checkExecutionChained(blockStore, blocks);

			// Finally add the resolved new blocks to the confirmed set
			serviceBase.confirmBlocksSorted(blockStore, -1, true, blocks, new HashSet<>());

			// Confirm-time application of chain-derived state: a STAKE/SLASHING
			// block that gains confirmation has its validator deposit applied /
			// slash enforced. Idempotent with the save-time application. A single
			// block that cannot be applied (inapplicable data, or a storage error
			// on its own row) must not halt ALL confirmation, so it is logged and
			// skipped here; a genuinely broken database still aborts the batch at
			// COMMIT below.
			net.bigtai.server.service.StakeService stakeService = stakeServiceProvider.getIfAvailable();
			if (stakeService != null) {
				for (BlockWrap b : blocks) {
					Block blk = b.getBlock();
					try {
						if (blk.getBlockType() == BlockType.BLOCKTYPE_STAKE) {
							stakeService.applyStakeBlock(blk, blockStore);
						} else if (blk.getBlockType() == BlockType.BLOCKTYPE_SLASHING) {
							// STK-N2 (2026-12-12 review): the deprecated confirm
							// path must not use the immediate-mint overload. The
							// beacon loop below mints at the CONFIRMING position.
							stakeService.applySlashingBlockDeferred(blk, blockStore);
						} else if (blk.getBlockType() == BlockType.BLOCKTYPE_EXIT) {
							stakeService.applyExitBlock(blk, blockStore);
						}
					} catch (Exception e) {
						log.warn("Skipping chain-derived state for confirmed block {}: {}",
								blk.getHashAsString(), e.getMessage());
					}
				}
			}

			// Per-epoch chain state, processed for confirmed beacons in
			// REWARD-CHAINLENGTH order so the epoch snapshot boundary is
			// deterministic (the first beacon of the following epoch in chain
			// order freezes it) and identical on every node.
			// H-a: sorted so ascending finality evaluation is deterministic.
			java.util.Set<Long> finalityEpochs = new java.util.TreeSet<>();
			{
				List<Object[]> chainBeacons = new ArrayList<>(); // {chainlength, beacon}
				for (BlockWrap b : blocks) {
					Block blk = b.getBlock();
					if (blk.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
						continue;
					}
					Long chainlength = null;
					try {
						net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
								.parseChecked(blk.getTransactions().get(0).getData());
						if (ri != null) {
							chainlength = ri.getChainlength();
						}
					} catch (Exception e) {
						log.warn("Skipping beacon with unparseable reward info {}: {}",
								blk.getHashAsString(), e.getMessage());
					}
					if (chainlength != null) {
						chainBeacons.add(new Object[] { chainlength, b });
					}
				}
				finalityEpochs.addAll(applyConfirmedBeaconChainState(chainBeacons,
						networkParameters.getSlotsPerEpoch(),
						casperServiceProvider.getIfAvailable(), blockStore));
			}

			// Withdrawable epochs for SLASHING/EXIT blocks are set when the
			// CONFIRMING BEACON confirms — the beacon whose RewardInfo.blocks
			// references the block drives it, so a block confirmed ahead of its
			// beacon stays PENDING (withdrawable = -1) rather than aborting the
			// batch. processWithdrawals gates on >= 0, so pending is safe.
			//
			// Beacons are applied in chainlength order and the epoch is ALWAYS
			// overwritten (never keep-first): the value must mirror the
			// currently-confirmed referencing beacon, so a stale epoch left by an
			// unconfirmed beacon can never be frozen. Chainlength order makes the
			// last writer deterministic (the highest confirmed referencing beacon
			// wins) on every node. Per-beacon/per-block failures are logged and
			// skipped — like the apply loop above, one bad block must not halt
			// ALL confirmation.
			if (stakeService != null) {
				// Parse each beacon's RewardInfo defensively BEFORE sorting, so
				// an unparseable reward info cannot throw out of the comparator
				// and abort the batch.
				List<Object[]> beacons = new ArrayList<>(); // {chainlength, beacon}
				for (BlockWrap b : blocks) {
					Block beacon = b.getBlock();
					if (beacon.getBlockType() != BlockType.BLOCKTYPE_BEACON || beacon.getTransactions().isEmpty()) {
						continue;
					}
					try {
						net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
								.parseChecked(beacon.getTransactions().get(0).getData());
						if (ri != null && ri.getBlocks() != null) {
							beacons.add(new Object[] { ri.getChainlength(), b });
						}
					} catch (Exception e) {
						log.warn("Skipping beacon with unparseable reward info {}: {}",
								beacon.getHashAsString(), e.getMessage());
					}
				}
				beacons.sort(Comparator.comparingLong(o -> (Long) o[0]));
				for (Object[] entry : beacons) {
					Block beacon = ((BlockWrap) entry[1]).getBlock();
					net.bigtai.core.RewardInfo ri;
					try {
						ri = new net.bigtai.core.RewardInfo()
								.parseChecked(beacon.getTransactions().get(0).getData());
					} catch (Exception e) {
						log.warn("Skipping beacon reward info {}: {}", beacon.getHashAsString(), e.getMessage());
						continue;
					}
					if (ri == null || ri.getBlocks() == null) {
						continue;
					}
					// STK-N15 (2026-12-13 review): the slash/exit takes effect at
					// the CONFIRMING BEACON'S PARENT position, not the container's
					// submitter-chosen parent and not the beacon itself.
					long confirmationPosition = ri.getChainlength() > 0 ? ri.getChainlength() - 1 : -1L;
					if (confirmationPosition < 0 || networkParameters.getSlotsPerEpoch() <= 0) {
						continue;
					}
					long epoch = confirmationPosition / networkParameters.getSlotsPerEpoch();
					for (Sha256Hash referenced : ri.getBlocks()) {
						Block refBlock = blockStore.get(referenced);
						if (refBlock == null) {
							continue; // not yet synced — defer
						}
						try {
							if (refBlock.getBlockType() == BlockType.BLOCKTYPE_SLASHING) {
								stakeService.applySlashingConfirmed(refBlock, epoch, blockStore,
										beacon.getHash(), confirmationPosition);
							} else if (refBlock.getBlockType() == BlockType.BLOCKTYPE_EXIT) {
								stakeService.applyExitConfirmed(refBlock, epoch, beacon, confirmationPosition,
										blockStore);
							}
						} catch (Exception e) {
							log.warn("Skipping withdrawable at confirmation for block {}: {}",
									referenced, e.getMessage());
						}
					}
				}

				// Bond release is CHAIN-DRIVEN: when this batch's confirmations
				// push the chain past a withdrawable epoch, the stake record is
				// released inside the same batch — at the same chain position on
				// every node. A wall-clock-driven release would free the bond at
				// different local times on different nodes, and bond-spend
				// validation reads this table (validation divergence).
				if (!beacons.isEmpty()) {
					long batchChainEpoch = (Long) beacons.get(beacons.size() - 1)[0]
							/ networkParameters.getSlotsPerEpoch();
					Block lastBeacon = ((BlockWrap) beacons.get(beacons.size() - 1)[1]).getBlock();
					try {
						stakeService.processWithdrawalsForConfirmingBeacon(batchChainEpoch, lastBeacon, blockStore);
					} catch (Exception e) {
						// Idempotent — re-executed by the next confirm batch.
						log.warn("Withdrawal processing failed at chain epoch {}: {}",
								batchChainEpoch, e.getMessage());
					}
				}
			}

			// C3: the chain lock is fenced at commit; a lost lease rolls the
			// whole confirmation back instead of letting a stale owner write.
			// The row lock is held to the commit (FOR UPDATE).
			assertChainLockStillHeldInTransaction(blockStore, CHAIN_LOCK_ID);
			blockStore.commitDatabaseBatchWrite();

			// Chain-driven finality AFTER commit: checkpoint justified/finalized
			// flags flip in memory only now, so an aborted batch can never leave
			// phantom in-memory finality that the reorg guard would enforce.
			// Evaluating at a confirmed chain position makes the evaluation point
			// identical on every node (wall-clock epoch ticks are only a
			// backstop); finalizeCheckpoint is idempotent and monotone, and a
			// failure here must not fail the (already committed) batch — it is
			// re-evaluated at the next confirmed beacon.
			net.bigtai.server.service.CasperService casper = casperServiceProvider.getIfAvailable();
			if (casper != null) {
				for (Long e : finalityEpochs) {
					try {
						casper.finalizeCheckpoint(e, blockStore);
					} catch (Exception ex) {
						log.warn("Checkpoint finalization failed for epoch {}: {}", e, ex.getMessage());
					}
				}
			}
		} catch (Exception e) {
			blockStore.abortDatabaseBatchWrite();
			throw e;
		} finally {
			blockStore.defaultDatabaseBatchWrite();
		}
	}

	/**
	 * C2 (review: consensus critic): the epoch axis of confirmed chain state
	 * (inactivity leak, validator snapshot, finality) is the CHAIN epoch
	 * derived from each beacon's reward chainlength. The beacon's wall-clock
	 * slot epoch is a different, ~10^5x larger axis: feeding it to
	 * {@code applyInactivityLeak} persisted owner_/base_/pending_&lt;wallEpoch&gt;
	 * rows, and feeding it to {@code finalizeCheckpoint} no-op'd against every
	 * chain checkpoint. Derive the just-closed boundary epoch from the reward
	 * position instead, matching
	 * {@code PosTransitionService.applyChainOrderedTransitions}
	 * (chainlength / slotsPerEpoch - 1) and {@code SlotService.currentChainEpoch}.
	 *
	 * <p>Beacons are processed in ascending reward-chainlength order so the
	 * first beacon of the following epoch freezes the boundary deterministically
	 * and each closed epoch applies its leak exactly once in this batch. Returns
	 * the chain epochs to re-evaluate for finality after the confirm commit.
	 */
	static java.util.Set<Long> applyConfirmedBeaconChainState(List<Object[]> chainBeacons,
			long slotsPerEpoch, net.bigtai.server.service.CasperService casperLeak,
			BlockStoreInterface blockStore)
			throws BlockStoreException {
		java.util.Set<Long> finalityEpochs = new java.util.TreeSet<>();
		if (chainBeacons == null || chainBeacons.isEmpty() || slotsPerEpoch <= 0) {
			return finalityEpochs;
		}
		List<Object[]> ordered = new ArrayList<>(chainBeacons);
		ordered.sort(Comparator.comparingLong(o -> (Long) o[0]));
		java.util.Set<Long> leakEpochsThisBatch = new java.util.HashSet<>();
		for (Object[] entry : ordered) {
			long beaconChainlength = (Long) entry[0];
			Block blk = ((BlockWrap) entry[1]).getBlock();
			if (beaconChainlength < 0) {
				continue;
			}
			long chainEpoch = beaconChainlength / slotsPerEpoch;
			long boundaryEpoch = chainEpoch - 1;
			if (boundaryEpoch >= 0) {
				// Proposer selection two epochs later reads this immutable
				// snapshot instead of each node's live local set. C2 follow-up:
				// the 3-arg overload passed a null boundary beacon, which made
				// the 5-arg writer return early (a silent no-op). Use the same
				// boundary-keyed row the live writer
				// (ServiceVerifyReward.processConfirmedPosState) and the reader
				// (RandaoService.boundaryHashForSnapshot + SlotService
				// .getValidatorSnapshot) resolve. The KEY epoch is the beacon's
				// slot election epoch - 1 (writer/reader contract); the ACTIVE
				// SET query is the boundary beacon's CHAIN epoch, so an
				// activation-delay deposit can never enter the frozen set.
				Long slotEpoch = beaconSlotEpoch(blk, slotsPerEpoch);
				if (slotEpoch != null && slotEpoch > 0) {
					net.bigtai.server.service.SlotService.snapshotValidatorsForEpoch(
							slotEpoch - 1, blk.getHash(), blockStore, slotsPerEpoch, chainEpoch);
				}
				// Real inactivity leak: applied at the epoch boundary (keyed to
				// this beacon) when finality is stalled, so the balance bleed is
				// a deterministic chain function and is reverted on unconfirm.
				// One canonical application per closed epoch in this batch;
				// applyInactivityLeak normalizes the anchor to the canonical
				// crossing beacon and is idempotent per epoch across batches.
				if (casperLeak != null && leakEpochsThisBatch.add(boundaryEpoch)) {
					// Medium (2026-12-23 review): normalize the anchor to the
					// canonical epoch-crossing beacon BEFORE handing it to the
					// leak, exactly like PosTransitionService's chain-ordered
					// path. Passing the earliest beacon this batch happened to
					// contain made a custom/extension CasperService apply the
					// leak from a different ancestry view than the live path.
					Block leakAnchor = casperLeak.canonicalLeakBoundary(boundaryEpoch, blk, blockStore);
					casperLeak.applyInactivityLeak(boundaryEpoch,
							leakAnchor != null ? leakAnchor : blk, blockStore);
				}
			}
			// Chain-driven finality is evaluated AFTER the commit (see above):
			// the two most recently completed chain epochs have complete votes.
			// Only collect the epochs here.
			for (long e = Math.max(0, chainEpoch - 2); e < chainEpoch; e++) {
				finalityEpochs.add(e);
			}
		}
		return finalityEpochs;
	}

	/**
	 * The beacon's slot election epoch ({@code SlotData.slot / slotsPerEpoch}),
	 * or null when the block carries no signed SlotData. The election snapshot
	 * writer and reader both key their boundary rows by this domain; using
	 * {@code null} keeps the writer from inventing a key for a block that the
	 * live writer would also skip.
	 */
	private static Long beaconSlotEpoch(Block block, long slotsPerEpoch) {
		if (block == null || slotsPerEpoch <= 0) {
			return null;
		}
		try {
			net.bigtai.core.SlotData sd = net.bigtai.core.SlotDataCodec.of(block);
			if (sd == null || sd.getSlot() < 0) {
				return null;
			}
			return sd.getSlot() / slotsPerEpoch;
		} catch (Exception e) {
			return null;
		}
	}

	/**
	 * C-10: the CHAIN epoch of a beacon being unconfirmed, used to invalidate
	 * cached checkpoints. Checkpoints are keyed by reward position /
	 * slotsPerEpoch; the beacon's wall-clock slot is a different (and ~10^5×
	 * larger) axis, so subtracting from it invalidated nothing.
	 */
	static long checkpointEpochOfUnconfirmedBeacon(Block beacon, BlockStoreInterface store,
			long slotsPerEpoch) {
		long position = net.bigtai.server.service.StakeService.chainPositionOf(beacon, store);
		return net.bigtai.server.service.StakeService.chainEpochOfChainlength(position, slotsPerEpoch);
	}

	/**
	 * @deprecated UNREACHABLE in production — see
	 *             {@link #updateUnConfirmedDo}. The live unwind is
	 *             {@code ServiceVerifyReward.unconfirmBlocks}.
	 */
	@Deprecated
	public void unconfirmDo(BlockStoreInterface blockStore, long cutoffHeight, long maxHeight)
			throws BlockStoreException {
		updateChainlengthConflicts(blockStore, cutoffHeight, maxHeight);
		ServiceBaseConnect serviceBase = newConnector();
		try {
			blockStore.beginDatabaseBatchWrite();

			// Unconfirm anything not confirmed by chainlength
			List<Sha256Hash> wipeBlocks = blockStore.blocksNotChainlengthFromHeigth(cutoffHeight);

			HashSet<BlockWrap> blocksToUnconfirm = new HashSet<>();

			for (Sha256Hash b : wipeBlocks) {
				BlockWrap block = serviceBase.getBlockWrap(b, blockStore);
				if (checkChainHeadExecution(block.getBlock(), serviceBase, blockStore)) {
					blocksToUnconfirm.add(block);
				}
			}

			serviceBase.unconfirmBlocksSorted(blockStore, blocksToUnconfirm, new HashSet<>(), true);

			// Reorg revert of chain-derived state (stake deposits, slashing)
			// for blocks that were unconfirmed.
			net.bigtai.server.service.StakeService stakeService = stakeServiceProvider.getIfAvailable();
			if (stakeService != null) {
				for (BlockWrap b : blocksToUnconfirm) {
					Block blk = b.getBlock();
					try {
						if (blk.getBlockType() == BlockType.BLOCKTYPE_STAKE) {
							stakeService.revertStakeBlock(blk, blockStore);
						} else if (blk.getBlockType() == BlockType.BLOCKTYPE_SLASHING) {
							stakeService.revertSlashingBlock(blk, blockStore);
						} else if (blk.getBlockType() == BlockType.BLOCKTYPE_EXIT) {
							stakeService.revertExitBlock(blk, blockStore);
						} else if (blk.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
							// A beacon being unconfirmed recomputes the
							// withdrawable epoch of any SLASHING/EXIT block it
							// referenced from the remaining confirmed chain, so a
							// stale value from this beacon is never left behind to
							// become permanent.
							resetReferencedWithdrawables(stakeService, blk, blockStore);
							// Revert the real inactivity leak this boundary beacon
							// applied (restore pre-leak balances).
							net.bigtai.server.service.CasperService casperLeak =
									casperServiceProvider.getIfAvailable();
							if (casperLeak != null) {
								casperLeak.revertInactivityLeak(blk, blockStore);
							}
						}
					} catch (net.bigtai.server.data.TransientCheckException e) {
						// H2 (2026-12-09 review): a transient revert failure is
						// not "nothing to undo". Abort the unconfirm batch so its
						// transaction rolls back instead of committing a half-
						// reverted leak.
						throw e;
					} catch (Exception e) {
						// S2 (2026-12-17 review): abort the unconfirm batch instead
						// of committing a half-reverted state and skipping recovery.
						throw new net.bigtai.server.data.TransientCheckException(
								"Failed to revert chain-derived state for block "
										+ blk.getHashAsString(), e);
					}
				}
			}

		// Casper: invalidate cached/persisted checkpoints at/above the epoch of
		// each unconfirmed beacon so they re-derive from the reorged chain (a
		// checkpoint cached once must not pin a now-reverted boundary hash).
		net.bigtai.server.service.CasperService casper = casperServiceProvider.getIfAvailable();
		if (casper != null) {
			for (BlockWrap b : blocksToUnconfirm) {
				Block blk = b.getBlock();
				if (blk.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
					// C-10 (2026-12-04 review): checkpoints are keyed by the
					// CHAIN epoch (reward position / slotsPerEpoch), not by the
					// wall-clock slot epoch. Using getEpochForSlot() invalidated
					// "from epoch ~3.1M" on a chain whose checkpoints sit at
					// epoch ~4 — a no-op, leaving a reorged checkpoint cached
					// forever.
					casper.invalidateCheckpointsFrom(
							checkpointEpochOfUnconfirmedBeacon(blk, blockStore,
									networkParameters.getSlotsPerEpoch()),
							blockStore);
				}
			}
		}

		blockStore.commitDatabaseBatchWrite();
		// A reorg unwind invalidates every authenticated snapshot root computed
		// above it. This legacy entry point is rarely used, so invalidate the
		// shared root cache conservatively after the batch commits.
		net.bigtai.store.SnapshotRootCache.shared().invalidateAll();
		} catch (Exception e) {
			blockStore.abortDatabaseBatchWrite();
			throw e;
		} finally {
			blockStore.defaultDatabaseBatchWrite();
		}
	}

	/**
	 * When a beacon is unconfirmed, the withdrawable epoch of every SLASHING/EXIT
	 * block it referenced is recomputed from the remaining confirmed reward chain:
	 * if another still-confirmed beacon references the block, its epoch is
	 * re-derived from that beacon; otherwise the epoch is reset to pending (-1).
	 * This ensures a stale value from an unconfirmed beacon can never become
	 * permanent, and that a block which remains confirmed is never left pending
	 * by the reorg.
	 */
	private void resetReferencedWithdrawables(net.bigtai.server.service.StakeService stakeService, Block beacon,
			BlockStoreInterface blockStore) throws Exception {
		if (beacon.getTransactions().isEmpty()) {
			return;
		}
		net.bigtai.core.RewardInfo ri;
		try {
			ri = new net.bigtai.core.RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
		} catch (Exception e) {
			return;
		}
		if (ri == null || ri.getBlocks() == null) {
			return;
		}
		for (Sha256Hash referenced : net.bigtai.server.service.base.ReferenceVerdicts
				.acceptedReferencesOnBranch(blockStore, beacon.getHash(), ri.getBlocks())) {
			Block refBlock = blockStore.get(referenced);
			if (refBlock == null) {
				continue;
			}
			if (refBlock.getBlockType() != BlockType.BLOCKTYPE_SLASHING
					&& refBlock.getBlockType() != BlockType.BLOCKTYPE_EXIT) {
				continue;
			}
			// The unconfirmed beacon is already removed from the confirmed
			// reward chain by unconfirmBlocksSorted, so the scan below only
			// finds beacons that are still confirmed and still reference this
			// block. If none is found within the bounded scan, only fall back to
			// pending when the block is itself no longer confirmed — a block that
			// remains on the confirmed chain keeps its (confirmation-derived)
			// withdrawable; the confirm-time overwrite heals any genuinely stale
			// value on re-confirmation, and a deep referencing beacon beyond the
			// scan bound can never wrongly strand a confirmed block.
			Block stillConfirmedBeacon = findConfirmingBeaconFromStore(referenced, blockStore);
			if (stillConfirmedBeacon != null) {
				long chainlength = net.bigtai.server.service.StakeService.chainPositionOf(
						stillConfirmedBeacon, blockStore);
				long position = chainlength > 0 ? chainlength - 1 : 0L;
				long stillConfirmedEpoch = position / networkParameters.getSlotsPerEpoch();
				if (refBlock.getBlockType() == BlockType.BLOCKTYPE_SLASHING) {
					stakeService.applySlashingConfirmed(refBlock, stillConfirmedEpoch, blockStore,
							stillConfirmedBeacon.getHash(), position);
				} else {
					stakeService.applyExitConfirmed(refBlock, stillConfirmedEpoch,
							stillConfirmedBeacon, position, blockStore);
				}
			} else {
				if (!net.bigtai.server.service.CanonicalConfirmation
						.isBlockConfirmedOnCanonicalBranch(referenced, blockStore)) {
					stakeService.clearWithdrawableForBlock(refBlock, blockStore);
				}
			}
		}
	}

	/**
	 * Scans the confirmed reward chain (bounded by CHAINLENGTH_CUTOFF) for a
	 * beacon whose RewardInfo.blocks references {@code target}, returning its
	 * chain epoch, or null if none is found. The scan walks from the tip, so the
	 * highest (most recent) confirming beacon wins. A null result means "no
	 * still-confirmed referencing beacon within the window" — callers must not
	 * treat it as proof of staleness (see resetReferencedWithdrawables).
	 */
	private Block findConfirmingBeaconFromStore(Sha256Hash target, BlockStoreInterface blockStore) {
		try {
			TXReward tip = blockStore.getMaxConfirmedReward();
			if (tip == null) {
				return null;
			}
			Sha256Hash cursor = tip.getBlockHash();
			java.util.Set<Sha256Hash> visited = new java.util.HashSet<>();
			int count = 0;
			while (cursor != null && visited.add(cursor) && count < NetworkParameters.CHAINLENGTH_CUTOFF) {
				count++;
				Block beacon = blockStore.get(cursor);
				if (beacon == null) {
					return null;
				}
				if (beacon.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
					return null;
				}
				if (beacon.getBlockType() != BlockType.BLOCKTYPE_BEACON || beacon.getTransactions().isEmpty()) {
					return null;
				}
				net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
						.parseChecked(beacon.getTransactions().get(0).getData());
				if (ri != null && ri.getBlocks() != null && ri.getBlocks().contains(target)
						&& net.bigtai.server.service.base.ReferenceVerdicts
								.acceptedReferencesOnBranch(blockStore, cursor, ri.getBlocks())
								.contains(target)) {
					return beacon;
				}
				cursor = ri != null ? ri.getPrevRewardHash() : null;
			}
		} catch (Exception e) {
			log.warn("Failed to find confirming beacon for {}: {}", target, e.getMessage());
		}
		return null;
	}

	/** The SlotData transaction of a beacon, or null if it carries none. */
	private net.bigtai.core.SlotData slotDataOf(Block blk) {
		try {
			for (Transaction tx : blk.getTransactions()) {
				if (net.bigtai.core.SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
					return net.bigtai.core.SlotDataCodec.decode(tx);
				}
			}
		} catch (Exception e) {
			log.warn("Failed to parse SlotData for beacon {}: {}", blk.getHashAsString(), e.getMessage());
		}
		return null;
	}

	public boolean checkChainHeadExecution(Block block, ServiceBaseConnect serviceBase, BlockStoreInterface store)
			throws BlockStoreException {
		switch (block.getBlockType()) {
		default:
			return true;
		}

	}

	/*
	 * set the execute as obsolete as solid to the chained
	 */
	public void updateChainHeadExecutionObsolete(Block block, ServiceBaseConnect serviceBase, BlockStoreInterface store)
			throws BlockStoreException {
	}

	public void updateChainlengthConflicts(BlockStoreInterface blockStore, long cutoffHeight, long maxHeight)
			throws BlockStoreException {

		ServiceBaseConnect serviceBase = newConnector();
		try {
			blockStore.beginDatabaseBatchWrite();
			// First remove any blocks that should no longer be in the chainlength
			// HashSet<BlockEvaluation> blocksToRemove = blockStore.getBlocksToUnconfirm();

			// Unconfirm anything not confirmed by chainlength
			List<Sha256Hash> wipeBlocks = blockStore.blocksNotChainlengthFromHeigth(cutoffHeight);

			HashSet<BlockWrap> blocksToUnconfirm = new HashSet<>();

			for (Sha256Hash b : wipeBlocks) {
				BlockWrap re = serviceBase.getBlockWrap(b, blockStore);
				updateChainHeadExecutionObsolete(re.getBlock(), serviceBase, blockStore);
				blocksToUnconfirm.add(re);
			}
			serviceBase.updateChainlengthConflicts(blocksToUnconfirm, blockStore);
			blockStore.commitDatabaseBatchWrite();
		} catch (Exception e) {
			blockStore.abortDatabaseBatchWrite();
			throw e;
		} finally {
			blockStore.defaultDatabaseBatchWrite();
		}
	}

	public void updateConfirmed() throws BlockStoreException {
		String LOCKID = CHAIN_LOCK_ID;
		long LockTime = CHAIN_LOCK_LEASE_MS;
		BlockStoreInterface store = storeService.getStore();
		boolean acquired = false;
		try {
			LockObject lock = store.selectLockobject(LOCKID);
			if (lock != null && lock.getLocktime() >= System.currentTimeMillis() - LockTime
					&& lock.getLocktime() < System.currentTimeMillis() - 2000) {
				log.info("updateConfirmed running start = {}", Utils.dateTimeFormat(lock.getLocktime()));
			}
			acquired = acquireChainLockToken(store, LOCKID, LockTime, chainLockHeartbeat()) >= 0;
			if (acquired) {
				Stopwatch watch = Stopwatch.createStarted();
				confirmDo(store);
				if (watch.elapsed(TimeUnit.MILLISECONDS) > 1000) {
					log.info("updateConfirmedDo time {} ms.", watch.elapsed(TimeUnit.MILLISECONDS));
				}
				cleanUp(store);
				if (watch.elapsed(TimeUnit.MILLISECONDS) > 1000) {
					log.info("cleanUp time {} ms.", watch.elapsed(TimeUnit.MILLISECONDS));
				}
				watch.stop();
			}
		} catch (Exception e) {
			log.info(" ", e);
			throw e;
		} finally {
			if (acquired) {
				releaseChainLock(store, LOCKID);
			}
			if (store != null) {
				store.close();
			}
		}
	}

	public void cleanUp(BlockStoreInterface store) throws BlockStoreException {
		cleanUpDo(null, store);
	}

	/**
	 * R7/R15: history cleanup is bounded by the finalized checkpoint's reward
	 * chainlength minus the keep window, never by the confirmed tip. The legacy
	 * {@code maxConfirmedReward} parameter is retained for signature
	 * compatibility and is not used as the bound.
	 */
	public void cleanUpDo(TXReward maxConfirmedReward, BlockStoreInterface store) throws BlockStoreException {
		if (store == null) {
			return;
		}
		if (casperServiceProvider == null) {
			return;
		}
		net.bigtai.server.service.CasperService casper = casperServiceProvider.getIfAvailable();
		if (casper == null) {
			return;
		}
		long snapshotEraId = snapshotRuntimeSettings != null
				? snapshotRuntimeSettings.getEraId() : 0L;
		NetworkParameters params;
		long slotsPerEpoch;
		try {
			params = networkParameters != null ? networkParameters : store.getParams();
			slotsPerEpoch = params != null ? params.getSlotsPerEpoch() : 0L;
		} catch (net.bigtai.server.data.TransientCheckException deferred) {
			log.warn("R20 window cleanup deferred: {}", deferred.getMessage());
			return;
		}
		net.bigtai.server.service.CasperService.Checkpoint finalized;
		try {
			finalized = casper.getLastFinalizedCheckpoint(store, params, slotsPerEpoch,
					snapshotEraId);
		} catch (net.bigtai.server.data.TransientCheckException deferred) {
			log.warn("R20 window cleanup deferred: {}", deferred.getMessage());
			return;
		}
		if (finalized == null || finalized.getBlockHash() == null) {
			return;
		}
		long finalizedChainLength = store.getRewardChainLength(finalized.getBlockHash());
		if (finalizedChainLength <= 0) {
			return;
		}
		long keep = BlockPruneService.requiredKeepChainLength(networkParameters);
		long maxRewardblock = finalizedChainLength - keep;
		if (maxRewardblock <= 0) {
			return;
		}
		Block finalizedBlock = store.get(finalized.getBlockHash());
		long beforeTime = finalizedBlock == null ? 0L : finalizedBlock.getTimeSeconds();
		store.prunedClosedOrders(beforeTime, maxRewardblock);
		// max keep 500 blockchain as spendblock number
		// log.info(" prunedHistoryUTXO until reward block " + "" + rewardblock);
		store.prunedHistoryUTXO(maxRewardblock);
		// store.prunedPriceTicker(rewardblock.getTimeSeconds() - 30 *
		// DaySeconds);
		// R20/B23 + B16: after the spent-output/order cleanup has used the old
		// header rows it resolves spender chainlengths from, remove the
		// pre-window brfact rows (only under a covering fold/floor) and then
		// the pre-window blocks/txreward rows (only under a verified durable
		// HeaderChainAnchor). Bounded, idempotent, resumable per pass.
		if (slotsPerEpoch > 0) {
			try {
				net.bigtai.server.service.HistoryWindowPruner.Result windowResult =
						net.bigtai.server.service.HistoryWindowPruner.pruneFinalizedWindow(store,
								finalized.getBlockHash(), finalizedChainLength, slotsPerEpoch,
								snapshotEraId);
				if (windowResult.deferred()) {
					log.info("R20 window cleanup deferred: {}", windowResult.reason());
				}
			} catch (net.bigtai.server.data.TransientCheckException deferred) {
				log.warn("R20 window cleanup deferred: {}", deferred.getMessage());
			}
		}

	}

	/*
	 * run timeboxed updateConfirmed, there is no transaction here. Timeout will
	 * cancel the rest of update confirm and can be update from next run
	 */
	private void updateConfirmedTimeBoxed() {

		ExecutorService executor = Executors.newSingleThreadExecutor();
		@SuppressWarnings({ "unchecked", "rawtypes" })
		final Future<String> handler = executor.submit((Callable) () -> {
			updateConfirmed();
			return "";
		});
		try {
			handler.get(3000L, TimeUnit.MILLISECONDS);
		} catch (TimeoutException e) {
			log.info("Timeout cancel updateConfirmed ");
			handler.cancel(true);
		} catch (Exception e) {
			// ignore
			log.info("updateConfirmed", e);
		} finally {
			executor.shutdownNow();
		}

	}

}
