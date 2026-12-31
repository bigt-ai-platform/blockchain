package net.bigtai.server.service;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluationDisplay;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.ProtocolException;
import net.bigtai.exception.VerificationException;
import net.bigtai.exception.VerificationException.UnsolidException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.GetBlockEvaluationsResponse;
import net.bigtai.response.GetBlockListResponse;
import net.bigtai.response.GetTXRewardListResponse;
import net.bigtai.response.GetTXRewardResponse;
import net.bigtai.server.config.ScheduleConfiguration;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.server.service.base.ServiceBaseConnect;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreService;
import net.bigtai.store.DurableAdmissionStore;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * <p>
 * Provides services for blocks.
 * </p>
 */
@Service
public class BlockService {

	@Autowired(required = false)
	protected net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry handlerRegistry;

	@Autowired
	protected StoreService storeService;

	@Autowired
	protected NetworkParameters networkParameters;
	@Autowired
	BlockStoreService blockgraph;

	/**
	 * Node-local observer of consumed Kafka block positions (R9). Optional so
	 * tests that drive offset gating directly do not need a Spring context.
	 */
	@Autowired(required = false)
	protected net.bigtai.store.KafkaFloorOffsetTracker kafkaFloorOffsetTracker;

	@Autowired
	protected ServerConfiguration serverConfiguration;

	@Autowired(required = false)
	protected ScheduleConfiguration scheduleConfiguration;

	@Autowired
	protected CacheBlockService cacheBlockService;
	@Autowired
	protected ObjectMapper jsonmapper;
	@Autowired
	protected MempoolService mempoolService;

	@Autowired
	protected org.springframework.beans.factory.ObjectProvider<net.bigtai.server.service.StakeService> stakeServiceProvider;

	// Resolved lazily to break any store/service cycles involving CasperService.
	@Autowired
	protected org.springframework.beans.factory.ObjectProvider<net.bigtai.server.service.CasperService> casperServiceProvider;

	private static final Logger logger = LoggerFactory.getLogger(BlockService.class);

	/** Public getAllConfirmedReward page bounds. */
	public static final int REWARD_PAGE_DEFAULT = 200;
	public static final int REWARD_PAGE_MAX = 1000;

	public Block getBlock(Sha256Hash blockhash, BlockStoreInterface store) throws BlockStoreException {
		ServiceBaseConnect serviceBase = new ServiceBaseConnect(serverConfiguration, networkParameters,
				cacheBlockService, jsonmapper, handlerRegistry);
		return serviceBase.getBlock(blockhash, store);
	}

	public BlockWrap getBlockWrap(Sha256Hash blockhash, BlockStoreInterface store) throws BlockStoreException {
		return new ServiceBaseConnect(serverConfiguration, networkParameters, cacheBlockService, jsonmapper,
				handlerRegistry)
				.getBlockWrap(blockhash, store);
	}

	public AbstractResponse searchBlock(Map<String, Object> request, BlockStoreInterface store)
			throws BlockStoreException {
		@SuppressWarnings("unchecked")
		List<String> address = (List<String>) request.get("address");
		String lastestAmount = request.get("lastestAmount") == null ? "0" : request.get("lastestAmount").toString();
		long height = request.get("height") == null ? 0L : Long.parseLong(request.get("height").toString());
		List<BlockEvaluationDisplay> evaluations = store.getSearchBlockEvaluations(address, lastestAmount, height,
				serverConfiguration.getMaxsearchblocks());
		return GetBlockEvaluationsResponse.create(evaluations);
	}

	public AbstractResponse searchBlockByBlockHashs(Map<String, Object> request, BlockStoreInterface store)
			throws BlockStoreException {
		@SuppressWarnings("unchecked")
		List<String> blockhashs = (List<String>) request.get("blockhashs");
		List<BlockEvaluationDisplay> evaluations = store.getSearchBlockEvaluationsByhashs(blockhashs);

		return GetBlockEvaluationsResponse.create(evaluations);
	}

	public void batchBlock(Block block, BlockStoreInterface store) throws BlockStoreException {
		// L0 validates + guards the block's transactions BEFORE creating the
		// batchblock row. The old order (insert then submit) left a row behind
		// when submit rejected a double-spend tx; the batch pipeline then
		// materialised a conflicting block whose spends deadlocked beacon
		// confirmation (a beacon referencing both the legit and the double-spend
		// block is rejected) and stalled the chain. Rejecting here keeps the
		// block from ever reaching the DAG.
		if (networkParameters != null && networkParameters.orderSettlementChain()) {
			boolean durableConsumer = scheduleConfiguration == null
					|| scheduleConfiguration.isBlockBatchService_active();
			boolean microConsumer = scheduleConfiguration != null && scheduleConfiguration.isMicroBatch_active();
			if (durableConsumer) {
				if (!(store instanceof DurableAdmissionStore durableStore)) {
					// Non-durable stores (L0) keep the historical admission
					// path exactly as before: validate, then persist the row,
					// with no publication claims or funding reservations.
					if (!mempoolService.validateForAdmission(block)) {
						return;
					}
					store.insertBatchBlock(block);
					return;
				}
				// Durable queue is the single authority. Validate first because
				// the persisted consumer skips full transactional validation on
				// the assumption the mempool did it, and reserve its funding
				// inputs in the same database transaction as the row so a
				// restart still rejects a conflicting spend.
				MempoolService.DurableAdmission admission =
						mempoolService.admitDurable(block, durableStore);
				if (admission == null) {
					return; // wholly duplicate submission
				}
				boolean started = false;
				boolean needsAbort = false;
				try {
					durableStore.beginDatabaseBatchWrite();
					started = true;
					needsAbort = true;
					boolean otherQueueOwns = false;
					boolean anyExistingDurable = false;
					boolean anyNewDurable = false;
					for (Transaction tx : block.getTransactions()) {
						net.bigtai.store.DurableAdmissionStore.ActionAdmissionClaim claim =
								MempoolService.claimAction(durableStore, tx.getHash(), "DURABLE");
						if ("DURABLE".equals(claim.owner()) || "PUBLISHED".equals(claim.owner())) {
							if (claim.newlyAcquired()) {
								anyNewDurable = true;
							} else {
								anyExistingDurable = true;
							}
							continue;
						}
						// A MICRO claim whose process died before publishing is
						// recoverable only after its lease expires.
						if ("MICRO".equals(claim.owner())
								&& durableStore.replaceActionAdmission(tx.getHash(), "MICRO", "DURABLE", 60_000L)) {
							anyNewDurable = true;
							continue;
						}
						otherQueueOwns = true;
						break;
					}
					if (otherQueueOwns) {
						throw new VerificationException.ConflictPossibleException(
								"durable submission overlaps a micro-batch action still owned by another queue");
					}
					if (anyExistingDurable) {
						if (anyNewDurable) {
							throw new VerificationException.ConflictPossibleException(
									"durable submission mixes already-queued and fresh transactions");
						}
						// The row and reservation were committed by an earlier
						// attempt; acknowledge without a second queue row/hash.
						return;
					}
					for (MempoolService.ReservedInput reserved : admission.inputs()) {
						if (!durableStore.claimTransactionOutputSpendPending(reserved.utxo(), reserved.txHash())) {
							throw new VerificationException.ConflictPossibleException(
									"durable admission lost the outpoint race: " + reserved.utxo().getTxHash()
											+ ":" + reserved.utxo().getIndex());
						}
					}
					durableStore.insertBatchBlock(block);
					durableStore.commitDatabaseBatchWrite();
					needsAbort = false;
				} catch (RuntimeException e) {
					throw e;
				} catch (BlockStoreException e) {
					throw e;
				} catch (Exception e) {
					throw new BlockStoreException(e);
				} finally {
					if (started && needsAbort) {
						try {
							durableStore.abortDatabaseBatchWrite();
						} catch (Exception abortFailure) {
							logger.warn("ORDER durable admission abort failed: {}", abortFailure.getMessage());
						}
					}
					try {
						durableStore.defaultDatabaseBatchWrite();
					} catch (Exception ignore) {
					}
				}
				mempoolService.recordDurableAdmission(admission);
				return;
			}
			if (microConsumer) {
				// No database batcher: the in-memory micro-batcher is the active
				// consumer, so this is its one authoritative queue.
				mempoolService.submit(block);
				return;
			}
			throw new net.bigtai.exception.VerificationException(
					"ORDER batchBlock rejected: no batch consumer is enabled");
		}
		// M8: exactly ONE consumer may drain this block's transactions. Both used
		// to be fed unconditionally, so on a node with the row batcher and the
		// in-memory micro batcher both enabled every transaction was drained
		// twice into twin blocks that spend the same inputs (one orphaned, its
		// transactions stuck BATCHED). Route by the configured consumer; the row
		// consumer is the historical default.
		boolean microOnly = scheduleConfiguration != null && scheduleConfiguration.isMicroBatch_active()
				&& !scheduleConfiguration.isBlockBatchService_active();
		if (microOnly) {
			mempoolService.submit(block);
			return;
		}
		store.insertBatchBlock(block);
	}

	public void batchBlockToMempool(Block block) {
		mempoolService.submit(block);
	}

	public void insertMyserverblocks(Sha256Hash prevhash, Sha256Hash hash, Long inserttime, BlockStoreInterface store)
			throws BlockStoreException {

		store.insertMyserverblocks(prevhash, hash, inserttime);
	}

	public boolean existMyserverblocks(Sha256Hash prevhash, BlockStoreInterface store) throws BlockStoreException {

		return store.existMyserverblocks(prevhash);
	}

	public void deleteMyserverblocks(Sha256Hash prevhash, BlockStoreInterface store) throws BlockStoreException {

		store.deleteMyserverblocks(prevhash);
	}

	public GetBlockListResponse blocksFromChainLength(Long start, Long end, BlockStoreInterface store)
			throws BlockStoreException {

		return GetBlockListResponse.create(store.blocksFromChainLength(start, end));
	}

	/**
	 * 2026-12-20 review item 17: paged form for a window denser than the server
	 * page cap. {@code afterHeight < 0} starts at the beginning.
	 */
	public GetBlockListResponse blocksFromChainLength(Long start, Long end, Long afterHeight, String afterHash,
			Integer limit, BlockStoreInterface store) throws BlockStoreException {

		return GetBlockListResponse.create(store.blocksFromChainLength(start, end,
				afterHeight == null ? -1L : afterHeight,
				afterHash == null || afterHash.isEmpty() ? null : net.bigtai.core.Utils.HEX.decode(afterHash),
				limit == null || limit <= 0 ? 2000 : limit));
	}

	/**
	 * Batch fetch: raw serialized blocks for the requested hashes, skipping
	 * unknown ones. Serves {@code requestMissingReferenced} so a lagging node
	 * pulls its missing DAG set in a handful of requests instead of one HTTP
	 * round-trip per hash.
	 *
	 * <p>
	 * Falls back to this node's pending-connect queue: a queued beacon's
	 * ONLY mesh-wide copy can live there (its block-table row appears when the
	 * queue entry finally connects). Without the fallback a peer holding the
	 * bytes answers 404-ish "absent", every requester marks the block permanently
	 * unservable, and all beacons referencing it defer forever.
	 */
	public GetBlockListResponse getBlocksByHashList(List<String> hashHexs, BlockStoreInterface store)
			throws BlockStoreException {
		List<byte[]> blocks = new ArrayList<>();
		if (hashHexs == null) {
			return GetBlockListResponse.create(blocks);
		}
		// 2026-12-22 review item 13: the hash list and the response are bounded.
		if (hashHexs.size() > 2000) {
			throw new BlockStoreException("too many block hashes requested: " + hashHexs.size());
		}
		long totalBytes = 0L;
		Set<Sha256Hash> absent = new HashSet<>();
		for (String hex : hashHexs) {
			Block block = getBlock(Sha256Hash.wrap(hex), store);
			if (block != null) {
				byte[] raw = block.bitcoinSerialize();
				totalBytes += raw.length;
				if (totalBytes > net.bigtai.store.DatabaseFullBlockStoreBase.MAX_PAGE_BYTES) {
					throw new BlockStoreException("block hash response exceeds the byte budget");
				}
				blocks.add(raw);
			} else {
				absent.add(Sha256Hash.wrap(hex));
			}
		}
		if (!absent.isEmpty()) {
			try {
				for (net.bigtai.server.data.ChainBlockQueue cb : store.selectChainblockqueue(false, 10_000)) {
					Sha256Hash queued = Sha256Hash.wrap(cb.getHash());
					if (absent.remove(queued)) {
						byte[] raw = cb.getBlock();
						totalBytes += raw.length;
						if (totalBytes > net.bigtai.store.DatabaseFullBlockStoreBase.MAX_PAGE_BYTES) {
							break; // 2026-12-23 item 15: byte accounting on the queue fallback too
						}
						blocks.add(raw);
						if (absent.isEmpty()) {
							break;
						}
					}
				}
			} catch (Exception e) {
				logger.debug("queue fallback in getBlocksByHashList failed: {}", e.getMessage());
			}
		}
		return GetBlockListResponse.create(blocks);
	}

	public GetBlockListResponse blocksFromNonChainHeigth(long cutoffHeight, long maxHeight, int limit,
			BlockStoreInterface store) throws BlockStoreException {

		// Serve from the REQUESTER's cutoff, not ours: a lagging node asks for
		// everything above its own confirmed tip. Math.max with this node's
		// head-derived cutoff excluded exactly the range the requester was
		// missing, making bulk repair impossible (it always returned 0 blocks
		// to any node behind the proposer). Paged by maxHeight/limit so one
		// response never overflows JSON string limits.
		return GetBlockListResponse.create(store.blocksFromNonChainHeigth(cutoffHeight, maxHeight, limit));
	}

	/**
	 * 2026-12-23 review item 23: cursor-paged form. {@code afterHeight < 0} starts
	 * before the first row; a non-empty {@code afterHash} continues inside a
	 * height with more blocks than the page limit.
	 */
	public GetBlockListResponse blocksFromNonChainHeigth(long cutoffHeight, long maxHeight,
			Long afterHeight, String afterHash, int limit, BlockStoreInterface store)
			throws BlockStoreException {
		long after = afterHeight == null
				? (cutoffHeight == Long.MIN_VALUE ? Long.MIN_VALUE : cutoffHeight - 1L)
				: afterHeight;
		byte[] hash = afterHash == null || afterHash.isEmpty()
				? null : net.bigtai.core.Utils.HEX.decode(afterHash);
		return GetBlockListResponse.create(
				store.blocksFromNonChainHeigth(cutoffHeight, maxHeight, after, hash, limit));
	}

	/*
	 * Block byte[] bytes
	 */
	public Optional<Block> addConnectedFromKafka(byte[] key, byte[] bytes) {
		return addConnectedFromKafka(key, bytes, -1, -1L);
	}

	/**
	 * R9 Kafka offset-aware ingress. When the node-local
	 * {@link net.bigtai.store.KafkaFloorOffsetMarker} is present and matches the
	 * persisted floor, offsets at or below the recorded floor offset are skipped
	 * (committed without storing) and offsets above it are processed normally.
	 * When the marker is absent, malformed, mismatched, unbound, or the caller
	 * supplies no partition/offset ({@code partition < 0}), behaviour falls back
	 * to the existing chainlength-based {@code KafkaFloorReplayGuard}.
	 */
	public Optional<Block> addConnectedFromKafka(byte[] key, byte[] bytes, int partition,
			long offset) {
		try {
			logger.debug("addConnectedFromKafka from sendkey:{}", Arrays.toString(key));
			if (bytes == null)
				return Optional.empty();
			Block block = networkParameters.getDefaultSerializer().makeBlock(bytes);
			// R9: observe the consumed position against its block chainlength so
			// a later floor completion can bind the deterministic offset mapping.
			net.bigtai.store.KafkaFloorOffsetTracker tracker = kafkaFloorOffsetTracker;
			if (tracker != null && partition >= 0 && offset >= 0L) {
				try {
					tracker.record(partition, offset, block.getLastMiningRewardBlock());
				} catch (Exception ignore) {
					// observation is best-effort node-local metadata
				}
			}
			// R9: a Kafka record below the persisted prune/snapshot floor is a
			// superseded replay. Treat it as delivered so the consumer commits
			// its offset instead of retrying a pruned block forever.
			BlockStoreInterface replayStore = null;
			try {
				replayStore = storeService.getStore();
				if (isPreFloorKafkaRecord(replayStore, block, partition, offset)) {
					logger.debug("addConnectedFromKafka skipping pre-floor block {} (chainlength {}, partition {}, offset {})",
							block.getHashAsString(), block.getLastMiningRewardBlock(), partition, offset);
					return Optional.of(block);
				}
			} catch (Exception ignore) {
				// never suppress on a transient store failure
			} finally {
				if (replayStore != null) {
					replayStore.close();
				}
			}
			Optional<Block> added = addConnectedBlock(block, true);
			if (added.isPresent())
				return added;
			// Echo of a block already stored via P2P or our own proposal: delivered, not
			// failed.
			BlockStoreInterface store = storeService.getStore();
			try {
				return store.existBlock(block.getHash()) ? Optional.of(block) : Optional.empty();
			} finally {
				store.close();
			}
		} catch (VerificationException e) {
			return Optional.empty();
		} catch (Exception e) {
			logger.debug("addConnectedFromKafka with sendkey:{}", Arrays.toString(key), e);
			return Optional.empty();
		}
	}

	/**
	 * Deterministic pre-floor suppression combining the explicit Kafka
	 * offset marker with the existing chainlength replay guard. The offset
	 * marker is authoritative only when it validates against the persisted
	 * {@code snapfloor/floor}; otherwise the chainlength guard is retained.
	 */
	static boolean isPreFloorKafkaRecord(BlockStoreInterface store, Block block,
			int partition, long offset) throws BlockStoreException {
		if (store == null || block == null) {
			return false;
		}
		long floor = net.bigtai.kafka.KafkaFloorReplayGuard.persistedFloor(store);
		net.bigtai.store.KafkaFloorOffsetMarker.Decision decision =
				net.bigtai.store.KafkaFloorOffsetMarker.decide(store, partition, offset);
		// Kafka offsets are arrival order, not chain order: a late or republished
		// old block can bind the floor to an offset ABOVE records of newer
		// blocks. Offset alone therefore never drops a record: suppression
		// requires the marker's partition binding (never an unbound partition)
		// and a strictly-below-floor block position. For a non-beacon container
		// lastMiningRewardBlock is its reward parent's chainlength, so equality
		// means it was built on the floor and must still be stored; a beacon at
		// the floor is the floor checkpoint itself. Unknown positions fall through.
		net.bigtai.store.KafkaFloorOffsetMarker.Marker marker = decision.marker();
		if (decision.direction() != net.bigtai.store.KafkaFloorOffsetMarker.Direction.FALLBACK_REPLAY_GUARD
				&& marker != null && marker.floorChainlength() > 0L
				&& partition >= 0 && marker.offsetFor(partition) != null) {
			long position = block.getLastMiningRewardBlock();
			if (position >= 0L && position < marker.floorChainlength()) {
				return true;
			}
		}
		if (net.bigtai.kafka.KafkaFloorReplayGuard.shouldSkip(block, floor)) {
			return true;
		}
		return false;
	}

	public Optional<Block> addConnectedFromGossip(Block block) {
		try {
			return addConnected(block.bitcoinSerialize(), true);
		} catch (Exception e) {
			logger.debug("addConnectedFromGossip error: {}", e.getMessage());
			return Optional.empty();
		}
	}

	/*
	 * Block byte[] bytes
	 */
	public Optional<Block> addConnected(byte[] bytes, boolean allowUnsolid)
			throws ProtocolException, BlockStoreException {
		if (bytes == null)
			return Optional.empty();
		Block makeBlock = networkParameters.getDefaultSerializer().makeBlock(bytes);
		logger.debug(" addConnected  Blockhash={} height ={}", makeBlock.getHashAsString(),
				makeBlock.getHeight());
		return addConnectedBlock(makeBlock, allowUnsolid);
	}

	/**
	 * Striped per-hash locks. The Kafka stream thread and the gossip HTTP
	 * executor deliver the SAME block within milliseconds of each other;
	 * without serialization both threads pass existBlock() and race through
	 * addBlock, where concurrent batch writes can roll back the winner's row.
	 * The block then exists on NO node while already-referenced beacons defer
	 * forever (observed as 'chain-connect deferred' storms and a chainlength
	 * frozen below the first Casper epoch boundary — hence zero finality).
	 */
	private static final int INGEST_STRIPES = 64;
	private static final Object[] INGEST_LOCKS = new Object[INGEST_STRIPES];
	static {
		for (int i = 0; i < INGEST_STRIPES; i++) {
			INGEST_LOCKS[i] = new Object();
		}
	}

	public Optional<Block> addConnectedBlock(Block block, boolean allowUnsolid) throws BlockStoreException {
		final Object stripe = INGEST_LOCKS[Math.floorMod(block.getHash().hashCode(), INGEST_STRIPES)];
		synchronized (stripe) {
			BlockStoreInterface store = storeService.getStore();
			try {
				if (BlockStoreService.isRejected(block, store)) {
					return Optional.empty();
				}
				if (!store.existBlock(block.getHash())) {
					try {
						if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
							logger.debug(" connected received chain block  {}", block.getLastMiningRewardBlock());
							// Record the beacon's slot sighting at INGEST: a second
							// different beacon for the same slot is proposal
							// equivocation — captured here as slashable evidence,
							// regardless of which fork later wins confirmation.
							net.bigtai.server.service.StakeService stake = stakeServiceProvider.getIfAvailable();
							if (stake != null) {
								stake.checkSlotSightingForEquivocation(block, store);
							}
						}
						blockgraph.addBlock(block, allowUnsolid, store);
						// removeBlockPrototype(block,store);
						return Optional.of(block);
					} catch (UnsolidException e) {
						return Optional.empty();
					} catch (Exception e) {
						// LOCAL-UTXO VERIFICATION IS NOT THE AUTHORITY OVER A
						// PARALLEL BEACON. A legitimate sibling whose inputs are
						// unknown or already spent on this node's branch fails
						// verifyTransactions at KAFKA/gossip ingest, and it used
						// to be dropped silently (debug log only) — repeating on
						// every re-delivery, so the block never confirmed here
						// while peers advanced (the 2026-10-03 ORDER rollout
						// stalls: only a restart replayed it through the sync
						// path). The sync ingest contract already queues
						// header-validated bytes and lets the connect pass
						// re-validate in context — apply the same rule here.
						// Junk still dies at addFromSync's header check or in
						// the connect pass.
						if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
							try {
								blockgraph.addFromSync(block, allowUnsolid, store);
								return Optional.of(block);
							} catch (Exception e2) {
								logger.debug(" cannot queue beacon for contextual validation: Blockhash={} {}",
										block.getHashAsString(), e2.getMessage());
								return Optional.empty();
							}
						}
						logger.debug(" cannot add block: Blockhash={} height ={} block: {}", block.getHashAsString(),
								block.getHeight(), block, e);
						return Optional.empty();
					}
				}
				// RE-DELIVERY OF A STORED BEACON THAT IS NOT IN THE REWARD CHAIN.
				// Its bytes are present (synced or archived) but GHOST and the
				// connect pass walk txreward rows: with no reward row and no
				// queue row the block is invisible and no path ever
				// re-requests it — the production stall that only a restart
				// healed. Re-queue header-validated bytes (idempotent:
				// duplicate queue inserts are ignored) and let the connect
				// pass rebuild the reward row.
				if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
					try {
						boolean inRewardChain = store.getRewardChainLength(block.getHash()) >= 0;
						if (!inRewardChain) {
							blockgraph.addFromSync(block, allowUnsolid, store);
						}
					} catch (Exception e) {
						logger.debug(" rowless beacon re-queue failed: Blockhash={} {}",
								block.getHashAsString(), e.getMessage());
					}
				} else {
					// RE-DELIVERY OF A STORED NON-CHAIN BLOCK THAT WAS DEFERRED.
					// The first delivery stored the bytes but left solid=0
					// because a predecessor was not solid yet; existing bytes
					// then made every later delivery look like an echo. Re-run
					// the connect check so the block can be promoted now that
					// the predecessor has arrived. solid=-1 (invalid, or parked
					// for conflict) is deliberately NOT retried here — that is
					// the bounded rehabilitation sweep's job.
					try {
						net.bigtai.core.BlockEvaluation evaluation = store
								.getBlockEvaluationsByhashs(block.getHash());
						if (evaluation != null && evaluation.getSolid() == 0) {
							blockgraph.addBlock(block, true, store);
						}
					} catch (Exception e) {
						logger.debug(" deferred block re-check failed: Blockhash={} {}",
								block.getHashAsString(), e.getMessage());
					}
				}
			} finally {
				store.close();
			}
		}
		return Optional.empty();
	}

	/*
	 * failed blocks without conflict for retry
	 */
	public AbstractResponse findRetryBlocks(Map<String, Object> request, BlockStoreInterface store)
			throws BlockStoreException {
		@SuppressWarnings("unchecked")
		List<String> address = (List<String>) request.get("address");
		String lastestAmount = request.get("lastestAmount") == null ? "0" : request.get("lastestAmount").toString();
		long height = request.get("height") == null ? 0L : Long.parseLong(request.get("height").toString());
		List<BlockEvaluationDisplay> evaluations = store.getSearchBlockEvaluations(address, lastestAmount, height,
				serverConfiguration.getMaxsearchblocks());
		return GetBlockEvaluationsResponse.create(evaluations);
	}

	public void checkBlockBeforeSave(Block block, BlockStoreInterface store) throws BlockStoreException {

		new ServiceBaseCheck(serverConfiguration, networkParameters, cacheBlockService, jsonmapper, handlerRegistry)
				.checkBlockBeforeSave(block, store);
	}

	public GetTXRewardResponse getMaxConfirmedReward(BlockStoreInterface store) throws BlockStoreException {

		GetTXRewardResponse response = GetTXRewardResponse.create(cacheBlockService.getMaxConfirmedReward(store));
		long pruned = net.bigtai.server.service.schedule.BlockPruneService.prunedChainLength(store);
		if (pruned > 1) {
			response.setPrunedChainLength(pruned);
		}
		// Advertise the local justified/finalized Casper checkpoints so a sync
		// peer can prefer the finality-compatible chain instead of blindly
		// downloading the longest one (which connectRewardBlock would refuse).
		net.bigtai.server.service.CasperService casper = casperServiceProvider.getIfAvailable();
		if (casper != null) {
			// Liveness-filtered: never advertise a justified block this node's
			// reward chain no longer contains (its epoch/hash would make peers
			// root fork choice on a dead branch).
			net.bigtai.server.service.CasperService.Checkpoint justified = casper.getJustifiedCheckpoint(store);
			if (justified != null) {
				response.setJustifiedBlockHash(justified.getBlockHash().toString());
				response.setJustifiedEpoch(justified.getEpoch());
			}
			net.bigtai.server.service.CasperService.Checkpoint finalized = casper.getLastFinalizedCheckpoint(store);
			if (finalized != null) {
				response.setFinalizedBlockHash(finalized.getBlockHash().toString());
				response.setFinalizedEpoch(finalized.getEpoch());
				try {
					response.setFinalizedChainLength(store.getRewardChainLength(finalized.getBlockHash()));
				} catch (Exception e) {
					logger.debug("finalized chainlength lookup failed: {}", e.getMessage());
				}
			}
		}
		return response;

	}

	public GetTXRewardListResponse getAllConfirmedReward(BlockStoreInterface store) throws BlockStoreException {

		return getAllConfirmedReward(store, 0, REWARD_PAGE_DEFAULT);
	}

	public GetTXRewardListResponse getAllConfirmedReward(BlockStoreInterface store, int offset, int count)
			throws BlockStoreException {
		int safeOffset = Math.max(0, offset);
		int safeCount = Math.max(1, Math.min(count, REWARD_PAGE_MAX));
		List<net.bigtai.core.TXReward> fetched = store.getAllConfirmedReward(safeOffset, safeCount + 1);
		boolean hasMore = fetched.size() > safeCount;
		List<net.bigtai.core.TXReward> page = hasMore ? fetched.subList(0, safeCount) : fetched;
		GetTXRewardListResponse response = GetTXRewardListResponse.create(page);
		response.setHasMore(hasMore);
		response.setNextOffset((long) safeOffset + page.size());
		return response;

	}
}
