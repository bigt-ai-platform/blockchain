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
	 * Rotating start index into the reconcile seed list so a work-budgeted
	 * pass still covers every divergent seed over successive intervals.
	 */
	private volatile int reconcileSeedOffset = 0;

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
			}
			action.run();
			if (ownBatch) {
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

		public ReorgAbortedException(Sha256Hash rejected) {
			super("reorg reconnect failed after unwinding the old branch");
			this.rejected = rejected;
		}

		public Sha256Hash rejected() {
			return rejected;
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
			runInOwnedBatch(store, () -> {
				outcome[0] = verifier.handleNewBestChainAttempt(candidate, store, prewarmWorkerStores, true);
				if (outcome[0] != null && outcome[0].reconnectFailed()) {
					throw new ReorgAbortedException(outcome[0].rejected());
				}
			});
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
	private void maybeReconcileParallelBranches(BlockStoreInterface store) {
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
		ServiceBaseConnect serviceBase = new ServiceBaseConnect(serverConfiguration, networkParameters,
				cacheBlockService, jsonmapper);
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
			Sha256Hash localGenesis = UtilGeneseBlock.createGenesis(networkParameters).getHash();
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
	/** A chain lock older than this is stale and may be replaced. */
	public static final long CHAIN_LOCK_TIME_MS = 1_000_000L;

	/**
	 * Chain locks held by THIS thread. The persisted row is not reentrant, but
	 * the initial-sync driver holds it for its whole body and calls
	 * {@link #updateChain()} (which takes it again) inside; without this the
	 * nested pass would silently skip and the cold node would never connect.
	 *
	 * <p>Each entry also carries the OWNER TOKEN written to the row (the lease
	 * timestamp). Release only deletes a row whose token still matches, so an
	 * operation whose lease was reaped and replaced by another owner can never
	 * delete the new owner's lock.
	 */
	private static final ThreadLocal<java.util.Map<String, HeldChainLock>> HELD_CHAIN_LOCKS =
			ThreadLocal.withInitial(java.util.HashMap::new);

	/**
	 * R4 follow-up (2026-12-06): the lease token is process-wide so a renewal
	 * can run on the sync worker thread that did not acquire the lock (the init
	 * body and its page loop are not guaranteed to be the same thread). The
	 * ThreadLocal above still decides reentrancy per thread; this map only
	 * answers "what token does this node currently own for this lock?".
	 */
	private static final java.util.concurrent.ConcurrentHashMap<String, Long> CHAIN_LOCK_TOKENS =
			new java.util.concurrent.ConcurrentHashMap<>();

	private static final class HeldChainLock {
		long token;
		int depth;

		HeldChainLock(long token) {
			this.token = token;
			this.depth = 1;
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
		java.util.Map<String, HeldChainLock> held = HELD_CHAIN_LOCKS.get();
		HeldChainLock current = held.get(lockId);
		if (current != null) {
			current.depth++;
			return current.token;
		}
		LockObject lock = store.selectLockobject(lockId);
		long now = System.currentTimeMillis();
		if (lock == null) {
			try {
				store.insertLockobject(new LockObject(lockId, now));
				held.put(lockId, new HeldChainLock(now));
				CHAIN_LOCK_TOKENS.put(lockId, now);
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
					held.put(lockId, new HeldChainLock(token));
					CHAIN_LOCK_TOKENS.put(lockId, token);
					return token;
				} catch (UnsupportedOperationException unsupported) {
					// Non-CAS store (test fake): fall through to the legacy path.
				}
			}
			store.deleteLockobject(lockId);
			store.insertLockobject(new LockObject(lockId, token));
			held.put(lockId, new HeldChainLock(token));
			CHAIN_LOCK_TOKENS.put(lockId, token);
			return token;
		}
		return -1L;
	}

	/**
	 * R4 (2026-12-04 review): renews the lease this thread holds. A long
	 * initial sync (hours) runs inside one lock acquisition; without renewal
	 * the row ages past {@link #CHAIN_LOCK_TIME_MS} and a second driver takes
	 * it while the first is still connecting. Returns false when the lease was
	 * lost (this caller must stop).
	 */
	public static boolean renewChainLock(BlockStoreInterface store, String lockId) throws BlockStoreException {
		Long owned = CHAIN_LOCK_TOKENS.get(lockId);
		if (owned == null) {
			return false;
		}
		long token = owned;
		long next = System.currentTimeMillis();
		if (next == token) {
			next++;
		}
		try {
			if (!store.updateLockobject(lockId, token, next)) {
				return false;
			}
		} catch (UnsupportedOperationException unsupported) {
			// Non-CAS store: read-compare-write. Test-only path; the DB store
			// always takes the CAS branch.
			LockObject row = store.selectLockobject(lockId);
			if (row == null || row.getLocktime() == null || row.getLocktime() != token) {
				return false;
			}
			store.deleteLockobject(lockId);
			store.insertLockobject(new LockObject(lockId, next));
		}
		CHAIN_LOCK_TOKENS.put(lockId, next);
		HeldChainLock current = HELD_CHAIN_LOCKS.get().get(lockId);
		if (current != null) {
			current.token = next;
		}
		return true;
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
		// R4: the persisted token advances on renewal, so the DB compare must
		// use the CURRENT held token, not the value captured at acquisition.
		long ownedToken = current.token;
		if (current.depth > 1) {
			current.depth--;
			return true;
		}
		held.remove(lockId);
		CHAIN_LOCK_TOKENS.remove(lockId, ownedToken);
		if (store == null) {
			return true;
		}
		try {
			LockObject row = store.selectLockobject(lockId);
			if (row != null && row.getLocktime() != null && row.getLocktime().longValue() == ownedToken) {
				store.deleteLockobject(lockId);
			} else if (row != null) {
				// Our lease was reaped and another owner wrote a new one. Leave
				// it alone; deleting it would release a lock we no longer own.
				log.warn("chain lock '{}' was re-acquired by another owner; this release is a no-op",
						lockId);
			}
		} catch (Exception e) {
			log.warn("chain lock release failed: {}", e.getMessage());
		}
		return true;
	}

	/** Release using the token held by this thread, if any. */
	static void releaseChainLock(BlockStoreInterface store, String lockId) {
		HeldChainLock current = HELD_CHAIN_LOCKS.get().get(lockId);
		if (current != null) {
			releaseChainLock(store, lockId, current.token);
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
		long token = acquireChainLockToken(store, lockId, lockTimeMs);
		if (token < 0) {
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

	public void updateChainConnected() throws BlockStoreException {
		String LOCKID = CHAIN_LOCK_ID;
		long LockTime = CHAIN_LOCK_TIME_MS;
		BlockStoreInterface store = storeService.getStore();
		try {
			runWithChainLock(store, LOCKID, LockTime, () -> {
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

	private void saveChainBlockQueue(Block block, BlockStoreInterface store, boolean orphan)
			throws BlockStoreException {
		// save the block
		try {
			store.beginDatabaseBatchWrite();
			ChainBlockQueue chainBlockQueue = new ChainBlockQueue(block.getHash().getBytes(),
					block.unsafeBitcoinSerialize(), block.getLastMiningRewardBlock(), orphan,
					block.getTimeSeconds());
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
		cbs.addAll(store.selectChainblockqueueUnrewarded(false, Math.max(1, limit - cbs.size()), tip, true));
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
							new ServiceBaseCheck(serverConfiguration, networkParameters, cacheBlockService,
									jsonmapper).prewarmBeaconCrypto(windowBeacons, prewarmStores);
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
					Block stale = networkParameters.getDefaultSerializer()
							.makeBlock(chainBlockQueue.getBlock());
					long tipChainlength = maxConfirmedReward.getChainLength();
					long staleChainlength = stale.getLastMiningRewardBlock();
					if (staleChainlength >= 0
							&& staleChainlength < tipChainlength - NetworkParameters.CHAINLENGTH_CUTOFF) {
						archiveQueueBytes(chainBlockQueue, store);
						deleteChainQueue(chainBlockQueue, store);
						evictedStale++;
						log.info("chain-connect evicted stale parallel beacon {} (cl={} < tip {} - {})",
								stale.getHash(), staleChainlength, tipChainlength,
								NetworkParameters.CHAINLENGTH_CUTOFF);
						continue;
					}
					deferred++;
					if (deferred <= 3) {
						log.info("chain-connect deferral sample {}: {}", Sha256Hash.wrap(chainBlockQueue.getHash()),
								e.getMessage());
					}
				} catch (Exception e) {
					// ONE bad beacon must NEVER abort the whole connect pass.
					// A single queue entry whose referenced blocks were purged or
					// fall below the cutoff (e.g. a wrapped
					// "checkRewardReferencedBlocks not completed") is re-delivered
					// by the gossip/kafka stream every cycle; rethrowing here made
					// every pass die before confirming the valid beacons and
					// livelocked the chain (observed: prod frozen for minutes on
					// both 0.6.9 and, once the bad entry existed, 0.6.6). The
					// batch was aborted inside saveChainConnected; archive the
					// bytes so they are never lost, drop the row, and continue.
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

	private void saveChainConnected(Block block, BlockStoreInterface store)
			throws VerificationException, BlockStoreException {
		try {
			store.beginDatabaseBatchWrite();
			long phaseStart = System.currentTimeMillis();

			// Check the block is formally valid
			block.verifyHeader();
			block.verifyTransactions();
			long verifyMs = System.currentTimeMillis() - phaseStart;

			// Solidify referenced blocks
			RewardInfo currRewardInfo = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());

			// Solidify referenced blocks
			try {
				new ServiceBaseConnect(serverConfiguration, networkParameters, cacheBlockService, jsonmapper)
						.solidifyBlocks(currRewardInfo, store);
			} catch (MissingDependencyException e) {
				// Propagate so the queue wrapper keeps this beacon for retry once
				// the missing referenced blocks have synced.
				throw e;
			}
			long solidifyMs = System.currentTimeMillis() - phaseStart - verifyMs;
			SolidityState solidityState = new ServiceBaseCheck(serverConfiguration, networkParameters,
					cacheBlockService, jsonmapper).checkChainSolidity(block, true, store);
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
						Block depBlock = new ServiceBaseConnect(serverConfiguration, networkParameters,
								cacheBlockService, jsonmapper).getBlock(dep, store);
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
			if (solidityState.isFailState() || solidityState.getState() == State.MissingPredecessor) {
				log.debug("Block isFailState. remove it from ChainBlockQueue.{}", block);
				return;
			}
			long connectStart = System.currentTimeMillis();
			ServiceVerifyReward.ReorgOutcome adoption = connectRewardBlock(block, solidityState, store);
			long connectRewardMs = System.currentTimeMillis() - connectStart;
			store.commitDatabaseBatchWrite();
			if (adoption != null) {
				// Mempool re-admission of the abandoned branch's transactions is
				// deferred until the adoption is durable.
				adoption.settle();
			}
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
			throw reorgFailureForConnect(e, ghostServiceProvider.getIfAvailable());
		} catch (Exception e) {
			store.abortDatabaseBatchWrite();
			cacheBlockService.evictBlock(block, store);
			throw e;
		} finally {

			store.defaultDatabaseBatchWrite();
		}
	}

	private void deleteChainQueue(ChainBlockQueue chainBlockQueue, BlockStoreInterface store)
			throws BlockStoreException {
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
			if (!store.existBlock(h)) {
				store.put(networkParameters.getDefaultSerializer().makeBlock(chainBlockQueue.getBlock()));
				log.info("archived queue-only block {} before delete", h);
			}
		} catch (Exception e) {
			log.debug("archive before queue delete failed: {}", e.getMessage());
		}
		deleteChainQueue(chainBlockQueue, store);
	}

	/** Preserves a queue entry's bytes without deleting the row. */
	private void archiveQueueBytes(ChainBlockQueue chainBlockQueue, BlockStoreInterface store) {
		try {
			Sha256Hash h = Sha256Hash.wrap(chainBlockQueue.getHash());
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
		// allow non chain block predecessors not solid
		SolidityState solidityState = new SolidityState(State.Success, null, false);
		try {
			solidityState = new ServiceBaseCheck(serverConfiguration, networkParameters, cacheBlockService, jsonmapper)
					.checkSolidity(block, !allowUnsolid, blockStore, allowMissingPredecessor, batch);
		} catch (Exception e) {
			if (crosstangle || !allowUnsolid)
				throw e;
		}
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
			connect(block, solidityState, blockStore);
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
			cacheBlockService.markTxValidated(block.getHash());
		}

		return true;
	}

	private ServiceVerifyReward.ReorgOutcome connectRewardBlock(final Block block, SolidityState solidityState,
			BlockStoreInterface store) throws BlockStoreException, VerificationException {

		if (solidityState.isFailState()) {
			connect(block, solidityState, store);
			return null;
		}
		Block head = store.get(cacheBlockService.getMaxConfirmedReward(store).getBlockHash());
		ServiceVerifyReward serviceVerifyReward = new ServiceVerifyReward(serverConfiguration, networkParameters,
				cacheBlockService, jsonmapper, mempoolService);
		serviceVerifyReward.setSolidifyStoreSupplier(() -> {
			try { return storeService.getStore(); } catch (Exception e) { return null; }
		});
		serviceVerifyReward.setCasperServiceProvider(casperServiceProvider);
		serviceVerifyReward.setSlotServiceProvider(slotServiceProvider);
		serviceVerifyReward.setStakeServiceProvider(stakeServiceProvider);
		long cbStart = System.currentTimeMillis();
		RewardInfo rewardInfo = serviceVerifyReward.getRewardInfo(block);
		if (rewardInfo.getPrevRewardHash().equals(head.getHash())) {
			connect(block, solidityState, store);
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
			connect(block, solidityState, store);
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
			long tipCl = cacheBlockService.getMaxConfirmedReward(store).getChainLength();
			boolean shorterBranch = incomingCl >= 0 && incomingCl < tipCl;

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
							boolean forward = ghost.shouldAdoptBranch(store, head.getHash(),
									block.getHash(), totalValidators);
							boolean reverse = ghost.shouldAdoptBranch(store, block.getHash(),
									head.getHash(), totalValidators);
							haveNewBestChain = symmetricPreference(forward, reverse, block.getHash(),
									head.getHash());
						}
					}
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
								.forkOrderLengthLead();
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
			boolean orderChain = networkParameters != null && networkParameters.orderSettlementChain();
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
						// The chosen winner failed reward verification and can never
						// connect. Quarantine it so GHOST stops selecting it and a
						// valid sibling can be adopted instead of looping forever.
						net.bigtai.server.service.GhostService ghost = ghostServiceProvider.getIfAvailable();
						if (ghost != null) {
							ghost.rejectBlock(rejectedBlock);
							log.warn("fork choice: quarantined invalid block {} (reward reconnect failed); "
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
				// ORDER gates cleanup on a real adoption. L0 keeps its historical
				// reconcile/connect checkpoint behaviour.
				boolean cleanupAbandoned = orderChain ? (adoptedAfterUnwind && reconciled) : reconciled;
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
					try {
						net.bigtai.server.service.CasperService casperSvc = casperServiceProvider.getIfAvailable();
						if (casperSvc != null) {
							long keepFrom = 1L;
							net.bigtai.server.service.CasperService.Checkpoint j = casperSvc
									.getJustifiedCheckpoint();
							if (j != null) {
								keepFrom = j.getEpoch() + 1;
							}
							casperSvc.invalidateCheckpointsFrom(keepFrom, store);
						}
					} catch (Exception e) {
						log.debug("checkpoint invalidation after reconciliation failed: {}", e.getMessage());
					}
				}
			} else {
				// parallel chain, save as unconfirmed
			}
			// A reorg may have abandoned the branch that carried this node's
			// justified checkpoint (material lead / fork-order adoption). Demote
			// it now so validators stop voting from an off-chain source; the
			// finalized anchor below it survives and is shared by both sides.
			boolean repairCheckpoints = orderChain ? (adoptionOutcome != null && adoptionOutcome.adopted())
					: haveNewBestChain;
			if (repairCheckpoints && casper != null) {
				try {
					// The adopted chain may have changed WHICH sibling sits at
					// an epoch boundary: re-root any checkpoint (including a
					// finalized one) that now names an orphaned sibling, then
					// demote the justified ones below it.
					casper.repairStaleCheckpoints(store);
					casper.demoteOrphanedJustified(store);
				} catch (Exception e) {
					log.debug("justified demotion after reorg failed: {}", e.getMessage());
				}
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
	public void reconcileParallelBranches(BlockStoreInterface store) {
		// H-2: the sweep mutates chain state (adoption unwinds/reconnects and
		// invalidates abandoned checkpoints), so it runs under the persisted
		// chain lock. The scheduled caller already holds it (reentrant); a
		// direct caller (anchor watcher/tests) gets the same serialisation and
		// the lock is released even when a candidate is adopted and the method
		// returns early.
		try {
			BlockStoreService.runWithChainLock(store, BlockStoreService.CHAIN_LOCK_ID,
					BlockStoreService.CHAIN_LOCK_TIME_MS, () -> reconcileParallelBranchesDo(store));
		} catch (Exception e) {
			log.debug("reconcile chain-lock pass failed: {}", e.getMessage());
		}
	}

	private void reconcileParallelBranchesDo(BlockStoreInterface store) {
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
			long totalValidators = forkChoiceDenominator(store, head.getHash(), head.getHash());
			if (totalValidators <= 0) {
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
					networkParameters, cacheBlockService, jsonmapper, mempoolService);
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
				Sha256Hash candidate = walkBranchTip(seed, store, ghost);
				if (candidate == null || candidate.equals(head.getHash())) {
					continue;
				}
				// Candidate already on the confirmed chain (ancestor/equal): nothing to adopt.
				if (casper.descendsFrom(head.getHash(), candidate, store)) {
					continue;
				}
				if (ghost.isRejected(candidate)) {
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
				boolean adoptedViaShouldAdoptBranch = ghost.shouldAdoptBranch(
						store, head.getHash(), candidate, totalValidators);
				boolean adopt = adoptedViaShouldAdoptBranch;
				if (!adopt && candidate.equals(ghostHead)) {
					// GHOST names the candidate but order/tallies did not elect
					// it. Adopt only when order does NOT elect the current tip
					// over the candidate (reverse check): if it does, keep the
					// tip — that is the deterministic order winner.
					boolean orderKeepsCurrent = ghost.shouldAdoptBranch(
							store, candidate, head.getHash(), totalValidators);
					adopt = !orderKeepsCurrent;
				}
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
								.forkOrderLengthLead();
				if (justifiedKnown && !materialLead && !adoptedViaShouldAdoptBranch
						&& !casper.descendsFrom(candidate, justified.getBlockHash(), store)) {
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
				boolean orderChain = networkParameters != null && networkParameters.orderSettlementChain();
				try {
					ServiceVerifyReward.ReorgOutcome outcome = adoptBranchInOwnedBatch(store,
							networkParameters, serviceVerifyReward, candBlock, prewarmStores);
					if (orderChain) {
						if (outcome == null || outcome.deferred()) {
							// A missing parent / unsolid winner / veto unwound
							// nothing. Do not run abandoned-branch checkpoint
							// cleanup or claim an adoption; the current head is
							// still authoritative.
							log.debug("reconcile: adoption deferred for {}; keeping current head", candidate);
							continue;
						}
						if (!outcome.adopted()) {
							// ORDER throws out of the helper on a reconnect
							// failure; this guards any future non-throwing path.
							if (outcome.rejected() != null) {
								ghost.rejectBlock(outcome.rejected());
							}
							log.warn("reconcile: reconnect failed for {}; keeping the current head", candidate);
							continue;
						}
					}
					Sha256Hash rejectedBlock = outcome == null ? null : outcome.rejected();
					if (rejectedBlock != null) {
						ghost.rejectBlock(rejectedBlock);
						log.warn("reconcile: quarantined invalid block {} (reward reconnect failed); "
								+ "trying next seed", rejectedBlock);
						continue;
					}
				} catch (ReorgAbortedException e) {
					// The owned batch was aborted by runInOwnedBatch, restoring
					// the unwound order spends, ticker and confirmed head.
					if (e.rejected() != null) {
						ghost.rejectBlock(e.rejected());
						log.warn("reconcile: quarantined invalid block {} (reward reconnect failed)",
								e.rejected());
					}
					throw e;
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
					} catch (Exception e) {
						log.debug("checkpoint invalidation after reconcile failed: {}", e.getMessage());
					}
				}
				log.info("reconcile: adopted divergent tip {} (cl {}) over confirmed {} (cl {})",
						candidate, candCl, head.getHash(), headCl);
				return; // one adoption per pass
			}
			reconcileSeedOffset = (seedBegin + seedsProcessed) % seedCount;
		} catch (Exception e) {
			log.debug("reconcileParallelBranches failed: {}", e.getMessage());
		}
	}

	/**
	 * Follow the highest-hash non-rejected reward-chain child from
	 * {@code start} up to {@link #RECONCILE_BRANCH_TIP_MAX} steps; returns
	 * {@code start} when it is already a tip.
	 */
	private Sha256Hash walkBranchTip(Sha256Hash start, BlockStoreInterface store,
			net.bigtai.server.service.GhostService ghost) throws BlockStoreException {
		Sha256Hash cur = start;
		for (int i = 0; i < RECONCILE_BRANCH_TIP_MAX; i++) {
			// getRewardChainChildren is ORDER BY blockhash DESC: first match wins.
			Sha256Hash best = null;
			for (Sha256Hash c : store.getRewardChainChildren(cur)) {
				if (ghost.isRejected(c)) {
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
			long position = Math.max(0L, Math.min(aLen < 0 ? 0L : aLen, bLen < 0 ? 0L : bLen));
			long epoch = slotsPerEpoch > 0 ? position / slotsPerEpoch : 0L;
			// R2 (2026-12-04 review): the denominator is the active set on the
			// BRANCH at the common position, not this node's local table (which
			// differs between nodes and made the supermajority threshold
			// node-local). Count only keys with non-zero weight: a zero-weight
			// key must not raise the bar.
			Sha256Hash anchor = aLen <= bLen ? a : b;
			java.util.List<StakeRecord> active = store.getActiveStakeDepositsOnAncestry(epoch, anchor);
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
		} catch (Exception e) {
			// R2: an unreadable branch means the threshold is UNKNOWN. Never fall
			// back to the local table — that is exactly the divergence this fixes.
			log.debug("fork-choice denominator failed: {}", e.getMessage());
			return -1L;
		}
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
		} catch (Exception e) {
			log.debug("ghost fork choice failed, fall back to longest chain: {}", e.getMessage());
			return block.getLastMiningRewardBlock() > store
					.get(cacheBlockService.getMaxConfirmedReward(store).getBlockHash()).getLastMiningRewardBlock();
		}
	}

	/**
	 * Inserts the specified block into the DB
	 * 
	 * @param block the block
	 */
	private void connect(final Block block, SolidityState solidityState, BlockStoreInterface store)
			throws BlockStoreException, VerificationException {
		store.put(block);
		if (!net.bigtai.store.DatabaseFullBlockStoreBase.isCacheSkipped()) {
			cacheBlockService.cachePutBlock(block, store);
		}
		// M2: a block accepted from any source (our own builder, another
		// builder, gossip or sync) included these transactions; they must leave
		// the mempool or a rotated builder re-batches them into twin blocks.
		// Guards stay in place until confirmation, so a conflicting spend still
		// cannot slip in while this block is unconfirmed.
		if (mempoolService != null) {
			try {
				mempoolService.evictIncluded(block);
			} catch (Exception e) {
				log.warn("Mempool eviction after connect failed for {}: {}", block.getHashAsString(), e.getMessage());
			}
		}
		new ServiceBaseConnect(serverConfiguration, networkParameters, cacheBlockService, jsonmapper)
				.solidifyBlock(block, solidityState, false, store);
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
					stakeService.applySlashingBlock(block, store);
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
			updateTransactionOutputSpendPending(block, blockStore);
			new ServiceBaseConnect(serverConfiguration, networkParameters, cacheBlockService, jsonmapper)
					.evictTransactionsAndBlockEva(block, blockStore);
		} finally {
			if (blockStore != null)
				blockStore.close();
		}
		return "";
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
		ServiceBaseConnect serviceBase = new ServiceBaseConnect(serverConfiguration, networkParameters,
				cacheBlockService, jsonmapper);
		TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(blockStore);
		long cutoffHeight = serviceBase.getCurrentCutoffHeight(maxConfirmedReward, blockStore);
		long maxHeight = serviceBase.getCurrentMaxHeight(maxConfirmedReward, blockStore);
		unconfirmDo(blockStore, cutoffHeight, maxHeight);
	}

	public void confirmDo(BlockStoreInterface blockStore) throws BlockStoreException {
		ServiceBaseConnect serviceBase = new ServiceBaseConnect(serverConfiguration, networkParameters,
				cacheBlockService, jsonmapper);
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
		ServiceBaseConnect serviceBase = new ServiceBaseConnect(serverConfiguration, networkParameters,
				cacheBlockService, jsonmapper);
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
							stakeService.applySlashingBlock(blk, blockStore);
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
				chainBeacons.sort(Comparator.comparingLong(o -> (Long) o[0]));
				for (Object[] entry : chainBeacons) {
					Block blk = ((BlockWrap) entry[1]).getBlock();
					// Fail-closed: a persistence error aborts the batch.
					net.bigtai.core.SlotData sd = slotDataOf(blk);
					if (sd != null) {
						long boundaryEpoch = networkParameters.getEpochForSlot(sd.getSlot()) - 1;
						// Proposer selection two epochs later reads this immutable
						// snapshot instead of each node's live local set.
						net.bigtai.server.service.SlotService slotService = slotServiceProvider.getIfAvailable();
						if (slotService != null) {
							slotService.snapshotValidatorsForEpoch(boundaryEpoch, blockStore,
									networkParameters.getSlotsPerEpoch());
						}
						// Real inactivity leak: applied at the epoch boundary
						// (keyed to this beacon) when finality is stalled, so the
						// balance bleed is a deterministic chain function and is
						// reverted on unconfirm.
						net.bigtai.server.service.CasperService casperLeak =
								casperServiceProvider.getIfAvailable();
						if (casperLeak != null) {
							casperLeak.applyInactivityLeak(boundaryEpoch, blk, blockStore);
						}
						// Chain-driven finality is evaluated AFTER the commit
						// (see below): the two most recently completed slot-epochs
						// have complete votes. Only collect the epochs here.
						long slotEpoch = networkParameters.getEpochForSlot(sd.getSlot());
						for (long e = Math.max(0, slotEpoch - 2); e < slotEpoch; e++) {
							finalityEpochs.add(e);
						}
					}
				}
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
					long epoch = ri.getChainlength() / networkParameters.getSlotsPerEpoch();
					for (Sha256Hash referenced : ri.getBlocks()) {
						Block refBlock = blockStore.get(referenced);
						if (refBlock == null) {
							continue; // not yet synced — defer
						}
						try {
							if (refBlock.getBlockType() == BlockType.BLOCKTYPE_SLASHING) {
								stakeService.applySlashingConfirmed(refBlock, epoch, blockStore);
							} else if (refBlock.getBlockType() == BlockType.BLOCKTYPE_EXIT) {
								stakeService.applyExitConfirmed(refBlock, epoch, blockStore);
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
					try {
						stakeService.processWithdrawals(batchChainEpoch, blockStore);
					} catch (Exception e) {
						// Idempotent — re-executed by the next confirm batch.
						log.warn("Withdrawal processing failed at chain epoch {}: {}",
								batchChainEpoch, e.getMessage());
					}
				}
			}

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
		ServiceBaseConnect serviceBase = new ServiceBaseConnect(serverConfiguration, networkParameters,
				cacheBlockService, jsonmapper);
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
					} catch (Exception e) {
						log.warn("Failed to revert chain-derived state for block {}: {}",
								blk.getHashAsString(), e.getMessage());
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
		for (Sha256Hash referenced : ri.getBlocks()) {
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
			Long stillConfirmedEpoch = findConfirmingEpochFromStore(referenced, blockStore);
			if (stillConfirmedEpoch != null) {
				if (refBlock.getBlockType() == BlockType.BLOCKTYPE_SLASHING) {
					stakeService.applySlashingConfirmed(refBlock, stillConfirmedEpoch, blockStore);
				} else {
					stakeService.applyExitConfirmed(refBlock, stillConfirmedEpoch, blockStore);
				}
			} else {
				net.bigtai.core.BlockEvaluation eval = blockStore.getBlockEvaluationsByhashs(referenced);
				if (eval == null || !eval.isConfirmed()) {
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
	private Long findConfirmingEpochFromStore(Sha256Hash target, BlockStoreInterface blockStore) {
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
				if (ri != null && ri.getBlocks() != null && ri.getBlocks().contains(target)) {
					return ri.getChainlength() / networkParameters.getSlotsPerEpoch();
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

		ServiceBaseConnect serviceBase = new ServiceBaseConnect(serverConfiguration, networkParameters,
				cacheBlockService, jsonmapper);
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
		long LockTime = CHAIN_LOCK_TIME_MS;
		BlockStoreInterface store = storeService.getStore();
		boolean acquired = false;
		try {
			LockObject lock = store.selectLockobject(LOCKID);
			if (lock != null && lock.getLocktime() >= System.currentTimeMillis() - LockTime
					&& lock.getLocktime() < System.currentTimeMillis() - 2000) {
				log.info("updateConfirmed running start = {}", Utils.dateTimeFormat(lock.getLocktime()));
			}
			acquired = acquireChainLock(store, LOCKID, LockTime);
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
		TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(store);
		cleanUpDo(maxConfirmedReward, store);
	}

	public void cleanUpDo(TXReward maxConfirmedReward, BlockStoreInterface store) throws BlockStoreException {

		Block rewardblock = store.get(maxConfirmedReward.getBlockHash());
		// log.info(" cleanUpDo until block " + "" + rewardblock);
		store.prunedClosedOrders(rewardblock.getTimeSeconds());
		// max keep 500 blockchain as spendblock number

		long maxRewardblock = rewardblock.getLastMiningRewardBlock() - 500;
		// log.info(" prunedHistoryUTXO until reward block " + "" + rewardblock);
		store.prunedHistoryUTXO(maxRewardblock);
		// store.prunedPriceTicker(rewardblock.getTimeSeconds() - 30 *
		// DaySeconds);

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
