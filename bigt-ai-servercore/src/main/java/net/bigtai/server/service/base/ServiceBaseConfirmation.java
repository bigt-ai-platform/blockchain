/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.server.service.base;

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

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;
import net.bigtai.exception.VerificationException.InfeasiblePrototypeException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.DataClassName;
import net.bigtai.core.PQKey;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.core.SpentBlock;
import net.bigtai.core.SpentBlockData;
import net.bigtai.core.StablecoinPolicy;
import net.bigtai.core.Token;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.core.TokenType;
import net.bigtai.core.Tokensums;
import net.bigtai.core.TokensumsMap;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.script.Script;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.core.ConflictCandidate;
import net.bigtai.server.core.ConflictPoint;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.data.TransactionStatus;
import net.bigtai.server.data.TransactionStatusRecord;
import net.bigtai.server.service.base.handler.BlockConfirmationExtension;
import net.bigtai.server.service.base.handler.BlockConfirmationExtensionRegistry;
import net.bigtai.server.service.base.handler.ContractConnectSupport;
import net.bigtai.server.service.base.handler.ContractExecutionExtension;
import net.bigtai.server.service.base.handler.ContractExecutionExtensionRegistry;
import net.bigtai.server.service.base.handler.OrderConfirmationExtension;
import net.bigtai.server.service.base.handler.OrderConfirmationExtensionRegistry;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.server.data.OrderMatchingResult;
import net.bigtai.server.service.CacheBlockService;
 
 
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreInterface.OutputSpentStatus;
import net.bigtai.store.DurableAdmissionStore;

public abstract class ServiceBaseConfirmation extends ServiceBaseOrder {

	private static final Logger logger = LoggerFactory.getLogger(ServiceBaseConfirmation.class);

	/** Sentinel: no conflicting spend/issuance exists. */
	public static final long NoConflict = -10;
	/** Sentinel: the conflicting spend/issuance is already confirmed. */
	public static final long ConflictWithConfirmed = -5;
	/**
	 * Conflict returned when the outpoint being spent was CREATED by a block
	 * that is parked (solid &lt; 0) — e.g. the output of a double-spend loser.
	 * Positive so {@link #hasConflictDependency(long, boolean)} treats it as a
	 * conflict for both check modes (and the caller parks the spender at
	 * chainlength -1).
	 */
	public static final long ConflictWithParkedSource = 1;

	/**
	 * Chainlength stored on a block that was invalidated by a conflict. It is
	 * persisted in {@code blocks.chainlength} and therefore identical on every
	 * node holding the branch, unlike {@code solid} (per-node parking flag,
	 * reset by rehabilitation and set asynchronously on conflict detection).
	 * -1 keeps its original meaning "stored but not referenced by a beacon yet",
	 * so a conflict must be strictly below -1. H7 reads this marker instead of
	 * {@code solid}.
	 */
	public static final long ConflictChainlength = -2;

	/** True while the mempool is below half its configured admission cap. */
	private boolean mempoolHasRoom() {
		try {
			net.bigtai.server.config.ServerConfiguration cfg = serverConfiguration;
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
	private net.bigtai.server.service.MempoolService mempoolService;

	/**
	 * The recovery pool. Most confirmation/check paths instantiate
	 * {@code ServiceBaseCheck}/{@code ServiceVerifyReward} manually, outside
	 * Spring, so their inherited field is null; fall back to the registered
	 * process singleton instead of silently dropping orphaned transactions.
	 */
	protected final net.bigtai.server.service.MempoolService mempool() {
		return mempoolService != null ? mempoolService
				: net.bigtai.server.service.MempoolService.getProcessInstance();
	}

	/** Wire the recovery pool for subclasses constructed outside Spring. */
	protected final void setMempoolService(net.bigtai.server.service.MempoolService mempoolService) {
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
	// paired beacon connect. H-4: it is keyed by the confirmed-head token, so a
	// sweep gathered under one head can never answer a connect under a different
	// one (that reused stale "no conflict" verdicts).
	// Volatile single slot: only one proposal runs at a time per node.
	private static volatile Map<String, Long> latestSweepConflicts = Map.of();
	private static volatile String latestSweepToken;

	/**
	 * Proposal side: hand the sweep's conflict resolutions to the paired
	 * beacon connect for the SAME confirmed head.
	 */
	public static void publishLatestSweep(String token, Map<String, Long> resolutions) {
		if (resolutions == null || token == null) {
			return;
		}
		latestSweepToken = token;
		latestSweepConflicts = new HashMap<>(resolutions);
	}

	/**
	 * Connect side: consume the latest proposal sweep's conflict resolutions
	 * only when it was built for the same confirmed head.
	 */
	public static Map<String, Long> loadLatestSweep(String token) {
		return token != null && token.equals(latestSweepToken) ? latestSweepConflicts : Map.of();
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

	/**
	 * True when {@code blockhash} was confirmed earlier in the CURRENT confirm
	 * pass on this thread: its confirmed flag is queued but not flushed yet, so
	 * {@code isBlockConfirmed} still reads false. A pre-confirm uniqueness rule
	 * (an L1 nullifier, an action sequence) must count such a block, or two
	 * duplicates referenced by one beacon both confirm. Read-only.
	 */
	public static boolean isQueuedForConfirmation(Sha256Hash blockhash) {
		if (blockhash == null) {
			return false;
		}
		for (Object[] row : pendingBlockEval.get()) {
			if (blockhash.equals(row[0])) {
				return true;
			}
		}
		return false;
	}

	private void flushBlockEvaluationBatch(BlockStoreInterface store, Sha256Hash confirmingBeacon)
			throws BlockStoreException {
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
		// N9: resolve the confirming beacon per position so a reorg
		// re-confirmation on the winning branch takes the new position while a
		// same-branch re-reference keeps the earliest (VAL-N13). The live
		// confirm path passes the beacon explicitly; legacy direct tests fall
		// back to the confirmed reward row for that position.
		List<Sha256Hash> confirmingBeacons = new ArrayList<>(n);
		java.util.Map<Long, Sha256Hash> beaconByPosition = new java.util.HashMap<>();
		for (Long chainlength : chainlengths) {
			Sha256Hash beacon;
			if (confirmingBeacon != null) {
				beacon = confirmingBeacon;
			} else if (beaconByPosition.containsKey(chainlength)) {
				beacon = beaconByPosition.get(chainlength);
			} else {
				beacon = confirmedBeaconAtPosition(chainlength, store);
				beaconByPosition.put(chainlength, beacon);
			}
			confirmingBeacons.add(beacon);
		}
		long startMs = System.currentTimeMillis();
		store.updateBlockEvaluationConfirmedBatch(hashes, chainlengths, confirmingBeacons);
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
		final long chainlength;
		final Sha256Hash confirmingBeacon;

		SpentRow(Sha256Hash blockHash, Sha256Hash txHash, long index, Sha256Hash spender, long chainlength,
				Sha256Hash confirmingBeacon) {
			this.blockHash = blockHash;
			this.txHash = txHash;
			this.index = index;
			this.spender = spender;
			this.chainlength = chainlength;
			this.confirmingBeacon = confirmingBeacon;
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

	protected ServiceBaseConfirmation(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper,
			net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry sharedHandlerRegistry) {
		super(serverConfiguration, networkParameters, cacheBlockService, jsonmapper, sharedHandlerRegistry);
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
	protected static final java.util.concurrent.ConcurrentHashMap<Sha256Hash, Integer> invalidRetryCounts = new java.util.concurrent.ConcurrentHashMap<>();
	static final int INVALID_RETRY_LIMIT = Integer.getInteger("pos.invalidRetryLimit", 20);
	/**
	 * Blocks whose inputs conflicted with a confirmed spender: solid=-1 and
	 * skipped by rehabilitation (unbounded re-offer would re-charge the full
	 * conflict cost every slot — measured 5-7 s of a 12 s duty on ~40 relics).
	 */
	protected static final java.util.Set<Sha256Hash> conflictParked =
			java.util.concurrent.ConcurrentHashMap.newKeySet();
	/** M (2026-12-17 review): bound the parked set; it is cleared on reorg. */
	private static final int MAX_CONFLICT_PARKED = 4096;

	/**
	 * Negative-chainlength blocks already reconciled after the sweep rejected
	 * them for best-execution-chain reasons. Their unique transactions are
	 * re-queued once; without this they stayed BATCHED on the dead branch
	 * forever (measured 4,347 txs after a 6k prod burst).
	 */
	protected static final java.util.Set<Sha256Hash> bestExecutionReconciled =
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

	/**
	 * 2026-12-20 review item 2: the producer must apply the SAME
	 * referenced-block validation the confirming verifier applies
	 * ({@code ServiceVerifyReward.checkReferencedSolidity}). A deterministic
	 * FailState there makes the whole beacon Invalid, so a proposer that keeps
	 * naming such a block freezes the chain (the initial-issuance replay halt).
	 * The default mirrors the verifier; tests override it to inject a verdict.
	 */
	protected SolidityState checkReferencedBlockForSweep(Block block, BlockStoreInterface store)
			throws BlockStoreException {
		// Structural/full validation only. The pre-confirm veto depends on
		// ordered prior references in the beacon and is evaluated once over the
		// selected reference set at the beacon's own chainlength, not per
		// candidate against stale state.
		return newServiceBaseCheck().checkReferencedBlockSolidity(block, store);
	}

	/**
	 * Chainlength- and branch-aware sweep hook. The proposal resolves the full
	 * ordered verdict through {@link net.bigtai.server.service.base.SettlementReferences#resolveForProposal}
	 * before the per-cycle cap; this overload exists so a subclass/proposal can
	 * consume the beacon's own chainlength and reward parent without changing
	 * the per-candidate structural contract.
	 */
	protected SolidityState checkReferencedBlockForSweep(Block block, long beaconChainlength,
			Sha256Hash rewardParent, BlockStoreInterface store) throws BlockStoreException {
		if (rewardParent == null) {
			return checkReferencedBlockForSweep(block, store);
		}
		// The verifier judges a referenced lifecycle/issuance block against the
		// confirming beacon's reward parent (the state the beacon settles
		// against). The sweep must use the same anchor or it would name a block
		// whose validity depends on a candidate-chosen older DAG parent and
		// every honest beacon would fail verification.
		return newServiceBaseCheck()
				.withReferenceSlashAnchor(rewardParent)
				.checkReferencedBlockSolidity(block, store);
	}

	private long nextBeaconChainlengthForSweep(BlockStoreInterface store) {
		try {
			net.bigtai.core.TXReward tip = store.getMaxConfirmedReward();
			return tip != null ? tip.getChainLength() + 1 : 1L;
		} catch (Exception e) {
			return 1L;
		}
	}

	/**
	 * Park a deterministically invalid block so it is never re-offered.
	 * 2026-12-21 review item 17: also persist {@code solid=-1}; the sweep query
	 * (and rehabilitation) already exclude that state, so it is not re-parsed
	 * every slot. A reorg clears the parked set and resets the row.
	 */
	private void parkRejected(Sha256Hash hash, BlockStoreInterface store) {
		if (hash == null) {
			return;
		}
		if (conflictParked.size() >= MAX_CONFLICT_PARKED) {
			conflictParked.clear();
		}
		conflictParked.add(hash);
		try {
			store.updateBlockEvaluationSolid(hash, -1);
			cacheBlockService.evictBlockEvaluation(hash);
		} catch (Exception e) {
			logger.debug("could not persist parked state for {}: {}", hash, e.getMessage());
		}
	}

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
		addAllUnconfirmedBlocks(blocks, cutoffheight, blocktypes, checkChainlength, store, alreadyReferenced,
				nextBeaconChainlengthForSweep(store), null);
	}

	public void addAllUnconfirmedBlocks(Set<BlockWrap> blocks, long cutoffheight, List<BlockType> blocktypes,
			boolean checkChainlength, BlockStoreInterface store, Set<Sha256Hash> alreadyReferenced,
			long beaconChainlength)
			throws BlockStoreException {
		addAllUnconfirmedBlocks(blocks, cutoffheight, blocktypes, checkChainlength, store, alreadyReferenced,
				beaconChainlength, null);
	}

	public void addAllUnconfirmedBlocks(Set<BlockWrap> blocks, long cutoffheight, List<BlockType> blocktypes,
			boolean checkChainlength, BlockStoreInterface store, Set<Sha256Hash> alreadyReferenced,
			long beaconChainlength, Sha256Hash rewardParent)
			throws BlockStoreException {
		if (!Boolean.parseBoolean(System.getProperty("pos.referenceAllBlocks", "true"))) {
			return;
		}
		addAllUnconfirmedBlocksInternal(blocks, cutoffheight, blocktypes, checkChainlength, store,
				alreadyReferenced, beaconChainlength, rewardParent);
	}

	private void addAllUnconfirmedBlocksInternal(Set<BlockWrap> blocks, long cutoffheight,
			List<BlockType> blocktypes, boolean checkChainlength, BlockStoreInterface store,
			Set<Sha256Hash> alreadyReferenced, long beaconChainlength, Sha256Hash rewardParent)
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
				skipMissing = 0, skipTransient = 0, skipInvalid = 0, skipUnproven = 0;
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
			// 2026-12-21 review item 17: a parked deterministic rejection is not
			// re-validated every slot.
			if (conflictParked.contains(hash)) {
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
			try {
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
			} catch (net.bigtai.server.data.TransientCheckException | BlockStoreException e) {
				// H1 (2026-12-07 review): one unreadable candidate must not
				// cancel the whole proposal. Skip it; the next slot retries.
				skipTransient++;
				logger.debug("addAllUnconfirmedBlocks skipped unreadable candidate {}", hash, e);
			}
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
					try {
						checked = !hasSpentInputs(java.util.Collections.singleton(wrap), checkChainlength, store);
					} catch (net.bigtai.server.data.TransientCheckException e) {
						// H1: a temporary conflict-read failure is not a verdict.
						// Skip this candidate and keep building the proposal.
						skipTransient++;
						logger.debug("addAllUnconfirmedBlocks skipped candidate {} after a retryable read",
								hash, e);
						continue;
					}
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
					try {
						checked = checked && checkBestExecutionChain(wrap.getBlock(), store);
					} catch (net.bigtai.server.data.TransientCheckException | BlockStoreException e) {
						skipTransient++;
						logger.debug("addAllUnconfirmedBlocks skipped candidate {} after a retryable chain read",
								hash, e);
						continue;
					}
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
					// 2026-12-20 review item 2: never name a block the verifier
					// will reject. A FailState here is deterministic (the same
					// verdict on every node), so referencing it would make every
					// honest beacon Invalid and stall the head. A not-success
					// state (missing dependency) is NOT a verdict: keep the
					// reference and let the beacon defer, exactly as before.
					try {
						SolidityState referencedState = checkReferencedBlockForSweep(wrap.getBlock(),
								beaconChainlength, rewardParent, store);
						if (referencedState != null && referencedState.notSuccessState()) {
							// 2026-12-21 review item 2: a NOT-SUCCESS reference is
							// not a verdict. The verifier defers such a beacon, so
							// naming it every slot freezes the head. Skip it for
							// this proposal; a deterministic FailState is parked.
							checked = false;
							skipUnproven++;
							if (referencedState.isFailState()) {
								parkRejected(hash, store);
								logger.debug("addAllUnconfirmedBlocks skipped candidate {}: verifier "
										+ "rejects the referenced block", hash);
							}
						}
					} catch (net.bigtai.server.data.TransientCheckException | BlockStoreException e) {
						skipTransient++;
						logger.debug("addAllUnconfirmedBlocks skipped candidate {} after a retryable "
								+ "referenced-block read", hash, e);
						continue;
					} catch (net.bigtai.exception.VerificationException e) {
						// 2026-12-21 review item 12: the full check throws some
						// verdicts even in non-throwing mode. A thrown verdict must
						// not escape the sweep (it emptied the whole reference set).
						checked = false;
						if (e instanceof net.bigtai.exception.VerificationException
								.MissingDependencyException) {
							skipTransient++;
						} else {
							skipInvalid++;
							parkRejected(hash, store);
							logger.debug("addAllUnconfirmedBlocks skipped candidate {}: verifier threw {}",
									hash, e.getMessage());
						}
					}
				}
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
			// 2026-12-22 item 22: the deadlock-break winner must pass the same
			// verifier-equivalent checks as a normal candidate. Duplicate
			// siblings skipped the chain/solidity checks above, so picking the
			// lowest hash unconditionally could reference a block the verifier
			// rejects and freeze the head. If every sibling fails, refs=0 is
			// still a valid beacon.
			java.util.List<BlockWrap> orderedSiblings = new java.util.ArrayList<>(conflictingSiblings);
			orderedSiblings.sort(java.util.Comparator.comparing(BlockWrap::getBlockHash));
			for (BlockWrap cw : orderedSiblings) {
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
				if (checkChainlength) {
					try {
						if (!checkBestExecutionChain(cw.getBlock(), store)) {
							skipChain++;
							continue;
						}
					} catch (net.bigtai.server.data.TransientCheckException | BlockStoreException e) {
						skipTransient++;
						logger.debug("deadlock-break skipped {} after a retryable chain read",
								cw.getBlockHash(), e);
						continue;
					}
				}
				try {
					SolidityState referencedState = checkReferencedBlockForSweep(cw.getBlock(),
							beaconChainlength, rewardParent, store);
					if (referencedState != null && referencedState.notSuccessState()) {
						skipUnproven++;
						if (referencedState.isFailState()) {
							parkRejected(cw.getBlockHash(), store);
						}
						continue;
					}
				} catch (net.bigtai.server.data.TransientCheckException | BlockStoreException e) {
					skipTransient++;
					logger.debug("deadlock-break skipped {} after a retryable referenced-block read",
							cw.getBlockHash(), e);
					continue;
				} catch (net.bigtai.exception.VerificationException e) {
					if (e instanceof net.bigtai.exception.VerificationException
							.MissingDependencyException) {
						skipTransient++;
					} else {
						skipInvalid++;
						parkRejected(cw.getBlockHash(), store);
					}
					continue;
				}
				winner = cw;
				break;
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
					+ "skipTransient={} skipInvalid={} skipUnproven={} lastBeaconReprocess={}",
					scanned, newRefs, skipExisting, skipConfirmed, skipNullWrap, skipType,
					skipConflict, skipChain, skipMissing, skipTransient, skipInvalid,
					skipUnproven, lastBeaconReprocess);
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

	protected BlockWrap getCachedBlockWrap(Sha256Hash hash, BlockStoreInterface store) throws BlockStoreException {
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
					// H9 (2026-12-03 review): queue the REFERENCED block, not
					// the parent's predecessors again. The old call re-queued
					// `block`'s parents and never queued `pred`, so a beacon's
					// referenced blocks were not confirmed by the beacon that
					// named them (an epoch-start beacon could wait forever).
					blockQueueSet.add(req);
					blockQueue.add(pred);
					addPredecessors(store, blockQueue, blockQueueSet, pred);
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
							// H7: persist the conflict on the chain fact
							// (chainlength), not only the per-node solid flag.
							store.updateBlockEvaluationChainlengthIfUnconfirmed(c.getBlock().getBlock().getHash(),
									ConflictChainlength);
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
							if (conflictParked.size() >= MAX_CONFLICT_PARKED) {
								// M: bound the process-local set; a later conflict
								// is re-parked, so clearing only costs one re-offer.
								conflictParked.clear();
							}
							conflictParked.add(c.getBlock().getBlock().getHash());
							store.updateBlockEvaluationSolidIfUnconfirmed(c.getBlock().getBlock().getHash(), -1);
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
							// H5/K6: an unreadable dependency is missing chain
							// state, not proof that the input was spent. Retry the
							// confirm instead of dropping the block.
							throw new net.bigtai.server.data.TransientCheckException(
									"spent-input dependency is not readable", e);
						}
					});
			breakdown[1] += System.currentTimeMillis() - loopStart;
		} catch (net.bigtai.server.data.TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			// M7: a spent-input check that could not run is NOT a pass, and it
			// must not become a permanent "spent" verdict either. A retryable
			// error keeps the references and the block for the next pass.
			logger.warn("hasSpentInputs could not complete; retrying: {}", e.toString());
			throw new net.bigtai.server.data.TransientCheckException(
					"spent-input check could not complete", e);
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
					net.bigtai.core.BlockEvaluation ev = store.getBlockEvaluationsByhashs(confirmedBlock);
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
					net.bigtai.server.service.MempoolService pool = mempool();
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
		// H-4: one entry per (outpoint, CLAIMING BLOCK). Keying by the outpoint
		// alone let a second block in the same cycle reuse the first claimant's
		// "no conflict" verdict and double-spend.
		Map<String, TransactionOutPoint> outpointByKey = new HashMap<>();
		Map<String, BlockWrap> claimantByKey = new HashMap<>();
		for (BlockWrap bw : blocks) {
			for (ConflictCandidate c : bw.toConflictCandidates()) {
				if (c.getConflictPoint().getType() == ConflictPoint.ConflictType.TXOUT) {
					TransactionOutPoint op = c.getConflictPoint().getConnectedOutpoint();
					String key = txoutCacheKey(op, bw.getBlockHash());
					if (!cache.containsKey(key)) {
						outpoints.add(op);
						outpointByKey.putIfAbsent(key, op);
						claimantByKey.putIfAbsent(key, bw);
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
		int fallbackCount = 0;
		for (Map.Entry<String, TransactionOutPoint> e : outpointByKey.entrySet()) {
			String key = e.getKey();
			if (cache.containsKey(key)) {
				continue;
			}
			TransactionOutPoint op = e.getValue();
			BlockWrap claimant = claimantByKey.get(key);
			OutputSpentStatus u = utxos.get(op);
			long verdict;
			if (u == null) {
				// Outpoints with no outputs row: replicate checkUTXOSpent's fallback
				// (load the creating block and solidify it). Only reached for outputs
				// whose creating block is not yet saved.
				verdict = NoConflict;
				if (claimant != null) {
					for (ConflictCandidate c : claimant.toConflictCandidates()) {
						if (c.getConflictPoint().getType() == ConflictPoint.ConflictType.TXOUT
								&& op.equals(c.getConflictPoint().getConnectedOutpoint())) {
							verdict = checkUTXOSpent(c, checkChainlength, store);
							fallbackCount++;
							break;
						}
					}
				}
			} else {
				verdict = claimant == null ? NoConflict
						: spentByOther(claimant, op, u, spenderWraps, checkChainlength, store);
				// H7: an output created by a CONFLICT-PARKED block is not
				// spendable. Read the persisted conflict marker (chainlength
				// below -1), never the per-node `solid` flag: solid is set
				// asynchronously by local conflict detection and reset by
				// rehabilitation, so two nodes on the same branch disagreed
				// about the same child spend. A merely unreferenced source
				// (chainlength -1) stays spendable; transaction chains inside
				// the approval window and the bridge's permissive blocks depend
				// on that.
				if (verdict == NoConflict && claimant != null && u.sourceChainlength() < -1) {
					verdict = ConflictWithParkedSource;
				}
			}
			cache.put(key, verdict);
		}
		long fillMs = System.currentTimeMillis() - fillStart;
		if (outpoints.size() >= 1000) {
			logger.info("prefetch: newOutpoints={} collect={}ms db={}ms fill={}ms fallback={}",
					outpoints.size(), collectMs, dbMs, fillMs, fallbackCount);
		}
	}

	/**
	 * H-4: identity of one conflict resolution. The outpoint alone is shared by
	 * every block that claims it, so it is not a cache identity: the claimant
	 * decides whether the spend is ours (no conflict) or someone else's.
	 */
	private static String txoutCacheKey(TransactionOutPoint op, Sha256Hash claimantBlock) {
		return "TXOUT:" + (claimantBlock == null ? "-" : claimantBlock) + ":"
				+ op.getBlockHash() + ":" + op.getTxHash() + ":" + op.getIndex();
	}

	/**
	 * Mirrors {@link #checkUTXOSpent}'s non-null branch plus
	 * {@link #checkSpentByOther} against a batched-fetched UTXO row, so the
	 * prefetch resolves the same {@code long} result the per-candidate path
	 * would compute without extra DB round-trips.
	 */
	private long spentByOther(BlockWrap claimant, TransactionOutPoint op, OutputSpentStatus utxo,
			Map<Sha256Hash, BlockWrap> spenderWraps, boolean checkChainlength, BlockStoreInterface store) {
		Sha256Hash spender = utxo.spenderBlockHash();
		if (claimant.getBlockHash().equals(spender)) {
			if (utxo.confirmed())
				return NoConflict;
		} else if (spender != null) {
			// C1: a burned bond or a cancelled slashing mint carries ZERO_HASH
			// as its marker and has no block at all. That marker is never
			// permission to spend the output again — fail closed. An ordinary
			// spender that is not stored locally is a sync gap (defer/reconnect
			// handles it), not a burn.
			if (Sha256Hash.ZERO_HASH.equals(spender)) {
				return ConflictWithParkedSource;
			}
			BlockWrap conflictBlock = spenderWraps.get(spender);
			if (conflictBlock == null)
				return conflictForUnstoredSpender(claimant, op, checkChainlength, spender, store);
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
	 * VAL-N12: the spender block body is not stored. Before this fix the answer
	 * was "no conflict", so a spend older than the 40-beacon reward window (or
	 * one whose spender bytes a {@code fullpruned} store had blanked) could be
	 * spent a second time. The durable spend index still names the spender and
	 * the position it confirmed at.
	 */
	/** The nearest BEACON/INITIAL ancestor of a non-beacon block, or null. */
	private static Block nearestBeaconAncestor(Block block, BlockStoreInterface store) throws BlockStoreException {
		Block cursor = block;
		for (int depth = 0; cursor != null && depth < 64; depth++) {
			Sha256Hash parentHash = cursor.getPrevBlockHash();
			if (parentHash == null) {
				return null;
			}
			Block parent = store.get(parentHash);
			if (parent == null) {
				return null;
			}
			if (parent.getBlockType() == BlockType.BLOCKTYPE_BEACON
					|| parent.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
				return parent;
			}
			cursor = parent;
		}
		return null;
	}

	private long conflictForUnstoredSpender(BlockWrap claimant, TransactionOutPoint op, boolean checkChainlength,
			Sha256Hash spender, BlockStoreInterface store) {
		if (op == null || spender == null || claimant == null) {
			return NoConflict;
		}
		java.util.List<BlockStoreInterface.SpendIndexEntry> entries;
		try {
			entries = store.getSpendIndexes(op.getBlockHash(), op.getTxHash(), op.getIndex());
		} catch (Exception e) {
			throw new net.bigtai.server.data.TransientCheckException(
					"spend index is not readable for " + op, e);
		}
		if (entries == null || entries.isEmpty()) {
			// N1 (2026-12-14 review): the output row says spent, but no durable
			// branch-scoped row exists. That is missing state, not a permit.
			throw new net.bigtai.server.data.TransientCheckException(
					"spend index has no row for a confirmed spend: " + op);
		}
		Sha256Hash anchor;
		try {
			Block parent = net.bigtai.server.service.SlotService.storedRewardParent(claimant.getBlock(), store);
			anchor = parent != null ? parent.getHash() : null;
		} catch (net.bigtai.server.data.TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			throw new net.bigtai.server.data.TransientCheckException(
					"claimant reward parent is not readable for " + claimant.getBlockHash(), e);
		}
		if (anchor == null) {
			// R-8 (2026-12-15 review): a non-beacon claimant has no RewardInfo
			// parent. Walk its DAG ancestry to the nearest beacon instead of
			// deferring forever on a pruned node.
			Block branchAnchor;
			try {
				branchAnchor = nearestBeaconAncestor(claimant.getBlock(), store);
			} catch (net.bigtai.server.data.TransientCheckException e) {
				throw e;
			} catch (Exception e) {
				throw new net.bigtai.server.data.TransientCheckException(
						"claimant branch anchor is not readable for " + claimant.getBlockHash(), e);
			}
			anchor = branchAnchor == null ? null : branchAnchor.getHash();
		}
		if (anchor == null) {
			throw new net.bigtai.server.data.TransientCheckException(
					"claimant branch anchor is missing for " + claimant.getBlockHash());
		}
		boolean onBranch = false;
		long bestChainlength = -1L;
		for (BlockStoreInterface.SpendIndexEntry entry : entries) {
			if (entry.confirmingBeaconHash() == null) {
				// An old-build row without a branch identity is missing state.
				throw new net.bigtai.server.data.TransientCheckException(
						"spend-index row has no confirming beacon for " + op);
			}
			boolean visible;
			try {
				visible = net.bigtai.server.service.base.SettlementReferences.confirmedOnAncestry(
						entry.confirmingBeaconHash(), anchor, store);
			} catch (net.bigtai.exception.VerificationException.MissingDependencyException e) {
				throw new net.bigtai.server.data.TransientCheckException(
						"spend-index confirming beacon is not available for " + op, e);
			} catch (net.bigtai.server.data.TransientCheckException e) {
				throw e;
			} catch (Exception e) {
				throw new net.bigtai.server.data.TransientCheckException(
						"spend-index ancestry is not readable for " + op, e);
			}
			if (!visible) {
				continue; // a spend on a sibling branch does not conflict here
			}
			onBranch = true;
			long chainlength = entry.confirmedChainlength();
			if (chainlength <= 0) {
				try {
					chainlength = net.bigtai.server.service.base.SettlementReferences
							.confirmationChainlengthOnAncestry(entry.confirmingBeaconHash(), anchor, store);
					if (chainlength < 0) {
						chainlength = net.bigtai.server.service.base.SettlementReferences
								.confirmationChainlengthOnAncestry(entry.spenderBlockHash(), anchor, store);
					}
				} catch (net.bigtai.server.data.TransientCheckException e) {
					throw e;
				} catch (net.bigtai.exception.VerificationException.MissingDependencyException e) {
					throw new net.bigtai.server.data.TransientCheckException(
							"spend-index position ancestry is unavailable for "
									+ entry.spenderBlockHash(), e);
				} catch (Exception e) {
					throw new net.bigtai.server.data.TransientCheckException(
							"spend-index position is not readable for " + entry.spenderBlockHash(), e);
				}
			}
			if (chainlength > bestChainlength) {
				bestChainlength = chainlength;
			}
		}
		if (!onBranch) {
			return NoConflict;
		}
		if (checkChainlength) {
			if (bestChainlength <= 0) {
				// The index proves a confirmed spend but its position is not
				// derivable. Defer rather than call it "no conflict".
				throw new net.bigtai.server.data.TransientCheckException(
						"spend-index position is unavailable for " + spender);
			}
			return bestChainlength;
		}
		return ConflictWithConfirmed;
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
			String key = txoutCacheKey(op, c.getBlock().getBlockHash());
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
			Sha256Hash branchAnchor = StablecoinPolicySupport.branchAnchorForConflict(
					c.getBlock().getBlock(), store);
			StablecoinPolicySupport.ActivePolicy confirmed = StablecoinPolicySupport
					.confirmedPolicyOnAncestry(store, connectedPolicy.getTokenid(),
							connectedPolicy.getPolicyversion(), branchAnchor);
			if (confirmed == null || confirmed.blockHash.equals(c.getBlock().getBlockHash())) {
				return NoConflict;
			}
			long conflictChainlength = confirmed.chainlength;
			if (conflictChainlength > 0) {
				return conflictChainlength;
			}
			return checkChainlength ? NoConflict : ConflictWithConfirmed;
		}
		case CONTRACTEXECUTE: {
			ContractExecutionExtension extension = ContractExecutionExtensionRegistry.get().orElse(null);
			return extension == null ? NoConflict
					: extension.conflictDependency(this, c, checkChainlength, store);
		}
		case ORDEREXECUTE: {
			OrderConfirmationExtension extension = OrderConfirmationExtensionRegistry.get().orElse(null);
			return extension == null ? NoConflict
					: extension.conflictDependency(this, c, checkChainlength, store);
		}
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
				// C1: a burned bond / cancelled slashing mint is marked spent
				// with ZERO_HASH and has no block. That is never permission to
				// spend the output again. A regular spender absent from this node
				// is a sync gap, not a burn.
				if (Sha256Hash.ZERO_HASH.equals(prev.getSpenderBlockHash())) {
					return ConflictWithParkedSource;
				}
				BlockWrap conflictBlock = getBlockWrap(prev.getSpenderBlockHash(), store);
				if (conflictBlock == null)
					return conflictForUnstoredSpender(c.getBlock(),
							c.getConflictPoint().getConnectedOutpoint(),
							checkChainlength, prev.getSpenderBlockHash(), store);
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
			return net.bigtai.server.service.CanonicalConfirmation.isConfirmed(
					c.getConflictPoint().getConnectedReward().getPrevRewardHash(), store);
		case DOMAINISSUANCE:

			final Token connectedDomainToken = c.getConflictPoint().getConnectedDomainToken();
			s = store.getTokenSpent(Sha256Hash.wrap(connectedDomainToken.getDomainNameBlockHash()));
			if (s == null)
				return false;
			else
				return s.isConfirmed();
		case CONTRACTEXECUTE: {
			ContractExecutionExtension extension = ContractExecutionExtensionRegistry.get().orElse(null);
			return extension != null && extension.usedConfirmed(c, store);
		}
		case ORDEREXECUTE: {
			OrderConfirmationExtension extension = OrderConfirmationExtensionRegistry.get().orElse(null);
			return extension != null && extension.usedConfirmed(c, store);
		}
		case POLICYISSUANCE:
			StablecoinPolicy connectedPolicy = c.getConflictPoint().getConnectedPolicy();
			return StablecoinPolicySupport.confirmedPolicyOnAncestry(store,
					connectedPolicy.getTokenid(), connectedPolicy.getPolicyversion(),
					StablecoinPolicySupport.branchAnchorForConflict(c.getBlock().getBlock(), store)) != null;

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
				String cacheKey = txoutCacheKey(c.getConflictPoint().getConnectedOutpoint(),
						c.getBlock().getBlockHash());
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
				String cacheKey = txoutCacheKey(op, c.getBlock().getBlockHash());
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
			if (m > ConflictWithConfirmed) {
				// H7: record the conflict as a chain fact as well. solid alone
				// is per-node (set here, reset by rehabilitation); the
				// chainlength marker makes a spend of this block's output
				// fail closed identically on every node.
				store.updateBlockEvaluationChainlengthIfUnconfirmed(c.getBlock().getBlockHash(), ConflictChainlength);
				store.updateBlockEvaluationSolidIfUnconfirmed(c.getBlock().getBlockHash(), -1 * m);
			}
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
		case CONTRACTEXECUTE: {
			ContractExecutionExtension extension = ContractExecutionExtensionRegistry.get().orElse(null);
			return extension == null ? null : extension.spendingBlock(this, c, store);
		}
		case ORDEREXECUTE: {
			OrderConfirmationExtension extension = OrderConfirmationExtensionRegistry.get().orElse(null);
			return extension == null ? null : extension.spendingBlock(this, c, store);
		}
		case POLICYISSUANCE:
			StablecoinPolicy connectedPolicy = c.getConflictPoint().getConnectedPolicy();
			StablecoinPolicySupport.ActivePolicy confirmed = StablecoinPolicySupport
					.confirmedPolicyOnAncestry(store, connectedPolicy.getTokenid(),
							connectedPolicy.getPolicyversion(),
							StablecoinPolicySupport.branchAnchorForConflict(c.getBlock().getBlock(), store));
			return confirmed == null ? null : getBlockWrap(confirmed.blockHash, store);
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
		UTXO a = null;		try {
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
		// H7: an output created by a CONFLICT-PARKED block is not spendable.
		// Use the persisted conflict marker (chainlength below -1), not the
		// per-node `solid` parking flag, so every node on the branch agrees. A
		// merely unreferenced source (chainlength -1) remains spendable (the
		// bridge's permissive blocks and in-window transaction chains).
		//
		// Check the SPENDER first: when the output is spent by another block its
		// chainlength is the more specific conflict, and the H-4 claimant test
		// (and the temporary-conflict ordering) relies on that value.
		long verdict = checkSpentByOther(c, checkChainlength, a, store);
		if (verdict == NoConflict && creatingBlockConflictParked(txout, store)) {
			return ConflictWithParkedSource;
		}
		return verdict;

	}

	/**
	 * H7: is the output's creating block conflict-parked on THIS branch? Read
	 * the persisted chainlength conflict marker written by conflict resolution.
	 * A missing or unreadable source is NOT confirmed (fail closed, M7).
	 */
	private boolean creatingBlockConflictParked(TransactionOutPoint txout, BlockStoreInterface store) {
		if (txout == null || txout.getBlockHash() == null) {
			return true;
		}
		try {
			BlockWrap source = getBlockWrap(txout.getBlockHash(), store);
			if (source != null && source.getBlockEvaluation() != null) {
				return source.getBlockEvaluation().getChainlength() < -1;
			}
			return true;
		} catch (Exception e) {
			logger.debug("creatingBlockConflictParked lookup failed for {}", txout, e);
			return true;
		}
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
	private void applyPreConfirmVeto(BlockWrap block, BlockStoreInterface blockStore,
			boolean markGlobalInvalid, Sha256Hash confirmingBeacon) throws BlockStoreException {
		if (markGlobalInvalid) {
			blockStore.updateBlockEvaluationSolid(block.getBlockHash(), -1);
		}
		if (blockStore instanceof DurableAdmissionStore durableStore) {
			// ORDER-only. Propagate a failure: continuing would leave the
			// durable claim held by a vetoed block.
			durableStore.releaseDurableReservations(block.getBlock());
			// A vetoed block will never confirm, so its publication
			// claim is authoritative invalidation: mark it DROPPED so
			// the sender can retry immediately instead of waiting out
			// the publication lease.
			durableStore.invalidatePublishedActions(block.getBlock());
			net.bigtai.server.service.MempoolService pool = mempool();
			if (pool != null) {
				pool.releaseDurableAdmission(block.getBlock());
			}
		}
		// Remove the vetoed block from the persisted settlement set, so
		// a restart/rollback never sees a member confirmation rejected.
		settlementReferenceVetoed(confirmingBeacon, block.getBlockHash(), blockStore);
	}

	private void confirmBlockTransactionWithType(BlockWrap block, long chainlength, boolean confirmation,
			BlockStoreInterface blockStore, ReferenceVerdicts.Result activeVerdict,
			Sha256Hash confirmingBeacon) throws BlockStoreException {
		Sha256Hash effectiveBeacon = effectiveConfirmingBeacon(confirmation, chainlength, blockStore,
				confirmingBeacon);

		// Pre-confirm veto: consume the ONE shared reference verdict passed by
		// the beacon verifier. A contextual rejection is a branch-scoped effect,
		// never a global block invalidation; an accepted reference is not
		// re-judged with a different chainlength/state.
		if (confirmation && activeVerdict != null && activeVerdict.wasEvaluated(block.getBlockHash())) {
			if (activeVerdict.isVetoed(block.getBlockHash())) {
				applyPreConfirmVeto(block, blockStore, false, effectiveBeacon);
				return;
			}
		} else if (confirmation && handlerFor(block.getBlock().getBlockType()).isPresent()) {
			SolidityContext preCtx = SolidityContext.builder().block(block.getBlock()).store(blockStore)
					.chainlength(chainlength).confirmation(confirmation)
					.blockHash(block.getBlockHash()).base(this)
					.confirmingBeacon(effectiveBeacon).branchAnchor(effectiveBeacon)
					.referenceVerdict(activeVerdict).build();
			if (!handlerFor(block.getBlock().getBlockType()).get().checkPreConfirm(preCtx)) {
				applyPreConfirmVeto(block, blockStore, true, effectiveBeacon);
				return;
			}
		}

		// Block-type-independent confirmation extensions: state that is derived
		// from the transaction data of an ordinary block (not from a dedicated
		// block type) is validated here so the veto is consensus-enforced, and
		// applied/unwound once per block below.
		if (confirmation) {
			for (BlockConfirmationExtension extension : BlockConfirmationExtensionRegistry.extensions()) {
				if (!extension.checkPreConfirm(this, block, chainlength, blockStore)) {
					applyPreConfirmVeto(block, blockStore, true, effectiveBeacon);
					return;
				}
			}
		}

		if (confirmation) {
			confirmBlockTransactionSpentBatch(block.getBlock(), chainlength, effectiveBeacon, blockStore);
		} else {
			for (final Transaction tx : block.getBlock().getTransactions()) {
				confirmTransactionSpent(block.getBlock(), false, tx, blockStore, effectiveBeacon);
			}
		}
		// Apply/unwind the block-type-independent extensions before the type
		// dispatch: the handler branch below returns, and a module extension must
		// see every block of the confirmed chain prefix in chainlength order.
		// Confirmations are batched in chainlength order, so the previous block's
		// effect is applied before this block's is validated.
		for (BlockConfirmationExtension extension : BlockConfirmationExtensionRegistry.extensions()) {
			extension.confirmBlock(this, block, confirmation, chainlength, blockStore);
		}
		// Layer strategy: delegate to a registered handler if present.
		if (handlerFor(block.getBlock().getBlockType()).isPresent()) {
			SolidityContext ctx = SolidityContext.builder().block(block.getBlock()).store(blockStore)
					.chainlength(chainlength).confirmation(confirmation)
					.blockHash(block.getBlockHash()).base(this)
					.confirmingBeacon(effectiveBeacon).branchAnchor(effectiveBeacon)
					.referenceVerdict(activeVerdict).build();
			handlerFor(block.getBlock().getBlockType()).get().confirm(ctx);
			return;
		}
		// type-specific updates (fallback when no handler registered)
		switch (block.getBlock().getBlockType()) {
		case BLOCKTYPE_CROSSTANGLE, BLOCKTYPE_FILE, BLOCKTYPE_GOVERNANCE, BLOCKTYPE_INITIAL, BLOCKTYPE_TRANSFER,
				BLOCKTYPE_STAKE, BLOCKTYPE_SLASHING, BLOCKTYPE_EXIT:
			updateBlockConfirmOnly(block.getBlockHash(), chainlength, confirmation, blockStore);
			break;
		case BLOCKTYPE_BEACON:
			confirmReward(block, confirmation, blockStore);
			// Order matching / contract execution / EVM only run on a store
			// provisioned for those domains (l1-order / l1-contract). A Layer-0
			// store has no order or contract tables; l1-order provisions both
			// (it also hosts the prediction-market engine).
			OrderConfirmationExtensionRegistry.get()
					.ifPresent(ext -> {
						try {
							ext.confirmOrderMatching(this, block, confirmation, blockStore, activeVerdict);
						} catch (BlockStoreException e) {
							throw new RuntimeException(e);
						}
					});
			ContractExecutionExtensionRegistry.get()
					.ifPresent(ext -> {
						try {
							ext.confirmContractExecution(this, block, confirmation, blockStore, activeVerdict);
						} catch (BlockStoreException e) {
							throw new RuntimeException(e);
						}
					});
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

	/**
	 * Applies inline contract execution state changes during reward confirmation
	 * when the execution chain is disabled. The contract results were already
	 * computed during reward creation; this method applies the state transitions
	 * (mark events spent, confirm outputs, update contract results).
	 */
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
		// C4 (2026-12-07 review): refuse a sibling confirm BEFORE any write.
		// The unique canonical index is the last line of defence, but by then
		// the previous reward is already marked spent; checking here keeps the
		// batch free of partial writes and reports a retryable deferral.
		if (confirm) {
			Sha256Hash hash = block.getBlock().getHash();
			long chainlength = blockStore.getRewardChainLength(hash);
			if (chainlength < 0) {
				try {
					RewardInfo ri = new RewardInfo()
							.parseChecked(block.getBlock().getTransactions().get(0).getData());
					chainlength = ri != null ? ri.getChainlength() : -1L;
				} catch (Exception e) {
					throw new net.bigtai.server.data.TransientCheckException(
							"reward position is not derivable for " + hash, e);
				}
			}
			if (chainlength >= 0) {
				net.bigtai.core.TXReward existing = blockStore.getRewardConfirmedAtHeight(chainlength);
				if (existing != null && existing.getBlockHash() != null
						&& !existing.getBlockHash().equals(hash)) {
					logger.warn("Canonical reward chain already holds {} at chainlength {}; "
							+ "deferring confirm of {}", existing.getBlockHash(), chainlength, hash);
					throw new net.bigtai.server.data.TransientCheckException(
							"another confirmed reward row occupies this chainlength");
				}
			}
		}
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
		// C4/H4: remove the snapshot when a beacon is unconfirmed. Confirm
		// snapshots are taken by verifyRewardChainConfirmReferenced AFTER
		// recordOutcomes writes the branch summary they depend on. Cache write
		// only; never consensus verdict.
		if (!confirm) {
			net.bigtai.server.service.base.handler.BridgeBeaconSnapshotHookRegistry
					.onBeaconConfirmed(block.getBlock(), false, blockStore);
		}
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

	public void confirmTransaction(Block block, boolean confirm, BlockStoreInterface blockStore)
			throws BlockStoreException {
		confirmTransaction(block, confirm, blockStore, null);
	}

	public void confirmTransaction(Block block, boolean confirm, BlockStoreInterface blockStore,
			Sha256Hash confirmingBeacon) throws BlockStoreException {

		// un/confirm transactions
		for (final Transaction tx : block.getTransactions()) {
			confirmTransaction(block, confirm, tx, blockStore, confirmingBeacon);
		}
	}

	public void confirmTransaction(Block block, boolean confirm, Transaction tx, BlockStoreInterface blockStore)
			throws BlockStoreException {
		confirmTransaction(block, confirm, tx, blockStore, null);
	}

	public void confirmTransaction(Block block, boolean confirm, Transaction tx, BlockStoreInterface blockStore,
			Sha256Hash confirmingBeacon) throws BlockStoreException {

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
					if (prevOut != null) {
						blockStore.updateTransactionOutputSpent(prevOut.getBlockHash(), prevOut.getTxHash(),
								prevOut.getIndex(), true, block.getHash());
						saveSpendIndexFor(block, prevOut, blockStore, confirmingBeacon);
					}
				} else {
					if (prevOut != null && !checkSpentChainlength(prevOut, block, blockStore)) {
						blockStore.updateTransactionOutputSpent(prevOut.getBlockHash(), prevOut.getTxHash(),
								prevOut.getIndex(), false, null);
						deleteSpendIndexFor(block, prevOut, blockStore);
					}
				}
				if (prevOut != null)
					cacheBlockService.evictTransactionOutput(prevOut, blockStore);
			}
		}
	}

	private void confirmTransactionSpent(Block block, boolean confirm, Transaction tx,
			BlockStoreInterface blockStore, Sha256Hash confirmingBeacon) throws BlockStoreException {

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
					if (prevOut != null) {
						blockStore.updateTransactionOutputSpent(prevOut.getBlockHash(), prevOut.getTxHash(),
								prevOut.getIndex(), true, block.getHash());
						saveSpendIndexFor(block, prevOut, blockStore, confirmingBeacon);
					}
				} else {
					// prevOut can be confirmed by other chainlength
					if (prevOut != null && !checkSpentChainlength(prevOut, block, blockStore)) {
						blockStore.updateTransactionOutputSpent(prevOut.getBlockHash(), prevOut.getTxHash(),
								prevOut.getIndex(), false, null);
						deleteSpendIndexFor(block, prevOut, blockStore);
					}
				}
				if (prevOut != null)
					cacheBlockService.evictTransactionOutput(prevOut, blockStore);
			}
		}

	}

	private void confirmBlockTransactionSpentBatch(Block block, long chainlength, Sha256Hash confirmingBeacon,
			BlockStoreInterface blockStore) throws BlockStoreException {
		// Queue every spent row of every tx in the block; rows are flushed in a
		// SINGLE batched UPDATE per confirm cycle (flushConfirmSpentBatch in
		// confirmBlocksSorted) instead of one executeBatch per block.
		List<SpentRow> pending = pendingSpentRows.get();
		for (Transaction tx : block.getTransactions()) {
			if (tx.isCoinBase()) continue;
			for (TransactionInput in : tx.getInputs()) {
				pending.add(new SpentRow(in.getOutpoint().getBlockHash(), in.getOutpoint().getTxHash(),
						in.getOutpoint().getIndex(), block.getHash(), chainlength, confirmingBeacon));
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
		List<BlockStoreInterface.SpendIndexRow> indexRows = new ArrayList<>(rows);
		for (SpentRow r : pending) {
			blockHashes.add(r.blockHash);
			txHashes.add(r.txHash);
			indexes.add(r.index);
			spenders.add(r.spender);
			indexRows.add(new BlockStoreInterface.SpendIndexRow(r.blockHash, r.txHash, r.index, r.spender,
					r.chainlength, r.confirmingBeacon));
		}
		long startMs = System.currentTimeMillis();
		blockStore.updateTransactionOutputSpentBatch(blockHashes, txHashes, indexes, spenders);
		// VAL-N12: keep the durable outpoint->spender fact so a later conflict
		// check still sees this spend after the reward window or block pruning
		// has removed the spender body.
		blockStore.saveSpendIndexBatch(indexRows);
		long[] s = confirmSpentStats.get();
		s[0] += rows;
		s[1] += System.currentTimeMillis() - startMs;
		s[2] += 1;
		pending.clear();
	}

	private void saveSpendIndexFor(Block spender, UTXO prevOut, BlockStoreInterface store,
			Sha256Hash confirmingBeacon) throws BlockStoreException {
		long chainlength = -1L;
		try {
			chainlength = store.getRewardChainLength(spender.getHash());
		} catch (Exception e) {
			// The read path resolves an unknown position from the block row.
			logger.debug("spend-index chainlength unavailable for {}: {}", spender.getHash(), e.toString());
		}
		Sha256Hash beacon = confirmingBeacon != null ? confirmingBeacon
				: confirmedBeaconAtPosition(chainlength, store);
		if (beacon == null || chainlength < 0) {
			// Not a branch-scoped fact yet. No row: the deep-spend check defers.
			return;
		}
		store.saveSpendIndexBatch(List.of(new BlockStoreInterface.SpendIndexRow(prevOut.getBlockHash(),
				prevOut.getTxHash(), prevOut.getIndex(), spender.getHash(), chainlength, beacon)));
	}

	private void deleteSpendIndexFor(Block spender, UTXO prevOut, BlockStoreInterface store)
			throws BlockStoreException {
		store.deleteSpendIndexBatch(List.of(new BlockStoreInterface.SpendIndexRow(prevOut.getBlockHash(),
				prevOut.getTxHash(), prevOut.getIndex(), spender.getHash(), -1L, null)));
	}

	/** The reward beacon confirmed at {@code chainlength}, or null when not stored. */
	private static Sha256Hash effectiveConfirmingBeacon(boolean confirmation, long chainlength,
			BlockStoreInterface store, Sha256Hash explicit) throws BlockStoreException {
		if (explicit != null) {
			return explicit;
		}
		return confirmation ? confirmedBeaconAtPosition(chainlength, store) : null;
	}

	private static Sha256Hash confirmedBeaconAtPosition(long chainlength, BlockStoreInterface store)
			throws BlockStoreException {
		if (chainlength < 0) {
			return null;
		}
		try {
			TXReward reward = store.getRewardConfirmedAtHeight(chainlength);
			return reward != null ? reward.getBlockHash() : null;
		} catch (net.bigtai.server.data.TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			throw new net.bigtai.server.data.TransientCheckException(
					"confirming beacon at chainlength " + chainlength + " is not readable", e);
		}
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
					return stillConfirmedBySpendIndex(prevOut, block.getHash(), store);
				if (conflictBlock.getBlockEvaluation().getChainlength() > -1) {
					return true;
				}

			}
		}
		return false;
	}

	/**
	 * VAL-N12/N8: the spender body is not stored (blanked by {@code fullpruned}).
	 * The durable index still records that the outpoint was confirmed-spent, so
	 * the unconfirm path must keep {@code outputs.spent} set until the matching
	 * unwind removes the index row. Only THIS spender's row counts.
	 */
	private boolean stillConfirmedBySpendIndex(UTXO prevOut, Sha256Hash spender, BlockStoreInterface store) {
		try {
			for (BlockStoreInterface.SpendIndexEntry e : store.getSpendIndexes(prevOut.getBlockHash(),
					prevOut.getTxHash(), prevOut.getIndex())) {
				if (e.spenderBlockHash() != null && e.spenderBlockHash().equals(spender)) {
					return true;
				}
			}
			return false;
		} catch (net.bigtai.server.data.TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			// Unreadable index is missing state, not proof the spend is gone.
			throw new net.bigtai.server.data.TransientCheckException(
					"spend index is not readable for " + prevOut.getBlockHash(), e);
		}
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
		confirm(blockWrap, traversedBlockHashes, chainlength, confirmation, store, null, null);
	}

	protected void confirm(BlockWrap blockWrap, HashSet<Sha256Hash> traversedBlockHashes, long chainlength,
			boolean confirmation, BlockStoreInterface store, ReferenceVerdicts.Result verdict)
			throws BlockStoreException {
		confirm(blockWrap, traversedBlockHashes, chainlength, confirmation, store, verdict, null);
	}

	protected void confirm(BlockWrap blockWrap, HashSet<Sha256Hash> traversedBlockHashes, long chainlength,
			boolean confirmation, BlockStoreInterface store, ReferenceVerdicts.Result verdict,
			Sha256Hash confirmingBeacon) throws BlockStoreException {
		// If already confirmed, return
		if (traversedBlockHashes.contains(blockWrap.getBlockHash()))
			return;

		// ORDER_OPEN blocks confirmed inline via the reward chain handler.
		updateBlockConfirm(blockWrap, chainlength, confirmation, store, verdict, confirmingBeacon);

		// Keep track of confirmed blocks
		traversedBlockHashes.add(blockWrap.getBlockHash());

	}

	private void updateBlockConfirm(BlockWrap blockWrap, long chainlength, boolean confirmation,
			BlockStoreInterface store, ReferenceVerdicts.Result verdict, Sha256Hash confirmingBeacon)
			throws BlockStoreException {

		confirmBlockTransactionWithType(blockWrap, chainlength, confirmation, store, verdict, confirmingBeacon);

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
			// The block is now off the confirmed chain: any action it published
			// can be retried immediately, including an inputless cancellation
			// that has no transaction-status row to recover from. Only stores
			// that persist admission claims have anything to invalidate.
			if (blockStore instanceof DurableAdmissionStore durableStore) {
				durableStore.invalidatePublishedActions(blockWrap.getBlock());
			}
		} catch (VerificationException.L1RollbackDependencyException e) {
			// An L1 prediction rollback was abandoned halfway (its event or
			// cancellation target is not readable yet). Keep the block queued
			// and retry the whole unconfirmation; reporting success here would
			// leave an orphaned result confirmed.
			throw e;
		} catch (VerificationException.MissingDependencyException e) {
			// 2026-12-09 review (user-authorized L0 behaviour change): rethrow on
			// EVERY chain, not only the durable ORDER store. Swallowing it
			// committed a half-finished unwind on the node that hit the gap, and
			// that node's confirmed view then differed from its peers'.
			throw e;
		}
	}

	public void unconfirmBlocksSorted(BlockStoreInterface store, Set<BlockWrap> blocks,
			HashSet<Sha256Hash> traversedConfirms) throws BlockStoreException {
		unconfirmBlocksSorted(store, blocks, traversedConfirms, false);
	}

	public void unconfirmBlocksSorted(BlockStoreInterface store, Set<BlockWrap> blocks,
			HashSet<Sha256Hash> traversedConfirms, boolean checksum) throws BlockStoreException {
		// H9: an unwind moves the confirmed view exactly like a finality write
		// does. Both take the one chain-state monitor, so a reorg can never
		// unconfirm a block while finality is being recorded for it.
		synchronized (net.bigtai.server.service.ChainStateLock.get()) {
			unconfirmBlocksSortedLocked(store, blocks, traversedConfirms, checksum);
		}
	}

	private void unconfirmBlocksSortedLocked(BlockStoreInterface store, Set<BlockWrap> blocks,
			HashSet<Sha256Hash> traversedConfirms, boolean checksum) throws BlockStoreException {

		traversedConfirms = new HashSet<>();
		ArrayList<BlockWrap> arrayList = new ArrayList<>(blocks);
		// H6 (2026-12-01 review): unwind HIGHEST-FIRST on EVERY chain. An
		// ascending sort unwound a parent before its child, so the child's
		// revert ran after the state/outputs it depends on had already been
		// freed. The tie-break keeps equal-height siblings deterministic.
		arrayList.sort(Comparator
				.comparingLong((BlockWrap w) -> w.getBlock().getHeight()).reversed()
				.thenComparing(w -> w.getBlock().getHash().toString()));
		// L1 owns several feature confirmations (order matching, prediction
		// execution) in one beacon unwind. If one of them cannot complete, the
		// whole unwind must roll back: a half-cleared spend or an advanced
		// prediction checkpoint would otherwise survive a dependency failure
		// that the caller retries from the beginning. Non-durable stores (L0)
		// keep their historical per-block writes.
		DurableAdmissionStore durableStore = store instanceof DurableAdmissionStore durable ? durable : null;
		boolean ownBatch = durableStore != null && !durableStore.isDatabaseBatchWrite();
		boolean beganBatch = ownBatch;
		try {
			if (ownBatch) {
				durableStore.beginDatabaseBatchWrite();
			}
			for (BlockWrap block : arrayList) {
				unconfirm(block, traversedConfirms, -1, store);
				// M: a block unconfirmed by a reorg is no longer a parked loser;
				// let it re-enter if the winning branch references it again.
				conflictParked.remove(block.getBlockHash());
			}
			if (ownBatch) {
				durableStore.commitDatabaseBatchWrite();
				ownBatch = false;
			}
		} finally {
			if (beganBatch) {
				if (ownBatch) {
					try {
						durableStore.abortDatabaseBatchWrite();
					} catch (BlockStoreException abortFailure) {
						logger.error("Failed to roll back beacon unconfirmation", abortFailure);
					}
				}
				// commit/abort normally restore auto-commit; make it explicit so
				// a failed finalization cannot leave the shared connection in
				// batch mode for the next caller.
				try {
					durableStore.defaultDatabaseBatchWrite();
				} catch (BlockStoreException resetFailure) {
					logger.error("Failed to reset batch mode after beacon unconfirmation", resetFailure);
				}
				// R1 (2026-12-05 review): the reward cache is evicted inside the
				// batch, so a read after that eviction (or an abort that writes
				// nothing) can leave a value from the pre-unwind view. Clear it
				// again once the batch is durable or rolled back.
				if (cacheBlockService != null) {
					cacheBlockService.evictMaxConfirmedReward();
				}
			}
		}
		checkSum(store);
	}

	public void confirmBlocksSorted(BlockStoreInterface store, long chainlength, Collection<BlockWrap> blocks,
			HashSet<Sha256Hash> traversedConfirms) throws BlockStoreException {
		confirmBlocksSorted(store, chainlength, false, blocks, traversedConfirms);
	}

	/**
	 * R-1: the caller knows which beacon is confirming this set. Carrying it
	 * explicitly is the only way to name it before its reward row exists.
	 * Routes through the overridable 5-arg confirm pass with call-scoped state.
	 */
	public void confirmBlocksSortedWithContext(BlockStoreInterface store, long chainlength,
			Sha256Hash confirmingBeacon, Collection<BlockWrap> blocks,
			HashSet<Sha256Hash> traversedConfirms, ReferenceVerdicts.Result verdict)
			throws BlockStoreException {
		if (usesLegacyConfirmChecksumHook()) {
			// Preserve the overridable 5-arg hook for test/extension subclasses.
			confirmBlocksSorted(store, chainlength, false, blocks, traversedConfirms);
			return;
		}
		confirmBlocksSorted(store, chainlength, false, confirmingBeacon, blocks, traversedConfirms, verdict);
	}

	private boolean usesLegacyConfirmChecksumHook() {
		try {
			java.lang.reflect.Method m = getClass().getMethod("confirmBlocksSorted",
					BlockStoreInterface.class, long.class, boolean.class, Collection.class, HashSet.class);
			return m.getDeclaringClass() != ServiceBaseConfirmation.class;
		} catch (NoSuchMethodException e) {
			return false;
		}
	}

	public void confirmBlocksSorted(BlockStoreInterface store, long chainlength, Sha256Hash confirmingBeacon,
			Collection<BlockWrap> blocks, HashSet<Sha256Hash> traversedConfirms,
			ReferenceVerdicts.Result verdict) throws BlockStoreException {
		confirmBlocksSortedWithContext(store, chainlength, confirmingBeacon, blocks, traversedConfirms, verdict);
	}

	public void confirmBlocksSorted(BlockStoreInterface store, long chainlength, Sha256Hash confirmingBeacon,
			Collection<BlockWrap> blocks, HashSet<Sha256Hash> traversedConfirms) throws BlockStoreException {
		confirmBlocksSortedWithContext(store, chainlength, confirmingBeacon, blocks, traversedConfirms, null);
	}

	public void confirmBlocksSorted(BlockStoreInterface store, long chainlength, boolean checksum,
			Collection<BlockWrap> blocks, HashSet<Sha256Hash> traversedConfirms) throws BlockStoreException {
		confirmBlocksSorted(store, chainlength, checksum, null, blocks, traversedConfirms, null);
	}

	public void confirmBlocksSorted(BlockStoreInterface store, long chainlength, boolean checksum,
			Sha256Hash confirmingBeacon, Collection<BlockWrap> blocks, HashSet<Sha256Hash> traversedConfirms)
			throws BlockStoreException {
		confirmBlocksSorted(store, chainlength, checksum, confirmingBeacon, blocks, traversedConfirms, null);
	}

	public void confirmBlocksSorted(BlockStoreInterface store, long chainlength, boolean checksum,
			Sha256Hash confirmingBeacon, Collection<BlockWrap> blocks, HashSet<Sha256Hash> traversedConfirms,
			ReferenceVerdicts.Result activeVerdict) throws BlockStoreException {
		ArrayList<BlockWrap> arrayList = new ArrayList<>(blocks);
		Map<Sha256Hash, Integer> verdictOrder = new HashMap<>();
		if (activeVerdict != null) {
			for (int i = 0; i < activeVerdict.ordered().size(); i++) {
				verdictOrder.put(activeVerdict.ordered().get(i), i);
			}
		}
		arrayList.sort(Comparator
				.comparingInt((BlockWrap w) -> verdictOrder.getOrDefault(w.getBlockHash(), Integer.MAX_VALUE))
				.thenComparingLong((BlockWrap w) -> w.getBlock().getHeight())
				.thenComparing(w -> w.getBlockHash().toString()));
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
					confirm(approvedBlock, traversedConfirms, chainlength, true, store, activeVerdict,
							confirmingBeacon);

				}
			} finally {
				// Flush the coalesced spent + block-evaluation writes while
				// synchronous_commit is still relaxed, then restore durability.
				// Even on a mid-cycle exception the collected rows are written,
				// so confirmed block state is not left half-applied.
				try {
					flushBlockEvaluationBatch(store, confirmingBeacon);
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
