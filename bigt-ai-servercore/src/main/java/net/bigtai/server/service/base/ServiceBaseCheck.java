package net.bigtai.server.service.base;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.ListIterator;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;

import jakarta.annotation.Nullable;

import net.bigtai.server.service.AttestationScheduleService;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.server.service.base.handler.TokenCreationPolicy;
import net.bigtai.server.service.base.handler.TokenCreationPolicyRegistry;
import net.bigtai.server.service.base.handler.VaultSpendPolicy;
import net.bigtai.server.service.base.handler.VaultSpendPolicyRegistry;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import net.bigtai.utils.Json;

import net.bigtai.core.Address;
import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.MultiSignAddress;
import net.bigtai.core.MultiSignBy;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.StakeRecord;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.core.Token;
import net.bigtai.core.SecurityProfile;
import net.bigtai.core.TokenInfo;
import net.bigtai.core.TokenType;
import net.bigtai.core.TXReward;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;
import net.bigtai.exception.VerificationException.ConflictPossibleException;
import net.bigtai.exception.VerificationException.GenesisBlockDisallowedException;
import net.bigtai.exception.VerificationException.IncorrectTransactionCountException;
import net.bigtai.exception.VerificationException.InsufficientSignaturesException;
import net.bigtai.exception.VerificationException.InvalidDependencyException;
import net.bigtai.exception.VerificationException.InvalidOrderException;
import net.bigtai.exception.VerificationException.InvalidSignatureException;
import net.bigtai.exception.VerificationException.InvalidTokenOutputException;
import net.bigtai.exception.VerificationException.InvalidTransactionDataException;
import net.bigtai.exception.VerificationException.InvalidTransactionException;
import net.bigtai.exception.VerificationException.MalformedTransactionDataException;
import net.bigtai.exception.VerificationException.MissingDependencyException;
import net.bigtai.exception.VerificationException.MissingSignatureException;
import net.bigtai.exception.VerificationException.MissingTransactionDataException;
import net.bigtai.exception.VerificationException.NotCoinbaseException;
import net.bigtai.exception.VerificationException.PreviousTokenDisallowsException;
import net.bigtai.exception.VerificationException.SigOpsException;
import net.bigtai.exception.VerificationException.TimeReversionException;
import net.bigtai.exception.VerificationException.TransactionOutputsDisallowedException;
import net.bigtai.exception.VerificationException.UnsolidException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.response.GetTXRewardListResponse;
import net.bigtai.response.GetTXRewardResponse;
import net.bigtai.response.MultiSignByRequest;
import net.bigtai.script.Script;
import net.bigtai.script.Script.VerifyFlag;
import net.bigtai.server.config.BurnedAddress;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.data.SolidityState.State;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.SnapshotCommitmentService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.ContextPropagatingThreadFactory;
import net.bigtai.utils.DomainValidator;

public class ServiceBaseCheck extends ServiceBaseConnect {

	public ServiceBaseCheck(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper) {
		super(serverConfiguration, networkParameters, cacheBlockService, jsonmapper);

	}

	public ServiceBaseCheck(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper,
			net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry sharedHandlerRegistry) {
		super(serverConfiguration, networkParameters, cacheBlockService, jsonmapper, sharedHandlerRegistry);
	}

	private static final Logger logger = LoggerFactory.getLogger(ServiceBaseCheck.class);

	// Deterministic per-beacon verification results: a connected beacon's
	// proposer signature / SlotData never change, and repeated connects
	// (queue retries, slot re-processing) re-ran expensive PQ checks every
	// time. Cache by block hash.
	private static final java.util.Map<Sha256Hash, Boolean> PROPOSER_SIG_CACHE =
			new java.util.concurrent.ConcurrentHashMap<>();
	private static final java.util.Map<Sha256Hash, Boolean> SLOTDATA_CACHE =
			new java.util.concurrent.ConcurrentHashMap<>();
	// Embedded-attestation verdicts, keyed by the SlotData message hash:
	// the attestation list is immutable inside a signed SlotData, so its
	// inclusion-integrity result never changes either.
	private static final java.util.Map<Sha256Hash, Boolean> EMBEDDED_ATT_CACHE =
			new java.util.concurrent.ConcurrentHashMap<>();

	@org.springframework.beans.factory.annotation.Autowired(required = false)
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

	// Bootstrap-window beacons whose verification failed: logged once per
	// block so a rejoining node's retry loop cannot spam the log.
	private static final java.util.Set<Sha256Hash> BOOTSTRAP_FAIL_LOGGED =
			java.util.concurrent.ConcurrentHashMap.newKeySet();

	// F-5: a verification verdict is a function of the block bytes, the CHAIN
	// STATE it was evaluated against, and the consensus parameters. Keying the
	// process-wide caches by the block hash alone let two stores/parameter sets
	// in one JVM reuse a verdict computed under different state or rules.
	/**
	 * Identity-keyed weak map key. {@link java.util.WeakHashMap} uses key
	 * equals/hashCode, and {@link NetworkParameters} equality is id-only, so
	 * two parameter instances with different consensus rules would collide.
	 * Store and parameter identity must use object identity.
	 */
	private static final class VerificationIdentityKey<T>
			extends java.lang.ref.WeakReference<T> {
		private final int hash;

		VerificationIdentityKey(T referent, java.lang.ref.ReferenceQueue<T> queue) {
			super(referent, queue);
			this.hash = System.identityHashCode(referent);
		}

		@Override
		public int hashCode() {
			return hash;
		}

		@Override
		public boolean equals(Object other) {
			if (this == other) {
				return true;
			}
			if (!(other instanceof VerificationIdentityKey<?> key)) {
				return false;
			}
			T referent = get();
			return referent != null && referent == key.get();
		}
	}

	private static final java.lang.ref.ReferenceQueue<Object> VERIFY_IDENTITY_QUEUE =
			new java.lang.ref.ReferenceQueue<>();
	private static final java.util.Map<VerificationIdentityKey<Object>, Long> VERIFY_STORE_IDS =
			new java.util.HashMap<>();
	private static final java.util.concurrent.atomic.AtomicLong NEXT_VERIFY_STORE_ID =
			new java.util.concurrent.atomic.AtomicLong();

	private static void expungeVerificationIdentityKeys() {
		VerificationIdentityKey<?> cleared;
		while ((cleared = (VerificationIdentityKey<?>) VERIFY_IDENTITY_QUEUE.poll()) != null) {
			VERIFY_STORE_IDS.remove(cleared);
		}
	}

	private static String verificationStoreIdentity(BlockStoreInterface store) {
		if (store == null) {
			return "no-store";
		}
		BlockStoreInterface raw = ReferenceVerdicts.rawStore(store);
		if (raw instanceof net.bigtai.store.DatabaseFullBlockStoreBase) {
			return "db:" + net.bigtai.server.service.CasperService.storeKey(raw);
		}
		synchronized (VERIFY_STORE_IDS) {
			expungeVerificationIdentityKeys();
			Long id = VERIFY_STORE_IDS.get(new VerificationIdentityKey<>(raw, null));
			if (id == null) {
				id = NEXT_VERIFY_STORE_ID.incrementAndGet();
				VERIFY_STORE_IDS.put(new VerificationIdentityKey<>(raw, VERIFY_IDENTITY_QUEUE),
						id);
			}
			return "obj:" + id;
		}
	}

	private static String verificationParamDigest(NetworkParameters params) {
		if (params == null) {
			return "no-params";
		}
		// Compute directly: identity-keying a cache would still have to avoid
		// NetworkParameters' id-only equals, and a stale/wrong digest here is a
		// cross-context verdict collision.
		return params.consensusDigestHex();
	}

	private Sha256Hash verificationCacheKey(Block block, BlockStoreInterface store) {
		Sha256Hash artifact = block.validationArtifactKey();
		return Sha256Hash.of((verificationStoreIdentity(store) + "|"
				+ verificationParamDigest(networkParameters) + "|" + artifact)
				.getBytes(java.nio.charset.StandardCharsets.UTF_8));
	}

	/**
	 * Clears the process-wide verification caches. Test isolation only: the
	 * caches are keyed by chain/store identity, parameters and block hash, but a
	 * deterministic test block can still carry a stale verdict into the next
	 * test method.
	 */
	public static void clearVerificationCaches() {
		PROPOSER_SIG_CACHE.clear();
		SLOTDATA_CACHE.clear();
		EMBEDDED_ATT_CACHE.clear();
		BOOTSTRAP_FAIL_LOGGED.clear();
		synchronized (VERIFY_STORE_IDS) {
			VERIFY_STORE_IDS.clear();
		}
		ServiceVerifyReward.clearBranchAwaiting();
		// Parsed instances outlive the store rows they were read from, so a
		// reset must drop them too — otherwise getBlock() keeps answering for
		// hashes whose bytes no longer exist and the sync walk sees a half
		// populated DAG.
		ServiceBaseConfirmation.clearParsedBlockCache();
	}

	private void logBootstrapFailure(Sha256Hash blockHash, long slot, String reason) {
		if (BOOTSTRAP_FAIL_LOGGED.add(blockHash)) {
			logger.warn("Bootstrap-window beacon verification failed (slot={}, block={}): {}"
					+ " — will retry while local state replays", slot, blockHash, reason);
		}
	}

	private static boolean cachedCheck(java.util.Map<Sha256Hash, Boolean> cache, Sha256Hash hash,
			java.util.function.BooleanSupplier verify) {
		return cachedCheck(cache, hash, verify, () -> true);
	}

	/**
	 * C-5: true when a failure is a store/read failure rather than a verdict.
	 * The predicates below return {@code boolean}, and the helpers they call
	 * have historically swallowed store exceptions; walking the cause chain
	 * keeps both the wrapped and the direct form retryable.
	 */
	/** 2026-12-21 item 2: the input's containing block is confirmed here. */
	public static boolean confirmedSourceMissing(TransactionOutPoint op, BlockStoreInterface store) {
		if (op == null || op.getBlockHash() == null || store == null) {
			return false;
		}
		// Confirmation is a canonical-chain fact (confirmed reward row or
		// confirming-beacon provenance), never the node-local blocks.confirmed
		// flag. Read failures defer as TransientCheckException inside the helper.
		return net.bigtai.server.service.CanonicalConfirmation
				.isBlockConfirmedOnCanonicalBranch(op.getBlockHash(), store);
	}

	private static boolean isTransientFailure(Throwable t) {
		// An explicit deterministic block-invalid verdict wins over any
		// wrapper in the cause chain, including a checked store wrapper.
		for (Throwable c = t; c != null; c = c.getCause()) {
			if (c instanceof BlockInvalidException) {
				return false;
			}
			if (c.getCause() == c) {
				break;
			}
		}
		for (Throwable c = t; c != null; c = c.getCause()) {
			if (c instanceof TransientCheckException
					|| c instanceof BlockStoreException
					|| c instanceof net.bigtai.core.PubkeyLookupException) {
				return true;
			}
			if (c.getCause() == c) {
				break;
			}
		}
		return false;
	}

	/**
	 * C2: {@code cachePositive} decides whether a POSITIVE result is stable
	 * enough to memoize. A beacon verdict computed from a missing reward parent
	 * or an EMPTY election set is not: the parent (and with it the election set)
	 * can arrive later, and a cached "valid" would then bypass the elected-
	 * proposer check forever. Negatives are never cached (they can still be
	 * transient while local state replays).
	 */
	private static boolean cachedCheck(java.util.Map<Sha256Hash, Boolean> cache, Sha256Hash hash,
			java.util.function.BooleanSupplier verify,
			java.util.function.BooleanSupplier cachePositive) {
		Boolean cached = cache.get(hash);
		if (cached != null) {
			return cached;
		}
		boolean ok = verify.getAsBoolean();
		if (cache.size() > 262144) {
			cache.clear();
		}
		// Cache POSITIVE verdicts only. A false is NOT deterministic on this
		// node: inside the bootstrap window the verdict consults the local
		// stake table, which fills progressively while chain data replays. A
		// cached false from such a transient moment poisons every retry of the
		// same beacon forever — observed as a rejoining node stuck at
		// chainlength 0 with "checkSolidity is failed: Invalid" on a block the
		// mesh had long confirmed. Re-running the check is the correct
		// behaviour; the prewarm still gets its full win from cached positives.
		if (ok && cachePositive.getAsBoolean()) {
			cache.put(hash, ok);
		}
		return ok;
	}

	/**
	 * C2: true when the beacon's elected-proposer decision is a chain fact right
	 * now: its reward parent is stored and the ancestry-derived election set is
	 * non-empty. Only such a verdict may be cached.
	 */
	private boolean electionDecidable(Block block, BlockStoreInterface store) {
		if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
			return true;
		}
		if (net.bigtai.server.service.SlotService.storedRewardParent(block, store) == null) {
			return false;
		}
		try {
			net.bigtai.core.SlotData sd = net.bigtai.core.SlotDataCodec.of(block);
			if (sd == null) {
				return false;
			}
			long laggedEpoch = networkParameters.getEpochForSlot(sd.getSlot()) - 2;
			return !validatorsForEpoch(laggedEpoch, sd.getSlot(), block, store).isEmpty();
		} catch (Exception e) {
			return false;
		}
	}

	// Bounded daemon pool for PARALLEL beacon-crypto pre-verification during
	// reorg backfill. The serial connect walk pays the proposer PQ verify plus
	// the embedded-attestation verifies PER beacon, so a long catch-up reorg takes
	// minutes; fanning the pure-crypto checks out across cores before the walk
	// turns that into batch-depth/parallelism.
	//
	// CORE == MAX on purpose. A ThreadPoolExecutor only grows past its core
	// size once the work queue is FULL, so the previous core=2 / queue=1024
	// shape ran a 1000-beacon window on ~2 threads while the rest of the CPU
	// sat idle — JFR attributed 87% of init-sync samples to this pool at only
	// ~2.2 cores of utilisation. With core == max every submitted beacon is
	// picked up by a worker immediately; the queue is only a safety bound.
	private static final int CRYPTO_PREWARM_WORKERS =
			Math.max(4, Runtime.getRuntime().availableProcessors() - 1);
	private static final java.util.concurrent.ThreadPoolExecutor CRYPTO_PREWARM_POOL =
			new java.util.concurrent.ThreadPoolExecutor(
					CRYPTO_PREWARM_WORKERS, CRYPTO_PREWARM_WORKERS,
					60L, java.util.concurrent.TimeUnit.SECONDS,
					new java.util.concurrent.LinkedBlockingQueue<>(4096),
					r -> {
						Thread t = new Thread(r, "beacon-crypto-prewarm");
						t.setDaemon(true);
						return t;
					},
					new java.util.concurrent.ThreadPoolExecutor.AbortPolicy());

	/**
	 * Pre-verify proposer signature + SlotData for a batch of beacons in
	 * parallel, warming {@link #PROPOSER_SIG_CACHE} / {@link #SLOTDATA_CACHE} so
	 * the subsequent serial connect walk ({@code handleNewBestChain}) finds
	 * every result memoized instead of grinding through PQ verifies per block.
	 *
	 * <p>Pure latency optimization: the checks are order-independent pure
	 * functions of (block bytes, validator-set rows), results identical to the
	 * serial path. Each worker borrows its OWN store connection from
	 * {@code workerStores} (JDBC connections are not thread-safe); callers open
	 * and close those stores around this call. When the queue saturates or the
	 * list is empty the remaining beacons simply verify on the serial path.
	 */
	public void prewarmBeaconCrypto(java.util.Collection<Block> blocks,
			java.util.List<BlockStoreInterface> workerStores) {
		if (blocks == null || blocks.isEmpty() || workerStores == null || workerStores.isEmpty()) {
			return;
		}
		final java.util.concurrent.BlockingQueue<BlockStoreInterface> storePool =
				new java.util.concurrent.LinkedBlockingQueue<>(workerStores);
		java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
		try {
			for (Block b : blocks) {
				if (b == null || b.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
					continue;
				}
				Sha256Hash preworKKey = verificationCacheKey(b, workerStores.get(0));
				if (PROPOSER_SIG_CACHE.containsKey(preworKKey)
						&& SLOTDATA_CACHE.containsKey(preworKKey)) {
					continue;
				}
				futures.add(CRYPTO_PREWARM_POOL.submit(() -> {
					final BlockStoreInterface s;
					try {
						s = storePool.poll(10, java.util.concurrent.TimeUnit.SECONDS);
					} catch (InterruptedException ie) {
						Thread.currentThread().interrupt();
						return;
					}
					if (s == null) {
						return; // all workers busy: serial path handles it
					}
					try {
						// C2: an out-of-order beacon (parent not stored yet) has no
						// chain-derived election set. Do not run the pre-check and,
						// above all, do not cache a verdict computed from it.
						if (net.bigtai.server.service.SlotService.storedRewardParent(b, s) == null) {
							return;
						}
						Sha256Hash cacheKey = verificationCacheKey(b, s);
						cachedCheck(PROPOSER_SIG_CACHE, cacheKey, () -> {
							try {
								return verifyProposerSignature(b, s);
							} catch (Exception e) {
								return false;
							}
						}, () -> electionDecidable(b, s));
						cachedCheck(SLOTDATA_CACHE, cacheKey, () -> {
							try {
								return verifyBeaconSlotData(b, s);
							} catch (Exception e) {
								return false;
							}
						}, () -> electionDecidable(b, s));
					} catch (Exception e) {
						logger.debug("crypto prewarm failed for {}: {}", b.getHash(), e.getMessage());
					} finally {
						storePool.add(s);
					}
				}));
			}
		} catch (java.util.concurrent.RejectedExecutionException e) {
			// queue saturated mid-batch: what was submitted still warms; the
			// rest verifies on the serial path
		}
		for (java.util.concurrent.Future<?> f : futures) {
			try {
				f.get(120, java.util.concurrent.TimeUnit.SECONDS);
			} catch (Exception e) {
				// partial warm is fine
			}
		}
	}

	private void checCoinbaseTransactionalSolidity(Block block, BlockStoreInterface store) throws BlockStoreException {
		// only reward block and contract can be set coinbase and check by caculation
		for (final Transaction tx : block.getTransactions()) {
			if (tx.isCoinBase() && (block.getBlockType() == BlockType.BLOCKTYPE_BEACON)) {
				throw new InvalidTransactionException("coinbase is not allowed ");
			}
		}

	}

	private SolidityState checkFullTransactionalSolidity(Block block, long height, boolean throwExceptions,
			BlockStoreInterface store) throws BlockStoreException {
		return checkFullTransactionalSolidity(block, height, throwExceptions, store, false);
	}

	private SolidityState checkFullTransactionalSolidity(Block block, long height, boolean throwExceptions,
			BlockStoreInterface store, boolean batch) throws BlockStoreException {

		// 2026-12-21 review item 15: bound the per-transaction bytes on EVERY
		// path (batch included). A single 20 MB tx makes each OP_CHECKSIG
		// re-serialize and double-hash the whole payload.
		for (Transaction sized : block.getTransactions()) {
			if (transactionTooLarge(sized)) {
				if (throwExceptions)
					throw new InvalidTransactionException(
							"transaction exceeds the consensus size limit: " + sized.getMessageSize());
				return SolidityState.getFailState();
			}
		}
		if (!validateFeeScheduleCaps(block, throwExceptions)) {
			return SolidityState.getFailState();
		}

		// C-5 (partial): batch blocks still take the producer shortcut for the
		// expensive UTXO/script pass (intra-batch ordering needs it), but they
		// are structurally validated and a coinbase outside TOKEN_CREATION tx 0
		// is rejected before the shortcut.
		if (batch) {
			checCoinbaseTransactionalSolidity(block, store);
			// C-5 (2026-12-22 review): the producer shortcut skips the UTXO pass,
			// so enforce the consensus byte and sigop ceilings here explicitly
			// (actual serialized bytes, not only the cached optimal estimate,
			// and the block's own sigops). A batch block must never be persisted
			// when peers would reject it as LargerThanMaxBlockSize/SigOpsException.
			long batchBytes = block.bitcoinSerialize().length;
			if (batchBytes > block.getBlockType().getMaxBlockSize()) {
				if (throwExceptions)
					throw new InvalidTransactionException(
							"batch block exceeds the consensus size limit: " + batchBytes);
				return SolidityState.getFailState();
			}
			long batchSigOps = 0L;
			for (Transaction tx : block.getTransactions()) {
				if (tx.isCoinBase() && !(block.getBlockType() == BlockType.BLOCKTYPE_TOKEN_CREATION
						&& block.getTransactions().get(0) == tx)) {
					if (throwExceptions)
						throw new InvalidTransactionException("coinbase is not allowed");
					return SolidityState.getFailState();
				}
				batchSigOps += tx.getSigOpCount();
				if (batchSigOps > NetworkParameters.MAX_BLOCK_SIGOPS) {
					if (throwExceptions)
						throw new InvalidTransactionException(
								"batch block exceeds the consensus sigop limit: " + batchSigOps);
					return SolidityState.getFailState();
				}
			}
			if (!enforceFeeScheduleBatchFees(block, store, throwExceptions)) {
				return SolidityState.getFailState();
			}
			block.verifyTransactions();
			// C2: a genesis bridge vault output may only be spent by the
			// authorized protocol path, even on the batch producer shortcut.
			enforceVaultSpendPolicy(block, block.getTransactions(), null, store);
			return SolidityState.getSuccessState();
		}

		checCoinbaseTransactionalSolidity(block, store);

		List<Transaction> transactions = block.getTransactions();

		// Cache: reuse UTXOs fetched in the first pass to avoid re-querying
		// the DB in the second pass. Keys are "blockHash:txHash:index".
		Map<String, UTXO> utxoCache = new HashMap<>();
		List<TransactionOutPoint> allInputTx = new ArrayList<>();
		java.util.Set<TransactionOutPoint> allInputTxSet = new java.util.HashSet<>();
		// Bonded stake outputs are unspendable until a withdrawal mechanism
		// exists; cache per-block so each input is checked once.
		java.util.Set<String> checkedBondedOutputs = new java.util.HashSet<>();
		// R-3 (2026-12-15 review): an undecidable slashing-refund release
		// epoch must not short-circuit the value-conservation and script
		// checks. Remember the deferral and answer it only after the spend
		// itself has been proved valid.
		SolidityState deferredRefundState = null;
		for (final Transaction tx : transactions) {
			if (!tx.isCoinBase()) {
				for (int index = 0; index < tx.getInputs().size(); index++) {
					TransactionInput in = tx.getInputs().get(index);
					if (!allInputTxSet.add(in.getOutpoint())) {
						throw new InvalidTransactionException(
								"input outputpoint is not unique " + in.getOutpoint().toString());
					}
					allInputTx.add(in.getOutpoint());
					String bondKey = in.getOutpoint().getBlockHash().toString()
							+ ":" + in.getOutpoint().getTxHash().toString();
					long inIndex = in.getOutpoint().getIndex();
					// C6: every bonded OUTPUT is guarded, not just the single row
					// the aggregate points at. Gated on the BOND's own STAKE block
					// (a function of the referenced outpoint, identical on every
					// node that can validate this spend), so pre-activation outputs
					// keep the legacy rule on replay.
					// H2: the guard is evaluated at THIS block's chain position,
					// never against the node's current stake table/tip. A bond
					// released at a later height is still guarded here.
					if (net.bigtai.server.service.StakeService.isGuardedBondOutputAtPosition(
							in.getOutpoint().getBlockHash(), in.getOutpoint().getTxHash(), inIndex, store,
							networkParameters.getSlotsPerEpoch(),
							net.bigtai.server.service.StakeService.evaluationEpoch(block, store,
									networkParameters.getSlotsPerEpoch()), block)) {
						throw new InvalidTransactionException(
								"Cannot spend a bonded stake output: " + bondKey + ":" + inIndex);
					}
					// L1 (2026-12-03 review): the slashing refund mint is not a
					// stake-bond row, so it needs its own CHAIN-derived lock.
					// The refund becomes spendable at the slashing container's
					// confirmation epoch + withdrawal delay — the same value
					// processWithdrawals uses — never at this node's live row.
					if (inIndex == net.bigtai.server.service.StakeService.SLASHING_REFUND_OUTPUT_INDEX
							&& checkedBondedOutputs.add(bondKey)) {
						Block slashing = store.get(in.getOutpoint().getBlockHash());
						// Only a SLASHING container's refund output is locked;
						// output index 1 of an ordinary transaction is just a
						// normal output.
						if (slashing != null
								&& slashing.getBlockType() == BlockType.BLOCKTYPE_SLASHING) {
							// VAL-7 (review 2026-12-05): the release epoch must be
							// the position where THIS spending block's ancestry
							// confirmed the container, not this node's
							// blocks.chainlength. A local re-reference could move
							// it and make the same spend valid on one node only.
							// The anchor is the spending block's parent BEACON (or
							// genesis), like evaluationChainlength. A non-beacon's
							// tx 0 is user data and must never name the branch.
							Block rewardParent = spendRewardAnchor(block, store);
							if (rewardParent == null) {
								deferredRefundState = SolidityState
										.fromMissingCalculation(block.getPrevBlockHash());
								continue;
							}
							long containerPosition = net.bigtai.server.service.StakeService
									.chainPositionOf(slashing, store);
							long confirmedChainlength = net.bigtai.server.service.base.SettlementReferences
									.confirmationChainlengthOnAncestry(slashing.getHash(),
											rewardParent.getHash(), containerPosition, store);
							if (confirmedChainlength < 0) {
								deferredRefundState = SolidityState
										.fromMissingCalculation(block.getPrevBlockHash());
								continue;
							}
							long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
							long releaseEpoch = net.bigtai.server.service.StakeService
									.slashingRefundReleaseEpoch(confirmedChainlength, slotsPerEpoch);
							if (releaseEpoch < 0) {
								// F2: this node has not confirmed the slashing
								// container yet. That is missing chain data, not
								// an invalid spend — defer instead of locking the
								// refund forever. R-3: defer only after the
								// spend's own value/script checks below.
								deferredRefundState = SolidityState
										.fromMissingCalculation(block.getPrevBlockHash());
								continue;
							}
							long spendEpoch = net.bigtai.server.service.StakeService.evaluationEpoch(block,
									store, slotsPerEpoch);
							if (spendEpoch < 0 || spendEpoch < releaseEpoch) {
								throw new InvalidTransactionException(
										"Cannot spend a slashing refund before its withdrawable epoch: "
												+ bondKey);
							}
						}
					}
				}
				if (checkBurnedFromAddress(tx, block.getLastMiningRewardBlock())) {
					throw new InvalidTransactionException("Burned Address");
				}
			}

		}
		// Batch-fetch every referenced input UTXO in a few round trips instead
		// of one query per input — a 5000-tx block would otherwise issue 5000
		// sequential reads and dominate the beacon-connect (confirm) path.
		java.util.Map<TransactionOutPoint, UTXO> batchFetched = store.getTransactionOutputs(allInputTx);
		long executedSigOps = 0L;
		for (TransactionOutPoint op : allInputTx) {
			UTXO prevOut = batchFetched.get(op);
			if (prevOut == null) {
				// 2026-12-21 review item 2 (verifier half): an output absent from
				// a block this node has CONFIRMED is a fabricated spend, not a
				// missing dependency. Deferring it let the proposer name the same
				// unvalidatable reference every slot and freeze the head.
				if (confirmedSourceMissing(op, store)) {
					if (throwExceptions)
						throw new InvalidTransactionException(
								"Input output is absent from confirmed block " + op.getBlockHash());
					return SolidityState.getFailState();
				}
				return SolidityState.from(op, true);
			}
			utxoCache.put(op.getBlockHash() + ":" + op.getTxHash() + ":" + op.getIndex(), prevOut);
			// 2026-12-21 review item 15: count the sigops actually EXECUTED in
			// the previous-output scripts, not only the block's own scripts.
			try {
				if (prevOut.getScript() != null) {
					executedSigOps += net.bigtai.script.Script.getSigOpCount(
							prevOut.getScript().getProgram());
				}
			} catch (Exception ignore) {
				// A malformed previous script fails its own spend; do not add cost.
			}
			if (executedSigOps > NetworkParameters.MAX_EXECUTED_SIGOPS) {
				if (throwExceptions)
					throw new InvalidTransactionException(
							"block exceeds the executed sigop limit: " + executedSigOps);
				return SolidityState.getFailState();
			}
		}
		// C2: reject a genesis-vault spend outside the module's authorized
		// protocol shape in EVERY block type. The module hook is a pure
		// function of the block, transaction, input and spent output.
		enforceVaultSpendPolicy(block, transactions, utxoCache, store);

		// Transaction validation
		try {
			LinkedList<UTXO> txOutsSpent = new LinkedList<UTXO>();
			long sigOps = 0;

			List<Future<VerificationException>> listScriptVerificationResults = new ArrayList<Future<VerificationException>>(
					block.getTransactions().size());

			for (Transaction tx : block.getTransactions()) {
				sigOps += tx.getSigOpCount();
			}
			// pro block check fee (legacy flat-fee path; the v1 fee schedule
			// below enforces every non-exempt transaction individually).
			boolean checkFee = false;
			// M7/V3 (2026-12-17 review): CROSSTANGLE is fee-exempt ONLY for a
			// protocol message: a block carrying exactly one verified LayerAnchor
			// (peg-in) or a bridge peg-out that spends a vault output. Anything
			// else is an ordinary value transfer and must pay the normal fee, or
			// it becomes free spam that fills beacon reference slots.
			boolean crosstangleFeeExempt = computeCrosstangleFeeExempt(block, store);
			if (block.getBlockType().equals(BlockType.BLOCKTYPE_BEACON)
					|| block.getBlockType().equals(BlockType.BLOCKTYPE_SLASHING)
					|| block.getBlockType().equals(BlockType.BLOCKTYPE_EXIT)
					|| crosstangleFeeExempt) {
				checkFee = true;
			}
			// Reward minting is ONLY valid in the first beacon of an epoch
			// (slot-in-epoch 0), so an arbitrary node cannot mint in any beacon.
			boolean beaconAtEpochStart = isBeaconAtEpochStart(block);
			net.bigtai.core.FeeSchedule feeSchedule = networkParameters != null
					&& networkParameters.isFeeScheduleActive() ? networkParameters.getFeeSchedule() : null;
			long feeSettlementChainlength = feeSchedule == null ? 0L
					: Math.max(0L, authoritativeChainlength(block, store));
			for (final Transaction tx : block.getTransactions()) {
				boolean isCoinBase = tx.isCoinBase();
				Map<String, Coin> valueIn = new HashMap<String, Coin>();
				Map<String, Coin> valueOut = new HashMap<String, Coin>();

				final List<Script> prevOutScripts = new LinkedList<Script>();
				final Set<VerifyFlag> verifyFlags = networkParameters.getTransactionVerificationFlags();
				if (!isCoinBase) {
					for (int index = 0; index < tx.getInputs().size(); index++) {
						TransactionInput in = tx.getInputs().get(index);
						String cacheKey = in.getOutpoint().getBlockHash() + ":"
								+ in.getOutpoint().getTxHash() + ":" + in.getOutpoint().getIndex();
						UTXO prevOut = utxoCache.get(cacheKey);
						if (prevOut == null) {
							throw new RuntimeException("Block attempts to spend a not yet existent output: "
									+ in.getOutpoint().toString());
						}

						if (valueIn.containsKey(Utils.HEX.encode(prevOut.getValue().getTokenid()))) {
							valueIn.put(Utils.HEX.encode(prevOut.getValue().getTokenid()), valueIn
									.get(Utils.HEX.encode(prevOut.getValue().getTokenid())).add(prevOut.getValue()));
						} else {
							valueIn.put(Utils.HEX.encode(prevOut.getValue().getTokenid()), prevOut.getValue());

						}
						if (verifyFlags.contains(VerifyFlag.P2SH)) {
							if (prevOut.getScript().isPayToScriptHash())
								sigOps += Script.getP2SHSigOpCount(in.getScriptBytes());
							if (sigOps > NetworkParameters.MAX_BLOCK_SIGOPS)
								throw new SigOpsException();
						}
						prevOutScripts.add(prevOut.getScript());
						txOutsSpent.add(prevOut);
					}
				}
				// Sha256Hash hash = tx.getHash();
				for (TransactionOutput out : tx.getOutputs()) {
					if (valueOut.containsKey(Utils.HEX.encode(out.getValue().getTokenid()))) {
						valueOut.put(Utils.HEX.encode(out.getValue().getTokenid()),
								valueOut.get(Utils.HEX.encode(out.getValue().getTokenid())).add(out.getValue()));
					} else {
						valueOut.put(Utils.HEX.encode(out.getValue().getTokenid()), out.getValue());
					}
				}
				if (!checkTxOutputSigns(valueOut))
					throw new InvalidTransactionException("Transaction output value negative");
				// Epoch-reward transactions in BEACON blocks are a protocol mint:
				// zero inputs, freshly created outputs (validated by
				// checkFullRewardSolidity). They are exempt from the
				// input/output-conservation and script checks ONLY in the first
				// beacon of an epoch; anywhere else a zero-input value tx is
				// rejected exactly like any other.
				//
				// CROSSTANGLE peg-ins are a protocol mint as well: a cross-chain
				// value message carries ZERO inputs and one freshly minted
				// wrapped-token output (IssueWrappedToken), authorised by the
				// cross-chain anchor verification in the bridge, not by UTXO
				// conservation. The generic conservation check cannot hold for
				// them, so without this exemption every peg-in is a fail state —
				// and because CROSSTANGLE fail states are hard-rejected
				// regardless of allowUnsolid, the cold-init-sync repair path
				// dropped each one. The block is referenced by every later
				// beacon, so the node then wedged with "dependency=absent-local"
				// at exactly the peg-in height (reproduced: social cold start
				// frozen at cl 2923 on the peg-in CROSSTANGLE block 3b93ec07).
				boolean crossChainMint = BlockType.BLOCKTYPE_CROSSTANGLE == block.getBlockType()
						&& !isCoinBase && tx.getInputs().isEmpty();
				boolean mintTx = (beaconAtEpochStart
						&& !isCoinBase && tx.getInputs().isEmpty()) || crossChainMint;
				if (isCoinBase) {
					// coinbaseValue = valueOut;
				} else if (!mintTx) {
					if (feeSchedule != null) {
						// Fee-market accounting only prices the BIG surplus; every
						// non-mint transaction still has to conserve each token
						// (including exempt protocol messages). Without this a
						// transaction could mint arbitrary token value while paying
						// its BIG fee.
						checkValueConservation(valueIn, valueOut);
						boolean exempt = net.bigtai.server.fee.FeeExemption.isProtocolExempt(
								block, tx, false, false, crosstangleFeeExempt);
						if (!exempt && !checkScheduledFee(block, tx, valueIn, valueOut,
								feeSchedule, feeSettlementChainlength, throwExceptions)) {
							return SolidityState.getFailState();
						}
					} else if (checkTxInputOutput(tx, valueIn, valueOut, block)) {
						checkFee = true;
					}
				}

				if (!isCoinBase && !mintTx) {
					FutureTask<VerificationException> future = new FutureTask<VerificationException>(
							new Verifier(tx, prevOutScripts, verifyFlags));
					scriptVerificationExecutor.execute(future);
					listScriptVerificationResults.add(future);
				}
			}
			// The block-level fee gate is skipped on fee-free chains (the
			// CHAIN parameter defaultFee=0, e.g. L1-SOCIAL). 2026-12-20 review
			// item 13: this read Coin.FEE_DEFAULT, which comes from the
			// node-local bigtangle.fee.default property — two nodes could
			// accept different blocks. The fee is a chain parameter now.
			long chainFee = networkParameters.getDefaultFee();
			if (feeSchedule == null && !checkFee && chainFee > 0)
				throw new VerificationException.NoFeeException(
						new Coin(chainFee, NetworkParameters.BIGT_AI_TOKENID).toString());

			for (Future<VerificationException> future : listScriptVerificationResults) {
					VerificationException e;
					try {
						e = future.get();
					} catch (InterruptedException thrownE) {
						throw new RuntimeException(thrownE);
					} catch (ExecutionException thrownE) {
						throw new VerificationException(
								"Bug in Script.correctlySpends, likely script malformed in some new and interesting way.",
								thrownE);
					}
					if (e != null)
						throw e;
				}
		} catch (VerificationException e) {
			if (throwExceptions) {
				logger.info("", e);
				throw e;
			}
			logger.trace("", e);
			return SolidityState.getFailState();
		}

		// R-3: the spend is valid; only now may an unreadable refund-release
		// epoch defer it. A value-creating or badly-signed spend already failed
		// above.
		if (deferredRefundState != null) {
			return deferredRefundState;
		}
		return SolidityState.getSuccessState();
	}

	/**
	 * C2: consults the chain-agnostic {@link VaultSpendPolicy} hooks for every
	 * non-coinbase input. A policy that recognizes the spent output must allow
	 * the spend; otherwise the block is deterministically invalid. When no
	 * module registers a vault policy this is a no-op.
	 */
	void enforceVaultSpendPolicy(Block block, List<Transaction> transactions,
			Map<String, UTXO> utxoCache, BlockStoreInterface store) throws BlockStoreException {
		List<VaultSpendPolicy> policies = VaultSpendPolicyRegistry.policies();
		if (policies == null || policies.isEmpty() || block == null || transactions == null) {
			return;
		}
		// A vault output is a bridge lock, not an ordinary payment. Creating
		// one outside a complete, valid lock (a plain transfer to the vault
		// script in any block type, a malformed PegInInfo, a beneficiary or an
		// amount the release path cannot represent) strands those funds
		// permanently, so it is rejected deterministically here.
		for (Transaction tx : transactions) {
			if (tx == null || tx.getOutputs() == null) {
				continue;
			}
			for (TransactionOutput out : tx.getOutputs()) {
				if (out == null) {
					continue;
				}
				boolean recognized = false;
				boolean allowed = false;
				for (VaultSpendPolicy policy : policies) {
					if (policy == null || !policy.isVaultOutput(out, networkParameters)) {
						continue;
					}
					recognized = true;
					if (policy.allowsVaultOutput(block, tx, out, networkParameters)) {
						allowed = true;
						break;
					}
				}
				if (recognized && !allowed) {
					throw new InvalidTransactionException(
							"genesis bridge vault output may only be created by a complete, valid "
									+ "PegInInfo lock: " + Utils.HEX.encode(out.getScriptBytes()));
				}
			}
		}
		for (Transaction tx : transactions) {
			if (tx == null || tx.isCoinBase() || tx.getInputs() == null) {
				continue;
			}
			for (TransactionInput in : tx.getInputs()) {
				if (in == null || in.getOutpoint() == null) {
					continue;
				}
				TransactionOutPoint outpoint = in.getOutpoint();
				UTXO prev = null;
				if (utxoCache != null) {
					prev = utxoCache.get(outpoint.getBlockHash() + ":" + outpoint.getTxHash()
							+ ":" + outpoint.getIndex());
				}
				if (prev == null && store != null) {
					prev = store.getTransactionOutput(outpoint.getBlockHash(),
							outpoint.getTxHash(), outpoint.getIndex());
				}
				if (prev == null) {
					continue;
				}
				boolean recognized = false;
				boolean allowed = false;
				for (VaultSpendPolicy policy : policies) {
					if (policy == null || !policy.isVaultOutput(prev, networkParameters)) {
						continue;
					}
					recognized = true;
					if (policy.allowsVaultSpend(block, tx, in, prev, networkParameters)) {
						allowed = true;
						break;
					}
				}
				if (recognized && !allowed) {
					throw new InvalidTransactionException(
							"genesis bridge vault output may only be spent by an authorized "
									+ "VaultReleaseInfo CROSSTANGLE transaction: "
									+ outpoint.toString());
				}
			}
		}
	}

	private Boolean checkBurnedFromAddress(final Transaction tx, Long chain) {
		String fromAddress = fromAddress(tx);
		return isBurnedAddress(fromAddress, chain == null ? 0L : chain);
	}

	/**
	 * True when {@code address} is a governance-locked ("burned") source address
	 * on this chain. Shared with mempool admission, which must apply the same
	 * rule the block check applies (M4) — otherwise a transaction from a burned
	 * address is admitted, batched, and rejected only when peers validate the
	 * block.
	 */
	public static boolean isBurnedAddress(String address, long chain) {
		if (address == null || address.isEmpty()) {
			return false;
		}
		for (BurnedAddress burned : BurnedAddress.init()) {
			if (burned.getLockaddress().equals(address) && chain >= burned.getChain()) {
				return true;
			}
		}
		return false;
	}

	private String fromAddress(final Transaction tx) {
		String fromAddress = "";
		for (TransactionInput t : tx.getInputs()) {
			try {
				if (t.getConnectedOutput().getScriptPubKey().isSentToAddress()) {
					fromAddress = t.getFromAddress().toBase58();
				} else {
					fromAddress =   Address.fromHash160(networkParameters,
							Utils.sha256hash160(t.getConnectedOutput().getScriptPubKey().getPubKey())).toBase58();

				}

				if (!fromAddress.equals(""))
					return fromAddress;
			} catch (Exception e) {
				return "";
			}
		}
		return fromAddress;

	}

	private boolean checkTxOutputSigns(Map<String, Coin> valueOut) {
		for (Map.Entry<String, Coin> entry : valueOut.entrySet()) {
			// System.out.println(entry.getKey() + "/" + entry.getValue());
			if (entry.getValue().signum() < 0) {
				return false;
			}
		}
		return true;
	}

	private boolean checkTxInputOutput(Transaction tx, Map<String, Coin> valueInput,
			Map<String, Coin> valueOut, Block block) {
		boolean checkFee = false;
		// C2: a bridge burn of native BIG destroys collateral, so the fee must
		// be paid ON TOP OF the burned amount (a separate BIG fee).
		java.math.BigInteger burnedBig = net.bigtai.server.service.BridgeBurnFeePolicyRegistry
				.burnedBigAmount(tx, networkParameters);
		java.math.BigInteger requiredFee = java.math.BigInteger
				.valueOf(networkParameters.getDefaultFee()).add(burnedBig);

		for (Map.Entry<String, Coin> entry : valueOut.entrySet()) {
			if (!valueInput.containsKey(entry.getKey())) {
				throw new InvalidTransactionException("Transaction input and output values do not match");
			} else {
				// add check fee
				if (entry.getValue().isBIG() && !checkFee) {
					java.math.BigInteger required = entry.getValue().getValue().add(requiredFee);
					if (valueInput.get(entry.getKey()).getValue().compareTo(required) >= 0) {
						checkFee = true;
					}
				}
				if (valueInput.get(entry.getKey()).compareTo(entry.getValue()) < 0) {
					throw new InvalidTransactionException("Transaction input and output values do not match");

				}
			}
		}
		// add check fee, no big in valueOut, but valueInput contain fee
		if (!checkFee) {
			if (valueOut.get(NetworkParameters.BIGT_AI_TOKENID_STRING) == null) {
				if (valueInput.get(NetworkParameters.BIGT_AI_TOKENID_STRING) != null && valueInput
						.get(NetworkParameters.BIGT_AI_TOKENID_STRING).getValue()
						.compareTo(requiredFee) >= 0) {
					checkFee = true;
				}
			}
		}
		return checkFee;
	}

	/**
	 * Per-token value conservation shared with memory-pool admission. BIG may
	 * carry a fee surplus (input >= output); a token with no input cannot appear
	 * in valueOut and no token output may exceed its inputs.
	 */
	private static void checkValueConservation(Map<String, Coin> valueInput,
			Map<String, Coin> valueOut) {
		for (Map.Entry<String, Coin> entry : valueOut.entrySet()) {
			Coin input = valueInput.get(entry.getKey());
			if (input == null || input.compareTo(entry.getValue()) < 0) {
				throw new InvalidTransactionException(
						"Transaction input and output values do not match");
			}
		}
	}

	/**
	 * The reward chainlength that binds a block's rules when it is already known
	 * locally; -1 means "not known yet" so handlers must defer
	 * the height-dependent decision instead of guessing from DAG height.
	 */
	private long authoritativeChainlength(Block block, BlockStoreInterface store) {
		if (referenceSlashAnchor != null) {
			// A referenced block is validated against the confirming beacon's
			// reward parent. Its confirming chainlength is that anchor's reward
			// position + 1, never this node's local BlockEvaluation row.
			long anchorChainlength = net.bigtai.server.service.CanonicalConfirmation
					.rewardChainlengthOf(referenceSlashAnchor, store);
			if (anchorChainlength >= 0) {
				return anchorChainlength + 1L;
			}
			throw new TransientCheckException(
					"reference-branch chainlength is not derivable at " + referenceSlashAnchor);
		}
		try {
			net.bigtai.core.BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(block.getHash());
			if (evaluation != null && evaluation.getChainlength() >= 0) {
				return evaluation.getChainlength();
			}
		} catch (Exception ignored) {
			// fall through: unknown
		}
		return -1L;
	}

	private SolidityState checkFullTypeSpecificSolidity(Block block, BlockWrap storedPrev, BlockWrap storedPrevBranch,
			long height, boolean throwExceptions, BlockStoreInterface store) throws BlockStoreException {
		// Layer strategy: if a handler is registered for this block type,
		// delegate the full solidity check to it. Otherwise fall through to the
		// in-class switch below (existing behaviour). See LAYERING-PLAN.md.
		if (handlerFor(block.getBlockType()).isPresent()) {
			SolidityContext ctx = SolidityContext.builder().block(block).store(store).height(height)
					.chainlength(authoritativeChainlength(block, store))
					.throwExceptions(throwExceptions).branchAnchor(referenceSlashAnchor)
					.base(this).build();
			return handlerFor(block.getBlockType()).get().checkFull(ctx);
		}
		switch (block.getBlockType()) {
		case BLOCKTYPE_CROSSTANGLE:
			break;
		case BLOCKTYPE_FILE:
			break;
		case BLOCKTYPE_GOVERNANCE:
			break;
		case BLOCKTYPE_INITIAL:
			break;
		case BLOCKTYPE_BEACON:
			// Check rewards are solid
			SolidityState rewardSolidityState = checkFullRewardSolidity(block, storedPrev, storedPrevBranch, height,
					throwExceptions, store);
			if (!(rewardSolidityState.getState() == State.Success)) {
				return rewardSolidityState;
			}

			break;
		case BLOCKTYPE_TOKEN_CREATION:
			// Check token issuances are solid
			SolidityState tokenSolidityState = checkFullTokenSolidity(block, height, throwExceptions, store);
			if (!(tokenSolidityState.getState() == State.Success)) {
				return tokenSolidityState;
			}

			break;
		case BLOCKTYPE_TRANSFER:
			break;
		case BLOCKTYPE_USERDATA:
			break;
		case BLOCKTYPE_STABLECOIN_POLICY:
			break;
		case BLOCKTYPE_STAKE: {
			SolidityState stakeState = checkStakeDepositSolidity(block, throwExceptions, store);
			if (!(stakeState.getState() == State.Success)) {
				return stakeState;
			}
			break;
		}
		case BLOCKTYPE_SLASHING: {
			SolidityState slashState = checkSlashingSolidity(block, throwExceptions, store);
			if (!(slashState.getState() == State.Success)) {
				return slashState;
			}
			break;
		}
		case BLOCKTYPE_EXIT: {
			SolidityState exitState = checkExitSolidity(block, throwExceptions, store);
			if (!(exitState.getState() == State.Success)) {
				return exitState;
			}
			break;
		}
		default:
			throw new RuntimeException("No Implementation");
		}

		return SolidityState.getSuccessState();
	}

	/**
	 * Validates a BLOCKTYPE_EXIT block: the first transaction must carry an
	 * authenticated exit request (a signature over the pubkey by that pubkey's
	 * key), proving the validator itself requested the exit.
	 */
	private SolidityState checkExitSolidity(Block block, boolean throwExceptions) throws BlockStoreException {
		return checkExitSolidity(block, throwExceptions, null);
	}

	private SolidityState checkExitSolidity(Block block, boolean throwExceptions, BlockStoreInterface store)
			throws BlockStoreException {
		if (block.getTransactions() == null || block.getTransactions().isEmpty()) {
			if (throwExceptions)
				throw new BlockInvalidException("EXIT block has no transactions");
			return SolidityState.getFailState();
		}
		Transaction tx = block.getTransactions().get(0);
		if (!net.bigtai.server.service.StakeService.EXIT_DATA_CLASS.equals(tx.getDataClassName())
				|| tx.getData() == null) {
			if (throwExceptions)
				throw new BlockInvalidException("EXIT block transaction is not an ExitRequest");
			return SolidityState.getFailState();
		}
		try {
			@SuppressWarnings("unchecked")
			Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
			String pubkeyHex = (String) data.get("pubkey");
			byte[] signature = net.bigtai.core.Utils.HEX.decode((String) data.get("signature"));
			Long nonce = data.get("nonce") != null
					? Long.parseLong(data.get("nonce").toString()) : null;
			if (pubkeyHex == null || signature == null || signature.length == 0 || nonce == null) {
				throw new BlockInvalidException("EXIT request is missing pubkey, signature or nonce");
			}
			// 2026-12-21 review item 33: a signed exit is unique. Without this a
			// replay inside the +/-1 nonce window was valid again; the ledger row
			// is written when the first exit applies and cleared on its revert.
			if (store != null && net.bigtai.server.service.StakeService.exitNonceUsedOnBranch(
					block, referenceBranchAnchor(block), pubkeyHex, nonce, store)) {
				throw new BlockInvalidException("EXIT request nonce was already used");
			}
			byte[] pubkey = net.bigtai.core.Utils.HEX.decode(pubkeyHex);
			PQKey signer = PQKey.fromPublicOnly(pubkey);
			Sha256Hash msg = Sha256Hash.of(
					net.bigtai.server.service.StakeService.buildExitMessage(pubkey, nonce, networkParameters));
			if (!PQScriptUtils.verifyPQ(signer.getPublicKeyBytes(), signature, msg)) {
				throw new BlockInvalidException("EXIT request signature is invalid");
			}
			// The nonce is bound to the block's own chain position: the parent
			// beacon's chainlength. This is fixed for the block (deterministic
			// on revalidation) and NOT submitter-choosable — the parent MUST be
			// a BEACON, otherwise the exit cannot be validated and is rejected.
			// The formal path (no store) skips the window.
			if (store != null) {
				// L1 (2026-12-03 review): evaluate eligibility on the block's
				// PARENT ancestry, never against this node's live stake row.
				// A node that has already applied a later exit/slash/top-up must
				// still accept the historical EXIT the mesh confirmed.
				Block parent = store.get(block.getPrevBlockHash());
				if (parent == null) {
					return SolidityState.fromPrevReward(block.getPrevBlockHash(), true);
				}
				// The parent MUST be a beacon (or genesis at chain position 0),
				// so a submitter cannot point at an arbitrary block to escape
				// the nonce window.
				if (parent.getBlockType() != BlockType.BLOCKTYPE_BEACON
						&& parent.getBlockType() != BlockType.BLOCKTYPE_INITIAL) {
					throw new BlockInvalidException("EXIT block parent is not a beacon");
				}
				long evalChainlength = net.bigtai.server.service.StakeService.evaluationChainlength(block,
						store);
				long evalEpoch = evalChainlength >= 0
						? evalChainlength / Math.max(1, networkParameters.getSlotsPerEpoch())
						: 0L;
				boolean hasDeposit = false;
				java.util.List<net.bigtai.core.StakeRecord> active = store
						.getActiveStakeDepositsOnAncestry(evalEpoch, parent.getHash());
				if (active != null) {
					for (net.bigtai.core.StakeRecord r : active) {
						if (r != null && java.util.Arrays.equals(r.getPubkey(), pubkey)) {
							hasDeposit = true;
							break;
						}
					}
				}
				if (!hasDeposit) {
					throw new BlockInvalidException("EXIT request has no active, exit-eligible deposit");
				}
				// C9: evaluate "slashed" at the block's PARENT, not now.
				if (net.bigtai.server.service.StakeService.isSlashedOnAncestry(pubkey,
						parent.getHash(), evalChainlength, store)) {
					throw new BlockInvalidException("EXIT request has no active, exit-eligible deposit");
				}
				long expectedNonce = 0;
				if (parent.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
					try {
						RewardInfo pri = new RewardInfo().parseChecked(parent.getTransactions().get(0).getData());
						expectedNonce = pri.getChainlength();
					} catch (Exception e) {
						return SolidityState.fromPrevReward(block.getPrevBlockHash(), true);
					}
				}
				if (Math.abs(nonce - expectedNonce) > 1) {
					throw new BlockInvalidException("EXIT request nonce is stale");
				}
			}
		} catch (BlockStoreException e) {
			// A plain store read failure is missing chain state, not a verdict.
			// Only an explicit BlockInvalidException is a deterministic invalid.
			if (isTransientFailure(e)) {
				return SolidityState.fromPrevReward(block.getPrevBlockHash(), true);
			}
			if (throwExceptions)
				throw e;
			return SolidityState.getFailState();
		} catch (Exception e) {
			// 2026-12-21 review item 22: a store read failure is missing chain
			// state, not a permanent Invalid verdict (which made this node alone
			// reject the beacon).
			if (isTransientFailure(e)) {
				return SolidityState.fromPrevReward(block.getPrevBlockHash(), true);
			}
			if (throwExceptions)
				throw new BlockInvalidException("EXIT request data is malformed", e);
			return SolidityState.getFailState();
		}
		return SolidityState.getSuccessState();
	}

	/**
	 * Confirming-beacon branch anchor scoped to this validation instance. It
	 * is never shared through a thread-local: each verification call creates
	 * its own checker instance with the branch fixed explicitly.
	 */
	private Sha256Hash referenceSlashAnchor;

	public ServiceBaseCheck withReferenceSlashAnchor(Sha256Hash anchor) {
		this.referenceSlashAnchor = anchor;
		return this;
	}

	/**
	 * Branch ancestry a referenced block's validity is judged against: the
	 * confirming beacon's reward parent when it is known (the state the beacon
	 * settles against), otherwise the candidate's own DAG parent for standalone
	 * / legacy validation. Using a candidate-chosen parent during reference
	 * validation let a replay point at an older beacon that predates the fact
	 * it is supposed to conflict with.
	 */
	private Sha256Hash referenceBranchAnchor(Block block) {
		return referenceSlashAnchor != null ? referenceSlashAnchor
				: (block == null ? null : block.getPrevBlockHash());
	}

	/**
	 * Validates a BLOCKTYPE_SLASHING block: the first transaction must carry two
	 * authenticated attestations from the SAME validator that form a slashable
	 * pattern (double vote or surround vote). This makes slashing a consensus
	 * decision rather than a locally-observed mutation.
	 */
	private SolidityState checkSlashingSolidity(Block block, boolean throwExceptions)
			throws BlockStoreException {
		return checkSlashingSolidity(block, throwExceptions, null);
	}

	private boolean attestationPairAuthentic(AttestationData first, AttestationData second,
			BlockStoreInterface store) {
		if (first == null || second == null) {
			return false;
		}
		if (store == null) {
			// Storeless standalone validation has no chain anchor from which to
			// rebuild the frozen active set; production validation always
			// supplies the store and therefore takes the balanced-schedule path.
			return first.authentic(networkParameters) && second.authentic(networkParameters);
		}
		try {
			AttestationScheduleService.View firstView =
					AttestationScheduleService.forVote(first, store, networkParameters);
			AttestationScheduleService.View secondView =
					AttestationScheduleService.forVote(second, store, networkParameters);
			if (firstView.validators().isEmpty() || secondView.validators().isEmpty()
					|| firstView.assignedSlot(first.getValidatorPubkey()) < 0
					|| secondView.assignedSlot(second.getValidatorPubkey()) < 0) {
				// No election set on this node/branch yet: the slashing
				// applicability check later in the pipeline owns the deferral.
				return first.authentic(networkParameters) && second.authentic(networkParameters);
			}
			return firstView.authentic(first, networkParameters)
					&& secondView.authentic(second, networkParameters);
		} catch (TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			return false;
		}
	}

	private SolidityState checkSlashingSolidity(Block block, boolean throwExceptions, BlockStoreInterface store)
			throws BlockStoreException {
		if (block.getTransactions() == null || block.getTransactions().isEmpty()) {
			if (throwExceptions)
				throw new BlockInvalidException("SLASHING block has no transactions");
			return SolidityState.getFailState();
		}
		Transaction tx = block.getTransactions().get(0);
		if (!net.bigtai.server.service.StakeService.SLASHING_DATA_CLASS.equals(tx.getDataClassName())
				|| tx.getData() == null) {
			if (throwExceptions)
				throw new BlockInvalidException("SLASHING block transaction is not a SlashingProof");
			return SolidityState.getFailState();
		}
		try {
			@SuppressWarnings("unchecked")
			Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
			if (data.get("bridgeSigning1") != null) {
				// F5 (2026-12-26 review): bridge sidecar commitments only exist
				// on a light-client chain. On any other chain the evidence is
				// deterministically invalid, never an indefinite deferral on a
				// legitimately absent validator-set commitment.
				if (networkParameters == null
						|| !networkParameters.isBridgeLightClientEnabled()) {
					throw new BlockInvalidException(
							"SLASHING bridge sidecar proof is not applicable on a non-light-client chain");
				}
				net.bigtai.core.BridgeSigningRecord record1 =
						net.bigtai.server.service.SlashingService
								.parseBridgeSigningRecord(data.get("bridgeSigning1"));
				if (record1 == null) {
					throw new BlockInvalidException("SLASHING bridge proof malformed");
				}
				if (data.get("bridgeSigning2") != null) {
					net.bigtai.core.BridgeSigningRecord record2 =
							net.bigtai.server.service.SlashingService
									.parseBridgeSigningRecord(data.get("bridgeSigning2"));
					if (!net.bigtai.server.service.SlashingService.isSlashableBridgeSidecar(
							record1, record2, store, networkParameters)) {
						throw new BlockInvalidException(
								"SLASHING bridge proof is not a conflicting valid signature pair");
					}
				} else {
					// R5 (review fix): finality is the BRANCH's finalized
					// epoch, never the epoch claimed by the evidence. A
					// single record for a competing checkpoint is an honest
					// losing-fork vote; only a self-contradictory record for
					// the exact canonical finalized boundary is slashable.
					if (store == null) {
						return SolidityState.fromPrevReward(block.getPrevBlockHash(), true);
					}
					// 2026-12-26 review: predicate 2 is evaluated at the
					// SLASHING block's own chain position. The confirming
					// beacon's later reward parent must never turn a block that
					// was invalid standalone into a valid slash (or vice versa).
					net.bigtai.server.service.CasperService.ChainFinalityAnchor branchFinality =
							net.bigtai.server.service.SlashingService.finalizedAnchorForSlashingBlock(
									block, store, networkParameters);
					if (!net.bigtai.server.service.SlashingService
							.contradictsFinalizedCheckpoint(record1, branchFinality,
									store, networkParameters)) {
						throw new BlockInvalidException(
								"SLASHING bridge proof does not contradict the canonical "
										+ "finalized checkpoint");
					}
				}
				if (store != null) {
					// F3 (2026-12-26 review): the offence epoch is the record's
					// TARGET epoch, a deterministic chain position, not the
					// record-supplied source epoch a signer could pick.
					long offenceTarget = record1.getEpoch();
					if (offenceTarget <= 0) {
						throw new BlockInvalidException(
								"SLASHING bridge proof has no target epoch");
					}
					try {
						// Same fixed own-position anchor as predicate 2 above.
						Sha256Hash slashAnchor =
								net.bigtai.server.service.SlashingService
										.slashingBlockBranchAnchor(block, store);
						if (!slashAppliesToActiveValidator(store, slashAnchor,
								record1.signerPubkeyBytes(), offenceTarget)) {
							throw new BlockInvalidException(
									"SLASHING bridge proof does not apply to an active validator "
											+ "at that epoch");
						}
					} catch (net.bigtai.server.data.TransientCheckException e) {
						return SolidityState.fromPrevReward(block.getPrevBlockHash(), true);
					}
				}
			} else if (Boolean.TRUE.equals(data.get("proposal"))) {
				// Proposal equivocation: two different signed BEACONS for the
				// same slot, both authentic under the elected proposer's key.
				// C-9: the signature covers the whole-beacon commitment, so the
				// two full beacons are the evidence.
				net.bigtai.core.Block b1 = net.bigtai.server.service.StakeService
						.parseEvidenceBeacon(data.get("beacon1"), networkParameters);
				net.bigtai.core.Block b2 = net.bigtai.server.service.StakeService
						.parseEvidenceBeacon(data.get("beacon2"), networkParameters);
				net.bigtai.core.SlotData sd1 = net.bigtai.server.service.StakeService.slotDataOfBeacon(b1);
				net.bigtai.core.SlotData sd2 = net.bigtai.server.service.StakeService.slotDataOfBeacon(b2);
				if (sd1 == null || sd2 == null || sd1.getSlot() != sd2.getSlot()) {
					throw new BlockInvalidException("SLASHING proposal proof malformed");
				}
				if (store != null) {
					// C9 (SLASHING): the elected proposer is read from the chain's
					// snapshot, never from the node's live validator set. A missing
					// snapshot DEFERS (retryable) — rejecting would make the verdict
					// depend on whether this node has frozen that epoch yet.
					if (!net.bigtai.server.service.StakeService.hasEvidenceSnapshot(block, sd1.getSlot(), store,
							networkParameters.getSlotsPerEpoch())) {
						return SolidityState.fromPrevReward(block.getPrevBlockHash(), true);
					}
					byte[] proposer = net.bigtai.server.service.StakeService
							.expectedProposerPubkeyForEvidence(block, sd1.getSlot(), store,
									networkParameters.getSlotsPerEpoch());
					if (proposer == null || !net.bigtai.server.service.StakeService
							.isProposalEquivocation(b1, b2, proposer)) {
						throw new BlockInvalidException("SLASHING proposal proof is not an authenticated equivocation");
					}
				}
			} else {
			AttestationData att1 = Json.jsonmapper().convertValue(data.get("attestation1"), AttestationData.class);
			AttestationData att2 = Json.jsonmapper().convertValue(data.get("attestation2"), AttestationData.class);
			if (att1 == null || att2 == null || att1.getValidatorPubkey() == null
					|| !java.util.Arrays.equals(att1.getValidatorPubkey(), att2.getValidatorPubkey())) {
				throw new BlockInvalidException("SLASHING proof must contain two attestations from the same validator");
			}
			// Both attestations must be AUTHENTICATED, otherwise anyone could
			// forge two unsigned attestations with a victim's pubkey and slash
			// the victim on every node.
			if (!attestationPairAuthentic(att1, att2, store)) {
				throw new BlockInvalidException("SLASHING proof attestations are not authenticated");
			}
			// K1 (2026-12-04 review): strict epoch containment is NOT a safe
			// slashable pattern here. A validator's source is the justified
			// checkpoint of its branch, which can REGRESS after an honest reorg
			// (the signing guard H8 permits the lower source when the target
			// advances), so an honest vote pair looks like a surround. Until the
			// source is bound to the target's chain-derived justified checkpoint
			// (K3/C3), only a same-slot/same-target double vote and a proven
			// missing reveal are slashable.
			if (!net.bigtai.server.service.SlashingService.isSlashableAttestationPair(att1, att2)) {
				throw new BlockInvalidException("SLASHING proof does not form a double or missing-reveal vote");
			}
			// Item 12 (2026-12-19 review): an authenticated pair is not enough;
			// the offence must APPLY to a validator that was active at the
			// offence epoch on the confirming branch. Otherwise anyone can slash
			// a key that never held a bond (or was not yet active) there.
			if (store != null) {
				// Shared derivation: targetEpoch is the CHAIN epoch; the
				// pre-existing targetless fallback keeps the container parent's
				// chain epoch (rejecting targetless proofs is an unapproved
				// evidence-rule change).
				long offenceTarget = net.bigtai.server.service.StakeService
						.slashingAttestationOffenceEpoch(block, att1, att2, networkParameters, store);
				if (offenceTarget < 0) {
					return SolidityState.fromPrevReward(block.getPrevBlockHash(), true);
				}
				try {
					Sha256Hash slashAnchor = referenceSlashAnchor;
					if (slashAnchor == null) {
						slashAnchor = block.getPrevBlockHash();
					}
					if (!slashAppliesToActiveValidator(store,
							slashAnchor, att1.getValidatorPubkey(), offenceTarget)) {
						throw new BlockInvalidException(
								"SLASHING proof does not apply to an active validator at that epoch");
					}
				} catch (net.bigtai.server.data.TransientCheckException e) {
					// Missing ancestry is not a verdict.
					return SolidityState.fromPrevReward(block.getPrevBlockHash(), true);
				}
			}
			}
		} catch (TransientCheckException e) {
			// C9/snapshot reads are missing chain state, not a verdict: defer
			// and retry rather than wrapping the failure as BlockInvalidException
			// (which classifyFailure would record as consensus-invalid).
			return SolidityState.fromPrevReward(block.getPrevBlockHash(), true);
		} catch (BlockStoreException e) {
			// A plain store read failure is missing chain state, not a verdict.
			if (isTransientFailure(e)) {
				return SolidityState.fromPrevReward(block.getPrevBlockHash(), true);
			}
			if (throwExceptions)
				throw e;
			return SolidityState.getFailState();
		} catch (Exception e) {
			if (isTransientFailure(e)) {
				return SolidityState.fromPrevReward(block.getPrevBlockHash(), true);
			}
			if (throwExceptions)
				throw new BlockInvalidException("SLASHING proof data is malformed", e);
			return SolidityState.getFailState();
		}
		// The parent MUST be a beacon (or genesis) so the block is structurally
		// well-formed. The withdrawable epoch is NOT derived from the parent — it
		// comes from the CONFIRMING beacon's chain epoch at confirm time, which
		// is fixed, current, and not submitter-chosen — so no recency bound on
		// the parent is needed here.
		if (store != null) {
			Block parent = store.get(block.getPrevBlockHash());
			if (parent == null) {
				return SolidityState.fromPrevReward(block.getPrevBlockHash(), true);
			}
			if (parent.getBlockType() != BlockType.BLOCKTYPE_BEACON
					&& parent.getBlockType() != BlockType.BLOCKTYPE_INITIAL) {
				throw new BlockInvalidException("SLASHING block parent is not a beacon");
			}
		}
		return SolidityState.getSuccessState();
	}

	/**
	 * True when the beacon is the FIRST beacon of its epoch. Classification is
	 * SLOT-based (the proposer-signed SlotData slot % SLOTS_PER_EPOCH == 0, see
	 * {@link net.bigtai.server.service.SlotService#isEpochStartBeacon}), so a
	 * missed slot can never permanently misalign rewards from the reward
	 * chainlength. The proposer signature over the SlotData (verified in this
	 * same validation pass) makes the declared slot unforgeable, so a mid-epoch
	 * beacon cannot claim epoch start and mint rewards. Reward minting is only
	 * permitted here.
	 */
	/** 2026-12-21 item 3: a witness field is present. */
	static boolean nonEmpty(byte[] value) {
		return value != null && value.length > 0;
	}

	private boolean isBeaconAtEpochStart(Block block) {
		if (block.getBlockType() != BlockType.BLOCKTYPE_BEACON || block.getTransactions() == null
				|| block.getTransactions().isEmpty()) {
			return false;
		}
		try {
			RewardInfo ri = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
			return net.bigtai.server.service.SlotService.isEpochStartBeacon(block, ri,
					networkParameters.getSlotsPerEpoch());
		} catch (Exception e) {
			return false;
		}
	}

	/**
	 * VAL-7: the reward anchor of an arbitrary spending block — its parent
	 * beacon (or genesis), else its branch parent. Null when neither is a
	 * stored beacon/genesis yet (the caller defers).
	 */
	private static Block spendRewardAnchor(Block block, BlockStoreInterface store) throws BlockStoreException {
		// VX-3 (2026-12-17 review): the anchor is the NEAREST beacon (or
		// genesis) ancestor on the block's DAG, not only a direct parent. A
		// non-beacon whose direct parents are non-beacons used to return null
		// and defer forever, and a caller could also pick a stale direct parent
		// to move the refund release epoch. Walk the DAG up to the first
		// beacon/genesis, bounded; a missing block is a deferral (null).
		java.util.ArrayDeque<Sha256Hash> queue = new java.util.ArrayDeque<>();
		java.util.Set<Sha256Hash> seen = new java.util.HashSet<>();
		if (block.getPrevBlockHash() != null) {
			queue.addLast(block.getPrevBlockHash());
		}
		if (block.getPrevBranchBlockHash() != null) {
			queue.addLast(block.getPrevBranchBlockHash());
		}
		int budget = 2 * NetworkParameters.CHAINLENGTH_CUTOFF;
		while (!queue.isEmpty() && budget-- > 0) {
			Sha256Hash hash = queue.removeFirst();
			if (hash == null || !seen.add(hash)) {
				continue;
			}
			Block parent = store.get(hash);
			if (parent == null) {
				continue; // missing dependency: caller defers
			}
			if (parent.getBlockType() == BlockType.BLOCKTYPE_BEACON
					|| parent.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
				return parent;
			}
			if (parent.getPrevBlockHash() != null) {
				queue.addLast(parent.getPrevBlockHash());
			}
			if (parent.getPrevBranchBlockHash() != null) {
				queue.addLast(parent.getPrevBranchBlockHash());
			}
		}
		return null;
	}

	/**
	 * VAL-N1 (2026-12-11 review): the SlotData transaction must be the exact
	 * canonical encoding of the decoded SlotData. {@link
	 * net.bigtai.core.BeaconCommitment#compute} rebuilds the transaction from the
	 * decoded object, so non-canonical wire bytes (an altered lock time, a hash
	 * flag byte of 0x02, extra framing) would otherwise keep the proposer
	 * signature valid while changing the block hash.
	 */
	private boolean slotDataTransactionCanonical(Block block, Transaction slotTx,
			net.bigtai.core.SlotData sd) {
		if (slotTx == null || sd == null) {
			return false;
		}
		try {
			Transaction canonical = net.bigtai.core.SlotDataCodec.toTransaction(block.getParams(), sd);
			return java.util.Arrays.equals(canonical.unsafeBitcoinSerialize(),
					slotTx.unsafeBitcoinSerialize());
		} catch (Exception e) {
			return false;
		}
	}

	/** The beacon's SlotData (from its SlotData transaction), or null if absent/unparseable. */
	private net.bigtai.core.SlotData slotDataOf(Block block) {
		if (block.getBlockType() != BlockType.BLOCKTYPE_BEACON || block.getTransactions() == null) {
			return null;
		}
		try {
			for (Transaction tx : block.getTransactions()) {
				if (net.bigtai.core.SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
					return net.bigtai.core.SlotDataCodec.decode(tx);
				}
			}
		} catch (Exception e) {
			// VAL-4: an unresolved attester is missing state, not a null SlotData.
			if (isTransientFailure(e)) {
				throw new TransientCheckException("beacon SlotData could not be decoded", e);
			}
			return null;
		}
		return null;
	}

	/** The fee-pool snapshot committed in the beacon's SlotData, or null if absent. */
	private Long committedFeePool(Block block) {
		if (block.getBlockType() != BlockType.BLOCKTYPE_BEACON || block.getTransactions() == null) {
			return null;
		}
		try {
			for (Transaction tx : block.getTransactions()) {
				if (net.bigtai.core.SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
					net.bigtai.core.SlotData sd = net.bigtai.core.SlotDataCodec.decode(tx);
					if (sd != null) {
						return sd.getFeePool();
					}
				}
			}
		} catch (Exception e) {
			if (isTransientFailure(e)) {
				throw new TransientCheckException("beacon fee-pool SlotData could not be decoded", e);
			}
			return null;
		}
		return null;
	}

	/**
	 * True when the beacon carries a SlotData transaction whose proposer signature
	 * and embedded attestations verify under SOME locally-registered stake
	 * deposit. Such a beacon was authored by a real staker even if this node's
	 * node-local election state cannot confirm it was the ELECTED proposer for
	 * its slot (the finalized selection seed has not converged on a lagging
	 * node). Used to DEFER (retry) rather than hard-reject such a beacon.
	 */
	private boolean beaconAuthenticUnderLocalDeposit(Block block, BlockStoreInterface store) {
		try {
			net.bigtai.core.SlotData sd = null;
			for (Transaction tx : block.getTransactions()) {
				if (net.bigtai.core.SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
					sd = net.bigtai.core.SlotDataCodec.decode(tx);
					break;
				}
			}
			if (sd == null) {
				return false;
			}
			// 2026-11-30 review finding 1: pass the beacon so the predicate
			// reads the beacon's ancestor chain (genesis seeds and the
			// ancestry-derived set). Passing null made the defer path see only
			// genesis seeds even when the parent's active set was non-empty.
			long laggedEpoch = networkParameters.getEpochForSlot(sd.getSlot()) - 2;
			List<StakeRecord> electionValidators = validatorsForEpoch(laggedEpoch, sd.getSlot(), block,
					store);
			return bootstrapProposerOk(store, sd, laggedEpoch, block, electionValidators);
		} catch (TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			// C-5: a store failure is not evidence that the beacon is invalid.
			// Propagate it so the caller can DEFER instead of marking FailState.
			if (isTransientFailure(e)) {
				throw new TransientCheckException("beacon authenticity read failed", e);
			}
			return false;
		}
	}

	/**
	 * C2 (2026-12-03 review): the only valid height for a block whose two
	 * parents are at {@code parentHeight} is {@code parentHeight + 1}, and no
	 * height may be negative. Shared by the beacon path and the DAG block path
	 * so the rule cannot drift between them.
	 */
	static boolean heightFollowsParent(long height, long parentHeight) {
		return height >= 0 && height == parentHeight + 1;
	}

	/**
	 * True when {@code block}'s SlotData advances the slot sequence along the
	 * reward chain and agrees with its declared epoch. Kept SEPARATE from
	 * {@link #verifyBeaconSlotData} so the connect/reorg path can reject a
	 * slot-sequence violation unconditionally: a lagging node's election state
	 * may defer the elected-proposer check, but a beacon that does not advance
	 * past its parent's slot (or whose epoch mismatches its slot) is invalid for
	 * every node, no matter how far behind its finality is.
	 */
	private boolean beaconSlotSequenceValid(Block block, BlockStoreInterface store) {
		try {
			net.bigtai.core.SlotData sd = net.bigtai.core.SlotDataCodec.of(block);
			if (sd == null) {
				// Missing SlotData is decided by verifyBeaconSlotData below.
				return true;
			}
			return net.bigtai.server.service.SlotService.slotSequenceValid(sd.getSlot(), sd.getEpoch(),
					prevBeaconSlot(block, store), networkParameters.getSlotsPerEpoch());
		} catch (java.io.IOException e) {
			return false;
		}
	}

	/**
	 * Verifies the beacon is AUTHENTICATED: the signer must be EXACTLY the
	 * validator the deterministic proposer selection picks for the declared slot
	 * (using the finalized selection seed). There is no "any active validator"
	 * fallback — a beacon signed by anyone who is not the slot's proposer is
	 * rejected, so proposer identity is actually enforced. A beacon WITHOUT
	 * SlotData is rejected.
	 */
	/**
	 * The proposer-election predicate for a beacon (C2). Public so the
	 * convergence harness can evaluate ONE beacon under two different node-local
	 * finality views — the property C2 is about — without a second Spring
	 * context.
	 */
	public boolean verifyProposerSignature(Block block, BlockStoreInterface store) {
		return verifyProposerSignatureInternal(block, ReferenceVerdicts.validationView(store, this));
	}

	private boolean verifyProposerSignatureInternal(Block block, BlockStoreInterface store) {
		if (block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
			return true;
		}
		try {
			// 2026-12-18 review C3: beacon authentication is the elected key's
			// SlotData signature. The older header proposer PQ fields have no
			// production reader and must not give a beacon a second identity.
			if (block.getProposerKeyBundle() != null
					|| block.getProposerSignatureBundle() != null) {
				return false;
			}
			net.bigtai.core.SlotData sd = null;
			for (Transaction tx : block.getTransactions()) {
				if (net.bigtai.core.SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
					sd = net.bigtai.core.SlotDataCodec.decode(tx);
					if (sd != null && !slotDataTransactionCanonical(block, tx, sd)) {
						return false;
					}
					break;
				}
			}
			if (sd == null) {
				return false;
			}
			if (sd.getProposerSignature() == null || sd.getProposerSignature().length == 0) {
				return false;
			}
			// C2: the election is a function of the beacon's reward ancestry. A
			// beacon that arrived before its parent has no derivable set: defer
			// (a false verdict is never cached) instead of falling through to a
			// genesis-seed fallback.
			if (net.bigtai.server.service.SlotService.storedRewardParent(block, store) == null) {
				return false;
			}
			// Use the SNAPSHOTTED active validator set from two epochs earlier,
			// never the node's live local set — the expected proposer must be a
			// fixed chain fact.
			long laggedEpoch = networkParameters.getEpochForSlot(sd.getSlot()) - 2;
			// H10: authentication closes at the first finalized epoch on the
			// ancestry and never reopens on a finality lag. After that a missing
			// boundary snapshot is a missing chain fact: DEFER (a false verdict
			// is not cached), never authenticate by membership.
			BootstrapWindowState bw = bootstrapWindowState(store, laggedEpoch, sd.getSlot(), block);
			if (bw.everFinalized && bootstrapBoundarySnapshotMissing(store, laggedEpoch, sd.getSlot(), block)) {
				logBootstrapFailure(block.getHash(), sd.getSlot(),
						"no validator snapshot after finality — deferring");
				return false;
			}
			List<StakeRecord> active = validatorsForEpoch(laggedEpoch, sd.getSlot(), block, store);
			if (active.isEmpty()) {
				if (bw.open) {
					boolean ok = bootstrapProposerOk(store, sd, laggedEpoch, block, active);
					if (!ok) {
						logBootstrapFailure(block.getHash(), sd.getSlot(),
								"proposer signature matches no local deposit");
					}
					return ok;
				}
				logBootstrapFailure(block.getHash(), sd.getSlot(), "no validator snapshot for epoch " + laggedEpoch);
				return false;
			}
			if (bw.open) {
				// No chain-derived snapshot yet (epochs before the first
				// finalized boundary): electing an expected proposer from the
				// live local deposit view is node-local and diverges across
				// nodes — honest beacons get rejected and the mesh forks.
				// Authenticate against any locally-registered key instead;
				// slot-election enforcement resumes once snapshots exist.
				boolean ok = bootstrapProposerOk(store, sd, laggedEpoch, block, active);
				if (!ok) {
					logBootstrapFailure(block.getHash(), sd.getSlot(),
							"proposer signature matches no local deposit");
				}
				return ok;
			}
			// Selection seed. C2/H11 + 2026-12-23 item 5: resolve the seed
			// from the beacon's PARENT (fixed before this block is chosen), never
			// from the candidate block itself. The proposer uses the same parent.
			Block seedParent = net.bigtai.server.service.SlotService.storedRewardParent(block, store);
			if (seedParent == null) {
				return false;
			}
			byte[] mix = net.bigtai.server.service.RandaoService.seedForAncestry(seedParent, sd.getSlot(),
					networkParameters.getSlotsPerEpoch(), store);
			long expectedIdx = net.bigtai.server.service.SlotService.selectProposerForSlot(
					sd.getSlot(), active, mix);
			if (expectedIdx >= 0 && expectedIdx < active.size()) {
				StakeRecord expectedProposer = active.get((int) expectedIdx);
				return verifySlotDataSignature(expectedProposer.getPubkey(), block, sd)
						&& net.bigtai.server.service.RandaoService.verifyProposerReveal(
								expectedProposer, sd, store);
			}
			return false;
		} catch (TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			// C-5: the election inputs could not be read. Retry, do not reject.
			if (isTransientFailure(e)) {
				throw new TransientCheckException("proposer election read failed", e);
			}
			return false;
		}
	}

	private byte[] sha256DefaultMix(long epoch) {
		try {
			return java.security.MessageDigest.getInstance("SHA-256")
					.digest(String.valueOf(epoch).getBytes(java.nio.charset.StandardCharsets.UTF_8));
		} catch (Exception e) {
			return new byte[32];
		}
	}

	/** Slot carried by a beacon's SlotData, or -1 when it carries none. */
	private static long slotOfBlock(Block block) {
		if (block == null || block.getTransactions() == null) {
			return -1;
		}
		for (Transaction tx : block.getTransactions()) {
			if (net.bigtai.core.SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
				try {
					net.bigtai.core.SlotData sd = net.bigtai.core.SlotDataCodec.decode(tx);
					return sd == null ? -1 : sd.getSlot();
				} catch (java.io.IOException e) {
					return -1;
				}
			}
		}
		return -1;
	}

	/** Reward chainlength of a beacon's prevRewardHash, or -1 when unknown here. */
	private long parentRewardChainlength(Block block, BlockStoreInterface store) {
		try {
			net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
					.parseChecked(block.getTransactions().get(0).getData());
			return store.getRewardChainLength(ri.getPrevRewardHash());
		} catch (Exception e) {
			return -1L;
		}
	}

	/**
	 * The reward chainlength declared by the block's own reward header, or -1
	 * when it cannot be read. This is the EMBEDDING position used by the
	 * inclusion-age rule; the parent epoch lags it by up to one epoch.
	 */
	private static long declaredRewardChainlength(Block block) {
		try {
			if (block == null || block.getTransactions() == null
					|| block.getTransactions().isEmpty()) {
				return -1L;
			}
			net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
					.parseChecked(block.getTransactions().get(0).getData());
			return ri == null ? -1L : ri.getChainlength();
		} catch (Exception e) {
			return -1L;
		}
	}

	private static final java.util.concurrent.atomic.AtomicLong FUTURE_SLOTS_REFUSED =
			new java.util.concurrent.atomic.AtomicLong();

	/** C3: beacons refused for a slot beyond the chain horizon (phase-0 counter). */
	public static long futureSlotRefusals() {
		return FUTURE_SLOTS_REFUSED.get();
	}

	private boolean verifySlotDataSignature(byte[] pubkey, Block block, net.bigtai.core.SlotData sd) {
		try {
			PQKey signer = PQKey.fromPublicOnly(pubkey);
			return PQScriptUtils.verifyPQ(signer.getPublicKeyBytes(), sd.getProposerSignature(),
					net.bigtai.core.BeaconCommitment.compute(block, sd));
		} catch (Exception e) {
			return false;
		}
	}

	/**
	 * Beacon SlotData check: chain-derived slot sanity, the proposer signature by
	 * the slot's elected proposer, and embedded-attestation integrity.
	 * Beacons without a SlotData transaction are rejected.
	 */
	/**
	 * Beacon slot-data predicate: slot sequence, C3 horizon, and proposer
	 * election. Public for the convergence harness (same reason as
	 * {@link #verifyProposerSignature}).
	 */
	public boolean verifyBeaconSlotData(Block block, BlockStoreInterface store) {
		return verifyBeaconSlotDataInternal(block, ReferenceVerdicts.validationView(store, this));
	}

	private boolean verifyBeaconSlotDataInternal(Block block, BlockStoreInterface store) {
		if (block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
			return true;
		}
		try {
			net.bigtai.core.SlotData sd = null;
			for (Transaction tx : block.getTransactions()) {
				if (net.bigtai.core.SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
					if (sd != null) {
						// VAL-2 (review 2026-12-05): the fork-choice and
						// justification readers take the first non-null SlotData;
						// a second one here is never validated, so it could carry
						// unchecked votes.
						return false;
					}
					sd = net.bigtai.core.SlotDataCodec.decode(tx);
					if (!slotDataTransactionCanonical(block, tx, sd)) {
						return false;
					}
				}
			}
			if (sd == null) {
				return false;
			}
			// R12: only an epoch-start boundary beacon may carry a non-zero
			// snapshotCommitment. For a newly validated beacon the exact slot
			// is the signed SlotData slot (also what populates the retained
			// blocks.slot column at admission); there is no pruned-body
			// ambiguity here. When the slot is unavailable the pure rule
			// defers, and historical pruned beacons are not revalidated on
			// this path (the selector uses retained blocks.slot/snapfloor).
			if (!SnapshotSelector.beaconCommitmentAllowed(sd.getSlot(),
					networkParameters.getSlotsPerEpoch(), sd.hasNonZeroSnapshotCommitment())) {
				return false;
			}
			// R4/R12: on a configured-authority chain the epoch-start boundary
			// commitment must equal the deterministic selector + state-at-C
			// commitment. Wrong/missing when nonzero is expected, or a nonzero
			// value when the selector expects NONE/ZERO, is Invalid. Missing
			// state/ancestry defers (TransientCheckException). Unconfigured
			// chains keep the pre-protocol rule above.
			if (!verifySnapshotCommitment(block, sd, store)) {
				return false;
			}
			// C2: no stored reward parent -> the election set cannot be derived
			// on this node yet. Defer (false is not cached) instead of using a
			// fallback set that is not the beacon's own chain fact.
			if (net.bigtai.server.service.SlotService.storedRewardParent(block, store) == null) {
				return false;
			}
			// C-9: the SlotData must name this block's trunk parent and the
			// header time must sit inside the declared slot's window.
			if (!beaconSlotBindingValid(block, sd, store)) {
				return false;
			}
			// Slot sanity is CHAIN-DERIVED: the declared epoch must equal slot/32
			// and slots must strictly increase along the reward chain. The slot is
			// deliberately NOT bound to the reward chainlength — chainlength lags
			// the slot after any missed slot, and such a binding would reject
			// every beacon at the next epoch boundary and halt the chain. The
			// proposer signature already binds this beacon to the declared slot's
			// elected proposer.
			if (!net.bigtai.server.service.SlotService.slotSequenceValid(sd.getSlot(), sd.getEpoch(),
					prevBeaconSlot(block, store), networkParameters.getSlotsPerEpoch())) {
				return false;
			}
			// C-1: a slot's plausibility is a WALL-CLOCK fact, not a function of
			// this node's reward chainlength. The future-slot bound is enforced in
			// checkFullRewardSolidity, where an ahead slot is DEFERRED (retried)
			// instead of rejected: a lagging node's small chainlength must not make
			// an honest current-wall-clock beacon permanently invalid.
			// Use the SNAPSHOTTED active validator set from two epochs earlier,
			// never the node's live set.
			long laggedEpoch = networkParameters.getEpochForSlot(sd.getSlot()) - 2;
			// H10: see verifyProposerSignature. Post-finality authentication needs
			// the boundary snapshot; without it the beacon is deferred, not
			// accepted by membership.
			BootstrapWindowState bw = bootstrapWindowState(store, laggedEpoch, sd.getSlot(), block);
			if (bw.everFinalized && bootstrapBoundarySnapshotMissing(store, laggedEpoch, sd.getSlot(), block)) {
				logBootstrapFailure(block.getHash(), sd.getSlot(),
						"no validator snapshot after finality — deferring");
				return false;
			}
			List<StakeRecord> active = validatorsForEpoch(laggedEpoch, sd.getSlot(), block, store);
			if (active.isEmpty()) {
				if (bw.open) {
					boolean ok = bootstrapProposerOk(store, sd, laggedEpoch, block, active);
					if (!ok) {
						logBootstrapFailure(block.getHash(), sd.getSlot(),
								"proposer signature/attestations match no local deposit");
					}
					return ok;
				}
				logBootstrapFailure(block.getHash(), sd.getSlot(), "no validator snapshot for epoch " + laggedEpoch);
				return false;
			}
			if (bw.open) {
				// Pre-snapshot bootstrap: authenticate against any locally-known
				// deposit key — see bootstrapProposerOk.
				boolean ok = bootstrapProposerOk(store, sd, laggedEpoch, block, active);
				if (!ok) {
					logBootstrapFailure(block.getHash(), sd.getSlot(),
							"proposer signature/attestations match no local deposit");
				}
				return ok;
			}
			// C2 + 2026-12-23 item 5: seed from the beacon's fixed parent.
			Block seedParent = net.bigtai.server.service.SlotService.storedRewardParent(block, store);
			if (seedParent == null) {
				return false;
			}
			byte[] mix = net.bigtai.server.service.RandaoService.seedForAncestry(seedParent, sd.getSlot(),
					networkParameters.getSlotsPerEpoch(), store);
			long expectedIdx = net.bigtai.server.service.SlotService.selectProposerForSlot(
					sd.getSlot(), active, mix);
			if (expectedIdx < 0 || expectedIdx >= active.size()) {
				return false;
			}
			StakeRecord expectedProposer = active.get((int) expectedIdx);
			byte[] proposerPubkey = expectedProposer.getPubkey();
			return verifySlotDataSignature(proposerPubkey, block, sd)
					&& net.bigtai.server.service.RandaoService.verifyProposerReveal(
							expectedProposer, sd, store)
					&& verifyEmbeddedAttestations(block, sd, store);
		} catch (SnapshotSelector.DeferredSelectionException e) {
			// Missing retained slot is defer/retry (R5), never Invalid.
			throw new TransientCheckException("beacon slot unavailable for snapshot commitment check", e);
		} catch (TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			// C-5: Missing election state is a retry, not an invalid SlotData.
			if (isTransientFailure(e)) {
				throw new TransientCheckException("beacon SlotData read failed", e);
			}
			return false;
		}
	}

	/**
	 * R12 configured-authority boundary commitment validation. Uses the
	 * already-validated SlotData slot (never decodes a prunable body), the
	 * beacon's declared reward chainlength and its reward-parent ancestry.
	 * Returns true for unconfigured chains (prior behaviour). Deferrals are
	 * propagated as {@link TransientCheckException}, never a negative verdict.
	 */
	boolean verifySnapshotCommitment(Block block, net.bigtai.core.SlotData sd,
			BlockStoreInterface store) {
		if (networkParameters == null
				|| !networkParameters.isModuleSetAuthorityPubkeyConfigured()) {
			// R12: an unconfigured chain retains the pre-protocol zero rule.
			// A beacon carrying arbitrary non-zero commitment bytes must be
			// Invalid, never accepted because no authority is configured.
			return sd != null && !sd.hasNonZeroSnapshotCommitment();
		}
		if (block == null || sd == null) {
			return false;
		}
		long chainlength = declaredRewardChainlength(block);
		Sha256Hash rewardParentHash = declaredRewardParentHash(block);
		Sha256Hash expected = snapshotCommitmentService().expectedCommitmentForCandidate(
				store, networkParameters, sd.getSlot(), chainlength, rewardParentHash);
		return expected.equals(sd.getSnapshotCommitment());
	}

	/** The beacon's declared reward-parent hash, or null when unreadable/absent. */
	private static Sha256Hash declaredRewardParentHash(Block block) {
		try {
			if (block == null || block.getTransactions() == null
					|| block.getTransactions().isEmpty()) {
				return null;
			}
			RewardInfo ri = new RewardInfo()
					.parseChecked(block.getTransactions().get(0).getData());
			return ri == null ? null : ri.getPrevRewardHash();
		} catch (Exception e) {
			return null;
		}
	}

	/**
	 * Inclusion integrity: the committed attestation root must equal the
	 * deterministic root over the embedded attestations, and every embedded
	 * attestation must be authentic. A proposer cannot claim a
	 * root that does not match the attestations it actually includes.
	 *
	 * <p>Result memoized per SlotData message hash: the embedded attestation
	 * set is immutable inside a signed SlotData, but this check re-ran a
	 * verify per attestation on EVERY connect/reconnect of the beacon.
	 */
	private boolean verifyEmbeddedAttestations(Block block, net.bigtai.core.SlotData sd,
			BlockStoreInterface store) {
		// C-5/R5/R8: a positive verdict computed while the election state was
		// missing must NOT be memoized. The old code cleared the active set on a
		// read failure and still returned (and cached) success, so the weaker
		// "no membership check" path became the permanent answer for that
		// beacon. Track whether the set was actually derivable and only then
		// allow the positive to be cached.
		// C5 (2026-12-09 review): the root-vs-list check MUST run BEFORE the
		// memo lookup. getMessageHash() commits to attestationRoot but not to
		// the embedded list, so two SlotData values can share a cache key while
		// carrying different lists. A positive cached for the root-matching
		// list must never answer for a mismatching one.
		List<AttestationData> attestations = sd.getAttestations();
		if (attestations == null) {
			return true;
		}
		// M2/H-d: bound the proposer-supplied set BEFORE hashing or any
		// signature verification.
		if (attestations.size() > net.bigtai.server.service.CasperService.MAX_ATTESTATIONS_PER_BEACON) {
			return false;
		}
		net.bigtai.core.Sha256Hash committed = sd.getAttestationRoot();
		net.bigtai.core.Sha256Hash actual = net.bigtai.server.service.CasperService
				.computeAttestationRoot(attestations);
		if (!actual.equals(committed != null ? committed : net.bigtai.core.Sha256Hash.ZERO_HASH)) {
			return false;
		}
		final boolean[] electionStateComplete = { false };
		// VAL-3 (review 2026-12-05): the list/root checks above do not cover the
		// embedding chainlength or the reward-parent membership set, so a
		// message-hash key let a second beacon reuse the first one's verdict.
		// A block hash names exactly one beacon and one reward header.
		return cachedCheck(EMBEDDED_ATT_CACHE, verificationCacheKey(block, store), () -> {
			long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
			long chainEpoch = -1L;
			// The inclusion-age rule is a function of the EMBEDDING block's
			// chainlength (what the justification fold reads), never the parent
			// epoch. Reading the header here also keeps the rule active when the
			// reward parent is not local yet (chainEpoch == -1).
            long embeddingChainlength = declaredRewardChainlength(block);
            java.util.Set<String> active = new java.util.HashSet<>();
            Block rewardParent = null;
            java.util.Map<Long, AttestationScheduleService.View> schedules = new java.util.HashMap<>();
            try {
                rewardParent = net.bigtai.server.service.SlotService.storedRewardParent(block, store);
                if (rewardParent != null) {
                    chainEpoch = net.bigtai.server.service.SlotService.chainEpochOfAnchor(rewardParent, store,
                            slotsPerEpoch);
                }
				long laggedEpoch = networkParameters.getEpochForSlot(sd.getSlot()) - 2;
				for (StakeRecord record : validatorsForEpoch(laggedEpoch, sd.getSlot(), block, store)) {
					if (record != null && record.getPubkey() != null) {
						active.add(Utils.HEX.encode(record.getPubkey()));
					}
				}
				electionStateComplete[0] = chainEpoch >= 0 && !active.isEmpty();
			} catch (TransientCheckException e) {
				throw e;
			} catch (Exception e) {
				// C-5: a store failure is not a membership verdict. Propagate
				// so the beacon is deferred instead of acquiring a cached pass.
				if (isTransientFailure(e)) {
					throw new TransientCheckException("embedded-attestation election read failed", e);
				}
				// Missing election state is handled by the proposer check; do not
				// turn it into a membership rejection here.
				chainEpoch = -1L;
				active.clear();
				electionStateComplete[0] = false;
			}
			java.util.Set<Sha256Hash> seenMessages = new java.util.HashSet<>();
			for (AttestationData a : attestations) {
				// H-d: cheap structural/membership checks BEFORE the PQ verify.
				if (a == null || a.getValidatorPubkey() == null || a.getMessageHash() == null) {
					return false;
				}
				// 2026-12-23 review item 2: a vote whose signed fields are not
				// within the consensus byte bounds is invalid, not merely
				// expensive. Without this one padded vote makes every honest
				// beacon exceed the transaction cap.
				if (!a.withinByteBounds()) {
					return false;
				}
				// C6 (2026-12-05 review): a vote cannot be cast at a slot AFTER
				// the beacon that carries it. The observe path already dropped
				// these; the validation rule must too, or an old beacon can
				// pin a future vote into the chain view.
				if (sd.getSlot() >= 0 && a.getSlot() > sd.getSlot()) {
					return false;
				}
				if (chainEpoch >= 0 && a.getTargetEpoch() > chainEpoch
						+ net.bigtai.server.service.CasperService.FAR_FUTURE_TARGET_SLACK_EPOCHS) {
					return false;
				}
				// P1 (2026-12-08 review) and follow-up: a vote may not be
				// embedded arbitrarily long after its target. This is the SAME
				// predicate the justification fold uses, evaluated on the
				// EMBEDDING block's chainlength. Using the parent epoch here let
				// valid-looking votes pass validation and then be dropped by the
				// fold for up to one epoch, losing finality weight.
				if (embeddingChainlength >= 0) {
					if (!net.bigtai.server.service.CasperService
							.voteEmbeddingWithinInclusionWindow(embeddingChainlength,
									a.getTargetEpoch(), slotsPerEpoch)) {
						return false;
					}
				} else if (chainEpoch >= 0 && a.getTargetEpoch() < chainEpoch
						- net.bigtai.server.service.CasperService.ATTESTATION_LOOKBACK_EPOCHS) {
					// Legacy fallback only when the block's own header is
					// unreadable; the normal path above is authoritative.
					return false;
				}
				// 2026-12-21 review item 9: the intended rule is "a commitment
				// for B must be embedded below B*S". Enforcing it now rejects the
				// honest boundary vote (the duty commits for target+1 exactly at
				// the boundary), which stalled finality on the 5-node drill. The
				// predicate is kept in CasperService for the cut-time rule that
				// also moves the duty's commitment one block earlier; it is not
				// enforced here yet.
				// The vote's epoch must be its own slot's epoch, exactly as the
				// observe path requires. A signed payload cannot claim epoch 1
				// while carrying a slot from epoch 100.
				if (a.getSlot() < 0
						|| a.getEpoch() != networkParameters.getEpochForSlot(a.getSlot())) {
					return false;
				}
				if (!active.isEmpty()
						&& !active.contains(Utils.HEX.encode(a.getValidatorPubkey()))) {
					return false;
				}
                if (!seenMessages.add(a.getMessageHash())) {
                    return false; // duplicate embedded copy: payload DoS / double count
                }
                AttestationScheduleService.View schedule = schedules.get(a.getEpoch());
                if (schedule == null) {
                    try {
                        schedule = AttestationScheduleService.forSlot(a.getSlot(), rewardParent, store,
                                slotsPerEpoch);
                    } catch (TransientCheckException e) {
                        throw e;
                    } catch (Exception e) {
                        throw new TransientCheckException(
                                "embedded attestation schedule is not derivable", e);
                    }
                    schedules.put(a.getEpoch(), schedule);
                }
                if (schedule.validators().isEmpty()) {
                    // Election state is genuinely undecidable on this node
                    // (pre-anchor). Keep the C-5 signature-only pass, which is
                    // never cached because electionStateComplete is false; once
                    // the set is derivable the balanced schedule is mandatory.
                    if (!a.verifySignature(networkParameters)) {
                        return false;
                    }
                } else if (!schedule.authentic(a, networkParameters)) {
                    return false;
                }
			}
			return true;
		}, () -> electionStateComplete[0]);
	}

	private byte[] sha256(byte[] input) {
		try {
			return java.security.MessageDigest.getInstance("SHA-256").digest(input);
		} catch (Exception e) {
			return null;
		}
	}

	/**
	 * The signed slot of the beacon's prev reward beacon, or -1 when the prev
	 * beacon carries no SlotData (legacy/genesis) or is not yet stored — in
	 * which case the monotone-slot check is skipped (missing dependencies are
	 * handled by the dependency solidity states).
	 */
	private long prevBeaconSlot(Block block, BlockStoreInterface store) {
		net.bigtai.core.RewardInfo ri;
		try {
			ri = new net.bigtai.core.RewardInfo()
					.parseChecked(block.getTransactions().get(0).getData());
		} catch (Exception e) {
			return -1; // malformed header: the formal checks reject the block
		}
		if (ri == null || ri.getPrevRewardHash() == null) {
			return -1;
		}
		Block prev;
		try {
			prev = store.get(ri.getPrevRewardHash());
		} catch (Exception e) {
			// H1 (2026-12-09 review): an unreadable predecessor is missing chain
			// state; skipping the monotone-slot check would change the verdict.
			throw new TransientCheckException(
					"previous beacon read failed for " + block.getHashAsString(), e);
		}
		if (prev == null || prev.getTransactions() == null) {
			return -1;
		}
		for (Transaction tx : prev.getTransactions()) {
			if (net.bigtai.core.SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
				try {
					net.bigtai.core.SlotData psd = net.bigtai.core.SlotDataCodec.decode(tx);
					return psd != null ? psd.getSlot() : -1;
				} catch (java.io.IOException e) {
					return -1; // malformed predecessor SlotData
				}
			}
		}
		return -1;
	}

	/**
	 * C-9: the SlotData must name the beacon's own trunk parent. The parent hash
	 * is inside the signed commitment too, but an explicit check keeps the
	 * declaration and the header from diverging (and rejects a beacon re-parented
	 * onto a different DAG tip).
	 */
	private boolean beaconParentHashValid(Block block) {
		try {
			net.bigtai.core.SlotData sd = net.bigtai.core.SlotDataCodec.of(block);
			if (sd == null) {
				return false; // every beacon must carry SlotData
			}
			return sd.getParentHash() != null && sd.getParentHash().equals(block.getPrevBlockHash());
		} catch (Exception e) {
			return false;
		}
	}

	/**
	 * C-9: bound the header time to the declared slot's window.
	 *
	 * <p>
	 * The chain has no absolute genesis slot anchor (the genesis block carries
	 * no SlotData), so the window is anchored on the reward parent's signed
	 * slot/time — the only anchor every node shares. With {@code d} slots
	 * declared since the parent, the header time may not run ahead of the
	 * parent's time by more than {@code d} slot intervals plus the bounded clock
	 * skew, and may not be older than the parent by more than that skew. A
	 * beacon for a future slot is still DEFERRED by C-1 before this check; this
	 * one rejects a time that is inconsistent with the declared slot.
	 *
	 * <p>
	 * The first beacon after genesis (or after a legacy beacon without SlotData)
	 * has no signed slot anchor to compare against and is only bounded by the
	 * block timestamp rules; every beacon from the first SlotData on is bounded.
	 * A missing reward parent defers with {@link TransientCheckException}; only
	 * an INITIAL/genesis parent legitimately lacks a signed slot timeline.
	 */
	private boolean beaconTimeWindowValid(Block block, net.bigtai.core.SlotData sd,
			BlockStoreInterface store) {
		try {
			if (block == null || sd == null || block.getTransactions() == null
					|| block.getTransactions().isEmpty()) {
				return false;
			}
			net.bigtai.core.RewardInfo ri;
			try {
				ri = new net.bigtai.core.RewardInfo()
						.parseChecked(block.getTransactions().get(0).getData());
			} catch (Exception malformed) {
				// Deterministic malformed reward header: the formal checks reject
				// the block, and the window must not turn it into a pass.
				return false;
			}
			if (ri == null || ri.getPrevRewardHash() == null) {
				return false;
			}
			Block parent;
			try {
				parent = store.get(ri.getPrevRewardHash());
			} catch (TransientCheckException e) {
				throw e;
			} catch (Exception e) {
				// H1 (2026-12-09 review): a read failure is missing chain state, not
				// "no reward parent".
				throw new TransientCheckException(
						"reward parent read failed for " + block.getHashAsString(), e);
			}
			if (parent == null) {
				// F-5 (2026-12-23 review): missing parent state is explicitly
				// deferred, never a silent pass. The caller caches neither true nor
				// false for a transient dependency; retry once the parent arrives.
				throw new TransientCheckException(
						"reward parent is not stored for beacon time window "
								+ block.getHashAsString());
			}
			net.bigtai.core.SlotData parentSd = net.bigtai.core.SlotDataCodec.of(parent);
			if (parentSd == null) {
				// F-5: only the genesis/INITIAL parent legitimately has no signed
				// slot timeline. The first beacon after genesis is the sole
				// unchecked case; every later parent without SlotData is invalid,
				// not an unchecked anchor.
				return parent.getBlockType() == BlockType.BLOCKTYPE_INITIAL;
			}
			long slots = sd.getSlot() - parentSd.getSlot();
			if (slots <= 0) {
				return false; // slot sequence also rejects this
			}
			// L0-4: consensus constants, never the node's pos.* properties — two
			// nodes with different skew settings used to disagree on validity.
			long periodMs = networkParameters.getMaxSlotIntervalMs();
			long skewMs = networkParameters.getBeaconClockSkewMs();
			long parentMs = parent.getTimeSeconds() * 1000L;
			long timeMs = block.getTimeSeconds() * 1000L;
			java.math.BigInteger upper = java.math.BigInteger.valueOf(parentMs)
					.add(java.math.BigInteger.valueOf(slots).multiply(java.math.BigInteger.valueOf(periodMs)))
					.add(java.math.BigInteger.valueOf(skewMs));
			java.math.BigInteger lower = java.math.BigInteger.valueOf(parentMs)
					.subtract(java.math.BigInteger.valueOf(skewMs));
			java.math.BigInteger t = java.math.BigInteger.valueOf(timeMs);
			return t.compareTo(lower) >= 0 && t.compareTo(upper) <= 0;
		} catch (TransientCheckException e) {
			// VAL-N3 (2026-12-11 review): a store read failure is missing chain
			// state, not an invalid window. Swallowing it here used to turn a
			// transient DB error into a permanent per-node rejection.
			throw e;
		} catch (Exception e) {
			if (isTransientFailure(e)) {
				throw new TransientCheckException("beacon time-window read failed", e);
			}
			return false;
		}
	}

	/**
	 * C-9: the SlotData parent and the header time must agree with the block and
	 * its declared slot. These are chain facts (not node-local state), so the
	 * caller can reject unconditionally instead of deferring.
	 */
	private boolean beaconSlotBindingValid(Block block, net.bigtai.core.SlotData sd,
			BlockStoreInterface store) {
		return beaconParentHashValid(block) && beaconTimeWindowValid(block, sd, store);
	}

	/**
	 * Active validators for proposer selection of a slot in {@code sourceEpoch + 2}:
	 * the immutable snapshot written at the epoch boundary, or (bootstrap / a node
	 * that has not crossed the boundary) the live active set.
	 */
	/**
	 * C7: read the snapshot frozen by the boundary beacon on {@code block}'s
	 * ancestry, so a node that has not reorged yet cannot hand a stale losing
	 * branch's set to the election.
	 */
	private List<StakeRecord> validatorsForEpoch(long sourceEpoch, long slot, Block block,
			BlockStoreInterface store) {
		// H1 (2026-12-01 review): the election set is a function of the block's
		// PARENT state. Resolving the boundary from the block under check reads
		// the child's own (unconfirmed) view; resolving it from this node's
		// confirmed tip reads a different chain entirely. Both sides of the
		// election — the proposer building on X and the verifier checking a
		// child of X — must derive the set from X.
		Block anchor = block != null
				? net.bigtai.server.service.SlotService.storedRewardParent(block, store)
				: null;
		if (anchor == null) {
			// No stored parent: the set is not a chain fact on this node yet.
			// Returning empty makes the caller defer (C2) instead of electing
			// from the wrong chain.
			return new java.util.ArrayList<>();
		}
		List<StakeRecord> snap = null;
		long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
		// K6: resolve the SAME boundary beacon the snapshot writer used
		// (sourceEpoch + 1), now from the parent's ancestry.
		Sha256Hash boundary = net.bigtai.server.service.RandaoService.boundaryHashForSnapshot(anchor,
				slot, slotsPerEpoch, store);
		if (net.bigtai.server.service.SlotService.chainDomainBoundary(boundary, store, slotsPerEpoch)) {
			snap = net.bigtai.server.service.SlotService.getValidatorSnapshot(sourceEpoch, boundary, store,
					slotsPerEpoch);
		}
		// N3: the shared `validators_<epoch>` row is never a fallback: the
		// election set is a chain fact.
		// An empty snapshot is treated as missing (matching
		// SlotService.selectionValidators): an empty frozen set would make every
		// beacon of the epoch unproposable — an unrecoverable halt.
		if (snap != null && !snap.isEmpty()) {
			return snap;
		}
		try {
			// N4: the bootstrap set is the parent's chain view. It is the
			// parent's chain epoch and only deposits whose STAKE block is on
			// that ancestry (no local confirmation flags, no unconfirmed
			// fallback).
			long fallbackEpoch = net.bigtai.server.service.SlotService.chainEpochOfAnchor(anchor, store,
					slotsPerEpoch);
			if (fallbackEpoch < 0) {
				// Unknown anchor epoch: a stake-set lookup at -1 would return a
				// wrong validator set. This is missing chain state, so defer.
				throw new TransientCheckException(
						"validator set epoch is not derivable from the beacon ancestry");
			}
			return net.bigtai.server.service.SlotService.activeStakeDepositsAtAnchor(fallbackEpoch,
					anchor, store);
		} catch (TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			// H-c: an unreadable election snapshot is missing chain state. The
			// caller defers; returning an empty list looked like "no validators".
			throw new TransientCheckException("validator set for epoch is not derivable", e);
		}
	}

	/**
	 * H10 (2026-12-01 review): the bootstrap window is CLOSED for an ancestry as
	 * soon as that ancestry contains ANY finalized epoch, and it never reopens.
	 *
	 * <p>The old rule closed only while the ancestry-derived finalized epoch was
	 * within {@link #BOOTSTRAP_FINALITY_LAG_EPOCHS} of the chain epoch, so a
	 * finality stall longer than the lag reopened a window the chain had already
	 * left: any active-set key could then propose, and a genesis seed could
	 * authenticate when the active set read empty.
	 *
	 * <p>Finality is a property of the chain's history, not of the current lag.
	 * The predicate reads the beacon's own ancestry
	 * ({@link net.bigtai.server.service.CasperService#finalizedEpochAnywhereOnAncestry}),
	 * never this node's {@code ckpt_} rows, {@code randao/fsep} marker or shared
	 * snapshot rows, so every node reaches the same verdict for the same beacon.
	 *
	 * <p>Before the first finality the window is open. Then
	 * {@link #bootstrapProposerOk} authenticates against the ancestry active set
	 * and, only when that set is empty, against the genesis seeds that confirm
	 * the first STAKE deposits. Once finalized, missing boundary snapshots are a
	 * missing chain fact and the beacon is deferred (see
	 * {@link #bootstrapBoundarySnapshotMissing}).
	 */
	boolean bootstrapWindow(BlockStoreInterface store, long sourceEpoch, long slot, Block block) {
		return bootstrapWindowState(store, sourceEpoch, slot, block).open;
	}

	/**
	 * H10: the immutable pair of facts the two beacon-verification paths need —
	 * whether the ancestry has EVER finalized, and whether the bootstrap window
	 * is consequently open. Computed once per beacon so a verification does not
	 * walk the ancestry twice.
	 */
	private static final class BootstrapWindowState {
		final boolean everFinalized;
		final boolean open;

		BootstrapWindowState(boolean everFinalized) {
			this.everFinalized = everFinalized;
			this.open = !everFinalized;
		}
	}

	private BootstrapWindowState bootstrapWindowState(BlockStoreInterface store, long sourceEpoch, long slot,
			Block block) {
		if (block == null || slot < 0) {
			return new BootstrapWindowState(false);
		}
		return new BootstrapWindowState(everFinalizedOnAncestry(store, block));
	}

	/**
	 * H10: true when the beacon's ancestry contains a finalized epoch. The walk
	 * is the embedded-attestation ancestry scan; no local finality marker is
	 * read, so a node replaying history closes at exactly the same point as the
	 * proposer.
	 *
	 * <p>The healthy path stays cheap: a finality within the normal lag window
	 * is answered by the existing look-back (which walks the attestation
	 * lookback, not the whole ancestry). Only a chain whose finality is already
	 * behind that window pays for the extended ever-finalized scan.
	 */
	private boolean everFinalizedOnAncestry(BlockStoreInterface store, Block block) {
		try {
			Block anchor = net.bigtai.server.service.SlotService.storedAncestryAnchor(block, store);
			if (anchor == null) {
				// Not a read failure: the beacon itself (or its parent) is not
				// resolvable yet. Keep the window open so the bootstrap path can
				// authenticate the first beacon; finality is proven later.
				return false;
			}
			long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
			long chainEpoch = net.bigtai.server.service.SlotService.chainEpochOfAnchor(anchor, store,
					slotsPerEpoch);
			if (chainEpoch < 0) {
				// VAL-N8: an unreadable epoch is missing chain state, not proof
				// that the chain never finalized. Defer.
				throw new TransientCheckException(
						"finalized ancestry epoch is not derivable for " + block.getHashAsString());
			}
			long recent = net.bigtai.server.service.CasperService.finalizedEpochOnAncestry(anchor, store,
					slotsPerEpoch, chainEpoch, BOOTSTRAP_FINALITY_LAG_EPOCHS);
			if (recent > 0) {
				return true;
			}
			// 2026-12-02: the extended walk is capped and can stop early on a
			// missing block. "No finalized epoch in the part I read" is NOT
			// "the chain never finalized": treat an incomplete scan as closed,
			// or a mature chain whose walk is truncated reopens the bootstrap
			// window and any active key could propose.
			net.bigtai.server.service.CasperService.AncestryFinality all =
					net.bigtai.server.service.CasperService.finalityOnAncestry(anchor, store,
							slotsPerEpoch, chainEpoch);
			if (all.highestFinalizedEpoch > 0) {
				return true;
			}
			return !all.complete;
		} catch (TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			// VAL-N8: an unreadable chain state must defer, not become a
			// permanent "already finalized" verdict on this node.
			throw new TransientCheckException(
					"finalized ancestry is not readable for " + block.getHashAsString(), e);
		}
	}

	/**
	 * H10: after the first finalized epoch the membership fallback is gone. A
	 * beacon whose boundary validator snapshot is missing cannot be judged yet
	 * (the elected proposer is a missing chain fact), so the caller must DEFER —
	 * a false verdict is never cached. It must not be authenticated by
	 * membership, which would accept any active key.
	 */
	private boolean bootstrapBoundarySnapshotMissing(BlockStoreInterface store, long sourceEpoch, long slot,
			Block block) {
		if (block == null || slot < 0) {
			return false;
		}
		try {
			long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
			Sha256Hash boundary = net.bigtai.server.service.RandaoService.boundaryHashForSnapshot(block, slot,
					slotsPerEpoch, store);
			if (boundary == null) {
				return true;
			}
			java.util.List<StakeRecord> snap = net.bigtai.server.service.SlotService.getValidatorSnapshot(
					sourceEpoch, boundary, store, slotsPerEpoch);
			return snap == null || snap.isEmpty();
		} catch (TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			// VAL-N8: an unreadable snapshot is a deferral, not "missing".
			throw new TransientCheckException(
					"bootstrap boundary snapshot is not readable for " + block.getHashAsString(), e);
		}
	}

	/**
	 * F-05: chain-derived convergence. This was the authentication gate before
	 * H10 and is deliberately KEPT as a separate "is the finalized seed a chain
	 * fact yet" predicate for the seed-derived election. It no longer opens or
	 * closes the authentication window: finality is one-way (see
	 * {@link #bootstrapWindow}).
	 */
	static final long BOOTSTRAP_FINALITY_LAG_EPOCHS = 4;

	static boolean finalizedSeedConvergedOnChain(long fsep, long chainEpoch, long maxLagEpochs) {
		if (fsep <= 0 || chainEpoch < 0) {
			return false;
		}
		// H-11: one-way closure. Finality AHEAD of this branch (a reorged,
		// stale or foreign marker) is not convergence: the negative difference
		// used to satisfy the lag test and closed the window on a branch that
		// had not reached that finality.
		if (fsep > chainEpoch) {
			return false;
		}
		return chainEpoch - fsep <= Math.max(0, maxLagEpochs);
	}

	/**
	 * Bootstrap-window beacon authentication: the proposer signature must
	 * verify under SOME locally-registered stake deposit's key, and the embedded
	 * attestations must be authentic. Authentication strength is preserved (only
	 * real staked keys can author beacons); slot-election enforcement resumes
	 * automatically once chain-derived snapshots become available.
	 *
	 * <p>DO NOT tighten this to the "lowest registered pubkey" proposer: on a
	 * live chain the deposit set is only eventually consistent across nodes
	 * (and in-flight beacons were produced by legitimately elected proposers),
	 * so a per-node "deterministic bootstrap proposer" disagreement rejects
	 * honest beacons and stalls the chain — observed on the 3-node prod mesh.
	 * The real fix is to WRITE the validator snapshot (see
	 * {@code ServiceVerifyReward.processConfirmedPosState}) so the bootstrap
	 * window ends and strict election takes over.
	 */
	/**
	 * C3: the bootstrap window authenticates against the ACTIVE set at
	 * {@code sourceEpoch} when the election epoch is active, not against every
	 * deposit ever made. The old set included slashed and exiting keys, so a
	 * slashed staker could publish a beacon every honest node accepted.
	 *
	 * <p>If the epoch's active set is EMPTY (cold start, before the first
	 * snapshot, or a chain whose validators are all still in their activation
	 * delay) the historical any-deposit set is used and
	 * {@link #bootstrapActiveSetEmpty()} counts it: refusing here would leave the
	 * chain with no authentication at all.
	 */
	private boolean bootstrapProposerOk(BlockStoreInterface store, net.bigtai.core.SlotData sd,
			long sourceEpoch, Block block, List<StakeRecord> electionValidators) {
		try {
			// C2: without the beacon's reward parent there is no ancestry to
			// filter the genesis seeds against, and no election set. Defer.
			if (net.bigtai.server.service.SlotService.storedRewardParent(block, store) == null) {
				return false;
			}
			java.util.List<net.bigtai.core.StakeRecord> eligible;
			// N4 (2026-11-30 review): the empty-set/genesis authentication is a
			// chain fact. The eligible set is the beacon's ancestry-derived
			// active set (the same helper the election fallback uses); if that
			// is empty, only validators SEEDED AT GENESIS (a record with no
			// STAKE block) may author the beacon. It never reads
			// getActiveStakeDeposits' unconfirmed fallback or the unfiltered
			// getAllStakeDeposits set (which includes slashed keys and deposits
			// this node merely gossiped).
			Block anchor = block != null
					? net.bigtai.server.service.SlotService.storedAncestryAnchor(block, store)
					: null;
			// H-11 (phase-2 review): eligibility is the ANCHOR'S chain epoch,
			// not the lagged election epoch. The election epoch is a slot-domain
			// lag and a deposit's activated_epoch is a chain epoch; mixing them
			// admits a validator before its activation delay.
			long eligibilityEpoch = anchor != null
					? net.bigtai.server.service.SlotService.chainEpochOfAnchor(anchor, store,
							networkParameters.getSlotsPerEpoch())
					: sourceEpoch;
			if (anchor != null && eligibilityEpoch < 0) {
				// Unknown anchor epoch: never authenticate from a set read at -1.
				throw new TransientCheckException(
						"bootstrap eligibility epoch is not derivable from the beacon ancestry");
			}
			eligible = anchor != null
					? net.bigtai.server.service.SlotService.activeStakeDepositsAtAnchor(eligibilityEpoch,
							anchor, store)
					: new java.util.ArrayList<>();
			if (eligible == null || eligible.isEmpty()) {
				// H10: the genesis-seed escape hatch exists ONLY while the
				// bootstrap window is open (no finalized epoch on the ancestry).
				// After the first finality the active set is a chain fact; an
				// empty read is missing state, not permission to authenticate a
				// genesis seed.
				if (everFinalizedOnAncestry(store, block)) {
					return false;
				}
				eligible = genesisSeedDeposits(store, anchor, networkParameters.getSlotsPerEpoch());
				BOOTSTRAP_ACTIVE_SET_EMPTY.incrementAndGet();
			}
			// F-1 (2026-12-23 review): verify the chain-elected proposer FIRST
			// when its seed is derivable, so the deterministic 1024-key cap can
			// never cut off the honest elected validator on a large active set.
			// The bootstrap window still admits any active validator afterwards
			// (the historical liveness rule), but an elected proposer is never
			// rejected merely because its pubkey sorts after the cap.
			// F-1 follow-up: the election MUST use the same set the proposer and
			// the non-bootstrap verifier use (boundary snapshot when one exists,
			// anchor active set otherwise), never the anchor set alone: an open
			// bootstrap window can coexist with a snapshot whose active set
			// differs from the anchor's.
			java.util.List<net.bigtai.core.StakeRecord> electionSet =
					(electionValidators != null && !electionValidators.isEmpty())
							? electionValidators : eligible;
			Block seedParent = net.bigtai.server.service.SlotService
					.storedRewardParent(block, store);
			if (seedParent != null) {
				try {
					byte[] mix = net.bigtai.server.service.RandaoService.seedForAncestry(
							seedParent, sd.getSlot(), networkParameters.getSlotsPerEpoch(), store);
					long electedIdx = net.bigtai.server.service.SlotService.selectProposerForSlot(
							sd.getSlot(), electionSet, mix);
					if (electedIdx >= 0 && electedIdx < electionSet.size()) {
						Boolean electedResult = verifyBootstrapCandidate(
								electionSet.get((int) electedIdx), block, sd, store);
						if (electedResult != null) {
							return electedResult;
						}
					}
				} catch (TransientCheckException e) {
					// F-2 (2026-12-23 review): an unreadable ancestry seed is
					// missing chain state. Defer instead of falling through to a
					// capped scan that would reject a signer sorting past the cap.
					throw e;
				} catch (Exception e) {
					if (isTransientFailure(e)) {
						throw new TransientCheckException(
								"bootstrap election seed read failed", e);
					}
					logger.debug("Bootstrap elected-proposer check skipped for {}: {}",
							block.getHashAsString(), e.getMessage());
				}
			}
			// Medium (12-07): a junk beacon must not force one PQ check per
			// eligible deposit without bound. The cap is deterministic (the
			// active set is derived in a stable order); a network larger than
			// this needs the snapshot election window, not the bootstrap path.
			int signatureChecks = 0;
			for (net.bigtai.core.StakeRecord dep : eligible) {
				if (dep == null || dep.getPubkey() == null || dep.isRefundLock()) {
					continue;
				}
				if (++signatureChecks > BOOTSTRAP_MAX_PROPOSER_SIGNATURE_CHECKS) {
					logger.warn("Bootstrap proposer check capped at {} deposits; beacon {} not authenticated "
							+ "in this pass", BOOTSTRAP_MAX_PROPOSER_SIGNATURE_CHECKS, block.getHash());
					break;
				}
				Boolean candidateResult = verifyBootstrapCandidate(dep, block, sd, store);
				if (candidateResult != null) {
					return candidateResult;
				}
			}
			return false;
		} catch (TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			// C-5: the bootstrap active set could not be read. Defer.
			if (isTransientFailure(e)) {
				throw new TransientCheckException("bootstrap election read failed", e);
			}
			return false;
		}
	}

	/**
	 * C2: the validators seeded at genesis, derived from the immutable genesis
	 * configuration plus the beacon's branch lifecycle facts. The old
	 * implementation filtered the node-local stake table and required a local
	 * row to exist, so two nodes holding different local rows (an unconfirmed
	 * stake, an exit, a slash, a reorg) disagreed on whether a bootstrap beacon
	 * was authentic and whether its reward outputs were valid.
	 *
	 * <p>Never read local stake rows here: the ancestry walk proves whether a
	 * configured seed is still live on the branch. When that proof is
	 * unavailable the caller defers.
	 */
	private static java.util.List<net.bigtai.core.StakeRecord> genesisSeedDeposits(
			BlockStoreInterface store, Block anchor, long slotsPerEpoch) throws Exception {
		if (anchor == null || anchor.getHash() == null) {
			throw new TransientCheckException(
					"bootstrap genesis-seed ancestry is unavailable");
		}
		long anchorChainlength;
		try {
			anchorChainlength = store.getRewardChainLength(anchor.getHash());
		} catch (TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			throw new TransientCheckException(
					"bootstrap genesis-seed chain position is not readable", e);
		}
		if (anchorChainlength < 0 && anchor.getTransactions() != null
				&& !anchor.getTransactions().isEmpty()
				&& anchor.getTransactions().get(0).getData() != null) {
			try {
				RewardInfo ri = new RewardInfo().parseChecked(
						anchor.getTransactions().get(0).getData());
				anchorChainlength = ri == null ? -1L : ri.getChainlength();
			} catch (Exception e) {
				anchorChainlength = -1L;
			}
		}
		if (anchorChainlength < 0) {
			throw new TransientCheckException(
					"bootstrap genesis-seed chain position is not derivable for "
							+ anchor.getHashAsString());
		}
		try {
			return net.bigtai.server.service.AncestryFold.bootstrapSeedRows(
					anchor.getHash(), anchorChainlength, store, slotsPerEpoch);
		} catch (TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			throw new TransientCheckException(
					"bootstrap genesis-seed lifecycle ancestry is not derivable", e);
		}
	}

	/**
	 * Authenticates one bootstrap candidate deposit: NULL means its key did not
	 * sign this beacon (keep scanning), TRUE means it verified completely, FALSE
	 * means its signature matched but the proposal content is invalid.
	 */
	private Boolean verifyBootstrapCandidate(net.bigtai.core.StakeRecord dep, Block block,
			net.bigtai.core.SlotData sd, BlockStoreInterface store) {
		if (dep == null || dep.getPubkey() == null || dep.isRefundLock()) {
			return null;
		}
		if (!verifySlotDataSignature(dep.getPubkey(), block, sd)) {
			return null;
		}
		if (!net.bigtai.server.service.RandaoService.verifyProposerReveal(dep, sd, store)) {
			return Boolean.FALSE;
		}
		boolean ok = verifyEmbeddedAttestations(block, sd, store);
		if (ok) {
			// Phase-0 instrumentation (plan/l0-consensus-redesign.md):
			// a beacon accepted because "some depositor signed it" must
			// trend to zero on a healthy mesh after C3. Non-zero here is
			// the signal, not a log line buried among thousands.
			BOOTSTRAP_ACCEPTANCES.incrementAndGet();
		}
		return ok;
	}

	private static final java.util.concurrent.atomic.AtomicLong BOOTSTRAP_ACCEPTANCES =
			new java.util.concurrent.atomic.AtomicLong();

	/** Beacons authenticated by the "any historical depositor" bootstrap rule. */
	public static long bootstrapAcceptances() {
		return BOOTSTRAP_ACCEPTANCES.get();
	}

	private static final java.util.concurrent.atomic.AtomicLong BOOTSTRAP_ACTIVE_SET_EMPTY =
			new java.util.concurrent.atomic.AtomicLong();

	/**
	 * Medium (12-07): upper bound on proposer-signature checks for one beacon
	 * during the bootstrap window. Prevents a junk beacon from doing one PQ
	 * verification per historical deposit.
	 */
	static final int BOOTSTRAP_MAX_PROPOSER_SIGNATURE_CHECKS = 1024;

	/**
	 * C3: times the bootstrap window had to fall back to "any deposit" because
	 * the epoch's active set was empty. Should only be non-zero during cold start.
	 */
	public static long bootstrapActiveSetEmpty() {
		return BOOTSTRAP_ACTIVE_SET_EMPTY.get();
	}

	/**
	 * Structural validation of a STAKE deposit block: the first transaction must
	 * be a well-formed {@code StakeDeposit} (data payload present and parseable,
	 * a BIG output of at least the minimum stake). This makes synced STAKE
	 * blocks valid inputs to the chain-derived validator set.
	 */
	private SolidityState checkStakeDepositSolidity(Block block, boolean throwExceptions,
			BlockStoreInterface store) throws BlockStoreException {
		if (block.getTransactions() == null || block.getTransactions().isEmpty()) {
			if (throwExceptions)
				throw new BlockInvalidException("STAKE block has no transactions");
			return SolidityState.getFailState();
		}
		// K4 (2026-12-07 review): a STAKE deposit is only well-defined against a
		// beacon parent (or genesis). With any other parent the activation epoch
		// derived from the parent position collapses to 0 and the per-epoch churn
		// cap is skipped, so two nodes can derive different validator sets for the
		// same block. EXIT and SLASHING already require a beacon parent; STAKE
		// must too. The formal path (store == null) cannot see the parent and only
		// checks structure; the full chain check below is authoritative.
		if (store != null) {
			Block parent;
			try {
				parent = store.get(block.getPrevBlockHash());
			} catch (Exception e) {
				// A store read failure is missing chain state, never a verdict.
				throw new net.bigtai.server.data.TransientCheckException(
						"STAKE parent is not readable", e);
			}
			if (parent == null) {
				return SolidityState.fromPrevReward(block.getPrevBlockHash(), true);
			}
			if (parent.getBlockType() != BlockType.BLOCKTYPE_BEACON
					&& parent.getBlockType() != BlockType.BLOCKTYPE_INITIAL) {
				if (throwExceptions)
					throw new BlockInvalidException("STAKE block parent is not a beacon");
				return SolidityState.getFailState();
			}
		}
		Transaction tx = block.getTransactions().get(0);
		if (!net.bigtai.server.service.StakeService.STAKE_DATA_CLASS.equals(tx.getDataClassName())
				|| tx.getData() == null) {
			if (throwExceptions)
				throw new BlockInvalidException("STAKE block transaction is not a StakeDeposit");
			return SolidityState.getFailState();
		}
		byte[][] depositParts;
		try {
			depositParts = net.bigtai.server.service.StakeService.parseStakeDepositData(tx.getData());
		} catch (Exception e) {
			if (throwExceptions)
				throw new BlockInvalidException("STAKE block deposit data is malformed", e);
			return SolidityState.getFailState();
		}
		byte[] declaredPubkey = depositParts[0];
		byte[] declaredHash = Utils.sha256hash160(declaredPubkey);
		// H2 (latest review): every post-cut STAKE, including a configured
		// genesis seed's first STAKE, must carry its 32-byte RANDAO proposer
		// commitment. An omitted commitment made the validator look like an
		// uncommitted bootstrap seed whose public, slot-dependent reveal could
		// be chosen at proposal time — reopening RANDAO election grinding.
		byte[] requiredCommitment = depositParts.length > 3 ? depositParts[3] : null;
		if (requiredCommitment == null
				|| requiredCommitment.length != net.bigtai.core.AttestationData.MAX_RANDAO_FIELD_BYTES) {
			if (throwExceptions)
				throw new BlockInvalidException(
						"STAKE deposit is missing its 32-byte RANDAO proposer commitment");
			return SolidityState.getFailState();
		}
		// H6 (2026-12-03 review): the validator key must SIGN the withdrawal
		// credentials and the funding outpoint. Without proof of possession any
		// staker could bind a victim's pubkey to attacker-controlled creds, and
		// every leak mint / slash refund for that validator would pay the
		// attacker.
		byte[] proof = depositParts.length > 2 ? depositParts[2] : null;
		if (proof == null || proof.length == 0 || tx.getInputs().isEmpty()) {
			if (throwExceptions)
				throw new BlockInvalidException("STAKE deposit carries no proof of possession");
			return SolidityState.getFailState();
		}
		try {
			TransactionInput funding = tx.getInputs().get(0);
			Sha256Hash proofHash = net.bigtai.server.service.StakeService.stakeProofHash(depositParts[1],
					funding.getOutpoint().getBlockHash(), funding.getOutpoint().getTxHash(),
					funding.getOutpoint().getIndex());
			if (!PQScriptUtils.verifyPQ(PQKey.fromPublicOnly(declaredPubkey).getPublicKeyBytes(), proof,
					proofHash)) {
				if (throwExceptions)
					throw new BlockInvalidException("STAKE proof of possession does not verify");
				return SolidityState.getFailState();
			}
		} catch (BlockInvalidException e) {
			if (throwExceptions)
				throw e;
			return SolidityState.getFailState();
		} catch (Exception e) {
			if (throwExceptions)
				throw new BlockInvalidException("STAKE proof of possession is malformed", e);
			return SolidityState.getFailState();
		}
		if (store != null) {
			// 2026-12-21 review item 34: apply silently drops a STAKE for a
			// slashed/exiting key or one that changes the withdrawal credentials.
			// The verifier must match, or the block confirms with no effect.
			// The existing generation is a function of the confirming branch
			// ancestry (slashed/exited state, credentials, activation and RANDAO
			// commitment), matching the apply path's branchAnchorBefore. Using
			// the candidate's own DAG parent let a block pick an older beacon
			// before the retirement and pass verification, while the apply path
			// judged the same block against the confirming branch. Using the
			// node-local stake row made two nodes with different branches
			// disagree. Missing ancestry defers (retryable), never Invalid.
			Sha256Hash branchAnchor = referenceBranchAnchor(block);
			net.bigtai.core.StakeRecord existing =
					net.bigtai.server.service.StakeService.stakeGenerationOnBranch(
							declaredPubkey, branchAnchor, store);
			// A released exited generation may be replaced by a new generation:
			// apply and the ancestry fold accept that re-stake once the prior
			// release epoch is finalized on the branch. Use the same shared
			// predicate here so validation does not reject a block apply accepts.
			boolean acceptedReStake = existing != null && existing.isExiting()
					&& !existing.isSlashed()
					&& net.bigtai.server.service.StakeService.stakeResteakAcceptedOnBranch(
							declaredPubkey, branchAnchor, store);
			if (stakeLifecycleRejects(existing, depositParts[1], acceptedReStake)) {
				if (throwExceptions)
					throw new BlockInvalidException(
							"STAKE deposit is for a retired key or changes its withdrawal credentials");
				return SolidityState.getFailState();
			}
			// 2026-12-23 decision 3: the RANDAO proposer commitment is fixed by
			// the first registration; match the apply rule so a top-up that
			// tries to replace it is Invalid rather than a confirmed no-op.
			// An accepted re-stake is a NEW generation and may set fresh
			// credentials and commitment, matching applyStakeBlockChanged.
			byte[] stakeCommitment = requiredCommitment;
			net.bigtai.core.StakeRecord commitmentBase = acceptedReStake ? null : existing;
			if (stakeCommitment != null && commitmentBase != null) {
				byte[] existingCommitment = commitmentBase.getRandaoCommitment();
				if (existingCommitment == null && commitmentBase.getBlockHash() != null) {
					try {
						existingCommitment = net.bigtai.server.service.StakeService
								.randaoCommitmentFromStakeBlock(store.get(commitmentBase.getBlockHash()));
					} catch (Exception e) {
						throw new TransientCheckException(
								"existing STAKE RANDAO commitment is not readable", e);
					}
				}
				if (existingCommitment != null
						&& !java.util.Arrays.equals(existingCommitment, stakeCommitment)) {
					if (throwExceptions)
						throw new BlockInvalidException(
								"STAKE deposit changes the validator RANDAO proposer commitment");
					return SolidityState.getFailState();
				}
			}
		}
		boolean foundBondedOutput = false;
		for (TransactionOutput out : tx.getOutputs()) {
			if (!out.getValue().isBIG()) {
				continue;
			}
			if (out.getValue().getValue().compareTo(net.bigtai.server.service.StakeService.MIN_STAKE) < 0) {
				continue;
			}
			// The bonded output MUST pay the declared validator pubkey so the
			// pubkey and the locked funds are bound together.
			try {
				byte[] outHash = out.getScriptPubKey().getPubKeyHash();
				if (!java.util.Arrays.equals(outHash, declaredHash)) {
					if (throwExceptions)
						throw new BlockInvalidException(
								"STAKE bonded output does not pay the declared validator pubkey");
					return SolidityState.getFailState();
				}
			} catch (BlockInvalidException e) {
				if (throwExceptions)
					throw e;
				return SolidityState.getFailState();
			} catch (Exception e) {
				if (throwExceptions)
					throw new BlockInvalidException("STAKE bonded output script is not P2PKH", e);
				return SolidityState.getFailState();
			}
			foundBondedOutput = true;
			break;
		}
		if (!foundBondedOutput) {
			if (throwExceptions)
				throw new BlockInvalidException("STAKE block has no bonded BIG output of minimum stake");
			return SolidityState.getFailState();
		}
		return SolidityState.getSuccessState();
	}

	/**
	 * Exact-shaped CROSSTANGLE protocol exemption shared by the legacy block
	 * gate and the per-transaction v1 fee market.
	 */
	private boolean computeCrosstangleFeeExempt(Block block, BlockStoreInterface store)
			throws BlockStoreException {
		if (block == null || !BlockType.BLOCKTYPE_CROSSTANGLE.equals(block.getBlockType())) {
			return false;
		}
		// 2026-12-19 review item 14: an anchor exempts the block only while the
		// block is exactly that protocol message.
		boolean crossChainMintBlock = false;
		if (block.getTransactions() != null && block.getTransactions().size() == 1) {
			Transaction only = block.getTransactions().get(0);
			crossChainMintBlock = only != null && !only.isCoinBase()
					&& only.getInputs().isEmpty() && !only.getOutputs().isEmpty();
		}
		return (countLayerAnchors(block) == 1 && isSoleAnchorMessage(block))
				|| isVaultSpend(block, networkParameters, store)
				|| isSoleBridgeUpdateMessage(block)
				|| crossChainMintBlock;
	}

	/**
	 * v1 fee schedule per-transaction and per-block ceilings. Returns false
	 * (or throws when throwExceptions) on any violation; legacy chains skip it.
	 */
	private boolean validateFeeScheduleCaps(Block block, boolean throwExceptions)
			throws BlockStoreException {
		if (networkParameters == null || !networkParameters.isFeeScheduleActive()) {
			return true;
		}
		net.bigtai.core.FeeSchedule schedule = networkParameters.getFeeSchedule();
		long totalWeight = 0L;
		long totalPersistent = 0L;
		for (Transaction tx : block.getTransactions()) {
			try {
				net.bigtai.core.TransactionFeePolicy.Breakdown b =
						net.bigtai.core.TransactionFeePolicy.analyze(tx, schedule);
				totalWeight = Math.addExact(totalWeight, b.weight());
				totalPersistent = Math.addExact(totalPersistent, b.persistentPayloadBytes());
			} catch (net.bigtai.core.TransactionFeePolicy.InvalidFeeTransaction
					| ArithmeticException e) {
				if (throwExceptions)
					throw new InvalidTransactionException("fee policy rejects transaction: " + e.getMessage());
				return false;
			}
		}
		long blockBytes = block.bitcoinSerialize().length;
		if (blockBytes > schedule.getMaxBlockBytes()) {
			if (throwExceptions)
				throw new InvalidTransactionException("block exceeds maxBlockBytes: " + blockBytes
						+ " > " + schedule.getMaxBlockBytes());
			return false;
		}
		if (totalPersistent > schedule.getMaxBlockPersistentBytes()) {
			if (throwExceptions)
				throw new InvalidTransactionException("block exceeds maxBlockPersistentBytes: "
						+ totalPersistent + " > " + schedule.getMaxBlockPersistentBytes());
			return false;
		}
		if (totalWeight > schedule.getMaxBlockWeight()) {
			if (throwExceptions)
				throw new InvalidTransactionException("block exceeds maxBlockWeight: " + totalWeight
						+ " > " + schedule.getMaxBlockWeight());
			return false;
		}
		return true;
	}

	/**
	 * Enforce one non-exempt transaction's own fee under the v1 schedule.
	 * Returns false (or throws when throwExceptions) when the BIG surplus after
	 * escrow/bridge-burn separation is below the policy's required fee.
	 */
	private boolean checkScheduledFee(Block block, Transaction tx,
			Map<String, Coin> valueIn, Map<String, Coin> valueOut,
			net.bigtai.core.FeeSchedule schedule, long settlementChainlength,
			boolean throwExceptions) throws BlockStoreException {
		net.bigtai.core.TransactionFeePolicy.Breakdown b;
		try {
			b = net.bigtai.core.TransactionFeePolicy.analyze(tx, schedule);
		} catch (net.bigtai.core.TransactionFeePolicy.InvalidFeeTransaction e) {
			if (throwExceptions)
				throw new InvalidTransactionException("fee policy rejects transaction "
						+ tx.getHash() + ": " + e.getMessage());
			return false;
		}
		Coin bigIn = valueIn.get(NetworkParameters.BIGT_AI_TOKENID_STRING);
		Coin bigOut = valueOut.get(NetworkParameters.BIGT_AI_TOKENID_STRING);
		java.math.BigInteger feeSurplus = net.bigtai.server.fee.TransactionFeeAccounting.feeSurplus(
				tx,
				bigIn == null ? java.math.BigInteger.ZERO : bigIn.getValue(),
				bigOut == null ? java.math.BigInteger.ZERO : bigOut.getValue(),
				networkParameters, settlementChainlength);
		if (feeSurplus.compareTo(b.requiredFee()) < 0) {
			String message = "insufficient fee for transaction " + tx.getHash()
					+ ": required fee " + b.requiredFee() + " (base " + b.baseFee()
					+ " + weight " + b.weightFee() + " for billableWeight "
					+ b.billableWeight() + "), paid " + feeSurplus;
			if (throwExceptions)
				throw new VerificationException.NoFeeException(message);
			return false;
		}
		return true;
	}

	/**
	 * Batch producer shortcut parity: every non-exempt transaction in a batch
	 * block pays its own fee and meets the same resource ceilings. The UTXO
	 * values needed for the surplus are resolved from the store; the expensive
	 * script pass remains on the full verifier path.
	 */
	private boolean enforceFeeScheduleBatchFees(Block block, BlockStoreInterface store,
			boolean throwExceptions) throws BlockStoreException {
		if (networkParameters == null || !networkParameters.isFeeScheduleActive()) {
			return true;
		}
		net.bigtai.core.FeeSchedule schedule = networkParameters.getFeeSchedule();
		long settlementChainlength = Math.max(0L, authoritativeChainlength(block, store));
		boolean crosstangleFeeExempt = computeCrosstangleFeeExempt(block, store);
		for (Transaction tx : block.getTransactions()) {
			if (tx.isCoinBase()) {
				continue;
			}
			boolean exempt = net.bigtai.server.fee.FeeExemption.isProtocolExempt(
					block, tx, false, false, crosstangleFeeExempt);
			if (exempt) {
				continue;
			}
			Map<String, Coin> valueIn = new HashMap<>();
			Map<String, Coin> valueOut = new HashMap<>();
			if (tx.getInputs() != null) {
				for (TransactionInput in : tx.getInputs()) {
					Coin inValue = null;
					TransactionOutput connected = in.getOutpoint().getConnectedOutput();
					if (connected != null) {
						inValue = connected.getValue();
					} else {
						UTXO utxo = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
								in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
						if (utxo == null) {
							if (throwExceptions)
								throw new InvalidTransactionException(
										"batch fee check input UTXO missing: " + in.getOutpoint());
							return false;
						}
						inValue = utxo.getValue();
					}
					if (inValue != null) {
						String key = Utils.HEX.encode(inValue.getTokenid());
						valueIn.merge(key, inValue, Coin::add);
					}
				}
			}
			if (tx.getOutputs() != null) {
				for (TransactionOutput out : tx.getOutputs()) {
					valueOut.merge(Utils.HEX.encode(out.getValue().getTokenid()),
							out.getValue(), Coin::add);
				}
			}
			// Input-bearing transactions (including fee-exempt protocol ones)
			// must conserve every token on the batch producer shortcut too.
			if (tx.getInputs() != null && !tx.getInputs().isEmpty()) {
				checkValueConservation(valueIn, valueOut);
			}
			if (!checkScheduledFee(block, tx, valueIn, valueOut, schedule,
					settlementChainlength, throwExceptions)) {
				return false;
			}
		}
		return true;
	}

	/** 2026-12-21 item 15: the consensus per-transaction size ceiling. */
	public static boolean transactionTooLarge(Transaction tx) {
		if (tx == null) {
			return false;
		}
		// A constructed tx may not have computed its length yet; serialization
		// does, and the size check runs before any signature work.
		return tx.bitcoinSerialize().length > NetworkParameters.MAX_TX_BYTES;
	}

	/** 2026-12-21 item 34: the same lifecycle rule applyStakeBlock enforces. */
	static boolean stakeLifecycleRejects(net.bigtai.core.StakeRecord existing, byte[] credentials) {
		return stakeLifecycleRejects(existing, credentials, false);
	}

	/**
	 * Lifecycle rejection with the shared finalized-release re-stake rule.
	 * {@code acceptedReStake} is true only when the prior exited (never
	 * slashed) generation's withdrawal release is finalized on the candidate's
	 * branch at the verifier's anchor, matching {@code stakeAcceptedOnBranch}.
	 */
	static boolean stakeLifecycleRejects(net.bigtai.core.StakeRecord existing, byte[] credentials,
			boolean acceptedReStake) {
		if (existing == null) {
			return false;
		}
		if (existing.isSlashed()) {
			return true;
		}
		if (existing.isExiting() && !acceptedReStake) {
			return true;
		}
		if (acceptedReStake) {
			return false;
		}
		return !net.bigtai.server.service.StakeService.isGenesisSeed(existing)
				&& !net.bigtai.server.service.StakeService.sameCredentials(
						existing.getWithdrawalCredentials(), credentials);
	}

	/** Result of recomputing the accepted-reference fee total. */
	static final class ReferenceFeeCheck {
		final java.math.BigInteger total;
		final Sha256Hash missing;

		ReferenceFeeCheck(java.math.BigInteger total, Sha256Hash missing) {
			this.total = total == null ? java.math.BigInteger.ZERO : total;
			this.missing = missing;
		}
	}

	/**
	 * Recomputes the fee total over the accepted reference verdict. A vetoed
	 * reference contributes nothing and needs no block bytes; an accepted
	 * branch-recorded reference uses its recorded fee and evaluation height.
	 * Only an unrecorded accepted reference needs the body.
	 */
	static ReferenceFeeCheck computeReferenceFees(Block block, RewardInfo ri,
			ReferenceVerdicts.Result refVerdict, long cutoffHeight,
			java.util.Set<Sha256Hash> prevRewarded, BlockStoreInterface store,
			NetworkParameters networkParameters) throws Exception {
		java.math.BigInteger expected = java.math.BigInteger.ZERO;
		for (Sha256Hash h : ri.getBlocks()) {
			// 2026-12-23 review item 4/8: consume the ONE reference verdict
			// evaluated at the beacon's chainlength. A vetoed reference
			// contributes no fee and no reward, and its recorded branch verdict
			// must be usable on a pruned node without loading old block bytes.
			if (!refVerdict.isAccepted(h)) {
				continue;
			}
			// H9 (2026-12-03 review): do NOT require the referenced block to be
			// confirmed already — THIS beacon is what confirms it. A missing
			// evaluation row is still a missing dependency.
			net.bigtai.core.BlockEvaluation be = store.getBlockEvaluationsByhashs(h);
			if (be == null) {
				return new ReferenceFeeCheck(expected, h);
			}
			java.math.BigInteger fee = refVerdict.feeSurplus(h);
			Block referenced = null;
			long referencedHeight;
			if (fee != null) {
				// A branch-recorded accepted reference carries its fee; the
				// evaluation row carries its height. Neither requires the
				// pruned body bytes.
				referencedHeight = be.getHeight();
			} else {
				referenced = store.get(h);
				if (referenced == null) {
					return new ReferenceFeeCheck(expected, h);
				}
				referencedHeight = referenced.getHeight();
			}
			if (prevRewarded.contains(h)) {
				throw new InvalidTransactionException(
						"Epoch reward beacon re-rewards a previously rewarded block");
			}
			if (cutoffHeight > 0 && referencedHeight <= cutoffHeight) {
				throw new InvalidTransactionException(
						"Epoch reward beacon references a block outside the epoch window");
			}
			// Ancestry: a rewarded block must be BELOW the beacon's own height
			// (a strict predecessor in the DAG), so the height cutoff is a sound
			// lower bound on what may be rewarded.
			if (referencedHeight >= block.getHeight()) {
				throw new InvalidTransactionException(
						"Epoch reward beacon references a block at or above its own height");
			}
			if (fee == null) {
				try {
					fee = net.bigtai.server.service.SlotService.computeFeeSurplus(
							referenced, store, networkParameters, ri.getChainlength());
				} catch (BlockInvalidException e) {
					throw e;
				} catch (BlockStoreException e) {
					// Missing input UTXO — the node is behind; defer.
					return new ReferenceFeeCheck(expected, h);
				}
			}
			expected = expected.add(fee);
		}
		return new ReferenceFeeCheck(expected, null);
	}

	public SolidityState checkFullRewardSolidity(Block block, BlockWrap storedPrev, BlockWrap storedPrevBranch,
			long height, boolean throwExceptions, BlockStoreInterface store) throws BlockStoreException {
		return checkFullRewardSolidityInternal(block, storedPrev, storedPrevBranch, height, throwExceptions,
				ReferenceVerdicts.validationView(store, this));
	}

	private SolidityState checkFullRewardSolidityInternal(Block block, BlockWrap storedPrev, BlockWrap storedPrevBranch,
			long height, boolean throwExceptions, BlockStoreInterface store) throws BlockStoreException {
		List<Transaction> transactions = block.getTransactions();
		long __rs = 0, __rdStart = 0, __sigMs = 0, __slotDataMs = 0, __depMs = 0;

		// A chain-connected reward (BEACON) block always carries a RewardInfo
		// in its first transaction (SlotService beacon: exactly 1 tx). The
		// epoch reward block additionally carries coinbase-style reward-output
		// transactions (one per validator) after the RewardInfo tx.
		if (transactions.isEmpty()) {
			if (throwExceptions)
				throw new IncorrectTransactionCountException();
			return SolidityState.getFailState();
		}

		// 2026-12-21 review item 3 (decision 5a): a beacon has no use for the
		// transaction witness fields, and the block merkle root commits them. A
		// third party could otherwise mutate a confirmed beacon's dataSignature,
		// change its block hash while the proposer commitment stayed valid, and
		// publish a higher-hash same-slot variant. Reject them outright.
		for (Transaction beaconTx : transactions) {
			if (beaconTx != null && (nonEmpty(beaconTx.getDataSignature())
					|| nonEmpty(beaconTx.getPqSignatureBundle()))) {
				if (throwExceptions)
					throw new InvalidTransactionDataException(
							"beacon transactions must not carry witness signatures");
				return SolidityState.getFailState();
			}
		}

		// No output creation in the RewardInfo transaction itself
		if (!transactions.get(0).getOutputs().isEmpty()) {
			if (throwExceptions)
				throw new TransactionOutputsDisallowedException();
			return SolidityState.getFailState();
		}

		if (transactions.get(0).getData() == null) {
			if (throwExceptions)
				throw new MissingTransactionDataException();
			return SolidityState.getFailState();
		}

		// Reward-output transactions (epoch reward block) must be coinbase-like:
		// no inputs, no data, only freshly minted outputs. The SlotData tx
		// (which carries slot/fee-pool info) is exempt.
		boolean hasRewardOutputs = false;
		boolean slotDataSeen = false;
		for (int i = 1; i < transactions.size(); i++) {
			Transaction rewardTx = transactions.get(i);
			if (net.bigtai.core.SlotDataCodec.isSlotData(rewardTx.getDataClassName())) {
				// VAL-2: exactly one SlotData carrier per beacon.
				if (slotDataSeen) {
					if (throwExceptions)
						throw new IncorrectTransactionCountException();
					return SolidityState.getFailState();
				}
				slotDataSeen = true;
				// C-7: the SlotData carrier is data-only.
				if (!rewardTx.getInputs().isEmpty() || !rewardTx.getOutputs().isEmpty()) {
					if (throwExceptions)
						throw new IncorrectTransactionCountException();
					return SolidityState.getFailState();
				}
				continue;
			}
			if (!rewardTx.getInputs().isEmpty() || rewardTx.getData() != null || rewardTx.getOutputs().isEmpty()) {
				if (throwExceptions)
					throw new IncorrectTransactionCountException();
				return SolidityState.getFailState();
			}
			hasRewardOutputs = true;
		}

		// C2: a beacon whose reward parent is not stored yet cannot be judged:
		// the elected-proposer set is a function of that ancestry. DEFER instead
		// of running (and caching) a verdict derived from an empty set.
		Block __rewardParent = net.bigtai.server.service.SlotService.storedRewardParent(block, store);
		if (__rewardParent == null) {
			// C3: this deferral precedes the proposer and SlotData checks, so the
			// beacon is not proven. Do not give it a reward row.
			return SolidityState.fromUnprovenProposer(block.getPrevBlockHash());
		}

		// C2 (2026-12-03 review): the block HEIGHT is a chain fact. It used to
		// be unchecked, so one elected beacon with height -5 (or +1000) made
		// every following beacon's window/solidity logic misbehave and could
		// mint a fee twice. Require height == max(parent, parentBranch) + 1
		// when both DAG parents are available; a missing parent is a dependency
		// problem (deferred by the DAG check), not a height violation. The
		// reward parent is NOT a height parent: a beacon may build on a newer
		// DAG tip than its reward parent.
		if (block.getHeight() < 0) {
			if (throwExceptions)
				throw new BlockInvalidException("Beacon height is negative");
			return SolidityState.getFailState();
		}
		if (storedPrev != null && storedPrevBranch != null) {
			// A beacon's height is also raised by its reward parent (the
			// producer's height = max(reward parent, DAG parents) + 1), so the
			// reward position is part of the height fact. Non-beacon blocks have
			// no reward parent.
			long __parentHeight = Math.max(storedPrev.getBlock().getHeight(),
					storedPrevBranch.getBlock().getHeight());
			if (__rewardParent != null) {
				__parentHeight = Math.max(__parentHeight, __rewardParent.getHeight());
			}
			if (!heightFollowsParent(block.getHeight(), __parentHeight)) {
				if (throwExceptions)
					throw new BlockInvalidException("Beacon height " + block.getHeight()
							+ " does not follow its parents (" + (__parentHeight + 1) + ")");
				return SolidityState.getFailState();
			}
		}

		// C-1: a beacon for a slot beyond the skewed wall clock is deferred, not
		// rejected: this node may still be behind, or its clock behind the
		// proposer's by up to the bounded skew. The slot sequence check stays.
		try {
			net.bigtai.core.SlotData __sd = net.bigtai.core.SlotDataCodec.of(block);
			if (__sd != null && __sd.getSlot() > net.bigtai.server.service.SlotService.slotUpperBound()) {
				FUTURE_SLOTS_REFUSED.incrementAndGet();
				// C3: a far-future beacon that has not passed the proposer check
				// must never acquire a GHOST reward row.
				return SolidityState.fromUnprovenProposer(block.getPrevBlockHash());
			}
		} catch (java.io.IOException e) {
			// A malformed SlotData is decided by the integrity check below.
		}

		// C-8: the slot sequence is a chain fact. An ahead slot is deferred
		// above (C-1), but a beacon that does not advance past its parent's slot
		// — or whose declared epoch disagrees with its slot — is invalid on
		// every node, including during reorg adoption. Reject it before the
		// authenticity fallback can defer it.
		//
		// C1 (2026-12-03 review): this check MUST run before the proposer-
		// authenticity fallback. The fallback used to return MissingCalculation
		// for ANY locally-registered staker, so a non-elected signer got a
		// reward row (and fork-choice weight) before the slot order was even
		// considered.
		if (!beaconSlotSequenceValid(block, store)) {
			if (throwExceptions)
				throw new BlockInvalidException("Beacon does not advance the slot sequence");
			return SolidityState.getFailState();
		}

		// C-9: the SlotData parent hash and the header time are chain facts
		// bound to the declared slot. A mismatch is INVALID on every node — do
		// not let the authentic-author reorg leniency defer it.
		try {
			net.bigtai.core.SlotData __bind = net.bigtai.core.SlotDataCodec.of(block);
			if (__bind != null && !beaconSlotBindingValid(block, __bind, store)) {
				if (throwExceptions)
					throw new BlockInvalidException("Beacon SlotData does not match its parent or slot window");
				return SolidityState.getFailState();
			}
		} catch (TransientCheckException e) {
			// VAL-N3 (2026-12-11 review): the window/binding check could not
			// read chain state. Defer, exactly like the proposer and SlotData
			// checks below; a read failure must never become a FailState.
			logger.warn("beacon {} slot binding could not read chain state: {}",
					block.getHashAsString(), e.getMessage());
			return SolidityState.fromUnprovenProposer(block.getPrevBlockHash());
		} catch (java.io.IOException e) {
			// malformed SlotData is decided by the integrity check below
		}

		// The beacon must be AUTHENTICATED: the declared proposer's signature
		// over the SlotData binds the slot and fee pool. Without
		// it, anyone could publish a beacon declaring any slot/fee-pool and
		// mint arbitrary value or confirm arbitrary DAG blocks. Enforced for
		// EVERY beacon, not only when the beacon mints.
		long __rsStart = System.currentTimeMillis();
		boolean __psok;
		try {
			__psok = cachedCheck(PROPOSER_SIG_CACHE, verificationCacheKey(block, store),
					() -> verifyProposerSignature(block, store),
					() -> electionDecidable(block, store));
		} catch (TransientCheckException e) {
			// C-5: a store failure is not a verdict. Keep the block queued and
			// retry; marking it Invalid here permanently forks this node off the
			// mesh for a block every other node accepted.
			logger.warn("beacon {} proposer check could not read chain state: {}",
					block.getHashAsString(), e.getMessage());
			return SolidityState.fromUnprovenProposer(block.getPrevBlockHash());
		}
		__sigMs = System.currentTimeMillis() - __rsStart;
		if (!__psok) {
			if (throwExceptions)
				throw new BlockInvalidException("Beacon is not signed by a valid proposer");
			if (beaconAuthenticUnderLocalDeposit(block, store)) {
				// The strict expected proposer (validator snapshot + ancestry
				// selection seed) disagrees with this node's election state, yet
				// the beacon IS signed by a registered staker. C-8: that is NOT
				// permission to accept it during a reorg — a losing branch would
				// otherwise be adoptable by a staker who was never elected for
				// its slots. C1: DEFER (retryable missing state) so the beacon
				// connects only once the election state converges, and suppress
				// the reward row meanwhile so it cannot become a GHOST child.
				return SolidityState.fromUnprovenProposer(block.getPrevBlockHash());
			} else {
				return SolidityState.getFailState();
			}
		}

		// SlotData integrity for every beacon carrying SlotData: slot sanity,
		// elected-proposer signature and embedded-attestation authenticity.
		__rdStart = System.currentTimeMillis();
		final Block __blk = block;
		final BlockStoreInterface __st = store;
		boolean __rok;
		try {
			__rok = cachedCheck(SLOTDATA_CACHE, verificationCacheKey(block, store),
					() -> verifyBeaconSlotData(__blk, __st),
					() -> electionDecidable(block, store));
		} catch (TransientCheckException e) {
			logger.warn("beacon {} SlotData check could not read chain state: {}",
					block.getHashAsString(), e.getMessage());
			return SolidityState.fromUnprovenProposer(block.getPrevBlockHash());
		}
		__slotDataMs = System.currentTimeMillis() - __rdStart;
		if (!__rok) {
			if (throwExceptions)
				throw new BlockInvalidException("Beacon has invalid SlotData");
			if (beaconAuthenticUnderLocalDeposit(block, store)) {
				// C-8: same rule as the proposer signature above — authentic
				// authorship does not authorize a reorg to adopt a beacon that
				// the winning branch's election did not select. Defer, never
				// accept under reorg leniency. C3: the SlotData check has not
				// passed, so no reward row may be created.
				return SolidityState.fromUnprovenProposer(block.getPrevBlockHash());
			} else {
				return SolidityState.getFailState();
			}
		}

		// Every reward output must pay a validator that is part of THIS beacon's
		// chain, so a malicious proposer cannot mint to arbitrary addresses.
		// H5 (2026-12-03 review): the eligible set is read from the beacon's own
		// reward ancestry, never from this node's mutable stake table. A
		// competing branch's STAKE may be absent from (or unconfirmed in) the
		// local table; using it made that branch's reward beacon Fail here only,
		// turning a partition into a permanent one.
		try {
			long __depStart = System.currentTimeMillis();
			java.util.Set<String> depositorAddresses = new java.util.HashSet<>();
			java.util.List<net.bigtai.core.StakeRecord> __eligible = null;
			// H6 (2026-12-04 review): a store read failure must DEFER, not
			// silently fall back to the genesis seeds or an empty set. Those
			// fallbacks change the verdict (a reward to a legitimate current
			// validator is then read as "not a known validator"), so the
			// exception is allowed to reach the outer catch below.
			long __chainEpoch = net.bigtai.server.service.SlotService.chainEpochOfAnchor(__rewardParent,
					store, networkParameters.getSlotsPerEpoch());
			if (__chainEpoch < 0) {
				// Unknown epoch: reading the set at -1 would authorize a
				// different validator set. Defer via the catch below.
				throw new TransientCheckException(
						"reward recipient epoch is not derivable from the beacon ancestry");
			}
			__eligible = net.bigtai.server.service.SlotService.seatValidatorsForEpoch(__chainEpoch,
					__rewardParent.getHash(), store, networkParameters.getSlotsPerEpoch());
			if (__eligible == null || __eligible.isEmpty()) {
				// VAL-N10 (2026-12-15 review): the genesis-seed fallback is a
				// bootstrap rule only. After the chain has finalized, an empty
				// ancestry set is missing state and must defer, not authorize a
				// payout to seeds.
				if (everFinalizedOnAncestry(store, block)) {
					throw new TransientCheckException(
							"reward recipient set is empty after finality for " + block.getHashAsString());
				}
				__eligible = genesisSeedDeposits(store, __rewardParent,
					networkParameters.getSlotsPerEpoch());
			}
			for (net.bigtai.core.StakeRecord v : __eligible) {
				if (v == null || v.getPubkey() == null || v.isRefundLock()) {
					continue; // a refund lock is not a depositor
				}
				depositorAddresses.add(net.bigtai.core.Address
						.fromHash160(networkParameters, Utils.sha256hash160(v.getPubkey())).toBase58());
			}
			__depMs = System.currentTimeMillis() - __depStart;
			for (int i = 1; i < transactions.size(); i++) {
				for (TransactionOutput out : transactions.get(i).getOutputs()) {
					String toAddr = null;
					try {
						toAddr = out.getScriptPubKey().getToAddress(networkParameters).toBase58();
					} catch (Exception e) {
						if (throwExceptions)
							throw new InvalidTransactionException(
									"Epoch reward output is not payable to a standard address");
						return SolidityState.getFailState();
					}
					if (!depositorAddresses.contains(toAddr)) {
						if (throwExceptions)
							throw new InvalidTransactionException(
									"Epoch reward output is not payable to a known validator");
						return SolidityState.getFailState();
					}
				}
			}
		} catch (InvalidTransactionException e) {
			// A malformed/unauthorized reward output is a deterministic verdict,
			// not a store error: never turn it into a retry loop.
			if (throwExceptions)
				throw e;
			return SolidityState.getFailState();
		} catch (Exception e) {
			// C-5/H6: a DB error while checking recipients says nothing about the
			// block. Defer and retry; a FailState here is permanent and forks the
			// node off a block its peers accepted.
			if (throwExceptions)
				throw new MissingDependencyException("Epoch reward recipient check could not read chain state");
			return SolidityState.fromMissingCalculation(block.getPrevBlockHash());
		}

		logger.info("rewardSolidity split: sig={}ms slotData={}ms dep={}ms", __sigMs, __slotDataMs, __depMs);
		// Check that the tx has correct data
		RewardInfo rewardInfo = new RewardInfo().parseChecked(transactions.get(0).getData());

		// Exact mint validation: the proposer commits the fee-pool snapshot in
		// the beacon's SlotData; the reward outputs must EXACTLY equal it, must
		// not exceed the total active stake (a protocol cap), and a DB failure
		// here is fail-closed (reject), never a bypass.
		java.math.BigInteger rewardTotal = java.math.BigInteger.ZERO;
		for (int i = 1; i < transactions.size(); i++) {
			for (TransactionOutput out : transactions.get(i).getOutputs()) {
				if (out.getValue().isBIG()) {
					rewardTotal = rewardTotal.add(out.getValue().getValue());
				}
			}
		}
		try {
			// Compute the SAME selection and verdict as proposal and
			// confirmation. A declared reference omitted by selection is
			// deferred, not confirmed, so its unavailable/unconfirmed funding
			// source must not invalidate or stall this beacon.
			ReferenceVerdicts.Result refVerdict;
			try {
				refVerdict = SettlementReferences.resolveForValidation(rewardInfo.getBlocks(),
						networkParameters.orderSettlementChain(), rewardInfo.getChainlength(),
						rewardInfo.getPrevRewardHash(), store, this, null).verdict();
			} catch (VerificationException.MissingDependencyException missing) {
				// Never probe every reference body here: a pruned recorded
				// reference is not a missing dependency, and the reward check
				// only needs a retryable missing state.
				return SolidityState.fromMissingCalculation(rewardInfo.getPrevRewardHash());
			} catch (TransientCheckException transientFailure) {
				return SolidityState.fromMissingCalculation(rewardInfo.getPrevRewardHash());
			} catch (BlockInvalidException invalid) {
				if (throwExceptions)
					throw invalid;
				return SolidityState.getFailState();
			} catch (BlockStoreException readFailure) {
				return SolidityState.fromMissingCalculation(rewardInfo.getPrevRewardHash());
			}
			// C1 (2026-12-06 review): validate only the references this beacon
			// will actually settle against its own reward ancestry. The old
			// check read this node's spend state and the full declared set, so
			// a valid beacon from a competing branch was marked Invalid forever
			// and a deferred reference's missing/unconfirmed source could stall
			// or invalidate the beacon. Missing chain data defers; only a
			// conflict that is a fact of the beacon's branch is Invalid.
			if (!SettlementReferences.validateDeclaredForValidation(refVerdict.accepted(),
					rewardInfo.getPrevRewardHash(), block.getHash(), store, this)) {
				throw new InvalidTransactionException(
						"Epoch reward beacon declares conflicting settlement references");
			}
			// H-b (latest review): the "declared set equals the deterministic
			// selection" comparison was dropped. Selection is a function of the
			// PRODUCER's candidate pool, which a validator cannot reconstruct;
			// comparing select(declared) with declared is a tautology at the
			// size bound and, on ORDER, re-read node-local confirmation flags.
			// Conflicts and the size bound above remain the validation rules.
			java.math.BigInteger activeStake = java.math.BigInteger.ZERO;
			// L0-5: the cap is the active stake of THIS beacon's chain epoch on
			// its own ancestry, not of this node's local tip with its mutable
			// slashed/exiting/confirmed columns. An empty set applies no cap.
			for (net.bigtai.core.StakeRecord v : net.bigtai.server.service.SlotService
					.seatValidatorsForEpoch(
							rewardInfo.getChainlength() / networkParameters.getSlotsPerEpoch(),
							rewardInfo.getPrevRewardHash(), store,
							networkParameters.getSlotsPerEpoch())) {
				activeStake = activeStake.add(v.getAmount());
			}
			// Deterministic recomputation: the reward must equal the sum of fee
			// surpluses over the CONFIRMED blocks this beacon references in
			// RewardInfo.getBlocks — a pure function of chain state. Missing
			// data (a referenced block, its confirmation, or an input UTXO that
			// is not yet available locally) DEFERS with a solidity-missing state
			// so a lagging node never permanently rejects a valid beacon; only a
			// provable mismatch (null block set, out-of-window or already-
			// rewarded block, wrong reward total) rejects.
			if (hasRewardOutputs) {
				RewardInfo ri = new RewardInfo().parseChecked(transactions.get(0).getData());
				if (ri == null || ri.getBlocks() == null) {
					throw new InvalidTransactionException(
							"Epoch reward beacon has no referenced block set to recompute against");
				}
				// K2 (2026-12-04 review): the payout is computed over the bounded
				// deterministic settlement set. A beacon that claims to pay for
				// more references than the confirmation pass can ever settle
				// (MAX_PER_CYCLE) is invalid at validation instead of failing
				// later at confirm, where the F1 accepted-set check would wedge.
				if (ri.getBlocks().size() > SettlementReferences.MAX_PER_CYCLE) {
					throw new InvalidTransactionException("Epoch reward beacon references "
							+ ri.getBlocks().size() + " blocks, above the per-cycle limit of "
							+ SettlementReferences.MAX_PER_CYCLE);
				}
				// Lower bound: the previous reward cutoff. If it cannot be
				// computed the node is behind — defer, never accept windowless.
				long cutoffHeight = 0;
				try {
					net.bigtai.server.service.base.ServiceBaseConnect sbc = newServiceBaseConnect();
					cutoffHeight = sbc.getRewardCutoffHeight(ri.getPrevRewardHash(), store);
				} catch (Exception e) {
					return SolidityState.fromPrevReward(ri.getPrevRewardHash(), true);
				}
				// The reward must be DISJOINT from the rewarded sets of the
				// preceding beacons within the cutoff window (walked back the
				// reward chain). Any block rewarded more than CHAINLENGTH_CUTOFF
				// beacons ago is already excluded by the height cutoff below, so
				// the walk is bounded to the last ~40 beacons — O(1) per beacon
				// validation, not O(chain length).
				// Bound the walk by ITERATION COUNT (CHAINLENGTH_CUTOFF), not by
				// beacon height, so it is correct regardless of whether a
				// referenced block is an ancestor of the beacon that rewarded it.
				// Reaching the budget is CLEAN termination (the last 40 beacons
				// are fully covered; older ones are excluded by the height
				// cutoff); only genuinely incomplete walks defer.
				java.util.Set<Sha256Hash> prevRewarded = new java.util.HashSet<>();
				java.util.Set<Sha256Hash> visitedBeacons = new java.util.HashSet<>();
				Sha256Hash cursor = ri.getPrevRewardHash();
				int walkCount = 0;
				boolean terminatedCleanly = false;
				while (cursor != null && walkCount < net.bigtai.params.NetworkParameters.CHAINLENGTH_CUTOFF) {
					walkCount++;
					if (!visitedBeacons.add(cursor)) {
						return SolidityState.fromPrevReward(cursor, true); // cycle — defer
					}
					Block prevBeacon = store.get(cursor);
					if (prevBeacon == null) {
						return SolidityState.fromPrevReward(cursor, true);
					}
					if (prevBeacon.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
						terminatedCleanly = true;
						break; // genesis — no prior rewards
					}
					RewardInfo prevRi;
					try {
						prevRi = new RewardInfo().parseChecked(prevBeacon.getTransactions().get(0).getData());
					} catch (Exception e) {
						return SolidityState.fromPrevReward(cursor, true);
					}
					if (prevRi == null) {
						return SolidityState.fromPrevReward(cursor, true);
					}
					if (prevRi.getBlocks() != null
							&& net.bigtai.server.service.SlotService.isEpochStartBeacon(prevBeacon, prevRi,
									networkParameters.getSlotsPerEpoch())) {
						// Only EPOCH-START beacons reward blocks (signed slot %
						// slotsPerEpoch == 0); a block referenced/confirmed by a mid-epoch
						// beacon is not yet rewarded and remains eligible for
						// this epoch's payout. A declared-but-vetoed reference was
						// never confirmed/rewarded and must not consume a fee slot.
						prevRewarded.addAll(ReferenceVerdicts.acceptedReferencesOnBranchForValidation(
								store, cursor, prevRi.getBlocks(), this));
					}
					cursor = prevRi.getPrevRewardHash();
				}
				if (walkCount >= net.bigtai.params.NetworkParameters.CHAINLENGTH_CUTOFF) {
					terminatedCleanly = true; // budget reached — covered the window
				}
				if (!terminatedCleanly) {
					return SolidityState.fromPrevReward(ri.getPrevRewardHash(), true);
				}
					java.math.BigInteger expectedFromBlocks = java.math.BigInteger.ZERO;
					ReferenceFeeCheck feeCheck = computeReferenceFees(block, ri, refVerdict,
							cutoffHeight, prevRewarded, store, networkParameters);
					if (feeCheck.missing != null) {
						return SolidityState.fromReferenced(feeCheck.missing, true);
					}
					expectedFromBlocks = expectedFromBlocks.add(feeCheck.total);
				if (expectedFromBlocks.compareTo(java.math.BigInteger.valueOf(Long.MAX_VALUE)) > 0) {
					if (throwExceptions)
						throw new InvalidTransactionException(
								"Epoch fee pool exceeds the bounded SlotData.feePool value: "
										+ expectedFromBlocks);
					return SolidityState.getFailState();
				}
				if (rewardTotal.compareTo(expectedFromBlocks) != 0) {
					if (throwExceptions)
						throw new InvalidTransactionException(
								"Epoch reward does not match fees of the referenced confirmed blocks");
					return SolidityState.getFailState();
				}
				// EXACT SPLIT: the pool must be distributed pro-rata over the
				// epoch's selection snapshot — recomputed here from chain state.
				// A proposer paying any validator (incl. itself) more than its
				// share, or minting non-BIG value, is rejected.
				net.bigtai.core.SlotData rsd = slotDataOf(block);
				if (rsd == null) {
					if (throwExceptions)
						throw new InvalidTransactionException("Epoch reward beacon carries no SlotData");
					return SolidityState.getFailState();
				}
				if (networkParameters.isFeeScheduleActive()
						&& java.math.BigInteger.valueOf(rsd.getFeePool())
								.compareTo(expectedFromBlocks) != 0) {
					if (throwExceptions)
						throw new InvalidTransactionException(
								"SlotData feePool does not match the recomputed epoch fee total: "
										+ rsd.getFeePool() + " != " + expectedFromBlocks);
					return SolidityState.getFailState();
				}
				// C8: mirror the proposer exactly — the voter set is keyed by the
				// CHAIN epoch attestations carry, not the slot epoch.
				// H1: both the election set and the voter set are anchored on the
				// beacon's stored reward parent, exactly as the proposer does:
				// walking this node's confirmed tip makes two nodes derive
				// different splits for the same beacon.
				long rewardEpoch = net.bigtai.server.service.SlotService.rewardVoterEpoch(block, store,
						networkParameters.getSlotsPerEpoch());
				Block rewardParent = net.bigtai.server.service.SlotService.storedRewardParent(block, store);
				if (rewardParent == null) {
					// The election and voter sets are parent state; without the
					// parent there is no chain fact to recompute the split from.
					return SolidityState.fromPrevReward(ri.getPrevRewardHash(), true);
				}
				java.util.List<net.bigtai.core.StakeRecord> rewardValidators = validatorsForEpoch(
						rewardEpoch, rsd.getSlot(), block, store);
				java.util.Set<String> rewardVoters = net.bigtai.server.service.CasperService
						.votersForEpoch(rewardEpoch, rewardParent.getHash(), store,
								networkParameters.getSlotsPerEpoch());
				java.util.Map<String, java.math.BigInteger> expectedSplit = net.bigtai.server.service.EpochRewardService
						.planEpochRewards(expectedFromBlocks, rewardValidators, rewardVoters, networkParameters);
				java.util.Map<String, java.math.BigInteger> actualSplit = new java.util.HashMap<>();
				for (int i = 1; i < transactions.size(); i++) {
					Transaction rtx = transactions.get(i);
					if (net.bigtai.core.SlotDataCodec.isSlotData(rtx.getDataClassName())) {
						continue;
					}
					for (TransactionOutput out : rtx.getOutputs()) {
						if (!out.getValue().isBIG()) {
							if (throwExceptions)
								throw new InvalidTransactionException(
										"Epoch reward output is not BIG — minting other tokens is not allowed");
							return SolidityState.getFailState();
						}
						String addr = out.getScriptPubKey().getToAddress(networkParameters).toBase58();
						actualSplit.merge(addr, out.getValue().getValue(), java.math.BigInteger::add);
					}
				}
				if (!expectedSplit.equals(actualSplit)) {
					if (throwExceptions)
						throw new InvalidTransactionException(
								"Epoch reward split does not match the stake-proportional plan");
					return SolidityState.getFailState();
				}
			} else if (rewardTotal.signum() != 0) {
				if (throwExceptions)
					throw new InvalidTransactionException(
							"Non-minting beacon carries reward outputs");
				return SolidityState.getFailState();
			}
			if (activeStake.signum() > 0 && rewardTotal.compareTo(activeStake) > 0) {
				if (throwExceptions)
					throw new InvalidTransactionException("Epoch reward exceeds the total active stake");
				return SolidityState.getFailState();
			}
		} catch (BlockInvalidException e) {
			if (throwExceptions)
				throw e;
			return SolidityState.getFailState();
		} catch (TransientCheckException e) {
			if (throwExceptions)
				throw new MissingDependencyException("Epoch reward mint check could not read chain state");
			return SolidityState.fromMissingCalculation(block.getPrevBlockHash());
		} catch (BlockStoreException e) {
			// C-5: a DB error during mint validation is not a consensus verdict.
			if (throwExceptions)
				throw new MissingDependencyException("Epoch reward mint check could not read chain state");
			return SolidityState.fromMissingCalculation(block.getPrevBlockHash());
		} catch (MissingDependencyException e) {
			// C1: a missing reference/output/spend fact is retryable, never Invalid.
			if (throwExceptions)
				throw e;
			return SolidityState.fromMissingCalculation(block.getPrevBlockHash());
		} catch (InvalidTransactionException e) {
			if (throwExceptions)
				throw e;
			return SolidityState.getFailState();
		} catch (Exception e) {
			// 2026-12-21 review item 30: a store failure is missing chain state,
			// not a permanent Invalid reward verdict.
			if (isTransientFailure(e)) {
				return SolidityState.fromMissingCalculation(block.getPrevBlockHash());
			}
			if (throwExceptions)
				throw new InvalidTransactionException("Epoch reward cannot be recomputed", e);
			return SolidityState.getFailState();
		}

		// NotNull checks
		if (rewardInfo.getPrevRewardHash() == null) {
			if (throwExceptions)
				throw new MissingDependencyException();
			return SolidityState.getFailState();
		}

		// Ensure dependency (prev reward hash) exists
		Sha256Hash prevRewardHash = rewardInfo.getPrevRewardHash();
		BlockWrap dependency = newServiceBaseConnect().getBlockWrap(prevRewardHash, store);
		if (dependency == null)
			return SolidityState.fromPrevReward(prevRewardHash, true);

		// Ensure dependency (prev reward hash) is valid predecessor
		if (dependency.getBlock().getBlockType() != BlockType.BLOCKTYPE_INITIAL
				&& dependency.getBlock().getBlockType() != BlockType.BLOCKTYPE_BEACON) {
			if (throwExceptions)
				throw new InvalidDependencyException("Predecessor is not reward or genesis");
			return SolidityState.getFailState();
		}

		return SolidityState.getSuccessState();
	}

	public SolidityState checkFullTokenSolidity(Block block, long height, boolean throwExceptions,
			BlockStoreInterface store) throws BlockStoreException {

		// TODO (check fee get(1))
		if (!block.getTransactions().get(0).isCoinBase()) {
			if (throwExceptions)
				throw new NotCoinbaseException();
			return SolidityState.getFailState();
		}

		Transaction tx = block.getTransactions().get(0);
		if (tx.getData() == null) {
			if (throwExceptions)
				throw new MissingTransactionDataException();
			return SolidityState.getFailState();
		}

		TokenInfo currentToken = null;
		try {
			currentToken = new TokenInfo().parse(tx.getData());
		} catch (IOException e) {
			if (throwExceptions)
				throw new MalformedTransactionDataException();
			return SolidityState.getFailState();
		}

		if (checkFormalTokenFields(throwExceptions, currentToken) == SolidityState.getFailState())
			return SolidityState.getFailState();

		// A stablecoin token is only valid on a chain that accepts the
		// stablecoin policy block type (Track B: L0 and L1-order). Chains
		// without the policy block type reject the creation itself; without
		// this capability gate the restriction would exist only in docs.
		if (!StablecoinPolicySupport.stablecoinCreationAllowed(networkParameters, currentToken.getToken())) {
			if (throwExceptions)
				throw new InvalidTransactionDataException(
						"Stablecoin token requires a chain that allows stablecoin policies");
			return SolidityState.getFailState();
		}

		// A security token is only representable on a chain whose allow-set
		// includes the typed security block. This capability gate stays in the
		// core (like the stablecoin gate) so a chain without the L1-order policy
		// cannot accept the token; the profile/cap rules are module policy below.
		if (!SecurityProfile.securityCreationAllowed(networkParameters, currentToken.getToken())) {
			if (throwExceptions) {
				throw new InvalidTransactionDataException(
						"Security token requires a chain that supports security actions");
			}
			return SolidityState.getFailState();
		}

		// Chain-module token policies (stablecoin, security, ...). The core
		// validates only the generic token fields; a module owns its asset-class
		// rules and registers a policy at startup.
		for (TokenCreationPolicy policy : TokenCreationPolicyRegistry.policies()) {
			SolidityState policyState = policy.validate(currentToken, networkParameters, store, throwExceptions);
			if (policyState != null && policyState.getState() != State.Success) {
				return policyState;
			}
		}

		// Check field correctness: amount. 2026-12-19 review: the mismatch must
		// be a FAILURE in both modes; it used to throw only when exceptions were
		// requested and otherwise returned success with the amount unchecked.
		if (!currentToken.getToken().getAmount().equals(block.getTransactions().get(0).getOutputSum())) {
			logger.debug("invalid tx amount in block {}", block.getHashAsString());
			if (throwExceptions)
				throw new InvalidTransactionDataException("Incorrect amount field" + currentToken.getToken().getAmount() + " != "
						+ block.getTransactions().get(0).getOutputSum());
			return SolidityState.getFailState();
		}

		// Check all token issuance transaction outputs are actually of the
		// given token or fee.
		//
		// P7: tx 0 is the issuance coinbase and may only
		// mint the ISSUED token. getOutputSum() adds outputs of every token, so a
		// tx 0 of (X-Y issued + Y BIG) satisfied `amount == X` and minted Y BIG.
		// A later coinbase would mint outside the supply check entirely. BIG in a
		// later, NON-coinbase transaction stays legal: that is the fee change,
		// and per-token conservation for spending transactions is enforced by the
		// normal transaction checks.
		java.util.List<Transaction> issuanceTxs = block.getTransactions();
		for (int txIndex = 0; txIndex < issuanceTxs.size(); txIndex++) {
			Transaction tx1 = issuanceTxs.get(txIndex);
			if (txIndex > 0 && tx1.isCoinBase()) {
				if (throwExceptions)
					throw new InvalidTransactionException(
							"TOKEN_CREATION: only tx 0 may be a coinbase");
				return SolidityState.getFailState();
			}
			for (TransactionOutput out : tx1.getOutputs()) {
				if (txIndex == 0
						&& !out.getValue().getTokenHex().equals(currentToken.getToken().getTokenid())) {
					if (throwExceptions)
						throw new InvalidTokenOutputException();
					return SolidityState.getFailState();
				}
				if (!out.getValue().getTokenHex().equals(currentToken.getToken().getTokenid())
						&& !out.getValue().isBIG()) {
					if (throwExceptions)
						throw new InvalidTokenOutputException();
					return SolidityState.getFailState();
				}
			}
		}

		// Check previous issuance hash exists or initial issuance
		boolean initIssue=currentToken.getToken().getPrevblockhash() == null ||  	Sha256Hash.ZERO_HASH.equals(currentToken.getToken().getPrevblockhash());
		if (( initIssue
		&& currentToken.getToken().getTokenindex() != 0)
				|| (!initIssue
						&& currentToken.getToken().getTokenindex() == 0)) {
			if (throwExceptions)
				throw new MissingDependencyException(block.toString());
			return SolidityState.getFailState();
		}

		// 2026-12-21 review item 39: a DOMAIN token's (name, domain predecessor)
		// is unique too. The old DOMAINISSUANCE arm was dead, so two blocks could
		// create the same domain identity.
		Sha256Hash issuanceBranchAnchor = referenceBranchAnchor(block);
		if (currentToken.getToken().isTokenDomainname()
				&& domainIssuanceReplay(block, issuanceBranchAnchor, store,
						currentToken.getToken().getTokenname(),
						currentToken.getToken().getDomainNameBlockHash(),
						currentToken.getToken().getTokenindex())) {
			if (throwExceptions)
				throw new InvalidTransactionDataException("Domain token is already confirmed");
			return SolidityState.getFailState();
		}

		// Critical 1 (2026-12-19) and item 5 (2026-12-20): an issuance is unique
		// per (tokenid, index), not just index 0. An index-0 issuance has no UTXO
		// conflict point; a reissued index>0 token has a spent check only in the
		// PROPOSER's conflict routines, so a dishonest proposer could wrap the
		// signed reissue in a new block and every verifier accepted it, minting
		// the amount again and bypassing tokenstop / the multisig. The confirmed
		// issuer for this exact (tokenid, index) must be THIS block.
		{
			Sha256Hash confirmedIssuer = net.bigtai.server.service.BranchIssuance.confirmedIssuer(
					block, net.bigtai.server.service.BranchIssuance.Identity.forToken(
							currentToken.getToken().getTokenid(),
							currentToken.getToken().getTokenindex()), issuanceBranchAnchor,
					store);
			if (duplicateInitialIssuance(confirmedIssuer, block.getHash())) {
				if (throwExceptions)
					throw new InvalidTransactionDataException(
							"Token issuance is already confirmed in " + confirmedIssuer);
				return SolidityState.getFailState();
			}
		}

		// Must define enough permissioned addresses
		if (currentToken.getToken().getSignnumber() > currentToken.getMultiSignAddresses().size()) {
			if (throwExceptions)
				throw new InvalidTransactionDataException(
						"Cannot fulfill required sign number from multisign address list");
			return SolidityState.getFailState();
		}

		// Must have a predecessing domain definition
		if (currentToken.getToken().getDomainNameBlockHash() == null) {
			if (throwExceptions)
				throw new InvalidDependencyException("Domain predecessor is empty");
			return SolidityState.getFailState();
		}

		// Requires the predecessing domain definition block to exist and be a
		// legal domain
		Token prevDomain = null;

		if (!currentToken.getToken().getDomainNameBlockHash()
				.equals(UtilGeneseBlock.createGenesis(networkParameters ).getHashAsString())) {

			prevDomain = store.getTokenByBlockHash(Sha256Hash.wrap(currentToken.getToken().getDomainNameBlockHash()));
			if (prevDomain == null) {
				if (throwExceptions)
					throw new MissingDependencyException();
				return SolidityState.from(Sha256Hash.wrap(currentToken.getToken().getDomainNameBlockHash()), true);
			}

		}
		// Ensure signatures exist
		int signatureCount = 0;
		if (tx.getDataSignature() == null) {
			if (throwExceptions)
				throw new MissingTransactionDataException();
			return SolidityState.getFailState();
		}

		// Get signatures from transaction
		String jsonStr = new String(tx.getDataSignature());
		MultiSignByRequest txSignatures;
		try {
			txSignatures = jsonmapper.readValue(jsonStr, MultiSignByRequest.class);
		} catch (IOException e) {
			if (throwExceptions)
				throw new MalformedTransactionDataException();
			return SolidityState.getFailState();
		}

		// Get permissioned addresses
		Token prevToken = null;
		List<MultiSignAddress> permissionedAddresses = new ArrayList<MultiSignAddress>();
		// If not initial issuance, we check according to the previous token
		if (currentToken.getToken().getTokenindex() != 0) {
			try {
				// Previous issuance must exist to check solidity
				prevToken = store.getTokenByBlockHash(currentToken.getToken().getPrevblockhash());
				if (prevToken == null) {
					return SolidityState.from(currentToken.getToken().getPrevblockhash(), true);
				}

				// Compare members of previous and current issuance
				if (!currentToken.getToken().getTokenid().equals(prevToken.getTokenid())) {
					if (throwExceptions)
						throw new InvalidDependencyException("Wrong token ID");
					return SolidityState.getFailState();
				}
				if (currentToken.getToken().getTokenindex() != prevToken.getTokenindex() + 1) {
					if (throwExceptions)
						throw new InvalidDependencyException("Wrong token index");
					return SolidityState.getFailState();
				}

				if (!currentToken.getToken().getTokenname().equals(prevToken.getTokenname())) {
					if (throwExceptions)
						throw new PreviousTokenDisallowsException("Cannot change token name");
					return SolidityState.getFailState();
				}

				if (currentToken.getToken().getDomainName() != null
						&& !currentToken.getToken().getDomainName().equals(prevToken.getDomainName())) {
					if (throwExceptions)
						throw new PreviousTokenDisallowsException("Cannot change token domain name");
					return SolidityState.getFailState();
				}

				if (currentToken.getToken().getDecimals() != prevToken.getDecimals()) {
					if (throwExceptions)
						throw new PreviousTokenDisallowsException("Cannot change token decimal");
					return SolidityState.getFailState();
				}
				if (currentToken.getToken().getTokentype() != prevToken.getTokentype()) {
					if (throwExceptions)
						throw new PreviousTokenDisallowsException("Cannot change token type");
					return SolidityState.getFailState();
				}
				if (!currentToken.getToken().getDomainNameBlockHash().equals(prevToken.getDomainNameBlockHash())) {
					if (throwExceptions)
						throw new PreviousTokenDisallowsException("Cannot change token domain");
					return SolidityState.getFailState();
				}

				// Must allow more issuances
				if (prevToken.isTokenstop()) {
					if (throwExceptions)
						throw new PreviousTokenDisallowsException("Previous token does not allow further issuance");
					return SolidityState.getFailState();
				}

				// Get addresses allowed to reissue
				permissionedAddresses.addAll(store.getMultiSignAddressListByTokenidAndBlockHashHex(
						prevToken.getTokenid(), prevToken.getBlockHash()));

			} catch (BlockStoreException e) {
				// 2026-12-19 review: a store failure is NOT "cannot happen". It
				// used to leave the permissioned set empty, which turned a
				// transient read failure into a permanent fail verdict (and, for
				// a previous token with signnumber 0, a fail-open bypass).
				// Rethrow so the verifier retries instead of deciding.
				logger.error("Failed to get permissioned addresses for reissuance", e);
				throw e;
			}
		} else {
			// First time issuances must sign for the token id
			permissionedAddresses = currentToken.getMultiSignAddresses();

			// Any first time issuances also require the domain signatures
			List<MultiSignAddress> prevDomainPermissionedAddresses = queryDomainnameTokenMultiSignAddresses(
					prevDomain == null ? UtilGeneseBlock.createGenesis(networkParameters ).getHash() : prevDomain.getBlockHash(),
					store);
			SolidityState domainPermission = checkDomainPermission(prevDomainPermissionedAddresses,
					txSignatures.getMultiSignBies(), 1,
					// TODO remove the high level domain sign
					// only one sign of prev domain needed
					// prevDomain == null ? 1 : prevDomain.getSignnumber(),
					throwExceptions, tx.getHash());
			if (domainPermission != SolidityState.getSuccessState())
				return domainPermission;
		}

		// Get permissioned pubkeys wrapped to check for bytearray equality
		Set<ByteBuffer> permissionedPubKeys = new HashSet<ByteBuffer>();
		for (MultiSignAddress multiSignAddress : permissionedAddresses) {
			byte[] pubKey = Utils.HEX.decode(multiSignAddress.getPubKeyHex());
			permissionedPubKeys.add(ByteBuffer.wrap(pubKey));
		}

		// Ensure all multiSignBys pubkeys are from the permissioned list
		for (MultiSignBy multiSignBy : new ArrayList<>(txSignatures.getMultiSignBies())) {
			ByteBuffer pubKey = ByteBuffer.wrap(Utils.HEX.decode(multiSignBy.getPublickey()));
			if (!permissionedPubKeys.contains(pubKey)) {
				// If a pubkey is not from the list, drop it.
				txSignatures.getMultiSignBies().remove(multiSignBy);
				continue;
			} else {
				// Otherwise the listed address is used. Cannot use same address
				// multiple times.
				permissionedPubKeys.remove(pubKey);
			}
		}

		// For first issuance, ensure the tokenid pubkey signature exists to
		// prevent others from generating conflicts
		if (currentToken.getToken().getTokenindex() == 0) {
			if (permissionedPubKeys.contains(ByteBuffer.wrap(Utils.HEX.decode(currentToken.getToken().getTokenid())))) {
				if (throwExceptions)
					throw new MissingSignatureException();
				return SolidityState.getFailState();
			}
		}

		for (MultiSignBy multiSignBy : txSignatures.getMultiSignBies()) {
			byte[] pubKey = Utils.HEX.decode(multiSignBy.getPublickey());
			byte[] data = tx.getHash().getBytes();
			byte[] signature = Utils.HEX.decode(multiSignBy.getSignature());

			if (PQScriptUtils.verifyPQ(pubKey, signature, Sha256Hash.wrap(data))) {
				signatureCount++;
			} else {
				if (throwExceptions)
					throw new InvalidSignatureException();
				return SolidityState.getFailState();
			}
		}

		// Return whether sufficient signatures exist
		int requiredSignatureCount = prevToken != null ? prevToken.getSignnumber() : 1;
		if (signatureCount >= requiredSignatureCount)
			return SolidityState.getSuccessState();

		if (throwExceptions)
			throw new InsufficientSignaturesException();
		return SolidityState.getFailState();
	}

	private SolidityState checkDomainPermission(List<MultiSignAddress> permissionedAddresses,
			List<MultiSignBy> multiSignBies_0, int requiredSignatures, boolean throwExceptions, Sha256Hash txHash) {

		// Make original list inaccessible by cloning list
		List<MultiSignBy> multiSignBies = new ArrayList<MultiSignBy>(multiSignBies_0);

		// Get permissioned pubkeys wrapped to check for bytearray equality
		Set<ByteBuffer> permissionedPubKeys = new HashSet<ByteBuffer>();
		for (MultiSignAddress multiSignAddress : permissionedAddresses) {
			byte[] pubKey = Utils.HEX.decode(multiSignAddress.getPubKeyHex());
			permissionedPubKeys.add(ByteBuffer.wrap(pubKey));
		}

		// Ensure all multiSignBys pubkeys are from the permissioned list
		for (MultiSignBy multiSignBy : new ArrayList<MultiSignBy>(multiSignBies)) {
			ByteBuffer pubKey = ByteBuffer.wrap(Utils.HEX.decode(multiSignBy.getPublickey()));
			if (!permissionedPubKeys.contains(pubKey)) {
				// If a pubkey is not from the list, drop it.
				multiSignBies.remove(multiSignBy);
				continue;
			} else {
				// Otherwise the listed address is used. Cannot use same address
				// multiple times.
				permissionedPubKeys.remove(pubKey);
			}
		}

		// Verify signatures
		int signatureCount = 0;
		for (MultiSignBy multiSignBy : multiSignBies) {
			byte[] pubKey = Utils.HEX.decode(multiSignBy.getPublickey());
			byte[] data = txHash.getBytes();
			byte[] signature = Utils.HEX.decode(multiSignBy.getSignature());

			if (PQScriptUtils.verifyPQ(pubKey, signature, Sha256Hash.wrap(data))) {
				signatureCount++;
			} else {
				if (throwExceptions)
					throw new InvalidSignatureException();
				return SolidityState.getFailState();
			}
		}

		// Return whether sufficient signatures exist
		if (signatureCount >= requiredSignatures)
			return SolidityState.getSuccessState();
		else {
			if (throwExceptions)
				throw new InsufficientSignaturesException();
			return SolidityState.getFailState();
		}
	}

	private SolidityState checkFormalTokenFields(boolean throwExceptions, TokenInfo currentToken) {
		if (currentToken.getToken() == null) {
			if (throwExceptions)
				throw new InvalidTransactionDataException("getToken is null");
			return SolidityState.getFailState();
		}
		if (currentToken.getMultiSignAddresses() == null) {
			if (throwExceptions)
				throw new InvalidTransactionDataException("getMultiSignAddresses is null");
			return SolidityState.getFailState();
		}
		if (currentToken.getToken().getTokenid() == null) {
			if (throwExceptions)
				throw new InvalidTransactionDataException("getTokenid is null");
			return SolidityState.getFailState();
		}
		if (currentToken.getToken().getTokenid().equals(NetworkParameters.BIGT_AI_TOKENID_STRING)) {
			if (throwExceptions)
				throw new InvalidTransactionDataException("Not allowed");
			return SolidityState.getFailState();
		}

		if (currentToken.getToken().getDescription() != null
				&& currentToken.getToken().getDescription().length() > Token.TOKEN_MAX_DESC_LENGTH) {
			if (throwExceptions)
				throw new InvalidTransactionDataException("Too long description");
			return SolidityState.getFailState();
		}

		if (currentToken.getToken().getTokenid() != null
				&& currentToken.getToken().getTokenid().length() > Token.TOKEN_MAX_ID_LENGTH) {
			if (throwExceptions)
				throw new InvalidTransactionDataException("Too long tokenid");
			return SolidityState.getFailState();
		}

		if (currentToken.getToken().getLanguage() != null
				&& currentToken.getToken().getLanguage().length() > Token.TOKEN_MAX_LANGUAGE_LENGTH) {
			if (throwExceptions)
				throw new InvalidTransactionDataException("Too long language");
			return SolidityState.getFailState();
		}
		if (currentToken.getToken().getClassification() != null
				&& currentToken.getToken().getClassification().length() > Token.TOKEN_MAX_CLASSIFICATION_LENGTH) {
			if (throwExceptions)
				throw new InvalidTransactionDataException("Too long classification");
			return SolidityState.getFailState();
		}
		if (currentToken.getToken().getTokenname() == null || "".equals(currentToken.getToken().getTokenname())) {
			// 2026-12-19 review: the verdict, not just the exception, must be a
			// failure. Returning Success left an empty name accepted whenever the
			// caller used the non-throwing path.
			if (throwExceptions)
				throw new InvalidTransactionDataException("Token name cannot be null.");
			return SolidityState.getFailState();
		}
		if (currentToken.getToken().getTokenname() != null
				&& currentToken.getToken().getTokenname().length() > Token.TOKEN_MAX_NAME_LENGTH) {
			if (throwExceptions)
				throw new InvalidTransactionDataException("Too long token name");
			return SolidityState.getFailState();
		}

		if (currentToken.getToken().getDomainName() != null
				&& currentToken.getToken().getDomainName().length() > Token.TOKEN_MAX_URL_LENGTH) {
			if (throwExceptions)
				throw new InvalidTransactionDataException("Too long domainname");
			return SolidityState.getFailState();
		}
		// 2026-12-19 review: signnumber 0 made every issuance reissuable by
		// anyone (the signature check requires zero signatures). An issuance must
		// require at least one signature.
		if (currentToken.getToken().getSignnumber() < 1) {
			if (throwExceptions)
				throw new InvalidTransactionDataException("Invalid sign number");
			return SolidityState.getFailState();
		}

		return SolidityState.getSuccessState();
	}

	public SolidityState checkChainSolidity(Block block, boolean throwExceptions, BlockStoreInterface store)
			throws BlockStoreException {
		return checkChainSolidityInternal(block, throwExceptions,
				ReferenceVerdicts.validationView(store, this));
	}

	private SolidityState checkChainSolidityInternal(Block block, boolean throwExceptions, BlockStoreInterface store)
			throws BlockStoreException {

		// Check the chain block formally valid
		SolidityState formalState = checkFormalBlockSolidity(block, true, store);
		if (formalState.isFailState()) {
			if (throwExceptions)
				throw new VerificationException("Block is not formally solid: " + block.getHashAsString());
			return formalState;
		}
		if (formalState.notSuccessState()) {
			// A transient store/snapshot failure was converted to a deferral by
			// the formal check; keep the block queued instead of continuing as
			// if the type-specific check had succeeded.
			if (throwExceptions)
				throw new MissingDependencyException(
						"Block formal solidity is not available yet: " + block.getHashAsString());
			return formalState;
		}
		ServiceBaseConnect servicebase = newServiceBaseConnect();
		BlockWrap prevTrunkBlock = servicebase.getBlockWrap(block.getPrevBlockHash(), store);
		BlockWrap prevBranchBlock = servicebase.getBlockWrap(block.getPrevBranchBlockHash(), store);
		// A missing DAG parent must DEFER the block (return the missing state),
		// not be discarded: without this return the block proceeded as if its
		// predecessors existed, so the connect could store/skip it and later
		// references could never be satisfied (permanent MissingReferenced).
		// saveChainConnected turns a directly-missing state into a retryable
		// MissingDependencyException, keeping the queue row for the sync loop.
		if (prevTrunkBlock == null)
			return SolidityState.from(block.getPrevBlockHash(), true);
		if (prevBranchBlock == null)
			return SolidityState.from(block.getPrevBranchBlockHash(), true);

		// VX-4 (2026-12-17 review): the timestamp rule must hold on EVERY
		// ingest path, not only the gossip/batch path that reaches
		// checkFullBlockSolidity. Sync-queued beacons connect here, so without
		// this check one node could accept a time-reverted beacon that another
		// rejects, splitting the UTXO/finality sets. Monotone against both DAG
		// parents; a missing parent already deferred above.
		if (block.getTimeSeconds() < prevTrunkBlock.getBlock().getTimeSeconds()
				|| block.getTimeSeconds() < prevBranchBlock.getBlock().getTimeSeconds()) {
			if (throwExceptions)
				throw new TimeReversionException();
			return SolidityState.getFailState();
		}

		if (block.getLastMiningRewardBlock() != getRewardInfo(block).getChainlength()) {
			if (throwExceptions)
				throw new VerificationException("Reward chain length mismatch");
			return SolidityState.getFailState();
		}

		SolidityState difficultyResult = checkRewardChainLink(block, store);
		if (difficultyResult.notSuccessState()) {
			return difficultyResult;
		}

		SolidityState referenceResult = checkRewardReferencedBlocks(block, store);
		if (referenceResult.notSuccessState()) {
			return referenceResult;
		}

		// C-8: the connect/reorg path must run the FULL beacon check, not only
		// the reward link. Without it a side-branch beacon signed by a staker
		// who is not the slot's elected proposer (or one that does not advance
		// the slot sequence) was connected here and became a fork-choice
		// candidate. `throwExceptions=false` keeps a future-slot/election
		// deferral distinguishable from an invalid beacon; saveChainConnected
		// keeps a non-success beacon queued instead of connecting it.
		if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
			SolidityState beaconState = checkFullRewardSolidity(block, prevTrunkBlock, prevBranchBlock,
					block.getHeight(), false, store);
			if (beaconState.notSuccessState()) {
				return beaconState;
			}
		}

		// Solidify referenced blocks
		// solidifyBlocks(block.getRewardInfo(), store);

		return SolidityState.getSuccessState();
	}

	/**
	 * Checks if the block has all of its dependencies to fully determine its
	 * validity. Then checks if the block is valid based on its dependencies. If
	 * SolidityState.getSuccessState() is returned, the block is valid. If
	 * SolidityState.getFailState() is returned, the block is invalid. Otherwise,
	 * appropriate solidity states are returned to imply missing dependencies.
	 *
	 * @param block
	 * @return SolidityState
	 * @throws BlockStoreException
	 */
	/**
	 * N1/M4b (2026-11-30 review): transaction-signature-only check for a
	 * referenced block at CONFIRM time.
	 *
	 * <p>Batch saves take the producer shortcut in
	 * {@link #checkFullTransactionalSolidity} and are memorized as validated, so
	 * a gossiped TRANSFER with a garbage signature can otherwise be confirmed
	 * without ever running the script check. This method verifies only the input
	 * scripts against the UTXOs they name: it deliberately does not re-run the
	 * conflict/fee/order rules, which are order-sensitive at confirm and are
	 * handled elsewhere (P1–P3).
	 *
	 * <p>Fail-open when an input UTXO is not locally known: that is a
	 * predecessor/availability problem for the existing gates, not evidence of a
	 * forged signature.
	 */
	public boolean transactionSignaturesValid(Block block, BlockStoreInterface store) {
		if (block == null || block.getTransactions() == null || block.getTransactions().isEmpty()) {
			return true;
		}
		List<net.bigtai.core.TransactionOutPoint> inputs = new ArrayList<>();
		for (Transaction tx : block.getTransactions()) {
			if (tx.isCoinBase()) {
				// C-5: the only coinbase that may be confirmed is the issuance tx 0
				// of a TOKEN_CREATION block; a coinbase anywhere else is minted value.
				if (block.getBlockType() == BlockType.BLOCKTYPE_TOKEN_CREATION
						&& block.getTransactions().get(0) == tx) {
					continue;
				}
				return false;
			}
			for (TransactionInput in : tx.getInputs()) {
				inputs.add(in.getOutpoint());
			}
		}
		if (inputs.isEmpty() || store == null) {
			return true;
		}
		Map<net.bigtai.core.TransactionOutPoint, UTXO> utxos;
		try {
			utxos = store.getTransactionOutputs(inputs);
		} catch (Exception e) {
			// L0-3: a read failure is not a verdict. Returning true here let a
			// node with a transient DB error confirm a forged-signature transfer
			// (and mark the victim's output spent) while every other node left it
			// out. Defer the beacon; MissingDependency is the retryable signal.
			throw new net.bigtai.exception.VerificationException.MissingDependencyException(
					"signature check inputs unreadable for " + block.getHashAsString() + ": " + e.getMessage());
		}
		java.util.Set<VerifyFlag> verifyFlags = networkParameters.getTransactionVerificationFlags();
		for (Transaction tx : block.getTransactions()) {
			if (tx.isCoinBase()) {
				continue;
			}
			for (int index = 0; index < tx.getInputs().size(); index++) {
				TransactionInput in = tx.getInputs().get(index);
				UTXO prev = utxos == null ? null : utxos.get(in.getOutpoint());
				if (prev == null || prev.getScript() == null) {
					continue;
				}
				Script scriptSig = in.getScriptSig();
				if (scriptSig == null || scriptSig.getProgram() == null
						|| scriptSig.getProgram().length == 0) {
					// N1/M4c (2026-11-30 review): an unsigned spend is invalid,
					// not "handled elsewhere". The batch-save producer shortcut
					// never runs the script check, so an empty scriptSig used to
					// bypass this confirm-time re-check entirely: a gossiped
					// transfer with NO signature at all would be confirmed.
					logger.debug("transaction signature check failed for {} input {}: empty scriptSig",
							block.getHashAsString(), index);
					return false;
				}
				try {
					scriptSig.correctlySpends(tx, index, prev.getScript(), verifyFlags);
				} catch (Exception e) {
					logger.debug("transaction signature check failed for {} input {}: {}",
							block.getHashAsString(), index, e.getMessage());
					return false;
				}
			}
		}
		return true;
	}

	public SolidityState checkReferencedBlockSolidity(Block block, BlockStoreInterface store,
			Sha256Hash slashingBranchAnchor) {
		this.referenceSlashAnchor = slashingBranchAnchor;
		return checkReferencedBlockSolidity(block, store);
	}

	public SolidityState checkReferencedBlockSolidity(Block block, BlockStoreInterface store) {
		// VX-1/VX-2 (2026-12-17 review): a block named by a confirming beacon
		// must pass the SAME full validation the connect path runs — formal,
		// transactional (value conservation, scripts, conflicts) and
		// type-specific (STAKE/EXIT/SLASHING authorization). The batch-save
		// producer shortcut skips this, so a referenced STAKE minting an
		// arbitrary bonded stake could otherwise be confirmed unchecked.
		//
		// This runs only the per-block checks: predecessor solidity is already
		// proven by the beacon's own ancestry, so the referenced block is not
		// re-walked from its DAG parents. A missing UTXO/store read yields a
		// non-success state (the caller defers); a genuine rule failure yields
		// FailState (the caller treats the beacon as Invalid).
		return checkFullBlockSolidity(block, false, java.util.Collections.emptyList(), true, store, false);
	}

	public SolidityState checkSolidity(Block block, boolean throwExceptions, BlockStoreInterface store)
			throws BlockStoreException {
		return checkSolidity(block, throwExceptions, store, true);
	}

	public SolidityState checkSolidity(Block block, boolean throwExceptions, BlockStoreInterface store,
			boolean allowMissingPredecessor) throws BlockStoreException {
		return checkSolidity(block, throwExceptions, store, allowMissingPredecessor, false);
	}

	public SolidityState checkSolidity(Block block, boolean throwExceptions, BlockStoreInterface store,
			boolean allowMissingPredecessor, boolean batch) throws BlockStoreException {
		return checkSolidity(block, throwExceptions, store, allowMissingPredecessor, batch, null);
	}

	/**
	 * Full solidity check with an explicit set of required hashes supplied by
	 * branch facts (for example references already recorded as accepted or
	 * vetoed on this branch). Those hashes need no body load and no repeated
	 * predecessor check.
	 */
	public SolidityState checkSolidity(Block block, boolean throwExceptions, BlockStoreInterface store,
			boolean allowMissingPredecessor, boolean batch, Set<Sha256Hash> ignoredRequired)
			throws BlockStoreException {
		return checkSolidityInternal(block, throwExceptions,
				ReferenceVerdicts.validationView(store, this), allowMissingPredecessor, batch, ignoredRequired);
	}

	private SolidityState checkSolidityInternal(Block block, boolean throwExceptions, BlockStoreInterface store,
			boolean allowMissingPredecessor, boolean batch, Set<Sha256Hash> ignoredRequired)
			throws BlockStoreException {
		try {
			// Check formal correctness of the block
			SolidityState formalSolidityResult = checkFormalBlockSolidity(block, throwExceptions, store);
			if (formalSolidityResult.notSuccessState())
				return formalSolidityResult;
			final Set<Sha256Hash> allReuiredBlockHashes = getAllRequiredBlockHashes(block);
			if (ignoredRequired != null && !ignoredRequired.isEmpty()) {
				allReuiredBlockHashes.removeAll(ignoredRequired);
			}
			List<BlockWrap> allRequirements = getAllBlocksFromHash(allReuiredBlockHashes, store);

			// Required must exist and be ok
			SolidityState check = checkRequiredAndOk(block, throwExceptions, allRequirements, store);
			if (check.notSuccessState()) {
				return check;
			}

			// Inherit solidity from predecessors if they are not solid
			SolidityState minPredecessorSolidity = getMinPredecessorSolidity(block, allRequirements, store,
					!allowMissingPredecessor);

			// For consensus blocks, it works as follows:
			// If solid == 1 or solid == 2, we also check for PoW now
			// since it is possible to do so
			if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
				if (minPredecessorSolidity.getState() == State.MissingCalculation
						|| minPredecessorSolidity.getState() == State.Success) {
				}
			}

			// Inherit solidity from predecessors if they are not solid
			switch (minPredecessorSolidity.getState()) {
			case MissingCalculation:
			case Invalid:
			case MissingPredecessor:
				return minPredecessorSolidity;
			case Success:
				break;
			}

			// Otherwise, the solidity of the block itself is checked
			return checkFullBlockSolidity(block, throwExceptions, allRequirements, allowMissingPredecessor,
					store, batch);
		} catch (IllegalArgumentException e) {
			throw new VerificationException(e);
		}

	}

	private SolidityState checkFormalTransactionalSolidity(Block block, boolean throwExceptions)
			throws BlockStoreException {
		try {

			long sigOps = 0;

			for (Transaction tx : block.getTransactions()) {
				sigOps += tx.getSigOpCount();
			}

			for (final Transaction tx : block.getTransactions()) {
				Map<String, Coin> valueOut = new HashMap<String, Coin>();
				for (TransactionOutput out : tx.getOutputs()) {
					if (valueOut.containsKey(Utils.HEX.encode(out.getValue().getTokenid()))) {
						valueOut.put(Utils.HEX.encode(out.getValue().getTokenid()),
								valueOut.get(Utils.HEX.encode(out.getValue().getTokenid())).add(out.getValue()));
					} else {
						valueOut.put(Utils.HEX.encode(out.getValue().getTokenid()), out.getValue());
					}
				}
				if (!checkTxOutputSigns(valueOut)) {
					throw new InvalidTransactionException("Transaction output value negative");
				}

				final Set<VerifyFlag> verifyFlags = networkParameters.getTransactionVerificationFlags();
				if (verifyFlags.contains(VerifyFlag.P2SH)) {
					if (sigOps > NetworkParameters.MAX_BLOCK_SIGOPS)
						throw new SigOpsException();
				}
			}

		} catch (VerificationException e) {
			if (throwExceptions) {
				logger.info("", e);
				throw e;
			}
			logger.trace("", e);
			return SolidityState.getFailState();
		}

		return SolidityState.getSuccessState();
	}

	private SolidityState checkFormalTypeSpecificSolidity(Block block, boolean throwExceptions,
			BlockStoreInterface store) throws BlockStoreException {
		// Layer strategy: delegate to a registered handler if present.
		if (handlerFor(block.getBlockType()).isPresent()) {
			SolidityContext ctx = SolidityContext.builder().block(block).store(store)
					.chainlength(authoritativeChainlength(block, store))
					.throwExceptions(throwExceptions).branchAnchor(referenceSlashAnchor)
					.base(this).build();
			return handlerFor(block.getBlockType()).get().checkFormal(ctx);
		}
		switch (block.getBlockType()) {
		case BLOCKTYPE_CROSSTANGLE:
			break;
		case BLOCKTYPE_FILE:
			break;
		case BLOCKTYPE_GOVERNANCE:
			break;
		case BLOCKTYPE_INITIAL:
			break;
		case BLOCKTYPE_BEACON:
			// Check rewards are solid
			SolidityState rewardSolidityState = checkFormalRewardSolidity(block, throwExceptions);
			if (!(rewardSolidityState.getState() == State.Success)) {
				return rewardSolidityState;
			}

			break;
		case BLOCKTYPE_TOKEN_CREATION:
			// Check token issuances are solid
			SolidityState tokenSolidityState = checkFormalTokenSolidity(block, throwExceptions);
			if (!(tokenSolidityState.getState() == State.Success)) {
				return tokenSolidityState;
			}

			break;
		case BLOCKTYPE_TRANSFER:
			break;
		case BLOCKTYPE_USERDATA:
			break;
		case BLOCKTYPE_STABLECOIN_POLICY:
			break;
		case BLOCKTYPE_STAKE: {
			SolidityState stakeState = checkStakeDepositSolidity(block, throwExceptions, null);
			if (!(stakeState.getState() == State.Success)) {
				return stakeState;
			}
			break;
		}
		case BLOCKTYPE_SLASHING: {
			SolidityState slashState = checkSlashingSolidity(block, throwExceptions, store);
			if (!(slashState.getState() == State.Success)) {
				return slashState;
			}
			break;
		}
		case BLOCKTYPE_EXIT: {
			SolidityState exitState = checkExitSolidity(block, throwExceptions);
			if (!(exitState.getState() == State.Success)) {
				return exitState;
			}
			break;
		}
		default:
			throw new RuntimeException("No Implementation");
		}

		return SolidityState.getSuccessState();
	}

	public SolidityState checkFormalRewardSolidity(Block block, boolean throwExceptions) throws BlockStoreException {
		List<Transaction> transactions = block.getTransactions();

		if (transactions.isEmpty()) {
			if (throwExceptions)
				throw new IncorrectTransactionCountException();
			return SolidityState.getFailState();
		}

		// No output creation in the RewardInfo transaction itself
		if (!transactions.get(0).getOutputs().isEmpty()) {
			if (throwExceptions)
				throw new TransactionOutputsDisallowedException();
			return SolidityState.getFailState();
		}

		if (transactions.get(0).getData() == null) {
			if (throwExceptions)
				throw new MissingTransactionDataException();
			return SolidityState.getFailState();
		}

		// Reward-output transactions (epoch reward block) must be coinbase-like:
		// no inputs, no data, only freshly minted outputs. The SlotData tx is
		// data-only (C-7).
		boolean slotDataSeen = false;
		for (int i = 1; i < transactions.size(); i++) {
			Transaction rewardTx = transactions.get(i);
			if (net.bigtai.core.SlotDataCodec.isSlotData(rewardTx.getDataClassName())) {
				// VAL-2: exactly one SlotData carrier per beacon.
				if (slotDataSeen) {
					if (throwExceptions)
						throw new IncorrectTransactionCountException();
					return SolidityState.getFailState();
				}
				slotDataSeen = true;
				if (!rewardTx.getInputs().isEmpty() || !rewardTx.getOutputs().isEmpty()) {
					if (throwExceptions)
						throw new IncorrectTransactionCountException();
					return SolidityState.getFailState();
				}
				continue;
			}
			if (!rewardTx.getInputs().isEmpty() || rewardTx.getData() != null || rewardTx.getOutputs().isEmpty()) {
				if (throwExceptions)
					throw new IncorrectTransactionCountException();
				return SolidityState.getFailState();
			}
		}

		// Check that the tx has correct data
		RewardInfo rewardInfo = new RewardInfo().parseChecked(transactions.get(0).getData());
		// NotNull checks
		if (rewardInfo.getPrevRewardHash() == null) {
			if (throwExceptions)
				throw new MissingDependencyException();
			return SolidityState.getFailState();
		}

		return SolidityState.getSuccessState();
	}

	public SolidityState checkFormalTokenSolidity(Block block, boolean throwExceptions) throws BlockStoreException {

		if (!block.getTransactions().get(0).isCoinBase()) {
			if (throwExceptions)
				throw new NotCoinbaseException();
			return SolidityState.getFailState();
		}

		Transaction tx = block.getTransactions().get(0);
		if (tx.getData() == null) {
			if (throwExceptions)
				throw new MissingTransactionDataException();
			return SolidityState.getFailState();
		}

		TokenInfo currentToken = null;
		try {
			currentToken = new TokenInfo().parse(tx.getData());
		} catch (IOException e) {
			if (throwExceptions)
				throw new MalformedTransactionDataException();
			return SolidityState.getFailState();
		}

		if (checkFormalTokenFields(throwExceptions, currentToken) == SolidityState.getFailState())
			return SolidityState.getFailState();

		// A stablecoin token is only valid on a chain that accepts the
		// stablecoin policy block type (Track B: L0 and L1-order). Chains
		// without the policy block type reject the creation itself; without
		// this capability gate the restriction would exist only in docs.
		if (!StablecoinPolicySupport.stablecoinCreationAllowed(networkParameters, currentToken.getToken())) {
			if (throwExceptions)
				throw new InvalidTransactionDataException(
						"Stablecoin token requires a chain that allows stablecoin policies");
			return SolidityState.getFailState();
		}

		// Check field correctness: amount
		if (!currentToken.getToken().getAmount().equals(block.getTransactions().get(0).getOutputSum())) {
			if (throwExceptions)
				throw new InvalidTransactionDataException("Incorrect amount field");
			return SolidityState.getFailState();
		}

		// Check all token issuance transaction outputs are actually of the
		// given token. P7: tx 0 mints only the issued token
		// and only tx 0 is a coinbase — see checkFullTokenSolidity.
		java.util.List<Transaction> issuanceTxs = block.getTransactions();
		for (int txIndex = 0; txIndex < issuanceTxs.size(); txIndex++) {
			Transaction tx1 = issuanceTxs.get(txIndex);
			if (txIndex > 0 && tx1.isCoinBase()) {
				if (throwExceptions)
					throw new BlockInvalidException("TOKEN_CREATION: only tx 0 may be a coinbase");
				return SolidityState.getFailState();
			}
			for (TransactionOutput out : tx1.getOutputs()) {
				if (txIndex == 0
						&& !out.getValue().getTokenHex().equals(currentToken.getToken().getTokenid())) {
					if (throwExceptions)
						throw new InvalidTokenOutputException();
					return SolidityState.getFailState();
				}
				if (!out.getValue().getTokenHex().equals(currentToken.getToken().getTokenid())
						&& !out.getValue().isBIG()) {
					if (throwExceptions)
						throw new InvalidTokenOutputException();
					return SolidityState.getFailState();
				}
			}
		}

		// Must define enough permissioned addresses
		if (currentToken.getToken().getSignnumber() > currentToken.getMultiSignAddresses().size()) {
			if (throwExceptions)
				throw new InvalidTransactionDataException(
						"Cannot fulfill required sign number from multisign address list");
			return SolidityState.getFailState();
		}

		// Ensure signatures exist
		if (tx.getDataSignature() == null) {
			if (throwExceptions)
				throw new MissingTransactionDataException();
			return SolidityState.getFailState();
		}

		// Get signatures from transaction
		String jsonStr = new String(tx.getDataSignature());
		try {
			jsonmapper.readValue(jsonStr, MultiSignByRequest.class);
		} catch (IOException e) {
			if (throwExceptions)
				throw new MalformedTransactionDataException();
			return SolidityState.getFailState();
		}

		return SolidityState.getSuccessState();
	}

	/**
	 * Critical 1 (2026-12-19 review): an initial issuance is unique per
	 * {@code (tokenid, index 0)}. The previous token is a chain fact, so a later
	 * block that copies a CONFIRMED issuance is a duplicate even though an
	 * index-0 issuance has no UTXO conflict point. Re-validating the issuing
	 * block itself stays idempotent.
	 */
	public static boolean domainIssuanceReplay(BlockStoreInterface store, String tokenName,
			String domainPred, long index, Sha256Hash candidate) throws BlockStoreException {
		if (store == null || tokenName == null || tokenName.isEmpty()
				|| domainPred == null || domainPred.isEmpty()) {
			return false;
		}
		BlockWrap existing = store.getDomainIssuingConfirmedBlock(tokenName, domainPred, index);
		return existing != null && duplicateInitialIssuance(existing.getBlockHash(), candidate);
	}

	/**
	 * Branch-derived DOMAIN identity replay: the confirmed issuers are those
	 * accepted on the confirming branch ancestry (or the candidate block's
	 * parent for standalone validation), not this node's local confirmation
	 * index. Missing ancestry defers; the local index is used only by the
	 * legacy no-lineage fixture fallback inside BranchIssuance.
	 */
	public static boolean domainIssuanceReplay(Block candidate, BlockStoreInterface store,
			String tokenName, String domainPred, long index) throws BlockStoreException {
		return domainIssuanceReplay(candidate, null, store, tokenName, domainPred, index);
	}

	/** Branch-anchored domain issuance replay (see {@link #domainIssuanceReplay(Block, BlockStoreInterface, String, String, long)}). */
	public static boolean domainIssuanceReplay(Block candidate, Sha256Hash branchAnchor,
			BlockStoreInterface store, String tokenName, String domainPred, long index)
			throws BlockStoreException {
		if (candidate == null || store == null || tokenName == null || tokenName.isEmpty()
				|| domainPred == null || domainPred.isEmpty()) {
			return false;
		}
		Sha256Hash confirmedIssuer = net.bigtai.server.service.BranchIssuance.confirmedIssuer(
				candidate, net.bigtai.server.service.BranchIssuance.Identity.forDomain(
						tokenName, domainPred, index), branchAnchor, store);
		return duplicateInitialIssuance(confirmedIssuer, candidate.getHash());
	}

	/** Branch-derived token issuance replay (see {@link #domainIssuanceReplay}). */
	public static boolean tokenIssuanceReplay(Block candidate, BlockStoreInterface store,
			String tokenId, long index) throws BlockStoreException {
		return tokenIssuanceReplay(candidate, null, store, tokenId, index);
	}

	/** Branch-anchored token issuance replay (see {@link #domainIssuanceReplay}). */
	public static boolean tokenIssuanceReplay(Block candidate, Sha256Hash branchAnchor,
			BlockStoreInterface store, String tokenId, long index) throws BlockStoreException {
		if (candidate == null || store == null || tokenId == null || tokenId.isEmpty()) {
			return false;
		}
		Sha256Hash confirmedIssuer = net.bigtai.server.service.BranchIssuance.confirmedIssuer(
				candidate, net.bigtai.server.service.BranchIssuance.Identity.forToken(
						tokenId, index), branchAnchor, store);
		return duplicateInitialIssuance(confirmedIssuer, candidate.getHash());
	}

	static boolean duplicateInitialIssuance(Sha256Hash confirmedIssuer, Sha256Hash candidate) {
		return confirmedIssuer != null && candidate != null && !confirmedIssuer.equals(candidate);
	}

	/**
	 * 2026-12-20 review item 3: true when {@code pubkey} was in the ACTIVE set
	 * at {@code targetEpoch} on the CONFIRMING BRANCH.
	 *
	 * <p>The 2026-12-19 rule scanned this node's {@code stake_deposits} rows and
	 * required {@code !isSlashed() && !isExiting()}. Those flags are node-local
	 * and describe the CURRENT tip, not the offence epoch:
	 * <ul>
	 *   <li>a second container for an offence already applied by a different
	 *       container flipped its beacons to Invalid and stalled the chain —
	 *       the designed "duplicate container is a deterministic no-op" was
	 *       never reached;</li>
	 *   <li>confirming an EXIT first made every later proof against that
	 *       validator invalid (exit first, never be slashed);</li>
	 *   <li>rows are global, not branch-keyed, so two nodes could disagree.</li>
	 * </ul>
	 * Derive the verdict from the branch-keyed active set at the offence epoch
	 * instead. A validator slashed or exited AFTER that epoch's boundary was
	 * still active then and stays slashable; one already slashed/exited before
	 * it was not. Missing ancestry raises a transient, never a verdict.
	 */
	static boolean slashAppliesToActiveValidator(BlockStoreInterface store, Sha256Hash anchor,
			byte[] pubkey, long targetEpoch) throws BlockStoreException {
		if (store == null || pubkey == null || targetEpoch < 0) {
			return false;
		}
		// 2026-12-21 review item 6: judge the OFFENCE position, not the end of
		// the epoch. An EXIT confirmed inside the offence epoch but after the
		// offence used to remove the offender and make the slash inapplicable
		// (exit first, never be slashed). The stake must still be bonded there;
		// an exit before the epoch boundary still excludes it.
		long slots = store.getParams() != null ? store.getParams().getSlotsPerEpoch() : 0L;
		long offencePositionBound = slots > 0 ? Math.max(0L, targetEpoch * slots - 1L) : -1L;
		// Branch-first: derive the bond's confirmed generation from the
		// ancestry itself. A branch that carries lifecycle facts is authoritative
		// and a local stake row must never turn a non-applicable proof valid.
		if (net.bigtai.server.service.StakeService.validatorActiveAtOffenceFromBlocks(
				store, anchor, pubkey, offencePositionBound)) {
			return true;
		}
		if (net.bigtai.server.service.StakeService.branchHasLifecycleEvents(store, anchor)) {
			return false;
		}
		// Legacy fixture fallback when the branch has no stake/exit/slashing
		// lifecycle blocks at all (unit tests seeding stake rows directly).
		for (net.bigtai.core.StakeRecord record
				: store.getActiveStakeDepositsOnAncestryAtPosition(targetEpoch, anchor,
						offencePositionBound)) {
			if (record != null && record.getPubkey() != null
					&& java.util.Arrays.equals(record.getPubkey(), pubkey)) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Item 14 (2026-12-19 review): true only for a block whose SOLE transaction
	 * is an input-less, output-less protocol message (the LayerAnchor carrier).
	 * Such a block carries no value and may be fee-exempt; anything else must
	 * pay the normal fee.
	 */
	static boolean isSoleAnchorMessage(Block block) {
		if (block == null || block.getTransactions() == null || block.getTransactions().size() != 1) {
			return false;
		}
		Transaction tx = block.getTransactions().get(0);
		if (tx == null) {
			return false;
		}
		boolean noInputs = tx.getInputs() == null || tx.getInputs().isEmpty();
		boolean noOutputs = tx.getOutputs() == null || tx.getOutputs().isEmpty();
		return noInputs && noOutputs;
	}

	/**
	 * 2026-12-24 bridge review (C2): a standalone L1 light-client update
	 * ({@code BridgeLightClientUpdate}) is a data-only protocol message, like a
	 * sole LayerAnchor: it has no inputs and no outputs, so the
	 * crossChainMintBlock exemption (which requires an output) does not cover
	 * it, yet it has no input to pay a fee from. Its payload is fully validated
	 * by the bridge's CROSSTANGLE handler on connect, so exempting the block
	 * from the fee gate cannot make it free spam.
	 */
	static boolean isSoleBridgeUpdateMessage(Block block) {
		if (block == null || block.getTransactions() == null || block.getTransactions().size() != 1) {
			return false;
		}
		Transaction tx = block.getTransactions().get(0);
		if (tx == null || !"BridgeLightClientUpdate".equals(tx.getDataClassName())
				|| tx.getData() == null) {
			return false;
		}
		boolean noInputs = tx.getInputs() == null || tx.getInputs().isEmpty();
		boolean noOutputs = tx.getOutputs() == null || tx.getOutputs().isEmpty();
		return noInputs && noOutputs;
	}

	public void checkTokenUnique(Block block, BlockStoreInterface store)
			throws BlockStoreException, JsonParseException, JsonMappingException, IOException {
		/*
		 * Token is unique with token name and domain
		 */
		TokenInfo currentToken = new TokenInfo().parse(block.getTransactions().get(0).getData());
		if (store.getTokennameAndDomain(currentToken.getToken().getTokenname(),
				currentToken.getToken().getDomainNameBlockHash()) && currentToken.getToken().getTokenindex() == 0) {
			throw new VerificationException(" Token name and domain exists.");
		}
	}

	/*
	 * Checks if the block is valid based on itself and its dependencies. Rechecks
	 * formal criteria too. If SolidityState.getSuccessState() is returned, the
	 * block is valid. If SolidityState.getFailState() is returned, the block is
	 * invalid. Otherwise, appropriate solidity states are returned to imply missing
	 * dependencies.
	 */
	private SolidityState checkFullBlockSolidity(Block block, boolean throwExceptions, List<BlockWrap> allPredecessors,
			boolean allowMissingPredecessor, BlockStoreInterface store) {
		return checkFullBlockSolidity(block, throwExceptions, allPredecessors, allowMissingPredecessor, store, false);
	}

	private SolidityState checkFullBlockSolidity(Block block, boolean throwExceptions, List<BlockWrap> allPredecessors,
			boolean allowMissingPredecessor, BlockStoreInterface store, boolean batch) {
		return checkFullBlockSolidityInternal(block, throwExceptions, allPredecessors,
				allowMissingPredecessor, ReferenceVerdicts.validationView(store, this), batch);
	}

	private SolidityState checkFullBlockSolidityInternal(Block block, boolean throwExceptions,
			List<BlockWrap> allPredecessors, boolean allowMissingPredecessor, BlockStoreInterface store,
			boolean batch) {
		try {
			ServiceBaseConnect servicebase = newServiceBaseConnect();
			BlockWrap storedPrev = servicebase.getBlockWrap(block.getPrevBlockHash(), store);
			BlockWrap storedPrevBranch = servicebase.getBlockWrap(block.getPrevBranchBlockHash(), store);

			if (block.getHash() == Sha256Hash.ZERO_HASH) {
				if (throwExceptions)
					throw new VerificationException("Lucky zeros not allowed");
				return SolidityState.getFailState();
			}
			// Check predecessor blocks exist
			if (storedPrev == null && !allowMissingPredecessor) {
				return SolidityState.from(block.getPrevBlockHash(), true);
			}
			if (storedPrevBranch == null && !allowMissingPredecessor) {
				return SolidityState.from(block.getPrevBranchBlockHash(), true);
			}
			if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
				if (throwExceptions)
					throw new GenesisBlockDisallowedException();
				return SolidityState.getFailState();
			}

			// C2 (2026-12-03 review): check height, all required max +1. The
			// check was commented out, so a block could claim any height (a
			// negative one, or parent + 1000). Height orders referenced-block
			// windows, bond release and range sync, and a bogus value made a fee
			// mintable twice.
			if (block.getHeight() < 0) {
				if (throwExceptions)
					throw new VerificationException("Negative height");
				return SolidityState.getFailState();
			}
			// The exact height rule for BEACONS includes the reward parent and is
			// enforced in checkFullRewardSolidity. Here it covers the DAG-only
			// block types.
			if (block.getBlockType() != BlockType.BLOCKTYPE_BEACON
					&& storedPrev != null && storedPrevBranch != null) {
				long expectedHeight = Math.max(storedPrev.getBlock().getHeight(),
						storedPrevBranch.getBlock().getHeight()) + 1;
				if (block.getHeight() != expectedHeight) {
					if (throwExceptions)
						throw new VerificationException("Wrong height");
					return SolidityState.getFailState();
				}
			}
			// Disallow someone burning other people's orders
			if (block.getBlockType() != BlockType.BLOCKTYPE_ORDER_OPEN) {
				for (Transaction tx : block.getTransactions())
					if (tx.getDataClassName() != null && tx.getDataClassName().equals("OrderOpen")) {
						if (throwExceptions)
							throw new MalformedTransactionDataException();
						return SolidityState.getFailState();
					}
			}
			if (!allowMissingPredecessor) {
				// Check timestamp: enforce monotone time increase
				if (block.getTimeSeconds() < storedPrev.getBlock().getTimeSeconds()
						|| block.getTimeSeconds() < storedPrevBranch.getBlock().getTimeSeconds()) {
					if (throwExceptions)
						throw new TimeReversionException();
					return SolidityState.getFailState();
				}

				// PoW difficulty/consensus inheritance is not enforced for
			// non-beacon blocks in PoS mode — Casper/GHOST handle fork
			// choice and finality independently of lastMiningRewardBlock
			// and difficultyTarget, which are vestigial PoW fields.
			}
			// Check transactions are solid
			SolidityState transactionalSolidityState = checkFullTransactionalSolidity(block, block.getHeight(),
					throwExceptions, store, batch);
			if (!(transactionalSolidityState.getState() == State.Success)) {
				return transactionalSolidityState;
			}

			// Check type-specific solidity
			SolidityState typeSpecificSolidityState = checkFullTypeSpecificSolidity(block, storedPrev, storedPrevBranch,
					block.getHeight(), throwExceptions, store);
			if (!(typeSpecificSolidityState.getState() == State.Success)) {
				return typeSpecificSolidityState;
			}

			return SolidityState.getSuccessState();
		} catch (VerificationException e) {
			throw e;
		} catch (BlockInvalidException e) {
			if (throwExceptions)
				throw new VerificationException(e.getMessage(), e);
			return SolidityState.getFailState();
		} catch (Exception e) {
			logger.error("Unhandled exception in checkSolidity: ", e);
			// H4 (2026-12-03 review): a NON-verification failure (a temporary
			// store/IO error) is not evidence that the block is invalid. Marking
			// it Invalid made the confirming beacon skip it on THIS node only,
			// silently diverging the UTXO sets. Retry instead.
			if (throwExceptions)
				throw new net.bigtai.exception.VerificationException.MissingDependencyException(
						"Transient solidity failure: " + e);
			return SolidityState.fromMissingCalculation(block.getHash());
		}
	}

	private static int countLayerAnchors(Block block) {
		int count = 0;
		if (block == null || block.getTransactions() == null) {
			return 0;
		}
		for (Transaction tx : block.getTransactions()) {
			if ("LayerAnchor".equals(tx.getDataClassName()) && tx.getData() != null) {
				count++;
			}
		}
		return count;
	}

	/**
	 * V3 (2026-12-17 review): true when every non-coinbase input spends a
	 * bridge peg-in vault output. Only such a peg-out is fee-exempt without an
	 * anchor; an ordinary CROSSTANGLE must pay the normal fee.
	 */
	/**
	 * Item 2 (2026-12-19 review): a vault spend is a PURE function of the block
	 * and the UTXOs it references, using the genesis-fixed vault scripts. The
	 * old check asked this node's {@code vault} table, which only the node that
	 * served the peg-in ever wrote, so peers rejected every peg-in and the
	 * bridge node kept them.
	 *
	 * <p>Peg-in shape: one transaction, one input, one output paying a vault
	 * script with at least the configured minimum. Release shape: every
	 * non-coinbase input spends an output that carries a vault script.</p>
	 */
	/**
	 * 2026-12-21 review item 11: a peg-in must declare PegInInfo{chainId}
	 * naming a bridge-listed chain and pay that chain's genesis vault script.
	 * Merely being a 1-in/1-out payment is not enough (a self-issued token split
	 * into 1-unit outputs bought free blocks). Non-peg-in shapes fall through to
	 * the release test, which is how a peg-out spends a vault output.
	 */
	private static boolean isPegInMessage(Transaction tx, NetworkParameters params) {
		if (tx == null || tx.getData() == null || !"PegInInfo".equals(tx.getDataClassName())
				|| tx.getOutputs().size() != 1) {
			return false;
		}
		String chainId;
		try {
			@SuppressWarnings("unchecked")
			java.util.Map<String, Object> info = net.bigtai.utils.Json.jsonmapper()
					.readValue(tx.getData(), java.util.Map.class);
			Object declared = info.get("chainId");
			chainId = declared == null ? null : declared.toString();
		} catch (Exception e) {
			return false;
		}
		if (chainId == null || chainId.isEmpty()) {
			return false;
		}
		String chainVault = params.getBridgeVaultScripts().get(chainId);
		if (chainVault == null || chainVault.trim().isEmpty()) {
			return false;
		}
		TransactionOutput out = tx.getOutputs().get(0);
		return out.getValue() != null
				&& Utils.HEX.encode(out.getScriptBytes()).equalsIgnoreCase(chainVault.trim());
	}

	static boolean isVaultSpend(Block block, NetworkParameters params, BlockStoreInterface store)
			throws BlockStoreException {
		if (block == null || params == null || store == null || block.getTransactions() == null) {
			return false;
		}
		java.util.Set<String> vaultScripts = new java.util.HashSet<>();
		for (String script : params.getBridgeVaultScripts().values()) {
			if (script != null && !script.trim().isEmpty()) {
				vaultScripts.add(script.trim().toLowerCase(java.util.Locale.ROOT));
			}
		}
		if (vaultScripts.isEmpty()) {
			return false; // fail closed: no configured vault, no exemption
		}
		java.util.List<Transaction> txs = block.getTransactions();

		// Peg-in: the protocol message pays the vault script 1-in/1-out.
		if (txs.size() == 1) {
			Transaction tx = txs.get(0);
			if (!tx.isCoinBase() && tx.getInputs().size() == 1 && tx.getOutputs().size() == 1
					&& isPegInMessage(tx, params)) {
				TransactionOutput out = tx.getOutputs().get(0);
				TransactionInput in = tx.getInputs().get(0);
				if (out.getValue() != null
						&& out.getValue().getValue().compareTo(
								java.math.BigInteger.valueOf(params.getBridgeVaultMinAmount())) >= 0
						&& vaultScripts.contains(
								Utils.HEX.encode(out.getScriptBytes()).toLowerCase(java.util.Locale.ROOT))
						&& in.getOutpoint() != null) {
					// 2026-12-20 review item 24: a peg-in is a 1:1 LOCK of the
					// spent output. The old rule only required the output to be at
					// least the minimum, so a 1-unit payment to the vault script
					// (with a large input) was fee-exempt free spam. The amount and
					// token must match the input exactly.
					UTXO prev = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
							in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
					if (prev != null && prev.getValue() != null && prev.getValue().equals(out.getValue())) {
						return true;
					}
				}
			}
		}

		// Release: every spent output carries a vault script.
		boolean sawInput = false;
		for (Transaction tx : txs) {
			if (tx.isCoinBase()) {
				continue;
			}
			for (TransactionInput in : tx.getInputs()) {
				sawInput = true;
				if (in.getOutpoint() == null) {
					return false;
				}
				UTXO prev = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
						in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
				if (prev == null || prev.getScriptHex() == null
						|| !vaultScripts.contains(prev.getScriptHex().toLowerCase(java.util.Locale.ROOT))) {
					return false;
				}
			}
		}
		return sawInput;
	}

	private boolean checkUnique(List<TransactionOutPoint> allInputTx, TransactionOutPoint t) {
		for (TransactionOutPoint out : allInputTx) {
			if (t.getTxHash().equals(out.getTxHash()) && t.getBlockHash().equals(out.getBlockHash())
					&& t.getIndex() == out.getIndex()) {
				return true;
			}
		}
		return false;

	}

	/*
	 * Checks if the block is formally correct without relying on predecessors
	 */
	public SolidityState checkFormalBlockSolidity(Block block, boolean throwExceptions) {
		return checkFormalBlockSolidity(block, throwExceptions, null);
	}

	public SolidityState checkFormalBlockSolidity(Block block, boolean throwExceptions,
			BlockStoreInterface store) {
		return checkFormalBlockSolidityInternal(block, throwExceptions,
				ReferenceVerdicts.validationView(store, this));
	}

	private SolidityState checkFormalBlockSolidityInternal(Block block, boolean throwExceptions,
			BlockStoreInterface store) {
		try {
			if (block.getHash() == Sha256Hash.ZERO_HASH) {
				if (throwExceptions)
					throw new VerificationException("Lucky zeros not allowed");
				return SolidityState.getFailState();
			}

			if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
				if (throwExceptions)
					throw new GenesisBlockDisallowedException();
				return SolidityState.getFailState();
			}

			// Disallow someone burning other people's orders
			if (block.getBlockType() != BlockType.BLOCKTYPE_ORDER_OPEN) {
				for (Transaction tx : block.getTransactions())
					if (tx.getDataClassName() != null && tx.getDataClassName().equals("OrderOpen")) {
						if (throwExceptions)
							throw new MalformedTransactionDataException();
						return SolidityState.getFailState();
					}
			}

			// Check transaction solidity
			SolidityState transactionalSolidityState = checkFormalTransactionalSolidity(block, throwExceptions);
			if (!(transactionalSolidityState.getState() == State.Success)) {
				return transactionalSolidityState;
			}

			// Check type-specific solidity
			SolidityState typeSpecificSolidityState = checkFormalTypeSpecificSolidity(block, throwExceptions, store);
			if (!(typeSpecificSolidityState.getState() == State.Success)) {
				return typeSpecificSolidityState;
			}

			return SolidityState.getSuccessState();
		} catch (VerificationException e) {
			throw e;
		} catch (net.bigtai.server.data.TransientCheckException e) {
			// VAL-N6 (2026-12-15 review): an unreadable EXIT/STAKE chain fact is
			// a deferral, not an Invalid verdict.
			throw e;
		} catch (BlockInvalidException e) {
			if (throwExceptions)
				throw new VerificationException(e.getMessage(), e);
			return SolidityState.getFailState();
		} catch (BlockStoreException e) {
			// A plain checked store failure during the formal pass is missing
			// chain state. It used to fall into the generic catch and become a
			// permanent Invalid verdict on this node only. An explicit
			// BlockInvalidException wrapped by a checked store error remains a
			// deterministic Invalid verdict.
			if (!isTransientFailure(e)) {
				if (throwExceptions)
					throw new VerificationException(e.getMessage(), e);
				return SolidityState.getFailState();
			}
			if (throwExceptions)
				throw new VerificationException.MissingDependencyException(
						"Formal solidity store failure: " + e.getMessage());
			return SolidityState.fromMissingCalculation(block.getHash());
		} catch (Exception e) {
			logger.error("Unhandled exception in checkSolidity: ", e);
			if (throwExceptions)
				throw new VerificationException(e);
			return SolidityState.getFailState();
		}
	}

	private SolidityState checkRequiredAndOk(Block block, boolean throwExceptions, List<BlockWrap> allRequirements,
			BlockStoreInterface store) throws BlockStoreException {
		//
		for (BlockWrap pred : allRequirements) {
				if (pred == null)
				return SolidityState.from(Sha256Hash.ZERO_HASH, true);
			if (pred.getBlock().getBlockType().requiresCalculation()) {
				long solid = pred.getBlockEvaluation().getSolid();
				if (solid != 2) {
					// The in-memory evaluation is a cache read and can be stale:
					// solid=0/1 is transient, and a concurrent reader can write
					// its pre-promotion value after the promotion evicted the
					// entry. Deferring on that stale value froze the L0 observer
					// replay on a parent the store already had at solid=2.
					// Re-read the small authoritative row before deciding.
					net.bigtai.core.BlockEvaluation fresh = store
							.getBlockEvaluationsByhashs(pred.getBlockHash());
					if (fresh != null) {
						if (fresh.getSolid() == 2 && solid != 2) {
							logger.info("stale evaluation for {}: cachedSolid={} dbSolid=2; using DB",
									pred.getBlockHash(), solid);
						}
						solid = fresh.getSolid();
					}
				}
				if (solid != 2)
					return SolidityState.fromMissingCalculation(pred.getBlockHash());
			}
		}
		return SolidityState.getSuccessState();
	}

	public void checkBlockBeforeSave(Block block, BlockStoreInterface store) throws BlockStoreException {

		block.verifyHeader();
		// Layer scoping: a node only accepts block types allowed by its
		// NetworkParameters. Layer 0 nodes accept the full settlement set; a
		// Layer 1 sub-chain node rejects types that belong to another layer.
		// See LAYERING-PLAN.md. (No-op for L0 today, which allows all types.)
		if (!networkParameters.getAllowedBlockTypes().contains(block.getBlockType())) {
			throw new VerificationException(
					"Block type " + block.getBlockType() + " is not allowed on chain " + networkParameters.getChainId());
		}
		if (!checkSpentAndConflict(new HashSet<BlockWrap>(), initBlockWrap(block), false, store))
			throw new ConflictPossibleException("Conflict Possible");
		checkDomainname(block);
	}

	public void checkDomainname(Block block) {
		switch (block.getBlockType()) {
		case BLOCKTYPE_TOKEN_CREATION:
			TokenInfo currentToken = new TokenInfo().parseChecked(block.getTransactions().get(0).getData());
			if (TokenType.domainname.ordinal() == currentToken.getToken().getTokentype()) {
				if (!DomainValidator.getInstance().isValid(currentToken.getToken().getTokenname()))
					throw new VerificationException("Domain name is not valid.");
			}
			break;
		default:
			break;
		}
	}

	/*
	 * spendpending has timeout for 5 minute return false, if there is spendpending
	 * and timeout not
	 */
	public boolean checkSpendpending(UTXO output) {
		int SPENTPENDINGTIMEOUT = 300000;
		if (output.isSpendPending()) {
			return (System.currentTimeMillis() - output.getSpendPendingTime()) > SPENTPENDINGTIMEOUT;
		}
		return true;

	}

	/**
	 * Shared across all ServiceBaseCheck instances (they are created per call):
	 * a fixed pool that lives for the JVM lifetime instead of being torn down
	 * and recreated on every block solidity check.
	 */
	private static final ExecutorService scriptVerificationExecutor = Executors.newFixedThreadPool(
			Runtime.getRuntime().availableProcessors(), new ContextPropagatingThreadFactory("Script verification"));

	/**
	 * A job submitted to the executor which verifies signatures.
	 */
	private static class Verifier implements Callable<VerificationException> {
		final Transaction tx;
		final List<Script> prevOutScripts;
		final Set<VerifyFlag> verifyFlags;

		public Verifier(final Transaction tx, final List<Script> prevOutScripts, final Set<VerifyFlag> verifyFlags) {
			this.tx = tx;
			this.prevOutScripts = prevOutScripts;
			this.verifyFlags = verifyFlags;
		}

		@Nullable
		@Override
		public VerificationException call() throws Exception {
			try {
				ListIterator<Script> prevOutIt = prevOutScripts.listIterator();
				for (int index = 0; index < tx.getInputs().size(); index++) {
					tx.getInputs().get(index).getScriptSig().correctlySpends(tx, index, prevOutIt.next(), verifyFlags);
				}
			} catch (VerificationException e) {
				return e;
			}
			return null;
		}
	}

	public SolidityState checkRewardChainLink(Block rewardBlock, BlockStoreInterface store)
			throws BlockStoreException {
		RewardInfo rewardInfo = new RewardInfo().parseChecked(rewardBlock.getTransactions().get(0).getData());

		// Check previous reward blocks exist and get their approved sets
		Sha256Hash prevRewardHash = rewardInfo.getPrevRewardHash();
		if (prevRewardHash == null)
			throw new VerificationException("Missing previous reward block: " + prevRewardHash);

		Block prevRewardBlock = store.get(prevRewardHash);
		if (prevRewardBlock == null)
			return SolidityState.fromPrevReward(prevRewardHash, true);
		if (prevRewardBlock.getBlockType() != BlockType.BLOCKTYPE_BEACON
				&& prevRewardBlock.getBlockType() != BlockType.BLOCKTYPE_INITIAL)
			throw new VerificationException("Previous reward block is not reward block.");

		// C-2: the chainlength is a pure function of the reward parent. The
		// embedded value is signed, but it still has to match parent + 1; the
		// old "raise-to-embedded" repair let a beacon claim any height and
		// permanently collapse/displace the winning chain. If the parent's row
		// is not available here, DEFER (retry) rather than guessing.
		long parentChainlength = store.getRewardChainLength(prevRewardHash);
		if (parentChainlength < 0)
			return SolidityState.fromPrevReward(prevRewardHash, true);
		long expectedChainlength = parentChainlength + 1;
		long declaredChainlength = rewardInfo.getChainlength();
		if (declaredChainlength != expectedChainlength) {
			// Return a fail state, not an exception: checkSolidity(throwExceptions
			// =false) is a predicate, and the connect wrapper turns FailState into
			// the rejection/throw for the save path.
			return SolidityState.getFailState();
		}
		// Bridge light-client commitment: an epoch-boundary block may commit
		// the canonical weighted validator set. A present commitment is a
		// consensus rule and must equal the set derived from the parent
		// ancestry; a non-boundary block must not carry one.
		Sha256Hash committedSet = rewardInfo.getValidatorSetHash();
        if (committedSet != null) {
            long slots = networkParameters.getSlotsPerEpoch();
            if (!net.bigtai.server.service.BridgeLightClientCommitments
                    .isCheckpointChainlength(declaredChainlength, slots)) {
				return SolidityState.getFailState();
			}
			Sha256Hash expected = net.bigtai.server.service.BridgeLightClientCommitments
					.validatorSetHashForBoundary(store,
							declaredChainlength / slots, prevRewardHash, declaredChainlength);
            if (expected == null || !expected.equals(committedSet)) {
                return SolidityState.getFailState();
            }
        } else if (networkParameters != null && networkParameters.isBridgeLightClientEnabled()
                && net.bigtai.server.service.BridgeLightClientCommitments
                        .isCheckpointChainlength(declaredChainlength,
                                networkParameters.getSlotsPerEpoch())) {
            // Light-client chains require every epoch boundary to commit the
            // canonical validator set; an omitted commitment cannot build a
            // certificate and is a deterministic consensus error.
            return SolidityState.getFailState();
        }

		return SolidityState.getSuccessState();
	}

	public SolidityState checkRewardReferencedBlocks(Block rewardBlock, BlockStoreInterface store)
			throws BlockStoreException {
		return checkRewardReferencedBlocksInternal(rewardBlock,
				ReferenceVerdicts.validationView(store, this));
	}

	private SolidityState checkRewardReferencedBlocksInternal(Block rewardBlock, BlockStoreInterface store)
			throws BlockStoreException {
		try {
			RewardInfo rewardInfo = new RewardInfo().parseChecked(rewardBlock.getTransactions().get(0).getData());

			// Check previous reward blocks exist and get their approved sets
			Sha256Hash prevRewardHash = rewardInfo.getPrevRewardHash();
			if (prevRewardHash == null)
				throw new VerificationException("Missing previous block reference." + prevRewardHash);
			// K2 (2026-12-04 review): one beacon settles at most MAX_PER_CYCLE
			// references. Rejecting an oversized set here (a signed, deterministic
			// rule) prevents the confirmation pass from settling a strict subset
			// while the reward paid for the whole declared set.
			if (rewardInfo.getBlocks() != null
					&& rewardInfo.getBlocks().size() > SettlementReferences.MAX_PER_CYCLE) {
				throw new VerificationException("Referenced block set exceeds the per-cycle limit of "
						+ SettlementReferences.MAX_PER_CYCLE);
			}
			// H-b (latest review): selection equality is not checkable from a
			// declared set alone (see the matching note in rewardSolidity). The
			// size bound and the ancestry-scoped conflict rule are enforced.

			Block prevRewardBlock = store.get(prevRewardHash);
			if (prevRewardBlock == null)
				return SolidityState.fromPrevReward(prevRewardHash, true);
			if (prevRewardBlock.getBlockType() != BlockType.BLOCKTYPE_BEACON
					&& prevRewardBlock.getBlockType() != BlockType.BLOCKTYPE_INITIAL)
				throw new VerificationException("Previous reward block is not reward block.");

			// Get all blocks approved by previous reward blocks
			long cutoffHeight = getRewardCutoffHeight(prevRewardHash, store);
			if (cutoffHeight < 0) {
				// Predecessor chain not fully synced — the cutoff cannot be
				// verified. Defer (never reject): the check re-runs once the
				// chain is synced. Previously this NPE'd and stalled the chain.
				return SolidityState.fromPrevReward(prevRewardHash, true);
			}

			// A missing branch summary at a confirmed parent is missing chain
			// state and defers; an unconfirmed parent with declared references
			// derives its outcome from its confirmed ancestry at the parent's
			// chainlength, so this node reaches the same child verdict as a
			// node where the parent is already confirmed.
			ReferenceVerdicts.BranchRecorded recorded =
					ReferenceVerdicts.recordedOnBranchForValidation(store, prevRewardHash, this);
			ReferenceVerdicts.Result referenceVerdict;
			try {
				referenceVerdict = SettlementReferences.resolveForValidation(rewardInfo.getBlocks(),
						networkParameters.orderSettlementChain(), rewardInfo.getChainlength(),
						prevRewardHash, store, this, recorded).verdict();
			} catch (MissingDependencyException missing) {
				throw missing;
			} catch (TransientCheckException transientFailure) {
				throw transientFailure;
			} catch (BlockStoreException readFailure) {
				throw readFailure;
			}
			// C1: only the references this beacon actually settles must be
			// conflict-free on the beacon's own reward ancestry. A deferred
			// reference is not confirmed, so its unavailable/unconfirmed source
			// output cannot make the beacon stall or become Invalid.
			if (!SettlementReferences.validateDeclaredForValidation(referenceVerdict.accepted(),
					prevRewardHash, rewardBlock.getHash(), store, this)) {
				throw new VerificationException("Referenced block set has a conflicting spend");
			}
			if (rewardInfo.getBlocks() != null) {
				for (Sha256Hash hash : rewardInfo.getBlocks()) {
					if (referenceVerdict.isVetoed(hash) || referenceVerdict.isDeferred(hash)
							|| recorded.isDecided(hash)) {
						continue; // not confirmed here; no body load on a pruned node
					}
					BlockWrap block = newServiceBaseConnect().getBlockWrap(hash, store);
					if (block == null)
						return SolidityState.fromReferenced(hash, true);
					if (block.getBlock().getHeight() <= cutoffHeight && cutoffHeight > 0)
						throw new VerificationException("Referenced blocks are below cutoff height.");
				}
			}

		} catch (BlockStoreException e) {
			throw e;
		} catch (MissingDependencyException e) {
			throw e;
		} catch (TransientCheckException e) {
			throw e;
		} catch (Exception e) {
			throw new VerificationException("checkRewardReferencedBlocks not completed:", e);
		}

		return SolidityState.getSuccessState();
	}

	public GetTXRewardResponse getMaxConfirmedReward(Map<String, Object> request, BlockStoreInterface store)
			throws BlockStoreException {

		return GetTXRewardResponse.create(cacheBlockService.getMaxConfirmedReward(store));

	}

	public GetTXRewardListResponse getAllConfirmedReward(Map<String, Object> request, BlockStoreInterface store)
			throws BlockStoreException {

		return GetTXRewardListResponse.create(store.getAllConfirmedReward());

	}

}
