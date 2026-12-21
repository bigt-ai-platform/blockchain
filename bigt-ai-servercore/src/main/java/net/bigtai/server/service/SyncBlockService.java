/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.server.service;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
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

import net.bigtai.p2p.PeerManager;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.base.Stopwatch;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TXReward;
import net.bigtai.core.Utils;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.NoBlockException;
import net.bigtai.exception.ProtocolException;
import net.bigtai.exception.VerificationException;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.ReqCmd;
import net.bigtai.response.GetBlockListResponse;
import net.bigtai.response.GetTransactionListResponse;
import net.bigtai.response.GetTXRewardListResponse;
import net.bigtai.response.GetTXRewardResponse;
import net.bigtai.server.config.ScheduleConfiguration;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.ChainBlockQueue;
import net.bigtai.server.data.LockObject;
import net.bigtai.server.data.TransactionStatus;
import net.bigtai.server.data.TransactionStatusRecord;
import net.bigtai.server.service.base.ServiceBaseConnect;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreService;
import net.bigtai.utils.Json;
import net.bigtai.utils.OkHttp3Util;

/**
 * <p>
 * Provides services for sync blocks from remote servers via p2p. sync remote
 * chain data from chainlength, if chainlength = null, then sync the chain data
 * from the total rating with chain 100% For the sync from given checkpoint, the
 * server must be restarted.
 * </p>
 */
@Service
public class SyncBlockService {

	@Autowired
	protected NetworkParameters networkParameters;
	@Autowired
	BlockStoreService blockgraph;

	@Autowired
	private BlockService blockService;

	@Autowired
	private net.bigtai.kafka.BlockStreamHandler blockStreamHandler;

	@Autowired
	protected ObjectMapper jsonmapper;

	@Autowired
	protected ServerConfiguration serverConfiguration;
	@Autowired
	protected RequesterSeedDiscovery requesterSeedDiscovery;
	/** Optional: scores requester observations so UDP-peer ranking sees chain quality. */
	@Autowired(required = false)
	protected PeerManager peerManager;
	private static final Logger log = LoggerFactory.getLogger(SyncBlockService.class);
	private static final String LOCKID = "sync";
	/** FC-N17: an absurd advertised chainlength must not drive an unbounded pull. */
	static final long MAX_SYNC_CHAINLENGTH = Long.getLong("sync.maxChainlength", 20_000_000L);
	static final long MAX_SYNC_RANGE = Long.getLong("sync.maxRange", 2_000_000L);

	// Chain-identity probe cache: peer URL -> {lastCheckMillis, sharesOurGenesis 0/1}.
	// A peer on a DIFFERENT chain (own genesis) must never be reward-synced: it
	// cannot be connected (connectRewardBlock refuses foreign history), yet
	// pulling its blocks pollutes the store and the proposal sweep then
	// references them, wedging the node behind blocks that can never solidify
	// (observed: the L1 order chain claiming 589/647 blocks from L0's chain).
	// Only SAME and DIFFERENT are cached; an UNKNOWN (timeout/5xx/garbage) is
	// never recorded as same-chain.
	private final Map<String, long[]> chainIdentityCache = new java.util.concurrent.ConcurrentHashMap<>();
	private static final long CHAIN_IDENTITY_TTL_MS = 60_000L;

	/** Tri-state result of probing a peer's genesis. */
	public enum ChainIdentity {
		/** Peer served and validated OUR genesis block. */
		SAME,
		/** Peer served a different/absent genesis (explicit 404 or another chain). */
		DIFFERENT,
		/** Probe failed or the answer was malformed: no conclusion. */
		UNKNOWN
	}

	/** A peer answer that cannot be the requested block. Never treated as "not found". */
	public static final class BadPeerResponseException extends RuntimeException {
		private static final long serialVersionUID = 1L;

		public BadPeerResponseException(String message) {
			super(message);
		}

		public BadPeerResponseException(String message, Throwable cause) {
			super(message, cause);
		}
	}

	@Autowired
	private ScheduleConfiguration scheduleConfiguration;
	@Autowired
	protected CacheBlockService cacheBlockService;
	@Autowired
	private StoreService storeService;
	@Autowired
	private MempoolService mempoolService;
	// Resolved lazily to avoid store/service cycles involving CasperService.
	@Autowired
	protected org.springframework.beans.factory.ObjectProvider<net.bigtai.server.service.CasperService> casperServiceProvider;
	// Resolved lazily to avoid store/service cycles involving GhostService.
	@Autowired
	protected org.springframework.beans.factory.ObjectProvider<net.bigtai.server.service.GhostService> ghostServiceProvider;
	 

	// default start sync of chain and non chain data
	public void startSingleProcess() throws BlockStoreException {
		TXReward my = null;
		BlockStoreInterface store = storeService.getStore();
		try {
			my = cacheBlockService.getMaxConfirmedReward(store);
		} finally {
			store.close();
		}
		if (my != null) {
			startSingleProcess(my.getChainLength() - 100, true);
		}
	}

	/**
	 * Persistent sync worker: a sync cycle that overruns its schedule is
	 * allowed to FINISH. Cancelling/interrupting it mid-flight (the previous
	 * submit+get(timeout)+cancel(true)+shutdownNow pattern) killed the in-
	 * progress block fetch exactly when it reached the slow WAN peer — the
	 * only peer holding the missing blocks — so a lagging node could never
	 * download from it and fell permanently behind (observed as
	 * InterruptedIOException "interrupted" on every getBlockByHash to the far
	 * node). Overlap is prevented by the flag instead of interruption.
	 */
	private final java.util.concurrent.atomic.AtomicBoolean syncRunning = new java.util.concurrent.atomic.AtomicBoolean(
			false);
	/**
	 * Stall watchdog. {@code syncRunning} is cleared in the worker's finally,
	 * but a cycle that hangs on a peer fetch / DB wait never reaches it — the
	 * flag then pins the sync worker for the life of the JVM and the node
	 * silently stops catching up (observed: a node frozen 1400 blocks back for
	 * 8 h, fixed only by a restart). A cycle must therefore keep touching the
	 * heartbeat; one that leaves it untouched for {@code sync.stallMs} is
	 * abandoned so the next tick starts a fresh cycle.
	 */
	private static final long SYNC_STALL_MS = Long.getLong("sync.stallMs", 600_000L);
	private final java.util.concurrent.atomic.AtomicLong syncStartedAt = new java.util.concurrent.atomic.AtomicLong(0);
	private final java.util.concurrent.atomic.AtomicLong syncProgressAt = new java.util.concurrent.atomic.AtomicLong(0);
	private final java.util.concurrent.atomic.AtomicLong syncStalls = new java.util.concurrent.atomic.AtomicLong(0);

	/** Heartbeat for the current sync cycle: it is demonstrably doing work. */
	public void touchSyncProgress() {
		syncProgressAt.set(System.currentTimeMillis());
	}

	/** True when a started cycle has not reported progress for {@code stallMs}. */
	static boolean isStalled(long now, long startedAt, long lastProgressAt, long stallMs) {
		return startedAt > 0 && lastProgressAt > 0 && now - lastProgressAt > stallMs;
	}

	/** Cycles abandoned by the watchdog since start (exposed for status/logs). */
	public long getSyncStalls() {
		return syncStalls.get();
	}
	private final ExecutorService syncExecutor = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "sync-worker");
		t.setDaemon(true);
		return t;
	});

	/**
	 * R4: repeated bad/empty pages quarantine their requester for a cycle, so a
	 * lying peer is skipped instead of being retried forever ahead of an honest
	 * one. Failure counts are bounded and expire.
	 */
	private final SyncPeerFailureTracker syncPeerFailures = new SyncPeerFailureTracker(
			Integer.getInteger("sync.peerFailureThreshold", 3),
			Long.getLong("sync.peerQuarantineMs", 60_000L));

	/**
	 * R4: generation token for the in-flight worker. A stalled cycle is
	 * cancelled and replaced; its late finally must not clear the replacement's
	 * running state, or the watchdog would re-open the overlap it just closed.
	 */
	private final java.util.concurrent.atomic.AtomicLong syncGeneration = new java.util.concurrent.atomic.AtomicLong(0);
	private volatile Future<?> syncTask;

	/** True when a worker started for {@code generation} still owns the cycle. */
	static boolean isCurrentCycle(long generation, long currentGeneration) {
		return generation == currentGeneration;
	}

	public void startSingleProcess(Long chainlength, boolean nonchain) throws BlockStoreException {
		if (syncRunning.get() && isStalled(System.currentTimeMillis(), syncStartedAt.get(),
				syncProgressAt.get(), SYNC_STALL_MS)) {
			// The previous cycle is wedged on a call that never returns; let a
			// fresh cycle take over (its DB lock has gone stale by now). The old
			// thread may still finish later — harmless, the DB lock serialises
			// the actual work.
			syncStalls.incrementAndGet();
			log.warn("sync worker made no progress for {}s (cycle {}s) — cancelling it, starting a new cycle",
					(System.currentTimeMillis() - syncProgressAt.get()) / 1000,
					(System.currentTimeMillis() - syncStartedAt.get()) / 1000);
			// Invalidate the old worker before cancelling: its finally runs after
			// the interrupt and must not clear the state of the replacement.
			syncGeneration.incrementAndGet();
			Future<?> stalled = syncTask;
			if (stalled != null) {
				stalled.cancel(true);
			}
			syncRunning.set(false);
		}
		if (!syncRunning.compareAndSet(false, true)) {
			log.debug(" sync already running, skipping tick ");
			return;
		}
		syncStartedAt.set(System.currentTimeMillis());
		syncProgressAt.set(System.currentTimeMillis());
		final long generation = syncGeneration.incrementAndGet();
		syncTask = syncExecutor.submit(() -> {
			try {
				startSingleProcessDo(chainlength, nonchain);
			} catch (Exception e) {
				log.debug(" sync error ", e);
			} finally {
				if (isCurrentCycle(generation, syncGeneration.get())) {
					syncStartedAt.set(0);
					syncRunning.set(false);
				}
			}
		});
	}

	public void startSingleProcessDo(Long chainlength, boolean nonchain) throws BlockStoreException {

		BlockStoreInterface store = storeService.getStore();
		try {
			LockObject lock = store.selectLockobject(LOCKID);
			boolean canrun = false;
			if (lock == null) {
				store.insertLockobject(new LockObject(LOCKID, System.currentTimeMillis()));
				canrun = true;
			} else if (lock.getLocktime() < System.currentTimeMillis() - scheduleConfiguration.getSyncrate() * 100) {
				log.info("sync   out date delete and insert: " + Utils.dateTimeFormat(lock.getLocktime()));
				store.deleteLockobject(LOCKID);
				store.insertLockobject(new LockObject(LOCKID, System.currentTimeMillis()));
				canrun = true;
			} else {
				log.info("sync running  at start = " + Utils.dateTimeFormat(lock.getLocktime()));
			}
			if (canrun) {
				Stopwatch watch = Stopwatch.createStarted();
				// Bulk repair FIRST: pull every non-chain block above our tip
				// in pages before the expensive reactive walks. When far
				// behind, the reactive per-reference fetches could never
				// converge (each 500+ beacon × N refs round-trip took minutes
				// while the mesh kept producing), and this bulk pass ran last
				// — effectively never. With transfers present locally, the
				// passes below connect queued beacons immediately.
				syncNonChained(store);
				touchSyncProgress();
				connectingOrphans(store);
				touchSyncProgress();
				syncChain(-1L, false, store);
				touchSyncProgress();
				requestMissingReferenced(store);
				touchSyncProgress();
				// CONNECT WHILE NOT READY. The pos-chain driver is gated by
				// checkService() (serviceReady), and syncChain(initsync=false)
				// only QUEUES beacons via addFromSync. startInit() (initsync=true)
				// connects per page, but once it returns, a cold node that still
				// has queued-but-unconnected blocks has no connect pass at all:
				// the readiness loop keeps downloading the same page and the
				// confirmed tip stays pinned (2026-11-16 L0 cold start froze at
				// cl=108591 with 804 queued rows and never reached the finalized
				// checkpoint). Run the same connect pass startInit uses until the
				// node is ready; in steady state the driver owns it.
				if (!Boolean.TRUE.equals(serverConfiguration.checkService())) {
					try {
						// K3: connecting blocks mutates the confirmed reward chain,
						// so it must hold the SAME persisted chain lock the chain
						// driver uses. Without it a sync connect and the update
						// loop could both confirm a sibling beacon at one
						// chainlength, breaking the single-path assumption in
						// descendsFrom.
						BlockStoreService.runWithChainLock(store, BlockStoreService.CHAIN_LOCK_ID,
								BlockStoreService.CHAIN_LOCK_LEASE_MS,
								BlockStoreService.chainLockHeartbeat(storeService),
								() -> blockgraph.processChainConnected(store, true, false));
					} catch (Exception e) {
						log.debug("init-sync connect pass failed: {}", e.getMessage());
					}
					touchSyncProgress();
				}
				syncMempool(store);
				touchSyncProgress();
				store.deleteLockobject(LOCKID);
				// if (watch.elapsed(TimeUnit.MILLISECONDS) > 1000)
				log.info("sync time {} ms.", watch.elapsed(TimeUnit.MILLISECONDS));
				watch.stop();
			}
		} catch (Exception e) {
			log.error("sync ", e);
			if (!e.getLocalizedMessage().contains("java.sql.SQLIntegrityConstraintViolationException")) {
				store.deleteLockobject(LOCKID);
			}
		} finally {
			store.close();
		}

	}

	public void startInit() throws Exception {

		BlockStoreInterface store = storeService.getStore();
		try {
			// H-2: initial sync takes the SAME persisted chain lock the chain
			// driver uses, instead of deleting every lock row. The old
			// `deleteAllLockobject` could steal the `chain` row from a live
			// driver (two connect passes racing a reconcile) and left the
			// history pull unprotected. The lock covers the per-page connects
			// too; the nested updateChain() below is reentrant.
			BlockStoreService.runWithChainLock(store, BlockStoreService.CHAIN_LOCK_ID,
					BlockStoreService.CHAIN_LOCK_LEASE_MS,
					BlockStoreService.chainLockHeartbeat(storeService), () -> {
				log.debug(" Start SyncBlockService startInit: ");
				cleanupChainBlockQueue(store);
				// BULK NON-CHAIN REPAIR FIRST (same ordering as
				// startSingleProcessDo). blocksFromChainLength only serves blocks the
				// remote has already height-assigned; the beacon-referenced transfer
				// blocks are routinely absent after a chain pull, so pulling the chain
				// first makes every beacon defer ("awaiting referenced blocks") and the
				// per-page connect work pathologically slow — the non-chain bulk pass
				// that supplies those references then only runs AFTER the whole chain
				// download (hours on a cold node, serviceReady stuck false). Fetching
				// the non-chain bulk first means the chain pull connects immediately;
				// the per-hash walk below only handles the leftovers.
				connectingOrphans(store);
				syncNonChained(store);
				syncChain(-1l, true, store);
				connectingOrphans(store);
				requestMissingReferenced(store);
				blockgraph.updateChain();
				log.debug(" end startInit: ");
			});
		} finally {
			store.close();
		}

	}

	/**
	 * True when {@code h} is on the LOCAL CONFIRMED reward chain — i.e. it has a
	 * {@code txreward} row. This is an INDEXED {@code txreward(blockhash)}
	 * lookup, deliberately NOT the tip&rarr;genesis walk it replaces: that walk
	 * read a full block blob ({@code store.get}) per confirmed block on every
	 * pass with a queued beacon (~89k detoasted reads on a ~89k-block chain; one
	 * observed sync cycle took 75 s) and dominated the node's DB load. A block
	 * that merely EXISTS in the store but has no {@code txreward} row (present
	 * but unconnected) is still not a valid anchor.
	 */
	private boolean confirmedReward(BlockStoreInterface store, Sha256Hash h) throws BlockStoreException {
		return h != null && store.getRewardChainLength(h) >= 0;
	}

	public void requestPrev(Block block, BlockStoreInterface store) {
		try {
			if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
				return;
			}

			Block storedBlock0 = null;

			storedBlock0 = blockService.getBlock(block.getPrevBlockHash(), store);

			if (storedBlock0 == null) {
				byte[] re = requestBlock(block.getPrevBlockHash(), store);
				if (re != null) {
					Block req = (Block) networkParameters.getDefaultSerializer().makeBlock(re);
					blockgraph.addBlock(req, true, store);
				}
			}
			Block storedBlock1 = null;

			storedBlock1 = blockService.getBlock(block.getPrevBranchBlockHash(), store);

			if (storedBlock1 == null) {
				byte[] re = requestBlock(block.getPrevBranchBlockHash(), store);
				if (re != null) {
					Block req = networkParameters.getDefaultSerializer().makeBlock(re);
					blockgraph.addBlock(req, true, store);
				}
			}
		} catch (Exception e) {
			log.debug("", e);
		}
	}

	public long getTimeSeconds(int days) throws Exception {
		return System.currentTimeMillis() / 1000 - days * 60 * 24 * 60L;
	}

	/**
	 * Parse one peer-supplied block and admit it ONLY when it is one of the
	 * requested blocks AND its header verifies. Shared by the direct hash fetch,
	 * the batch fetch and the legacy per-hash fallback so all three paths enforce
	 * the same identity/header gate before anything reaches the store.
	 */
	Block validateFetchedBlock(byte[] data, Set<Sha256Hash> requested, String peer) {
		if (data == null || data.length == 0) {
			throw new BadPeerResponseException("empty block response from " + peer);
		}
		Block block;
		try {
			block = networkParameters.getDefaultSerializer().makeBlock(data);
		} catch (Exception e) {
			throw new BadPeerResponseException("unparseable block response from " + peer, e);
		}
		if (block == null) {
			throw new BadPeerResponseException("unparseable block response from " + peer);
		}
		// Identity first: a valid block for another hash is a bad response, never
		// a substitute for the block we asked for.
		if (!wasRequested(requested, block)) {
			throw new BadPeerResponseException("bad peer response from " + peer + ": block "
					+ block.getHashAsString() + " was not requested");
		}
		try {
			block.verifyHeader();
		} catch (Exception e) {
			throw new BadPeerResponseException("invalid block header from " + peer + " for "
					+ block.getHashAsString() + ": " + e.getMessage(), e);
		}
		return block;
	}

	public byte[] requestBlock(Sha256Hash hash, BlockStoreInterface store) {
		// block from network peers
		// log.debug("requestBlock" + hash.toString());
		// Never HTTP-ask ourselves: the caller already checked the local
		// store, and a self-request queues behind this node's busy Tomcat
		// workers (~1 s under repair load) for a block we just said we do
		// not have. Compare the FULL URL when the node has a configured
		// serverurl. Do NOT use the port as identity: every node in the prod
		// mesh listens on :8082, so a port-only check skipped every peer and
		// a forked/lagging node could never fetch a missing beacon by hash.
		if (hash == null) {
			return null;
		}
		List<String> re = requesterSeedDiscovery.getRequesters();
		List<String> badserver = new ArrayList<>();
		BadPeerResponseException lastBadResponse = null;
		Set<Sha256Hash> requested = Set.of(hash);
		for (String s : re) {
			s = s == null ? null : s.trim();
			if (s == null || s.isEmpty() || isSelfRequester(s) || badserver(badserver, s)) {
				continue;
			}
			HashMap<String, String> requestParam = new HashMap<String, String>();
			requestParam.put("hashHex", Utils.HEX.encode(hash.getBytes()));
			byte[] data;
			try {
				data = OkHttp3Util.postAndGetBlock(s + "/" + ReqCmd.getBlockByHash,
						Json.jsonmapper().writeValueAsString(requestParam));
			} catch (Exception e) {
				badserver.add(s);
				if (isExplicitNotFound(e)) {
					log.debug("peer {} does not hold block {}: {}", s, hash, e.getMessage());
					continue;
				}
				log.warn("bad peer response from {} fetching {}: {}", s, hash, e.getMessage());
				lastBadResponse = new BadPeerResponseException(
						"bad peer response from " + s + " fetching " + hash + ": " + e.getMessage(), e);
				continue;
			}
			if (data == null || data.length == 0) {
				// A successful transport response with no block bytes is a
				// malformed peer response, never "block not found".
				BadPeerResponseException failure = new BadPeerResponseException(
						"empty block response from " + s + " fetching " + hash);
				log.warn("{}", failure.getMessage());
				badserver.add(s);
				lastBadResponse = failure;
				continue;
			}
			try {
				Block block = validateFetchedBlock(data, requested, s);
				log.info("   requestBlock {} ", block.getHashAsString());
				blockgraph.addFromSync(block, true, store);
				return data;
			} catch (BadPeerResponseException e) {
				log.warn("{}", e.getMessage());
				badserver.add(s);
				lastBadResponse = e;
			} catch (Exception e) {
				badserver.add(s);
				log.warn("peer {} returned block {} that failed admission: {}",
						s, hash, e.getMessage());
				lastBadResponse = new BadPeerResponseException(
						"peer " + s + " returned block " + hash + " that failed admission: "
								+ e.getMessage(), e);
			}
		}
		if (lastBadResponse != null) {
			throw lastBadResponse;
		}
		return null;
	}

	/** Explicit "this peer does not have that block", never a transport/proxy failure. */
	private static boolean isExplicitNotFound(Throwable error) {
		for (Throwable c = error; c != null; c = c.getCause()) {
			if (c instanceof NoBlockException) {
				return true;
			}
			if (c instanceof net.bigtai.exception.ServerErrorException serverError
					&& serverError.getCode() == 404) {
				return true;
			}
			if (c.getCause() == c) {
				break;
			}
		}
		return false;
	}

	/**
	 * True only when the requester URL is this node's own configured serverurl.
	 * Port alone is not identity: the prod mesh runs every L0 node on :8082.
	 */
	private boolean isSelfRequester(String url) {
		return isSelfRequester(url, serverConfiguration == null ? null : serverConfiguration.getServerurl());
	}

	static boolean isSelfRequester(String url, String own) {
		if (url == null || url.trim().isEmpty()) {
			return false;
		}
		if (own == null || own.trim().isEmpty()) {
			// Requester discovery is peers-only when no self URL is configured.
			return false;
		}
		String a = url.trim();
		String b = own.trim();
		while (a.endsWith("/")) {
			a = a.substring(0, a.length() - 1);
		}
		while (b.endsWith("/")) {
			b = b.substring(0, b.length() - 1);
		}
		return a.equalsIgnoreCase(b);
	}

	public boolean anyMatchConfirmedReward(Block block, List<TXReward> remotes) {
		if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
			return remotes.stream().anyMatch(s -> s.getBlockHash().equals(block.getHash()));
		} else {
			return true;
		}

	}

	public void requestBlocks(long chainlengthstart, long chainlengthend, String s, BlockStoreInterface store)
			throws IOException, ProtocolException, BlockStoreException, NoBlockException {
		List<Block> sortedBlocks = fetchChainRange(chainlengthstart, chainlengthend, s);
		prewarmRange(sortedBlocks);
		addRangeFromSync(sortedBlocks, s, store);
	}

	/**
	 * R7 (2026-12-04 review): only a hash this fetch actually asked for may be
	 * ingested. A peer is free to return extra blocks; storing them lets one
	 * remote inject bytes the node never requested.
	 */
	public static boolean wasRequested(java.util.Set<Sha256Hash> requested, Block block) {
		return block != null && requested != null && requested.contains(block.getHash());
	}

	List<Block> fetchChainRange(long chainlengthstart, long chainlengthend, String s)
			throws IOException, ProtocolException {

		HashMap<String, String> requestParam = new HashMap<String, String>();
		requestParam.put("start", chainlengthstart + "");
		requestParam.put("end", chainlengthend + "");

		byte[] response = OkHttp3Util.postString(s.trim() + "/" + ReqCmd.blocksFromChainLength,
				Json.jsonmapper().writeValueAsString(requestParam));
		GetBlockListResponse blockbytelist = Json.jsonmapper().readValue(response, GetBlockListResponse.class);
		log.debug("block size: " + blockbytelist.getBlockbytelist().size() + " remote chain start: " + chainlengthstart
				+ " end: " + chainlengthend + " at server: " + s);
		List<Block> sortedBlocks = new ArrayList<Block>();
		for (byte[] data : blockbytelist.getBlockbytelist()) {
			sortedBlocks.add(networkParameters.getDefaultSerializer().makeBlock(data));

		}
		Collections.sort(sortedBlocks, new SortbyBlock());
		return sortedBlocks;
	}

	/** Item 17: one cursor page; {@code afterHeight < 0} starts at the beginning. */
	List<Block> fetchChainRangePage(long start, long end, String peer, long afterHeight, String afterHash,
			int limit) throws IOException, ProtocolException {
		HashMap<String, String> requestParam = new HashMap<>();
		requestParam.put("start", Long.toString(start));
		requestParam.put("end", Long.toString(end));
		requestParam.put("afterHeight", Long.toString(afterHeight));
		if (afterHash != null) {
			requestParam.put("afterHash", afterHash);
		}
		requestParam.put("limit", Integer.toString(limit));
		byte[] response = OkHttp3Util.postString(peer.trim() + "/" + ReqCmd.blocksFromChainLength,
				Json.jsonmapper().writeValueAsString(requestParam));
		GetBlockListResponse blockbytelist = Json.jsonmapper().readValue(response, GetBlockListResponse.class);
		List<Block> sorted = new ArrayList<>();
		for (byte[] data : blockbytelist.getBlockbytelist()) {
			sorted.add(networkParameters.getDefaultSerializer().makeBlock(data));
		}
		Collections.sort(sorted, new SortbyBlock());
		return sorted;
	}

	/**
	 * Item 17: read a chainlength window that is denser than one server page by
	 * paging on the composite {@code (height, hash)} cursor. A height alone is
	 * ambiguous because sibling blocks share it.
	 */
	List<Block> fetchChainRangePaged(long start, long end, String peer)
			throws IOException, ProtocolException {
		return fetchChainRangePaged(start, end, peer, null);
	}

	List<Block> fetchChainRangePaged(long start, long end, String peer, BlockStoreInterface store)
			throws IOException, ProtocolException {
		return fetchChainRangePaged(start, end, peer, store, null);
	}

	List<Block> fetchChainRangePaged(long start, long end, String peer, BlockStoreInterface store,
			java.util.Map<Long, java.util.Set<Sha256Hash>> seedKnownBeacons)
			throws IOException, ProtocolException {
		return fetchChainRangePagedValidated(start, end, peer, store, seedKnownBeacons).blocks;
	}

	private ValidatedPage fetchChainRangePagedValidated(long start, long end, String peer,
			BlockStoreInterface store,
			java.util.Map<Long, java.util.Set<Sha256Hash>> seedKnownBeacons)
			throws IOException, ProtocolException {
		List<Block> all = new ArrayList<>();
		List<PageLink> coveringRun = new ArrayList<>();
		long afterHeight = -1L;
		String afterHash = null;
		java.util.Set<String> seen = new java.util.HashSet<>();
		java.util.Map<Long, java.util.Set<Sha256Hash>> knownBeacons = new java.util.HashMap<>();
		if (seedKnownBeacons != null) {
			for (java.util.Map.Entry<Long, java.util.Set<Sha256Hash>> e : seedKnownBeacons.entrySet()) {
				if (e.getKey() != null && e.getValue() != null) {
					knownBeacons.put(e.getKey(), new java.util.HashSet<>(e.getValue()));
				}
			}
		}
		int pages = 0;
		int pageLimit = syncPageLimit();
		long totalBytes = 0L;
		java.util.Set<String> excludedPeers = new java.util.HashSet<>();
		IOException overBudgetFailure = null;
		while (true) {
			ValidatedPage chunkPage;
			try {
				chunkPage = fetchChainRangePageWithFallbackValidated(start, end, afterHeight,
						afterHash, pageLimit, peer, store, knownBeacons, excludedPeers);
			} catch (IOException e) {
				if (!isResponseCapFailure(e) || pageLimit <= 1) {
					throw e;
				}
				// 2026-12-22 item 11: the response cap is a "smaller page" signal,
				// not a peer failure. Halve the page and retry the same cursor.
				pageLimit = Math.max(1, pageLimit / 2);
				continue;
			}
			List<Block> chunk = chunkPage.blocks;
			if (chunk.isEmpty()) {
				if (overBudgetFailure != null) {
					// A peer that was excluded for an over-budget page at this
					// cursor cannot turn another peer's empty answer into a
					// silent end-of-range; surface the budget failure instead.
					throw overBudgetFailure;
				}
				break;
			}
			// Validate the page and the cumulative budget BEFORE remembering its
			// covering run or appending any block. An over-budget peer is a peer
			// failure and falls through to the next requester for the SAME cursor.
			java.util.List<Block> newBlocks = new ArrayList<>();
			long newBytes = 0L;
			for (Block block : chunk) {
				if (!seen.contains(block.getHash().toString())) {
					newBlocks.add(block);
					newBytes += block.getMessageSize();
				}
			}
			if (all.size() + newBlocks.size() > maxDenseBlocks()
					|| totalBytes + newBytes > maxDenseBytes()) {
				String badPeer = chunkPage.sourcePeer;
				IOException budgetFailure = new IOException("dense chainlength window "
						+ start + ".." + end + " exceeded the block/byte budget");
				if (badPeer == null || !excludedPeers.add(badPeer)) {
					throw budgetFailure;
				}
				overBudgetFailure = budgetFailure;
				syncPeerFailures.recordFailure(badPeer, System.currentTimeMillis());
				log.warn("sync peer {} returned an over-budget page for range {}..{}; trying next peer",
						badPeer, start, end);
				continue;
			}
			overBudgetFailure = null;
			// C3: a valid page is not a peer success until the caller has
			// accepted it inside the cumulative budget. Recording success here
			// (in the fallback) let an over-budget peer reset its failure score
			// every cycle and avoid quarantine.
			if (chunkPage.sourcePeer != null) {
				syncPeerFailures.recordSuccess(chunkPage.sourcePeer);
			}
			pages++;
			if (pages > maxDensePages()) {
				throw new IOException("dense chainlength window " + start + ".." + end
						+ " exceeded " + maxDensePages() + " pages");
			}
			// The fallback already validated this page and recorded a peer
			// failure before returning. Remember ONLY the specific anchored
			// covering run for the next cursor page's local-link context.
			rememberCoveringRunBeacons(chunkPage.coveringRun, knownBeacons);
			coveringRun.addAll(chunkPage.coveringRun);
			for (Block block : newBlocks) {
				if (seen.add(block.getHash().toString())) {
					all.add(block);
					totalBytes += block.getMessageSize();
				}
			}
			boolean advanced = false;
			Block lastBlock = null;
			for (Block block : chunk) {
				if (lastBlock == null || block.getHeight() > lastBlock.getHeight()
						|| (block.getHeight() == lastBlock.getHeight()
								&& block.getHash().toString().compareTo(lastBlock.getHash().toString()) > 0)) {
					lastBlock = block;
				}
			}
			if (lastBlock != null) {
				advanced = lastBlock.getHeight() > afterHeight
						|| (lastBlock.getHeight() == afterHeight && afterHash != null
								&& lastBlock.getHash().toString().compareTo(afterHash) > 0)
						|| afterHash == null;
				afterHeight = lastBlock.getHeight();
				afterHash = lastBlock.getHash().toString();
			}
			if (!advanced) {
				break;
			}
		}
		Collections.sort(all, new SortbyBlock());
		return new ValidatedPage(all, coveringRun);
	}

	/** One cursor page from the preferred peer, then every other known requester. */
	List<Block> fetchChainRangePageWithFallback(long start, long end, long afterHeight,
			String afterHash, int limit, String preferred) throws IOException, ProtocolException {
		return fetchChainRangePageWithFallback(start, end, afterHeight, afterHash, limit,
				preferred, null);
	}

	/**
	 * One cursor page from the preferred peer, then every other known requester.
	 * A structurally invalid or locally-unlinked page is a peer failure and
	 * falls through to the next requester; success is recorded only for a page
	 * the caller may actually ingest.
	 */
	List<Block> fetchChainRangePageWithFallback(long start, long end, long afterHeight,
			String afterHash, int limit, String preferred, BlockStoreInterface store)
			throws IOException, ProtocolException {
		return fetchChainRangePageWithFallback(start, end, afterHeight, afterHash, limit,
				preferred, store, null);
	}

	List<Block> fetchChainRangePageWithFallback(long start, long end, long afterHeight,
			String afterHash, int limit, String preferred, BlockStoreInterface store,
			java.util.Map<Long, java.util.Set<Sha256Hash>> knownBeacons)
			throws IOException, ProtocolException {
		return fetchChainRangePageWithFallbackValidated(start, end, afterHeight, afterHash,
				limit, preferred, store, knownBeacons).blocks;
	}

	private ValidatedPage fetchChainRangePageWithFallbackValidated(long start, long end,
			long afterHeight, String afterHash, int limit, String preferred,
			BlockStoreInterface store,
			java.util.Map<Long, java.util.Set<Sha256Hash>> knownBeacons)
			throws IOException, ProtocolException {
		return fetchChainRangePageWithFallbackValidated(start, end, afterHeight, afterHash, limit,
				preferred, store, knownBeacons, java.util.Set.of());
	}

	private ValidatedPage fetchChainRangePageWithFallbackValidated(long start, long end,
			long afterHeight, String afterHash, int limit, String preferred,
			BlockStoreInterface store,
			java.util.Map<Long, java.util.Set<Sha256Hash>> knownBeacons,
			java.util.Set<String> excludedPeers)
			throws IOException, ProtocolException {
		List<String> candidates = new ArrayList<>();
		if (preferred != null && !preferred.trim().isEmpty()) {
			candidates.add(preferred);
		}
		try {
			if (requesterSeedDiscovery != null) {
				for (String peer : requesterSeedDiscovery.getRequesters()) {
					if (peer != null && !peer.trim().isEmpty() && !candidates.contains(peer)) {
						candidates.add(peer);
					}
				}
			}
		} catch (Exception e) {
			log.debug("requester list unavailable for paged sync: {}", e.getMessage());
		}
		IOException lastIo = null;
		ProtocolException lastProtocol = null;
		RuntimeException lastRuntime = null;
		RuntimeException lastDense = null;
		List<String> emptyCandidates = new ArrayList<>();
		boolean sawEmpty = false;
		boolean sawInvalidPage = false;
		long now = System.currentTimeMillis();
		for (String candidate : candidates) {
			if (excludedPeers != null && excludedPeers.contains(candidate)) {
				continue;
			}
			if (syncPeerFailures.shouldSkip(candidate, now)) {
				continue;
			}
			try {
				List<Block> page = fetchChainRangePage(start, end, candidate, afterHeight, afterHash, limit);
				if (page == null || page.isEmpty()) {
					// A peer may legitimately report the end of the cursor, but
					// a lying preferred peer must not hide a non-empty page on
					// another requester. Try the rest before accepting empty.
					sawEmpty = true;
					emptyCandidates.add(candidate);
					continue;
				}
				PageValidation validation = validateRangePage(page, start, end, store, knownBeacons);
				if (!validation.valid) {
					log.warn("sync peer {} returned an invalid paged response for range {}..{}; "
							+ "trying next peer", candidate, start, end);
					syncPeerFailures.recordFailure(candidate, now);
					sawInvalidPage = true;
					lastIo = new IOException("invalid paged response from " + candidate);
					continue;
				}
				// C3: per-page byte check before the caller retains this page.
				long pageBytes = 0L;
				for (Block block : page) {
					if (block != null) {
						pageBytes += block.getMessageSize();
					}
				}
				if (pageBytes > maxDenseBytes()) {
					log.warn("sync peer {} returned a page of {} bytes above the byte budget "
							+ "for range {}..{}; trying next peer", candidate, pageBytes, start, end);
					syncPeerFailures.recordFailure(candidate, now);
					lastIo = new IOException("sync peer " + candidate
							+ " returned a page exceeding the byte budget");
					continue;
				}
				// C3: success is recorded by the caller after its cumulative
				// budget check, not here.
				return new ValidatedPage(page, validation.coveringRun, candidate);
			} catch (IOException e) {
				if (isResponseCapFailure(e)) {
					throw e; // a page-size signal for the caller, not a peer fault
				}
				syncPeerFailures.recordFailure(candidate, now);
				lastIo = e;
			} catch (ProtocolException e) {
				syncPeerFailures.recordFailure(candidate, now);
				lastProtocol = e;
			} catch (RuntimeException e) {
				if (e instanceof net.bigtai.server.data.TransientCheckException) {
					throw e;
				}
				if (isResponseCapFailure(e)) {
					throw e; // page-size signal, not a peer fault
				}
				if (isDensePageFailure(e)) {
					// A lying peer can report a dense page; record the failure and
					// try the next requester. The dense error is re-surfaced after
					// every peer fails so the caller can shrink the step/page.
					syncPeerFailures.recordFailure(candidate, now);
					lastDense = e;
					continue;
				}
				syncPeerFailures.recordFailure(candidate, now);
				lastRuntime = e;
			}
		}
		boolean otherFailure = lastIo != null || lastProtocol != null
				|| lastRuntime != null || lastDense != null;
		if (sawEmpty && !otherFailure) {
			// Every attempted requester explicitly reported end-of-cursor.
			return new ValidatedPage(List.of(), List.of(), null);
		}
		if (otherFailure && sawEmpty) {
			// An empty response cannot hide another peer's dense/transport
			// failure at the same cursor: record the empty answer(s) as failed
			// attempts and surface the real failure so the caller shrinks the
			// step or retries instead of treating the range as fully synced.
			for (String emptyPeer : emptyCandidates) {
				syncPeerFailures.recordFailure(emptyPeer, now);
			}
		}
		if (lastDense != null) {
			throw lastDense;
		}
		if (sawInvalidPage) {
			throw new InvalidSyncPageException(
					"no sync peer returned a locally anchored page for range " + start + ".." + end);
		}
		if (lastIo != null) {
			throw lastIo;
		}
		if (lastProtocol != null) {
			throw lastProtocol;
		}
		if (lastRuntime != null) {
			throw lastRuntime;
		}
		throw new IOException("no sync peer served paged range " + start + ".." + end);
	}

	private void prewarmRange(List<Block> sortedBlocks) {

		// PARALLEL CRYPTO PREWARM: the serial addFromSync loop below pays the
		// full proposer/attestation PQ cost per beacon, so a single
		// 30-block range took ~30 s of sync-worker time — stragglers closed a
		// 40-block gap in minutes while kafka had delivered everything up
		// front. Fan the pure-crypto checks out across extra pooled store
		// connections first; addFromSync then hits memoized verdicts.
		try {
			if (!sortedBlocks.isEmpty()) {
				// During init-sync the connect thread mostly waits on this prewarm, so use every core.
				int cpus = Runtime.getRuntime().availableProcessors();
				int workers = Math.max(1,
						Math.min(8, scheduleConfiguration.isInitSyncRunning() ? cpus : cpus - 1));
				java.util.List<BlockStoreInterface> prewarmStores = new ArrayList<BlockStoreInterface>(workers);
				for (int i = 0; i < workers; i++) {
					try {
						prewarmStores.add(storeService.getStore());
					} catch (Exception e2) {
						break;
					}
				}
				try {
					if (!prewarmStores.isEmpty()) {
						new net.bigtai.server.service.base.ServiceBaseCheck(serverConfiguration, networkParameters,
								cacheBlockService, jsonmapper).prewarmBeaconCrypto(sortedBlocks, prewarmStores);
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
			log.debug("range crypto prewarm skipped: {}", e.getMessage());
		}
	}

	private void addRangeFromSync(List<Block> sortedBlocks, String s, BlockStoreInterface store)
			throws BlockStoreException {
		for (Block block : sortedBlocks) {
			// no genesis block and no spend pending set
			if (block.getHeight() > 0) {
				try {
					blockgraph.addFromSync(block, true, store);
				} catch (VerificationException e) {
					// A single malformed/poisoned remote block must not stall
					// the whole cross-chain sync forever: skip it and keep
					// pulling the rest of the chain. The block stays absent
					// locally; if it is ever needed as a dependency the
					// regular missing-predecessor handling reports it.
					log.warn("Skipping unverifiable synced block {} from {}: {}", block.getHash(), s,
							e.getMessage());
				}
			}
		}

	}

	public void requestNonChainBlocks(String s, BlockStoreInterface store)
			throws JsonProcessingException, IOException, ProtocolException, BlockStoreException, NoBlockException {

		TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(store);
		long chainlength = Math.max(0, maxConfirmedReward.getChainLength() - NetworkParameters.CHAINLENGTH_CUTOFF);
		TXReward confirmedAtHeightReward = store.getRewardConfirmedAtHeight(chainlength);
		if (confirmedAtHeightReward == null) {
			// Same diverged-state guard as ServiceBase.getCurrentCutoffHeight:
			// no confirmed reward at the cutoff chainlength (minority-fork
			// restart). Skip the auxiliary non-chain bulk repair this pass
			// instead of NPE-killing the sync worker — the main-chain sync and
			// orphan paths continue. Loud on purpose (see attackvector §26).
			log.warn(
					"SECURITY/STABILITY: no confirmed reward at cutoff chainlength {} (max confirmed {}); "
							+ "skipping non-chain bulk repair this pass",
					chainlength, maxConfirmedReward.getChainLength());
			return;
		}
		long cutoffHeight = store.get(confirmedAtHeightReward.getBlockHash()).getHeight();

		// Paged bulk repair: one response per page. A full catch-up can span
		// hundreds of MB of JSON — a single unbounded response exceeded
		// Jackson's string limits and silently killed the whole non-chain sync,
		// permanently stalling lagging nodes.
		//
		// The remote serves non-chain blocks in ASCENDING height order
		// (SELECT_NONCHAIN_BLOCKS_PAGE_SQL: "... order by height asc limit ?"),
		// so pagination MUST advance the LOWER bound (cutoffHeight) past the
		// highest height seen. The previous code kept cutoffHeight fixed and
		// lowered maxHeight below the LOWEST height of page 1, so every page
		// after the first matched nothing: the bulk repair fetched exactly ONE
		// page (300 blocks) per peer. A cold or lagging node therefore never
		// obtained the referenced transfer blocks its queued beacons depend on —
		// init sync stuck at cl=3 and prod laggards could not rejoin.
		final int PAGE_LIMIT = 300;
		final int MAX_PAGES = 500;
		long minHeight = Math.max(0, cutoffHeight);
		long afterHeight = minHeight == Long.MIN_VALUE ? Long.MIN_VALUE : minHeight - 1L;
		String afterHash = null;
		boolean cursorMode = true;
		long pageFrom = minHeight;
		for (int page = 0; page < MAX_PAGES; page++) {
			HashMap<String, String> requestParam = new HashMap<String, String>();
			requestParam.put("cutoffHeight", (cursorMode ? minHeight : pageFrom) + "");
			requestParam.put("maxHeight", String.valueOf(Long.MAX_VALUE));
			requestParam.put("limit", PAGE_LIMIT + "");
			if (cursorMode) {
				requestParam.put("afterHeight", Long.toString(afterHeight));
				if (afterHash != null) {
					requestParam.put("afterHash", afterHash);
				}
			}
			byte[] response = OkHttp3Util.postString(s.trim() + "/" + ReqCmd.blocksFromNonChainHeight,
					Json.jsonmapper().writeValueAsString(requestParam));
			GetBlockListResponse blockbytelist = Json.jsonmapper().readValue(response, GetBlockListResponse.class);
			List<byte[]> rawPage = blockbytelist.getBlockbytelist();
			log.info("non-chain sync page {} size {} from {}", page + 1,
					rawPage == null ? 0 : rawPage.size(), s);
			if (rawPage == null || rawPage.isEmpty()) {
				break;
			}
			List<Block> sortedBlocks = new ArrayList<Block>();
			for (byte[] data : rawPage) {
				sortedBlocks.add(networkParameters.getDefaultSerializer().makeBlock(data));
			}
			// 2026-12-23 review item 23: the cursor is (height, hash), so a
			// height with more blocks than the page limit is never skipped.
			// If an older peer ignores the cursor and repeats the first page,
			// fall back to the legacy height-only cursor instead of looping.
			Block cursorMax = null;
			boolean cursorViolated = false;
			long maxSeenHeight = Long.MIN_VALUE;
			for (Block block : sortedBlocks) {
				maxSeenHeight = Math.max(maxSeenHeight, block.getHeight());
				String hashHex = block.getHashAsString();
				if (cursorMode) {
					if (block.getHeight() < afterHeight
							|| (block.getHeight() == afterHeight && afterHash != null
									&& hashHex.compareTo(afterHash) <= 0)) {
						cursorViolated = true;
						break;
					}
				}
				if (cursorMax == null || block.getHeight() > cursorMax.getHeight()
						|| (block.getHeight() == cursorMax.getHeight()
								&& hashHex.compareTo(cursorMax.getHashAsString()) > 0)) {
					cursorMax = block;
				}
			}
			if (cursorViolated) {
				// Peer does not understand the cursor: switch to the legacy
				// ascending-height advance and skip this repeated page.
				cursorMode = false;
				if (maxSeenHeight == Long.MAX_VALUE) {
					break;
				}
				pageFrom = maxSeenHeight + 1;
				continue;
			}
			Collections.sort(sortedBlocks, new SortbyBlock());
			for (Block block : sortedBlocks) {
				// A non-minting L1 chain shares no UTXO set with L0, so an L0
				// CROSSTANGLE block (anchor / peg-in / peg-out spending L0 UTXOs)
				// cannot be imported: its input UTXOs are foreign and the L1
				// CROSSTANGLE handler rejects them (see layers.md §5). The L1
				// learns bridge state through its own watchers (PegInWatcherService,
				// AnchorWatcherService) instead of importing L0's blocks.
				if (!networkParameters.genesisMintsBIG()
						&& block.getBlockType() == BlockType.BLOCKTYPE_CROSSTANGLE) {
					continue;
				}
				// no genesis block and no spend pending set
				if (block.getHeight() > 0) {
					blockgraph.addBlock(block, true, store);
				}
			}
			if (cursorMode) {
				if (cursorMax == null) {
					break;
				}
				long nextHeight = cursorMax.getHeight();
				String nextHash = cursorMax.getHashAsString();
				if (nextHeight == afterHeight && nextHash.equals(afterHash)) {
					break;
				}
				afterHeight = nextHeight;
				afterHash = nextHash;
			} else {
				if (maxSeenHeight == Long.MAX_VALUE) {
					break;
				}
				long nextFrom = maxSeenHeight + 1;
				if (nextFrom <= pageFrom) {
					break; // no forward progress possible
				}
				pageFrom = nextFrom;
			}
		}

	}

	/*
	 * The reward chain references its predecessor by prevRewardHash and the
	 * RewardInfo.getBlocks() set. When a beacon is queued but its referenced
	 * blocks are not yet local (a fork, or a node that fell behind), nothing
	 * actively fetched those blocks: processChainConnected only retries the
	 * queue in place and connectingOrphans only covers orphan=true entries.
	 * Walk every queued beacon and fetch each missing referenced block from
	 * the requester mesh, so a lagging node can actually catch up to the
	 * canonical chain instead of retrying forever.
	 *
	 * Fetching is BATCHED: the missing hashes are collected first and pulled
	 * with getBlocksByHashList (chunks per requester). The old one-HTTP-call-
	 * per-hash walk lost the race against chain growth on any mesh where the
	 * nearest requester misses some blocks (two round-trips per ref, single
	 * thread). Ancestors discovered inside fetched blocks are collected and
	 * fetched in the next round; rounds repeat until no progress. If no
	 * requester supports the batch endpoint (rolling upgrade), fall back to
	 * the legacy per-hash walk.
	 */
	public void requestMissingReferenced(BlockStoreInterface store) throws BlockStoreException {
		// Unrewarded rows only: a queued block already in the reward chain has
		// nothing left to fetch, and a window full of such dead rows (the same
		// head-of-line livelock the connect pass hit, observed on 2026-09-26 L0
		// eu2) made this walk prune-free but useless — it never saw the queued
		// beacons whose referenced blocks are actually missing.
		List<ChainBlockQueue> cbs = store.selectChainblockqueueUnrewarded(false,
				serverConfiguration.getSyncblocks());
		if (cbs == null || cbs.isEmpty()) {
			return;
		}
		// Membership in the LOCAL CONFIRMED reward chain is answered by an
		// INDEXED txreward(blockhash) lookup (see confirmedReward), NOT by
		// materialising the whole chain. The previous tip->genesis walk did a
		// full block-blob read (store.get) per confirmed block on EVERY pass
		// with a queued beacon: on a ~89k-block chain that was ~89k detoasted
		// reads for a single pass (observed: one sync cycle taking 75 s), and it
		// dominated the node's DB load. A block that merely EXISTS in the store
		// but has no txreward row (present but unconnected) is still NOT a valid
		// anchor, so the walk below still fetches every missing ancestor down to
		// the confirmed chain (or genesis).

		// ---- Collect every missing hash reachable from the queued beacons --
		// prev-reward chains are walked through LOCAL blocks only; unknown
		// hashes go straight into the missing set (their own ancestors are
		// picked up after they arrive, in a later round).
		Set<Sha256Hash> missing = new LinkedHashSet<>();
		// BFS through the LOCAL DAG: a queued beacon's referenced blocks may be
		// present but unsolid because one of THEIR predecessors is absent.
		// Without expanding requirements recursively, a single deep hole
		// starves every descendant and the whole queue defers forever while
		// the fetch set looks empty.
		java.util.ArrayDeque<Sha256Hash> expand = new java.util.ArrayDeque<>();
		Set<Sha256Hash> visited = new HashSet<>();
		int expansions = 0;
		for (ChainBlockQueue cb : cbs) {
			Block block = networkParameters.getDefaultSerializer().makeBlock(cb.getBlock());
			if (block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
				continue;
			}
			try {
				RewardInfo ri = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
				Sha256Hash prev = ri.getPrevRewardHash();
				int guard = 0;
				while (prev != null && guard++ < 10000) {
					if (confirmedReward(store, prev) || visited.contains(prev)) {
						break;
					}
					Block local = blockService.getBlock(prev, store);
					if (local == null) {
						// Unknown ancestor: fetch it; its own ancestors are
						// picked up after it arrives, in a later round. The
						// local-presence check MUST precede the missing.add:
						// adding first (the previous shape) re-listed blocks
						// that were already stored, so a cold-start replay
						// re-fetched the 578 KB cross-chain genesis every
						// cycle forever (2026-09-28 social resync livelock).
						missing.add(prev);
						break;
					}
					if (visited.add(prev)) {
						expand.push(prev);
					}
					prev = rewardParent(local);
				}
				for (Sha256Hash h : ri.getBlocks()) {
					Block local = blockService.getBlock(h, store);
					if (local == null) {
						missing.add(h);
					} else if (visited.add(h)) {
						expand.push(h);
					}
				}
				// The DAG parents are required by connect (checkChainSolidity
				// reads prevBlockHash/prevBranchBlockHash) but are NOT part of
				// RewardInfo.getBlocks(): a parallel-branch parent that never
				// appeared in the chain-length pages left every dependent
				// beacon deferring with "dependency=absent-local" forever
				// (2026-09-28 social cold-start wedge).
				for (Sha256Hash parent : new Sha256Hash[] { block.getPrevBlockHash(),
						block.getPrevBranchBlockHash() }) {
					if (parent == null || Sha256Hash.ZERO_HASH.equals(parent)) {
						continue;
					}
					Block local = blockService.getBlock(parent, store);
					if (local == null) {
						missing.add(parent);
					} else if (visited.add(parent)) {
						expand.push(parent);
					}
				}
			} catch (Exception e) {
				log.debug("requestMissingReferenced {} : {}", block.getHash(), e.getMessage());
			}
		}
		ServiceBaseCheck serviceBase = new ServiceBaseCheck(serverConfiguration, networkParameters, cacheBlockService,
				jsonmapper);
		while (!expand.isEmpty() && expansions++ < 50000) {
			Sha256Hash h = expand.pop();
			try {
				Block local = blockService.getBlock(h, store);
				if (local == null || local.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
					continue;
				}
				for (Sha256Hash req : requiredAndParents(serviceBase, local)) {
					if (confirmedReward(store, req) || visited.contains(req)) {
						continue;
					}
					Block reqLocal = blockService.getBlock(req, store);
					if (reqLocal == null) {
						// Do NOT treat a ChainBlockQueue row as locally
						// present: its bytes may be queued while its own
						// predecessor is absent, so the BFS cannot expand
						// through it and the real ancestor is never fetched.
						// Fetch the queued hash from a peer; after it arrives
						// the next pass walks its requirements.
						missing.add(req);
					} else if (visited.add(req)) {
						expand.push(req);
					}
				}
			} catch (Exception e) {
				log.debug("requestMissingReferenced expand {}: {}", h, e.getMessage());
			}
		}
		if (missing.isEmpty()) {
			return;
		}
		log.info("requestMissingReferenced: fetching {} missing block(s) in batches, sample: {}", missing.size(),
				missing.stream().limit(3).map(Sha256Hash::toString).reduce((a, b) -> a + "," + b).orElse(""));

		// ---- Batched rounds until no progress ------------------------------
		int rounds = 0;
		while (!missing.isEmpty() && rounds++ < 100) {
			Map<Sha256Hash, Block> fetched = requestBlocksByHashes(missing, store);
			if (fetched.isEmpty()) {
				break;
			}
			missing.removeAll(fetched.keySet());
			// Requirements of newly arrived blocks may themselves be missing:
			// push them through the same recursive expansion.
			for (Sha256Hash h : fetched.keySet()) {
				if (visited.add(h)) {
					expand.push(h);
				}
			}
			while (!expand.isEmpty() && expansions++ < 50000) {
				Sha256Hash h = expand.pop();
				try {
					// A just-fetched block lives ONLY in the pending-connect
					// queue (its blocks row appears when it connects), so the
					// store lookup alone returns null and its ancestors would
					// never be expanded: the backward walk then advanced one
					// ancestor per sync TICK instead of per round.
					Block local = fetched.get(h);
					if (local == null) {
						local = blockService.getBlock(h, store);
					}
					if (local == null || local.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
						continue;
					}
					for (Sha256Hash req : requiredAndParents(serviceBase, local)) {
						if (confirmedReward(store, req) || visited.contains(req)) {
							continue;
						}
						Block reqLocal = blockService.getBlock(req, store);
						if (reqLocal == null) {
							// Same rule as the pre-fetch walk: only a block in
							// the STORE counts as present. A ChainBlockQueue
							// row whose bytes are not stored cannot be expanded
							// and must be fetched from a peer, or its missing
							// ancestor is never discovered.
							missing.add(req);
						} else if (visited.add(req)) {
							expand.push(req);
						}
					}
				} catch (Exception e) {
					log.debug("requestMissingReferenced expand {}: {}", h, e.getMessage());
				}
			}
		}
		if (!missing.isEmpty()) {
			// Last resort before giving up, in two tiers:
			// (1) this node's OWN pending-connect queue holds the bytes;
			// (2) the kafka consumer's retry buffer holds raw bytes whose
			//     ingest kept failing — retry them once here.
			// Either way the block becomes locally stored and servable.
			int recovered = 0;
			try {
				for (net.bigtai.server.data.ChainBlockQueue cb : store.selectChainblockqueue(false, 10_000)) {
					if (missing.remove(Sha256Hash.wrap(cb.getHash()))) {
						blockService.addConnectedFromKafka(cb.getHash(), cb.getBlock());
						recovered++;
					}
				}
			} catch (Exception e) {
				log.debug("local queue recovery failed: {}", e.getMessage());
			}
			try {
				java.util.Map<String, byte[]> buffered = blockStreamHandler.retryBytesFor(missing);
				for (java.util.Map.Entry<String, byte[]> en : buffered.entrySet()) {
					blockService.addConnectedFromKafka(en.getKey().getBytes(), en.getValue());
					missing.remove(Sha256Hash.wrap(Utils.HEX.decode(en.getKey())));
					recovered++;
				}
			} catch (Exception e) {
				log.debug("retry-buffer recovery failed: {}", e.getMessage());
			}
			if (recovered > 0) {
				log.info("requestMissingReferenced: recovered {} block(s) from local pending queue/retry buffer",
						recovered);
			}
		}
		if (!missing.isEmpty()) {
			log.info("requestMissingReferenced: {} block(s) not served by any requester, sample: {}", missing.size(),
					missing.stream().limit(5).map(Sha256Hash::toString)
							.reduce((a, b) -> a + "," + b).orElse(""));
		}
	}

	/** Batch size for getBlocksByHashList chunks (bytes-safe small blocks). */
	private static final int HASHLIST_CHUNK = 200;

	/** Local confirmed tip's reward-chain length (the readiness position). */
	public long getLocalConfirmedChainLength(BlockStoreInterface store) throws BlockStoreException {
		return cacheBlockService.getMaxConfirmedReward(store).getChainLength();
	}

	/** Fresh store handle for callers coordinating sync/readiness waits. */
	public BlockStoreInterface getStore() throws BlockStoreException {
		return storeService.getStore();
	}

	/**
	 * Highest FINALIZED reward-chain length advertised by any requester, or -1
	 * when no requester reports one (old peer, or no finality yet). This is the
	 * readiness target for a joining node: executing through the peers'
	 * finalized checkpoint guarantees an identical UTXO state as of that point,
	 * whereas chasing the moving head may never terminate.
	 */
	public long getMaxPeerFinalizedChainLength() {
		long max = -1;
		for (String s : syncRequesters()) {
			s = s == null ? null : s.trim();
			if (s == null || s.isEmpty()) {
				continue;
			}
			try {
				GetTXRewardResponse r = getMaxConfirmedRewardResponse(s);
				if (r != null && r.getFinalizedChainLength() != null
						&& r.getFinalizedChainLength() > max) {
					max = r.getFinalizedChainLength();
				}
			} catch (Exception e) {
				log.debug("peer finalized length {}: {}", s, e.getMessage());
			}
		}
		// Cache for the election-bootstrap guard (ServiceBaseCheck): a node whose
		// confirmed tip is below this has not converged with the mesh's finality
		// and must not enforce finalized-seeded proposer election.
		serverConfiguration.setPeerFinalizedChainLength(max);
		return max;
	}

	/**
	 * Highest CONFIRMED chainlength advertised by any requester, or -1. Used as a
	 * readiness fallback when no peer reports a finalized checkpoint yet (e.g. a
	 * freshly started mesh or a restarted observer): without it
	 * {@code AbstractScheduleInitService} skips its sync/retry loop entirely
	 * (target &lt;= 0) and a one-shot init sync that cannot finish leaves the node
	 * wedged.
	 */
	public long getMaxPeerChainLength() {
		long max = -1;
		for (String s : syncRequesters()) {
			s = s == null ? null : s.trim();
			if (s == null || s.isEmpty()) {
				continue;
			}
			try {
				GetTXRewardResponse r = getMaxConfirmedRewardResponse(s);
				if (r != null && r.getTxReward() != null && r.getTxReward().getChainLength() > max) {
					max = r.getTxReward().getChainLength();
				}
			} catch (Exception e) {
				log.debug("peer chain length {}: {}", s, e.getMessage());
			}
		}
		return max;
	}

	/**
	 * Requester endpoints to sync from: the live discovery registry, falling back
	 * to the operator-configured {@code server.requester} list when discovery has
	 * not populated yet (its refresh thread runs independently of the init
	 * service, so at startup {@link RequesterSeedDiscovery#getRequesters()} can
	 * still be empty and every peer probe — including the readiness gate — would
	 * silently see no peers).
	 */
	private List<String> syncRequesters() {
		List<String> live = requesterSeedDiscovery.getRequesters();
		if (live != null && !live.isEmpty()) {
			return live;
		}
		List<String> fallback = new ArrayList<>();
		String cfg = serverConfiguration.getRequester();
		if (cfg != null) {
			for (String s : cfg.split(",")) {
				if (s != null && !s.isBlank()) {
					fallback.add(s.trim());
				}
			}
		}
		return fallback;
	}

	/**
	 * The highest finalized checkpoint advertised by any requester, for the
	 * cold-start Casper bootstrap. Same peer set and trust model as block
	 * sync ({@code server.requester} / {@link RequesterSeedDiscovery}); the
	 * returned hash is still verified against the node's own chain-derived
	 * epoch boundary before adoption ({@code CasperService
	 * .adoptFinalizedAnchor}). Null when no requester reports finality.
	 */
	/**
	 * One peer's advertised finalized checkpoint (C4 evidence source).
	 * {@code peer} is its identity for de-duplication; anonymous votes (tests)
	 * count individually.
	 */
	public record AnchorVote(String peer, long epoch, Sha256Hash hash) {
		public AnchorVote(long epoch, Sha256Hash hash) {
			this(null, epoch, hash);
		}
	}

	/**
	 * C4: choose the finalized anchor a QUORUM of peers agrees on.
	 *
	 * <p>One peer's claim was enough before: {@code getBestPeerFinalizedCheckpoint}
	 * returned the highest claim from any requester, which lets a single peer
	 * finalize this node onto a minority fork that then refuses the majority chain
	 * forever. A quorum is required instead, and the decision is a pure function of
	 * the collected votes so it can be tested without HTTP.
	 *
	 * @param votes         one entry per responding peer (duplicates allowed)
	 * @param minResponders minimum number of responding peers for ANY adoption
	 * @return the anchor with the highest epoch that at least 2/3 of the responders
	 *         agree on, or null when no such anchor exists
	 */
	static AnchorVote chooseQuorum(java.util.List<AnchorVote> votes, int minResponders) {
		if (votes == null) {
			return null;
		}
		// 2026-12-09 review: count each PEER once. The old arithmetic summed the
		// list, so a peer that appeared under two requester entries (or a
		// duplicated response) voted twice and could manufacture a quorum alone.
		java.util.List<AnchorVote> unique = new java.util.ArrayList<>();
		java.util.Set<String> seenPeers = new java.util.HashSet<>();
		for (AnchorVote v : votes) {
			if (v == null || v.hash() == null) {
				continue;
			}
			if (v.peer() != null && !seenPeers.add(v.peer())) {
				continue;
			}
			unique.add(v);
		}
		if (unique.size() < Math.max(1, minResponders)) {
			return null;
		}
		java.util.Map<String, Integer> counts = new java.util.HashMap<>();
		java.util.Map<String, AnchorVote> byKey = new java.util.HashMap<>();
		for (AnchorVote v : unique) {
			String key = v.epoch() + ":" + v.hash();
			counts.merge(key, 1, Integer::sum);
			byKey.putIfAbsent(key, v);
		}
		int responders = unique.size();
		int needed = (responders * 2 + 2) / 3; // ceil(2/3 * responders)
		AnchorVote best = null;
		for (java.util.Map.Entry<String, Integer> e : counts.entrySet()) {
			if (e.getValue() < needed) {
				continue;
			}
			AnchorVote v = byKey.get(e.getKey());
			if (best == null || v.epoch() > best.epoch()
					|| (v.epoch() == best.epoch()
							&& v.hash().toString().compareTo(best.hash().toString()) < 0)) {
				best = v;
			}
		}
		return best;
	}

	/**
	 * C4: collect each requester's finalized checkpoint and return the quorum
	 * anchor, or null when the peers do not agree. Never trusts one peer.
	 */
	public AnchorVote getFinalizedCheckpointQuorum() {
		java.util.List<AnchorVote> votes = new java.util.ArrayList<>();
		for (String s : requesterSeedDiscovery.getRequesters()) {
			s = s == null ? null : s.trim();
			if (s == null || s.isEmpty()) {
				continue;
			}
			try {
				byte[] response = OkHttp3Util.postString(s + "/" + ReqCmd.getChainNumber,
						Json.jsonmapper().writeValueAsString(new HashMap<String, String>()));
				GetTXRewardResponse r = Json.jsonmapper().readValue(response, GetTXRewardResponse.class);
				if (r != null && r.getFinalizedChainLength() != null && r.getFinalizedEpoch() != null
						&& r.getFinalizedBlockHash() != null && r.getFinalizedEpoch() > 0) {
					votes.add(new AnchorVote(s, r.getFinalizedEpoch(),
							Sha256Hash.wrap(r.getFinalizedBlockHash())));
				}
			} catch (Exception e) {
				log.debug("peer finalized vote {}: {}", s, e.getMessage());
			}
		}
		return chooseQuorum(votes, MIN_ANCHOR_RESPONDERS);
	}

	/**
	 * C4: at least this many peers must answer before any anchor is adopted.
	 *
	 * <p>Hardened 2026-12-11: three cooperating peers must not be able to
	 * finalize a DEEP anchor on their own. On a five-validator L0 mesh this
	 * requires four agreeing of five responders (2/3), so a trio that is the
	 * only set still answering cannot steer the anchor. A genuine cold start
	 * with fewer reachable peers keeps its existing finality state instead of
	 * adopting an unsupported anchor.
	 */
	public static final int MIN_ANCHOR_RESPONDERS =
			Integer.getInteger("pos.anchorMinResponders", 5);

	public GetTXRewardResponse getBestPeerFinalizedCheckpoint() {
		long best = -1;
		GetTXRewardResponse bestResp = null;
		for (String s : requesterSeedDiscovery.getRequesters()) {
			s = s == null ? null : s.trim();
			if (s == null || s.isEmpty()) {
				continue;
			}
			try {
				byte[] response = OkHttp3Util.postString(s + "/" + ReqCmd.getChainNumber,
						Json.jsonmapper().writeValueAsString(new HashMap<String, String>()));
				GetTXRewardResponse r = Json.jsonmapper().readValue(response, GetTXRewardResponse.class);
				if (r != null && r.getFinalizedChainLength() != null
						&& r.getFinalizedChainLength() > best) {
					best = r.getFinalizedChainLength();
					bestResp = r;
				}
			} catch (Exception e) {
				log.debug("peer finalized checkpoint {}: {}", s, e.getMessage());
			}
		}
		return bestResp;
	}

	/**
	 * Pull the given hashes via the getBlocksByHashList batch endpoint, asking
	 * requesters in order until the chunk is fully served. A requester that
	 * answers without error but does not HOLD one of the hashes — it sits on a
	 * different fork, or simply lags — returns a partial or empty list; the
	 * previous "first responder serves the whole chunk" rule therefore handed
	 * every chunk to one peer and, whenever that peer was not the holder, the
	 * fork-gap ancestors below the split were never fetched at all (the gap
	 * stayed unservable forever and no branch could ever connect). The legacy
	 * per-hash walk never had this hole: an absent block made the parse throw,
	 * so it fell through to the next requester. Blocks are added with
	 * {@code blockgraph.addFromSync(block, true, store)} exactly like the legacy
	 * path. Returns the fetched blocks by hash (the parsed copies are handed to
	 * the caller because a just-fetched block is not readable from the store
	 * until it connects).
	 */
	private Map<Sha256Hash, Block> requestBlocksByHashes(Set<Sha256Hash> hashes, BlockStoreInterface store) {
		Map<Sha256Hash, Block> fetched = new HashMap<>();
		List<Sha256Hash> list = new ArrayList<>(hashes);
		// Never HTTP-ask ourselves (same rule as requestBlock): the local store
		// was already checked and a self-request only burns a Tomcat worker.
		List<String> re = requesterSeedDiscovery.getRequesters();
		for (int from = 0; from < list.size(); from += HASHLIST_CHUNK) {
			List<Sha256Hash> chunk = list.subList(from, Math.min(from + HASHLIST_CHUNK, list.size()));
			// Still unserved for this chunk; shrinks as requesters answer.
			LinkedHashSet<Sha256Hash> pending = new LinkedHashSet<>(chunk);
			boolean served = false;
			for (String s : re) {
				if (pending.isEmpty()) {
					break;
				}
				s = s == null ? null : s.trim();
				if (s == null || s.isEmpty() || isSelfRequester(s)) {
					continue;
				}
				HashMap<String, Object> requestParam = new HashMap<>();
				List<String> hexs = new ArrayList<>();
				for (Sha256Hash h : pending) {
					hexs.add(Utils.HEX.encode(h.getBytes()));
				}
				requestParam.put("hashHexs", hexs);
				try {
					byte[] response = OkHttp3Util.postString(s + "/" + ReqCmd.getBlocksByHashList,
							Json.jsonmapper().writeValueAsString(requestParam));
					GetBlockListResponse blocklist = Json.jsonmapper().readValue(response, GetBlockListResponse.class);
					served = true;
					if (blocklist.getBlockbytelist() == null) {
						continue;
					}
					for (byte[] data : blocklist.getBlockbytelist()) {
						try {
							// Same identity + header validation as the direct
							// hash fetch. A mismatched/unrequested/invalid block
							// is reported as a bad peer response and never stored.
							Block block = validateFetchedBlock(data, pending, s);
							blockgraph.addFromSync(block, true, store);
							fetched.put(block.getHash(), block);
							pending.remove(block.getHash());
						} catch (BadPeerResponseException e) {
							log.warn("{}", e.getMessage());
							syncPeerFailures.recordFailure(s, System.currentTimeMillis());
						} catch (Exception e) {
							log.warn("bad peer response from {} in batch fetch: {}", s, e.getMessage());
						}
					}
				} catch (Exception e) {
					if (isExplicitNotFound(e)) {
						log.debug("batch endpoint absent on {}: {}", s, e.getMessage());
					} else {
						log.warn("bad peer response from {} in batch fetch: {}", s, e.getMessage());
					}
				}
			}
			if (!served) {
				// No requester supports the batch endpoint (rolling upgrade):
				// fall back to the legacy per-hash walk for this chunk.
				for (Sha256Hash h : chunk) {
					try {
						byte[] data = requestBlock(h, store);
						if (data != null) {
							Block block = validateFetchedBlock(data, Set.of(h), "legacy peer");
							fetched.put(block.getHash(), block);
						}
					} catch (BadPeerResponseException e) {
						log.warn("{}", e.getMessage());
					} catch (Exception e) {
						log.debug("legacy fetch {}: {}", h, e.getMessage());
					}
				}
			}
		}
		return fetched;
	}


    /**
     * getAllRequiredBlockHashes plus the DAG parents: connect
     * (checkChainSolidity) requires prevBlockHash/prevBranchBlockHash, but
     * RewardInfo.getBlocks() does not carry them — so a parallel-branch parent
     * that never appeared in the chain-length pages was never fetched and
     * every dependent beacon deferred forever (2026-09-28 cold-start wedge).
     */
    private static Set<Sha256Hash> requiredAndParents(ServiceBaseCheck serviceBase, Block block) {
        Set<Sha256Hash> req = new HashSet<>(serviceBase.getAllRequiredBlockHashes(block));
        for (Sha256Hash p : serviceBase.getPredecessors(block)) {
            if (p != null && !Sha256Hash.ZERO_HASH.equals(p)) {
                req.add(p);
            }
        }
        return req;
    }

	private Sha256Hash rewardParent(Block b) {
		if (b == null || b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
			return null;
		}
		try {
			return new RewardInfo().parseChecked(b.getTransactions().get(0).getData()).getPrevRewardHash();
		} catch (Exception e) {
			return null;
		}
	}

	public GetTXRewardResponse getMaxConfirmedRewardResponse(String server) throws JsonProcessingException, IOException {

		HashMap<String, String> requestParam = new HashMap<String, String>();

		long start = System.currentTimeMillis();
		try {
			byte[] response = OkHttp3Util.postString(server.trim() + "/" + ReqCmd.getChainNumber,
					Json.jsonmapper().writeValueAsString(requestParam));
			GetTXRewardResponse parsed = Json.jsonmapper().readValue(response, GetTXRewardResponse.class);
			long chainLength = parsed != null && parsed.getTxReward() != null
					? parsed.getTxReward().getChainLength() : 0;
			if (parsed != null) {
				requesterSeedDiscovery.recordPrunedChainLength(server,
						parsed.getPrunedChainLength() == null ? 0L : parsed.getPrunedChainLength());
				// Keep the election-bootstrap guard current. This value used to
				// be probed only at startup/readiness, so a node that was behind
				// at boot and later crossed the OLD peer finality started
				// enforcing finalized-seeded proposer election while still
				// behind the LIVE mesh finality. Its seed then elected a
				// different proposer and every new beacon deferred as
				// MissingCalculation (observed as the L0 observer freeze at
				// cl=11129). Refresh on every probe; only ever raise it.
				Long peerFinalized = parsed.getFinalizedChainLength();
				if (peerFinalized != null && peerFinalized > 0
						&& peerFinalized > serverConfiguration.getPeerFinalizedChainLength()) {
					serverConfiguration.setPeerFinalizedChainLength(peerFinalized);
				}
			}
			recordPeerObservation(server, chainLength, System.currentTimeMillis() - start, true);
			return parsed;
		} catch (IOException | RuntimeException e) {
			recordPeerObservation(server, 0, System.currentTimeMillis() - start, false);
			throw e;
		}
	}

	/**
	 * Feed a requester probe into {@link PeerManager}'s peer scores, matched by
	 * the requester's host:port. This is the missing input that made
	 * {@code PeerScore.compute}'s chain/rtt/success terms dead: chain quality is
	 * observed exactly here, on the sync path, so the UDP-discovered peers can be
	 * ranked by it (best chain first) instead of by age alone.
	 */
	private void recordPeerObservation(String server, long chainLength, long latencyMs, boolean success) {
		if (peerManager == null || server == null) return;
		try {
			java.net.URI uri = java.net.URI.create(server.trim());
			String host = uri.getHost();
			int port = uri.getPort();
			if (host == null || port <= 0) return;
			peerManager.recordObservation(host, port, chainLength, latencyMs, success);
		} catch (Exception e) {
			log.debug("peer observation {}: {}", server, e.getMessage());
		}
	}
	public TXReward getMaxConfirmedReward(String server) throws JsonProcessingException, IOException {
		return getMaxConfirmedRewardResponse(server).getTxReward();
	}

	/** False when the peer advertised that block bytes below {@code chainLength} are pruned. */
	boolean peerServesFrom(String server, long chainLength) {
		Long pruned = requesterSeedDiscovery.prunedChainLength(server);
		return pruned == null || pruned <= chainLength;
	}

	public List<TXReward> getAllConfirmedReward(String s) throws JsonProcessingException, IOException {

		HashMap<String, String> requestParam = new HashMap<String, String>();

		byte[] response = OkHttp3Util.postString(s.trim() + "/" + ReqCmd.getAllConfirmedReward,
				Json.jsonmapper().writeValueAsString(requestParam));
		GetTXRewardListResponse aTXRewardResponse = Json.jsonmapper().readValue(response,
				GetTXRewardListResponse.class);

		return aTXRewardResponse.getTxReward();

	}

	public boolean badserver(List<String> badserver, String s) {
		for (String d : badserver) {
			if (d.equals(s))
				return true;
		}
		return false;
	}

	/*
	 * switch chain select * from txreward where confirmed=1 chainlength with my
	 */
	/** Item 17: the server page cap for one cursor request. */
	static final int SYNC_PAGE_LIMIT = Integer.getInteger("sync.pageLimit", 2000);
	/** 2026-12-21 item 13: hard bound on pages for one dense chainlength. */
	static final int MAX_DENSE_PAGES = Integer.getInteger("sync.maxDensePages", 10_000);
	/** 2026-12-22 item 4: hard bounds for one dense window. */
	static final int MAX_DENSE_BLOCKS = Integer.getInteger("sync.maxDenseBlocks", 200_000);
	static final long MAX_DENSE_BYTES = Long.getLong("sync.maxDenseBytes", 512L * 1024L * 1024L);

	int syncPageLimit() {
		return SYNC_PAGE_LIMIT;
	}

	/** Overridable for tests; defaults to the production dense-window bounds. */
	int maxDensePages() {
		return MAX_DENSE_PAGES;
	}

	int maxDenseBlocks() {
		return MAX_DENSE_BLOCKS;
	}

	long maxDenseBytes() {
		return MAX_DENSE_BYTES;
	}

	public static class MaxConfirmedReward {
		String server;
		TXReward aTXReward;
		// Remote's advertised Casper finality (hex hash), null when absent.
		String finalizedBlockHash;
		// Accumulated LMD-GHOST fork-choice weight of the remote's head. Higher
		// wins: the chain with the most validator attestation weight is canonical
		// in PoS, regardless of raw length.
		long forkChoiceWeight = Long.MIN_VALUE;
	}

	public void syncChain(Long chainlength, boolean initsync, BlockStoreInterface store) throws BlockStoreException {
		List<String> re = requesterSeedDiscovery.getRequesters();
		MaxConfirmedReward aMaxConfirmedReward = new MaxConfirmedReward();
		TXReward my = cacheBlockService.getMaxConfirmedReward(store);
		if (chainlength > -1) {
			TXReward my1 = store.getRewardConfirmedAtHeight(chainlength);
			if (my1 != null)
				my = my1;
		}
		log.debug(" my chain length " + my.getChainLength() + " remote " + (re.isEmpty() ? "" : re.get(0)));
		int skippedPruned = 0;
		// PoS fork choice: the canonical chain is the LMD-GHOST head
		// (attestation-weighted from the highest justified checkpoint), NOT the
		// longest chain. Rank remotes by the fork-choice weight of their
		// advertised head so a node syncing from a longer but minority fork
		// (1/3 of validators) prefers the majority chain instead of forever
		// pulling its own minority fork. Longest-chain remains the tie-break.
		// R4: collect every admissible remote first so the target can be a
		// length supported by a quorum, not whichever peer advertises the most.
		List<Object[]> admissible = new ArrayList<>();
		List<Long> advertised = new ArrayList<>();
		// 2026-12-20 review item 16: never let this node's own URL or the same
		// peer listed twice cast a second vote for a sync target.
		java.util.Set<String> seenHosts = new java.util.HashSet<>();
		for (String s : re) {
			try {
				if (s != null && !"".equals(s)) {
					String requester = s.trim();
					if (isSelfRequester(requester) || !seenHosts.add(requesterHost(requester))) {
						continue;
					}
					GetTXRewardResponse aTXRewardResponse = getMaxConfirmedRewardResponse(requester);
					if (aTXRewardResponse == null || aTXRewardResponse.getTxReward() == null
							|| aTXRewardResponse.getTxReward().getBlockHash() == null) {
						// A claimed head with no hash cannot be followed or verified.
						continue;
					}
					if (!peerServesFrom(requester, my.getChainLength())) {
						log.debug("skip sync from {}: pruned below chainlength {}", requester,
								aTXRewardResponse.getPrunedChainLength());
						skippedPruned++;
						continue;
					}
					ChainIdentity identity = remoteChainIdentity(requester);
					if (identity != ChainIdentity.SAME) {
						// DIFFERENT (own genesis) or UNKNOWN (timeout/5xx/garbage):
						// never treat an unproven peer as same-chain. Non-chain
						// blocks (cross-layer transfers) still arrive via
						// syncNonChained, and the bridge reads L0 over HTTP.
						if (identity == ChainIdentity.DIFFERENT) {
							log.debug("skip sync from {}: different chain", requester);
						} else {
							log.debug("skip sync from {}: chain identity unknown", requester);
						}
						continue;
					}
					if (finalityConflicts(requester, aTXRewardResponse, store)) {
						continue;
					}
					admissible.add(new Object[] { requester, aTXRewardResponse });
					advertised.add(aTXRewardResponse.getTxReward().getChainLength());
				}
			} catch (Exception e) {
				log.debug("", e);
			}
		}
		long supported = supportedChainLength(advertised);
		if (supported < 0 && !advertised.isEmpty()) {
			log.debug("no quorum-supported sync target among {} peer(s): {}", advertised.size(), advertised);
		}
		for (Object[] entry : admissible) {
			String s = (String) entry[0];
			GetTXRewardResponse aTXRewardResponse = (GetTXRewardResponse) entry[1];
			TXReward aTXReward = aTXRewardResponse.getTxReward();
			// 2026-12-23 review item 12: do NOT exclude a peer on its advertised
			// count alone. Two colluding low adverts could otherwise cap the
			// target below every honest peer. The peer is ranked by its local
			// fork-choice weight/hash below; an inflated or foreign advert
			// carries no weight and its pages still fail validation.
			try {
				long remoteWeight = remoteForkChoiceWeight(aTXReward.getBlockHash(), store);
				if (aMaxConfirmedReward.aTXReward == null) {
					aMaxConfirmedReward.server = s;
					aMaxConfirmedReward.aTXReward = aTXReward;
					aMaxConfirmedReward.finalizedBlockHash = aTXRewardResponse.getFinalizedBlockHash();
					aMaxConfirmedReward.forkChoiceWeight = remoteWeight;
				} else if (remoteWeight > aMaxConfirmedReward.forkChoiceWeight
						|| (remoteWeight == aMaxConfirmedReward.forkChoiceWeight
								&& aTXReward.getChainLength() > aMaxConfirmedReward.aTXReward
										.getChainLength())) {
					aMaxConfirmedReward.server = s;
					aMaxConfirmedReward.aTXReward = aTXReward;
					aMaxConfirmedReward.finalizedBlockHash = aTXRewardResponse.getFinalizedBlockHash();
					aMaxConfirmedReward.forkChoiceWeight = remoteWeight;
				}
			} catch (Exception e) {
				log.debug("", e);
			}
		}
		if (aMaxConfirmedReward.server == null && skippedPruned > 0) {
			log.warn("no sync peer has block history from chainlength {}: {} peer(s) pruned it; "
					+ "add a fullnode (archive) peer to server.requester", my.getChainLength(), skippedPruned);
		}
		// Sync only from the server with the longest known chain (or an
		// equal-length competing fork) so a single download pass covers the whole
		// gap instead of restarting from the beginning for every server.
		if (aMaxConfirmedReward.server != null) {
			try {
				syncMaxConfirmedReward(aMaxConfirmedReward, my, initsync, store);
			} catch (Exception e) {
				log.debug("", e);
			}
		}

	}

	/**
	 * A remote that has finalized a DIFFERENT checkpoint than ours cannot be
	 * synced from: every one of its chains would be refused by
	 * connectRewardBlock (which never reorgs finalized history), so we would
	 * download the whole fork and never converge. The skip only fires when we
	 * can PROVE the remote's finalized block (known in our store) is not our own
	 * finalized checkpoint — an unknown or absent remote finality is allowed and
	 * left to the connect-side guard.
	 */	/**
	 * PoS fork-choice weight of a remote's advertised head: the accumulated
	 * LMD-GHOST attestation weight of its subtree. A head on the majority chain
	 * carries most of the validator weight, so ranking remotes by this prefers
	 * the canonical chain over a longer but minority (1/3) fork. Falls back to 0
	 * when the head is unknown locally or GHOST state is unavailable, restoring
	 * the previous longest-chain behaviour.
	 */
	private long remoteForkChoiceWeight(Sha256Hash remoteHead, BlockStoreInterface store) {
		net.bigtai.server.service.GhostService ghost = ghostServiceProvider.getIfAvailable();
		if (ghost == null) {
			return 0;
		}
		try {
			java.util.Map<Sha256Hash, Long> weights = ghost.getForkChoiceVotes();
			if (weights == null) {
				return 0;
			}
			// Accumulate the remote head's subtree weight (mirrors
			// GhostService.executeGhost). The fork-choice weight map is shared
			// across nodes via gossiped attestations, so this is a peer's
			// position in the canonical fork choice.
			java.util.Map<Sha256Hash, Long> memo = new java.util.HashMap<>();
			java.util.Set<Sha256Hash> inProgress = new java.util.HashSet<>();
			return subtreeWeightOf(remoteHead, weights, memo, inProgress, store, 0);
		} catch (Exception e) {
			log.debug("remoteForkChoiceWeight failed for {}: {}", remoteHead, e.getMessage());
			return 0;
		}
	}

	/**
	 * Accumulated attestation weight of the subtree rooted at {@code hash},
	 * mirroring GhostService.subtreeWeight so the sync target ranks by the same
	 * LMD-GHOST weight the fork choice uses.
	 */
	private long subtreeWeightOf(Sha256Hash hash, java.util.Map<Sha256Hash, Long> weights,
			java.util.Map<Sha256Hash, Long> memo, java.util.Set<Sha256Hash> inProgress,
			BlockStoreInterface store, int depth) {
		long lookback = net.bigtai.server.service.CasperService.ATTESTATION_LOOKBACK_EPOCHS
				* networkParameters.getSlotsPerEpoch();
		if (hash == null || depth >= lookback) {
			return 0;
		}
		Long cached = memo.get(hash);
		if (cached != null) {
			return cached;
		}
		if (!inProgress.add(hash)) {
			return 0;
		}
		long sum = weights.getOrDefault(hash, 0L);
		try {
			for (Sha256Hash child : store.getRewardChainChildren(hash)) {
				sum += subtreeWeightOf(child, weights, memo, inProgress, store, depth + 1);
			}
		} catch (Exception e) {
			log.debug("subtreeWeightOf failed for {}: {}", hash, e.getMessage());
		}
		inProgress.remove(hash);
		memo.put(hash, sum);
		return sum;
	}

	/** Cached genesis of this store (the chain identity); null until read. */
	private volatile Sha256Hash storeGenesis;

	/**
	 * The genesis block this node is on — the chain identity every same-chain peer
	 * must serve.
	 *
	 * <p>Not {@code UtilGeneseBlock.createGenesis(networkParameters)}: that derives
	 * a genesis from the CURRENT network parameters (genesis CSV, L1 bootstrap
	 * pubs, issuance preset), which need not be the block the chain was actually
	 * created with. Comparing against the derived hash made every peer look like a
	 * different chain, so a node that fell behind skipped all reward sync and could
	 * never catch up again.
	 */
	private Sha256Hash genesisIdentity() {
		Sha256Hash cached = storeGenesis;
		if (cached != null) {
			return cached;
		}
		List<byte[]> firstBlocks = null;
		try {
			BlockStoreInterface store = storeService.getStore();
			if (store != null) {
				firstBlocks = store.blocksFromChainLength(0, 0);
			}
		} catch (Exception e) {
			log.debug("cannot read the stored genesis: {}", e.getMessage());
		}
		Sha256Hash genesis = genesisIdentity(networkParameters, firstBlocks);
		if (firstBlocks != null && !firstBlocks.isEmpty()) {
			storeGenesis = genesis;
		}
		return genesis;
	}

	/**
	 * The stored cl-0 block when this node already has a chain (that block IS our
	 * genesis), else the genesis a chainless node would create from its parameters.
	 */
	public static Sha256Hash genesisIdentity(NetworkParameters params, List<byte[]> storedGenesis) {
		if (storedGenesis != null && !storedGenesis.isEmpty()) {
			try {
				Block first = params.getDefaultSerializer().makeBlock(storedGenesis.get(0));
				if (first != null) {
					return first.getHash();
				}
			} catch (Exception e) {
				log.debug("cannot parse the stored genesis block: {}", e.getMessage());
			}
		}
		return UtilGeneseBlock.createGenesis(params).getHash();
	}

	/**
	 * Tri-state chain-identity probe: SAME only when the peer serves a block that
	 * hashes to OUR genesis and whose header verifies. An explicit 404 or a valid
	 * wrong genesis is DIFFERENT; a timeout, non-404 HTTP/proxy error, or
	 * malformed answer is UNKNOWN. Only SAME/DIFFERENT are cached (never cache an
	 * error as same-chain).
	 */
	ChainIdentity remoteChainIdentity(String server) {
		if (server == null || server.trim().isEmpty()) {
			return ChainIdentity.DIFFERENT;
		}
		String key = server.trim();
		long now = System.currentTimeMillis();
		long[] cached = chainIdentityCache.get(key);
		if (cached != null && (now - cached[0]) < CHAIN_IDENTITY_TTL_MS) {
			return cached[1] == 1L ? ChainIdentity.SAME : ChainIdentity.DIFFERENT;
		}
		Sha256Hash ourGenesis = genesisIdentity();
		byte[] data;
		try {
			HashMap<String, String> requestParam = new HashMap<>();
			requestParam.put("hashHex", Utils.HEX.encode(ourGenesis.getBytes()));
			data = OkHttp3Util.postAndGetBlock(key + "/" + ReqCmd.getBlockByHash,
					Json.jsonmapper().writeValueAsString(requestParam));
		} catch (RuntimeException e) {
			if (isExplicitNotFound(e)) {
				chainIdentityCache.put(key, new long[] { now, 0L });
				log.warn("skip sync from {}: does not serve our genesis {} — different chain",
						key, ourGenesis);
				return ChainIdentity.DIFFERENT;
			}
			log.debug("chain-identity probe of {} failed (unknown): {}", key, e.getMessage());
			return ChainIdentity.UNKNOWN;
		} catch (Exception e) {
			log.debug("chain-identity probe of {} failed (unknown): {}", key, e.getMessage());
			return ChainIdentity.UNKNOWN;
		}
		if (data == null || data.length == 0) {
			// Missing/malformed answer is not proof of same-chain.
			log.debug("chain-identity probe of {} returned no genesis bytes (unknown)", key);
			return ChainIdentity.UNKNOWN;
		}
		try {
			Block served = validateFetchedBlock(data, Set.of(ourGenesis), key);
			if (served.getHash().equals(ourGenesis)) {
				chainIdentityCache.put(key, new long[] { now, 1L });
				return ChainIdentity.SAME;
			}
			// validateFetchedBlock already rejects a different hash, kept as a
			// defensive branch.
			chainIdentityCache.put(key, new long[] { now, 0L });
			log.warn("skip sync from {}: serves different genesis {} (ours {})",
					key, served.getHash(), ourGenesis);
			return ChainIdentity.DIFFERENT;
		} catch (BadPeerResponseException e) {
			if (e.getCause() == null && e.getMessage() != null
					&& e.getMessage().contains("was not requested")) {
				// A valid block for another genesis: definitively a different chain.
				chainIdentityCache.put(key, new long[] { now, 0L });
				log.warn("skip sync from {}: does not serve our genesis {} — different chain",
						key, ourGenesis);
				return ChainIdentity.DIFFERENT;
			}
			// Malformed/invalid header: cannot conclude, never cache as same.
			log.debug("chain-identity probe of {} returned malformed genesis (unknown): {}",
					key, e.getMessage());
			return ChainIdentity.UNKNOWN;
		} catch (Exception e) {
			log.debug("chain-identity probe of {} returned malformed genesis (unknown): {}",
					key, e.getMessage());
			return ChainIdentity.UNKNOWN;
		}
	}

	private boolean remoteOnOurChain(String server) {
		return remoteChainIdentity(server) == ChainIdentity.SAME;
	}

	private boolean finalityConflicts(String server, GetTXRewardResponse remote, BlockStoreInterface store) {
		String remoteFinalizedHex = remote.getFinalizedBlockHash();
		if (remoteFinalizedHex == null || remoteFinalizedHex.isEmpty()) {
			return false;
		}
		net.bigtai.server.service.CasperService casper = casperServiceProvider.getIfAvailable();
		if (casper == null) {
			return false;
		}
		net.bigtai.server.service.CasperService.Checkpoint finalized = casper.getLastFinalizedCheckpoint(store);
		if (finalized == null) {
			return false;
		}
		Sha256Hash remoteFinalized;
		try {
			remoteFinalized = Sha256Hash.wrap(Utils.HEX.decode(remoteFinalizedHex));
		} catch (Exception e) {
			log.debug("invalid remote finalized hash from {}: {}", server, remoteFinalizedHex);
			return false;
		}
		if (remoteFinalized.equals(finalized.getBlockHash())) {
			return false;
		}
		// Different finalized checkpoint: skip only if the remote's finalized
		// block is actually present in our store (so it is provably a
		// conflicting-finality branch, not merely a node ahead of us).
		boolean knownLocally;
		Block remoteFinalizedBlock = null;
		try {
			remoteFinalizedBlock = blockService.getBlock(remoteFinalized, store);
			knownLocally = remoteFinalizedBlock != null;
		} catch (Exception e) {
			knownLocally = false;
		}
		if (!knownLocally) {
			return false;
		}
		// M4 (2026-12-03 review): a finalized checkpoint is a REWARD-chain block
		// (a beacon, or genesis). A peer naming an arbitrary DAG block must not
		// drive the comparison.
		if (remoteFinalizedBlock.getBlockType() != BlockType.BLOCKTYPE_BEACON
				&& remoteFinalizedBlock.getBlockType() != BlockType.BLOCKTYPE_INITIAL) {
			log.info("Skip finality comparison from {}: {} is not a beacon (type {})", server,
					remoteFinalized, remoteFinalizedBlock.getBlockType());
			return false;
		}
		// Same-branch reconciliation: when the remote's finalized checkpoint is
		// an ancestor or a descendant of ours (both blocks on one reward chain),
		// the remote is merely ahead/behind on OUR chain — never a competing
		// finality. Skipping such a peer was the root cause of the recurring
		// "one node runs ahead, the others refuse to sync and stay stuck"
		// divergence: the lagging node saw the leader's NEWER finalized
		// checkpoint, treated it as a conflict, and refused the very chain it
		// needed. Only a true SIBLING fork (neither checkpoints on the other's
		// branch) is a real finality conflict.
		try {
			Boolean sameBranch = finalityOnSameBranch(remoteFinalized, finalized.getBlockHash(), store);
			if (Boolean.TRUE.equals(sameBranch)) {
				return false;
			}
			if (sameBranch == null) {
				// Missing intermediate history means the relationship is unknown,
				// not a proven sibling fork. Never wedge a fresh/lagging node here;
				// the connect-time finalized guard still enforces the real rule.
				log.debug("finality ancestry incomplete for {}: allowing sync until chain history arrives", server);
				return false;
			}
		} catch (Exception e) {
			log.debug("finality ancestry walk failed for {}: {}", server, e.getMessage());
			return false;
		}
		// M4 (2026-12-03 review): NEVER invalidate a local finalized checkpoint
		// on a peer's chainlength claim. A remote can lie about its head; the
		// old "heal the sibling fork" path rewound our checkpoints above the
		// common ancestor purely because the peer said it was longer. Finality
		// is one-way: a true sibling conflict is resolved operationally, not by
		// trusting the peer.
		log.info("Skip sync from {}: remote finalized {} conflicts with local finalized {}",
				server, remoteFinalized, finalized.getBlockHash());
		return true;
	}

	/**
	 * Chainlength lead the remote must have before we unwind a conflicting
	 * local finality. A minority fork grows slower than the majority chain, so
	 * a small margin is strong majority evidence; too small and a brief
	 * partition could flip a healthy node. Tune via {@code pos.finalityReconcileMargin}.
	 */
	private static final long FINALITY_RECONCILE_MARGIN = Long.getLong("pos.finalityReconcileMargin", 4);

	/**
	 * Attempts to heal a true sibling-fork finality conflict by adopting the
	 * majority (longer) chain. Returns true when reconciliation was performed,
	 * i.e. local checkpoints above the common ancestor were reverted and sync
	 * from the conflicting peer may now proceed.
	 *
	 * <p>This deliberately reverts a LOCAL finalized checkpoint — under Casper
	 * that is a safety violation, but two conflicting finalized checkpoints
	 * mean the violation has ALREADY occurred network-wide; the alternatives
	 * are a permanent partition or an operator-triggered reset. Strongly
	 * gated: only fires when the remote head leads by
	 * {@link #FINALITY_RECONCILE_MARGIN} chainlengths, and only rewinds to the
	 * common ancestor (never touches history below it).
	 */
	private boolean tryReconcileSiblingFork(String server, Sha256Hash remoteFinalized,
			net.bigtai.server.service.CasperService.Checkpoint localFinalized, GetTXRewardResponse remote,
			BlockStoreInterface store) {
		try {
			TXReward myTip = store.getMaxConfirmedReward();
			long myChainlength = myTip != null ? myTip.getChainLength() : 0;
			long remoteHeadChainlength = remote.getTxReward() != null ? remote.getTxReward().getChainLength() : 0;
			if (remoteHeadChainlength <= myChainlength + FINALITY_RECONCILE_MARGIN) {
				return false;
			}
			Sha256Hash ancestor = commonRewardAncestor(remoteFinalized, localFinalized.getBlockHash(), store);
			if (ancestor == null) {
				log.info("Finality reconcile skipped: no common ancestor of {} and {} in local store",
						remoteFinalized, localFinalized.getBlockHash());
				return false;
			}
			long ancestorChainlength = store.getRewardChainLength(ancestor);
			long ancestorEpoch = Math.max(0, ancestorChainlength / networkParameters.getSlotsPerEpoch());
			net.bigtai.server.service.CasperService casper = casperServiceProvider.getIfAvailable();
			if (casper == null) {
				return false;
			}
			// Drop cached AND persisted checkpoints above the ancestor so
			// connectRewardBlock's finalized/justified descent guards accept
			// the majority chain. Checkpoints at/below the ancestor stay —
			// both branches descend from them, so they remain valid.
			casper.invalidateCheckpointsFrom(ancestorEpoch + 1, store);
			log.warn("FINALITY RECONCILE (safety violation healed): peer {} head cl {} vs local cl {} with "
					+ "conflicting finalized checkpoints; reverted local checkpoints above epoch {} "
					+ "(common ancestor {} @ cl {}) to adopt the majority chain",
					server, remoteHeadChainlength, myChainlength, ancestorEpoch, ancestor, ancestorChainlength);
			return true;
		} catch (Exception e) {
			log.warn("Finality reconciliation failed for {}: {}", server, e.getMessage());
			return false;
		}
	}

	/**
	 * Deepest common ancestor of two reward-chain blocks on the fork they
	 * share. Walks {@code a}'s prev links into a set, then walks {@code b}
	 * until it hits that set. Both blocks must already exist locally (the
	 * caller only gets here after the knownLocally probe).
	 */
	private Sha256Hash commonRewardAncestor(Sha256Hash a, Sha256Hash b, BlockStoreInterface store) throws Exception {
		java.util.Set<Sha256Hash> seen = new java.util.HashSet<>();
		Sha256Hash cur = a;
		for (int i = 0; i < FINALITY_ANCESTRY_WALK_LIMIT && cur != null && seen.add(cur); i++) {
			Block blk = blockService.getBlock(cur, store);
			if (blk == null) {
				break;
			}
			cur = rewardParent(blk, store);
		}
		cur = b;
		for (int i = 0; i < FINALITY_ANCESTRY_WALK_LIMIT && cur != null; i++) {
			if (seen.contains(cur)) {
				return cur;
			}
			Block blk = blockService.getBlock(cur, store);
			if (blk == null) {
				return null;
			}
			cur = rewardParent(blk, store);
		}
		return null;
	}

	/**
	 * M4 (2026-12-03 review): follow the REWARD chain ({@code RewardInfo.prev
	 * reward hash}), not the DAG trunk link. The old walk mixed the two graphs
	 * and could reach a block that is not a reward ancestor at all.
	 */
	private Sha256Hash rewardParent(Block block, BlockStoreInterface store) {
		if (block == null) {
			return null;
		}
		if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
			return null;
		}
		try {
			net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
					.parseChecked(block.getTransactions().get(0).getData());
			if (ri != null && ri.getPrevRewardHash() != null) {
				return ri.getPrevRewardHash();
			}
		} catch (Exception e) {
			// fall through to the DAG link for non-reward blocks
		}
		return block.getPrevBlockHash();
	}

	/** Max reward-chain steps to prove a finalized checkpoint is on our branch. */
	private static final int FINALITY_ANCESTRY_WALK_LIMIT = 8192;

	private enum RewardAncestry { YES, NO, UNKNOWN }

	/**
	 * Whether {@code ancestor} is an ancestor-or-self of {@code descendant} on
	 * the reward chain. Missing local history yields UNKNOWN rather than NO: a
	 * fresh or lagging node must not mistake an unreadable chain for a sibling
	 * fork.
	 */
	private RewardAncestry rewardAncestry(Sha256Hash ancestor, Sha256Hash descendant,
			BlockStoreInterface store) throws Exception {
		if (ancestor == null || descendant == null) {
			return RewardAncestry.UNKNOWN;
		}
		Sha256Hash cur = descendant;
		for (int i = 0; i < FINALITY_ANCESTRY_WALK_LIMIT; i++) {
			if (cur == null) {
				return RewardAncestry.NO;
			}
			if (cur.equals(ancestor)) {
				return RewardAncestry.YES;
			}
			Block next = blockService.getBlock(cur, store);
			if (next == null) {
				return RewardAncestry.UNKNOWN;
			}
			if (next.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
				return next.getHash().equals(ancestor) ? RewardAncestry.YES : RewardAncestry.NO;
			}
			cur = rewardParent(next, store);
		}
		// The walk cap is not proof of a sibling fork.
		return RewardAncestry.UNKNOWN;
	}

	/**
	 * True/false when the finalized checkpoints are provably on the same/different
	 * reward branch; null when missing local history leaves the relation unknown.
	 */
	private Boolean finalityOnSameBranch(Sha256Hash a, Sha256Hash b, BlockStoreInterface store)
			throws Exception {
		RewardAncestry forward = rewardAncestry(a, b, store);
		if (forward == RewardAncestry.YES) {
			return Boolean.TRUE;
		}
		RewardAncestry backward = rewardAncestry(b, a, store);
		if (backward == RewardAncestry.YES) {
			return Boolean.TRUE;
		}
		if (forward == RewardAncestry.UNKNOWN || backward == RewardAncestry.UNKNOWN) {
			return null;
		}
		return Boolean.FALSE;
	}

	/*
	 * sync the remote data that not in chain
	 */
	public void syncNonChained(BlockStoreInterface store) throws BlockStoreException {
		List<String> re = requesterSeedDiscovery.getRequesters();
		long needFrom = Math.max(0,
				cacheBlockService.getMaxConfirmedReward(store).getChainLength() - NetworkParameters.CHAINLENGTH_CUTOFF);
		for (String s : re) {
			if (s != null && !"".equals(s)) {
				try {
					if (requesterSeedDiscovery.prunedChainLength(s) == null) {
						getMaxConfirmedRewardResponse(s.trim());
					}
					if (!peerServesFrom(s.trim(), needFrom)) {
						continue;
					}
					requestNonChainBlocks(s, store);
				} catch (Exception e) {
					log.debug("", e);
				}
			}
		}
	}

	/*
	 * Fetch the pending transactions of the remote servers and submit them into
	 * the local mempool so all nodes converge on the same pending set even
	 * without a gossip mesh. Rejected or already-known transactions are skipped
	 * (submitTransaction enforces the full mempool verification).
	 */
	public void syncMempool(BlockStoreInterface store) {
		List<String> re = requesterSeedDiscovery.getRequesters();
		for (String s : re) {
			if (s != null && !"".equals(s)) {
				try {
					requestMempool(s.trim(), store);
				} catch (Exception e) {
					log.debug("syncMempool {} ", s, e);
				}
			}
		}
	}

	public void requestMempool(String server, BlockStoreInterface store) throws IOException {
		HashMap<String, String> requestParam = new HashMap<>();
		byte[] response = OkHttp3Util.postString(server.trim() + "/" + ReqCmd.getPendingTransactions,
				Json.jsonmapper().writeValueAsString(requestParam));
		GetTransactionListResponse txlist = Json.jsonmapper().readValue(response, GetTransactionListResponse.class);
		if (txlist == null || txlist.getTransactionlist() == null) {
			return;
		}
		for (byte[] data : txlist.getTransactionlist()) {
			try {
				Transaction tx = networkParameters.getDefaultSerializer().makeTransaction(data);
				if (tx.isCoinBase() || inLocalBlock(tx, store)) {
					continue;
				}
				mempoolService.submitTransaction(tx);
				try {
					TransactionStatusRecord.mark(store, tx, TransactionStatus.MEMPOOL, null, null, networkParameters);
				} catch (Exception e) {
					log.debug("mempool sync status mark failed for {}: {}", tx.getHash(), e.getMessage());
				}
				log.debug("mempool sync from {} accepted {}", server, tx.getHash());
			} catch (Exception e) {
				// already pending, conflicting, or invalid — skip
				log.debug("mempool sync from {} skip: {}", server, e.getMessage());
			}
		}
	}

	/** True when the tx hash is already recorded in a local block. */
	private boolean inLocalBlock(Transaction tx, BlockStoreInterface store) {
		try {
			TransactionStatusRecord record = store.getTransactionStatus(tx.getHash());
			if (record == null || record.getStatus() == null) {
				return false;
			}
			switch (record.getStatus()) {
			case BATCHED:
			case IN_BLOCK:
			case SOLID:
			case CONFIRMED:
				return true;
			default:
				return false;
			}
		} catch (Exception e) {
			log.debug("mempool sync status check failed for {}: {}", tx.getHash(), e.getMessage());
			return false;
		}
	}

	/*
	 * check difference to remote servers and does sync. ask the remote
	 * getMaxConfirmedReward to compare the my getMaxConfirmedReward if the remote
	 * has length > my length, then find the get the list of confirmed chains data.
	 * match the block hash to find the sync chain length, then sync the chain data.
	 */
	public void syncMaxConfirmedReward(MaxConfirmedReward aMaxConfirmedReward, TXReward my, boolean initsync,
			BlockStoreInterface store) throws Exception {

		if (my == null || aMaxConfirmedReward.aTXReward == null)
			return;
		log.debug("  remote chain length  " + aMaxConfirmedReward.aTXReward.getChainLength() + " server: "
				+ aMaxConfirmedReward.server + " my chain length " + my.getChainLength());

		long remoteLength = aMaxConfirmedReward.aTXReward.getChainLength();
		long myLength = my.getChainLength();
		if (remoteLength < 0 || remoteLength > MAX_SYNC_CHAINLENGTH) {
			log.warn("Refusing sync from {}: advertised chainlength {} is outside [0, {}]",
					aMaxConfirmedReward.server, remoteLength, MAX_SYNC_CHAINLENGTH);
			return;
		}
		if (myLength < 0) {
			return;
		}
		// Longer chain, or an equal-length competing fork with a different head.
		// Equal-length forks must also be fetched: once the remote extends its
		// fork the parent blocks are already local, so a reorg to the longest
		// chain can complete in one pass instead of stalling on orphan
		// re-requests.
		boolean longer = remoteLength > myLength;
		boolean equalFork = remoteLength == myLength
				&& !aMaxConfirmedReward.aTXReward.getBlockHash().equals(my.getBlockHash());
		// PoS: also fetch a SHORTER remote chain when it wins the GHOST fork
		// choice (more accumulated attestation weight = canonical in PoS). The
		// remote's whole chain (down to the shared fork point) is pulled by
		// requestBlocks + requestMissingReferenced so the reorg can complete.
		boolean ghostPreferred = !longer && !equalFork
				&& aMaxConfirmedReward.forkChoiceWeight > myForkChoiceWeight(my.getBlockHash(), store);
		if (longer || equalFork || ghostPreferred) {

			log.debug(" start sync remote ChainLength: " + myLength + " to: " + remoteLength
					+ " ghostPreferred=" + ghostPreferred);

			long localMin = Math.min(myLength, remoteLength);
			long finalizedStart = localFinalizedChainlength(store);
			long first = rangeSyncStart(myLength, remoteLength, finalizedStart);
			if (first < localMin) {
				log.info("range sync from {} starts at local finalized chainlength {} instead of {} "
						+ "(local head {}) to recover a divergent local branch",
						aMaxConfirmedReward.server, first, localMin, myLength);
			}
			String server = aMaxConfirmedReward.server;
			for (int attempt = 0; ; attempt++) {
			long last = Math.max(myLength, remoteLength);
			if (last - first > MAX_SYNC_RANGE) {
				log.warn("Capping sync range from {}: {}..{} exceeds {}; continuing next pass",
						server, first, last, MAX_SYNC_RANGE);
				last = first + MAX_SYNC_RANGE;
			}
			int step = serverConfiguration.getSyncblocks();
			// Pipeline: the next page is fetched and its beacon crypto prewarmed
			// while this page connects. Both stages are serial otherwise, and
			// connect leaves the crypto cores idle (and vice versa).
			// The next page is prefetched before the current page is stored or
			// connected. It must be allowed to link to the beacon at the end of
			// the page(s) already accepted in this walk, not only to rows this
			// node has already confirmed locally.
			java.util.Map<Long, java.util.Set<Sha256Hash>> acceptedBeacons = new java.util.HashMap<>();
			java.util.concurrent.CompletableFuture<ValidatedPage> next =
					fetchAndPrewarmAsync(first, step, server, store, acceptedBeacons);
			boolean retryFromFinalized = false;
			for (long i = first; i <= last;) {
				Stopwatch watch = Stopwatch.createStarted();
				ValidatedPage fetched;
				try {
					fetched = next.join();
				} catch (java.util.concurrent.CompletionException e) {
					Throwable cause = e.getCause() != null ? e.getCause() : e;
					if (isDensePageFailure(cause)) {
						if (step > 1) {
							// The window is denser than the server's page cap.
							// Halving the step keeps progress.
							step = halveSyncStep(step);
							log.warn("sync page {}..{} from {} is too dense; retrying with step {}",
									i, i + step - 1, server, step);
							next = fetchAndPrewarmAsync(i, step, server, store, acceptedBeacons);
							continue;
						}
						// 2026-12-20 review item 17: a single chainlength window
						// cannot be shrunk any further. Page by (height, hash)
						// cursor instead of failing forever on that chainlength.
						log.warn("sync page {}..{} from {} exceeds the server page cap; paging by height",
								i, i, server);
						fetched = fetchChainRangePagedValidated(i, i, server, store, acceptedBeacons);
					} else if (cause instanceof InvalidSyncPageException
							&& attempt == 0 && i == first && first == localMin
							&& finalizedStart >= 0 && finalizedStart < localMin) {
						// The remote is longer AND forked below the local head:
						// the head-anchored first page cannot link to the local
						// chain. Retry the walk once from the immutable local
						// finalized anchor so the fork can switch.
						log.info("range sync from {} at local head {} is not anchored locally; "
								+ "retrying from local finalized chainlength {}",
								server, localMin, finalizedStart);
						retryFromFinalized = true;
						break;
					} else {
						throw cause instanceof Exception ? (Exception) cause : e;
					}
				}
				List<Block> page = fetched.blocks;
				java.util.Map<Long, java.util.Set<Sha256Hash>> nextContext =
						copyBeaconContext(acceptedBeacons);
				rememberCoveringRunBeacons(fetched.coveringRun, nextContext);
				next = i + step <= last
						? fetchAndPrewarmAsync(i + step, step, server, store, nextContext) : null;
				try {
					addRangeFromSync(page, server, store);
				} catch (Exception e) {
					if (next != null) {
						next.cancel(false);
					}
					if (isDensePageFailure(e) && step > 1) {
						step = halveSyncStep(step);
						log.warn("sync page {}..{} from {} is too dense while storing; retrying with step {}",
								i, i + step - 1, server, step);
						next = fetchAndPrewarmAsync(i, step, server, store, acceptedBeacons);
						continue;
					}
					throw e;
				}
				rememberCoveringRunBeacons(fetched.coveringRun, acceptedBeacons);
				if (initsync) {
					// Fetch the referenced (parallel / non-canonical) blocks the
					// just-queued beacons depend on BEFORE connecting. A beacon's
					// RewardInfo.getBlocks() references the other DAG blocks in its
					// interval — mostly beacons that are NOT on the canonical reward
					// chain. blocksFromChainLength serves only the canonical chain
					// and blocksFromNonChainHeight excludes beacons, so those
					// referenced parallel beacons are reachable ONLY through
					// requestMissingReferenced — which previously ran once, after the
					// WHOLE chain pull. Every page therefore deferred ("awaiting
					// referenced blocks") and a cold node confirmed ~nothing for
					// hours. Interleaving the repair lets confirms advance per page.
					try {
						requestMissingReferenced(store);
						connectingOrphans(store);
					} catch (Exception e) {
						log.debug("incremental referenced repair failed: {}", e.getMessage());
					}
					// log.debug(" updateChain " );

					blockgraph.processChainConnected(store, true, false);

				}
				touchSyncProgress();
				log.info(" synced page {} of {} from {} ({} s)", i, last, server,
						watch.elapsed(TimeUnit.SECONDS));
				// checkPointDatabase(i);
				i += step;
			}
			if (retryFromFinalized) {
				if (next != null) {
					next.cancel(false);
				}
				first = finalizedStart;
				continue;
			}
			break;
			}
		}
		// log.debug(" finish sync " + aMaxConfirmedReward.server + " ");
	}

	/**
	 * First chainlength of a range sync. A local node that proposed a competing
	 * beacon at the frontier can diverge below {@code min(myLength, remoteLength)}:
	 * the peer's first page then starts at a sibling whose parent is not stored
	 * locally, so the local-chain page anchor cannot validate it. The local
	 * finalized checkpoint is immutable and shared with every peer that passed
	 * the finalized-conflict guard, so starting the walk there always reaches a
	 * locally confirmed ancestor and lets fork sync switch branches.
	 *
	 * <p>A strictly LONGER remote is handled as forward sync from the local head
	 * (C1 seed-outage): the finalized anchor is only used for an equal-length
	 * fork or a shorter preferred branch here, and as a one-shot retry in
	 * {@link #syncMaxConfirmedReward} when the head-anchored first page fails
	 * local-chain validation.
	 */
	static long rangeSyncStart(long myLength, long remoteLength, long finalizedLength) {
		long first = Math.min(myLength, remoteLength);
		// C1 (2026-12-23 review, seed-outage drill): a longer remote is the
		// ordinary forward-sync case. Starting it at the local finalized
		// checkpoint re-fetched and re-queued the whole chain on every tick
		// (page 32..212 for 27s on the 5-node harness), so a rejoined validator
		// missed its epoch's attestation slot and finality never resumed.
		// Only a remote that cannot be an extension of the local chain (equal
		// length fork or shorter preferred branch) starts at the finalized
		// anchor; a longer divergent fork falls back to it when the first
		// head-anchored page fails local-chain validation (see
		// syncMaxConfirmedReward).
		if (remoteLength > myLength) {
			return first;
		}
		if (finalizedLength >= 0 && finalizedLength < first) {
			return finalizedLength;
		}
		return first;
	}

	/** Local finalized reward-chain position, or -1 when it is not derivable. */
	private long localFinalizedChainlength(BlockStoreInterface store) {
		if (store == null || casperServiceProvider == null) {
			return -1L;
		}
		try {
			net.bigtai.server.service.CasperService casper = casperServiceProvider.getIfAvailable();
			if (casper == null) {
				return -1L;
			}
			net.bigtai.server.service.CasperService.Checkpoint finalized =
					casper.getLastFinalizedCheckpoint(store);
			if (finalized == null || finalized.getBlockHash() == null) {
				return -1L;
			}
			return store.getRewardChainLength(finalized.getBlockHash());
		} catch (Exception e) {
			log.debug("local finalized chainlength unavailable for range sync: {}", e.getMessage());
			return -1L;
		}
	}

	private final ExecutorService prefetchExecutor = Executors.newSingleThreadExecutor(r -> {
		Thread t = new Thread(r, "sync-prefetch");
		t.setDaemon(true);
		return t;
	});

	private java.util.concurrent.CompletableFuture<ValidatedPage> fetchAndPrewarmAsync(long start, int step,
			String server) {
		return fetchAndPrewarmAsync(start, step, server, null);
	}

	private java.util.concurrent.CompletableFuture<ValidatedPage> fetchAndPrewarmAsync(long start, int step,
			String server, BlockStoreInterface store) {
		return fetchAndPrewarmAsync(start, step, server, store, null);
	}

	private java.util.concurrent.CompletableFuture<ValidatedPage> fetchAndPrewarmAsync(long start, int step,
			String server, BlockStoreInterface store,
			java.util.Map<Long, java.util.Set<Sha256Hash>> knownBeacons) {
		java.util.Map<Long, java.util.Set<Sha256Hash>> context = copyBeaconContext(knownBeacons);
		return java.util.concurrent.CompletableFuture.supplyAsync(() -> {
			try {
				ValidatedPage page = fetchChainRangeWithFallbackValidated(start, start + step - 1,
						server, store, context);
				prewarmRange(page.blocks);
				return page;
			} catch (Exception e) {
				throw new java.util.concurrent.CompletionException(e);
			}
		}, prefetchExecutor);
	}

	private static java.util.Map<Long, java.util.Set<Sha256Hash>> copyBeaconContext(
			java.util.Map<Long, java.util.Set<Sha256Hash>> source) {
		java.util.Map<Long, java.util.Set<Sha256Hash>> copy = new java.util.HashMap<>();
		if (source != null) {
			for (java.util.Map.Entry<Long, java.util.Set<Sha256Hash>> e : source.entrySet()) {
				if (e.getKey() != null && e.getValue() != null) {
					copy.put(e.getKey(), new java.util.HashSet<>(e.getValue()));
				}
			}
		}
		return copy;
	}

	/**
	 * FCX-3/H-6 (2026-12-17 review): one lying/silent sync peer must not block
	 * range sync. Try the preferred requester first, then every other known
	 * requester; an empty page for a non-empty requested range is treated as a
	 * failed attempt so a peer that returns nothing (or a pruned peer) cannot
	 * wedge the range. Only when every requester fails is the error surfaced.
	 */
	List<Block> fetchChainRangeWithFallback(long start, long end, String preferred)
			throws IOException, ProtocolException {
		return fetchChainRangeWithFallback(start, end, preferred, null);
	}

	List<Block> fetchChainRangeWithFallback(long start, long end, String preferred,
			BlockStoreInterface store) throws IOException, ProtocolException {
		return fetchChainRangeWithFallback(start, end, preferred, store, null);
	}

	List<Block> fetchChainRangeWithFallback(long start, long end, String preferred,
			BlockStoreInterface store,
			java.util.Map<Long, java.util.Set<Sha256Hash>> knownBeacons)
			throws IOException, ProtocolException {
		return fetchChainRangeWithFallbackValidated(start, end, preferred, store, knownBeacons).blocks;
	}

	private ValidatedPage fetchChainRangeWithFallbackValidated(long start, long end,
			String preferred, BlockStoreInterface store,
			java.util.Map<Long, java.util.Set<Sha256Hash>> knownBeacons)
			throws IOException, ProtocolException {
		List<String> candidates = new ArrayList<>();
		if (preferred != null && !preferred.trim().isEmpty()) {
			candidates.add(preferred);
		}
		try {
			if (requesterSeedDiscovery != null) {
				for (String peer : requesterSeedDiscovery.getRequesters()) {
					if (peer != null && !peer.trim().isEmpty() && !candidates.contains(peer)) {
						candidates.add(peer);
					}
				}
			}
		} catch (Exception e) {
			log.debug("requester list unavailable for sync fallback: {}", e.getMessage());
		}
		if (candidates.isEmpty()) {
			return new ValidatedPage(fetchChainRange(start, end, preferred), List.of());
		}
		IOException lastIo = null;
		ProtocolException lastProtocol = null;
		RuntimeException lastRuntime = null;
		RuntimeException lastDense = null;
		boolean sawInvalidPage = false;
		long now = System.currentTimeMillis();
		for (String candidate : candidates) {
			if (syncPeerFailures.shouldSkip(candidate, now)) {
				log.debug("skipping quarantined sync peer {} for range {}..{}", candidate, start, end);
				continue;
			}
			try {
				List<Block> page = fetchChainRange(start, end, candidate);
				// R4: validate the page's beacon subsequence (window + links)
				// before storing it. The page itself may contain genesis and
				// non-beacon blocks by contract; a stale/foreign beacon page must
				// not poison the sync or pass as progress.
				PageValidation validation = validateRangePage(page, start, end, store, knownBeacons);
				if (!page.isEmpty() && !validation.valid) {
					log.warn("sync peer {} returned an invalid page for range {}..{}; trying next peer",
							candidate, start, end);
					syncPeerFailures.recordFailure(candidate, now);
					sawInvalidPage = true;
					lastIo = new IOException("invalid sync page from " + candidate);
					continue;
				}
				if (!page.isEmpty() || start > end) {
					syncPeerFailures.recordSuccess(candidate);
					return new ValidatedPage(page,
							validation.valid ? validation.coveringRun : List.of());
				}
				syncPeerFailures.recordFailure(candidate, now);
				log.warn("sync peer {} returned an empty page for range {}..{}; trying next peer",
						candidate, start, end);
			} catch (IOException e) {
				syncPeerFailures.recordFailure(candidate, now);
				lastIo = e;
			} catch (ProtocolException e) {
				syncPeerFailures.recordFailure(candidate, now);
				lastProtocol = e;
			} catch (RuntimeException e) {
				if (e instanceof net.bigtai.server.data.TransientCheckException) {
					throw e;
				}
				// 2026-12-20 review item 14: OkHttp3Util turns a non-2xx response
				// and a server ERROR ENVELOPE into a RuntimeException. Catching
				// only IOException/ProtocolException let one peer's error reply
				// abort the whole fallback and skip quarantine, so range sync
				// stalled on the preferred peer. 2026-12-23 item 13: a dense
				// error also records the failure and tries the next peer first;
				// if every peer fails with dense, rethrow it so the caller can
				// halve the step / switch to cursor paging.
				if (isDensePageFailure(e)) {
					syncPeerFailures.recordFailure(candidate, now);
					lastDense = e;
					continue;
				}
				syncPeerFailures.recordFailure(candidate, now);
				lastRuntime = e;
			}
		}
		if (lastDense != null) {
			throw lastDense;
		}
		if (sawInvalidPage) {
			throw new InvalidSyncPageException(
					"no sync peer returned a locally anchored page for range " + start + ".." + end);
		}
		if (lastIo != null) {
			throw lastIo;
		}
		if (lastProtocol != null) {
			throw lastProtocol;
		}
		if (lastRuntime != null) {
			throw lastRuntime;
		}
		throw new IOException("no sync peer served range " + start + ".." + end);
	}

	/**
	 * R4 (2026-12-20 review item 4): validate the BEACON subsequence of a range
	 * page without rejecting honest pages.
	 *
	 * <p>{@code blocksFromChainLength} returns every block whose HEIGHT lies
	 * between the min and max height of rows whose chainlength is in the window.
	 * That includes sibling beacons at an in-window chainlength and older
	 * referenced blocks whose own chainlength is outside the window. The old
	 * rule required EVERY beacon to be inside the window and linked to the
	 * previous one in page order, so a page with a sibling or an older beacon
	 * was rejected; every honest peer was then quarantined and the node could
	 * not sync past that chainlength.
	 *
	 * <p>Accept the page when it contains a linked run of IN-WINDOW beacons that
	 * covers every distinct in-window chainlength present (one linked beacon per
	 * length), and ignore everything else — out-of-window beacons and
	 * non-beacons are re-validated when they connect. Multiple branches are
	 * allowed: the run may take any sibling at a length as long as the links
	 * hold. A page with no in-window beacon is not progress.
	 */
	static boolean isValidRangePage(List<Block> page, long start, long end) {
		return isValidRangePage(page, start, end, null);
	}

	/**
	 * Structural validation plus, when a local store is supplied, a link to
	 * the local confirmed reward chain: an in-window beacon must be a block the
	 * local chain already holds at its chainlength, or its reward parent must
	 * be the local block at the previous chainlength (genesis at chainlength 1
	 * only, and only against the confirmed genesis parent at position 0).
	 * This rejects a peer's isolated self-signed beacon inside the window,
	 * which otherwise earned success with no usable progress.
	 */
	static boolean isValidRangePage(List<Block> page, long start, long end,
			BlockStoreInterface store) {
		return isValidRangePage(page, start, end, store, null);
	}

	static boolean isValidRangePage(List<Block> page, long start, long end,
			BlockStoreInterface store,
			java.util.Map<Long, java.util.Set<Sha256Hash>> knownBeacons) {
		return validateRangePage(page, start, end, store, knownBeacons).valid;
	}

	private static PageValidation validateRangePage(List<Block> page, long start, long end,
			BlockStoreInterface store,
			java.util.Map<Long, java.util.Set<Sha256Hash>> knownBeacons) {
		if (page == null || page.isEmpty()) {
			return PageValidation.VALID_EMPTY;
		}
		// chainlength -> (block hash, previous reward hash)
		java.util.TreeMap<Long, List<Sha256Hash[]>> byLength = new java.util.TreeMap<>();
		for (Block block : page) {
			if (block == null) {
				return PageValidation.INVALID;
			}
			if (block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
				continue;
			}
			if (block.getTransactions() == null || block.getTransactions().isEmpty()) {
				return PageValidation.INVALID;
			}
			RewardInfo reward;
			try {
				reward = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
			} catch (Exception e) {
				return PageValidation.INVALID;
			}
			if (reward == null) {
				return PageValidation.INVALID;
			}
			long chainlength = reward.getChainlength();
			if (chainlength < start || chainlength > end) {
				continue; // sibling/older beacon pulled in by the height window
			}
			byLength.computeIfAbsent(chainlength, k -> new ArrayList<>())
					.add(new Sha256Hash[] { block.getHash(), reward.getPrevRewardHash() });
		}
		if (byLength.isEmpty()) {
			return PageValidation.INVALID; // a page with no in-window beacon is not progress
		}
		// Longest linked run over consecutive chainlengths. A run may restart at
		// any length (a sibling that does not link is simply not part of it).
		java.util.Map<Long, java.util.Map<Sha256Hash, PageLink>> runsByLength =
				new java.util.HashMap<>();
		java.util.Map<Sha256Hash, PageLink> previousLinks = null;
		Long previousLength = null;
		int best = 0;
		for (java.util.Map.Entry<Long, List<Sha256Hash[]>> entry : byLength.entrySet()) {
			boolean contiguous = previousLength != null && entry.getKey() == previousLength + 1;
			java.util.Map<Sha256Hash, PageLink> currentLinks = new java.util.HashMap<>();
			for (Sha256Hash[] link : entry.getValue()) {
				if (link == null || link[0] == null) {
					continue;
				}
				PageLink node = new PageLink(entry.getKey(), link[0], link[1]);
				if (contiguous && link[1] != null && previousLinks != null) {
					PageLink previous = previousLinks.get(link[1]);
					if (previous != null) {
						node.previous = previous;
						node.runLength = previous.runLength + 1;
					}
				}
				PageLink existing = currentLinks.get(node.hash);
				if (existing == null || node.runLength > existing.runLength) {
					currentLinks.put(node.hash, node);
				}
				best = Math.max(best, node.runLength);
			}
			runsByLength.put(entry.getKey(), currentLinks);
			previousLinks = currentLinks;
			previousLength = entry.getKey();
		}
		// One linked beacon per distinct in-window chainlength is the honest page.
		if (best < byLength.size()) {
			return PageValidation.INVALID;
		}
		if (store == null) {
			return PageValidation.VALID_NO_LOCAL_ANCHOR;
		}
		java.util.Map<Sha256Hash, PageLink> lastLinks = runsByLength.get(byLength.lastKey());
		List<List<PageLink>> candidates = new ArrayList<>();
		if (lastLinks != null) {
			for (PageLink runEnd : lastLinks.values()) {
				if (runEnd.runLength < byLength.size()) {
					continue;
				}
				List<PageLink> run = new ArrayList<>();
				for (PageLink cursor = runEnd; cursor != null; cursor = cursor.previous) {
					run.add(cursor);
				}
				java.util.Collections.reverse(run);
				if (run.size() == byLength.size()) {
					candidates.add(run);
				}
			}
		}
		candidates.sort(java.util.Comparator.comparing(run -> run.get(0).hash.toString()));
		for (List<PageLink> run : candidates) {
			if (coveringRunAnchoredToLocalChain(run, store, knownBeacons)) {
				return new PageValidation(true, run);
			}
		}
		return PageValidation.INVALID;
	}

	/** Every peer returned a page that failed local-chain anchor validation. */
	private static final class InvalidSyncPageException extends IOException {
		InvalidSyncPageException(String message) {
			super(message);
		}
	}

	/** Validation result plus the exact anchored covering run that justified it. */
	private static final class PageValidation {
		static final PageValidation INVALID = new PageValidation(false, List.of());
		static final PageValidation VALID_EMPTY = new PageValidation(true, List.of());
		static final PageValidation VALID_NO_LOCAL_ANCHOR = new PageValidation(true, List.of());
		final boolean valid;
		final List<PageLink> coveringRun;

		PageValidation(boolean valid, List<PageLink> coveringRun) {
			this.valid = valid;
			this.coveringRun = coveringRun;
		}
	}

	/** One validated page (or paged window), its covering run and the serving peer. */
	private static final class ValidatedPage {
		final List<Block> blocks;
		final List<PageLink> coveringRun;
		final String sourcePeer;

		ValidatedPage(List<Block> blocks, List<PageLink> coveringRun) {
			this(blocks, coveringRun, null);
		}

		ValidatedPage(List<Block> blocks, List<PageLink> coveringRun, String sourcePeer) {
			this.blocks = blocks;
			this.coveringRun = coveringRun == null ? List.of() : coveringRun;
			this.sourcePeer = sourcePeer;
		}
	}

	/** One beacon at an in-window chainlength and the best linked run ending at it. */
	private static final class PageLink {
		final long chainlength;
		final Sha256Hash hash;
		final Sha256Hash prevRewardHash;
		PageLink previous;
		int runLength = 1;

		PageLink(long chainlength, Sha256Hash hash, Sha256Hash prevRewardHash) {
			this.chainlength = chainlength;
			this.hash = hash;
			this.prevRewardHash = prevRewardHash;
		}
	}

	/**
	 * Record ONLY the beacons of the verified anchored covering run for later
	 * cursor pages. Extraneous in-window beacons from the same accepted page
	 * (siblings or forged runs outside the covering run) must never become
	 * valid anchors for a subsequent page.
	 */
	private static void rememberCoveringRunBeacons(List<PageLink> coveringRun,
			java.util.Map<Long, java.util.Set<Sha256Hash>> knownBeacons) {
		if (coveringRun == null || knownBeacons == null) {
			return;
		}
		for (PageLink link : coveringRun) {
			if (link == null || link.hash == null) {
				continue;
			}
			knownBeacons.computeIfAbsent(link.chainlength, k -> new java.util.HashSet<>())
					.add(link.hash);
		}
	}

	/**
	 * Only the specific linked run that establishes range coverage may anchor
	 * the page. A genuine local sibling elsewhere in the page (an unrelated,
	 * unlinked run) must not validate a forged self-signed covering run.
	 */
	private static boolean coveringRunAnchoredToLocalChain(
			List<PageLink> run,
			BlockStoreInterface store,
			java.util.Map<Long, java.util.Set<Sha256Hash>> knownBeacons) {
		try {
			PageLink first = run.get(0);
			long chainlength = first.chainlength;
			TXReward localAt = store.getRewardConfirmedAtHeight(chainlength);
			TXReward localPrev = chainlength > 0
					? store.getRewardConfirmedAtHeight(chainlength - 1) : null;
			java.util.Set<Sha256Hash> knownAt = knownBeacons != null
					? knownBeacons.get(chainlength) : null;
			java.util.Set<Sha256Hash> knownPrev = knownBeacons != null && chainlength > 0
					? knownBeacons.get(chainlength - 1) : null;
			// The run starts at an already-local/accepted beacon, or its first
			// parent is the local/accepted block immediately before the window.
			if (localAt != null && localAt.getBlockHash() != null
					&& localAt.getBlockHash().equals(first.hash)) {
				return true;
			}
			if (knownAt != null && knownAt.contains(first.hash)) {
				return true;
			}
			if (localPrev != null && localPrev.getBlockHash() != null
					&& localPrev.getBlockHash().equals(first.prevRewardHash)) {
				return true;
			}
			if (knownPrev != null && first.prevRewardHash != null
					&& knownPrev.contains(first.prevRewardHash)) {
				return true;
			}
			// A stale local branch can diverge below the page start while this
			// node already stores the peer's canonical blocks as unconfirmed
			// siblings. Walk the page's reward ancestry back (bounded) and
			// anchor only if it reaches a block on this node's confirmed chain
			// at the same chainlength, so fork sync can switch branches while
			// an unrelated or forged parent still does not anchor the run.
			if (chainlength > 1L && first.prevRewardHash != null) {
				Sha256Hash cursor = first.prevRewardHash;
				long length = chainlength - 1;
				for (int steps = 0; cursor != null && length >= 0 && steps < 1024;
						steps++, length--) {
					TXReward localAtLength = store.getRewardConfirmedAtHeight(length);
					if (localAtLength != null && localAtLength.getBlockHash() != null
							&& localAtLength.getBlockHash().equals(cursor)) {
						return true;
					}
					Sha256Hash parent = store.getRewardPrevBlockHash(cursor);
					if (parent == null || parent.equals(cursor)) {
						break;
					}
					cursor = parent;
				}
			}
			// A public genesis hash must not anchor an arbitrary in-window
			// chainlength. Genesis anchors only a chainlength-1 run, and only
			// when it is THIS node's confirmed genesis parent at position 0.
			if (chainlength == 1L && first.prevRewardHash != null
					&& localPrev != null && localPrev.getBlockHash() != null
					&& localPrev.getBlockHash().equals(first.prevRewardHash)) {
				Block parent = store.get(first.prevRewardHash);
				if (parent != null && parent.getBlockType() == BlockType.BLOCKTYPE_INITIAL
						&& parent.getHash().equals(localPrev.getBlockHash())) {
					return true;
				}
			}
		} catch (net.bigtai.server.data.TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			throw new net.bigtai.server.data.TransientCheckException(
					"sync page local-chain link is not decidable", e);
		}
		return false;
	}

	/**
	 * R4: the length the node should treat as the sync UPPER BOUND, resisting one
	 * inflated advertisement.
	 *
	 * <p>2026-12-20 review item 16: the caller only uses this to EXCLUDE peers
	 * above the value. Returning a low quorum therefore excluded honest peers
	 * one or two blocks ahead — two colluding low adverts beat the honest
	 * majority. Never exclude downward on a low advert:
	 * <ul>
	 * <li>No quorum: return the median only when the maximum is a clear outlier
	 * (more than twice the median), otherwise -1 (no filtering).</li>
	 * <li>Quorum equals the maximum: return it (everyone agrees).</li>
	 * <li>Quorum below the maximum: return the quorum ONLY when the maximum is a
	 * clear outlier above it; otherwise -1, so a peer one/two blocks ahead is
	 * followed by the normal fork-choice selection.</li>
	 * </ul>
	 * A claimed head is additionally required to carry a hash before it is
	 * admissible, and the caller excludes this node's own URL and dedups by
	 * host.
	 */
	static long supportedChainLength(List<Long> advertised) {
		if (advertised == null || advertised.size() < 2) {
			return -1L;
		}
		java.util.TreeMap<Long, Integer> counts = new java.util.TreeMap<>();
		for (Long length : advertised) {
			if (length != null && length >= 0) {
				counts.merge(length, 1, Integer::sum);
			}
		}
		if (counts.isEmpty()) {
			return -1L;
		}
		java.util.List<Long> sorted = new ArrayList<>(advertised);
		sorted.sort(Long::compareTo);
		long median = sorted.get((sorted.size() - 1) / 2);
		long max = sorted.get(sorted.size() - 1);
		long quorum = -1L;
		for (java.util.Map.Entry<Long, Integer> entry : counts.entrySet()) {
			if (entry.getValue() >= 2 && entry.getKey() > quorum) {
				quorum = entry.getKey();
			}
		}
		if (quorum < 0) {
			return max > median * 2 ? median : -1L;
		}
		if (quorum >= max) {
			return quorum;
		}
		// The quorum is below the maximum. Only an obviously inflated top value
		// may be excluded; a small spread stays unfiltered so honest peers ahead
		// are not excluded downward. 2026-12-21 item 25: a tiny quorum (e.g. two
		// peers at 0 while the rest are near N) must not cap the target at 0 —
		// that excluded every honest peer.
		if (quorum <= median / 2) {
			return -1L;
		}
		return max > quorum * 2 ? quorum : -1L;
	}

	/**
	 * Host part of a requester URL, used to dedup the same peer listed under
	 * several spellings. Falls back to the trimmed URL when it cannot be parsed.
	 */
	static String requesterHost(String url) {
		if (url == null) {
			return "";
		}
		String trimmed = url.trim();
		try {
			java.net.URI uri = java.net.URI.create(trimmed);
			String host = uri.getHost();
			return host == null || host.isEmpty() ? trimmed : host.toLowerCase(java.util.Locale.ROOT);
		} catch (Exception e) {
			return trimmed;
		}
	}

	/**
	 * Item 16 (2026-12-19 review): a dense window (more than the server's 2000
	 * block page cap) is rejected with an error envelope. Recognise it so the
	 * caller halves the step instead of retrying the same impossible page.
	 */
	static boolean isDensePageFailure(Throwable error) {
		Throwable cursor = error;
		for (int depth = 0; cursor != null && depth < 8; depth++) {
			// 2026-12-23 review item 13: typed. The message embeds the request
			// URL, so the old text match treated every error from the
			// chain-length endpoint as a dense page.
			if (cursor instanceof net.bigtai.exception.ServerErrorException
					&& ((net.bigtai.exception.ServerErrorException) cursor).getCode()
							== net.bigtai.response.ErrorResponse.DENSE_PAGE) {
				return true;
			}
			cursor = cursor.getCause();
		}
		return false;
	}

	/** 2026-12-22 item 11: the client's response cap, not a peer fault. */
	static boolean isResponseCapFailure(Throwable error) {
		Throwable cursor = error;
		for (int depth = 0; cursor != null && depth < 8; depth++) {
			// 2026-12-21 C2: typed. A peer error envelope whose message contains
			// "response from ... is too large" is a peer failure, not our local
			// page-size signal.
			if (cursor instanceof net.bigtai.exception.ResponseTooLargeException) {
				return true;
			}
			cursor = cursor.getCause();
		}
		return false;
	}

	/** Halve a sync step, never below one block. */
	static int halveSyncStep(int step) {
		return Math.max(1, step / 2);
	}

	/** Local LMD-GHOST subtree weight of a block, mirroring GhostService. */
	private long myForkChoiceWeight(Sha256Hash blockHash, BlockStoreInterface store) {
		net.bigtai.server.service.GhostService ghost = ghostServiceProvider.getIfAvailable();
		if (ghost == null) {
			return 0;
		}
		try {
			java.util.Map<Sha256Hash, Long> weights = ghost.getForkChoiceVotes();
			if (weights == null) {
				return 0;
			}
			java.util.Map<Sha256Hash, Long> memo = new java.util.HashMap<>();
			java.util.Set<Sha256Hash> inProgress = new java.util.HashSet<>();
			return subtreeWeightOf(blockHash, weights, memo, inProgress, store, 0);
		} catch (Exception e) {
			return 0;
		}
	}

 
	public static class SortbyBlock implements Comparator<Block> {

		public int compare(Block a, Block b) {
			return Long.compare(a.getHeight(), b.getHeight());
		}
	}

	public static class SortbyChain implements Comparator<TXReward> {
		// Used for sorting in ascending order of chain length
		public int compare(TXReward a, TXReward b) {
			return Long.compare(a.getChainLength(), b.getChainLength());
		}
	}

	private TXReward findSync(List<TXReward> remotes, List<TXReward> mylist) throws Exception {
		for (TXReward my : mylist) {
			TXReward f = findSync(remotes, my);
			if (f != null)
				return f;
		}
		return null;
	}

	private TXReward findSync(List<TXReward> remotes, TXReward my) throws Exception {
		for (TXReward b1 : remotes) {
			if (b1.getChainLength() == my.getChainLength() && !b1.getBlockHash().equals(my.getBlockHash())) {
				log.debug(" different chains remote " + b1 + " my " + my);
				return null;
			}
			if (b1.getBlockHash().equals(my.getBlockHash())) {
				return b1;
			}
		}
		return null;
	}

	public void cleanupChainBlockQueue(BlockStoreInterface blockStore) throws BlockStoreException {
		// FC-N5 (2026-12-15 review): the queue row may be the only copy of a
		// block. Archive its bytes before dropping it; a row whose archive fails
		// stays queued for the next pass.
		List<ChainBlockQueue> queued = blockStore.selectChainblockqueue(false, Integer.MAX_VALUE);
		for (ChainBlockQueue row : queued) {
			try {
				Sha256Hash hash = Sha256Hash.wrap(row.getHash());
				if (hash == null || !blockStore.existBlock(hash)) {
					blockStore.put(networkParameters.getDefaultSerializer().makeBlock(row.getBlock()));
				}
			} catch (Exception e) {
				log.warn("cleanup: cannot archive queued block {}; keeping the queue row: {}",
						row.getHash() == null ? "?" : net.bigtai.core.Utils.HEX.encode(row.getHash()),
						e.getMessage());
				continue;
			}
			blockStore.deleteChainBlockQueue(java.util.List.of(row));
		}
	}

	public void connectingOrphans(BlockStoreInterface blockStore) throws BlockStoreException {
		List<ChainBlockQueue> orphanBlocks = blockStore.selectChainblockqueue(true,
				serverConfiguration.getSyncblocks());
		TXReward maxConfirmedReward = cacheBlockService.getMaxConfirmedReward(blockStore);
		// Cutoff in CHAINLENGTH units: tryConnectingOrphans compares it against
		// Block.lastMiningRewardBlock (a reward chainlength, set from
		// RewardInfo.getChainlength). getCurrentCutoffHeight returns a block
		// HEIGHT, which runs ahead of chainlength under load — using it here
		// wrongfully pruned still-connectable orphans as "too old". Null (no
		// confirmed chain yet) disables staleness pruning for the pass.
		long cut = maxConfirmedReward == null ? 0
				: Math.max(0, maxConfirmedReward.getChainLength() - NetworkParameters.CHAINLENGTH_CUTOFF);
		if (orphanBlocks.size() > 0) {
			log.debug("Orphan  size = {}", orphanBlocks.size());
		}
		for (ChainBlockQueue orphanBlock : orphanBlocks) {
			try {
				blockStore.beginDatabaseBatchWrite();
				tryConnectingOrphans(orphanBlock, cut, blockStore);
				blockStore.commitDatabaseBatchWrite();
			} catch (Exception e) {
				blockStore.abortDatabaseBatchWrite();
				// PER-ORPHAN ISOLATION (attackvector §27/V63): one malformed /
				// poison queued block must NOT abort the whole reconnect pass.
				// Before this guard a single unparseable entry threw out of the
				// loop, every valid orphan behind it stayed queued forever, and
				// a node behind the poison stopped converging entirely (V63
				// confirmed live: stranded orphan + lagging node wedged until
				// DB wipe). The poison is logged loudly and left for the age
				// prune (2h) / its own retry — never fatal to the pass.
				log.warn("SECURITY/STABILITY: orphan {} failed reconnect — isolating and continuing "
						+ "(remaining {} in pass)", orphanBlock.getHash() != null
								? net.bigtai.core.Utils.HEX.encode(orphanBlock.getHash()).substring(0, 16)
								: "?", orphanBlocks.size() - (orphanBlocks.indexOf(orphanBlock) + 1), e);
			} finally {
				blockStore.defaultDatabaseBatchWrite();

			}
		}

	}

	/**
	 * For each block in ChainBlockQueue as orphan block, see if we can now fit it
	 * on top of the chain and if so, do so.
	 */
	private void tryConnectingOrphans(ChainBlockQueue orphanBlock, long cut, BlockStoreInterface store)
			throws VerificationException, BlockStoreException {
		// Look up the blocks previous.
		Block block = networkParameters.getDefaultSerializer().makeBlock(orphanBlock.getBlock());

		ServiceVerifyReward serviceVerifyReward = new ServiceVerifyReward(serverConfiguration, networkParameters,
				cacheBlockService, jsonmapper);
		serviceVerifyReward.setCasperServiceProvider(casperServiceProvider);

		// remove too old OrphanBlock and cutoff chain length
		if (System.currentTimeMillis() - orphanBlock.getInserttime() * 1000 > 2 * 60 * 60 * 1000
				|| block.getLastMiningRewardBlock() < cut) {
			log.info("deleteChainBlockQueue too old with cut {} ,   {}", cut, block.getHashAsString());
			List<ChainBlockQueue> l = new ArrayList<ChainBlockQueue>();
			l.add(orphanBlock);
			store.deleteChainBlockQueue(l);
			return;
		}

		Block prev = store.get(serviceVerifyReward.getRewardInfo(block).getPrevRewardHash());
		if (prev == null) {

			// This is still an unconnected/orphan block.
			// if (log.isDebugEnabled())
			// log.debug("Orphan block {} is not connectable right now",
			// orphanBlock.block.getHash());
			requestBlock(serviceVerifyReward.getRewardInfo(block).getPrevRewardHash(), store);
			log.info("syncBlockService orphan {}", block.getHashAsString());

		} else {
			// Otherwise we can connect it now.
			// False here ensures we don't recurse infinitely downwards when
			// connecting huge chains.
			log.info("Connected orphan {}", block.getHash());
			List<ChainBlockQueue> l = new ArrayList<ChainBlockQueue>();
			l.add(orphanBlock);
			store.deleteChainBlockQueue(l);
			blockgraph.addChain(block, store);
		}

	}

}
