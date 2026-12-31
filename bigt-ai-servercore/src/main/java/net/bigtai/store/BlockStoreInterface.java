/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/

package net.bigtai.store;

import java.math.BigInteger;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeSet;

import jakarta.annotation.Nullable;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.BlockEvaluationDisplay;
import net.bigtai.core.Coin;
import net.bigtai.core.MultiSign;
import net.bigtai.core.MultiSignAddress;
import net.bigtai.core.OrderCancel;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.OutputsMulti;
import net.bigtai.core.PayMultiSign;
import net.bigtai.core.PayMultiSignAddress;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SpentBlockData;
import net.bigtai.core.AttestationData;
import net.bigtai.core.StakeBond;
import net.bigtai.core.StakeRecord;

import net.bigtai.core.TXReward;
import net.bigtai.core.Token;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.UTXO;
import net.bigtai.core.UserData;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.UTXOProviderException;
import net.bigtai.ordermatch.AVGMatchResult;
import net.bigtai.ordermatch.MatchLastdayResult;
import net.bigtai.ordermatch.MatchResult;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.data.VaultRecord;
import net.bigtai.server.data.BatchBlock;
import net.bigtai.server.data.ChainBlockQueue;
import net.bigtai.server.data.LockObject;

/**
 * <p>
 * An implementor of FullBlockStore saves Block and persistence objects to some
 * storage mechanism.
 * </p>
 *
 * An implementor of BlockStore saves StoredBlock objects to database. Different
 * implementations store them in different ways.
 * <p>
 * </p>
 */
public interface BlockStoreInterface {

	/**
	 * Saves the given block header+extra data. The key isn't specified explicitly
	 * as it can be calculated from the StoredBlock directly. Can throw if there is
	 * a problem with the underlying storage layer such as running out of disk
	 * space.
	 */
	void put(Block block) throws BlockStoreException;

	/**
	 * Returns the Block given a hash. The returned values block.getHash() method
	 * will be equal to the parameter. If no such block is found, returns null.
	 */
	Block get(Sha256Hash hash) throws BlockStoreException;

	byte[] getByte(Sha256Hash hash) throws BlockStoreException;

	/** Closes the store. */
	void close() throws BlockStoreException;

	/** Sets batch-path durability. No-op for stores that don't support it. */
	default void setBatchDurability(boolean asyncCommit) throws BlockStoreException {
	}

	/**
	 * Get the {@link net.bigtai.params.NetworkParameters} of this store.
	 * 
	 * @return The network params.
	 */
	NetworkParameters getParams();

	/**
	 * Locally configured snapshot era for this store connection, or {@code null}
	 * when no era has been established (for example a bare test fixture store).
	 * This is node-local configuration, never consensus state: snapshot floor
	 * readers use it only when the caller did not pass an explicit era, and an
	 * explicit era always takes precedence so a mismatch fails closed. Stores
	 * wired through the snapshot runtime carry {@code snapshot.eraId}.
	 */
	default Long snapshotExpectedEraId() {
		return null;
	}

	boolean existBlock(Sha256Hash hash) throws BlockStoreException;

	List<UTXO> getOpenTransactionOutputs(String address) throws UTXOProviderException;

	List<UTXO> getOpenTransactionOutputs(List<Address> addresses) throws UTXOProviderException;

	/**
	 * Stable-cursor page of open transaction outputs for the given addresses,
	 * ordered by {@code (transactionHash, outputIndex)}. {@code afterTxHash} /
	 * {@code afterIndex} are exclusive; a null cursor starts at the beginning.
	 * Used by balance endpoints that must not load an unbounded output set.
	 */
	default List<UTXO> getOpenTransactionOutputs(List<Address> addresses,
			Sha256Hash afterTxHash, long afterIndex, int limit) throws UTXOProviderException {
		List<UTXO> all = getOpenTransactionOutputs(addresses);
		List<UTXO> sorted = new java.util.ArrayList<>();
		if (all != null) {
			for (UTXO utxo : all) {
				if (utxo != null && utxo.getTxHash() != null) {
					sorted.add(utxo);
				}
			}
		}
		sorted.sort(java.util.Comparator
				.comparing((UTXO u) -> u.getTxHash().toString())
				.thenComparingLong(UTXO::getIndex));
		List<UTXO> out = new java.util.ArrayList<>();
		if (limit <= 0) {
			return out;
		}
		for (UTXO utxo : sorted) {
			if (afterTxHash != null) {
				int cmp = utxo.getTxHash().toString().compareTo(afterTxHash.toString());
				if (cmp < 0 || (cmp == 0 && utxo.getIndex() <= afterIndex)) {
					continue;
				}
			}
			out.add(utxo);
			if (out.size() >= limit) {
				break;
			}
		}
		return out;
	}

	/**
	 * Same as {@link #getOpenTransactionOutputs(String)} but additionally resolves
	 * the multisig display address via a join with {@code outputsmulti}. Only
	 * needed for user-facing output display — the balance/spend paths match on
	 * {@code outputs.toaddress} alone and should use the plain variant.
	 */
	default List<UTXO> getOpenTransactionOutputsWithMultiSig(String address) throws UTXOProviderException {
		return getOpenTransactionOutputs(address);
	}

	/** Batched-address variant of {@link #getOpenTransactionOutputsWithMultiSig(String)}. */
	default List<UTXO> getOpenTransactionOutputsWithMultiSig(List<Address> addresses) throws UTXOProviderException {
		return getOpenTransactionOutputs(addresses);
	}

	List<UTXO> getOpenAllOutputs(String tokenid) throws UTXOProviderException;

	/**
	 * One bounded page of open outputs for a token. Stores should override this
	 * with a SQL LIMIT/OFFSET query; the default slices the full list for
	 * in-memory/test stores.
	 */
	default List<UTXO> getOpenAllOutputs(String tokenid, int offset, int limit) throws UTXOProviderException {
		List<UTXO> all = getOpenAllOutputs(tokenid);
		if (offset < 0 || offset >= all.size() || limit <= 0) {
			return new ArrayList<>();
		}
		return new ArrayList<>(all.subList(offset, Math.min(all.size(), offset + limit)));
	}

	/** Confirmed outputs of a token that were unspent as of a reward chainlength. */
	List<UTXO> getOutputsAsOf(String tokenid, long chainlength) throws UTXOProviderException;

	boolean getOutputConfirmation(Sha256Hash blockHash, Sha256Hash hash, long index) throws BlockStoreException;

	/** True when the given block is marked confirmed (blocks.confirmed). */
	boolean isBlockConfirmed(Sha256Hash blockHash) throws BlockStoreException;

	long countSpentOutputs(Sha256Hash txHash) throws BlockStoreException;

	/**
	 * Gets a {@link net.bigtai.core.UTXO} with the given hash and index, or null
	 * if none is found
	 */
	UTXO getTransactionOutput(Sha256Hash blockHash, Sha256Hash txHash, long index) throws BlockStoreException;

	Map<Long, UTXO> getTransactionOutputs(Sha256Hash blockHash, Sha256Hash hash, Collection<Long> indices) throws BlockStoreException;

	/**
	 * Fetches the {@link net.bigtai.core.UTXO} rows for many outpoints in a
	 * single batched query. Outpoints with no row (output never created, or
	 * created by a block not yet saved) are absent from the returned map.
	 */
	Map<TransactionOutPoint, UTXO> getTransactionOutputs(Collection<TransactionOutPoint> outpoints) throws BlockStoreException;

	/**
	 * Adds a {@link net.bigtai.core.UTXO} to the list of unspent
	 * TransactionOutputs
	 */

	void addUnspentTransactionOutput(List<UTXO> utxos) throws BlockStoreException;

	/**
	 * 2026-12-23 review item 6: re-apply of a slashing block after a reorg must
	 * refresh the minted refund/reporter value. {@code addUnspentTransactionOutput}
	 * is idempotent and skips an existing row, so the consensus-visible coin
	 * value would otherwise keep the first branch's penalty.
	 */
	default void updateTransactionOutputValue(Sha256Hash blockHash, Sha256Hash txHash, long index,
			java.math.BigInteger value) throws BlockStoreException {
		// Non-DB stores (tests, relays) have no persistent row to refresh.
	}

	/**
	 * Removes a synthetic output row that a replayed branch no longer mints
	 * (for example a slashing refund that became zero under the winning
	 * branch's recomputed penalty). Non-DB fixtures keep the default no-op.
	 */
	default void deleteTransactionOutput(Sha256Hash blockHash, Sha256Hash txHash, long index)
			throws BlockStoreException {
	}

	/**
	 * <p>
	 * Begins/Commits/Aborts a database transaction.
	 * </p>
	 * <p>
	 * If abortDatabaseBatchWrite() is called by the same thread that called
	 * beginDatabaseBatchWrite(), any data writes between this call and
	 * abortDatabaseBatchWrite() made by the same thread should be discarded.
	 * </p>
	 *
	 * <p>
	 * Furthermore, any data written after a call to beginDatabaseBatchWrite()
	 * should not be readable by any other threads until commitDatabaseBatchWrite()
	 * has been called by this thread. Multiple calls to beginDatabaseBatchWrite()
	 * in any given thread should be ignored and treated as one call.
	 * </p>
	 */
	void beginDatabaseBatchWrite() throws BlockStoreException;

	/**
	 * R4 (review 2026-12-05): bound row-lock waits for the CURRENT batch only.
	 * Called by the chain-connect and reorg batches, which hold the chain-state
	 * monitor and must not wait forever. Other writers (mempool, API, sync)
	 * keep the default unbounded wait. No-op for stores without row locks.
	 */
	default void boundChainWriteLockWait() throws BlockStoreException {
	}

	/** True when the connection is already inside an enclosing batch/transaction. */
	boolean isDatabaseBatchWrite() throws BlockStoreException;

	void commitDatabaseBatchWrite() throws BlockStoreException;

	void abortDatabaseBatchWrite() throws BlockStoreException;

	void defaultDatabaseBatchWrite() throws BlockStoreException;

	void resetStore() throws BlockStoreException;

	void deleteStore() throws BlockStoreException;

	void create() throws BlockStoreException;

	/* Blocks */
	List<BlockWrap> getNotInvalidApproverBlocks(Sha256Hash hash) throws BlockStoreException;

	List<Sha256Hash> getApproverBlockHashes(Sha256Hash hash) throws BlockStoreException;

	BlockWrap getBlockWrap(Sha256Hash hash) throws BlockStoreException;

	/**
	 * The block's type without parsing its body. Used by deterministic
	 * settlement selection to find order-open blocks cheaply; a missing row
	 * returns {@code null} (callers treat that as a dependency to retry).
	 */
	BlockType getBlockType(Sha256Hash hash) throws BlockStoreException;

	List<BlockWrap> getBlockWraps(java.util.Collection<Sha256Hash> hashes) throws BlockStoreException;

	BlockEvaluation getTransactionOutputSpender(Sha256Hash blockHash, Sha256Hash txHash, long index)
			throws BlockStoreException;

	PriorityQueue<BlockWrap> getSolidBlocksInIntervalDescending(long cutoffHeight, long maxHeight)
			throws BlockStoreException;

	/** Lightweight topology query — returns only hash+prev hashes+height, no block bytes. */
	PriorityQueue<BlockWrap> getSolidBlockTopologyInInterval(long cutoffHeight, long maxHeight)
			throws BlockStoreException;

	HashSet<BlockEvaluation> getBlocksToUnconfirm() throws BlockStoreException;

	TreeSet<BlockWrap> getBlocksToConfirm(long cutoffHeight, long maxHeight) throws BlockStoreException;

	void updateBlockEvaluationConfirmed(Sha256Hash blockhash, boolean confirmed) throws BlockStoreException;
	void updateBlockEvaluationConfirmedBatch(List<Sha256Hash> blockHashes, List<Long> chainlengths)
			throws BlockStoreException;

	/**
	 * N9 (2026-12-14 review): confirmation with the confirming beacon, so a
	 * reorg re-confirmation on the winning branch takes the new position while a
	 * same-branch idempotent re-reference keeps the earliest (VAL-N13). A null
	 * beacon entry keeps the legacy earliest-wins behaviour.
	 */
	default void updateBlockEvaluationConfirmedBatch(List<Sha256Hash> blockHashes, List<Long> chainlengths,
			List<Sha256Hash> confirmingBeacons) throws BlockStoreException {
		updateBlockEvaluationConfirmedBatch(blockHashes, chainlengths);
	}

	/**
	 * H-1/H-2 (2026-12-17 review): the beacon that confirmed {@code blockHash},
	 * or {@code null} when this store has no durable confirmation row. This is
	 * the branch-scoped confirmation index used by the funding closure instead
	 * of the node-local {@code outputs.confirmed} flag. It survives block
	 * pruning, so a pruned source still gets a deterministic verdict.
	 */
	default Sha256Hash getConfirmingBeacon(Sha256Hash blockHash) throws BlockStoreException {
		return null;
	}

	void updateBlockEvaluationChainlength(Sha256Hash blockhash, long chainlength) throws BlockStoreException;

	void updateBlockEvaluationSolid(Sha256Hash blockhash, long solid) throws BlockStoreException;

	/**
	 * CX-2 (2026-12-17 review): the proposal thread marks conflicts with a
	 * negative chainlength and a negative solid. A concurrent reorg can confirm
	 * the same row between the read and the write, and an unconditional UPDATE
	 * then corrupts a confirmed block. These variants touch only UNCONFIRMED
	 * rows, so a lost race is a no-op instead of a corrupted confirmed row.
	 */
	default void updateBlockEvaluationChainlengthIfUnconfirmed(Sha256Hash blockhash, long chainlength)
			throws BlockStoreException {
		updateBlockEvaluationChainlength(blockhash, chainlength);
	}

	default void updateBlockEvaluationSolidIfUnconfirmed(Sha256Hash blockhash, long solid)
			throws BlockStoreException {
		updateBlockEvaluationSolid(blockhash, solid);
	}

	void resetChainlengthSolid(long chainlength) throws BlockStoreException;

	/* TXOs */
	void updateTransactionOutputSpent(Sha256Hash prevBlockHash, Sha256Hash prevTxHash, long index, boolean b,
			@Nullable Sha256Hash spenderBlockHash) throws BlockStoreException;
	void updateTransactionOutputSpentBatch(List<Sha256Hash> prevBlockHashes, List<Sha256Hash> prevTxHashes,
			List<Long> indexes, Sha256Hash spenderBlockHash) throws BlockStoreException;
	void updateTransactionOutputSpentBatch(List<Sha256Hash> prevBlockHashes, List<Sha256Hash> prevTxHashes,
			List<Long> indexes, List<Sha256Hash> spenderBlockHashes) throws BlockStoreException;

	/**
	 * VAL-N12 (2026-12-13 review): durable, branch-scoped record of a confirmed
	 * spend. {@code outputs.spenderblockhash} is the primary record, but a
	 * {@code fullpruned} store blanks the spender's bytes and
	 * {@code prunedHistoryUTXO} can remove the spent output row, so the conflict
	 * check could no longer see a spend older than the 40-beacon reward window
	 * and accept a double spend. This index keeps the outpoint-to-spender fact
	 * (and the position it confirmed at) until the output itself is pruned below
	 * finality. It is written only from the CONFIRMATION path and removed by the
	 * matching unconfirm, so it follows the node's confirmed branch exactly.
	 */
	record SpendIndexRow(Sha256Hash sourceBlockHash, Sha256Hash sourceTxHash, long index,
			Sha256Hash spenderBlockHash, long confirmedChainlength, Sha256Hash confirmingBeaconHash) {
	}

	record SpendIndexEntry(Sha256Hash spenderBlockHash, long confirmedChainlength,
			Sha256Hash confirmingBeaconHash) {
	}

	/**
	 * Records confirmed spends. Implementations that do not keep the index may
	 * leave the default (no-op) so legacy stores keep their current behaviour;
	 * the PostgreSQL store persists it.
	 */
	default void saveSpendIndexBatch(List<SpendIndexRow> rows) throws BlockStoreException {
	}

	/**
	 * N7 (2026-12-14 review): every confirmed spend of the outpoint, one row per
	 * confirming beacon (a branch identity). A branch-blind single-row index
	 * could not represent spends on two branches.
	 */
	default List<SpendIndexEntry> getSpendIndexes(Sha256Hash sourceBlockHash, Sha256Hash sourceTxHash, long index)
			throws BlockStoreException {
		return java.util.Collections.emptyList();
	}

	/** The first durable spend record for an outpoint, or {@code null}. */
	default SpendIndexEntry getSpendIndex(Sha256Hash sourceBlockHash, Sha256Hash sourceTxHash, long index)
			throws BlockStoreException {
		List<SpendIndexEntry> all = getSpendIndexes(sourceBlockHash, sourceTxHash, index);
		return all == null || all.isEmpty() ? null : all.get(0);
	}

	/** Removes the spend record when the matching spender is unconfirmed. */
	default void deleteSpendIndexBatch(List<SpendIndexRow> rows) throws BlockStoreException {
	}

	/**
	 * N21 (2026-12-14 review): a pruned spender block has no body, so the normal
	 * transaction-driven unconfirm cannot run. Release every output it spent and
	 * its index rows by hash.
	 */
	default void releaseSpendsByBlock(Sha256Hash spenderBlockHash) throws BlockStoreException {
	}

	Map<TransactionOutPoint, OutputSpentStatus> getOutputSpentStatus(Collection<TransactionOutPoint> outpoints)
			throws BlockStoreException;
	void updateTransactionOutputConfirmed(Sha256Hash blockHash, Sha256Hash txHash, long index, boolean b)
			throws BlockStoreException;

	void updateAllTransactionOutputsConfirmed(Sha256Hash blockHash, boolean b) throws BlockStoreException;
	void updateAllTransactionOutputsConfirmedBatch(List<Sha256Hash> blockHashes, boolean b) throws BlockStoreException;

	void updateTransactionOutputSpendPending(List<UTXO> utxos) throws BlockStoreException;

	OrderRecord getOrder(Sha256Hash blockHash, Sha256Hash issuingMatcherBlockHash) throws BlockStoreException;

	void insertOrder(Collection<OrderRecord> records) throws BlockStoreException;

	void insertCancelOrder(OrderCancel orderCancel) throws BlockStoreException;

	void updateOrderCancelSpent(Set<Sha256Hash> cancels, Sha256Hash blockhash, Boolean spent)
			throws BlockStoreException;

	void updateOrderConfirmed(Collection<OrderRecord> orderRecords, boolean confirm) throws BlockStoreException;

	/**
	 * Confirm (or unconfirm) an order row WITHOUT touching the spent /
	 * spenderblockhash fields. Order matching owns the spent state: the matcher
	 * supersedes a row by marking it spent when the next beacon interval
	 * collects it, and the ORDER_OPEN confirmation must never clobber that
	 * (otherwise a fully-matched order reappears as open in the order book).
	 */

	void updateOrderSpent(Collection<OrderRecord> orderRecords) throws BlockStoreException;

	HashMap<Sha256Hash, OrderRecord> getOrderMatchingIssuedOrders(Sha256Hash issuingMatcherBlockHash)
			throws BlockStoreException;

	void updateOrderBlockhash(Sha256Hash orderhansh, Sha256Hash collectinghash, boolean confirm, boolean spent,
			Sha256Hash spentBlock) throws BlockStoreException;
	void updateOrderPrevhash( Sha256Hash collectinghash, boolean confirm, boolean spent,
			Sha256Hash spentBlock) throws BlockStoreException;
	
	void prunedHistoryUTXO(Long maxRewardblock) throws BlockStoreException;

	/**
	 * Retained header slot for a block row (R4/R27): the signed {@code SlotData}
	 * slot for a BEACON, or {@code -1} when the row is absent, non-BEACON or its
	 * slot is missing/unreadable. Implementations backed by the additive
	 * {@code blocks.slot} column should override this so a pruned body still
	 * yields the retained header value; the default derives it from the body.
	 */
	default long getBlockSlot(Sha256Hash hash) throws BlockStoreException {
		if (hash == null) {
			return -1L;
		}
		Block block = get(hash);
		if (block == null) {
			return -1L;
		}
		try {
			long slot = net.bigtai.core.SlotDataCodec.slotOf(block);
			return slot >= 0 ? slot : -1L;
		} catch (Exception unparseableOrMissing) {
			return -1L;
		}
	}

	void prunedPriceTicker(Long timeInSeconds) throws BlockStoreException;

	void prunedClosedOrders(Long timeInSeconds) throws BlockStoreException;

	/**
	 * R7/R15: prune spent orders whose spender block is below
	 * {@code maxSpenderChainLength} and whose validity time is before
	 * {@code beforetime - 100 * ORDER_TIMEOUT_MAX}. The default preserves the
	 * legacy time-only bound for stores that have not implemented the chain
	 * position predicate.
	 */
	default void prunedClosedOrders(Long beforetime, long maxSpenderChainLength)
			throws BlockStoreException {
		prunedClosedOrders(beforetime);
	}

	/**
	 * Blanks the block bytes (row and metadata stay) of confirmed TRANSFER and
	 * BEACON blocks with {@code fromChainLength <= chainlength < belowChainLength}.
	 * Returns the number of rows pruned.
	 */
	int pruneBlockBytes(long fromChainLength, long belowChainLength) throws BlockStoreException;

	/**
	 * R20/B23: deletes at most {@code maxRows} pre-window header rows from
	 * {@code blocks} with {@code 0 <= chainlength < belowChainLength}, oldest
	 * chainlength first. The caller MUST have verified the durable
	 * {@code snapfloor/hdranchain_<anchorChainlength>} record for the finalized
	 * checkpoint before calling; this primitive performs no anchor check.
	 * Missing/unreadable rows are left untouched, the delete is idempotent and
	 * resumable across passes. Returns the number of header rows deleted.
	 */
	default int pruneHeaderRowsBelow(long belowChainLength, int maxRows) throws BlockStoreException {
		return 0;
	}

	/**
	 * R20/B23: deletes at most {@code maxRows} pre-window reward-ledger rows from
	 * {@code txreward} with {@code 0 <= chainlength < belowChainLength}, oldest
	 * chainlength first. Same durable-anchor caller contract as
	 * {@link #pruneHeaderRowsBelow(long, int)}. Returns the number of rows deleted.
	 */
	default int pruneRewardRowsBelow(long belowChainLength, int maxRows) throws BlockStoreException {
		return 0;
	}

	/** True when the block row exists but its bytes were pruned. */
	boolean isBlockPruned(Sha256Hash hash) throws BlockStoreException;

	TXReward getMaxConfirmedReward() throws BlockStoreException;

	List<TXReward> getAllConfirmedReward() throws BlockStoreException;

	/**
	 * One bounded page of confirmed rewards in (chainlength, blockhash) order.
	 * Stores should override this with a SQL LIMIT/OFFSET query.
	 */
	default List<TXReward> getAllConfirmedReward(int offset, int limit) throws BlockStoreException {
		List<TXReward> all = getAllConfirmedReward();
		if (offset < 0 || offset >= all.size() || limit <= 0) {
			return new ArrayList<>();
		}
		return new ArrayList<>(all.subList(offset, Math.min(all.size(), offset + limit)));
	}

	boolean getRewardConfirmed(Sha256Hash hash) throws BlockStoreException;

	/**
	 * Whether a PENDING child of {@code prevBlockHash} exists — a beacon
	 * proposal at {@code nextChainlength} not yet confirmed, either already
	 * connected as an unconfirmed reward row or still waiting in the connect
	 * queue (no txreward row yet). Used by the proposer to serialize proposals:
	 * another beacon on the same parent only manufactures a same-chainlength
	 * sibling while the pending child is waiting to confirm.
	 */
	boolean hasUnconfirmedRewardChild(Sha256Hash prevBlockHash, long nextChainlength) throws BlockStoreException;

	boolean getRewardSpent(Sha256Hash hash) throws BlockStoreException;

	long getRewardChainLength(Sha256Hash hash) throws BlockStoreException;

	void insertReward(Sha256Hash hash, Sha256Hash prevBlockHash, long chainLength)
			throws BlockStoreException;

	void updateRewardConfirmed(Sha256Hash hash, boolean b) throws BlockStoreException;

	void updateRewardSpent(Sha256Hash hash, boolean b, Sha256Hash spenderHash) throws BlockStoreException;

	/**
	 * Raise the stored reward-chainlength for {@code hash} to at least
	 * {@code minChainlength}, when the current stored value is lower. Used to
	 * repair a collapsed txreward row during a winning-chain reconnect: a
	 * corrupt low chainlength (written when a beacon was solidified out of
	 * order under load, and never overwritten because txreward inserts are
	 * {@code ON CONFLICT DO NOTHING}) otherwise wedges the node — reconnect
	 * reads the low row back and can never exceed the frozen head. A
	 * raise-only update is safe: it only ever moves a row toward the value the
	 * block itself authoritatively claims, never backwards.
	 */
	void updateRewardChainlength(Sha256Hash hash, long minChainlength) throws BlockStoreException;

	Sha256Hash getRewardSpender(Sha256Hash hash) throws BlockStoreException;

	/* Transaction status tracking */
	void upsertTransactionStatus(net.bigtai.server.data.TransactionStatusRecord record) throws BlockStoreException;

	void upsertTransactionStatuses(List<net.bigtai.server.data.TransactionStatusRecord> records)
			throws BlockStoreException;

	net.bigtai.server.data.TransactionStatusRecord getTransactionStatus(Sha256Hash txhash)
			throws BlockStoreException;

	/**
	 * Returns the hash of a CONFIRMED block that contains the given
	 * transaction, or {@code null} when the transaction is not present in any
	 * confirmed block. Used to reconcile transaction status when a
	 * double-batched block is invalidated by conflict detection: the same
	 * transaction can appear in a confirmed block AND in an orphaned block,
	 * and the status record must point at the confirmed one.
	 */
	Sha256Hash getConfirmedBlockForTransaction(Sha256Hash txHash) throws BlockStoreException;

	List<net.bigtai.server.data.TransactionStatusRecord> getTransactionStatusesByStatus(
			net.bigtai.server.data.TransactionStatus status) throws BlockStoreException;

	List<net.bigtai.server.data.TransactionStatusRecord> getTransactionStatusesByAddress(String address)
			throws BlockStoreException;

	Sha256Hash getRewardPrevBlockHash(Sha256Hash hash) throws BlockStoreException;

	/**
	 * Reward-chain children of a beacon: every confirmed/unconfirmed beacon whose
	 * reward parent ({@code txreward.prevblockhash}) equals {@code hash}. The
	 * LMD-GHOST fork choice for the REWARD CHAIN must walk these links — the DAG
	 * {@code prevblockhash} of a beacon points at its trunk/branch DAG tips, not
	 * its reward ancestor.
	 */
	List<Sha256Hash> getRewardChainChildren(Sha256Hash hash) throws BlockStoreException;

	/* Token TXOs */
	void insertToken(Sha256Hash blockhash, Token tokens) throws BlockStoreException;

	Token getTokenByBlockHash(Sha256Hash blockhash) throws BlockStoreException;

	List<Token> getTokenID(String tokenid) throws BlockStoreException;

	Sha256Hash getTokenPrevblockhash(Sha256Hash blockhash) throws BlockStoreException;

	SpentBlockData getTokenSpent(Sha256Hash blockhash) throws BlockStoreException;

	boolean getTokenAnyConfirmed(String tokenid, long tokenindex) throws BlockStoreException;

	BlockWrap getTokenIssuingConfirmedBlock(String tokenid, long tokenindex) throws BlockStoreException;

	BlockWrap getDomainIssuingConfirmedBlock(String domainName, String domainPred, long index)
			throws BlockStoreException;

	void updateTokenSpent(Sha256Hash blockhash, boolean b, Sha256Hash spenderBlockHash) throws BlockStoreException;

	void updateTokenConfirmed(Sha256Hash blockhash, boolean confirmed) throws BlockStoreException;

	List<OrderRecord> getAllOpenOrdersSorted(List<String> addresses, String tokenid) throws BlockStoreException;

	List<UTXO> getAllAvailableUTXOsSorted() throws BlockStoreException;

	List<Token> getTokensList(Set<String> tokenids) throws BlockStoreException;

	List<Token> getTokenTypeList(int type) throws BlockStoreException;

	List<Token> getTokensList(String name) throws BlockStoreException;

	/**
	 * Search confirmed tokens by token name OR token id (case-insensitive
	 * substring), capped at 500 results.
	 */
	List<Token> getTokensByNameOrId(String keyword) throws BlockStoreException;

	Map<String, BigInteger> getTokenAmountMap() throws BlockStoreException;

	List<BlockEvaluationDisplay> getSearchBlockEvaluations(List<String> address, String lastestAmount, long height,
			long maxblocks) throws BlockStoreException;

	List<Block> findRetryBlocks(long minheight) throws BlockStoreException;

	List<BlockEvaluationDisplay> getSearchBlockEvaluationsByhashs(List<String> blockhashs) throws BlockStoreException;

	BlockEvaluation getBlockEvaluationsByhashs(Sha256Hash blockhashs) throws BlockStoreException;

	List<byte[]> blocksFromChainLength(long start, long end) throws BlockStoreException;

	/**
	 * 2026-12-20 review item 17: cursor page inside a chainlength window.
	 *
	 * <p>The height window of one chainlength can hold more blocks than the
	 * server's page cap (cheap blocks at a single height band). The unpaged call
	 * throws, and halving the sync step cannot shrink a one-chainlength window,
	 * so a chainlength with more than {@code MAX_CHAINLENGTH_RANGE} rows was
	 * unsyncable forever. Page by height instead: return at most {@code limit}
	 * blocks after the composite cursor {@code (afterHeight, afterHash)} (a
	 * height alone is ambiguous: siblings share it).
	 */
	default List<byte[]> blocksFromChainLength(long start, long end, long afterHeight, byte[] afterHash,
			int limit) throws BlockStoreException {
		return blocksFromChainLength(start, end);
	}

	List<byte[]> blocksFromNonChainHeigth(long heigth) throws BlockStoreException;

	/** Paged bulk repair sweep: non-beacon blocks in [minHeight, maxHeight], at most {@code limit} rows. */
	List<byte[]> blocksFromNonChainHeigth(long minHeight, long maxHeight, int limit) throws BlockStoreException;

	/**
	 * Cursor-paged bulk repair sweep over non-beacon blocks in
	 * [minHeight, maxHeight] ordered by (height, hash). Only rows after the
	 * {@code (afterHeight, afterHash)} cursor are returned, so more than
	 * {@code limit} blocks at one height cannot be skipped by the client.
	 * A {@code null}/empty {@code afterHash} compares by height alone.
	 */
	List<byte[]> blocksFromNonChainHeigth(long minHeight, long maxHeight, long afterHeight,
			byte[] afterHash, int limit) throws BlockStoreException;

	/**
	 * Hashes of all non-chain blocks above {@code heigth} — the lean variant of
	 * {@link #blocksFromNonChainHeigth(long)} for sweeps that only need
	 * identities and fetch block bodies per candidate on demand. Avoids
	 * transferring and deserializing every unconfirmed block's full bytes each
	 * beacon slot.
	 */
	List<Sha256Hash> hashesFromNonChainHeigth(long heigth) throws BlockStoreException;

	/**
	 * Hashes of unconfirmed non-chain blocks currently marked invalid
	 * (solid = -1), most recent first. Used by the bounded-retry sweep that
	 * gives transiently-failed blocks another chance to be referenced by a
	 * beacon instead of starving forever.
	 */
	List<Sha256Hash> invalidNonChainHashes(long cutoffHeight, int limit) throws BlockStoreException;

	/**
	 * Hashes of unconfirmed non-chain blocks whose connect-time solidity check
	 * deferred them as {@code MissingPredecessor} (solid = 0), most recent
	 * first. A block stored that way keeps its bytes but is invisible to the
	 * reference sweep, so unless something re-runs the solidity check after the
	 * predecessor arrives it stays unconfirmed forever. Fed to the bounded
	 * re-check sweep.
	 */
	List<Sha256Hash> deferredNonChainHashes(long cutoffHeight, int limit) throws BlockStoreException;

	void updateMultiSignBlockBitcoinSerialize(String tokenid, long tokenindex, byte[] bytes) throws BlockStoreException;

	List<MultiSignAddress> getMultiSignAddressListByTokenidAndBlockHashHex(String tokenid, Sha256Hash prevblockhash)
			throws BlockStoreException;

	void insertMultiSignAddress(MultiSignAddress multiSignAddress) throws BlockStoreException;

	List<MultiSign> getMultiSignListByTokenid(String tokenid, int tokenindex, Set<String> addresses, boolean isSign)
			throws BlockStoreException;

	List<OutputsMulti> queryOutputsMultiByHashAndIndex(byte[] hash, long index) throws BlockStoreException;

	List<MultiSign> getMultiSignListByAddress(String address) throws BlockStoreException;

	List<MultiSign> getMultiSignListByTokenidAndAddress(String tokenid, String address) throws BlockStoreException;

	int getCountMultiSignAlready(String tokenid, long tokenindex, String address) throws BlockStoreException;

	int countMultiSign(String tokenid, long tokenindex, int sign) throws BlockStoreException;

	void saveMultiSign(MultiSign multiSign) throws BlockStoreException;

	void updateMultiSign(String tokenid, long tokenindex, String address, byte[] bytes, int sign)
			throws BlockStoreException;

	void deleteMultiSign(String tokenid) throws BlockStoreException;

	void insertOutputsMulti(OutputsMulti outputsMulti) throws BlockStoreException;

	UserData queryUserDataWithPubKeyAndDataclassname(String dataclassname, String pubKey) throws BlockStoreException;

	void insertUserData(UserData userData) throws BlockStoreException;

	void updateUserData(UserData userData) throws BlockStoreException;

	void insertPayPayMultiSign(PayMultiSign payMultiSign) throws BlockStoreException;

	void insertPayMultiSignAddress(PayMultiSignAddress payMultiSignAddress) throws BlockStoreException;

	void updatePayMultiSignAddressSign(String orderid, String pubKey, int sign, byte[] signInputData)
			throws BlockStoreException;

	PayMultiSign getPayMultiSignWithOrderid(String orderid) throws BlockStoreException;

	List<PayMultiSignAddress> getPayMultiSignAddressWithOrderid(String orderid) throws BlockStoreException;

	void updatePayMultiSignBlockhash(String orderid, byte[] blockhash) throws BlockStoreException;

	List<PayMultiSign> getPayMultiSignList(List<String> pubKeys) throws BlockStoreException;

	int getCountPayMultiSignAddressStatus(String orderid) throws BlockStoreException;

	UTXO getOutputsWithHexStr(byte[] hash, long outputindex) throws BlockStoreException;

	List<UserData> getUserDataListWithBlocktypePubKeyList(int blocktype, List<String> pubKeyList)
			throws BlockStoreException;

	/** All user-data rows for a block type (used by typed security blocks). */
	List<UserData> getUserDataListByBlocktype(int blocktype) throws BlockStoreException;

	byte[] getSettingValue(String name) throws BlockStoreException;

	/**
	 * Writes one node-local {@code settings} row (idempotent upsert). Settings
	 * are Node-local metadata outside every state root/snapshot; callers must
	 * validate their own value. Used for the Kafka floor offset bootstrap
	 * marker so no consensus {@code pos_state} service is introduced.
	 */
	void saveSettingValue(String name, byte[] value) throws BlockStoreException;

	Token getCalMaxTokenIndex(String tokenid) throws BlockStoreException;

	void insertBatchBlock(Block block) throws BlockStoreException;

	void deleteBatchBlock(Sha256Hash hash) throws BlockStoreException;

	List<BatchBlock> getBatchBlockList() throws BlockStoreException;

	List<UTXO> getOutputsHistory(String fromaddress, String toaddress, Long starttime, Long endtime)
			throws BlockStoreException;

	void insertSubtanglePermission(String pubkey, String userdatapubkey, String status) throws BlockStoreException;

	void deleteSubtanglePermission(String pubkey) throws BlockStoreException;

	void updateSubtanglePermission(String pubkey, String userdataPubkey, String status) throws BlockStoreException;

	List<Map<String, String>> getAllSubtanglePermissionList() throws BlockStoreException;

	List<Map<String, String>> getSubtanglePermissionListByPubkey(String pubkey) throws BlockStoreException;

	List<Map<String, String>> getSubtanglePermissionListByPubkeys(List<String> pubkeys) throws BlockStoreException;

	void insertMyserverblocks(Sha256Hash prevhash, Sha256Hash hash, Long inserttime) throws BlockStoreException;

	void deleteMyserverblocks(Sha256Hash prevhash) throws BlockStoreException;

	boolean existMyserverblocks(Sha256Hash prevhash) throws BlockStoreException;

	void insertMatchingEvent(List<MatchResult> matchresults) throws BlockStoreException;

	void deleteMatchingEvents(String hashString) throws BlockStoreException;

	List<MatchLastdayResult> getLastMatchingEvents(Set<String> tokenId, String basetoken) throws BlockStoreException;

	Token queryDomainnameToken(Sha256Hash domainNameBlockHash) throws BlockStoreException;

	Token getTokensByDomainname(String domainname) throws BlockStoreException;

	List<Sha256Hash> blocksNotChainlengthFromHeigth(long heigth) throws BlockStoreException;

	TXReward getRewardConfirmedAtHeight(long chainlength) throws BlockStoreException;

	List<Sha256Hash> getBlocksInChainlengthInterval(long minChainlength, long maxChainlength) throws BlockStoreException;

	List<Sha256Hash> getBlocksByPrevHash(Sha256Hash prev) throws BlockStoreException;

	List<OrderCancel> getOrderCancelByOrderBlockHash(HashSet<String> orderBlockHashs) throws BlockStoreException;

	boolean getTokennameAndDomain(String tokenname, String domainpre) throws BlockStoreException;

	List<MatchLastdayResult> getTimeBetweenMatchingEvents(String tokenids, String basetoken, Long startDate,
			Long endDate, int count) throws BlockStoreException;

	List<MatchLastdayResult> getTimeAVGBetweenMatchingEvents(String tokenids, String basetoken, Long startDate,
			Long endDate, int count) throws BlockStoreException;

	void insertAccessPermission(String pubKey, String accessToken) throws BlockStoreException;

	int getCountAccessPermissionByPubKey(String pubKey, String accessToken) throws BlockStoreException;

	void insertAccessGrant(String address) throws BlockStoreException;

	void deleteAccessGrant(String address) throws BlockStoreException;

	int getCountAccessGrantByAddress(String address) throws BlockStoreException;

	void updateDatabse() throws BlockStoreException, SQLException;

	void insertChainBlockQueue(ChainBlockQueue chainBlockQueue) throws BlockStoreException;

	List<ChainBlockQueue> selectChainblockqueue(boolean orphan, int limit) throws BlockStoreException;

	/**
	 * Queued chain blocks that are NOT yet in the reward chain, ascending by
	 * chainlength (so a parent is always offered before its child).
	 *
	 * <p>This is the only window that can make progress: a queued row already
	 * present in {@code txreward} can never extend the confirmed tip, and on a
	 * lagging node those rows dominate the head of the plain
	 * {@link #selectChainblockqueue(boolean, int)} ordering (observed 2026-09-26
	 * L0 eu2: the first 1000 rows by chainlength were 1000/1000 connected, so
	 * every connect and every missing-referenced fetch pruned the same dead
	 * prefix and never reached the 5059 queued rows that would have extended
	 * the chain — a permanent head-of-line livelock). Selecting unrewarded rows
	 * also keeps the fork ancestors a competing branch needs: those rows sit
	 * below the local tip precisely because they belong to another branch, and
	 * they must connect before their descendants can.
	 */
	List<ChainBlockQueue> selectChainblockqueueUnrewarded(boolean orphan, int limit) throws BlockStoreException;

	/**
	 * Unrewarded queued chain blocks strictly above ({@code aboveTip}) or at/below
	 * {@code tipChainlength}, ascending by chainlength.
	 */
	List<ChainBlockQueue> selectChainblockqueueUnrewarded(boolean orphan, int limit, long tipChainlength,
			boolean aboveTip) throws BlockStoreException;

	/**
	 * 2026-12-23 review item 7: prioritise validator-derived and parent-known
	 * candidates in the SAME statement that applies the LIMIT. The default is
	 * the legacy query for stores that do not track queue priority.
	 */
	default List<ChainBlockQueue> selectChainblockqueueUnrewardedPrioritized(boolean orphan, int limit,
			long tipChainlength, boolean aboveTip) throws BlockStoreException {
		return selectChainblockqueueUnrewarded(orphan, limit, tipChainlength, aboveTip);
	}

	/**
	 * Queued chain blocks already present in the reward chain — dead weight that
	 * the caller should archive (if {@code blocks} lacks the bytes) and delete.
	 * See {@link #selectChainblockqueueUnrewarded(boolean, int)}.
	 */
	List<ChainBlockQueue> selectChainblockqueueConnected(boolean orphan, int limit) throws BlockStoreException;

	/**
	 * Highest claimed chainlength among queued chain blocks, or {@code -1} when
	 * the queue is empty. Used to decide whether a connect pass can extend the
	 * confirmed chain WITHOUT relying on the ordering/limit of
	 * {@link #selectChainblockqueue(boolean, int)}: a stale low-chainlength entry
	 * retained for a competing branch must not make the pass believe there is no
	 * longer chain waiting (that early return stalled the live chain).
	 */
	long getMaxChainblockqueueChainlength(boolean orphan) throws BlockStoreException;

	void deleteChainBlockQueue(List<ChainBlockQueue> chainBlockQueues) throws BlockStoreException;

	void deleteAllChainBlockQueue() throws BlockStoreException;

	LockObject selectLockobject(String lockobjectid) throws BlockStoreException;

	/**
	 * Read the lock row in the CALLER'S current transaction and hold a row lock
	 * until that transaction commits/aborts. This is the true commit fence: a
	 * reaper's compare-and-swap either happens before this read (we see the new
	 * token and refuse) or blocks until our commit (our write was still under
	 * the lease). Stores without transactional rows fall back to a plain read;
	 * tests that do not model transactions keep their old behaviour.
	 */
	default LockObject selectLockobjectForUpdate(String lockobjectid) throws BlockStoreException {
		return selectLockobject(lockobjectid);
	}

	void deleteLockobject(String lockobjectid) throws BlockStoreException;

	/**
	 * Delete the lock row only when its token still matches. This is the
	 * atomic form: a read-then-delete lets an in-flight renewal (or a new
	 * owner) slip between the two statements and be deleted by a stale
	 * releaser. Stores that cannot express the comparison fall back to the
	 * read/delete sequence.
	 *
	 * @return true when this call deleted the row
	 */
	default boolean deleteLockobject(String lockobjectid, long expectedTime)
			throws BlockStoreException {
		LockObject row = selectLockobject(lockobjectid);
		if (row == null || row.getLocktime() == null
				|| row.getLocktime().longValue() != expectedTime) {
			return false;
		}
		deleteLockobject(lockobjectid);
		return true;
	}

	/**
	 * True when {@link #deleteLockobject(String, long)} is implemented as one
	 * atomic conditional delete. Legacy/test proxies that only record method
	 * names must keep using the read/delete fallback so their call expectations
	 * stay meaningful.
	 */
	default boolean supportsConditionalLockDelete() {
		return false;
	}

	void deleteAllLockobject() throws BlockStoreException;

	void insertLockobject(LockObject lockobject) throws BlockStoreException;

	/**
	 * R4 (2026-12-04 review): compare-and-swap a lock row's timestamp. Returns
	 * true only when the row still held {@code expectedTime} and this call
	 * wrote {@code updatedTime}. Stores without row-level CAS throw
	 * {@link UnsupportedOperationException}; callers fall back to the legacy
	 * read/delete/insert path (test fakes).
	 */
	default boolean updateLockobject(String lockobjectid, long expectedTime, long updatedTime)
			throws BlockStoreException {
		throw new UnsupportedOperationException("compare-and-swap lock update not supported");
	}

	void batchAddAvgPrice() throws Exception;

	void saveAvgPrice(AVGMatchResult matchResult) throws BlockStoreException;

	List<AVGMatchResult> queryTickerByTime(long starttime, long endtime) throws BlockStoreException;

	
	

	List<Coin> getAccountBalance(String address, String tokenid) throws BlockStoreException;

	void calculateAccount(String address, String tokenid) throws BlockStoreException;

	SpentBlockData getTransactionSpentBlock(Sha256Hash blockHash, Sha256Hash hash, long index)
			throws BlockStoreException;

	void saveAnchor(AnchorRecord anchor) throws BlockStoreException;

	/**
	 * Persist an L0-revalidated anchor, replacing any locally observed/posted
	 * row at the same (chain, height) even when the hash differs. Used only
	 * after the watcher has adopted or confirmed the canonical branch.
	 */
	void upsertAnchor(AnchorRecord anchor) throws BlockStoreException;

	AnchorRecord getAnchorByChainIdAndHeight(String chainId, long l1Height) throws BlockStoreException;

	List<AnchorRecord> getAnchorsByChainId(String chainId, long sinceHeight, int limit) throws BlockStoreException;

	/**
	 * Deterministic anchor paging cursor: rows strictly after
	 * {@code (sinceHeight, sinceBlockHash)} in {@code (l1Height, blockHash)}
	 * order. When {@code sinceBlockHash} is null/blank this is the legacy
	 * {@code l1Height >= sinceHeight} query. Additive and read-only; the old
	 * method keeps its inclusive floor semantics.
	 */
	default List<AnchorRecord> getAnchorsByChainId(String chainId, long sinceHeight, String sinceBlockHash,
			int limit) throws BlockStoreException {
		return getAnchorsByChainId(chainId, sinceHeight, limit);
	}

	AnchorRecord getLatestAnchorByChainId(String chainId) throws BlockStoreException;

	/** Highest CONFIRMED anchor row; local observed/posted rows are excluded. */
	AnchorRecord getLatestConfirmedAnchorByChainId(String chainId) throws BlockStoreException;

	AnchorRecord getAnchorByBlockHash(Sha256Hash blockHash) throws BlockStoreException;

	/** All anchor records, across every chain (used for peg-out retry scans). */
	List<AnchorRecord> getAllAnchors() throws BlockStoreException;

	void updateAnchorConfirmed(String chainId, long l1Height, boolean confirmed) throws BlockStoreException;

	/**
	 * Confirms/unconfirms the anchor record carried by {@code blockHash}.
	 *
	 * <p>2026-12-19 review: keying on {@code (chainId, l1Height)} let a copied
	 * anchor in another block flip the record owned by the original block. The
	 * containing block hash is the identity of the record.</p>
	 */
	void updateAnchorConfirmedByBlockHash(Sha256Hash blockHash, boolean confirmed) throws BlockStoreException;

	void saveVaultUTXO(VaultRecord vault) throws BlockStoreException;

	List<VaultRecord> getVaultUTXOsByChainId(String chainId, boolean spent) throws BlockStoreException;

	/** Removes one vault row by its primary key. Idempotent (reorg rollback). */
	void deleteVaultUTXO(String chainId, Sha256Hash utxoBlockHash, long utxoIndex) throws BlockStoreException;

	/**
	 * Removes every vault row whose peg-in/issuance lock block is
	 * {@code pegInBlockHash}. Idempotent; used when that block is unconfirmed on
	 * a reorg so a stale row cannot block a legitimate re-lock or be returned by
	 * a later peg-out lookup.
	 */
	void deleteVaultUTXOsByPegInBlockHash(Sha256Hash pegInBlockHash) throws BlockStoreException;

	/**
	 * V3 (2026-12-17 review): true when {@code (blockHash, index)} is a bridge
	 * peg-in vault output. The release spends {@code pegInBlockHash:0}; the fee
	 * exemption uses this to distinguish a protocol peg-out from free
	 * CROSSTANGLE spam. Stores without a vault table answer false.
	 */
	default boolean isVaultOutput(Sha256Hash blockHash, long index) throws BlockStoreException {
		return false;
	}

	void markVaultUTXOSpent(String chainId, Sha256Hash utxoBlockHash, long utxoIndex) throws BlockStoreException;

	/**
	 * Sets the spent flag of a vault row explicitly. Used by the bridge reorg
	 * unwind to clear the marker when a vault-release block is unconfirmed so
	 * the still-valid burn can be retried.
	 */
	void setVaultUTXOSpent(String chainId, Sha256Hash utxoBlockHash, long utxoIndex, boolean spent)
			throws BlockStoreException;

	void saveStakeDeposit(StakeRecord stake) throws BlockStoreException;

	StakeRecord getStakeDeposit(byte[] pubkey) throws BlockStoreException;

	/** Accumulates a top-up deposit onto an existing pubkey's record. */
	void updateStakeDepositAmount(byte[] pubkey, long newAmount, Sha256Hash blockHash, Sha256Hash txHash,
			long activatedEpoch) throws BlockStoreException;

	/**
	 * R-13 (2026-12-15 review): replace the placeholder withdrawal credentials
	 * a genesis seed was created with. The first real STAKE for that key owns
	 * the refunds and leak mints from then on.
	 */
	default void updateStakeDepositCredentials(byte[] pubkey, byte[] withdrawalCredentials)
			throws BlockStoreException {
	}

	/**
	 * Persists the validator RANDAO proposer commitment on an existing stake
	 * row (or clears it when a genesis-seed replacement is unwound). Kept on
	 * the row so a pruned STAKE block still yields the same commitment.
	 */
	default void updateStakeDepositRandaoCommitment(byte[] pubkey, byte[] randaoCommitment)
			throws BlockStoreException {
	}

	/** Looks up a deposit by the STAKE block hash that created it (reorg revert). */
	List<StakeRecord> getStakeDepositsByBlockHash(Sha256Hash blockHash) throws BlockStoreException;

	/** Looks up a deposit whose bonded output is (blockHash, txHash) (bond enforcement). */
	StakeRecord getStakeDepositByOutput(Sha256Hash blockHash, Sha256Hash txHash) throws BlockStoreException;

	// ---- C6: bonds are a set of outputs, not one scalar row ---------------

	/**
	 * Records one bonded output. Idempotent on
	 * {@code (blockhash, txhash, outputindex)}: re-applying a block, or a
	 * backfill overlapping a live apply, never adds the amount twice.
	 */
	void saveStakeBond(StakeBond bond) throws BlockStoreException;

	/**
	 * P5: replace the stored bytes of a block whose stored copy was marked
	 * invalid ({@code solid < 0}) with this VALIDATED copy. The block hash does not
	 * commit memo/dataSignature/PQ bundles, so a relay can keep the hash while
	 * flipping them; the first stored copy must not be permanent. No-op when the
	 * stored bytes already match or the row is already validated.
	 */
	void replaceStoredBlockBytes(Block block) throws BlockStoreException;

	/** Every bond of a validator, ordered by ascending deposit height. */
	List<StakeBond> getStakeBonds(byte[] pubkey) throws BlockStoreException;

	/** B0/H5: every bond row, including those a penalty burned. */
	default List<StakeBond> getStakeBondsIncludingBurned(byte[] pubkey) throws BlockStoreException {
		return getStakeBonds(pubkey);
	}

	/** B0/H5: mark a bond burned at a chain position instead of deleting it. */
	default void markStakeBondBurned(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex,
			long burnedAt) throws BlockStoreException {
		markStakeBondBurned(blockHash, txHash, outputIndex, burnedAt, null);
	}

	/**
	 * C2: mark a bond burned at a chain position by a specific block. The block
	 * identifies the branch that burned it (a leak beacon, a SLASHING container)
	 * so a competing branch can still weigh the bond.
	 */
	default void markStakeBondBurned(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex,
			long burnedAt, Sha256Hash burnedBy) throws BlockStoreException {
		deleteStakeBond(blockHash, txHash, outputIndex);
	}

	/**
	 * C2 (latest review): every burning block recorded for one bond. A bond can
	 * be burned on more than one branch, so the single {@code burned_by} column
	 * is only the newest writer; the durable burn history is the branch fact.
	 */
	default List<Sha256Hash> getStakeBondBurns(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex)
			throws BlockStoreException {
		return List.of();
	}

	/**
	 * C2 (2026-12-07 review): the chain position at which one branch burned a
	 * bond, recorded on the {@code stake_bond_burns} row itself. A SLASHING
	 * container has no {@code txreward} row, so its position cannot be recovered
	 * with {@code getRewardChainLength(burnedBy)}. Returns {@code -1} when the
	 * row is absent; callers that need the position must treat that as a
	 * retryable read, never as "no burn".
	 */
	default long getStakeBondBurnPosition(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex,
			Sha256Hash burnedBy) throws BlockStoreException {
		return -1L;
	}

	/** B0/H5: undo a burn (a reorg restored the bond). */
	default void clearStakeBondBurned(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex)
			throws BlockStoreException {
		// no-op for stores without burn positions
	}

	/** C2: undo one branch's burn, leaving other branches' burn evidence intact. */
	default void clearStakeBondBurnedBy(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex,
			Sha256Hash burnedBy) throws BlockStoreException {
		clearStakeBondBurned(blockHash, txHash, outputIndex);
	}

	/** Every bond created by one STAKE block (reorg revert). */
	List<StakeBond> getStakeBondsByBlock(Sha256Hash blockHash) throws BlockStoreException;

	/**
	 * The bond at an exact outpoint, or null. This is the spend guard: an
	 * output stays guarded for as long as it is bonded, even after a top-up.
	 */
	StakeBond getStakeBondByOutput(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex)
			throws BlockStoreException;

	/**
	 * Removes ONE bond row by exact outpoint. Used by the value-real inactivity
	 * leak (H3) to replace a validator's bond set with the reduced mint: the
	 * delete must be outpoint-scoped, never pubkey-scoped, so a top-up that
	 * landed after the leak record was written keeps its own bond row.
	 */
	void deleteStakeBond(Sha256Hash blockHash, Sha256Hash txHash, long outputIndex)
			throws BlockStoreException;

	/** Removes every bond a reverted STAKE block created. */
	void deleteStakeBondsByBlock(Sha256Hash blockHash) throws BlockStoreException;

	/** Removes every bond of a validator (processed withdrawal frees them all). */
	void deleteStakeBondsByPubkey(byte[] pubkey) throws BlockStoreException;

	/**
	 * C6 backfill: STAKE blocks with {@code height > afterHeight}, ascending,
	 * at most {@code limit}. Blocks missing their bytes (pruned) are skipped.
	 */
	List<Block> getStakeBlocksAbove(long afterHeight, int limit) throws BlockStoreException;

	List<StakeRecord> getActiveStakeDeposits() throws BlockStoreException;

	/**
	 * Active validators whose activation epoch is {@code <= currentEpoch} — the
	 * selectable/weighted set (activation delay: a deposit is only active once
	 * its future activation epoch has been reached on the chain).
	 */
	List<StakeRecord> getActiveStakeDeposits(long currentEpoch) throws BlockStoreException;

	/**
	 * N4 (2026-11-30 review): active validators whose STAKE block is an ancestor
	 * of {@code anchorHash}, or whose record has no block (a genesis deposit
	 * seeded off-chain). Unlike {@link #getActiveStakeDeposits(long)} this never
	 * falls back to deposits whose confirmation this node has not observed, so
	 * the result is a function of the chain the anchor belongs to.
	 */
	List<StakeRecord> getActiveStakeDepositsOnAncestry(long currentEpoch, Sha256Hash anchorHash)
			throws BlockStoreException;

	/**
	 * 2026-12-21 review item 6: the active set with an explicit position bound.
	 * Slashing applicability judges the OFFENCE position, so an EXIT confirmed
	 * later inside the same epoch must not remove the offender. A negative
	 * override keeps the default epoch-boundary bound.
	 */
	default List<StakeRecord> getActiveStakeDepositsOnAncestryAtPosition(long currentEpoch,
			Sha256Hash anchorHash, long positionBoundOverride) throws BlockStoreException {
		return getActiveStakeDepositsOnAncestry(currentEpoch, anchorHash);
	}

	/**
	 * C-7: the reward position at which epoch {@code currentEpoch}'s active set
	 * is evaluated. An exit/slash applied after this boundary must not remove
	 * the validator from the epoch.
	 *
	 * <p>Shared by the store's ancestry read and the service-side leak-delta
	 * fold (2026-12-12 review) so both apply the same bound. A service that
	 * passes {@code -1} here walks the whole ancestry; that is the same answer,
	 * only slower, but it must not drift from the store's value.
	 */
	static long activeSetPositionBound(long anchorChainlength, long currentEpoch, long slotsPerEpoch) {
		if (currentEpoch < 0 || slotsPerEpoch <= 0) {
			return anchorChainlength;
		}
		// END of the epoch: a transition inside E (including its last position)
		// must count; one in E+1 must not.
		long epochEnd = (currentEpoch + 1) * slotsPerEpoch - 1;
		return anchorChainlength < 0 ? epochEnd : Math.min(anchorChainlength, epochEnd);
	}

	/**
	 * H3: true when this store applies the weight-only inactivity-leak deltas in
	 * {@link #getActiveStakeDepositsOnAncestry}. The PostgreSQL store does;
	 * lightweight/test stores may not, and the caller then subtracts them.
	 */
	default boolean appliesLeakDeltasOnAncestry() {
		return false;
	}

	List<StakeRecord> getAllStakeDeposits() throws BlockStoreException;

	void updateStakeActivation(byte[] pubkey, long epoch) throws BlockStoreException;

	void updateStakeSlashing(byte[] pubkey, long withdrawableEpoch) throws BlockStoreException;

	/** Marks a validator as voluntarily exiting (distinct from slashed). */
	void updateStakeExit(byte[] pubkey, long withdrawableEpoch) throws BlockStoreException;

	/** Clears the voluntary-exit flag (reorg revert). */
	void clearStakeExit(byte[] pubkey) throws BlockStoreException;

	/**
	 * H-6: restore the full lifecycle triple from a block's pre-image. Used by
	 * the reorg revert of a duplicate EXIT/SLASHING container: clearing only one
	 * flag loses the earlier container's state.
	 */
	void setStakeLifecycleState(byte[] pubkey, boolean slashed, boolean exiting, long withdrawableEpoch)
			throws BlockStoreException;

	void releaseStakeDeposit(byte[] pubkey) throws BlockStoreException;

	/** Removes the stake record entirely (withdrawal): the bonded output becomes spendable. */
	void deleteStakeDeposit(byte[] pubkey) throws BlockStoreException;

	/** Clears the slashed flag and withdrawable epoch (reorg revert of a SLASHING block). */
	void clearStakeSlashing(byte[] pubkey) throws BlockStoreException;

	/** Clears ONLY the withdrawable epoch, leaving slashed/exiting flags intact. */
	void clearStakeWithdrawable(byte[] pubkey) throws BlockStoreException;

	void saveAttestationVote(Sha256Hash blockHash, byte[] pubkey, long weight, long slot) throws BlockStoreException;

	/** Removes a validator's vote on {@code blockHash} when it retracts it (LMD: latest vote only). */
	void deleteAttestationVote(Sha256Hash blockHash, byte[] pubkey) throws BlockStoreException;

	/**
	 * A validator's latest attestation vote (one per validator after LMD
	 * retraction): the voted beacon, the weight at vote time, and the slot.
	 */
	class LatestVote {
		public final byte[] pubkey;
		public final Sha256Hash blockHash;
		public final long weight;
		public final long slot;

		public LatestVote(byte[] pubkey, Sha256Hash blockHash, long weight, long slot) {
			this.pubkey = pubkey;
			this.blockHash = blockHash;
			this.weight = weight;
			this.slot = slot;
		}
	}

	/** Returns every validator's latest stored vote (for LMD restore). */
	List<LatestVote> getLatestAttestationVotes() throws BlockStoreException;

	List<AttestationData> getAttestationsForSlot(long slot) throws BlockStoreException;

	Map<Sha256Hash, Long> getSummedAttestationVotes() throws BlockStoreException;

	void savePosState(String service, String key, byte[] value) throws BlockStoreException;

	byte[] getPosState(String service, String key) throws BlockStoreException;

	Map<String, byte[]> getPosStateByService(String service) throws BlockStoreException;

	/**
	 * Returns only the pos_state entries of {@code service} whose key starts with
	 * {@code keyPrefix}. Pushed into SQL so the caller never materializes the
	 * whole service map (bounds the per-slot proposer path to the attestations of
	 * that slot instead of every persisted attestation).
	 */
	Map<String, byte[]> getPosStateByServicePrefix(String service, String keyPrefix) throws BlockStoreException;

	/**
	 * Bounded-prefix read: at most {@code limit} rows of {@code service} whose
	 * key starts with {@code keyPrefix}, ordered by key for a deterministic
	 * page. Implementations push the limit into the query so a caller never
	 * materializes an unbounded service map (for example the bridge link
	 * certificate table) to inspect one page.
	 */
	default Map<String, byte[]> getPosStateByServicePrefixLimit(String service, String keyPrefix,
			int limit) throws BlockStoreException {
		Map<String, byte[]> all = getPosStateByServicePrefix(service, keyPrefix);
		if (all == null) {
			return null;
		}
		int cap = Math.max(0, limit);
		java.util.List<String> keys = new java.util.ArrayList<>(all.keySet());
		keys.sort(java.util.Comparator.nullsFirst(java.util.Comparator.naturalOrder()));
		Map<String, byte[]> out = new java.util.LinkedHashMap<>();
		for (String key : keys) {
			if (out.size() >= cap) {
				break;
			}
			out.put(key, all.get(key));
		}
		return out;
	}

	/**
	 * Keys-only variant of {@link #getPosStateByServicePrefix}: returns just the
	 * matching keys and never the (often multi-KB) values. The epoch prune only
	 * needs the keys, and materializing the values cost tens of MB per service
	 * per call (e.g. {@code posvalidators} carries ~95 MB of values for a
	 * ~0.2 MB key set).
	 */
	Set<String> getPosStateKeysByServicePrefix(String service, String keyPrefix) throws BlockStoreException;

	/**
	 * Deletes every pos_state entry of {@code service} whose key is in
	 * {@code [fromKey, beforeKey)}. Used by the epoch-boundary prune to drop
	 * stale attestation rows in a single statement instead of per-key.
	 */
	void deletePosStateByServiceKeyRange(String service, String fromKey, String beforeKey)
			throws BlockStoreException;

	void deletePosState(String service, String key) throws BlockStoreException;

	/**
	 * The domain the store is provisioned for. Module-specific schema is owned
	 * by the module store subclasses; core code must not branch on this to read
	 * chain-specific tables.
	 */
	StoreDomain getStoreDomain();

	/** Which domain's tables a store is provisioned with. */
	enum StoreDomain {
		/** Layer 0 / core chain tables only (blocks, UTXO, token, stake, ...). */
		CORE,
		/**
		 * Core + order-matching + contract tables (l1-order). The prediction
		 * market engine was merged into l1-order, so its contract tables are
		 * provisioned here as well.
		 */
		ORDER,
		/** Core + contract/EVM tables (l1-contract). */
		CONTRACT,
		/** All domains (legacy full store). */
		ALL
	}

	/**
	 * Lean spent-status snapshot of an output, used by conflict resolution.
	 *
	 * <p>{@code confirmed} and {@code sourceChainlength} are the CREATING block's
	 * chain facts (read from {@code blocks}, not from the output row):
	 * {@code confirmed} is the chain confirmation and {@code sourceChainlength}
	 * is negative when the block is not on the chain. {@code sourceChainlength}
	 * strictly below -1 is the persisted conflict marker (H7), so it is the same
	 * on every node holding the branch.
	 */
	record OutputSpentStatus(boolean confirmed, Sha256Hash spenderBlockHash, long sourceChainlength) {
	}

	/**
	 * Optional store capability: validation-time active-set reads that derive an
	 * unconfirmed candidate parent's declared reference outcomes from its
	 * confirmed ancestry, instead of using the strict confirmation-mode walk.
	 * Confirmation keeps calling the plain active-set readers. Only the real
	 * persistent stores implement this; lightweight fixture/mock stores keep the
	 * plain behavior through the validation view fallback.
	 */
	interface ValidationAncestryReader {
		List<StakeRecord> getActiveStakeDepositsOnAncestryForValidation(long currentEpoch,
				Sha256Hash anchorHash, net.bigtai.server.service.base.ServiceBase base)
				throws BlockStoreException;

		List<StakeRecord> getActiveStakeDepositsOnAncestryAtPositionForValidation(long currentEpoch,
				Sha256Hash anchorHash, long positionBoundOverride,
				net.bigtai.server.service.base.ServiceBase base) throws BlockStoreException;
	}

}
