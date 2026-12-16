package net.bigtai.server.service;

/**
 * Service class responsible for managing caching of blockchain data.
 * Provides caching functionality for:
 * - Blocks and their serialized data
 * - Transaction rewards and evaluations
 * - Account balances and UTXOs
 * 
 * Uses Spring's caching annotations to manage cache operations:
 * - @Cacheable: Retrieves data from cache if available, otherwise executes method and caches result
 * - @CachePut: Updates cache with method return value
 * - @CacheEvict: Removes entries from cache, either individually or all entries
 * 
 * Cache eviction strategies:
 * - Individual cache entries can be evicted based on keys
 * - Entire caches can be cleared when needed
 * - Cache keys are carefully designed to ensure proper cache isolation
 * 
 * Important considerations:
 * - Cache consistency is maintained through careful eviction strategies
 * - Cache keys are designed to prevent collisions
 * - Cache operations are thread-safe
 */
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.CachePut;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Coin;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.UTXO;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.UTXOProviderException;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

@Service
public class CacheBlockService {
	private static final Logger logger = LoggerFactory.getLogger(CacheBlockService.class);
	@Autowired
	protected ObjectMapper jsonmapper;

	/**
	 * Block hashes whose every transaction THIS node has fully verified
	 * (mempool ingest for locally assembled batch blocks, full solidity check
	 * for peer blocks).  Beacon connect consults this to skip the redundant
	 * per-tx re-verification pass — the O(txs) work that otherwise re-runs on
	 * every slot until a block is confirmed and dominates the confirm path
	 * under load.  Purely local validation bookkeeping (like the signature
	 * cache): acceptance decisions are unchanged, only deduplicated.
	 *
	 * <p>In-memory by design: after a restart the pending backlog is
	 * re-verified once, then marked again.
	 */
	private final java.util.Set<Sha256Hash> txValidatedBlocks = java.util.concurrent.ConcurrentHashMap.newKeySet();

	private static final int TX_VALIDATED_MAX_ENTRIES = 100_000;

	public void markTxValidated(Sha256Hash blockHash) {
		if (txValidatedBlocks.size() >= TX_VALIDATED_MAX_ENTRIES) {
			txValidatedBlocks.clear();
		}
		txValidatedBlocks.add(blockHash);
	}

	/** Validation cache key is the exact artifact, never the semantic identity. */
	public void markTxValidated(net.bigtai.core.Block block) {
		if (block == null) {
			return;
		}
		markTxValidated(block.validationArtifactKey());
	}

	public boolean isTxValidated(Sha256Hash blockHash) {
		return txValidatedBlocks.contains(blockHash);
	}

	public boolean isTxValidated(net.bigtai.core.Block block) {
		return block != null && isTxValidated(block.validationArtifactKey());
	}

	/** Clears the local tx-verified bookkeeping. Test isolation only. */
	public void clearTxValidated() {
		txValidatedBlocks.clear();
	}

	/**
	 * Retrieves a block's serialized data from cache if available, otherwise loads from database.
	 * 
	 * @param blockhash The SHA-256 hash of the block to retrieve
	 * @param store The block store interface implementation
	 * @return Serialized block data as byte array
	 * @throws BlockStoreException If there is an error accessing the block store
	 */
	// unless: a null result is a MISS for a block that may be stored moments
	// later (sync/gossip race). Caching it poisoned the entry permanently:
	// store.put paths do not invalidate this cache, so getBlockWrap kept
	// returning null for a block whose row existed — which NPE'd the beacon
	// reconnect conflict set after its unwind (collapsed confirmed chain).
	@Cacheable(value = "blocksCache", key = "#blockhash", unless = "#result == null")
	public byte[] getBlock(Sha256Hash blockhash, BlockStoreInterface store) throws BlockStoreException {
		// logger.debug("read from database and no cache for: " + blockhash);
		byte[] block = store.getByte(blockhash);
//		 if(block==null ) {
//				logger.debug("block==null  " + blockhash);
//		 }
		return block;
	}

	/**
	 * Stores a block's serialized data in the cache.
	 * 
	 * @param block The block to cache
	 * @param store The block store interface implementation
	 * @return Serialized block data as byte array
	 * @throws BlockStoreException If there is an error accessing the block store
	 */
	@CachePut(value = "blocksCache", key = "#block.hash")
	public byte[] cachePutBlock(final Block block, BlockStoreInterface store) throws BlockStoreException {
		// logger.debug("CachePut " + block.toString());
		return block.unsafeBitcoinSerialize();
	}

	/**
	 * Removes a block from the cache.
	 * 
	 * @param block The block to remove from cache
	 * @param store The block store interface implementation
	 * @throws BlockStoreException If there is an error accessing the block store
	 */
	@CacheEvict(value = "blocksCache", key = "#block.hash")
	public void evictBlock(final Block block, BlockStoreInterface store) throws BlockStoreException {
		logger.debug("evictBlock {}", block.toString());
	}

	/**
	 * Retrieves the maximum confirmed reward from cache or database.
	 * 
	 * @param store The block store interface implementation
	 * @return TXReward object containing reward information
	 * @throws BlockStoreException If there is an error accessing the block store
	 */
	public TXReward getMaxConfirmedReward(BlockStoreInterface store) throws BlockStoreException {

		try {
			return new TXReward().parse(getMaxConfirmedRewardByte(store));
		} catch (IOException | BlockStoreException e) {
			throw new BlockStoreException(e);
		}

	}

	/**
	 * Retrieves the serialized maximum confirmed reward data from cache or database.
	 * 
	 * @param store The block store interface implementation
	 * @return Serialized reward data as byte array
	 * @throws BlockStoreException If there is an error accessing the block store
	 */
	@Cacheable(value = "reward", key = "#store.getParams.getId")
	public byte[] getMaxConfirmedRewardByte(BlockStoreInterface store) throws BlockStoreException {
		// store.getParams().getId()
		TXReward reward = store.getMaxConfirmedReward();
		if (reward == null) {
			throw new BlockStoreException("MaxConfirmedReward is null");
		}
		return reward.toByteArray();
	}

	/**
	 * Clears all entries from the reward cache.
	 */
	@CacheEvict(value = "reward", allEntries = true)
	public synchronized void evictMaxConfirmedReward() {
	}

	/**
	 * Retrieves an account's balance from cache or database.
	 * 
	 * @param address The account address to retrieve balance for
	 * @param store The block store interface implementation
	 * @return List of Coin objects representing the account balance
	 * @throws BlockStoreException If there is an error accessing the block store
	 */
	@Cacheable(value = "accountBalance", key = "#address")
	public List<Coin> getAccountBalance(String address, BlockStoreInterface store) throws BlockStoreException {
		logger.debug("getAccountBalance from database and no cache for: " + address);
		store.calculateAccount(address, null);
		List<Coin> accountBalance = store.getAccountBalance(address, null);
		if (accountBalance == null)
			return new ArrayList<Coin>();
		return accountBalance;

	}

	/**
	 * Removes an account's balance from the cache.
	 * 
	 * @param address The account address to evict from cache
	 * @param store The block store interface implementation
	 * @throws BlockStoreException If there is an error accessing the block store
	 */
	@CacheEvict(value = "accountBalance", key = "#address")
	public void evictAccountBalance(String address, BlockStoreInterface store) throws BlockStoreException {
		// logger.debug("evictAccountBalance {}", address);
	}

	/**
	 * Retrieves open transaction outputs for an address from cache or database.
	 * 
	 * @param address The address to retrieve outputs for
	 * @param store The block store interface implementation
	 * @return List of serialized UTXO data as byte arrays
	 * @throws UTXOProviderException If there is an error retrieving UTXOs
	 * @throws JsonProcessingException If there is an error serializing UTXOs
	 */
	@Cacheable(value = "outputs", key = "#address")
	public List<byte[]> getOpenTransactionOutputs(String address, BlockStoreInterface store)
			throws UTXOProviderException, JsonProcessingException {

		List<UTXO> utxos = store.getOpenTransactionOutputs(address);
		List<byte[]> re = new ArrayList<>();
		for (UTXO u : utxos) {
			re.add( jsonmapper .writeValueAsBytes(u));
		}
		// logger.debug("getOpenTransactionOutputs from database and no cache for: " +
		// address + " size " + re.size());
		return re;
	}

	/**
	 * Removes an address's transaction outputs from the cache.
	 * 
	 * @param address The address to evict outputs for
	 * @param store The block store interface implementation
	 * @throws BlockStoreException If there is an error accessing the block store
	 */
	@CacheEvict(value = "outputs", key = "#address")
	public void evictOutputs(String address, BlockStoreInterface store) throws BlockStoreException {
		// logger.debug("evictAccountBalance {}", address);
	}

	/**
	 * Clears all entries from the blocks cache.
	 * 
	 * @throws BlockStoreException If there is an error accessing the block store
	 */
	@CacheEvict(value = "blocksCache", allEntries = true)
	public void evictBlock() throws BlockStoreException {
		logger.debug("evictBlock");
	}

	/**
	 * Clears all entries from the account balance cache.
	 * 
	 * @throws BlockStoreException If there is an error accessing the block store
	 */
	@CacheEvict(value = "accountBalance", allEntries = true)
	public void evictAccountBalance() throws BlockStoreException {
		logger.debug("evictAccountBalance");
	}

	/**
	 * Clears all entries from the transaction outputs cache.
	 * 
	 * @throws BlockStoreException If there is an error accessing the block store
	 */
	@CacheEvict(value = "outputs", allEntries = true)
	public void evictOutputs() throws BlockStoreException {
		logger.debug("evictOutputs");
	}

 
	/**
	 * Retrieves block evaluation data from cache or database.
	 * 
	 * @param blockhash The hash of the block to retrieve evaluation data for
	 * @param store The block store interface implementation
	 * @return Serialized block evaluation data as byte array
	 * @throws BlockStoreException If there is an error accessing the block store
	 * @throws JsonProcessingException If there is an error serializing the data
	 */
	// unless: return null (not the JSON literal "null") when the evaluation
	// row is not there yet — otherwise the miss is cached as "null" bytes and
	// every later wrap silently falls back to buildInitial (solid=0) even
	// after the evaluation row is written.
	//
	// Also never cache a non-solid evaluation. solid=0/1 is transient: the
	// row can be promoted to solid=2 while a concurrent reader already has the
	// old value in hand, and that reader then writes the stale bytes AFTER the
	// promotion's eviction. The entry is then served forever, so child beacons
	// defer on a dependency the store already holds (observed as the L0
	// observer replay freeze). Only solid=2 is terminal and safe to cache.
	@Cacheable(value = "BlockEvaluation", key = "#blockhash", unless = "#result == null || !T(net.bigtai.server.service.CacheBlockService).isSolidEvaluation(#result)")
	public byte[] getBlockEvaluation(Sha256Hash blockhash, BlockStoreInterface store)
			throws BlockStoreException, JsonProcessingException {
		BlockEvaluation value = store.getBlockEvaluationsByhashs(blockhash);
		if (value == null) {
			return null;
		}

		return jsonmapper.writeValueAsBytes(value);
	}

	/** True only for a terminal solid=2 evaluation; solid=0/1 can still change. */
	public static boolean isSolidEvaluation(byte[] serialized) {
		if (serialized == null) {
			return false;
		}
		try {
			return Json.jsonmapper().readValue(serialized, BlockEvaluation.class).getSolid() == 2;
		} catch (Exception e) {
			return false;
		}
	}

	/**
	 * Removes a block's evaluation data from the cache.
	 * 
	 * @param blockhash The hash of the block to evict evaluation data for
	 * @throws BlockStoreException If there is an error accessing the block store
	 */
	@CacheEvict(value = "BlockEvaluation", key = "#blockhash")
	public void evictBlockEvaluation(Sha256Hash blockhash) throws BlockStoreException {

	}

	/**
	 * Clears all entries from the block evaluation cache.
	 */
	@CacheEvict(value = "BlockEvaluation", allEntries = true)
	public synchronized void evictBlockEvaluation() {
	}

	/**
	 * Retrieves a specific transaction output from cache or database.
	 * 
	 * @param utxo The UTXO to retrieve
	 * @param store The block store interface implementation
	 * @return Serialized UTXO data as byte array
	 * @throws BlockStoreException If there is an error accessing the block store
	 * @throws JsonProcessingException If there is an error serializing the UTXO
	 */
	@Cacheable(value = "utxos", key = "#utxo.hashCode")
	public byte[] getTransactionOutput(UTXO utxo, BlockStoreInterface store)
			throws BlockStoreException, JsonProcessingException {
		UTXO u = store.getTransactionOutput(utxo.getBlockHash(), utxo.getTxHash(), utxo.getIndex());
		return u == null ? null :  jsonmapper .writeValueAsBytes(u);
	}

	/**
	 * Removes a specific transaction output from the cache.
	 * 
	 * @param utxo The UTXO to evict from cache
	 * @param store The block store interface implementation
	 * @throws BlockStoreException If there is an error accessing the block store
	 */
	@CacheEvict(value = "utxos", key = "#utxo.hashCode")
	public void evictTransactionOutput(UTXO utxo, BlockStoreInterface store) throws BlockStoreException {

	}

	/**
	 * Bulk invalidation for large ingests: a 2k-tx batch block produces
	 * thousands of UTXOs and the per-UTXO eviction loop dominated beacon
	 * connect (~65% of solidify time). Clearing the whole utxos cache once is
	 * conservative (next reads repopulate from the store) and O(1).
	 */
	@CacheEvict(value = "utxos", allEntries = true)
	public void evictAllTransactionOutputs() {
	}

	@Cacheable(value = "approverHashes", key = "#blockhash")
	public List<Sha256Hash> getApproverBlockHashes(Sha256Hash blockhash, BlockStoreInterface store)
			throws BlockStoreException {
		return store.getApproverBlockHashes(blockhash);
	}

	@CacheEvict(value = "approverHashes", allEntries = true)
	public void evictApproverHashes() {
	}

}
