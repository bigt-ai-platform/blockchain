/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtangle.server.service.base;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.jetbrains.annotations.NotNull;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.EVMTransactionInfo;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.exception.VerificationException;
import net.bigtangle.exception.VerificationException.InfeasiblePrototypeException;
import net.bigtangle.exception.VerificationException.MissingDependencyException;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.core.BlockEvaluation;
import net.bigtangle.core.ContractEventCancelInfo;
import net.bigtangle.core.ContractEventInfo;
import net.bigtangle.core.ContractEventRecord;
import net.bigtangle.core.ContractExecutionResult;
import net.bigtangle.core.DataClassName;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.OrderExecutionResult;
import net.bigtangle.core.OrderRecord;
import net.bigtangle.core.RewardInfo;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.crypto.pq.PQScriptUtils;
import net.bigtangle.core.SpentBlock;
import net.bigtangle.core.SpentBlockData;
import net.bigtangle.core.StablecoinPolicy;
import net.bigtangle.core.Token;
import net.bigtangle.server.stablecoin.StablecoinPolicySupport;
import net.bigtangle.core.TokenType;
import net.bigtangle.core.Tokensums;
import net.bigtangle.core.TokensumsMap;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.TransactionInput;
import net.bigtangle.core.TransactionOutPoint;
import net.bigtangle.core.TransactionOutput;
import net.bigtangle.core.UTXO;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.core.Utils;
import net.bigtangle.script.Script;
import net.bigtangle.server.config.ServerConfiguration;
import net.bigtangle.server.core.BlockWrap;
import net.bigtangle.server.core.ConflictCandidate;
import net.bigtangle.server.core.ConflictPoint;
import net.bigtangle.server.data.Contractresult;
import net.bigtangle.server.data.TransactionStatus;
import net.bigtangle.server.data.TransactionStatusRecord;
import net.bigtangle.server.service.base.handler.ContractConnectSupport;
import net.bigtangle.server.service.base.handler.ContractExecutorRegistry;
import net.bigtangle.server.service.base.handler.SolidityContext;
import net.bigtangle.server.data.OrderMatchingResult;
import net.bigtangle.server.data.Orderresult;
import net.bigtangle.server.service.CacheBlockService;
 
 
import net.bigtangle.store.BlockStoreInterface;
import net.bigtangle.store.BlockStoreInterface.OutputSpentStatus;

public abstract class ServiceBaseConfirmation extends ServiceBaseOrder {

	private static final Logger logger = LoggerFactory.getLogger(ServiceBaseConfirmation.class);

	private static final long NoConflict = -10;
	private static final long ConflictWithConfirmed = -5;

	/** True while the mempool is below half its configured admission cap. */
	private boolean mempoolHasRoom() {
		try {
			net.bigtangle.server.config.ServerConfiguration cfg = serverConfiguration;
			int cap = cfg == null ? 0 : cfg.getMempoolMaxTx();
			if (cap <= 0) return true;
			return mempool().size() < cap / 2;
		} catch (Exception e) {
			return true;
		}
	}

	/**
	 * Recovery only: an invalidated batch block usually carries transactions
	 * that are UNIQUE to it (a twin won the slot with a different set), so they
	 * must go back into the pool. Optional so unit tests can build the service
	 * without a Spring context.
	 */
	@org.springframework.beans.factory.annotation.Autowired(required = false)
	private net.bigtangle.server.service.MempoolService mempoolService;

	/**
	 * The recovery pool. Most confirmation/check paths instantiate
	 * {@code ServiceBaseCheck}/{@code ServiceVerifyReward} manually, outside
	 * Spring, so their inherited field is null; fall back to the registered
	 * process singleton instead of silently dropping orphaned transactions.
	 */
	protected final net.bigtangle.server.service.MempoolService mempool() {
		return mempoolService != null ? mempoolService
				: net.bigtangle.server.service.MempoolService.getProcessInstance();
	}

	/** Wire the recovery pool for subclasses constructed outside Spring. */
	protected final void setMempoolService(net.bigtangle.server.service.MempoolService mempoolService) {
		this.mempoolService = mempoolService;
	}

	/** Contract ids are KBs of PQ-key hex — never log one whole. */
	private static String shortId(String id) {
		return id.length() > 24 ? id.substring(0, 24) + ".." : id;
	}

	// Per-cycle cache for conflict checks: UTXO key → result.
	// Avoids re-checking the same 50k UTXOs across multiple eligibility calls.
	private static final ThreadLocal<Map<String, Long>> conflictCache =
			ThreadLocal.withInitial(HashMap::new);

	// Single-slot hand-off of the proposal sweep's conflict resolutions to the
	// paired beacon connect. Keyed by head-hash tokens, the connect misses
	// whenever the confirmed head moved between propose and connect (every
	// slot on a healthy chain), forcing a full 300-900ms UTXO re-resolution.
	// Volatile single slot: only one proposal runs at a time per node.
	private static volatile Map<String, Long> latestSweepConflicts = Map.of();

	/**
	 * Proposal side: hand the sweep's conflict resolutions to the paired
	 * beacon connect regardless of confirmed-head movement.
	 */
	public static void publishLatestSweep(Map<String, Long> resolutions) {
		if (resolutions == null) {
			return;
		}
		latestSweepConflicts = new HashMap<>(resolutions);
	}

	/**
	 * Connect side: consume the latest proposal sweep's conflict resolutions
	 * (never null).
	 */
	public static Map<String, Long> loadLatestSweep() {
		return latestSweepConflicts;
	}

	/**
	 * Conflict-check results shared between the propose and connect of the SAME
	 * beacon: the proposal (posExecutor thread) resolves each TXOUT conflict
	 * against the confirmed state, publishes a snapshot, and the connect
	 * (posChainExecutor thread) reuses it instead of re-reading ~50k UTXOs.
	 * Keyed by the confirmed-head token so results are NEVER reused once the
	 * confirmed state moved — a different token simply misses the cache.
	 */
	private static final ConcurrentHashMap<String, Map<String, Long>> sharedConflictCaches =
			new ConcurrentHashMap<>();
	private static final int MAX_SHARED_CONFLICT_CACHE_GENERATIONS = 8;

	/** Fresh per-thread conflict cache (block-save checks, standalone cycles). */
	public static void clearConflictCache() {
		conflictCache.set(new HashMap<>());
		conflictCacheToken.set(null);
	}

	private static final ThreadLocal<String> conflictCacheToken = ThreadLocal.withInitial(() -> null);

	/**
	 * Keeps the current thread's conflict cache iff it was built for
	 * {@code token} (the confirmed-head marker); otherwise starts fresh.
	 *
	 * <p>TXOUT spent/spender rows only change at confirm/unconfirm — both move
	 * the confirmed head and therefore the token — so resolutions gathered
	 * while proposing under one head stay valid for later slots under the SAME
	 * head. Without this, every slot re-resolves the whole unconfirmed UTXO
	 * set against the database even when nothing changed.
	 */
	public static void retainConflictCache(String token) {
		if (token == null || !token.equals(conflictCacheToken.get())) {
			conflictCache.set(new HashMap<>());
			conflictCacheToken.set(token);
		}
	}

	/**
	 * Publishes the current thread's conflict results under {@code token} so the
	 * paired connect can reuse them without re-reading the UTXO set.
	 */
	public static void publishConflictCache(String token) {
		if (token == null || conflictCache.get().isEmpty()) {
			return;
		}
		if (sharedConflictCaches.size() >= MAX_SHARED_CONFLICT_CACHE_GENERATIONS
				&& !sharedConflictCaches.containsKey(token)) {
			String evict = sharedConflictCaches.keySet().iterator().next();
			sharedConflictCaches.remove(evict);
		}
		sharedConflictCaches.put(token, new HashMap<>(conflictCache.get()));
	}

	/**
	 * Loads a published conflict cache (if any) for {@code token} into the current
	 * thread; otherwise starts a fresh per-thread map.
	 */
	public static void loadConflictCache(String token) {
		Map<String, Long> shared = token == null ? null : sharedConflictCaches.get(token);
		conflictCache.set(shared == null ? new HashMap<>() : new HashMap<>(shared));
	}

	/** Merges pre-resolved UTXO results into the current thread's cache. */
	public static void mergeConflictCache(Map<String, Long> entries) {
		if (entries != null && !entries.isEmpty()) {
			conflictCache.get().putAll(entries);
		}
	}

	/** Current thread's conflict resolutions (proposal sweep output). */
	public static Map<String, Long> snapshotConflictCache() {
		return conflictCache.get();
	}

	// Per-confirm-cycle DB timing (spent-batch writes). Accumulated per thread so
	// the breakdown survives the private confirm() call chain; reset at the start
	// of confirmBlocksSorted and logged once per cycle. [0]=rows, [1]=ms, [2]=calls.
	private static final ThreadLocal<long[]> confirmSpentStats =
			ThreadLocal.withInitial(() -> new long[3]);

	/**
	 * One spent-output write queued during the confirm loop. Rows are collected
	 * across ALL blocks of a confirm cycle and flushed in a SINGLE batched UPDATE
	 * (one round-trip) instead of one executeBatch per block, then reset.
	 */
	private static final ThreadLocal<List<SpentRow>> pendingSpentRows = ThreadLocal.withInitial(ArrayList::new);

	// Per-confirm-cycle block-evaluation writes (confirmed + chainlength), flushed
	// as ONE batched UPDATE per cycle instead of 2 UPDATEs per block.
	private static final ThreadLocal<List<Object[]>> pendingBlockEval = ThreadLocal.withInitial(ArrayList::new);
	private static final ThreadLocal<long[]> confirmBlockEvalStats = ThreadLocal.withInitial(() -> new long[3]);

	/**
	 * Queues a block-evaluation (confirmed/chainlength) write for the current
	 * confirm cycle; the batch is flushed by {@link #confirmBlocksSorted}. The
	 * unconfirm path (confirmation=false) writes through immediately so it is
	 * never left pending.
	 */
	public static void queueBlockEvaluation(Sha256Hash blockhash, long chainlength, boolean confirmation,
			BlockStoreInterface store) throws BlockStoreException {
		if (!confirmation) {
			store.updateBlockEvaluationConfirmed(blockhash, false);
			store.updateBlockEvaluationChainlength(blockhash, chainlength);
			return;
		}
		pendingBlockEval.get().add(new Object[] { blockhash, chainlength });
	}

	private void flushBlockEvaluationBatch(BlockStoreInterface store) throws BlockStoreException {
		List<Object[]> rows = pendingBlockEval.get();
		if (rows.isEmpty()) {
			return;
		}
		int n = rows.size();
		List<Sha256Hash> hashes = new ArrayList<>(n);
		List<Long> chainlengths = new ArrayList<>(n);
		for (Object[] r : rows) {
			hashes.add((Sha256Hash) r[0]);
			chainlengths.add((Long) r[1]);
		}
		long startMs = System.currentTimeMillis();
		store.updateBlockEvaluationConfirmedBatch(hashes, chainlengths);
		long[] s = confirmBlockEvalStats.get();
		s[0] += n;
		s[1] += System.currentTimeMillis() - startMs;
		s[2] += 1;
		rows.clear();
	}

	private static final class SpentRow {
		final Sha256Hash blockHash;
		final Sha256Hash txHash;
		final long index;
		final Sha256Hash spender;

		SpentRow(Sha256Hash blockHash, Sha256Hash txHash, long index, Sha256Hash spender) {
			this.blockHash = blockHash;
			this.txHash = txHash;
			this.index = index;
			this.spender = spender;
		}
	}

	/** Log the confirm breakdown when a cycle confirms at least this many tx. */
	private static final int PERF_CONFIRM_LOG_MIN_TX = Integer.getInteger("perf.confirmLogMinTx", 100);

	/** Log the unconfirmed-block sweep when it scans at least this many candidates. */
	private static final int PERF_SWEEP_LOG_MIN_SCANNED = Integer.getInteger("perf.sweepLogMinScanned", 2);

	/** Sweep conflict-breakdown accumulator: [prefetch, candidateLoop, grouping]. */
	private static final ThreadLocal<long[]> sweepConflictBreakdown = ThreadLocal.withInitial(() -> new long[3]);

	private static void resetConfirmSpentStats() {
		long[] s = confirmSpentStats.get();
		s[0] = 0;
		s[1] = 0;
		s[2] = 0;
	}

	private static void logConfirmPerf(int blocks, int totalTx, long loopMs, long spentRows, long spentMs,
			long spentCalls, long evalRows, long evalMs) {
		if (totalTx < PERF_CONFIRM_LOG_MIN_TX) {
			return;
		}
		logger.info(
				"confirmBlocksSorted: blocks={} tx={} loop={}ms spentRows={} spentMs={}ms spentCalls={} "
						+ "blockEvalRows={} blockEvalMs={}ms otherPerTxMs={}",
				blocks, totalTx, loopMs, spentRows, spentMs, spentCalls, evalRows, evalMs,
				totalTx > 0 ? Math.max(0, (loopMs - spentMs) / (double) totalTx) : 0);
	}

	public ServiceBaseConfirmation(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper) {
		super(serverConfiguration, networkParameters, cacheBlockService, jsonmapper);

	}

	/**
	 * Recursively removes the specified block and its approvers from the collection
	 * if this block is contained in the collection.
	 */
	public void removeBlockAndApproversFrom(Collection<BlockWrap> blocks, BlockWrap startingBlock,
			BlockStoreInterface store) throws BlockStoreException {

		PriorityQueue<BlockWrap> blockQueue = new PriorityQueue<>(
				Comparator.comparingLong((BlockWrap b) -> b.getBlockEvaluation().getHeight()));
		Set<Sha256Hash> blockQueueSet = new HashSet<>();
		blockQueue.add(startingBlock);
		blockQueueSet.add(startingBlock.getBlockHash());

		while (!blockQueue.isEmpty()) {
			BlockWrap block = blockQueue.poll();
			blockQueueSet.remove(block.getBlockHash());

			// Nothing to remove further if not in set
			if (!blocks.contains(block))
				continue;

			// Remove this block.
			blocks.remove(block);

			// Queue all of its approver blocks if not already queued.
			for (Sha256Hash req : store.getApproverBlockHashes(block.getBlockHash())) {
				if (!blockQueueSet.contains(req)) {
					BlockWrap pred = getBlockWrap(req, store);
					blockQueueSet.add(req);
					blockQueue.add(pred);
				}
			}
		}
	}

	/**
	 * Recursively adds the specified block and its approvers to the collection if
	 * the blocks are in the current chainlength and not in the collection.
	 */
	public void addConfirmedApproversTo(Collection<BlockWrap> blocks, BlockWrap startingBlock,
			BlockStoreInterface store) throws BlockStoreException {

		PriorityQueue<BlockWrap> blockQueue = new PriorityQueue<>(
				Comparator.comparingLong((BlockWrap b) -> b.getBlockEvaluation().getHeight()));
		Set<Sha256Hash> blockQueueSet = new HashSet<>();
		blockQueue.add(startingBlock);
		blockQueueSet.add(startingBlock.getBlockHash());

		while (!blockQueue.isEmpty()) {
			BlockWrap block = blockQueue.poll();
			blockQueueSet.remove(block.getBlockHash());

			// Nothing added if already in set or not confirmed
			if (!block.getBlockEvaluation().isConfirmed() || blocks.contains(block))
				continue;

			// Add this block.
			blocks.add(block);

			// Queue all of its confirmed approver blocks if not already queued.
			for (Sha256Hash req : store.getApproverBlockHashes(block.getBlockHash())) {
				if (!blockQueueSet.contains(req)) {
					BlockWrap pred = getBlockWrap(req, store);
					blockQueueSet.add(req);
					blockQueue.add(pred);
				}
			}
		}
	}

	/**
	 * Recursively adds block from the headBlock as DAG to the collection
	 * Set<BlockWrap> blocks with predecessors and required blocks. Set<BlockWrap>
	 * blocks will be solid and conflict free set. This is used for build the reward
	 * chain and execution chains. From a head block to all predecessors and
	 * required blocks
	 *
	 */
	public void dagBlockHashesFrom(Set<BlockWrap> blocks, BlockWrap headBlock, long cutoffHeight,
			long prevChainlength, List<BlockType> blocktypes, boolean checkSpentConflict, boolean checkChainlength,
			BlockStoreInterface store) throws BlockStoreException {
		dagBlockHashesFrom(blocks, headBlock, cutoffHeight, prevChainlength, blocktypes, checkSpentConflict,
				checkChainlength, false, store);
	}

	/**
	 * Collects the DAG blocks reachable from {@code headBlock} within the reward
	 * window. When {@code includeConfirmed} is true, blocks already on the reward
	 * chain are collected too — used by the epoch-start beacon so it can REWARD
	 * every block confirmed during its epoch (a block may be referenced/confirmed
	 * by a mid-epoch beacon and rewarded once by the epoch-start beacon).
	 */
	public void dagBlockHashesFrom(Set<BlockWrap> blocks, BlockWrap headBlock, long cutoffHeight,
			long prevChainlength, List<BlockType> blocktypes, boolean checkSpentConflict, boolean checkChainlength,
			boolean includeConfirmed, BlockStoreInterface store) throws BlockStoreException {

		PriorityQueue<BlockWrap> blockQueue = new PriorityQueue<>(
				Comparator.comparingLong((BlockWrap b) -> b.getBlockEvaluation().getHeight()).reversed());
		Set<Sha256Hash> blockQueueSet = new HashSet<>();
		blockQueue.add(headBlock);
		blockQueueSet.add(headBlock.getBlockHash());

		while (!blockQueue.isEmpty()) {
			BlockWrap block = blockQueue.poll();
			blockQueueSet.remove(block.getBlockHash());

			// Nothing added if already in set
			if (checkExists(blocks, block))
				continue;
			// Nothing added if already in chainlength (unless the caller is the
			// epoch-start reward collection, which needs already-confirmed blocks).
			if (!includeConfirmed && block.getBlockEvaluation().getChainlength() >= 0)
				continue;
			// Check if the block is in cutoff: blocks at or below the reward
			// cutoff are confirmed history and are never (re)collected.
			if (block.getBlock().getHeight() <= cutoffHeight) {
				continue;
			}
			// Check if the block is solid,
			if (block.getBlockEvaluation().getSolid() < 0) {
				continue;
			}
			// Add this block for matched.

			if (matchType(block, blocktypes)) {
				//
				boolean checked = checkSpentAndConflict(blocks, block, checkChainlength, store);
				if (checkChainlength)
					checked = checked && checkBestExecutionChain(block.getBlock(), store);
				if (checked) {
					blocks.add(block);
				} else {
					// logger.debug("checkSpentAndConflict true, not add" );
					// skip conflict
					continue;
				}
			}

			addPredecessors(store, blockQueue, blockQueueSet, block);
			addReferenced(store, blockQueue, blockQueueSet, block);
			checkRequiredBlock(store, blockQueueSet, block);
		}

	}

	/**
	 * Adds EVERY eligible UNCONFIRMED, solid block above the reward cutoff to
	 * {@code blocks} — not only the trunk/branch tip paths that
	 * {@link #dagBlockHashesFrom} walks. Batch blocks created in parallel by
	 * different producers are DAG siblings (same parents, different hashes); the
	 * tip walk never reaches them, so without this pass they stay unconfirmed
	 * forever and confirmation throughput collapses under multi-producer load.
	 *
	 * <p>Each candidate is conflict-checked with a SINGLETON set (only its own
	 * inputs against the DB), not against the cumulative collection. Mempool
	 * validation already enforces distinct inputs per pending tx, so sibling
	 * batch blocks cannot double-spend each other; spent-by-confirmed conflicts
	 * are still caught by {@code checkSpentByOther}. This keeps the pass O(total
	 * inputs) instead of O(n²) — the reference collection runs on EVERY beacon
	 * slot, so the quadratic version dominates beacon latency under load.
	 */
	public void addAllUnconfirmedBlocks(Set<BlockWrap> blocks, long cutoffheight, List<BlockType> blocktypes,
			boolean checkChainlength, BlockStoreInterface store) throws BlockStoreException {
		addAllUnconfirmedBlocks(blocks, cutoffheight, blocktypes, checkChainlength, store, null);
	}

	/**
	 * Collects every eligible unconfirmed solid block above the reward cutoff.
	 *
	 * <p>{@code alreadyReferenced} lists blocks referenced by a recent (still
	 * unconfirmed) beacon. Re-checking them against the DB every slot is wasted
	 * work — the connect of any beacon that references them re-validates the full
	 * reference set ({@code verifyRewardChainConfirmReferenced} → {@code
	 * hasSpentInputs}), so skipping the propose-time conflict re-check is safe;
	 * a skipped block that is never confirmed is simply picked up again by the
	 * next sweep that no longer sees it in the skip set.
	 */
	/**
	 * Bounded-retry rehabilitation for orphaned blocks marked invalid
	 * (solid = -1). A block that fails ONE re-validation during a reorg window
	 * would otherwise be excluded from every future reference sweep by the
	 * {@code solid > -1} filter (SELECT_HASHES_FROM_AND_NOT_CHAINLENGTH_SQL)
	 * and starve forever even though its content is valid — observed as token
	 * creations that never confirm when submitted into a volatile slot window.
	 *
	 * <p>Resetting solid to 0 re-offers the block to the next beacon; a
	 * genuinely bad block simply fails again and burns its bounded budget
	 * ({@value #INVALID_RETRY_LIMIT} attempts), after which it stays dead.
	 * Conflict-dead double-spends (inputs spent by a confirmed chain) are
	 * parked in {@link #conflictParked} + solid=-1: permanently excluded from
	 * both the sweep scan and rehabilitation, so war-relic candidates are
	 * never re-parsed. Their transactions were re-pointed by
	 * {@code reconcileInvalidatedBlock} (or re-mempool'd by the unconfirm
	 * path), so parking loses nothing; a conflict cleared by a reorg is
	 * re-introduced only via new batch blocks from the mempool.
	 */
	protected final java.util.concurrent.ConcurrentHashMap<Sha256Hash, Integer> invalidRetryCounts = new java.util.concurrent.ConcurrentHashMap<>();
	static final int INVALID_RETRY_LIMIT = Integer.getInteger("pos.invalidRetryLimit", 20);
	/**
	 * Blocks whose inputs conflicted with a confirmed spender: solid=-1 and
	 * skipped by rehabilitation (unbounded re-offer would re-charge the full
	 * conflict cost every slot — measured 5-7 s of a 12 s duty on ~40 relics).
	 */
	protected final java.util.Set<Sha256Hash> conflictParked =
			java.util.concurrent.ConcurrentHashMap.newKeySet();

	/**
	 * Negative-chainlength blocks already reconciled after the sweep rejected
	 * them for best-execution-chain reasons. Their unique transactions are
	 * re-queued once; without this they stayed BATCHED on the dead branch
	 * forever (measured 4,347 txs after a 6k prod burst).
	 */
	protected final java.util.Set<Sha256Hash> bestExecutionReconciled =
			java.util.concurrent.ConcurrentHashMap.newKeySet();

	/**
	 * Reference-set bounds for one beacon proposal. Without them the sweep
	 * cost grows with backlog depth (load+conflict per candidate), stretching
	 * cycles to tens of seconds and starving slots — measured as multi-second
	 * gaps between confirmation mega-waves. With bounds, each beacon does a
	 * FIXED-cost slice and the next slot's proposer picks up the remainder
	 * (lastBeaconRefs skip-set prevents duplicate work), turning the
	 * transient >1,500 tx/s wave bursts into sustained confirmation cadence.
	 */
	static final int MAX_SWEEP_CANDIDATES = Integer.getInteger("pos.maxSweepCandidates", 600);
	static final int MAX_NEW_REFS_PER_BEACON = Integer.getInteger("pos.maxNewRefsPerBeacon", 120);
	/** Hard wall-clock ceiling for one sweep regardless of candidate count. */
	static final long MAX_SWEEP_MS = Long.getLong("pos.maxSweepMs", 1500);

	public void rehabilitateInvalidBlocks(BlockStoreInterface store, long cutoffheight) {
		if (!Boolean.parseBoolean(System.getProperty("pos.invalidBlockRetry", "true"))) {
			return;
		}
		try {
			List<Sha256Hash> hashes = store.invalidNonChainHashes(cutoffheight, 200);
			if (hashes.isEmpty()) {
				return;
			}
			int reset = 0;
			for (Sha256Hash hash : hashes) {
				if (conflictParked.contains(hash)) {
					continue; // conflict-dead: permanent, never re-offer
				}
				int attempts = invalidRetryCounts.merge(hash, 1, Integer::sum);
				if (attempts <= INVALID_RETRY_LIMIT) {
					store.updateBlockEvaluationSolid(hash, 0);
					cacheBlockService.evictBlockEvaluation(hash);
					reset++;
				}
			}
			if (reset > 0) {
				logger.info("rehabilitateInvalidBlocks: reset {} invalid non-chain block(s) above cutoff {}",
						reset, cutoffheight);
			}
			if (invalidRetryCounts.size() > 50_000) {
				// Bound memory; stale entries only matter while blocks are unconfirmed.
				invalidRetryCounts.clear();
			}
		} catch (Exception e) {
			logger.debug("rehabilitateInvalidBlocks failed", e);
		}
	}

	public void addAllUnconfirmedBlocks(Set<BlockWrap> blocks, long cutoffheight, List<BlockType> blocktypes,
			boolean checkChainlength, BlockStoreInterface store, Set<Sha256Hash> alreadyReferenced)
			throws BlockStoreException {
		if (!Boolean.parseBoolean(System.getProperty("pos.referenceAllBlocks", "true"))) {
			return;
		}
		rehabilitateInvalidBlocks(store, cutoffheight);
		long perfStart = System.currentTimeMillis();
		long queryMs = 0, loadMs = 0, conflictMs = 0;
		int scanned = 0, skipped = 0;
		long[] conflictBreakdown = sweepConflictBreakdown.get();
		conflictBreakdown[0] = 0;
		conflictBreakdown[1] = 0;
		conflictBreakdown[2] = 0;
		Set<Sha256Hash> existing = new HashSet<>();
		for (BlockWrap bw : blocks) {
			existing.add(bw.getBlock().getHash());
		}
		long t = System.currentTimeMillis();
		// Hash-only scan: the sweep previously pulled and deserialized every
		// unconfirmed block's FULL bytes just to read its hash, then re-fetched
		// it again in getBlockWrap. Identities only — bodies load per candidate.
		List<Sha256Hash> candidates = store.hashesFromNonChainHeigth(cutoffheight);
		queryMs = System.currentTimeMillis() - t;
		// Incremental conflict-point index: the cumulative gate below used to
		// re-stream EVERY accumulated block's conflict candidates for EACH new
		// candidate (O(n²) — 12s of loop time at ~10k tx). A point-count map
		// gives the same accept/reject outcome in O(candidates).
		Map<ConflictPoint, Integer> pointIndex = new HashMap<>();
		for (BlockWrap bw : blocks) {
			for (ConflictCandidate c : bw.toConflictCandidates()) {
				pointIndex.merge(c.getConflictPoint(), 1, Integer::sum);
			}
		}
		int newRefs = 0;
		int skipExisting = 0, skipConfirmed = 0, skipNullWrap = 0, skipType = 0, skipConflict = 0, skipChain = 0,
				skipMissing = 0;
		int lastBeaconReprocess = 0;
		// Sibling batch blocks that carry the same spends (each node drains the
		// shared kafka mempool, so 2+ nodes can emit near-identical batch
		// blocks). The cumulative gate must not reference two of them (the
		// beacon would double-spend), but rejecting ALL of them strands every
		// transaction and leaves the beacon with 0 references — the measured
		// 5-node confirmation stall. Keep them; if NOTHING else was added this
		// slot, deterministically reference exactly one (lowest block hash —
		// identical on every validator) so the txs confirm and the duplicates
		// are dropped on the next slot.
		java.util.List<BlockWrap> conflictingSiblings = new java.util.ArrayList<>();
		long sweepStartMs = perfStart;

		// PASS 1 (cheap): identity/type filtering only — NO DB conflict work.
		// Collect the referable candidates first so the expensive per-candidate
		// conflict resolution can be batched in ONE prefetch (the per-candidate
		// singleton prefetch measured 1-2 s per transfer block and blew the
		// 12 s slot deadline).
		java.util.LinkedHashMap<Sha256Hash, BlockWrap> referable = new java.util.LinkedHashMap<>();
		for (Sha256Hash hash : candidates) {
			scanned++;
			if ((scanned & 31) == 0 && System.currentTimeMillis() - sweepStartMs > MAX_SWEEP_MS) {
				logger.info("addAllUnconfirmedBlocks bounded by time: processed={} newRefs={} "
						+ "candidates-left={} (remainder picked up next slot)",
						scanned, newRefs, candidates.size() - scanned);
				break;
			}
			if (existing.contains(hash)) {
				skipExisting++;
				continue;
			}
			// Already referenced by the previous beacon: normally safe to skip
			// (that beacon will confirm it, so no need to re-run the expensive
			// conflict resolution this slot). BUT if the previous beacon was
			// ORPHANED, its references are stranded forever — a side block
			// (token creation, transfer, order, ...) referenced only by the
			// losing branch never gets re-referenced and stays unconfirmed with
			// a deep negative chainlength. So only skip references the previous
			// beacon has ALREADY CONFIRMED; referenced-but-still-unconfirmed
			// blocks must remain eligible so the next beacon can re-include and
			// confirm them (re-referencing a confirmed block is harmless — the
			// epoch-start reward path already handles already-confirmed refs).
			if (alreadyReferenced != null && alreadyReferenced.contains(hash)) {
				BlockWrap prior = getCachedBlockWrap(hash, store);
				if (prior != null && prior.getBlockEvaluation() != null
						&& prior.getBlockEvaluation().isConfirmed()) {
					skipped++;
					skipConfirmed++;
					continue;
				}
				lastBeaconReprocess++;
			}
			BlockWrap wrap = getCachedBlockWrap(hash, store);
			if (wrap == null) {
				skipNullWrap++;
				continue;
			}
			if (!matchType(wrap, blocktypes)) {
				skipType++;
				continue;
			}
			// A beacon referencing a block whose dependency no node holds fails
			// checkReferencedBlockRequirements on every node, every slot: the chain halts.
			if (hasMissingDependency(wrap, store)) {
				skipMissing++;
				continue;
			}
			loadMs += System.currentTimeMillis() - t;
			referable.put(hash, wrap);
		}

		// PASS 2: ONE batched conflict prefetch for every referable candidate,
		// then resolve each from the (thread-local) cache — no DB round-trip
		// inside the loop.
		if (!referable.isEmpty()) {
			long preAllStart = System.currentTimeMillis();
			try {
				prefetchTransactionOutputConflicts(
						new java.util.HashSet<>(referable.values()), checkChainlength, store);
			} catch (Exception e) {
				logger.debug("bulk conflict prefetch failed; per-candidate fallback", e);
			}
			conflictMs += System.currentTimeMillis() - preAllStart;

			for (Map.Entry<Sha256Hash, BlockWrap> entry : referable.entrySet()) {
				if (newRefs >= MAX_NEW_REFS_PER_BEACON) {
					logger.info("addAllUnconfirmedBlocks bounded by refs: newRefs={} candidates-left={}",
							newRefs, referable.size() - newRefs);
					break;
				}
				Sha256Hash hash = entry.getKey();
				BlockWrap wrap = entry.getValue();
				long t2 = System.currentTimeMillis();
				// Cumulative conflict check: sibling batch blocks must not carry
				// mutually-conflicting inputs into the beacon's reference set
				// (verifyRewardChainConfirmReferenced rejects the beacon if two
				// referenced blocks spend the same outpoint). The cumulative
				// gate excludes the conflicting block; a singleton check would
				// reference all of them and stall confirmation.
				java.util.Set<ConflictCandidate> candPoints = wrap.toConflictCandidates();
				boolean duplicatePoint = candPoints.stream()
						.anyMatch(c -> pointIndex.getOrDefault(c.getConflictPoint(), 0) > 0);
				boolean checked;
				if (duplicatePoint) {
					checked = false;
					// Sibling duplicate: carries a spend already claimed by another
					// candidate THIS sweep. Safe to tie-break (see deadlock break
					// below) — exactly one of the siblings must win.
					conflictingSiblings.add(wrap);
					skipConflict++;
				} else {
					// Resolves from the bulk prefetch cache — no DB round-trip.
					checked = !hasSpentInputs(java.util.Collections.singleton(wrap), checkChainlength, store);
					if (!checked) {
						// Conflict with a spender that is already on a reward
						// chain (chainlength>0 / confirmed): the outpoints are
						// spent for good, so this candidate can NEVER be
						// legitimately referenced. It must NOT enter the
						// deadlock-break set below — referencing it produced
						// the live wedge (deadlock-break on a block whose own
						// spends double-spend the confirmed chain, beacon
						// rejected, chain frozen with skipConflict≈80/80).
						// Same-sweep duplicate siblings are caught by
						// duplicatePoint above; refs=0 is a VALID beacon and
						// lets the chain advance.
						skipConflict++;
					}
				}
				if (checkChainlength) {
					checked = checked && checkBestExecutionChain(wrap.getBlock(), store);
					if (!checked) {
						skipChain++;
						// A block already on a dead branch will never be
						// referenced. Its unique transactions must go back to
						// the mempool, not sit BATCHED on that block forever.
						// Same-sweep duplicate siblings are excluded: they are
						// intentionally resolved by the deadlock-break winner.
						if (!duplicatePoint && !conflictParked.contains(hash)
								&& wrap.getBlockEvaluation() != null
								&& wrap.getBlockEvaluation().getChainlength() < 0
								&& bestExecutionReconciled.add(hash)) {
							reconcileInvalidatedBlock(wrap, store);
						}
					}
				}
				conflictMs += System.currentTimeMillis() - t2;
				if (checked) {
					blocks.add(wrap);
					existing.add(hash);
					newRefs++;
					for (ConflictCandidate c : candPoints) {
						pointIndex.merge(c.getConflictPoint(), 1, Integer::sum);
					}
				}
			}
		}
		// Deadlock break: every candidate conflicted (sibling batch blocks with
		// the same spends) and nothing else was added — the beacon would carry
		// 0 references and confirm nothing this slot, stranding the whole
		// mempool. Reference exactly ONE conflicting sibling, chosen by lowest
		// block hash so every validator derives the identical reference set
		// (the beacon is only valid if all nodes agree). The unreferenced
		// duplicates stay unconfirmed; their duplicate txs are dropped on the
		// next sweep since the UTXOs are now spent by the winner.
		// NOTE: only same-sweep duplicatePoint siblings are in
		// conflictingSiblings — candidates conflicting with the CONFIRMED chain
		// are never collected (they can never be validly referenced).
		if (newRefs == 0 && !conflictingSiblings.isEmpty()) {
			BlockWrap winner = null;
			for (BlockWrap cw : conflictingSiblings) {
				// NEVER reference a block at/below the cutoff. The beacon is
				// rejected by checkRewardReferencedBlocks ("Referenced blocks are
				// below cutoff height"), so EVERY proposed beacon fails and the
				// confirmed chain freezes — observed on the prod L0 mesh, where
				// the deadlock-break kept forcing one below-cutoff sibling.
				// Skipping it leaves refs=0, which is VALID (a beacon with no
				// references) and lets the beacon confirm and advance the chain.
				if (cw.getBlock().getHeight() <= cutoffheight) {
					continue;
				}
				if (winner == null || cw.getBlockHash().compareTo(winner.getBlockHash()) < 0) {
					winner = cw;
				}
			}
			if (winner != null) {
				blocks.add(winner);
				existing.add(winner.getBlockHash());
				newRefs++;
				logger.info("addAllUnconfirmedBlocks deadlock-break: all {} scanned candidates conflicted; "
						+ "referencing single sibling {} (of {} conflicting) so its transactions confirm",
						scanned, winner.getBlockHash(), conflictingSiblings.size());
			}
		}
		long perfMs = System.currentTimeMillis() - perfStart;
		if (scanned >= PERF_SWEEP_LOG_MIN_SCANNED || perfMs > 1000) {
			logger.info(
					"addAllUnconfirmedBlocks: scanned={} refs={} skipped={} query={}ms load={}ms conflict={}ms "
							+ "prefetch={}ms loop={}ms grouping={}ms total={}ms",
					scanned, blocks.size(), skipped, queryMs, loadMs, conflictMs, conflictBreakdown[0],
					conflictBreakdown[1], conflictBreakdown[2], perfMs);
			// Rejection breakdown: where every scanned candidate went. Without
			// this the reason a proposer's beacon ends up with ~0 references
			// is invisible from outside (all counters zero while refs=0).
			logger.info("addAllUnconfirmedBlocks breakdown: scanned={} added={} skipExisting={} "
					+ "skipConfirmed={} skipNullWrap={} skipType={} skipConflict={} skipChain={} skipMissing={} "
					+ "lastBeaconReprocess={}",
					scanned, newRefs, skipExisting, skipConfirmed, skipNullWrap, skipType,
					skipConflict, skipChain, skipMissing, lastBeaconReprocess);
		}
		if (skipMissing > 0) {
			logger.info("addAllUnconfirmedBlocks: {} candidate(s) skipped for a locally missing dependency",
					skipMissing);
		}
	}

	/**
	 * True when a dependency that checkReferencedBlockRequirements / checkSolidity
	 * would demand at beacon connect is absent locally. Local solidity metadata is
	 * not proof of availability: a missing dependency must defer even a solid=2
	 * candidate, matching the fail-closed beacon-connect check.
	 */
	boolean hasMissingDependency(BlockWrap wrap, BlockStoreInterface store) throws BlockStoreException {
		Block block = wrap.getBlock();
		if (store.getBlockEvaluationsByhashs(block.getPrevBlockHash()) == null
				|| store.getBlockEvaluationsByhashs(block.getPrevBranchBlockHash()) == null) {
			return true;
		}
		if (cacheBlockService.isTxValidated(block.getHash())) {
			return false;
		}
		for (Sha256Hash req : getAllRequiredBlockHashes(block)) {
			if (store.getBlockEvaluationsByhashs(req) == null) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Sweep-scoped parsed-block memo: saved block bytes are immutable, but the
	 * sweep re-deserialized every still-unconfirmed batch block on EVERY slot
	 * (~330 ms CPU per 2000-tx PQ block). Scoped to this sweep path only —
	 * Block instances are NOT safe to share across all getBlockWrap callers
	 * (PoSTest#testDutyProtectionAcrossRestart fails with a global memo).
	 * Evaluation is still fetched fresh per call.
	 */
	// Bound by MEMORY, not ambition: a parsed 2000-tx PQ batch block is
	// ~15-20MB live, so even 1024 entries would pin ~20GB. The memo only has
	// to bridge from save to the NEXT sweep (<1 slot); 32 entries cover one
	// drain window (batch.minTx=50000 drains ~25 blocks) with headroom.
	private static final int PARSED_BLOCK_CACHE_MAX = 128;
	// LRU, not clear-on-full: the old map emptied ALL entries the moment it hit
	// the cap, so under a diverse working set it held almost nothing and every
	// sweep re-read + re-parsed blocks from the DB (the hot
	// `SELECT ... FROM blocks WHERE hash = ?`). Evicting only the eldest keeps
	// the same memory bound but retains the hot set.
	private static final Map<Sha256Hash, Block> PARSED_BLOCK_CACHE =
			Collections.synchronizedMap(new LinkedHashMap<Sha256Hash, Block>(PARSED_BLOCK_CACHE_MAX, 0.75f, true) {
				private static final long serialVersionUID = 1L;
				@Override
				protected boolean removeEldestEntry(Map.Entry<Sha256Hash, Block> eldest) {
					return size() > PARSED_BLOCK_CACHE_MAX;
				}
			});

	/**
	 * Registers a just-built block so the next sweep skips re-parsing it (the
	 * save path already holds the parsed instance; discarding it forced the
	 * sweep to pay the deserialize again on first encounter).
	 */
	public static void cacheParsedBlock(Block block) {
		if (block == null || block.getHash() == null) {
			return;
		}
		PARSED_BLOCK_CACHE.put(block.getHash(), block);
	}

	/**
	 * Drops every memoized parsed instance. Used when the underlying store is
	 * discarded: the memo is keyed by block hash only, so a block parsed before
	 * the reset would otherwise still be served from memory while its bytes are
	 * gone, making "does this hash resolve locally" answers inconsistent within
	 * a single store generation.
	 */
	public static void clearParsedBlockCache() {
		PARSED_BLOCK_CACHE.clear();
	}

	/**
	 * Returns the cached parsed instance for {@code hash}, or null. Callers
	 * must treat the returned block as shared/read-only — the cache exists so
	 * beacon-connect can skip re-decompressing multi-MB batch blocks.
	 */
	public static Block getCachedParsedBlock(Sha256Hash hash) {
		if (hash == null) {
			return null;
		}
		return PARSED_BLOCK_CACHE.get(hash);
	}

	private BlockWrap getCachedBlockWrap(Sha256Hash hash, BlockStoreInterface store) throws BlockStoreException {
		try {
			Block block = PARSED_BLOCK_CACHE.get(hash);
			if (block == null) {
				BlockWrap fresh = getBlockWrap(hash, store);
				if (fresh == null) {
					return null;
				}
				PARSED_BLOCK_CACHE.put(hash, fresh.getBlock());
				return fresh;
			}
			BlockEvaluation v = null;
			byte[] be = cacheBlockService.getBlockEvaluation(hash, store);
			if (be != null) {
				v = jsonmapper.readValue(be, BlockEvaluation.class);
			}
			if (v == null) {
				v = BlockEvaluation.buildInitial(block);
			}
			return new BlockWrap(block, v, networkParameters);
		} catch (BlockStoreException e) {
			throw e;
		} catch (Exception e) {
			throw new BlockStoreException(e);
		}
	}

	private boolean checkBlockReferenced(BlockWrap block, Set<BlockWrap> blocks) {
		for (BlockWrap b : blocks) {
			if (getReferencedBlockHashes(b.getBlock()).stream().anyMatch(p -> p.equals(block.getBlockHash()))) {
				return true;
			}
		}
		return false;
	}

	private boolean matchType(BlockWrap block, List<BlockType> blocktypes) {
		if (blocktypes == null)
			return true;
		for (BlockType type : blocktypes) {
			if (type.equals(block.getBlock().getBlockType())) {
				return true;
			}
		}
		return false;
	}

	private void addReferenced(BlockStoreInterface store, PriorityQueue<BlockWrap> blockQueue,
			Set<Sha256Hash> blockQueueSet, BlockWrap block) throws BlockStoreException {
		for (Sha256Hash req : getReferencedBlockHashes(block.getBlock())) {
			if (!blockQueueSet.contains(req)) {
				BlockWrap pred = getBlockWrap(req, store);
				if (pred != null) {
					addPredecessors(store, blockQueue, blockQueueSet, block);
				}
			}
		}
	}

	private void addPredecessors(BlockStoreInterface store, PriorityQueue<BlockWrap> blockQueue,
			Set<Sha256Hash> blockQueueSet, BlockWrap block) throws BlockStoreException {
		for (Sha256Hash req : getPredecessors(block.getBlock())) {
			if (!blockQueueSet.contains(req)) {
				BlockWrap pred = getBlockWrap(req, store);
				if (pred != null) {
					blockQueueSet.add(req);
					blockQueue.add(pred);
				}
			}
		}
	}

	protected boolean checkSpentAndConflict(Set<BlockWrap> allApproved, BlockWrap newBlock, boolean checkChainlength,
			BlockStoreInterface store) {
		Set<BlockWrap> allApprovedNewBlocks = new HashSet<>();

		allApprovedNewBlocks.addAll(allApproved);
		allApprovedNewBlocks.add(newBlock);

		boolean anySpentInputs = hasSpentInputs(allApprovedNewBlocks, checkChainlength, store);

		if (anySpentInputs) {
			return false;

		}

		long[] breakdown = sweepConflictBreakdown.get();
		long t = System.currentTimeMillis();
		boolean anyCandidateConflicts = allApprovedNewBlocks.stream().map(BlockWrap::toConflictCandidates)
				.flatMap(Collection::stream).collect(Collectors.groupingBy(ConflictCandidate::getConflictPoint))
				.values().stream().anyMatch(l -> l.size() > 1);
		breakdown[2] += System.currentTimeMillis() - t;
		return !anyCandidateConflicts;

	}

	public boolean hasSpentInputs(Set<BlockWrap> allApprovedNewBlocks, boolean checkChainlength,
			BlockStoreInterface store) {
		// Resolve every not-yet-cached TXOUT conflict candidate in a single
		// batched DB query instead of one round-trip per candidate per call.
		// The per-thread cache turns the repeated full-set walks in the
		// reference collection / connect paths into O(candidates) DB work per
		// beacon instead of O(setSize * candidates).
		long[] breakdown = sweepConflictBreakdown.get();
		boolean result = false;
		long prefetchStart = System.currentTimeMillis();
		try {
			prefetchTransactionOutputConflicts(allApprovedNewBlocks, checkChainlength, store);
			breakdown[0] += System.currentTimeMillis() - prefetchStart;
			long loopStart = System.currentTimeMillis();
			result = allApprovedNewBlocks.stream().map(BlockWrap::toConflictCandidates).flatMap(Collection::stream)
					.anyMatch(c -> {
						try {
							long m = hasConflictDependencyChainlength(c, checkChainlength, store);
							boolean re = hasConflictDependency(m, checkChainlength );
							if (re){
								logger.debug("hasSpentInputs {} m={} point={} block={}", c.getBlock().getBlock().toString(),
										m, c.getConflictPoint(), c.getBlock().getBlockHash());
							store.updateBlockEvaluationChainlength(c.getBlock().getBlock().getHash(), -1*m);
							// Park the conflict-dead block: solid=-1 drops it
							// from the sweep scan (requires solid > -1) and
							// conflictParked stops rehabilitation re-offering
							// it — war-relic candidates were re-parsed and
							// re-reconciled EVERY slot (measured 5-7 s of the
							// 12 s duty on ~40 dead candidates, starving
							// proposals). Transactions are re-pointed by
							// reconcileInvalidatedBlock below, so parking
							// loses nothing; a conflict cleared by a reorg
							// re-enters via new batch blocks from the mempool.
							conflictParked.add(c.getBlock().getBlock().getHash());
							store.updateBlockEvaluationSolid(c.getBlock().getBlock().getHash(), -1);
							cacheBlockService.evictBlockEvaluation(c.getBlock().getBlock().getHash());
							// A block whose inputs are already spent by a
							// confirmed twin is invalidated (negative
							// chainlength) but its transactions' status
							// records keep pointing at it, so getTransactionStatus
							// reports BATCHED forever even though the same
							// transaction confirmed in the winning block.
							// Reconcile: re-point to the confirmed block, else
							// mark DROPPED.
							reconcileInvalidatedBlock(c.getBlock(), store);
							}
								return re;
						} catch (BlockStoreException e) {
							logger.debug("hasSpentInputs exception", e);
							return true;
						}
					});
			breakdown[1] += System.currentTimeMillis() - loopStart;
		} catch (Exception e) {
			logger.debug("hasSpentInputs outer", e);
		}
		return result;
	}

	/**
	 * Reconciles the transaction-status records of a block that conflict
	 * detection just invalidated (chainlength set to a negative value because
	 * its inputs are already spent by a confirmed block).
	 *
	 * <p>The reorg path reconciles statuses via
	 * {@code unconfirmBlocks} (DROPPED + re-mempool), but this invalidation
	 * path never did, so a double-batched transaction kept pointing at the
	 * orphaned block and {@code getTransactionStatus} reported BATCHED forever
	 * even though the SAME transaction confirmed in the winning twin block.
	 * Here: if the transaction confirmed in another block, re-point its status
	 * to that confirmed block; otherwise mark it DROPPED (it is on an invalid
	 * branch and must not read as pending).
	 */
	public void reconcileInvalidatedBlock(BlockWrap blockWrap, BlockStoreInterface store) {
		Block block = blockWrap.getBlock();
		if (block == null || block.getTransactions() == null) {
			return;
		}
		for (Transaction tx : block.getTransactions()) {
			if (tx.isCoinBase() || tx.getInputs() == null || tx.getInputs().isEmpty()) {
				continue;
			}
			try {
				Sha256Hash confirmedBlock = store.getConfirmedBlockForTransaction(tx.getHash());
				if (confirmedBlock != null) {
					// The same transaction confirmed in the winning twin block:
					// re-point its status there so getTransactionStatus reads
					// CONFIRMED instead of BATCHED-on-the-orphan forever.
					net.bigtangle.core.BlockEvaluation ev = store.getBlockEvaluationsByhashs(confirmedBlock);
					TransactionStatusRecord.mark(store, tx, TransactionStatus.CONFIRMED, confirmedBlock,
							ev == null ? null : ev.getChainlength(), networkParameters);
					logger.debug("reconcileInvalidatedBlock: tx {} re-pointed to confirmed block {}", tx.getHash(),
							confirmedBlock);
					continue;
				}
				// Not confirmed anywhere. Only act when the status currently
				// points at THIS invalidated block; a status owned by another
				// still-unconfirmed block (e.g. a re-batch) must be left
				// untouched so its own confirmation still applies.
				TransactionStatusRecord record = store.getTransactionStatus(tx.getHash());
				if (record != null && record.getBlockHash() != null
						&& record.getBlockHash().equals(block.getHash())) {
					// The block lost a twin/conflict race, but most of its
					// transactions are unique to it: re-admit them so the node can
					// batch them again (reSubmit re-runs verification, so a tx
					// whose inputs really are spent by the winner is rejected and
					// stays out). Marking them DROPPED here lost ~75% of a
					// 2000-tx burst permanently.
					boolean requeued = false;
					// Only recover while the pool has room: a node that is
					// itself lagging must not drown in a re-queued burst (its
					// batching then starves block production). Skipped txs keep
					// their DROPPED status, as before.
					net.bigtangle.server.service.MempoolService pool = mempool();
					if (pool != null && mempoolHasRoom()) {
						try {
							// Re-queue WITHOUT rewriting the status: one that actually
							// confirmed in the winning twin is rejected at
							// drain (its inputs are spent) and must keep its
							// CONFIRMED status; a genuinely orphaned one gets
							// BATCHED/CONFIRMED when the node batches it again.
							// Use the invalid-block entry point: the status still
							// points at this (invalid) block and is BATCHED, which
							// reSubmit's sealed guard would refuse.
							pool.reSubmitFromInvalidBlock(tx, store);
							requeued = true;
							logger.debug("reconcileInvalidatedBlock: tx {} re-queued from invalid block {}",
									tx.getHash(), block.getHash());
						} catch (Exception e) {
							logger.debug("reconcileInvalidatedBlock: tx {} cannot be re-queued: {}",
									tx.getHash(), e.toString());
						}
					}
					if (!requeued) {
						TransactionStatusRecord.mark(store, tx, TransactionStatus.DROPPED, block.getHash(), null,
								networkParameters);
						logger.debug("reconcileInvalidatedBlock: tx {} marked DROPPED (invalid branch)",
								tx.getHash());
					}
				}
			} catch (Exception e) {
				logger.debug("reconcileInvalidatedBlock failed for tx {}: {}", tx.getHash(), e.getMessage());
			}
		}
	}

	/**
	 * Warms the per-thread {@link #conflictCache} for every TXOUT conflict
	 * candidate of {@code blocks} with one batched UTXO query. Candidates that
	 * the current thread already resolved are left untouched, so repeated calls
	 * on a growing set only fetch the newly-added candidates.
	 */
	private void prefetchTransactionOutputConflicts(Set<BlockWrap> blocks, boolean checkChainlength,
			BlockStoreInterface store) throws BlockStoreException {
		Map<String, Long> cache = conflictCache.get();
		long collectStart = System.currentTimeMillis();
		Set<TransactionOutPoint> outpoints = new HashSet<>();
		Map<TransactionOutPoint, BlockWrap> firstClaimant = new HashMap<>();
		for (BlockWrap bw : blocks) {
			for (ConflictCandidate c : bw.toConflictCandidates()) {
				if (c.getConflictPoint().getType() == ConflictPoint.ConflictType.TXOUT) {
					TransactionOutPoint op = c.getConflictPoint().getConnectedOutpoint();
					String key = "TXOUT:" + op.getBlockHash() + ":" + op.getTxHash() + ":" + op.getIndex();
					if (!cache.containsKey(key)) {
						outpoints.add(op);
						firstClaimant.putIfAbsent(op, bw);
					}
				}
			}
		}
		long collectMs = System.currentTimeMillis() - collectStart;
		if (outpoints.isEmpty()) {
			return;
		}
		long dbStart = System.currentTimeMillis();
		// Lean read: conflict resolution only needs spent/confirmed/spenderblockhash
		// per outpoint, not the full output row (scriptbytes, memo, ...).
		Map<TransactionOutPoint, OutputSpentStatus> utxos = store.getOutputSpentStatus(outpoints);
		long dbMs = System.currentTimeMillis() - dbStart;
		long fillStart = System.currentTimeMillis();
		Set<Sha256Hash> spenderHashes = new HashSet<>();
		for (OutputSpentStatus u : utxos.values()) {
			if (u.spenderBlockHash() != null) {
				spenderHashes.add(u.spenderBlockHash());
			}
		}
		Map<Sha256Hash, BlockWrap> spenderWraps = new HashMap<>();
		if (!spenderHashes.isEmpty()) {
			List<Sha256Hash> spenderList = new ArrayList<>(spenderHashes);
			for (int i = 0; i < spenderList.size(); i += 1500) {
				List<Sha256Hash> sub = spenderList.subList(i, Math.min(spenderList.size(), i + 1500));
				for (BlockWrap w : store.getBlockWraps(sub)) {
					spenderWraps.put(w.getBlockHash(), w);
				}
			}
		}
		for (Map.Entry<TransactionOutPoint, OutputSpentStatus> e : utxos.entrySet()) {
			TransactionOutPoint op = e.getKey();
			String key = "TXOUT:" + op.getBlockHash() + ":" + op.getTxHash() + ":" + op.getIndex();
			if (cache.containsKey(key)) {
				continue;
			}
			BlockWrap claimant = firstClaimant.get(op);
			cache.put(key, claimant == null ? NoConflict
					: spentByOther(claimant, e.getValue(), spenderWraps, checkChainlength));
		}
		long fillMs = System.currentTimeMillis() - fillStart;
		long fallbackStart = System.currentTimeMillis();
		int fallbackCount = 0;
		// Outpoints with no outputs row: replicate checkUTXOSpent's fallback
		// (load the creating block and solidify it). Only reached for outputs
		// whose creating block is not yet saved.
		for (TransactionOutPoint op : outpoints) {
			String key = "TXOUT:" + op.getBlockHash() + ":" + op.getTxHash() + ":" + op.getIndex();
			if (cache.containsKey(key)) {
				continue;
			}
			BlockWrap claimant = firstClaimant.get(op);
			if (claimant == null) {
				cache.put(key, NoConflict);
				continue;
			}
			for (ConflictCandidate c : claimant.toConflictCandidates()) {
				if (c.getConflictPoint().getType() == ConflictPoint.ConflictType.TXOUT
						&& op.equals(c.getConflictPoint().getConnectedOutpoint())) {
					cache.put(key, checkUTXOSpent(c, checkChainlength, store));
					fallbackCount++;
					break;
				}
			}
		}
		long fallbackMs = System.currentTimeMillis() - fallbackStart;
		if (outpoints.size() >= 1000) {
			logger.info("prefetch: newOutpoints={} collect={}ms db={}ms fill={}ms fallback={}ms ({} rows)",
					outpoints.size(), collectMs, dbMs, fillMs, fallbackMs, fallbackCount);
		}
	}

	/**
	 * Mirrors {@link #checkUTXOSpent}'s non-null branch plus
	 * {@link #checkSpentByOther} against a batched-fetched UTXO row, so the
	 * prefetch resolves the same {@code long} result the per-candidate path
	 * would compute without extra DB round-trips.
	 */
	private long spentByOther(BlockWrap claimant, OutputSpentStatus utxo, Map<Sha256Hash, BlockWrap> spenderWraps,
			boolean checkChainlength) {
		Sha256Hash spender = utxo.spenderBlockHash();
		if (claimant.getBlockHash().equals(spender)) {
			if (utxo.confirmed())
				return NoConflict;
		} else if (spender != null) {
			BlockWrap conflictBlock = spenderWraps.get(spender);
			if (conflictBlock == null)
				return NoConflict;
			if (checkChainlength) {
				if (conflictBlock.getBlockEvaluation().getChainlength() > 0) {
					return conflictBlock.getBlockEvaluation().getChainlength();
				}
			} else {
				if (conflictBlock.getBlockEvaluation().getChainlength() > 0)
					return conflictBlock.getBlockEvaluation().getChainlength();
				if (conflictBlock.getBlockEvaluation().isConfirmed())
					return ConflictWithConfirmed;
			}
		}
		return NoConflict;
	}

	/**
	 * Recursively adds the specified block and its approved blocks to the
	 * collection. startingBlock is an approval of a block from blocks, it will add
	 * other DAG block to the given blocks. The conflict is not check here, will be
	 * check later. blocks <-- startingBlock --> add predecessors + required inputs
	 */
	public void addRequiredUnconfirmedBlocksTo(Collection<BlockWrap> blocks, BlockWrap startingBlock, long cutoffHeight,
			BlockStoreInterface store) throws BlockStoreException {

		PriorityQueue<BlockWrap> blockQueue = new PriorityQueue<>(
				Comparator.comparingLong((BlockWrap b) -> b.getBlockEvaluation().getHeight()).reversed());
		Set<Sha256Hash> blockQueueSet = new HashSet<>();
		blockQueue.add(startingBlock);
		blockQueueSet.add(startingBlock.getBlockHash());
		// continue will skip this block as start

		while (!blockQueue.isEmpty()) {
			BlockWrap block = blockQueue.poll();
			blockQueueSet.remove(block.getBlockHash());

			// Nothing added if already in set or confirmed
			if (block.getBlockEvaluation().getChainlength() >= 0 || block.getBlockEvaluation().isConfirmed()
					|| blocks.contains(block))
				continue;

			// Check if the block is in cutoff and not in chain
			if (block.getBlock().getHeight() <= cutoffHeight && block.getBlockEvaluation().getChainlength() < 0) {
				continue;
			}
			// Check if the block is solid,
			if (block.getBlockEvaluation().getSolid() < 0) {
				continue;
			}
			// Add this block.
			blocks.add(block);

			addPredecessors(store, blockQueue, blockQueueSet, block);
			addReferenced(store, blockQueue, blockQueueSet, block);
			checkRequiredBlock(store, blockQueueSet, block);
		}

	}

	/*
	 * if a required Block is missing raise InfeasiblePrototypeException
	 */
	private void checkRequiredBlock(BlockStoreInterface store, Set<Sha256Hash> blockQueueSet, BlockWrap block)
			throws BlockStoreException {
		for (Sha256Hash req : getAllRequiredBlockHashes(block.getBlock())) {
			if (!blockQueueSet.contains(req)) {
				BlockWrap pred = getBlockWrap(req, store);
				if (pred == null) {
					throw new InfeasiblePrototypeException("missing required Block with hash= " + req.toString());
				}
			}
		}
	}

	public boolean hasConflictDependency(long re, boolean checkChainlength )
			throws BlockStoreException {
	 
		if (re == NoConflict)
			return false;
		else {
			if (checkChainlength)
				return re > ConflictWithConfirmed;
			else
				return re >= ConflictWithConfirmed;
		}

	}

	/*
	 * check, if the inputs/prev is spent by other
	 * 
	 * Input/previous = spent by myself: return true if Input/previous is confirmed,
	 * return true for unconfirmed Input/previous = spent by other = true if
	 * Input/previous is confirmed or chainlength
	 * 
	 * checkChainlength is the check inputs/prev spent by other in chainlength, ignore
	 * only confirmed
	 * 
	 * 
	 */
	public long hasConflictDependencyChainlength(ConflictCandidate c, boolean checkChainlength, BlockStoreInterface store)
			throws BlockStoreException {
		Map<String, Long> cache = conflictCache.get();
		SpentBlockData s;
		switch (c.getConflictPoint().getType()) {
		case TXOUT:
			TransactionOutPoint op = c.getConflictPoint().getConnectedOutpoint();
			String key = "TXOUT:" + op.getBlockHash() + ":" + op.getTxHash() + ":" + op.getIndex();
			Long cached = cache.get(key);
			if (cached != null) return cached;
			long txoutResult = checkUTXOSpent(c, checkChainlength, store);
			cache.put(key, txoutResult);
			return txoutResult;
		case TOKENISSUANCE:
			final Token connectedToken = c.getConflictPoint().getConnectedToken();
			if (connectedToken.getTokenindex() == 0) {
				if (checkChainlength)
					return NoConflict;
				else { if (store.getTokenAnyConfirmed(connectedToken.getTokenid(), connectedToken.getTokenindex()))
					return ConflictWithConfirmed;
				 else
					return NoConflict;
				}
			}
			s = store.getTokenSpent(connectedToken.getPrevblockhash());
			if (s == null)
				return NoConflict;
			else
				return checkSpentByOther(c, checkChainlength, s, store);
		case REWARDISSUANCE:
			if (store.getRewardSpent(c.getConflictPoint().getConnectedReward().getPrevRewardHash()))
				return ConflictWithConfirmed;
			else
				return NoConflict;

		case DOMAINISSUANCE:
			// exception for the block
			final Token connectedDomainToken = c.getConflictPoint().getConnectedDomainToken();
			if (store.getDomainIssuingConfirmedBlock(connectedDomainToken.getTokenname(),
					connectedDomainToken.getDomainNameBlockHash(), connectedDomainToken.getTokenindex()) != null)
				return ConflictWithConfirmed;
			else
				return NoConflict;
		case POLICYISSUANCE: {
			StablecoinPolicy connectedPolicy = c.getConflictPoint().getConnectedPolicy();
			Sha256Hash confirmed = StablecoinPolicySupport.confirmedPolicyBlockHash(store,
					connectedPolicy.getTokenid(), connectedPolicy.getPolicyversion());
			if (confirmed == null || confirmed.equals(c.getBlock().getBlockHash())) {
				return NoConflict;
			}
			BlockWrap conflictBlock = getBlockWrap(confirmed, store);
			if (conflictBlock == null) {
				return NoConflict;
			}
			long conflictChainlength = conflictBlock.getBlockEvaluation().getChainlength();
			if (conflictChainlength > 0) {
				return conflictChainlength;
			}
			return checkChainlength ? NoConflict : ConflictWithConfirmed;
		}
		case CONTRACTEXECUTE:
			return checkContractSpentByOther(c, checkChainlength, store);
		case ORDEREXECUTE:
			return checkOrderSpent(c, checkChainlength, store);
		default:
			throw new RuntimeException("Not Implemented");
		}
	}

	private long checkSpentByOther(ConflictCandidate c, boolean checkChainlength, SpentBlock prev,
			BlockStoreInterface store) throws BlockStoreException {
		if (c.getBlock().getBlockHash().equals(prev.getSpenderBlockHash())) {
			if (prev.isConfirmed())
				return NoConflict;
		} else {
			// other with conflict
			if (prev.getSpenderBlockHash() != null) {
				BlockWrap conflictBlock = getBlockWrap(prev.getSpenderBlockHash(), store);
				if (conflictBlock == null)
					return NoConflict;
				if (checkChainlength) {
					if (conflictBlock.getBlockEvaluation().getChainlength() > 0) {
						return conflictBlock.getBlockEvaluation().getChainlength();
					}
				} else {
					if (conflictBlock.getBlockEvaluation().getChainlength() > 0)
						return conflictBlock.getBlockEvaluation().getChainlength();
					if (conflictBlock.getBlockEvaluation().isConfirmed())
						return ConflictWithConfirmed;
				}
			}
		}
		return NoConflict;
	}

	private long checkContractSpentByOther(ConflictCandidate c, boolean checkChainlength, BlockStoreInterface store)
			throws BlockStoreException {
		final ContractExecutionResult connectedContracExecute = c.getConflictPoint().getConnectedContractExecute();
		// check spent by other chainlength or confirm
		List<Contractresult> allWithPrev = store.getContractresultWithPrev(connectedContracExecute.getPrevblockhash());
		for (Contractresult s : allWithPrev) {
			if (!c.getBlock().getBlockHash().equals(s.getBlockHash())) {
				if (!c.getBlock().getBlockHash().equals(s.getSpenderBlockHash())) {
					if (checkChainlength) {
						if (s.getChainlength() > 0) {
							return s.getChainlength();
						}
					} else {
						if (s.getChainlength() > 0)
							return s.getChainlength();
						if (s.isConfirmed())
							return ConflictWithConfirmed;
					}
				}
			}
		}
		// check myself
		for (Contractresult s : allWithPrev) {
			if (c.getBlock().getBlockHash().equals(s.getBlockHash())) {
				return NoConflict;
			}
		}
		// the referenced check
		return checkReferencedBlocksConflictDependency(
				c.getConflictPoint().getConnectedContractExecute().getReferencedBlocks(), checkChainlength, store);
	}

	private long checkReferencedBlocksConflictDependency(Set<Sha256Hash> referencedBlocks, boolean checkChainlength,
			BlockStoreInterface store) throws BlockStoreException {
		for (Sha256Hash ref : referencedBlocks) {
			BlockWrap refBlock = getBlockWrap(ref, store);
			if (refBlock == null)
				return NoConflict;
			for (ConflictCandidate r : refBlock.toConflictCandidates()) {
				long check = hasConflictDependencyChainlength(r, checkChainlength, store);
				if (check > NoConflict)
					return check;
			}
		}
		return NoConflict;
	}

	private long checkOrderSpent(ConflictCandidate c, boolean checkChainlength, BlockStoreInterface store)
			throws BlockStoreException {
		final OrderExecutionResult connectedContracExecute = c.getConflictPoint().getConnectedOrderExecute();
		List<Orderresult> allWithPrev = store.getOrderresultWithPrev(connectedContracExecute.getPrevblockhash());
		for (Orderresult s : allWithPrev) {
			if (!c.getBlock().getBlockHash().equals(s.getBlockHash())) {
				if (!c.getBlock().getBlockHash().equals(s.getSpenderBlockHash())) {
					if (checkChainlength) {
						if (s.getChainlength() > 0) {
							return s.getChainlength();
						}
					} else {
						if (s.getChainlength() > 0)
							return s.getChainlength();
						if (s.isConfirmed())
							return ConflictWithConfirmed;
					}
				}
			}
		}
		for (Orderresult s : allWithPrev) {
			if (c.getBlock().getBlockHash().equals(s.getBlockHash())) {
				return NoConflict;
			}
		}
		// the referenced check
		return checkReferencedBlocksConflictDependency(connectedContracExecute.getReferencedBlocks(), checkChainlength,
				store);
	}

	/*
	 * check, if the inputs/prev is confirmed
	 */
	private boolean checkUsedConfirmed(ConflictCandidate c, BlockStoreInterface store) throws BlockStoreException {
		SpentBlockData s;
		switch (c.getConflictPoint().getType()) {
		case TXOUT:
			return getUTXOConfirmed(c.getConflictPoint().getConnectedOutpoint(), store);
		case TOKENISSUANCE:
			final Token connectedToken = c.getConflictPoint().getConnectedToken();
			if ((connectedToken != null ? connectedToken.getTokenindex() : 0) == 0)
				return true;
			if (connectedToken == null)
				return false;
			s = store.getTokenSpent(connectedToken.getPrevblockhash());
			if (s == null)
				return false;
			else
				return s.isConfirmed();

		case REWARDISSUANCE:
			return store.getRewardConfirmed(c.getConflictPoint().getConnectedReward().getPrevRewardHash());
		case DOMAINISSUANCE:

			final Token connectedDomainToken = c.getConflictPoint().getConnectedDomainToken();
			s = store.getTokenSpent(Sha256Hash.wrap(connectedDomainToken.getDomainNameBlockHash()));
			if (s == null)
				return false;
			else
				return s.isConfirmed();
		case CONTRACTEXECUTE:
			final ContractExecutionResult connectedContractExecute = c.getConflictPoint().getConnectedContractExecute();
			if (Sha256Hash.ZERO_HASH.equals(connectedContractExecute.getPrevblockhash()))
				return true;
			Contractresult b = store.getContractresult(connectedContractExecute.getPrevblockhash());
			if (b != null)
				return b.isConfirmed();
			return false;
		case ORDEREXECUTE:
			final OrderExecutionResult connectedOrderExecute = c.getConflictPoint().getConnectedOrderExecute();
			if (Sha256Hash.ZERO_HASH.equals(connectedOrderExecute.getPrevblockhash()))
				return true;
			Orderresult a = store
					.getOrderResult(connectedOrderExecute != null ? connectedOrderExecute.getPrevblockhash() : null);
			if (a != null)
				return a.isConfirmed();
			return false;
		case POLICYISSUANCE:
			StablecoinPolicy connectedPolicy = c.getConflictPoint().getConnectedPolicy();
			return StablecoinPolicySupport.confirmedPolicyBlockHash(store, connectedPolicy.getTokenid(),
					connectedPolicy.getPolicyversion()) != null;

		default:
			throw new RuntimeException("not implemented");
		}
	}

	/*
	 * toConflictCandidates() takes all the inputs from transaction and read the
	 * input.getOutPoint() or the prev of chained data as token and Execution The
	 * conflitcs will be if there is other transaction spent my input or my prev
	 * chained execution or the input/prev is not confirmed.
	 */
	public boolean findBlockWithSpentOrUnconfirmedInputs(Set<BlockWrap> blocks, BlockStoreInterface store) {
		// Collect all TXOUT candidates, grouped by (blockhash, txhash) for batch DB query
		List<ConflictCandidate> nonTxCandidates = new ArrayList<>();
		Map<String, List<ConflictCandidate>> txCandidatesByKey = new HashMap<>();
		for (BlockWrap bw : blocks) {
			for (ConflictCandidate c : bw.toConflictCandidates()) {
				if (c.getConflictPoint().getType() == ConflictPoint.ConflictType.TXOUT) {
					TransactionOutPoint op = c.getConflictPoint().getConnectedOutpoint();
					String groupKey = op.getBlockHash() + ":" + op.getTxHash();
					txCandidatesByKey.computeIfAbsent(groupKey, k -> new ArrayList<>()).add(c);
				} else {
					nonTxCandidates.add(c);
				}
			}
		}
		// Batch-query each (blockhash, txhash) group
		Map<String, Long> cache = conflictCache.get();
		for (Map.Entry<String, List<ConflictCandidate>> entry : txCandidatesByKey.entrySet()) {
			List<ConflictCandidate> group = entry.getValue();
			TransactionOutPoint first = group.get(0).getConflictPoint().getConnectedOutpoint();
			Sha256Hash blockHash = first.getBlockHash();
			Sha256Hash txHash = first.getTxHash();
			List<Long> indices = group.stream()
					.map(c -> c.getConflictPoint().getConnectedOutpoint().getIndex())
					.collect(Collectors.toList());
			Map<Long, UTXO> utxos;
			try {
				utxos = store.getTransactionOutputs(blockHash, txHash, indices);
			} catch (BlockStoreException e) {
				continue;
			}
			for (ConflictCandidate c : group) {
				long idx = c.getConflictPoint().getConnectedOutpoint().getIndex();
				String cacheKey = "TXOUT:" + blockHash + ":" + txHash + ":" + idx;
				UTXO utxo = utxos.get(idx);
				if (utxo == null) {
					cache.put(cacheKey, -10L);
				} else {
					boolean spentByOther = utxo.getSpenderBlockHash() != null
							&& !c.getBlock().getBlockHash().equals(utxo.getSpenderBlockHash())
							&& utxo.isSpent();
					long result = spentByOther ? -5L : (utxo.isConfirmed() ? -10L : -10L);
					cache.put(cacheKey, result);
				}
			}
		}
		// Process all candidates: TXOUT use cache, others use individual calls
		for (ConflictCandidate c : nonTxCandidates) {
			try {
				long m = hasConflictDependencyChainlength(c, false, store);
				if (hasConflictDependency(m, false)) return true;
			} catch (BlockStoreException e) {
			}
		}
		for (Map.Entry<String, List<ConflictCandidate>> entry : txCandidatesByKey.entrySet()) {
			for (ConflictCandidate c : entry.getValue()) {
				TransactionOutPoint op = c.getConflictPoint().getConnectedOutpoint();
				String cacheKey = "TXOUT:" + op.getBlockHash() + ":" + op.getTxHash() + ":" + op.getIndex();
				Long m = cache.get(cacheKey);
				try {
					if (m != null && hasConflictDependency(m, false)) return true;
				} catch (BlockStoreException e) {
				}
			}
		}
		return false;
	}

	/**
	 * Resolves all conflicts such that the confirmed set is compatible with all
	 * blocks remaining in the set of blocks.
	 * 
	 * @param blocksToAdd the set of blocks to add to the current chainlength
	 */
	public void resolveAllConflicts(Set<BlockWrap> blocksToAdd, long cutoffHeight, BlockStoreInterface store)
			throws BlockStoreException {
		// Cutoff: Remove if predecessors neither in chainlength nor to be
		// confirmed
		removeWhereUnconfirmedRequirements(blocksToAdd, store);

		// Remove ineligible blocks, i.e. only reward blocks
		// since they follow a different logic
		removeWhereIneligible(blocksToAdd, store);

		// Remove blocks and their approvers that have at least one input
		// with its corresponding output not confirmed yet
		removeWhereUsedOutputsUnconfirmed(blocksToAdd, store);

		// Resolve conflicting block combinations:
		// Disallow conflicts with chainlength blocks,
		// i.e. remove those whose input is already spent by such blocks
		removeChainlengthConflicts(blocksToAdd, store);

		// Then resolve conflicts between non-chainlength + new candidates
		removeTemporaryConflicts(blocksToAdd, cutoffHeight, store);

	}

	/**
	 * Remove blocks from blocksToAdd that miss their required predecessors, i.e.
	 * the predecessors are not confirmed or in blocksToAdd.
	 *
	 */
	private void removeWhereUnconfirmedRequirements(Set<BlockWrap> blocksToAdd, BlockStoreInterface store)
			throws BlockStoreException {
		Iterator<BlockWrap> iterator = blocksToAdd.iterator();
		while (iterator.hasNext()) {
			BlockWrap b = iterator.next();
			List<BlockWrap> allRequirements = getAllBlocksFromHash(getAllRequiredBlockHashes(b.getBlock(), false),
					store);
			for (BlockWrap req : allRequirements) {
				if (!req.getBlockEvaluation().isConfirmed() && !blocksToAdd.contains(req)) {
					iterator.remove();
					break;
				}
			}
		}
	}

	/**
	 * Remove blocks from blocksToAdd that are currently locally ineligible.
	 *
	 */
	public void removeWhereIneligible(Set<BlockWrap> blocksToAdd, BlockStoreInterface store) {
		findWhereCurrentlyIneligible(blocksToAdd).forEach(b -> {
			try {
				removeBlockAndApproversFrom(blocksToAdd, b, store);
			} catch (BlockStoreException e) {
				throw new RuntimeException(e);
			}
		});
	}

	/**
	 * Find blocks from blocksToAdd that are currently locally ineligible.
	 *
	 */
	private Set<BlockWrap> findWhereCurrentlyIneligible(Set<BlockWrap> blocksToAdd) {
		return blocksToAdd.stream().filter(b -> b.getBlock().getBlockType() == BlockType.BLOCKTYPE_BEACON)
				.collect(Collectors.toSet());
	}

	/**
	 * Remove blocks from blocksToAdd that have at least one used output not
	 * confirmed yet. They may however be spent already, since this leads to
	 * conflicts.
	 *
	 */
	public void removeWhereUsedOutputsUnconfirmed(Set<BlockWrap> blocksToAdd, BlockStoreInterface store) {
		// Confirmed blocks are always ok
		new HashSet<>(blocksToAdd).stream().filter(b -> !b.getBlockEvaluation().isConfirmed())
				.flatMap(b -> b.toConflictCandidates().stream()).filter(c -> {
					try {
						boolean re = !checkUsedConfirmed(c, store);
						// if(re) logger.debug( "checkUsedConfirmed"+c.toString());
						return re;
					} catch (BlockStoreException e) {
						throw new RuntimeException(e);
					}
				}).forEach(c -> {
					try {
						removeBlockAndApproversFrom(blocksToAdd, c.getBlock(), store);
					} catch (BlockStoreException e) {
						throw new RuntimeException(e);
					}
				});
	}

	public void removeChainlengthConflicts(Set<BlockWrap> blocksToAdd, BlockStoreInterface store)
			throws BlockStoreException {
		// Find all conflict candidates in blocks to add
		List<ConflictCandidate> conflicts = blocksToAdd.stream().map(BlockWrap::toConflictCandidates)
				.flatMap(Collection::stream).collect(Collectors.toList());

		// Find only those that are spent
		filterSpent(conflicts, store);

		// Drop any spent by chainlength
		for (ConflictCandidate c : conflicts) {
			// Find the spending block we are competing with
			BlockWrap chainlengthBlock = getSpendingBlock(c, store);

			// If it is pruned or a chainlength, we drop the blocks
			if (chainlengthBlock == null || chainlengthBlock.getBlockEvaluation().getChainlength() != -1) {
				removeBlockAndApproversFrom(blocksToAdd, c.getBlock(), store);
			}
		}
	}

	/*
	 * all blocks with conflict from chainlength will be set as solid= -chainlength. At
	 * revert of the chainlength, will be reset solid = 0 as initial all blocks with
	 * conflicts with chainlength block will be not added to DAG process
	 */
	public void updateChainlengthConflicts(Set<BlockWrap> blocksToAdd, BlockStoreInterface store)
			throws BlockStoreException {
		// Find all conflict candidates in blocks to add
		List<ConflictCandidate> conflicts = blocksToAdd.stream().map(BlockWrap::toConflictCandidates)
				.flatMap(Collection::stream).collect(Collectors.toList());

		// Drop any spent by chainlength
		for (ConflictCandidate c : conflicts) {
			// Find the spending block we are competing with
			long m = hasConflictDependencyChainlength(c, true, store);
			if (m > ConflictWithConfirmed)
				store.updateBlockEvaluationSolid(c.getBlock().getBlockHash(), -1 * m);
		}

	}

	/**
	 * Resolves conflicts between non-chainlength blocks and candidates
	 *
	 */
	private void removeTemporaryConflicts(Set<BlockWrap> blocksToAdd, long cutoffHeight, BlockStoreInterface store)
			throws BlockStoreException {
		HashSet<ConflictCandidate> conflictingOutPoints = new HashSet<>();
		HashSet<BlockWrap> conflictingConfirmedBlocks = new HashSet<>();

		// Find all conflicts in the new blocks + confirmed blocks
		findFixableConflicts(blocksToAdd, conflictingOutPoints, conflictingConfirmedBlocks, store);

		// Resolve all conflicts by grouping by UTXO ordered by descending
		// rating
		HashSet<BlockWrap> losingBlocks = resolveTemporaryConflicts(conflictingOutPoints, blocksToAdd, cutoffHeight,
				store);

		// For confirmed blocks that have been eliminated call disconnect
		// procedure
		HashSet<Sha256Hash> traversedUnconfirms = new HashSet<>();
		for (BlockWrap b : conflictingConfirmedBlocks.stream().filter(losingBlocks::contains).toList()) {
			unconfirm(b, traversedUnconfirms, -1, store);
		}

		// For candidates that have been eliminated (conflictingOutPoints in
		// blocksToAdd \ winningBlocks) remove them from blocksToAdd
		for (BlockWrap b : losingBlocks) {
			removeBlockAndApproversFrom(blocksToAdd, b, store);
		}
	}

	/**
	 * Resolve all conflicts by grouping by UTXO ordered by descending rating.
	 * 
	 * @return losingBlocks: blocks that have been removed due to conflict
	 *         resolution
	 */
	private HashSet<BlockWrap> resolveTemporaryConflicts(Set<ConflictCandidate> conflictingOutPoints,
			Set<BlockWrap> blocksToAdd, long cutoffHeight, BlockStoreInterface store) throws BlockStoreException {
		// Initialize blocks that will/will not survive the conflict resolution
		HashSet<BlockWrap> initialBlocks = conflictingOutPoints.stream().map(ConflictCandidate::getBlock)
				.collect(Collectors.toCollection(HashSet::new));
		HashSet<BlockWrap> winningBlocks = new HashSet<>(blocksToAdd);
		for (BlockWrap winningBlock : initialBlocks) {
			addRequiredUnconfirmedBlocksTo(winningBlocks, winningBlock, cutoffHeight, store);
			addConfirmedApproversTo(winningBlocks, winningBlock, store);
		}
		HashSet<BlockWrap> losingBlocks = new HashSet<>(winningBlocks);

		// Sort conflicts internally by descending rating, then cumulative
		// weight.
		Supplier<TreeSet<ConflictCandidate>> conflictTreeSetSupplier = getTreeSetSupplier();

		Map<Object, TreeSet<ConflictCandidate>> conflicts = conflictingOutPoints.stream().collect(Collectors
				.groupingBy(ConflictCandidate::getConflictPoint, Collectors.toCollection(conflictTreeSetSupplier)));

		// Sort conflicts among each other by descending max(rating).
		Supplier<TreeSet<TreeSet<ConflictCandidate>>> conflictsTreeSetSupplier = getSetSupplier();

		TreeSet<TreeSet<ConflictCandidate>> sortedConflicts = conflicts.values().stream()
				.collect(Collectors.toCollection(conflictsTreeSetSupplier));

		// Now handle conflicts by descending max(rating)
		for (TreeSet<ConflictCandidate> conflict : sortedConflicts) {
			// Take the block with the maximum rating in this conflict that is
			// still in winning Blocks
			ConflictCandidate maxRatingPair = null;
			for (ConflictCandidate c : conflict) {
				if (winningBlocks.contains(c.getBlock())) {
					maxRatingPair = c;
					break;
				}
			}

			// If such a block exists, this conflict is resolved by eliminating
			// all other blocks in this conflict from winning blocks
			if (maxRatingPair != null) {
				for (ConflictCandidate c : conflict) {
					if (c != maxRatingPair) {
						removeBlockAndApproversFrom(winningBlocks, c.getBlock(), store);
					}
				}
			}
		}

		losingBlocks.removeAll(winningBlocks);

		return losingBlocks;
	}

	@NotNull
	private Supplier<TreeSet<TreeSet<ConflictCandidate>>> getSetSupplier() {
		Comparator<TreeSet<ConflictCandidate>> byDescendingSetRating = getConflictSetComparator()

				.thenComparingLong(
						(TreeSet<ConflictCandidate> s) -> -s.first().getBlock().getBlockEvaluation().getInsertTime())
				.thenComparing(
						(TreeSet<ConflictCandidate> s) -> s.first().getBlock().getBlockEvaluation().getBlockHash())
				.reversed();

		return () -> new TreeSet<>(byDescendingSetRating);
	}

	@NotNull
	private Supplier<TreeSet<ConflictCandidate>> getTreeSetSupplier() {
		Comparator<ConflictCandidate> byDescendingRating = getConflictComparator()
				.thenComparingLong((ConflictCandidate e) -> -e.getBlock().getBlockEvaluation().getInsertTime())
				.thenComparing((ConflictCandidate e) -> e.getBlock().getBlockEvaluation().getBlockHash()).reversed();

		return () -> new TreeSet<>(byDescendingRating);
	}

	private Comparator<TreeSet<ConflictCandidate>> getConflictSetComparator() {
		return (o1, o2) -> 0;
	}

	private Comparator<ConflictCandidate> getConflictComparator() {
		return (o1, o2) -> 0;
	}

	/**
	 * Finds conflicts in blocksToAdd itself and with the confirmed blocks.
	 *
	 */
	private void findFixableConflicts(Set<BlockWrap> blocksToAdd, Set<ConflictCandidate> conflictingOutPoints,
			Set<BlockWrap> conflictingConfirmedBlocks, BlockStoreInterface store) throws BlockStoreException {

		findUndoableConflicts(blocksToAdd, conflictingOutPoints, conflictingConfirmedBlocks, store);
		findCandidateConflicts(blocksToAdd, conflictingOutPoints);
	}

	/**
	 * Finds conflicts among blocks to add themselves
	 *
	 */
	private void findCandidateConflicts(Set<BlockWrap> blocksToAdd, Set<ConflictCandidate> conflictingOutPoints) {
		// Get conflicts that are spent more than once in the
		// candidates
		List<ConflictCandidate> candidateCandidateConflicts = blocksToAdd.stream().map(BlockWrap::toConflictCandidates)
				.flatMap(Collection::stream).collect(Collectors.groupingBy(ConflictCandidate::getConflictPoint))
				.values().stream().filter(l -> l.size() > 1).flatMap(Collection::stream).toList();

		// Add the conflicting candidates
		conflictingOutPoints.addAll(candidateCandidateConflicts);
	}

	/**
	 * Finds conflicts between current confirmed and blocksToAdd
	 *
	 */
	private void findUndoableConflicts(Set<BlockWrap> blocksToAdd, Set<ConflictCandidate> conflictingOutPoints,
			Set<BlockWrap> conflictingConfirmedBlocks, BlockStoreInterface store) throws BlockStoreException {
		// Find all conflict candidates in blocks to add
		List<ConflictCandidate> conflicts = blocksToAdd.stream().map(BlockWrap::toConflictCandidates)
				.flatMap(Collection::stream).collect(Collectors.toList());

		// Find only those that are spent in confirmed
		filterSpent(conflicts, store);

		// Add the conflicting candidates and confirmed blocks to given set
		for (ConflictCandidate c : conflicts) {
			// Find the spending block we are competing with
			BlockWrap confirmedBlock = getSpendingBlock(c, store);

			// Only go through if the block is undoable, i.e. not chainlength
			if (confirmedBlock == null || confirmedBlock.getBlockEvaluation().getChainlength() != -1)
				continue;

			// Add confirmed block
			conflictingOutPoints.add(ConflictCandidate.fromConflictPoint(confirmedBlock, c.getConflictPoint()));
			conflictingConfirmedBlocks.add(confirmedBlock);

			// Then add corresponding new block
			conflictingOutPoints.add(c);
		}
	}

	// Returns null if no spending block found
	private BlockWrap getSpendingBlock(ConflictCandidate c, BlockStoreInterface store) throws BlockStoreException {
		switch (c.getConflictPoint().getType()) {
		case TXOUT:
			final BlockEvaluation utxoSpender = getUTXOSpender(c.getConflictPoint().getConnectedOutpoint(), store);
			if (utxoSpender == null)
				return null;
			return getBlockWrap(utxoSpender.getBlockHash(), store);
		case TOKENISSUANCE:
			final Token connectedToken = c.getConflictPoint().getConnectedToken();

			// The spender is always the one block with the same tokenid and
			// index that is confirmed
			return store.getTokenIssuingConfirmedBlock(connectedToken.getTokenid(), connectedToken.getTokenindex());
		case REWARDISSUANCE:
			final Sha256Hash txRewardSpender = store
					.getRewardSpender(c.getConflictPoint().getConnectedReward().getPrevRewardHash());
			if (txRewardSpender == null)
				return null;
			return getBlockWrap(txRewardSpender, store);
		case DOMAINISSUANCE:
			final Token connectedDomainToken = c.getConflictPoint().getConnectedDomainToken();

			// The spender is always the one block with the same domainname and
			// predecessing domain tokenid that is confirmed
			return store.getDomainIssuingConfirmedBlock(connectedDomainToken.getTokenname(),
					connectedDomainToken.getDomainNameBlockHash(), connectedDomainToken.getTokenindex());
		case CONTRACTEXECUTE:
			final ContractExecutionResult connectedContracExecute = c.getConflictPoint().getConnectedContractExecute();
			Sha256Hash t = connectedContracExecute.getSpenderBlockHash();
			if (t == null)
				return null;
			return getBlockWrap(t, store);
		case ORDEREXECUTE:
			final OrderExecutionResult connectedOrderExecute = c.getConflictPoint().getConnectedOrderExecute();
			Sha256Hash spent = connectedOrderExecute.getSpenderBlockHash();
			if (spent == null)
				return null;
			return getBlockWrap(spent, store);
		case POLICYISSUANCE:
			StablecoinPolicy connectedPolicy = c.getConflictPoint().getConnectedPolicy();
			Sha256Hash policyBlock = StablecoinPolicySupport.confirmedPolicyBlockHash(store,
					connectedPolicy.getTokenid(), connectedPolicy.getPolicyversion());
			return policyBlock == null ? null : getBlockWrap(policyBlock, store);
		default:
			throw new RuntimeException("No Implementation");
		}
	}

	/*
	 * filter all blocks with hasConflictDependency
	 */
	private void filterSpent(Collection<ConflictCandidate> blockConflicts, BlockStoreInterface store) {
		blockConflicts.removeIf(c -> {
			try {
				long m = hasConflictDependencyChainlength(c, true, store); 
				return !hasConflictDependency(m, true );
			} catch (BlockStoreException e) {
				return true;
			}
		});
	}

	protected void showConflict(Set<BlockWrap> allApprovedNewBlocks) {
		List<List<ConflictCandidate>> candidateConflicts = allApprovedNewBlocks.stream()
				.map(BlockWrap::toConflictCandidates).flatMap(Collection::stream)
				.collect(Collectors.groupingBy(ConflictCandidate::getConflictPoint)).values().stream()
				.filter(l -> l.size() > 1).toList();
		for (List<ConflictCandidate> l : candidateConflicts) {
			for (ConflictCandidate c : l) {
				logger.debug(" conflict list: {}", c.toString());
			}
		}
	}

	/*
	 * return if TransactionOutPoint of ConflictCandidate c is spent by other
	 */
	private long checkUTXOSpent(ConflictCandidate c, boolean checkChainlength, BlockStoreInterface store)
			throws BlockStoreException {
		TransactionOutPoint txout = c.getConflictPoint().getConnectedOutpoint();
		UTXO a = null;
		try {
			byte[] utxobyte = cacheBlockService.getTransactionOutput(utxoKey(txout), store);
			if (utxobyte != null)
				a = jsonmapper.readValue(utxobyte, UTXO.class);
		} catch (Exception e) {
			logger.debug(" ", e);
		}
		// the TransactionOutPoint does not exist, try do the calculation
		// blocks can be out of order and ignore the exception
		if (a == null) {
			try {
				Block block = getBlock(txout.getBlockHash(), store);
				if (block != null) {
					solidifyWaiting(block, store);
					a = store.getTransactionOutput(txout.getBlockHash(), txout.getTxHash(), txout.getIndex());
				}
			} catch (Exception e) {
				logger.debug(" ", e);
			}
		}
		// the TransactionOutPoint does not exist, assume no conflict
		if (a == null)
			return NoConflict;
		return checkSpentByOther(c, checkChainlength, a, store);

	}

	private UTXO utxoKey(TransactionOutPoint txout) {
		UTXO u = new UTXO();
		u.setBlockHash(txout.getBlockHash());
		u.setHash(txout.getTxHash());
		u.setIndex(txout.getIndex());
		return u;
	}

	/**
	 * Checks if the given set is eligible to be walked to during local approval tip
	 * selection given the currentcheckBur set of non-confirmed blocks to include.
	 * This is the case if the set is compatible with the current chainlength. It must
	 * disallow spent prev UTXOs / unconfirmed prev UTXOs
	 * 
	 * @param currentApprovedUnconfirmedBlocks The set of all currently approved
	 *                                         unconfirmed blocks.
	 * @return true if the given set is eligible
	 */
	public boolean isEligibleForApprovalSelection(HashSet<BlockWrap> currentApprovedUnconfirmedBlocks,
			BlockStoreInterface store) {
		// Currently ineligible blocks are not ineligible. If we find one, we
		// must stop
		if (!findWhereCurrentlyIneligible(currentApprovedUnconfirmedBlocks).isEmpty())
			return false;

		// If there exists a new block whose dependency is already spent
		// or not confirmed yet, we fail to approve this block since the
		// current set of confirmed blocks takes precedence
		if (findBlockWithSpentOrUnconfirmedInputs(currentApprovedUnconfirmedBlocks, store))
			return false;

		// If conflicts among the approved blocks exist, cannot approve
		HashSet<ConflictCandidate> conflictingOutPoints = new HashSet<>();
		findCandidateConflicts(currentApprovedUnconfirmedBlocks, conflictingOutPoints);
		return conflictingOutPoints.isEmpty();

		// Otherwise, the new approved block set is compatible with current
		// confirmation set
	}

	/**
	 * Checks if the given block is eligible to be walked to during local approval
	 * tip selection given the current set of unconfirmed blocks to include. This is
	 * the case if the block + the set is compatible with the current confirmeds. It
	 * must disallow spent prev UTXOs / unconfirmed prev UTXOs or unsolid blocks.
	 * 
	 * @param block                            The block to check for eligibility.
	 * @param currentApprovedUnconfirmedBlocks The set of all currently approved
	 *                                         unconfirmed blocks.
	 * @return true if the given block is eligible to be walked to during approval
	 *         tip selection.
	 */
	public boolean isEligibleForApprovalSelection(BlockWrap block, HashSet<BlockWrap> currentApprovedUnconfirmedBlocks,
			long cutoffHeight, long maxHeight, BlockStoreInterface store) throws BlockStoreException {
		// Any confirmed blocks are always compatible with the current
		// confirmeds
		if (block.getBlockEvaluation().isConfirmed())
			return true;

		// Unchecked blocks are not allowed
		if (block.getBlockEvaluation().getSolid() < 2)
			return false;

		// Above maxHeight is not allowed
		if (block.getBlockEvaluation().getHeight() > maxHeight)
			return false;

		// below cutoffHeight is not allowed
		if (block.getBlockEvaluation().getHeight() < cutoffHeight)
			return false;

		// Get sets of all / all new unconfirmed blocks when approving the
		// specified block in combination with the currently included blocks
		@SuppressWarnings("unchecked")
		HashSet<BlockWrap> allApprovedUnconfirmedBlocks = (HashSet<BlockWrap>) currentApprovedUnconfirmedBlocks.clone();
		try {
			addRequiredUnconfirmedBlocksTo(allApprovedUnconfirmedBlocks, block, cutoffHeight, store);
		} catch (VerificationException e) {
			return false;
		}

		// If this set of blocks is eligible, all is fine
		return isEligibleForApprovalSelection(allApprovedUnconfirmedBlocks, store);
	}

	/*
	 * The blocks is confirmed and do the confirm of its transaction and BlockType
	 * special data. Confirmation of order and contract event are controlled by its
	 * execution via referenced only.
	 */
 	private void confirmBlockTransactionWithType(BlockWrap block, long chainlength, boolean confirmation,
 			BlockStoreInterface blockStore) throws BlockStoreException {

 		// Pre-confirm veto: a handler may reject a block BEFORE any of its
 		// outputs are confirmed (e.g. a replayed CROSSTANGLE issuance — the same
 		// L0 lock must never be minted twice). The block is marked invalid so it
 		// is excluded from future confirmation passes. Deterministic because it
 		// reads only chain-derived state written at prior confirmations.
 		if (confirmation && handlerFor(block.getBlock().getBlockType()).isPresent()) {
 			SolidityContext preCtx = SolidityContext.builder().block(block.getBlock()).store(blockStore)
 					.chainlength(chainlength).confirmation(confirmation)
 					.blockHash(block.getBlockHash()).base(this).build();
 			if (!handlerFor(block.getBlock().getBlockType()).get().checkPreConfirm(preCtx)) {
 				blockStore.updateBlockEvaluationSolid(block.getBlockHash(), -1);
 				return;
 			}
 		}

 		if (confirmation) {
 			confirmBlockTransactionSpentBatch(block.getBlock(), blockStore);
 		} else {
			for (final Transaction tx : block.getBlock().getTransactions()) {
				confirmTransactionSpent(block.getBlock(), false, tx, blockStore);
			}
		}
		// Layer strategy: delegate to a registered handler if present.
		if (handlerFor(block.getBlock().getBlockType()).isPresent()) {
			SolidityContext ctx = SolidityContext.builder().block(block.getBlock()).store(blockStore)
					.chainlength(chainlength).confirmation(confirmation)
					.blockHash(block.getBlockHash()).base(this).build();
			handlerFor(block.getBlock().getBlockType()).get().confirm(ctx);
			return;
		}
		// type-specific updates (fallback when no handler registered)
		switch (block.getBlock().getBlockType()) {
		case BLOCKTYPE_CROSSTANGLE, BLOCKTYPE_FILE, BLOCKTYPE_GOVERNANCE, BLOCKTYPE_INITIAL, BLOCKTYPE_TRANSFER,
				BLOCKTYPE_CONTRACT_EVENT,  BLOCKTYPE_ORDER_CANCEL, BLOCKTYPE_CONTRACTEVENT_CANCEL, BLOCKTYPE_STAKE,
				BLOCKTYPE_SLASHING, BLOCKTYPE_EXIT, BLOCKTYPE_EVM_DEPLOY, BLOCKTYPE_EVM_CALL,
				BLOCKTYPE_STABLECOIN_POLICY, BLOCKTYPE_SECURITY_ACTION, BLOCKTYPE_SECURITY_CLAIM:
			updateBlockConfirmOnly(block.getBlockHash(), chainlength, confirmation, blockStore);
			break;
		case BLOCKTYPE_BEACON:
			confirmReward(block, confirmation, blockStore);
			// Order matching / contract execution / EVM only run on a store
			// provisioned for those domains (l1-order / l1-contract). A Layer-0
			// store has no order or contract tables; l1-order provisions both
			// (it also hosts the prediction-market engine).
			if (blockStore.hasOrderDomain()) {
				confirmOrderMatching(block, confirmation, blockStore);
			}
			if (blockStore.hasContractDomain()) {
				confirmContractExecution(block, confirmation, blockStore);
				confirmEVMExecution(block, confirmation, blockStore);
				confirmPredictionExecution(block, confirmation, blockStore);
			}
			updateBlockConfirmOnly(block.getBlockHash(), chainlength, confirmation, blockStore);
			break;
		case BLOCKTYPE_TOKEN_CREATION:
			updateBlockConfirmOnly(block.getBlockHash(), chainlength, confirmation, blockStore);
			confirmToken(block, confirmation, blockStore);
			break;
		case BLOCKTYPE_USERDATA:
			updateBlockConfirmOnly(block.getBlockHash(), chainlength, confirmation, blockStore);
			confirmVOSOrUserData(block, confirmation, blockStore);
			break;
		case BLOCKTYPE_ORDER_OPEN:
			updateBlockConfirmOnly(block.getBlockHash(), chainlength, confirmation, blockStore);
			// Confirmation only — never reset spent/spenderblockhash (the
			// matcher owns those; see OrderOpenHandler.confirm).
			blockStore.updateOrderConfirmedOnly(block.getBlockHash(), confirmation);
			break;
		default:
			throw new RuntimeException("Not Implemented");

		}
	}

	public void confirmVOSOrUserData(BlockWrap block, boolean confirmation, BlockStoreInterface blockStore)
			throws BlockStoreException {
		Transaction tx = block.getBlock().getTransactions().get(0);
		if (tx.getData() != null && tx.getDataSignature() != null) {

			try {
				@SuppressWarnings("unchecked")
				List<HashMap<String, Object>>

				multiSignBies = jsonmapper.readValue(tx.getDataSignature(), List.class);

				Map<String, Object> multiSignBy = multiSignBies.get(0);
				byte[] pubKey = Utils.HEX.decode((String) multiSignBy.get("publickey"));
				byte[] data = tx.getHash().getBytes();
				byte[] signature = Utils.HEX.decode((String) multiSignBy.get("signature"));
				boolean success = PQScriptUtils.verifyPQ(pubKey, signature, Sha256Hash.wrap(data));
				if (confirmation)
					synchronizationUserData(block.getBlock().getHash(), DataClassName.valueOf(tx.getDataClassName()),
							tx.getData(), (String) multiSignBy.get("publickey"),
							block.getBlock().getBlockType().ordinal(), blockStore);

			} catch (Exception e) {
				throw new BlockStoreException("multisign signature error", e);
			}
		}
	}

	public void confirmOrderMatching(BlockWrap block, boolean confirmation, BlockStoreInterface blockStore)
			throws BlockStoreException {
		// Get list of consumed orders, virtual order matching tx and newly
		// generated remaining order book

		OrderMatchingResult actualCalculationResult = generateOrderMatching(block.getBlock(), blockStore);
		confirmOrderMatching(block.getBlock(), actualCalculationResult, confirmation, blockStore);

	}

	private void confirmOrderMatching(Block block, OrderMatchingResult actualCalculationResult, boolean confirmation,
			BlockStoreInterface blockStore) throws BlockStoreException {
		if (confirmation) {
			confirmOrderMatching(block, actualCalculationResult, blockStore);
		} else {
			unconfirmOrderMatching(block, actualCalculationResult, blockStore);
		}

	}

	private void confirmOrderMatching(Block block, OrderMatchingResult actualCalculationResult,
			BlockStoreInterface blockStore) throws BlockStoreException {

		// All consumed order records are now spent by this block
		for (OrderRecord o : actualCalculationResult.getSpentOrders()) {
			o.setSpent(true);
			o.setSpenderBlockHash(block.getHash());
		}

		blockStore.updateOrderSpent(actualCalculationResult.getSpentOrders());
		// Set virtual outputs confirmed
		syncVirtualOutputConfirmation(block, true, blockStore);
		// Set new orders confirmed

		blockStore.updateOrderConfirmed(actualCalculationResult.getRemainingOrders(), true);

		// Update the matching history in db
		addMatchingEvents(actualCalculationResult, actualCalculationResult.getOutputTx().getHashAsString(),
				block.getTimeSeconds(), blockStore);
	}

	private void unconfirmOrderMatching(Block block, OrderMatchingResult matchingResult, BlockStoreInterface blockStore)
			throws BlockStoreException {

		// All consumed order records are now unspent by this block
		Set<OrderRecord> updateOrder = new HashSet<>(matchingResult.getSpentOrders());
		for (OrderRecord o : updateOrder) {
			o.setSpent(false);
			o.setSpenderBlockHash(null);
		}
		blockStore.updateOrderSpent(updateOrder);
		// Set virtual outputs unconfirmed
		syncVirtualOutputConfirmation(block, false, blockStore);
		blockStore.updateOrderConfirmed(matchingResult.getRemainingOrders(), false);
		// Update the matching history in db
		removeMatchingEvents(matchingResult.getOutputTx().getHash(), blockStore);
	}

	/**
	 * Applies inline contract execution state changes during reward confirmation
	 * when the execution chain is disabled. The contract results were already
	 * computed during reward creation; this method applies the state transitions
	 * (mark events spent, confirm outputs, update contract results).
	 */
	private void confirmContractExecution(BlockWrap blockWrap, boolean confirmation,
			BlockStoreInterface blockStore) throws BlockStoreException {
		try {
			if (!confirmation) return;
			RewardInfo rewardInfo = new RewardInfo()
					.parseChecked(blockWrap.getBlock().getTransactions().get(0).getData());
			if (rewardInfo.getContractResult() == null
					|| rewardInfo.getContractResult().equals(Sha256Hash.ZERO_HASH)) {
				return;
			}
			ServiceBaseConnect serviceBase = new ServiceBaseConnect(serverConfiguration, networkParameters,
					cacheBlockService, jsonmapper);
			long cutoff = serviceBase.getCurrentCutoffHeight(
					cacheBlockService.getMaxConfirmedReward(blockStore), blockStore);
			Set<BlockWrap> refs = new HashSet<>();
			List<BlockType> types = List.of(BlockType.BLOCKTYPE_CONTRACT_EVENT,
					BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL);
			serviceBase.dagBlockHashesFrom(refs,
					serviceBase.getBlockWrap(blockWrap.getBlock().getPrevBlockHash(), blockStore),
					cutoff, rewardInfo.getChainlength(), types, true, false, blockStore);
			serviceBase.dagBlockHashesFrom(refs,
					serviceBase.getBlockWrap(blockWrap.getBlock().getPrevBranchBlockHash(), blockStore),
					cutoff, rewardInfo.getChainlength(), types, true, false, blockStore);

			List<Token> openContracts = blockStore.getTokenTypeList(TokenType.contract.ordinal());
			for (Token contract : openContracts) {
				Contractresult lastConfirmed = blockStore.getMaxConfirmedContractresult(contract.getTokenid());
				if (lastConfirmed == null) continue;

				ContractExecutionResult result = ContractExecutorRegistry.get()
						.map(exec -> {
							try {
								return exec.executeContract(
										(ContractConnectSupport) serviceBase, networkParameters,
										blockWrap.getBlock(), blockStore, contract.getTokenid(),
										lastConfirmed, serviceBase.getHashSet(refs));
							} catch (BlockStoreException e) {
								throw new RuntimeException(e);
							}
						})
						.orElse(null);
				if (result == null || result.getOutputTx().getOutputs().isEmpty()) continue;

				for (Sha256Hash ref : result.getReferencedBlocks()) {
					blockStore.updateContractEventBlockhash(ref, Sha256Hash.ZERO_HASH, true, true,
							blockWrap.getBlockHash());
					confirmContractEventTransaction(getBlock(ref, blockStore), true,
							blockWrap.getBlockEvaluation().getChainlength(), blockStore);
				}
				blockStore.updateContractEventPrevhash(result.getPrevblockhash(), true, true,
						blockWrap.getBlockHash());
				for (ContractEventRecord c : result.getRemainderContractEventRecord()) {
					c.setConfirmed(true);
					c.setSpent(false);
					c.setSpenderBlockHash(null);
					c.setCollectinghash(blockWrap.getBlockHash());
				}
				blockStore.updateContractEventSpent(result.getRemainderContractEventRecord());
				blockStore.updateContractresultChainlength(blockWrap.getBlockHash(),
						blockWrap.getBlockEvaluation().getChainlength());
				blockStore.updateContractResultConfirmed(blockWrap.getBlockHash(), true);
				confirmTransaction(blockWrap.getBlock(), true, result.getOutputTx(), blockStore);
				blockStore.updateContractResultSpent(result.getPrevblockhash(), blockWrap.getBlockHash(), true);
				blockStore.updateContractEventCancelSpent(result.getCancelRecords(), blockWrap.getBlockHash(), true);
			}
		} catch (Exception e) {
			logger.error("Failed to verify inline contract execution", e);
		}
	}

	/**
	 * Confirms EVM contract execution for the given beacon block: collects the
	 * referenced {@code BLOCKTYPE_EVM_DEPLOY} / {@code BLOCKTYPE_EVM_CALL}
	 * blocks, runs the registered EVM executor per EVM contract token and
	 * persists the resulting state root (world-state snapshot inside the
	 * {@code ContractExecutionResult} blob) plus the EVM receipts.
	 *
	 * <p>Unlike the lottery path this always records a Contractresult, even when
	 * the execution produced no UTXO payouts, because the EVM state itself is
	 * the consensus output.
	 */
	private void confirmEVMExecution(BlockWrap blockWrap, boolean confirmation, BlockStoreInterface blockStore)
			throws BlockStoreException {
		try {
			if (!confirmation) return;
			RewardInfo rewardInfo = new RewardInfo()
					.parseChecked(blockWrap.getBlock().getTransactions().get(0).getData());
			ServiceBaseConnect serviceBase = new ServiceBaseConnect(serverConfiguration, networkParameters,
					cacheBlockService, jsonmapper);
			long cutoff = serviceBase.getCurrentCutoffHeight(
					cacheBlockService.getMaxConfirmedReward(blockStore), blockStore);
			Set<BlockWrap> refs = new HashSet<>();
			List<BlockType> types = List.of(BlockType.BLOCKTYPE_EVM_DEPLOY, BlockType.BLOCKTYPE_EVM_CALL);
			serviceBase.dagBlockHashesFrom(refs,
					serviceBase.getBlockWrap(blockWrap.getBlock().getPrevBlockHash(), blockStore),
					cutoff, rewardInfo.getChainlength(), types, true, false, blockStore);
			serviceBase.dagBlockHashesFrom(refs,
					serviceBase.getBlockWrap(blockWrap.getBlock().getPrevBranchBlockHash(), blockStore),
					cutoff, rewardInfo.getChainlength(), types, true, false, blockStore);
			if (refs.isEmpty()) return;

			Set<Sha256Hash> referencedBlocks = serviceBase.getHashSet(refs);
			// group collected EVM blocks by their contract token
			Map<String, Set<Sha256Hash>> byContract = new TreeMap<>();
			for (Sha256Hash h : referencedBlocks) {
				Block b = getBlock(h, blockStore);
				EVMTransactionInfo info = new EVMTransactionInfo()
						.parseChecked(b.getTransactions().get(0).getData());
				byContract.computeIfAbsent(info.getContractTokenid(), k -> new TreeSet<>()).add(h);
			}

			long chainlength = blockWrap.getBlockEvaluation().getChainlength();
			for (Map.Entry<String, Set<Sha256Hash>> e : byContract.entrySet()) {
				String contractid = e.getKey();
				Contractresult lastConfirmed = blockStore.getMaxConfirmedContractresult(contractid);
				Contractresult prev = lastConfirmed == null ? Contractresult.firstContractresult() : lastConfirmed;

				Token contract = blockStore.getTokenID(contractid).get(0);
				String classname = new Utils().findContractValue(contract.getTokenKeyValues(), "classname");

				ContractExecutionResult result = ContractExecutorRegistry.get(classname)
						.map(exec -> {
							try {
								return exec.executeContract(
										(ContractConnectSupport) serviceBase, networkParameters,
										blockWrap.getBlock(), blockStore, contractid, prev,
										referencedBlocks);
							} catch (BlockStoreException ex) {
								throw new RuntimeException(ex);
							}
						})
						.orElse(null);
				if (result == null) continue;

				for (Sha256Hash ref : result.getReferencedBlocks()) {
					Block refBlock = getBlock(ref, blockStore);
					confirmContractEventTransaction(refBlock, true, chainlength, blockStore);
				}

				Sha256Hash resultKey = evmContractResultKey(blockWrap.getBlockHash(), contractid);
				blockStore.insertContractResult(result, resultKey);
				blockStore.updateContractresultChainlength(resultKey, chainlength);
				blockStore.updateContractResultConfirmed(resultKey, true);
				if (!result.getOutputTx().getOutputs().isEmpty()) {
					confirmTransaction(blockWrap.getBlock(), true, result.getOutputTx(), blockStore);
				}
				blockStore.updateContractResultSpent(result.getPrevblockhash(), resultKey, true);
			}
		} catch (Exception e) {
			logger.error("Failed to verify EVM contract execution", e);
		}
	}

	/** Deterministic Contractresult key for an EVM contract in a beacon block. */
	public static Sha256Hash evmContractResultKey(Sha256Hash beaconHash, String contractTokenid) {
		return Sha256Hash.of(
				(beaconHash.toString() + ":" + contractTokenid).getBytes(java.nio.charset.StandardCharsets.UTF_8));
	}

	/**
	 * Confirms prediction-market contract execution for the given beacon block:
	 * collects the referenced {@code BLOCKTYPE_CONTRACT_EVENT} /
	 * {@code BLOCKTYPE_CONTRACTEVENT_CANCEL} blocks, groups them by contract
	 * token (cancel blocks are attributed to the contract of the event they
	 * void), runs the registered prediction executor per contract and persists
	 * the resulting state checkpoint (vault snapshot inside the
	 * {@code ContractExecutionResult.extraData} blob) plus the payout tx.
	 *
	 * <p>Mirrors {@link #confirmEVMExecution}: the EVM state root is the
	 * consensus output there, here the prediction vault state is. Executors are
	 * dispatched by the contract token's {@code classname} keyvalue, so other
	 * contract chains without a registered prediction executor skip these
	 * blocks entirely.
	 */
	private void confirmPredictionExecution(BlockWrap blockWrap, boolean confirmation, BlockStoreInterface blockStore)
			throws BlockStoreException {
		try {
			if (!confirmation) return;
			RewardInfo rewardInfo = new RewardInfo()
					.parseChecked(blockWrap.getBlock().getTransactions().get(0).getData());
			ServiceBaseConnect serviceBase = new ServiceBaseConnect(serverConfiguration, networkParameters,
					cacheBlockService, jsonmapper);
			// The beacon's RewardInfo already lists every eligible unconfirmed
			// block it references (ServiceBaseReward.calcRewardInfo ->
			// addAllUnconfirmedBlocks). Walking backwards from the beacon's
			// parent never reaches a contract event referenced by THIS beacon
			// (it is a child of the parent, not a predecessor), so collect the
			// contract-event blocks straight from the reward set; otherwise the
			// prediction engine never runs and create/split/merge never apply.
			Set<Sha256Hash> referencedBlocks = new TreeSet<>();
			for (Sha256Hash h : rewardInfo.getBlocks()) {
				Block b = getBlock(h, blockStore);
				if (b == null) continue;
				if (b.getBlockType() == BlockType.BLOCKTYPE_CONTRACT_EVENT
						|| b.getBlockType() == BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL) {
					referencedBlocks.add(h);
				}
			}
			if (referencedBlocks.isEmpty()) {
				logger.debug("prediction: beacon {} rewardBlocks={} contractRefs=0",
						blockWrap.getBlockHash(), rewardInfo.getBlocks().size());
				return;
			}

			// group collected blocks by their contract token: events carry the
			// contract token directly, cancels are attributed via the event they void
			Map<String, Set<Sha256Hash>> byContract = new TreeMap<>();
			for (Sha256Hash h : referencedBlocks) {
				Block b = getBlock(h, blockStore);
				String contractid = null;
				if (b.getBlockType() == BlockType.BLOCKTYPE_CONTRACT_EVENT) {
					ContractEventInfo info = new ContractEventInfo()
							.parseChecked(b.getTransactions().get(0).getData());
					contractid = info.getContractTokenid();
				} else {
					ContractEventCancelInfo cancel = new ContractEventCancelInfo()
							.parseChecked(b.getTransactions().get(0).getData());
					Block event = getBlock(cancel.getBlockHash(), blockStore);
					if (event != null && event.getBlockType() == BlockType.BLOCKTYPE_CONTRACT_EVENT) {
						contractid = new ContractEventInfo()
								.parseChecked(event.getTransactions().get(0).getData()).getContractTokenid();
					}
				}
				if (contractid == null) continue;
				byContract.computeIfAbsent(contractid, k -> new TreeSet<>()).add(h);
			}

			long chainlength = blockWrap.getBlockEvaluation().getChainlength();
			logger.info("prediction: beacon {} contractRefs={} byContract={}", blockWrap.getBlockHash(),
					referencedBlocks.size(),
					byContract.keySet().stream().map(ServiceBaseConfirmation::shortId).collect(Collectors.toList()));
			for (Map.Entry<String, Set<Sha256Hash>> e : byContract.entrySet()) {
				String contractid = e.getKey();
				Token contract = blockStore.getTokenID(contractid).get(0);
				String classname = new Utils().findContractValue(contract.getTokenKeyValues(), "classname");
				if (classname == null || !ContractExecutorRegistry.get(classname).isPresent()) continue;

				Contractresult lastConfirmed = blockStore.getMaxConfirmedContractresult(contractid);
				Contractresult prev = lastConfirmed == null ? Contractresult.firstContractresult() : lastConfirmed;

				ContractExecutionResult result = ContractExecutorRegistry.get(classname)
						.map(exec -> {
							try {
								return exec.executeContract(
										(ContractConnectSupport) serviceBase, networkParameters,
										blockWrap.getBlock(), blockStore, contractid, prev,
										e.getValue());
							} catch (BlockStoreException ex) {
								throw new RuntimeException(ex);
							}
						})
						.orElse(null);
				if (result == null) continue;
				logger.info("prediction: contract {} refs={} payoutOutputs={} prevLen={}", shortId(contractid),
						result.getReferencedBlocks().size(), result.getOutputTx().getOutputs().size(),
						result.getChainlength());

				for (Sha256Hash ref : result.getReferencedBlocks()) {
					Block refBlock = getBlock(ref, blockStore);
					confirmContractEventTransaction(refBlock, true, chainlength, blockStore);
				}

				Sha256Hash resultKey = evmContractResultKey(blockWrap.getBlockHash(), contractid);
				blockStore.insertContractResult(result, resultKey);
				blockStore.updateContractresultChainlength(resultKey, chainlength);
				blockStore.updateContractResultConfirmed(resultKey, true);
				if (!result.getOutputTx().getOutputs().isEmpty()) {
					confirmTransaction(blockWrap.getBlock(), true, result.getOutputTx(), blockStore);
					// The payout tx is virtual (never part of a block), so nothing else
					// indexes its outputs: connect them here, as order matching does with
					// insertVirtualUTXOs, or the beneficiary never sees the payout.
					connectUTXOs(blockWrap.getBlock(), List.of(result.getOutputTx()), blockStore);
				}
				blockStore.updateContractResultSpent(result.getPrevblockhash(), resultKey, true);
			}
		} catch (Exception e) {
			logger.error("Failed to verify prediction contract execution", e);
		}
	}

	public void checkSum(BlockStoreInterface blockStore) {
		// Debug-only audit: a full open-output/order/contract scan per call is
		// wasted on every beacon confirm. Only run when trace-level diagnostics
		// are requested.
		if (!logger.isTraceEnabled()) {
			return;
		}
		try {
			TokensumsMap map = checkToken(blockStore);
			Map<String, Tokensums> r11 = map.getTokensumsMap();

			for (Entry<String, Tokensums> a : r11.entrySet()) {

				if (!a.getValue().check()) {
				//	logger.debug(a.getValue().toString());
				//	logger.debug("checkSum failed");
				}

			}
		} catch (Exception e) {
			// ignore as check only
		}

	}

	public void confirmReward(BlockWrap block, boolean confirm, BlockStoreInterface blockStore)
			throws BlockStoreException {
		// Set virtual reward tx outputs confirmed
		syncVirtualOutputConfirmation(block.getBlock(), confirm, blockStore);

		// The beacon's own txreward row may be missing on a reconnect of a
		// stored-but-archived beacon (row rebuilt by solidifyReward in the same
		// batch): getRewardPrevBlockHash then returns null and there is no
		// predecessor spend-state to update.
		Sha256Hash rewardPrevBlockHash = blockStore.getRewardPrevBlockHash(block.getBlock().getHash());
		if (rewardPrevBlockHash != null) {
			if (confirm)
				blockStore.updateRewardSpent(rewardPrevBlockHash, true, block.getBlock().getHash());
			else {
				blockStore.updateRewardSpent(rewardPrevBlockHash, false, null);
			}
		}

		// Set own output confirmed
		blockStore.updateRewardConfirmed(block.getBlock().getHash(), confirm);
		cacheBlockService.evictMaxConfirmedReward();
	}

	public void confirmToken(BlockWrap block, boolean confirm, BlockStoreInterface blockStore)
			throws BlockStoreException {
		// Set used other output spent
		if (confirm) {
			Sha256Hash tokenPrevblockhash = blockStore.getTokenPrevblockhash(block.getBlock().getHash());
			if (tokenPrevblockhash != null) {
				blockStore.updateTokenSpent(tokenPrevblockhash, true, block.getBlock().getHash());
			}
		} else {
			Sha256Hash tokenPrevblockhash3 = blockStore.getTokenPrevblockhash(block.getBlock().getHash());
			if (tokenPrevblockhash3 != null) {
				SpentBlockData s = blockStore.getTokenSpent(tokenPrevblockhash3);
				// The spent row may be absent (never written or already
				// cleared); nothing to roll back then.
				if (s != null && block.getBlock().getHash().equals(s.getSpenderBlockHash()))
					blockStore.updateTokenSpent(tokenPrevblockhash3, false, null);
			}

		}
		// Set own output confirmed
		blockStore.updateTokenConfirmed(block.getBlock().getHash(), confirm);
	}

	private void confirmContractEventTransaction(Block block, boolean confirm, long chainlength,
			BlockStoreInterface blockStore) throws BlockStoreException {

		blockStore.updateBlockEvaluationConfirmed(block.getHash(), confirm);
		blockStore.updateBlockEvaluationChainlength(block.getHash(), chainlength);
		confirmTransaction(block, confirm, blockStore);
		evictTransactionsAndBlockEva(block, blockStore);
	}

	private void confirmOrderAndTransaction(Block block, boolean confirm, long chainlength,
			BlockStoreInterface blockStore) throws BlockStoreException {

		blockStore.updateBlockEvaluationConfirmed(block.getHash(), confirm);
		blockStore.updateBlockEvaluationChainlength(block.getHash(), chainlength);

		confirmTransaction(block, confirm, blockStore);
		evictTransactionsAndBlockEva(block, blockStore);
	}


	private void confirmTransaction(Block block, boolean confirm, BlockStoreInterface blockStore)
			throws BlockStoreException {

		// un/confirm transactions
		for (final Transaction tx : block.getTransactions()) {
			confirmTransaction(block, confirm, tx, blockStore);
		}
	}

	private void confirmTransaction(Block block, boolean confirm, Transaction tx, BlockStoreInterface blockStore)
			throws BlockStoreException {

		// Set previous outputs as spent
		for (TransactionInput in : tx.getInputs()) {
			if (!tx.isCoinBase()) {
				UTXO prevOut = blockStore.getTransactionOutput(in.getOutpoint().getBlockHash(),
						in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
				if (prevOut == null && confirm) {
					BlockWrap b = getBlockWrap(in.getOutpoint().getBlockHash(), blockStore);
					throw new RuntimeException("Attempted to spend a non-existent output from block" + b.toString());
				}
				if (confirm) {
					if (prevOut != null)
						blockStore.updateTransactionOutputSpent(prevOut.getBlockHash(), prevOut.getTxHash(),
								prevOut.getIndex(), true, block.getHash());
				} else {
					if (prevOut != null && !checkSpentChainlength(prevOut, block, blockStore)) {
						blockStore.updateTransactionOutputSpent(prevOut.getBlockHash(), prevOut.getTxHash(),
								prevOut.getIndex(), false, null);
					}
				}
				if (prevOut != null)
					cacheBlockService.evictTransactionOutput(prevOut, blockStore);
			}
		}
	}

	private void confirmTransactionSpent(Block block, boolean confirm, Transaction tx, BlockStoreInterface blockStore)
			throws BlockStoreException {

		for (TransactionInput in : tx.getInputs()) {

			if (!tx.isCoinBase()) {
				UTXO prevOut = blockStore.getTransactionOutput(in.getOutpoint().getBlockHash(),
						in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
				// Sanity check, unconfirm block no prev is ok
				if (prevOut == null && confirm) {
					BlockWrap b = getBlockWrap(in.getOutpoint().getBlockHash(), blockStore);
					throw new RuntimeException("Attempted to spend a non-existent output from block" + b.toString());
				}
				if (confirm) {
					if (prevOut != null)
						blockStore.updateTransactionOutputSpent(prevOut.getBlockHash(), prevOut.getTxHash(),
								prevOut.getIndex(), true, block.getHash());
				} else {
					// prevOut can be confirmed by other chainlength
					if (prevOut != null && !checkSpentChainlength(prevOut, block, blockStore)) {
						blockStore.updateTransactionOutputSpent(prevOut.getBlockHash(), prevOut.getTxHash(),
								prevOut.getIndex(), false, null);
					}
				}
				if (prevOut != null)
					cacheBlockService.evictTransactionOutput(prevOut, blockStore);
			}
		}

	}

	private void confirmBlockTransactionSpentBatch(Block block, BlockStoreInterface blockStore)
			throws BlockStoreException {
		// Queue every spent row of every tx in the block; rows are flushed in a
		// SINGLE batched UPDATE per confirm cycle (flushConfirmSpentBatch in
		// confirmBlocksSorted) instead of one executeBatch per block.
		List<SpentRow> pending = pendingSpentRows.get();
		for (Transaction tx : block.getTransactions()) {
			if (tx.isCoinBase()) continue;
			for (TransactionInput in : tx.getInputs()) {
				pending.add(new SpentRow(in.getOutpoint().getBlockHash(), in.getOutpoint().getTxHash(),
						in.getOutpoint().getIndex(), block.getHash()));
			}
		}
	}

	private void flushConfirmSpentBatch(List<SpentRow> pending, BlockStoreInterface blockStore)
			throws BlockStoreException {
		if (pending.isEmpty()) {
			return;
		}
		int rows = pending.size();
		List<Sha256Hash> blockHashes = new ArrayList<>(rows);
		List<Sha256Hash> txHashes = new ArrayList<>(rows);
		List<Long> indexes = new ArrayList<>(rows);
		List<Sha256Hash> spenders = new ArrayList<>(rows);
		for (SpentRow r : pending) {
			blockHashes.add(r.blockHash);
			txHashes.add(r.txHash);
			indexes.add(r.index);
			spenders.add(r.spender);
		}
		long startMs = System.currentTimeMillis();
		blockStore.updateTransactionOutputSpentBatch(blockHashes, txHashes, indexes, spenders);
		long[] s = confirmSpentStats.get();
		s[0] += rows;
		s[1] += System.currentTimeMillis() - startMs;
		s[2] += 1;
		pending.clear();
	}

	private boolean checkSpentChainlength(UTXO prevOut, Block block, BlockStoreInterface store)
			throws BlockStoreException {
		if (block.getHash().equals(prevOut.getSpenderBlockHash())) {
			return false;
		} else {
			// other with conflict
			if (prevOut.getSpenderBlockHash() != null) {
				BlockWrap conflictBlock = getBlockWrap(prevOut.getSpenderBlockHash(), store);
				if (conflictBlock == null)
					return false;
				if (conflictBlock.getBlockEvaluation().getChainlength() > -1) {
					return true;
				}

			}
		}
		return false;
	}

	public void evictTransactionsAndBlockEva(Block block, BlockStoreInterface blockStore) throws BlockStoreException {

		// Large batches: clearing both caches once is far cheaper than the
		// thousands of per-key Spring @CacheEvict proxy calls (each proxies,
		// evaluates SpEL, and does a cache-manager lookup). Correctness is
		// identical — eviction only invalidates stale API-facing reads.
		if (block.getTransactions().size() > 500) {
			cacheBlockService.evictAccountBalance();
			cacheBlockService.evictOutputs();
			cacheBlockService.evictBlockEvaluation(block.getHash());
			return;
		}

		// Small blocks: targeted per-address eviction keeps the hot cache warm.
		java.util.Set<String> addresses = new java.util.HashSet<>();
		for (final Transaction tx : block.getTransactions()) {
			boolean isCoinBase = tx.isCoinBase();
			for (TransactionOutput out : tx.getOutputs()) {
				Script script = getScript(out.getScriptBytes());
				addresses.add(getScriptAddress(script));
				addresses.add(fromAddress(tx, isCoinBase));
			}
		}
		for (String address : addresses) {
			cacheBlockService.evictAccountBalance(address, blockStore);
			cacheBlockService.evictOutputs(address, blockStore);
		}
		cacheBlockService.evictBlockEvaluation(block.getHash());
	}

	private void syncVirtualOutputConfirmation(Block block, boolean confirmation, BlockStoreInterface blockStore)
			throws BlockStoreException {

		// Output confirmation is derived from the block's confirmed state
		// (blocks.confirmed) on read — no per-output write is needed.
	}

	/**
	 * Adds the specified block and all approved blocks to the confirmed set. This
	 * will confirm and unconfirm all transaction data of the block and make the
	 * used transaction data spent.
	 * 
	 * @param traversedBlockHashes: all block hash is called in this process
	 * @param confirmation:         confirm and revoke confirm
	 */
	protected void confirm(BlockWrap blockWrap, HashSet<Sha256Hash> traversedBlockHashes, long chainlength,
			boolean confirmation, BlockStoreInterface store) throws BlockStoreException {
		// If already confirmed, return
		if (traversedBlockHashes.contains(blockWrap.getBlockHash()))
			return;

		// ORDER_OPEN blocks confirmed inline via the reward chain handler.
		updateBlockConfirm(blockWrap, chainlength, confirmation, store);

		// Keep track of confirmed blocks
		traversedBlockHashes.add(blockWrap.getBlockHash());

	}

	private void updateBlockConfirm(BlockWrap blockWrap, long chainlength, boolean confirmation,
			BlockStoreInterface store) throws BlockStoreException {

		confirmBlockTransactionWithType(blockWrap, chainlength, confirmation, store);

		evictTransactionsAndBlockEva(blockWrap.getBlock(), store);
	}

	private void updateBlockConfirmOnly(Sha256Hash blockhash, long chainlength, boolean confirmation,
			BlockStoreInterface store) throws BlockStoreException {
		queueBlockEvaluation(blockhash, chainlength, confirmation, store);
	}

	public void unconfirm(BlockWrap blockWrap, HashSet<Sha256Hash> traversedBlockHashes, long chainlength,
			BlockStoreInterface blockStore) throws BlockStoreException {
		try {
			confirm(blockWrap, traversedBlockHashes, chainlength, false, blockStore);
		} catch (MissingDependencyException e) {
			// block may be out of order
		}
	}

	public void unconfirmBlocksSorted(BlockStoreInterface store, Set<BlockWrap> blocks,
			HashSet<Sha256Hash> traversedConfirms) throws BlockStoreException {
		unconfirmBlocksSorted(store, blocks, traversedConfirms, false);
	}

	public void unconfirmBlocksSorted(BlockStoreInterface store, Set<BlockWrap> blocks,
			HashSet<Sha256Hash> traversedConfirms, boolean checksum) throws BlockStoreException {

		traversedConfirms = new HashSet<>();
		ArrayList<BlockWrap> arrayList = new ArrayList<>(blocks);
		arrayList.sort(Comparator.comparingLong((BlockWrap w) -> w.getBlock().getHeight()) );
		for (BlockWrap block : arrayList) {
			unconfirm(block, traversedConfirms, -1, store);

		}
		checkSum(store);
	}

	public void confirmBlocksSorted(BlockStoreInterface store, long chainlength, Collection<BlockWrap> blocks,
			HashSet<Sha256Hash> traversedConfirms) throws BlockStoreException {
		confirmBlocksSorted(store, chainlength, false, blocks, traversedConfirms);
	}

	public void confirmBlocksSorted(BlockStoreInterface store, long chainlength, boolean checksum,
			Collection<BlockWrap> blocks, HashSet<Sha256Hash> traversedConfirms) throws BlockStoreException {
		ArrayList<BlockWrap> arrayList = new ArrayList<>(blocks);
		arrayList.sort(Comparator.comparingLong((BlockWrap w) -> w.getBlock().getHeight()));
		// The confirm loop issues a handful of large statements per block; each
		// is committed separately (shared single connection, autocommit). Relax
		// synchronous_commit for the loop exactly like the micro-batch path does,
		// so the writes don't fsync per statement.
		resetConfirmSpentStats();
		List<SpentRow> pending = pendingSpentRows.get();
		pending.clear();
		List<Object[]> pendingEval = pendingBlockEval.get();
		pendingEval.clear();
		long[] evalStats = confirmBlockEvalStats.get();
		evalStats[0] = 0;
		evalStats[1] = 0;
		evalStats[2] = 0;
		long loopStartMs = System.currentTimeMillis();
		int totalTx = 0;
		long loopMs;
		try {
			store.setBatchDurability(true);
			try {
				for (BlockWrap approvedBlock : arrayList) {
					if (approvedBlock.getBlock().getTransactions() != null) {
						totalTx += approvedBlock.getBlock().getTransactions().size();
					}
					confirm(approvedBlock, traversedConfirms, chainlength, true, store);

				}
			} finally {
				// Flush the coalesced spent + block-evaluation writes while
				// synchronous_commit is still relaxed, then restore durability.
				// Even on a mid-cycle exception the collected rows are written,
				// so confirmed block state is not left half-applied.
				try {
					flushBlockEvaluationBatch(store);
				} finally {
					flushConfirmSpentBatch(pending, store);
				}
				store.setBatchDurability(false);
			}
			loopMs = System.currentTimeMillis() - loopStartMs;
		} finally {
			// Safety net: never leak a stale pending list into the next cycle
			// (a flush that throws before draining leaves rows behind).
			pending.clear();
			pendingBlockEval.get().clear();
		}
		long[] s = confirmSpentStats.get();
		logConfirmPerf(arrayList.size(), totalTx, loopMs, s[0], s[1], s[2], evalStats[0], evalStats[1]);
		checkSum(store);
	}

	public boolean checkBestExecutionChain(Block newChainHead, BlockStoreInterface store)
			throws BlockStoreException, VerificationException {
		return true;
	}

	public Block getChainHeadExecution(Block block, BlockStoreInterface store) throws BlockStoreException {

		switch (block.getBlockType()) {
		case BLOCKTYPE_BEACON:
			return getBlock(store.getMaxConfirmedReward().getBlockHash(), store);
		default:
			throw new RuntimeException("block.getBlockType() is wrong " + block.getBlockType());
		}

	}

	/**
	 * Locates the point in the chain at which newBlock and chainHead diverge.
	 * Returns null if no split point was found (ie they are not part of the same
	 * chain). Returns newChainHead or chainHead if they don't actually diverge but
	 * are part of the same chain. return null, if the newChainHead is not complete
	 * locally.
	 */
	public Block findSplit(Block newChainHead, Block oldChainHead, BlockStoreInterface store)
			throws BlockStoreException {
		Block currentChainCursor = oldChainHead;
		Block newChainCursor = newChainHead;
		// Loop until we find the reward block both chains have in common.
		// Example:
		//
		// A -> B -> C -> D
		// *****\--> E -> F -> G
		//
		// findSplit will return block B. oldChainHead = D and newChainHead = G.
		while (!currentChainCursor.equals(newChainCursor)) {
			if (getExecuteChainlength(currentChainCursor) > getExecuteChainlength(newChainCursor)) {
				currentChainCursor = store.get(getExecutionPrev(currentChainCursor));
				checkNotNull(currentChainCursor, "Attempt to follow an orphan chain");

			} else {
				Sha256Hash executionPrev = getExecutionPrev(newChainCursor);
				if (!Sha256Hash.ZERO_HASH.equals(executionPrev)) {
					newChainCursor = store.get(executionPrev);
					checkNotNull(newChainCursor, "Attempt to follow an orphan chain");
				} else {
					newChainCursor = currentChainCursor;
				}

			}
		}
		return currentChainCursor;
	}

	public long getExecuteChainlength(Block block) {
		if (block == null)
			return 0;
		switch (block.getBlockType()) {
		case BLOCKTYPE_BEACON:
			return new RewardInfo().parseChecked(block.getTransactions().get(0).getData()).getChainlength();
		case BLOCKTYPE_INITIAL:
			return 0;

		default:
			throw new RuntimeException("block.getBlockType() is wrong " + block.getBlockType());
		}

	}

	public List<Sha256Hash> getLowerExecuteChainlength(Block newChainHead, BlockStoreInterface store)
			throws BlockStoreException {
		List<Sha256Hash> re = new ArrayList<>();
		switch (newChainHead.getBlockType()) {
		default:
		}
		return re;
	}

	/**
	 * Returns the set of contiguous blocks between 'higher' and 'lower'. Higher is
	 * included, lower is not.
	 */
	protected LinkedList<Block> getPartialChain(Block higher, Block lower, BlockStoreInterface store)
			throws BlockStoreException {
		checkArgument(getExecuteChainlength(higher) > getExecuteChainlength(lower), "higher and lower are reversed");
		LinkedList<Block> results = new LinkedList<>();
		Block cursor = higher;
		while (true) {
			results.add(cursor);
			cursor = checkNotNull(store.get(getExecutionPrev(cursor)), "Ran off the end of the chain");
			if (cursor.equals(lower))
				break;
		}
		return results;
	}

}
