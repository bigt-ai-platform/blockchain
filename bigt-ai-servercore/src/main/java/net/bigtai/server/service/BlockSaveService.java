package net.bigtai.server.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException.UnsolidException;
import net.bigtai.kafka.KafkaConfiguration;
import net.bigtai.kafka.KafkaMessageProducer;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ScheduleConfiguration;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.BatchBlock;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreService;
import net.bigtai.store.DurableAdmissionStore;

/**
 * <p>
 * Provides services for blocks.
 * </p>
 */
@Service
public class BlockSaveService {

	/**
	 * Block types whose transactions are independent actions carrying their own
	 * beneficiary/funding. Packing several in one block makes the block-level
	 * validator read only transaction zero while connect/confirm touches every
	 * transaction, so each must be its own block. This includes prediction
	 * contract events and ORDER open/cancel.
	 */
	private static final java.util.Set<BlockType> SINGLE_TRANSACTION_BATCH_TYPES = java.util.Set.of(
			BlockType.BLOCKTYPE_STABLECOIN_POLICY,
			BlockType.BLOCKTYPE_SECURITY_ACTION,
			BlockType.BLOCKTYPE_SECURITY_CLAIM,
			BlockType.BLOCKTYPE_CONTRACT_EVENT,
			BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
			BlockType.BLOCKTYPE_ORDER_OPEN,
			BlockType.BLOCKTYPE_ORDER_CANCEL);

	static boolean requiresSingletonBatch(BlockType type) {
		return SINGLE_TRANSACTION_BATCH_TYPES.contains(type);
	}

	/**
	 * The persisted-row path is shared with L0. Only the L1 ORDER deployment
	 * gets the new action splitting/retry behaviour; L0 keeps its historical
	 * block composition.
	 */
	private static final java.util.Set<BlockType> PERSISTED_L1_ACTION_TYPES = java.util.Set.of(
			BlockType.BLOCKTYPE_CONTRACT_EVENT,
			BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
			BlockType.BLOCKTYPE_ORDER_OPEN,
			BlockType.BLOCKTYPE_ORDER_CANCEL);

	private boolean requiresPersistedSingleton(BlockType type) {
		return networkParameters.orderSettlementChain() && PERSISTED_L1_ACTION_TYPES.contains(type);
	}

	/** Final publisher check: never publish an action another queue now owns. */
	private boolean publisherOwns(Block block, BlockStoreInterface store, String owner) throws BlockStoreException {
		if (!networkParameters.orderSettlementChain() || !(store instanceof DurableAdmissionStore durableStore)) {
			return true;
		}
		for (Transaction tx : block.getTransactions()) {
			if (!owner.equals(durableStore.getActionAdmissionOwner(tx.getHash()))) {
				return false;
			}
		}
		return true;
	}

	/**
	 * True when every action transaction carries a PUBLISHED claim whose writing
	 * block is confirmed: the action already reached the chain and its queue row
	 * is only crash residue.
	 */
	private boolean alreadyPublished(Block action, BlockStoreInterface store) throws BlockStoreException {
		if (!networkParameters.orderSettlementChain() || !(store instanceof DurableAdmissionStore durableStore)) {
			return false;
		}
		for (Transaction tx : action.getTransactions()) {
			if (!"PUBLISHED".equals(durableStore.getActionAdmissionOwner(tx.getHash()))) {
				return false;
			}
			// Legacy claims recorded no publishing block; adopt it from the
			// transaction status/output rows so confirmed residue is recognised
			// (and can be dropped) instead of being retained forever.
			durableStore.adoptPublishedBlockFromStatus(tx.getHash());
			if (!durableStore.isActionPublishedConfirmed(tx.getHash())) {
				return false;
			}
		}
		return true;
	}

	/**
	 * Publish an action block while holding its admission rows locked, so a
	 * concurrent takeover cannot land between the ownership check and the write.
	 *
	 * <p>The block and its publication claims are committed together: the
	 * block write must not commit its own transaction (that would release the
	 * claim row locks before {@code markActionPublished}), and the block is
	 * announced only after the claim commit. A crash between commit and
	 * broadcast leaves both durable, so a retry can never publish a second
	 * block while the first is already on disk.</p>
	 */
	private void saveOwnedBatchBlock(Block block, DurableAdmissionStore store, String owner) throws Exception {
		boolean ownedAtEntry = !store.isDatabaseBatchWrite();
		boolean ownBatch = ownedAtEntry;
		boolean committed = false;
		try {
			if (ownBatch) {
				store.beginDatabaseBatchWrite();
			}
			for (Transaction tx : block.getTransactions()) {
				if (!store.assertActionAdmissionOwner(tx.getHash(), owner)) {
					throw new IllegalStateException("publication ownership lost for " + tx.getHash());
				}
			}
			// The caller owns the transaction: persist without an inner
			// begin/commit and without announcing, so the claim update below
			// commits atomically with the block.
			saveBatchBlock(block, store, false, false);
			for (Transaction tx : block.getTransactions()) {
				if (!store.markActionPublished(tx.getHash(), owner, block.getHash())) {
					throw new IllegalStateException("publication ownership lost after write for " + tx.getHash());
				}
			}
			if (ownBatch) {
				store.commitDatabaseBatchWrite();
				ownBatch = false;
				committed = true;
			}
		} catch (Exception e) {
			if (ownBatch) {
				try {
					store.abortDatabaseBatchWrite();
				} catch (Exception ignore) {
				}
				try {
					cacheBlockService.evictBlock(block, store);
				} catch (Exception ignore) {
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
		// Announce only after OUR transaction committed the block and claim. A
		// nested caller (none today) owns the commit and is responsible for
		// announcing after it completes.
		if (committed) {
			try {
				broadcastBlock(block);
			} catch (RuntimeException e) {
				logger.warn("published action block {} could not be broadcast: {}", block.getHashAsString(),
						e.getMessage());
			}
		}
	}

	private record PendingAction(Block block, Sha256Hash sourceRow, boolean sourceSingleton) {
	}

	@Autowired
	protected StoreService storeService;

	@Autowired
	protected NetworkParameters networkParameters;
	@Autowired
	BlockStoreService blockgraph;
	@Autowired
	protected KafkaConfiguration kafkaConfiguration;
	@Autowired(required = false)
	protected KafkaMessageProducer kafkaMessageProducer;
	@Autowired(required = false)
	protected GossipProtocol gossipProtocol;
	@org.springframework.beans.factory.annotation.Autowired(required = false)
	@org.springframework.context.annotation.Lazy
	protected P2PRelayService p2pRelayService;
	@Autowired
	protected ServerConfiguration serverConfiguration;
	@Autowired
	protected CacheBlockPrototypeService cacheBlockPrototypeService;
	@Autowired
	protected MempoolService mempoolService;
	@Autowired
	protected FeeService feeService;
	@Autowired
	protected ScheduleConfiguration scheduleConfiguration;
	@Autowired
	protected net.bigtai.server.service.CacheBlockService cacheBlockService;
	@Autowired
	protected com.fasterxml.jackson.databind.ObjectMapper jsonmapper;
	// Resolved lazily via ObjectProvider to break the circular reference
	// blockSaveService -> crosstangleProcessorImpl -> anchorService -> blockSaveService.
	@Autowired
	protected org.springframework.beans.factory.ObjectProvider<CrosstangleProcessor> crosstangleProcessorProvider;
	// Resolved lazily via ObjectProvider to break the circular reference
	// blockSaveService -> stakeService -> blockSaveService.
	@Autowired
	protected org.springframework.beans.factory.ObjectProvider<StakeService> stakeServiceProvider;
	private static final Logger logger = LoggerFactory.getLogger(BlockSaveService.class);

	// Public/validator-run defaults: keep each block small enough for a
	// modest (2–4 GB) validator. 250 PQ-signed txs are roughly 1.3–1.8 MB;
	// the old 2000-tx default produced 10–14 MB blocks and OOM'd the 3 GB
	// prod node. Operators with larger hosts can raise this explicitly.
	public static int BATCH_TX_PER_BLOCK = Integer.getInteger("batch.txPerBlock", 250); // adjustable for testing
	public static int BATCH_PARALLELISM = Math.max(8, Runtime.getRuntime().availableProcessors() * 2);
	private static final ExecutorService parallelBatchPool = Executors.newFixedThreadPool(BATCH_PARALLELISM);

	public void saveBlock(Block block, BlockStoreInterface store) throws Exception {
		blockgraph.addBlock(block, false, store);
		accumulateBlockFees(block, store);
		notifyChainDerived(block, store);
		broadcastBlock(block);
	}

	/** Permissive variant used by token creation (MultiSignServiceCreate).
	 *  The block has already passed checkFullTokenSolidity, so strict
	 *  re-validation in addBlock would reject it for unrelated reasons. */
	public void saveBlockPermissive(Block block, BlockStoreInterface store) throws Exception {
		// Same stale-hash guard as saveBatchBlock: token creations and other
		// client-built blocks reach persistence through this path, and a tx
		// hash cached before later mutations bakes a wrong merkle root into
		// the stored bytes (peers then reject the block on sync forever).
		block.invalidateTransactionHashes();
		// CROSSTANGLE blocks are cross-chain VALUE messages (peg-in/peg-out,
		// anchors): they must pass real consensus validation
		// (L0AnchorHandler.checkFull verifies scriptSig ownership, value
		// conservation and the anchor), so they are saved fail-closed — a block
		// that fails validation is rejected, never force-marked solid.
		// 2026-12-20 review item 25: this path is also reached from a block
		// handler while the OUTER connect already owns a database batch
		// (L0AnchorHandler -> BridgeService peg-in/peg-out). Forcing a nested
		// begin/commit there committed mid-connect. Own the transaction only
		// when no enclosing batch exists; otherwise let the outer connect commit.
		boolean manageTransaction = manageTransactionFor(store);
		if (block.getBlockType() == net.bigtai.core.BlockType.BLOCKTYPE_CROSSTANGLE) {
			// Item 15 (2026-12-19 review): batch=false so the strict per-tx
			// pass runs. The exemption it depends on is now the genesis-fixed
			// vault script (item 2), not this node's vault table.
			blockgraph.addNonChain(block, false, store, true, false, manageTransaction);
		} else {
			// VAL-N14 (2026-12-13 review): this is the client-submitted token
			// creation path. Batch mode skipped the UTXO, value-conservation and
			// script checks, so a validator could store/propose a beacon its peers
			// reject. Run the full per-transaction check.
			blockgraph.addNonChain(block, true, store, true, false, manageTransaction);
		}
		promoteValidatedBlock(block, store);
		// Mark the spent UTXOs as spend-pending so a wallet does not reuse a
		// fee UTXO already committed to this (as-yet unconfirmed) block —
		// otherwise two rapid token creations pick the same fee UTXO and
		// produce conflicting blocks that never confirm.
		updateSpendPendingAfterSave(block, store, manageTransaction);
		accumulateBlockFees(block, store);
		notifyCrosstangle(block, store);
		notifyChainDerived(block, store);
		broadcastBlock(block);
	}

	/**
	 * 2026-12-20 review item 25: own the database transaction only when no
	 * enclosing batch exists. A save reached from a block handler runs inside
	 * the outer connect's batch; forcing a nested begin/commit there committed
	 * mid-connect.
	 */
	boolean manageTransactionFor(BlockStoreInterface store) throws BlockStoreException {
		return store == null || !store.isDatabaseBatchWrite();
	}

	/**
	 * A nested save must update spend-pending on the enclosing batch's
	 * store/connection. Opening a second connection deadlocks on the row locks
	 * that batch already holds.
	 */
	void updateSpendPendingAfterSave(Block block, BlockStoreInterface store, boolean manageTransaction)
			throws BlockStoreException {
		if (manageTransaction) {
			blockgraph.updateTransactionOutputSpendPendingDo(block);
		} else {
			blockgraph.updateTransactionOutputSpendPendingForBlock(block, store);
		}
	}

	/**
	 * Promote only the MissingCalculation state left by addNonChain. A missing or
	 * invalid dependency must remain unsolid instead of being hidden by the local
	 * token-save shortcut.
	 */
	void promoteValidatedBlock(Block block, BlockStoreInterface store) throws BlockStoreException {
		BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(block.getHash());
		if (evaluation == null || (evaluation.getSolid() != 1 && evaluation.getSolid() != 2)) {
			throw new UnsolidException("Cannot save block " + block.getHashAsString() + " as solid; stored state="
					+ (evaluation == null ? "missing" : evaluation.getSolid()));
		}
		if (evaluation.getSolid() == 1) {
			store.updateBlockEvaluationSolid(block.getHash(), 2);
			// Drop the cached solid=1 row: a later read (sync/connect) must see
			// the promotion instead of the pre-promotion evaluation.
			cacheBlockService.evictBlockEvaluation(block.getHash());
		}
	}

	/** Batch variant: skips transaction re-verification, solidity checks,
	 *  AND cache operations.  Batch blocks are
	 *  transient mempool dumps that don't need archival. */
	public void saveBatchBlock(Block block, BlockStoreInterface store) throws Exception {
		saveBatchBlock(block, store, true, true);
	}

	/**
	 * @param manageTransaction false when the caller already owns the database
	 *            transaction and will commit it together with its own writes
	 *            (the publication-claim path). The inner
	 *            begin/commit in {@code addNonChain} must then be skipped.
	 * @param announce false to defer {@code broadcastBlock} until after the
	 *            publication claim has committed.
	 */
	protected void saveBatchBlock(Block block, BlockStoreInterface store, boolean manageTransaction, boolean announce)
			throws Exception {
		// Guard against stale in-memory tx hash caches: mempool tx objects can
		// carry a hash computed before later field changes. The merkle root is
		// written from the cached leaves while a syncing peer recomputes them
		// from the serialized bytes — producing a block whose root never
		// verifies anywhere else (observed as a permanent L1 sync stall).
		// Forcing recalculation here makes creator and verifier agree by
		// construction.
		block.invalidateTransactionHashes();
		store.setBatchDurability(true);
		try (AutoCloseable cacheFlag = net.bigtai.store.DatabaseFullBlockStoreBase.skipCacheForBatch();
		     AutoCloseable copyFlag = net.bigtai.store.DatabaseFullBlockStoreBase.usePgCopyForBatch()) {
			blockgraph.addNonChain(block, true, store, true, true, manageTransaction);
		} finally {
			// L4: an exception here used to leave a pooled connection stuck with
			// synchronous_commit=off — every later commit on that connection was
			// silently non-durable.
			store.setBatchDurability(false);
		}
		// Do NOT mark the block validated here unconditionally: addNonChain
		// already marks content-valid batch blocks (Success/MissingCalculation)
		// and must leave an Invalid block unmarked so the confirmation sweep
		// re-checks it instead of connecting rejected outputs.
		// Hand the parsed instance to the beacon sweep's memo so the next slot
		// does not re-deserialize this block from its stored bytes.
		net.bigtai.server.service.base.ServiceBaseConfirmation.cacheParsedBlock(block);
		accumulateBlockFees(block, store);
		markStatus(block, net.bigtai.server.data.TransactionStatus.BATCHED, store);
		notifyCrosstangle(block, store);
		notifyChainDerived(block, store);
		if (announce) {
			broadcastBlock(block);
		}
	}

	/** Applies chain-derived state (validator deposits, slashing, exits, ...) when a block is saved. */
	private void notifyChainDerived(Block block, BlockStoreInterface store) throws Exception {
		StakeService stakeService = stakeServiceProvider.getIfAvailable();
		if (stakeService == null) {
			return;
		}
		net.bigtai.core.BlockType type = block.getBlockType();
		if (type != net.bigtai.core.BlockType.BLOCKTYPE_STAKE && type != net.bigtai.core.BlockType.BLOCKTYPE_SLASHING
				&& type != net.bigtai.core.BlockType.BLOCKTYPE_EXIT) {
			return;
		}
		if (type == net.bigtai.core.BlockType.BLOCKTYPE_STAKE) {
			// N19: a valid STAKE block's key must be decodable on a node that
			// holds the block but has not applied/confirmed the branch yet.
			StakeService.rememberStakeKey(block, store);
		}
		if (stakeService.stateTransitionActive(block, store)) {
			// C1b: from the activation on, the transition is applied when the
			// block is CONFIRMED (PosTransitionService), never at save time.
			return;
		}
		if (block.getBlockType() == net.bigtai.core.BlockType.BLOCKTYPE_STAKE) {
			stakeService.applyStakeBlock(block, store);
		} else if (block.getBlockType() == net.bigtai.core.BlockType.BLOCKTYPE_SLASHING) {
			// STK-N2: confiscate at save, decide the penalty and mint at confirmation.
			stakeService.applySlashingBlockDeferred(block, store);
		} else if (block.getBlockType() == net.bigtai.core.BlockType.BLOCKTYPE_EXIT) {
			stakeService.applyExitBlock(block, store);
		}
	}

	/** Hands CROSSTANGLE (cross-chain message) blocks to the bridge module. */
	private void notifyCrosstangle(Block block, BlockStoreInterface store) throws Exception {
		CrosstangleProcessor crosstangleProcessor = crosstangleProcessorProvider.getIfAvailable();
		if (crosstangleProcessor == null || block.getBlockType() != net.bigtai.core.BlockType.BLOCKTYPE_CROSSTANGLE) {
			return;
		}
		crosstangleProcessor.onCrosstangleBlockSaved(block, store);
	}

	/** Best-effort status write for every user transaction in a block. */
	private void markStatus(Block block, net.bigtai.server.data.TransactionStatus status,
			BlockStoreInterface store) {
		try {
			net.bigtai.server.data.TransactionStatusRecord.markBlock(store, block, status, null,
					networkParameters);
		} catch (Exception e) {
			logger.debug("Failed to record {} status for block {}: {}", status, block.getHash(), e.getMessage());
		}
	}

	void accumulateBlockFees(Block block, BlockStoreInterface store) throws Exception {
		if (block.getTransactions() == null) return;

		String chainId = networkParameters.getChainId();
		java.math.BigInteger feeSurplus = java.math.BigInteger.ZERO;
		for (Transaction tx : block.getTransactions()) {
			if (tx.isCoinBase() || tx.getInputs() == null) continue;
			java.math.BigInteger txIn = java.math.BigInteger.ZERO;
			java.math.BigInteger txOut = java.math.BigInteger.ZERO;
			for (TransactionOutput out : tx.getOutputs()) {
				if (out.getValue().isBIG()) {
					txOut = txOut.add(out.getValue().getValue());
				}
			}
			// Batch-read missing input UTXOs per referenced (block, tx) instead of
			// one DB round-trip per input.
			java.util.Map<TransactionOutPoint, net.bigtai.core.UTXO> missing = new java.util.HashMap<>();
			java.util.Map<TransactionOutPoint, net.bigtai.core.Coin> inValues = new java.util.HashMap<>();
			for (TransactionInput in : tx.getInputs()) {
				TransactionOutput connected = in.getOutpoint().getConnectedOutput();
				if (connected != null) {
					inValues.put(in.getOutpoint(), connected.getValue());
				} else {
					missing.put(in.getOutpoint(), null);
				}
			}
			if (!missing.isEmpty()) {
				java.util.Map<Sha256Hash, java.util.List<TransactionOutPoint>> byTx = new java.util.HashMap<>();
				for (TransactionOutPoint op : missing.keySet()) {
					byTx.computeIfAbsent(op.getTxHash(), k -> new java.util.ArrayList<>()).add(op);
				}
				for (java.util.Map.Entry<Sha256Hash, java.util.List<TransactionOutPoint>> e : byTx.entrySet()) {
					java.util.List<Long> indices = new java.util.ArrayList<>();
					for (TransactionOutPoint op : e.getValue()) {
						indices.add(op.getIndex());
					}
					java.util.Map<Long, net.bigtai.core.UTXO> got = store.getTransactionOutputs(
							e.getValue().get(0).getBlockHash(), e.getKey(), indices);
					for (TransactionOutPoint op : e.getValue()) {
						net.bigtai.core.UTXO utxo = got.get(op.getIndex());
						if (utxo != null) {
							inValues.put(op, utxo.getValue());
						}
					}
				}
			}
			for (java.util.Map.Entry<TransactionOutPoint, net.bigtai.core.Coin> e : inValues.entrySet()) {
				net.bigtai.core.Coin inValue = e.getValue();
				if (inValue != null && inValue.isBIG()) {
					txIn = txIn.add(inValue.getValue());
				}
			}
			java.math.BigInteger surplus = txIn.subtract(txOut);
			// A BIG-denominated contract event deposits its declared offer as
			// contract collateral; only the remainder is fee revenue.
			surplus = surplus.subtract(declaredBigOffer(tx, store, surplus));
			// C2 (latest review): burned wrapped BIG is not fee revenue.
			surplus = surplus.subtract(
					net.bigtai.server.service.BridgeBurnFeePolicyRegistry
							.burnedBigAmount(tx, networkParameters));
			if (surplus.compareTo(java.math.BigInteger.ZERO) > 0) {
				feeSurplus = feeSurplus.add(surplus);
			}
		}

		if (feeSurplus.compareTo(java.math.BigInteger.ZERO) <= 0) return;

		byte[] existing = store.getPosState("fee", chainId);
		java.math.BigInteger current = existing == null
				? java.math.BigInteger.ZERO
				: new java.math.BigInteger(existing);
		java.math.BigInteger updated = current.add(feeSurplus);
		store.savePosState("fee", chainId, updated.toByteArray());
	}

	private java.math.BigInteger declaredBigOffer(Transaction tx, BlockStoreInterface store,
			java.math.BigInteger netBurn) {
		// Only the L1 order chain treats a declared offer as escrow rather than
		// fee. L0's fee accounting (and its settlement results) must not change.
		if (!networkParameters.orderSettlementChain() || tx.getData() == null) {
			return java.math.BigInteger.ZERO;
		}
		try {
			String className = tx.getDataClassName();
			if ("ContractEventInfo".equals(className)) {
				// Prediction settlement only separates the fee from BIG
				// collateral under the hardened rule. Below activation the
				// executor treats the verified net burn as collateral, so
				// subtracting the declaration here would book the same value
				// twice (collateral + fee). Keep the historical fee result.
				if (!hardenedPredictionFeeRule(store)) {
					return java.math.BigInteger.ZERO;
				}
				net.bigtai.core.ContractEventInfo info = new net.bigtai.core.ContractEventInfo()
						.parseChecked(tx.getData());
				if (NetworkParameters.BIGT_AI_TOKENID_STRING.equals(info.getOfferTokenid())
						&& info.getOfferValue() != null && info.getOfferValue().signum() > 0) {
					return info.getOfferValue();
				}
			} else if ("OrderOpen".equals(className)) {
				// A funded order escrows its offer for the matcher: the net burn
				// is escrow + fee, and only the fee is revenue. Replaying a
				// pre-activation block must keep its historical whole-burn fee,
				// so the escrow split only applies once hardening is active.
				if (!hardenedPredictionFeeRule(store)) {
					return java.math.BigInteger.ZERO;
				}
				net.bigtai.core.OrderOpenInfo info = new net.bigtai.core.OrderOpenInfo()
						.parseChecked(tx.getData());
				if (info.getVersion() == 1) {
					// 2026-12-22 item 9: v1 has no offer field; escrow is the
					// net burn minus the attached fee.
					return netBurn.subtract(java.math.BigInteger.valueOf(
							networkParameters.getDefaultFee())).max(java.math.BigInteger.ZERO);
				}
				if (NetworkParameters.BIGT_AI_TOKENID_STRING.equals(info.getOfferTokenid())
						&& info.getOfferValue() != null && info.getOfferValue().signum() > 0) {
					return info.getOfferValue();
				}
			}
		} catch (Exception ignore) {
			// Malformed actions are rejected by their handler; fee accounting
			// must not guess a collateral/escrow amount.
		}
		return java.math.BigInteger.ZERO;
	}

	/**
	 * Whether the hardened fee accounting applies at the next settlement
	 * height. The prediction executor splits an attached BIG fee from the
	 * declared collateral; the order escrow split activates at the same height.
	 * Mirrors the executor's beacon chainlength rule so fee accounting and
	 * settlement use the same split.
	 */
	private boolean hardenedPredictionFeeRule(BlockStoreInterface store) {
		try {
			long nextChainlength = 0;
			if (store != null) {
				net.bigtai.core.TXReward head = store.getMaxConfirmedReward();
				if (head != null) {
					nextChainlength = Math.max(0, head.getChainLength() + 1);
				}
			}
			return networkParameters.isHardeningActive(nextChainlength);
		} catch (Exception unavailable) {
			return networkParameters.isHardeningActive(0);
		}
	}

	public void broadcastBlock(Block block) {
		broadcastBytes(block.bitcoinSerialize(), true);
	}

	public void broadcastTransaction(Transaction tx) {
		try {
			broadcastBytes(tx.bitcoinSerialize(), false);
		} catch (Exception e) {
			logger.warn("broadcastTransaction error", e);
		}
	}

	private void broadcastBytes(byte[] data, boolean isBlock) {
		// P2P is the PRIMARY transport: announce first so an optional Kafka
		// broker can never delay block/tx relay.
		if (p2pRelayService != null) {
			try {
				if (isBlock) {
					p2pRelayService.announceBlock(
							networkParameters.getDefaultSerializer().makeBlock(data));
				} else {
					p2pRelayService.announceTransaction(
							networkParameters.getDefaultSerializer().makeTransaction(data));
				}
			} catch (Exception e) {
				logger.debug("p2p announce failed: {}", e.getMessage());
			}
		}

		// Optional second path; KafkaMessageProducer.send is asynchronous.
		if (isBlock) {
			Sha256Hash hash = Sha256Hash.of(data);
			if (kafkaMessageProducer != null)
				kafkaMessageProducer.sendBlock(hash.toString(), data);
		} else {
			try {
				Transaction tx = networkParameters.getDefaultSerializer().makeTransaction(data);
				if (kafkaMessageProducer != null)
					kafkaMessageProducer.sendTransaction(tx.getHash().toString(), data);
			} catch (Exception e) {
				logger.warn("broadcastTransaction serialization error", e);
			}
		}

		// HTTP gossip fallback: with Kafka consumers active the topic already
		// delivers the object. With Kafka off it runs alongside P2P — the P2P
		// relay is newer, and the gossip path is the tested safety net that
		// keeps the confirmed tip current between slots.
		if (serverConfiguration.getRunKafkaStream()) {
			return;
		}
		if (gossipProtocol != null) {
			if (isBlock) {
				try {
					Block block = networkParameters.getDefaultSerializer().makeBlock(data);
					gossipProtocol.broadcastBlock(block);
				} catch (Exception e) {
					logger.warn("gossip block error", e);
				}
			} else {
				try {
					Transaction tx = networkParameters.getDefaultSerializer().makeTransaction(data);
					gossipProtocol.broadcastTransaction(tx);
				} catch (Exception e) {
					logger.warn("gossip tx error", e);
				}
			}
		}
	}

	/** VAL-1: first-wins admission of a transaction into a merged batch block. */
	static boolean admitToMergedBatch(Transaction transaction, java.util.Set<Sha256Hash> mergedTx,
			java.util.Set<net.bigtai.core.TransactionOutPoint> mergedSpends) {
		if (mergedTx.contains(transaction.getHash())) {
			return false;
		}
		if (!transaction.isCoinBase()) {
			for (net.bigtai.core.TransactionInput input : transaction.getInputs()) {
				if (mergedSpends.contains(input.getOutpoint())) {
					return false;
				}
			}
			for (net.bigtai.core.TransactionInput input : transaction.getInputs()) {
				mergedSpends.add(input.getOutpoint());
			}
		}
		mergedTx.add(transaction.getHash());
		return true;
	}

	public void batchBlocks() throws BlockStoreException, Exception {
		BlockStoreInterface store = storeService.getStore();
		try {
			List<BatchBlock> batchBlocks = store.getBatchBlockList();
			if (batchBlocks.isEmpty()) {
				return;
			}
			Block block = cacheBlockPrototypeService.getBlockPrototype(store);
			// CROSSTANGLE (cross-chain message / anchor) transactions keep the
			// block type preserved AND are one message per block (C1/H2): a lock,
			// mint, burn, release or anchor must never be merged with another
			// transaction. Folding them into TRANSFER would silently drop the
			// type; merging two messages would collide lock identities and make
			// the block unprovable.
			List<Block> crosstangleBlocks = new ArrayList<>();
			List<PendingAction> actionBlocks = new ArrayList<>();
			// VAL-1 (review of d843bc856): merged blocks must not repeat a
			// transaction or spend one outpoint twice, or verifyTransactions now
			// rejects the merged block and every later run rebuilds it. Keep the
			// first occurrence; a conflicting later one stays in the mempool path.
			java.util.Set<Sha256Hash> mergedTx = new java.util.HashSet<>();
			java.util.Set<net.bigtai.core.TransactionOutPoint> mergedSpends = new java.util.HashSet<>();
			for (BatchBlock batchBlock : batchBlocks) {
				byte[] payloadBytes = batchBlock.getBlock();
				Block putBlock = this.networkParameters.getDefaultSerializer().makeBlock(payloadBytes);
				for (Transaction transaction : putBlock.getTransactions()) {
					if (!admitToMergedBatch(transaction, mergedTx, mergedSpends)) {
						logger.info("batchBlocks: skipping duplicate/conflicting transaction {}",
								transaction.getHashAsString());
						continue;
					}
					if (net.bigtai.core.BlockType.BLOCKTYPE_CROSSTANGLE == putBlock.getBlockType()
							|| "LayerAnchor".equals(transaction.getDataClassName())
							|| "BridgeBurnInfo".equals(transaction.getDataClassName())) {
						Block crosstangle = cacheBlockPrototypeService.getBlockPrototype(store);
						crosstangle.setBlockType(net.bigtai.core.BlockType.BLOCKTYPE_CROSSTANGLE);
						crosstangle.addTransaction(transaction);
						crosstangleBlocks.add(crosstangle);
					} else if (requiresPersistedSingleton(putBlock.getBlockType())) {
						// Persisted rows carry the original action type. Never fold
						// them into the TRANSFER prototype: the receive-side shape
						// checks then see the right type and each beneficiary keeps
						// its own funding/action.
						Block action = cacheBlockPrototypeService.getBlockPrototype(store);
						action.setBlockType(putBlock.getBlockType());
						action.addTransaction(transaction);
						actionBlocks.add(new PendingAction(action, batchBlock.getHash(),
								putBlock.getTransactions().size() == 1));
					} else {
						block.addTransaction(transaction);
					}
				}
			}
			for (Block crosstangle : crosstangleBlocks) {
				try {
					saveBatchBlock(crosstangle, store);
					markStatus(crosstangle, net.bigtai.server.data.TransactionStatus.IN_BLOCK, store);
				} catch (Exception e) {
					// R1: a CROSSTANGLE batch that fails consensus validation must
					// NOT poison every later batchBlocks() run. Its rows are still
					// deleted below (fail-closed drop of the invalid block), so the
					// scheduled consolidation can make progress.
					logger.warn("Dropping invalid CROSSTANGLE batch rows ({}): {}",
							crosstangle.getHashAsString(), e.getMessage());
				}
			}
			java.util.Set<Sha256Hash> retainSourceRows = new java.util.HashSet<>();
			for (PendingAction pending : actionBlocks) {
				Block action = pending.block();
				try {
					DurableAdmissionStore durableStore =
							store instanceof DurableAdmissionStore durable ? durable : null;
					if (durableStore != null && networkParameters.orderSettlementChain()) {
						if (alreadyPublished(action, durableStore)) {
							// A crash between publication and deletion left the
							// queue row behind for an action that is already on
							// the confirmed chain. Re-publishing it would be a
							// duplicate; retaining it would keep the row forever.
							logger.info("Dropping queue row for already-published action {}",
									action.getHashAsString());
							continue;
						}
						for (Transaction tx : action.getTransactions()) {
							String owner = durableStore.getActionAdmissionOwner(tx.getHash());
							if (owner == null) {
								// Upgrade path: pre-admission-table rows have no
								// claim. Adopt them as durable on first consumption.
								durableStore.claimActionAdmission(tx.getHash(), "DURABLE");
							} else if ("PUBLISHED".equals(owner) || "DROPPED".equals(owner)) {
								// Published by a block that never confirmed (the
								// process died, or a reorg dropped it). An
								// unconfirmation marks the claim DROPPED so an
								// inputless action is retryable immediately;
								// PUBLISHED needs recorded invalidation evidence.
								MempoolService.claimAction(durableStore, tx.getHash(), "DURABLE");
							}
						}
					}
					if (!publisherOwns(action, store, "DURABLE")) {
						logger.warn("Batch action {} lost publication ownership; retaining row", action.getHashAsString());
						retainSourceRows.add(pending.sourceRow());
						continue;
					}
					if (durableStore != null) {
						saveOwnedBatchBlock(action, durableStore, "DURABLE");
					} else {
						saveBatchBlock(action, store);
					}
					markStatus(action, net.bigtai.server.data.TransactionStatus.IN_BLOCK, store);
				} catch (Exception e) {
					logger.warn("Batch action save failed, retaining tx in batch queue ({}): {}",
							action.getHashAsString(), e.getMessage());
					if (pending.sourceSingleton()) {
						// Reconstruction can be byte-identical to the source row;
						// deleting it after the duplicate-tolerant insert would
						// lose the action. Retain the original row.
						retainSourceRows.add(pending.sourceRow());
					} else {
						// A multi-action legacy row is replaced by the outstanding
						// single-action block; its successful siblings are already
						// saved.
						store.insertBatchBlock(action);
					}
				}
			}
			if (block.getTransactions().isEmpty()) {
				for (BatchBlock batchBlock : batchBlocks) {
					if (!retainSourceRows.contains(batchBlock.getHash())) {
						store.deleteBatchBlock(batchBlock.getHash());
					}
				}
				return;
			}
			saveBlock(block, store);
			markStatus(block, net.bigtai.server.data.TransactionStatus.IN_BLOCK, store);
			for (BatchBlock batchBlock : batchBlocks) {
				if (!retainSourceRows.contains(batchBlock.getHash())) {
					store.deleteBatchBlock(batchBlock.getHash());
				}
			}
		} finally {
			store.close();
		}
	}

	public int batchBlocksFromMempool() throws Exception {
		// Drain in bounded windows: peak memory is one window of parsed txs
		// (~4 groups x 2000), not the whole backlog. A 50000-tx backlog drains
		// as ~7 windows instead of one multi-GB materialization.
		final int chunk = BATCH_TX_PER_BLOCK * 4;
		int totalBatched = 0;
		while (true) {
			Map<BlockType, List<Transaction>> txnsByType = mempoolService.drainAllByType(chunk);
			if (txnsByType.isEmpty()) {
				break;
			}
			int window = 0;
			for (Map.Entry<BlockType, List<Transaction>> typed : txnsByType.entrySet()) {
				List<Transaction> txns = typed.getValue();
				if (requiresSingletonBatch(typed.getKey())) {
					// These blocks carry one independent action/tx (their
					// handlers reject any other shape). Packing several into one
					// batch would reject the whole block; worse, a block-level
					// validator that reads tx zero while connect/fill touches
					// every tx would credit/spend the wrong party. Save each on
					// its own.
					for (Transaction tx : txns) {
						try {
							totalBatched += batchTransactionGroup(List.of(tx));
						} catch (Exception e) {
							logger.warn("Single-transaction batch save failed, requeueing tx {}",
									tx.getHash(), e);
							mempoolService.requeue(List.of(tx));
						}
					}
				} else if (typed.getKey() == BlockType.BLOCKTYPE_TRANSFER) {
					// Group transfers by their non-BIG token. A stablecoin
					// transfer vetoed at confirmation must not sink a block
					// full of unrelated payments.
					for (List<Transaction> group : groupTransfersByToken(txns)) {
						try {
							totalBatched += batchTransactionGroup(group);
						} catch (Exception e) {
							logger.warn("Transfer batch save failed, requeueing {} txs",
									group.size(), e);
							totalBatched += savedCount(e, group.size());
							requeueFailed(mempoolService, e, group);
						}
					}
				} else {
					try {
						totalBatched += batchTransactionGroup(txns);
					} catch (Exception e) {
						// REQUEUE on failed save: drained txs lost here would
						// silently vanish while their spend-pending claims kept
						// blocking resubmission (measured: whole windows of 8000
						// txs vaporised, wallet capacities halved per run).
						logger.warn("Batch window save failed, requeueing {} txs",
								txns.size(), e);
						totalBatched += savedCount(e, txns.size());
						requeueFailed(mempoolService, e, txns);
					}
				}
				window += txns.size();
			}
			if (feeService != null) {
				feeService.updateBaseFee(totalBatched);
			}
			if (window < chunk) {
				break;
			}
		}
		return totalBatched;
	}

	/**
	 * Ceiling for one batch block's serialized size. The consensus hard limit
	 * (MAX_DEFAULT_BLOCK_SIZE) is 20 MB, but a public validator network must
	 * also fit the weakest expected node. Default to 2 MiB (~1.3–1.8 MB of
	 * 250 PQ-signed txs) so a 2–4 GB validator never has to hold a 10–16 MB
	 * block; operators with larger hosts may raise it explicitly.
	 */
	static final int MAX_BATCH_BLOCK_BYTES = Integer.getInteger("batch.maxBlockBytes", 2 * 1024 * 1024);

	/**
	 * Split drained transactions into batch-block groups bounded BOTH by
	 * {@link #BATCH_TX_PER_BLOCK} (count) and {@link #MAX_BATCH_BLOCK_BYTES}
	 * (serialized size, using the cheap optimal-encoding estimate). A group
	 * over the byte cap is transportable only in part: peers reject oversized
	 * blocks with LargerThanMaxBlockSize, so those transactions would confirm
	 * on the creating node alone and the mesh forks permanently.
	 */
	static List<List<Transaction>> groupBySize(List<Transaction> txns) {
		List<List<Transaction>> groups = new ArrayList<>();
		List<Transaction> current = new ArrayList<>();
		long bytes = 0;
		for (Transaction tx : txns) {
			int sz = tx.getOptimalEncodingMessageSize();
			if (!current.isEmpty() && (current.size() >= BATCH_TX_PER_BLOCK || bytes + sz > MAX_BATCH_BLOCK_BYTES)) {
				groups.add(current);
				current = new ArrayList<>();
				bytes = 0;
			}
			// A single transaction over the cap still goes in its own group —
			// it cannot be split, and dropping it would strand its UTXO.
			current.add(tx);
			bytes += sz;
		}
		if (!current.isEmpty()) {
			groups.add(current);
		}
		return groups;
	}

	/**
	 * Partition transfer transactions by their non-BIG token id. BIG-only
	 * traffic stays together; each stablecoin token gets its own group so a
	 * confirmation-time policy veto cannot take unrelated transfers with it.
	 */
	static List<List<Transaction>> groupTransfersByToken(List<Transaction> txns) {
		Map<String, List<Transaction>> byToken = new LinkedHashMap<>();
		for (Transaction tx : txns) {
			String key = transferTokenKey(tx);
			byToken.computeIfAbsent(key, k -> new ArrayList<>()).add(tx);
		}
		return new ArrayList<>(byToken.values());
	}

	private static String transferTokenKey(Transaction tx) {
		if (tx.getOutputs() != null) {
			for (TransactionOutput out : tx.getOutputs()) {
				if (out.getValue() != null && !out.getValue().isBIG()) {
					return net.bigtai.core.Utils.HEX.encode(out.getValue().getTokenid());
				}
			}
		}
		return "";
	}

	/**
	 * L1: a multi-block group is saved as independent blocks. When one block
	 * fails, only ITS transactions may be re-queued — the siblings already
	 * persisted. Re-queueing the whole window used to put already-saved
	 * transactions back into the mempool, which the next window drained into
	 * twin blocks spending the same inputs.
	 */
	static final class PartialBatchException extends Exception {
		private final List<Transaction> failed;
		private final int saved;

		PartialBatchException(Throwable cause, List<Transaction> failed, int saved) {
			super(cause == null ? "partial batch save failed" : cause.getMessage(), cause);
			this.failed = List.copyOf(failed);
			this.saved = saved;
		}

		List<Transaction> failedTransactions() {
			return failed;
		}

		int saved() {
			return saved;
		}
	}

	/** Re-queue only the transactions whose block was not saved. */
	static void requeueFailed(MempoolService mempool, Exception failure, List<Transaction> attempted) {
		if (mempool == null) {
			return;
		}
		if (failure instanceof PartialBatchException partial) {
			// Transactions in a saved sibling must NOT re-enter the mempool.
			mempool.requeue(partial.failedTransactions());
		} else {
			mempool.requeue(attempted);
		}
	}

	/** Count of transactions that actually made it into a saved block. */
	static int savedCount(Exception failure, int attempted) {
		if (failure instanceof PartialBatchException partial) {
			return partial.saved();
		}
		return 0;
	}

	protected int batchTransactionGroup(List<Transaction> txns) throws Exception {
		// BYTE-SAFE grouping: a batch block of batch.txPerBlock PQ-signed
		// transactions is 20-48 MB — over MAX_DEFAULT_BLOCK_SIZE (20 MB), so
		// peers reject it with LargerThanMaxBlockSize and it NEVER syncs: its
		// transactions confirm only on the creating node and the mesh forks
		// permanently. Cap every group by serialized size (with margin for the
		// block header + kafka envelope) so every published block is
		// transportable.
		List<List<Transaction>> groups = groupBySize(txns);
		if (groups.size() == 1) {
			BlockStoreInterface store = storeService.getStore();
			try {
				Block block = cacheBlockPrototypeService.getBlockPrototype(store);
				for (Transaction tx : txns) {
					block.addTransaction(tx);
				}
				setBlockTypeFromTransactions(block);
				if (requiresSingletonBatch(block.getBlockType())
						&& networkParameters.orderSettlementChain()
						&& store instanceof DurableAdmissionStore durableStore) {
					if (!publisherOwns(block, durableStore, "MICRO")) {
						return 0;
					}
					saveOwnedBatchBlock(block, durableStore, "MICRO");
				} else {
					saveBatchBlock(block, store);
				}
			} finally {
				store.close();
			}
			return txns.size();
		}
		BlockStoreInterface store = storeService.getStore();
		try {
			Block proto = cacheBlockPrototypeService.getBlockPrototype(store);
			// Pre-fetch predecessor blocks once — avoids N redundant DB reads
			Block predBlock = store.get(proto.getPrevBlockHash());
			Block predBranchBlock = store.get(proto.getPrevBranchBlockHash());
			@SuppressWarnings("unchecked")
			CompletableFuture<Void>[] futures = new CompletableFuture[groups.size()];
			// L1: record each group's failure instead of failing the whole
			// barrier, so the caller can re-queue exactly the unsaved groups.
			final Throwable[] groupFailures = new Throwable[groups.size()];
			// Pre-open one DB connection per worker thread and share them
			// across groups, avoiding open/close churn on every block.
			BlockStoreInterface[] stores = new BlockStoreInterface[groups.size()];
			try {
				for (int g = 0; g < groups.size(); g++) {
					stores[g] = storeService.getStore();
				}
				for (int g = 0; g < groups.size(); g++) {
					final int groupIndex = g;
					final List<Transaction> group = groups.get(g);
					final BlockStoreInterface s = stores[g];
					futures[g] = CompletableFuture.runAsync(() -> {
						try {
							Block b = Block.createBlock(networkParameters,
									predBlock, predBranchBlock);
							for (Transaction tx : group) {
								b.addTransaction(tx);
							}
							setBlockTypeFromTransactions(b);
							if (requiresSingletonBatch(b.getBlockType())
									&& networkParameters.orderSettlementChain()
									&& s instanceof DurableAdmissionStore durableStore) {
								if (!publisherOwns(b, durableStore, "MICRO")) {
									// Not ours to publish; the owning path will
									// batch it, so this is not a failure.
									return;
								}
								saveOwnedBatchBlock(b, durableStore, "MICRO");
							} else {
								saveBatchBlock(b, s);
							}
						} catch (Exception e) {
							groupFailures[groupIndex] = e;
						}
					}, parallelBatchPool);
				}
				CompletableFuture.allOf(futures).get();
			} finally {
				for (BlockStoreInterface s : stores) {
					if (s != null) s.close();
				}
			}
			List<Transaction> failed = new ArrayList<>();
			Throwable firstFailure = null;
			for (int g = 0; g < groups.size(); g++) {
				if (groupFailures[g] != null) {
					failed.addAll(groups.get(g));
					if (firstFailure == null) {
						firstFailure = groupFailures[g];
					}
				}
			}
			if (!failed.isEmpty()) {
				throw new PartialBatchException(firstFailure, failed, txns.size() - failed.size());
			}
		} finally {
			store.close();
		}
		return txns.size();
	}

	public static void setBlockTypeFromTransactions(Block block) {
		if (block.getTransactions() == null || block.getTransactions().isEmpty()) {
			return;
		}
		String dataClassName = block.getTransactions().get(0).getDataClassName();
		if (dataClassName == null) {
			return;
		}
		switch (dataClassName) {
		case "OrderOpen":
			block.setBlockType(BlockType.BLOCKTYPE_ORDER_OPEN);
			break;
		case "OrderCancelInfo":
			block.setBlockType(BlockType.BLOCKTYPE_ORDER_CANCEL);
			break;
		case "ContractEventInfo":
			block.setBlockType(BlockType.BLOCKTYPE_CONTRACT_EVENT);
			break;
		case "ContractEventCancelInfo":
			block.setBlockType(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL);
			break;
		case "EVMTransactionInfo":
			try {
				net.bigtai.core.EVMTransactionInfo evmInfo = new net.bigtai.core.EVMTransactionInfo()
						.parseChecked(block.getTransactions().get(0).getData());
				block.setBlockType(
						evmInfo.isDeploy() ? BlockType.BLOCKTYPE_EVM_DEPLOY : BlockType.BLOCKTYPE_EVM_CALL);
			} catch (RuntimeException e) {
				block.setBlockType(BlockType.BLOCKTYPE_EVM_CALL);
			}
			break;
		case "UserSettingDataInfo":
			block.setBlockType(BlockType.BLOCKTYPE_USERDATA);
			break;
		case "StablecoinPolicy":
			block.setBlockType(BlockType.BLOCKTYPE_STABLECOIN_POLICY);
			break;
		case "SecurityActionInfo":
			block.setBlockType(BlockType.BLOCKTYPE_SECURITY_ACTION);
			break;
		case "SecurityClaimInfo":
			block.setBlockType(BlockType.BLOCKTYPE_SECURITY_CLAIM);
			break;
		case "LayerAnchor":
		case "BridgeBurnInfo":
			// Cross-chain anchors/burns must keep their CROSSTANGLE type, otherwise
			// the block is batched as TRANSFER, notifyCrosstangle never fires
			// and the message is never processed.
			block.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
			break;
		default:
			break;
		}
	}
}
