package net.bigtai.store;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.UTXO;
import net.bigtai.exception.BlockStoreException;

/**
 * Optional store capability for chains that persist publication ownership and
 * durable funding reservations.
 *
 * <p>This deliberately lives outside {@link BlockStoreInterface}: the shared
 * interface must stay chain-agnostic. Only the L1 ORDER store implements this
 * capability; every other store (including L0) is detected with
 * {@code instanceof DurableAdmissionStore} and keeps its historical path.</p>
 */
public interface DurableAdmissionStore extends BlockStoreInterface {

	/**
	 * Atomically claim an outpoint for a durable batch transaction. Succeeds when
	 * the output is unspent and either unreserved or already reserved by the same
	 * transaction id (restart-safe idempotent retry).
	 */
	boolean claimTransactionOutputSpendPending(UTXO utxo, Sha256Hash txHash) throws BlockStoreException;

	/** Release only this transaction's durable claim, if it still owns it. */
	boolean releaseTransactionOutputSpendPending(UTXO utxo, Sha256Hash txHash) throws BlockStoreException;

	/** Owner transaction of a persisted durable reservation, or null. */
	Sha256Hash getSpendPendingTxHash(UTXO utxo) throws BlockStoreException;

	/**
	 * Atomically claim publication ownership for a transaction id (MICRO or
	 * DURABLE). Returns the current owner and whether this call inserted it.
	 */
	ActionAdmissionClaim claimActionAdmission(Sha256Hash txHash, String owner) throws BlockStoreException;

	/**
	 * Take over a stale claim only if it is still held by {@code expectedOwner}
	 * and older than {@code maxAgeMs}. Used to recover a MICRO claim whose
	 * in-memory payload did not survive a restart.
	 */
	boolean replaceActionAdmission(Sha256Hash txHash, String expectedOwner, String newOwner, long maxAgeMs)
			throws BlockStoreException;

	/** Release a claim only if this owner still holds it. */
	void releaseActionAdmission(Sha256Hash txHash, String owner) throws BlockStoreException;

	/** Current owner of a transaction-id publication claim, or null. */
	String getActionAdmissionOwner(Sha256Hash txHash) throws BlockStoreException;

	/** Lock and verify the claim inside the publication transaction. */
	boolean assertActionAdmissionOwner(Sha256Hash txHash, String owner) throws BlockStoreException;

	/**
	 * Mark a claim published by {@code blockHash}; false when ownership was
	 * lost. The publishing block is recorded so a claim left behind by a crash
	 * can later be told apart from one whose action is on the confirmed chain.
	 */
	boolean markActionPublished(Sha256Hash txHash, String owner, Sha256Hash blockHash) throws BlockStoreException;

	/**
	 * Take over a PUBLISHED claim only when its writing block is recorded as
	 * invalidated (or the claim was already marked DROPPED by a rollback).
	 * "Not confirmed right now" is NOT evidence: a valid block waiting for a
	 * beacon can still confirm after the replacement was published. A
	 * confirmed action is never re-admitted.
	 */
	boolean reclaimStalePublishedAction(Sha256Hash txHash, String newOwner, long maxAgeMs) throws BlockStoreException;

	/** True when a PUBLISHED claim's writing block is on the confirmed chain. */
	boolean isActionPublishedConfirmed(Sha256Hash txHash) throws BlockStoreException;

	/**
	 * Record that the blocks in {@code block} were removed from the confirmed
	 * chain. A PUBLISHED action claim written by one of them is marked DROPPED so
	 * the action can be re-admitted immediately (including an inputless
	 * cancellation, which has no transaction-status row).
	 */
	int invalidatePublishedActions(Block block) throws BlockStoreException;

	/**
	 * Reconcile a legacy PUBLISHED claim that was written before the publishing
	 * block hash was recorded: adopt the block from an existing transaction
	 * status/output row so it can be classified as confirmed residue or as a
	 * reclaimable invalidated action. Returns true when a block hash was
	 * recorded.
	 */
	boolean adoptPublishedBlockFromStatus(Sha256Hash txHash) throws BlockStoreException;

	/** Clear a stale claim so an orphaned action can be re-admitted. */
	void resetActionAdmission(Sha256Hash txHash) throws BlockStoreException;

	/**
	 * Reorg-recovery reset: remove a publication claim only when its recorded
	 * block is invalidated or no evidence of a live publication remains. A claim
	 * pointing at a newer, still-eligible block is preserved.
	 */
	void resetInvalidatedActionAdmission(Sha256Hash txHash) throws BlockStoreException;

	record ActionAdmissionClaim(String owner, boolean newlyAcquired, long insertTime) {
	}

	/**
	 * Release the durable reservations held by a block's transactions. Used when
	 * a block is vetoed before confirmation.
	 */
	default void releaseDurableReservations(Block block) throws BlockStoreException {
		if (block == null || block.getTransactions() == null) {
			return;
		}
		for (Transaction tx : block.getTransactions()) {
			if (tx.getInputs() == null) {
				continue;
			}
			for (TransactionInput in : tx.getInputs()) {
				if (in.getOutpoint() == null || in.getOutpoint().isCoinBase()) {
					continue;
				}
				UTXO utxo = getTransactionOutput(in.getOutpoint().getBlockHash(), in.getOutpoint().getTxHash(),
						in.getOutpoint().getIndex());
				if (utxo != null) {
					releaseTransactionOutputSpendPending(utxo, tx.getHash());
				}
			}
		}
	}
}
