/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.server.service.base;

import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.PriorityQueue;
import java.util.Queue;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;

import jakarta.annotation.Nullable;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.ContractEventRecord;
import net.bigtai.core.DataClassName;
import net.bigtai.core.PQKey;
import net.bigtai.core.MemoInfo;
import net.bigtai.core.MultiSignAddress;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.PermissionDomainname;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Token;
import net.bigtai.core.TokenInfo;
import net.bigtai.core.Tokensums;
import net.bigtai.core.TokensumsMap;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UserData;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.UTXOProviderException;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.response.GetBlockListResponse;
import net.bigtai.response.PermissionedAddressesResponse;
import net.bigtai.script.Script;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry;
import net.bigtai.server.service.base.handler.BlockTypeHandlerRegistrations;
import net.bigtai.store.BlockStoreInterface;

public abstract class ServiceBase {

	private static final org.slf4j.Logger logger = org.slf4j.LoggerFactory.getLogger(ServiceBase.class);
	protected ServerConfiguration serverConfiguration;
	protected NetworkParameters networkParameters;
	protected CacheBlockService cacheBlockService;
	protected ObjectMapper jsonmapper;
	/**
	 * Per-{@link net.bigtai.core.BlockType} strategy handlers. Layer modules
	 * register handlers here so the per-type validation/confirmation arms can be
	 * extracted out of the base class. Null until a subclass calls
	 * {@link #handlerRegistry()}. See LAYERING-PLAN.md.
	 */
	private BlockTypeHandlerRegistry blockTypeHandlerRegistry;

	/**
	 * Register a handler factory globally for every chain (legacy/test
	 * convenience). Layer runtime configurations should use
	 * {@link #registerGlobalHandler(NetworkParameters, BlockType, Supplier)} so
	 * their registration is scoped to the layer that owns it.
	 */
	public static void registerGlobalHandler(BlockType type, Supplier<net.bigtai.server.service.base.handler.BlockTypeHandler> supplier) {
		BlockTypeHandlerRegistrations.register(type, supplier);
	}

	/**
	 * Register a handler factory for the layer/chain described by
	 * {@code scopeParameters}. Registration is idempotent per handler class and
	 * block type; a service resolves handlers from the registration matching its
	 * own parameters first, then its chain id, and only then an unscoped
	 * registration.
	 */
	public static void registerGlobalHandler(NetworkParameters scopeParameters, BlockType type,
			Supplier<net.bigtai.server.service.base.handler.BlockTypeHandler> supplier) {
		BlockTypeHandlerRegistrations.register(scopeParameters, type, supplier);
	}

	/**
	 * Register a handler factory for an explicit context/owner (for example one
	 * Spring {@code ApplicationContext}). Owned registrations are isolated even
	 * when two contexts share a chain id or the same {@code NetworkParameters}
	 * bean; use a context-owned registry for runtime services when possible.
	 */
	public static void registerGlobalHandler(Object owner, NetworkParameters scopeParameters, BlockType type,
			Supplier<net.bigtai.server.service.base.handler.BlockTypeHandler> supplier) {
		BlockTypeHandlerRegistrations.register(owner, scopeParameters, type, supplier);
	}

	protected abstract void connectTypeSpecificUTXOs(Block block, BlockStoreInterface blockStore)
			throws BlockStoreException, VerificationException;

	/**
	 * Branch-anchored connect hook. A caller that knows the branch being
	 * connected (for example confirmation's lazy repair) passes its anchor;
	 * {@code null} lets the connect service resolve the block's DAG branch.
	 * Subclasses that only override the two-argument hook keep working through
	 * this default delegation.
	 */
	protected void connectTypeSpecificUTXOs(Block block, BlockStoreInterface blockStore,
			@Nullable Sha256Hash branchAnchor) throws BlockStoreException, VerificationException {
		connectTypeSpecificUTXOs(block, blockStore);
	}

	protected abstract void connectUTXOs(Block block, BlockStoreInterface blockStore) throws BlockStoreException;

	protected abstract void connectUTXOs(Block block, List<Transaction> transactions, BlockStoreInterface blockStore)
			throws BlockStoreException;

	protected abstract void calculateBlockOrderMatchingResult(Block block, BlockStoreInterface blockStore)
			throws BlockStoreException;

	public NetworkParameters getNetworkParameters() {
		return networkParameters;
	}

	public CacheBlockService getCacheBlockService() {
		return cacheBlockService;
	}

	/** A fresh connect/confirmation helper sharing this service's configuration. */
	public ServiceBaseConnect newServiceBaseConnect() {
		return new ServiceBaseConnect(serverConfiguration, networkParameters, cacheBlockService, jsonmapper,
				handlerRegistry());
	}

	/** A fresh checker sharing this service's configuration and handler registry. */
	public ServiceBaseCheck newServiceBaseCheck() {
		return new ServiceBaseCheck(serverConfiguration, networkParameters, cacheBlockService, jsonmapper,
				handlerRegistry());
	}

	/** Exposes the protected virtual-UTXO connect hook to chain-module extensions. */
	public void connectVirtualUTXOs(Block block, List<Transaction> transactions, BlockStoreInterface store)
			throws BlockStoreException {
		connectUTXOs(block, transactions, store);
	}

	public ServiceBase(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper) {
		this(serverConfiguration, networkParameters, cacheBlockService, jsonmapper, null);
	}

	/**
	 * @param sharedHandlerRegistry when non-null, this service shares the
	 *            caller's effective handler registry instead of building a new
	 *            one. Used by {@link #newServiceBaseConnect()} and
	 *            {@link #newServiceBaseCheck()} so validation, confirmation and
	 *            connect select exactly the same handler (including
	 *            per-instance test handlers).
	 */
	protected ServiceBase(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper,
			@Nullable BlockTypeHandlerRegistry sharedHandlerRegistry) {
		this(serverConfiguration, networkParameters, cacheBlockService, jsonmapper, sharedHandlerRegistry, null);
	}

	/**
	 * @param handlerOwner when no shared registry is supplied, populate this
	 *            instance's registry only from registrations owned by this
	 *            context token (null keeps the legacy parameter/chain scoping).
	 */
	protected ServiceBase(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper,
			@Nullable BlockTypeHandlerRegistry sharedHandlerRegistry, @Nullable Object handlerOwner) {
		super();
		this.serverConfiguration = serverConfiguration;
		this.networkParameters = networkParameters;
		this.cacheBlockService = cacheBlockService;
		this.jsonmapper = jsonmapper;
		if (sharedHandlerRegistry != null) {
			this.blockTypeHandlerRegistry = sharedHandlerRegistry;
		} else {
			BlockTypeHandlerRegistrations.populate(handlerRegistry(), networkParameters, handlerOwner);
		}
	}

	/**
	 * Idempotently connect both the generic UTXO index and the type-specific
	 * handler state for {@code block}.
	 */
	public void ensureConnected(Block block, BlockStoreInterface blockStore) throws BlockStoreException {
		ensureConnected(block, blockStore, null);
	}

	/**
	 * Idempotently connect generic UTXOs and type-specific state on the branch
	 * ending at {@code branchAnchor}. A non-null anchor is used by confirm-time
	 * repair so derived type state (order rows) matches the confirming branch.
	 */
	public void ensureConnected(Block block, BlockStoreInterface blockStore, @Nullable Sha256Hash branchAnchor)
			throws BlockStoreException {
		connectUTXOs(block, blockStore);
		connectTypeSpecificUTXOs(block, blockStore, branchAnchor);
	}

	/**
	 * Lazily creates and returns the {@link BlockTypeHandlerRegistry} for this
	 * service instance. Layer modules register their handlers here; the base
	 * validation/confirmation switches consult it via
	 * {@link #handlerFor(net.bigtai.core.BlockType)} and delegate when a
	 * handler is present.
	 */
	public BlockTypeHandlerRegistry handlerRegistry() {
		if (blockTypeHandlerRegistry == null) {
			blockTypeHandlerRegistry = new BlockTypeHandlerRegistry();
		}
		return blockTypeHandlerRegistry;
	}

	/** Convenience lookup used by the dispatch switches. */
	public java.util.Optional<net.bigtai.server.service.base.handler.BlockTypeHandler> handlerFor(
			net.bigtai.core.BlockType type) {
		return blockTypeHandlerRegistry == null
				? java.util.Optional.empty()
				: blockTypeHandlerRegistry.get(type);
	}

	/**
	 * get domainname token multi sign address
	 *
	 */
	public List<MultiSignAddress> queryDomainnameTokenMultiSignAddresses(Sha256Hash domainNameBlockHash,
			BlockStoreInterface store) throws BlockStoreException {
		if (domainNameBlockHash.equals(UtilGeneseBlock.createGenesis(networkParameters ).getHash())) {
			List<MultiSignAddress> multiSignAddresses = new ArrayList<>();
			for (PermissionDomainname permissionDomainname : networkParameters.getPermissionDomainnameList()) {
				PQKey ecKey = permissionDomainname.getOutKey();
				multiSignAddresses.add(new MultiSignAddress("", "", ecKey.getPublicKeyAsHex()));
			}
			return multiSignAddresses;
		} else {
			Token token = store.queryDomainnameToken(domainNameBlockHash);
			if (token == null)
				throw new BlockStoreException("token not found");

			final String tokenid = token.getTokenid();
			return store.getMultiSignAddressListByTokenidAndBlockHashHex(tokenid, token.getBlockHash());
		}
	}

	/*
	 * return List<BlockWrap> from the Hash List
	 */
	public List<BlockWrap> getAllBlocksFromHash(Set<Sha256Hash> allBlockHashes, BlockStoreInterface store)
			throws BlockStoreException {
		List<BlockWrap> result = new ArrayList<>();
		for (Sha256Hash pred : allBlockHashes)
			result.add(newServiceBaseConnect()
					.getBlockWrap(pred, store));
		return result;
	}

	public Set<Sha256Hash> getPredecessors(Block block) {
		Set<Sha256Hash> predecessors = new HashSet<>();
		predecessors.add(block.getPrevBlockHash());
		predecessors.add(block.getPrevBranchBlockHash());
		return predecessors;
	}

	public Set<Sha256Hash> getPredecessorsAndReferenced(Block block) {
		Set<Sha256Hash> all = getPredecessors(block);
		return all;
	}

	/**
	 * Returns all required blocks for this block, all inputs block, previous block
	 * and referenced blocks
	 */
	public Set<Sha256Hash> getAllRequiredBlockHashes(Block block) {
		return getAllRequiredBlockHashes(block, true);
	}

	public Set<Sha256Hash> getAllRequiredBlockHashes(Block block, boolean withReferenced) {
		Set<Sha256Hash> allrequireds = new HashSet<>();
		// All used transaction outputs
		final List<Transaction> transactions = block.getTransactions();

		for (final Transaction tx : transactions) {
			if (!tx.isCoinBase()) {
				for (int index = 0; index < tx.getInputs().size(); index++) {
					TransactionInput in = tx.getInputs().get(index);
					allrequireds.add(in.getOutpoint().getBlockHash());
				}
			}
		}
		switch (block.getBlockType()) {
		case BLOCKTYPE_CROSSTANGLE, BLOCKTYPE_FILE, BLOCKTYPE_GOVERNANCE, BLOCKTYPE_INITIAL, BLOCKTYPE_TRANSFER,
				BLOCKTYPE_USERDATA, BLOCKTYPE_STAKE, BLOCKTYPE_SLASHING, BLOCKTYPE_EXIT:
			break;
		case BLOCKTYPE_BEACON:
			RewardInfo rewardInfo = new RewardInfo().parseChecked(transactions.get(0).getData());
			allrequireds.add(rewardInfo.getPrevRewardHash());
			if (withReferenced)
				allrequireds.addAll(rewardInfo.getBlocks());
			break;
		case BLOCKTYPE_TOKEN_CREATION:
			TokenInfo currentToken = new TokenInfo().parseChecked(transactions.get(0).getData());
			allrequireds.add(Sha256Hash.wrap(currentToken.getToken().getDomainNameBlockHash()));
			if (currentToken.getToken().getPrevblockhash() != null
			        && !Sha256Hash.ZERO_HASH.equals(currentToken.getToken().getPrevblockhash()))
				allrequireds.add(currentToken.getToken().getPrevblockhash());
			break;
		case BLOCKTYPE_STABLECOIN_POLICY:
			net.bigtai.core.StablecoinPolicy stablecoinPolicy =
					new net.bigtai.core.StablecoinPolicy().parseChecked(transactions.get(0).getData());
			if (stablecoinPolicy.getPreviousPolicyHash() != null) {
				allrequireds.add(stablecoinPolicy.getPreviousPolicyHash());
			}
			if (stablecoinPolicy.getTokenBlockHash() != null) {
				allrequireds.add(stablecoinPolicy.getTokenBlockHash());
			}
			break;
		default:
			// L1-only block types have no core-level referenced blocks.
			break;
		}

		return allrequireds;
	}

	public Set<BlockWrap> getReferrencedBlockWrap(Block block, BlockStoreInterface store) throws BlockStoreException {
		Set<BlockWrap> wraps = new HashSet<>();
		for (Sha256Hash hash : getReferencedBlockHashes(block)) {
			wraps.add(getBlockWrap(hash, store));
		}
		return wraps;
	}

	/*
	 * return the chained referenced blocks,
	 */
	public Set<Sha256Hash> getReferencedBlockHashes(Block block) {
		Set<Sha256Hash> allRefs = new HashSet<>();
		final List<Transaction> transactions = block.getTransactions();
		switch (block.getBlockType()) {
		case BLOCKTYPE_BEACON:
			RewardInfo rewardInfo = new RewardInfo().parseChecked(transactions.get(0).getData());
			allRefs.addAll(rewardInfo.getBlocks());
			break;
		default:
			break;
		}

		return allRefs;
	}

	public Block getBlock(Sha256Hash blockhash, BlockStoreInterface store) throws BlockStoreException {

		// Parsed-instance cache: batch blocks are multi-MB zipped payloads;
		// beacon-connect re-reads the same hashes several times per cycle and
		// re-decompression dominated it. Shared/read-only by convention (same
		// contract as ServiceBaseConfirmation.cacheParsedBlock).
		Block cached = ServiceBaseConfirmation.getCachedParsedBlock(blockhash);
		if (cached != null) {
			return cached;
		}

		byte[] re = cacheBlockService.getBlock(blockhash, store);
		if (re == null)
			return null;
		try {
			Block block = networkParameters.getDefaultSerializer()
					.makeZippedBlockStream(new ByteArrayInputStream(re));
			ServiceBaseConfirmation.cacheParsedBlock(block);
			return block;
		} catch (Exception e) {

			throw new BlockStoreException(e);
		}
	}

	public BlockWrap getBlockWrap(Sha256Hash blockhash, BlockStoreInterface store) throws BlockStoreException {
		try {
			Block block = getBlock(blockhash, store);
			if (block == null)
				return null;
			byte[] be = cacheBlockService.getBlockEvaluation(blockhash, store);
			BlockEvaluation v = BlockEvaluation.buildInitial(block);
			if (be != null)
				v = jsonmapper.readValue(be, BlockEvaluation.class);
			if (v == null)
				v = BlockEvaluation.buildInitial(block);

			return new BlockWrap(block, v, networkParameters);
		} catch (Exception e) {
			throw new BlockStoreException(e);
		}
	}

	public BlockWrap initBlockWrap(Block block ) throws BlockStoreException {

		return new BlockWrap(block, BlockEvaluation.buildInitial(block), networkParameters);

	}

	public RewardInfo getRewardInfo(Block block) {
		return new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
	}

	public Sha256Hash getExecutionPrev(Block block) {
		return switch (block.getBlockType()) {
		case BLOCKTYPE_BEACON ->
			new RewardInfo().parseChecked(block.getTransactions().get(0).getData()).getPrevRewardHash();
		default -> throw new RuntimeException("Wrong block.getBlockType()");
		};
	}

	public List<Sha256Hash> getEntryPointCandidates(long currChainLength, BlockStoreInterface store)
			throws BlockStoreException {
		long minChainLength = Math.max(0, currChainLength - NetworkParameters.CHAINLENGTH_CUTOFF);
		return getBlocksInChainlengthInterval(minChainLength, currChainLength, store);
	}

	public List<Sha256Hash> getBlocksInChainlengthInterval(long minChainLength, long currChainLength,
			BlockStoreInterface store) throws BlockStoreException {
		return store.getBlocksInChainlengthInterval(minChainLength, currChainLength);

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

	public long getRewardMaxHeight() {
		return Long.MAX_VALUE;
	}

	/**
	 * The reward-chain cutoff height below which a referenced block would already
	 * have been rewarded: walks the confirmed reward chain back from
	 * {@code prevRewardHash} to the genesis floor. Returns {@code -1} when a
	 * predecessor block is not (yet) in the store — the cutoff cannot be
	 * determined, and callers MUST defer rather than reject (a lagging node must
	 * never permanently reject a valid beacon; previously a missing predecessor
	 * NPE'd here and hard-failed the whole confirmation pipeline). Genesis is
	 * checked BEFORE parsing, so the genesis coinbase is never misread as a
	 * RewardInfo (which yielded a garbage prevRewardHash and a downstream NPE).
	 */
	public long getRewardCutoffHeight(Sha256Hash prevRewardHash, BlockStoreInterface store) throws BlockStoreException {
		// The genesis floor is taken from the STORE (the reward block at
		// chainlength 0), not from UtilGeneseBlock.createGenesis(networkParameters):
		// the latter reconstructs the genesis from process-local config (the
		// genesis CSV), which can DIFFER between the API server and a shared-DB
		// process — a mismatched genesis hash then makes the walk NPE on
		// the coinbase parse. The stored genesis is identical on every process
		// sharing the DB.
		TXReward genesisReward = store.getRewardConfirmedAtHeight(0);
		Sha256Hash genesisHash = genesisReward != null ? genesisReward.getBlockHash()
				: UtilGeneseBlock.createGenesis(networkParameters).getHash();
		Sha256Hash currPrevRewardHash = prevRewardHash;
		for (int i = 0; i < NetworkParameters.CHAINLENGTH_CUTOFF; i++) {
			if (currPrevRewardHash.equals(genesisHash)) {
				return 0;
			}
			Block currRewardBlock = getBlock(currPrevRewardHash, store);
			if (currRewardBlock == null) {
				// Predecessor not synced yet — cutoff undeterminable. Defer.
				return -1;
			}
			// Any INITIAL block is a chain root: the local genesis, or a FOREIGN
			// chain's genesis referenced as the reward parent by cross-chain
			// anchoring (the first SOCIAL beacon's prevRewardHash is the L0
			// genesis). The walk terminates here — parsing a coinbase as a
			// RewardInfo returned null/zero, the next lookup missed and the
			// sentinel -1 deferred the beacon forever, so a cold start could
			// never replay past chainlength 1 (2026-09-28 social wedge; a
			// long-running node never re-validates genesis-era beacons).
			if (currRewardBlock.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
				return 0;
			}
			RewardInfo currRewardInfo = new RewardInfo()
					.parseChecked(currRewardBlock.getTransactions().get(0).getData());
			currPrevRewardHash = currRewardInfo.getPrevRewardHash();
		}
		Block tail = getBlock(currPrevRewardHash, store);
		// C2: -1 is reserved for "predecessor missing, defer". A stored block's
		// height is clamped at the genesis floor so a (legacy) negative height
		// can never be mistaken for the missing sentinel.
		return tail != null ? Math.max(0L, tail.getHeight()) : -1;
	}

	public SolidityState getMinPredecessorSolidity(Block block, List<BlockWrap> allPredecessors,
			BlockStoreInterface store, boolean predecessorsSolid) throws BlockStoreException {

		for (BlockWrap predecessor : allPredecessors) {
			if (predecessor.getBlockEvaluation().getSolid() == 2) {
			} else if (predecessor.getBlockEvaluation().getSolid() == 1 && predecessorsSolid) {
				SolidityState solidityState = SolidityState.getSuccessState();
				newServiceBaseConnect()
						.solidifyBlock(predecessor.getBlock(), solidityState, true, store);
				// missingCalculation =
				// SolidityState.fromMissingCalculation(predecessor.getBlockHash());

			} else {
				// TODO check logger.warn("predecessor.getBlockEvaluation().getSolid() = "
				// + predecessor.getBlockEvaluation().getSolid() + " " + block.toString());
				// throw new RuntimeException("not implemented");
			}
		}

		return SolidityState.getSuccessState();

	}

	public Set<Sha256Hash> getHashSet(Set<BlockWrap> alist) {
		Set<Sha256Hash> hashs = new HashSet<>();
		for (BlockWrap o : alist) {
			hashs.add(o.getBlockHash());
		}
		return hashs;
	}

	protected void synchronizationUserData(Sha256Hash blockhash, DataClassName dataClassName, byte[] data,
			String pubKey, long blocktype, BlockStoreInterface blockStore) throws BlockStoreException {
		UserData userData = blockStore.queryUserDataWithPubKeyAndDataclassname(dataClassName.name(), pubKey);
		if (userData == null) {
			userData = new UserData();
			userData.setBlockhash(blockhash);
			userData.setData(data);
			userData.setDataclassname(dataClassName.name());
			userData.setPubKey(pubKey);
			userData.setBlocktype(blocktype);
			blockStore.insertUserData(userData);
			return;
		}
		userData.setBlockhash(blockhash);
		userData.setData(data);
		blockStore.updateUserData(userData);
	}

	public PermissionedAddressesResponse queryDomainnameTokenPermissionedAddresses(String domainNameBlockHash,
			BlockStoreInterface store) throws BlockStoreException {
		if (domainNameBlockHash.equals(UtilGeneseBlock.createGenesis(networkParameters ).getHashAsString())) {
			List<MultiSignAddress> multiSignAddresses = new ArrayList<>();
			for (PermissionDomainname permissionDomainname : networkParameters.getPermissionDomainnameList()) {
				PQKey ecKey = permissionDomainname.getOutKey();
				multiSignAddresses.add(new MultiSignAddress("", "", ecKey.getPublicKeyAsHex()));
			}
			return (PermissionedAddressesResponse) PermissionedAddressesResponse.create("", false, multiSignAddresses);
		} else {
			Token token = store.getTokenByBlockHash(Sha256Hash.wrap(domainNameBlockHash));
			final String domainName = token.getTokenname();

			List<MultiSignAddress> multiSignAddresses = this
					.queryDomainnameTokenMultiSignAddresses(token.getBlockHash(), store);

			return (PermissionedAddressesResponse) PermissionedAddressesResponse.create(domainName, false,
					multiSignAddresses);
		}
	}

	protected String fromAddress(final Transaction tx, boolean isCoinBase) {
		String fromAddress = "";
		if (!isCoinBase) {
			for (TransactionInput t : tx.getInputs()) {
				try {
					TransactionOutput connectedOutput = t.getConnectedOutput();
					if (connectedOutput == null)
						return "";
					if (connectedOutput.getScriptPubKey().isSentToAddress()) {
						fromAddress = t.getFromAddress().toBase58();
					} else {
						fromAddress =   Address.fromHash160(networkParameters,
								Utils.sha256hash160(connectedOutput.getScriptPubKey().getPubKey())).toBase58();

					}

					if (!fromAddress.isEmpty())
						return fromAddress;
				} catch (Exception e) {
					// No address found.
				}
			}
			return fromAddress;
		}
		return fromAddress;
	}

	// generateVirtualMiningRewardTX removed — epoch-based rewards via EpochRewardService

	// For each height, throw away anything below the 99-percentile
	// in terms of reduced weight
	private long calculateHeightRewards(Set<BlockWrap> currentHeightBlocks,
			Map<BlockWrap, Set<Sha256Hash>> snapshotWeights, Map<Address, Long> finalRewardCount,
			long totalRewardCount) {
		long heightRewardCount = (long) Math.ceil(0.95d * currentHeightBlocks.size());
		totalRewardCount += heightRewardCount;

		long rewarded = 0;
		for (BlockWrap rewardedBlock : currentHeightBlocks.stream()
				.sorted(Comparator.comparingLong(b -> snapshotWeights.get(b).size()).reversed()).toList()) {
			if (rewarded >= heightRewardCount)
				break;

			if (!finalRewardCount.containsKey(null))
				finalRewardCount.put(Address.fromBase58(networkParameters, "mjWvzPZz4YJtWqb7ux7cdgq5G7rzkg3bXG"), 1L);
			else
				finalRewardCount.put(Address.fromBase58(networkParameters, "mjWvzPZz4YJtWqb7ux7cdgq5G7rzkg3bXG"), finalRewardCount.get(Address.fromBase58(networkParameters, "mjWvzPZz4YJtWqb7ux7cdgq5G7rzkg3bXG")) + 1);
			rewarded++;
		}
		return totalRewardCount;
	}

	protected void solidifyReward(Block block, BlockStoreInterface blockStore) throws BlockStoreException {

		RewardInfo rewardInfo = new RewardInfo().parseChecked(block.getTransactions().get(0).getData());
		Sha256Hash prevRewardHash = rewardInfo.getPrevRewardHash();

		// C-2: chainlength is parent + 1, proved by the parent's row. Do not
		// guess when the parent is not materialised yet, and never let the
		// block's own claim override the chain (the old raise-to-embedded repair
		// did that and let a beacon displace the winning chain).
		long parentChainLength = blockStore.getRewardChainLength(prevRewardHash);
		if (parentChainLength < 0) {
			logger.debug("solidifyReward deferred for {}: reward parent row {} is missing",
					block.getHash(), prevRewardHash);
			return;
		}
		long currChainLength = parentChainLength + 1;
		long stored = blockStore.getRewardChainLength(block.getHash());
		if (stored < 0) {
			blockStore.insertReward(block.getHash(), prevRewardHash, currChainLength);
		} else if (stored != currChainLength) {
			// The parent row PROVES the value; correct a row collapsed by an
			// earlier out-of-order solidify. Inserts are ON CONFLICT DO NOTHING,
			// so without this correction the stale low row would stick.
			blockStore.updateRewardChainlength(block.getHash(), currChainLength);
			logger.info("solidifyReward: corrected reward row for {}: stored cl={} -> cl={}",
					block.getHash(), stored, currChainLength);
		}

	}

	protected void insertVirtualUTXOs(Block block, Transaction virtualTx, BlockStoreInterface blockStore) {
		try {
			ArrayList<Transaction> txs = new ArrayList<>();
			txs.add(virtualTx);
			connectUTXOs(block, txs, blockStore);
		} catch (BlockStoreException e) {
			// Expected after reorgs, but log at debug so genuine double-connect
			// errors stay traceable instead of being silently dropped.
			logger.debug("Skipped re-connecting virtual UTXO for block " + block.getHash() + ": " + e.getMessage(), e);
		}
	}

	public void solidifyBlock(Block block, SolidityState solidityState, boolean setChainlengthSuccess,
			BlockStoreInterface blockStore) throws BlockStoreException {
		switch (solidityState.getState()) {
		case MissingCalculation:
			blockStore.updateBlockEvaluationSolid(block.getHash(), 1);
			// Connect the block's own transaction outputs even when
			// calculation metadata is missing. A block's outputs do NOT depend
			// on input/predecessor availability — they are derived solely from
			// the block's own transactions — so they can always be indexed here.
			// Omitting connectUTXOs let a TRANSFER block solidified as
			// MissingCalculation (input UTXO not yet spendable when first
			// received) confirm WITHOUT its change/output rows: the confirming
			// beacon never re-runs connectUTXOs, so those outputs were
			// permanently invisible to getOpenTransactionOutputs (the token
			// payment change in RemoteTokenIT.testCreateAndPayToken). Idempotent
			// against the later Success re-solidify: outputs are keyed by
			// (hash, outputindex, blockhash) and already-indexed outpoints are
			// skipped on the way in, so the second connect adds no phantom copies.
			connectUTXOs(block, blockStore);
			// Connect type-specific data (orders, tokens) even when
			// calculation metadata is missing. The block content is valid —
			// only difficulty/PoW data is absent.
			connectTypeSpecificUTXOs(block, blockStore);
			if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
				// C1: a beacon whose proposer this node cannot prove is the
				// elected one stays retryable but NEVER gets a reward-chain row.
				// The row is exactly what makes it a GHOST child and lets a
				// non-elected staker become the mesh's head.
				if (solidityState.isBeaconProposerProven()) {
					solidifyReward(block, blockStore);
				} else {
					logger.debug("solidifyBlock: deferring reward row for beacon {} — proposer not proven",
							block.getHash());
				}
				// Fall through to the eviction below. Returning here left the
				// cached "MissingCalculation" (solid=1) evaluation in place after
				// the DB row was promoted to solid=2, so every child beacon kept
				// deferring on a dependency the store already held (observed on
				// the read-only L0 observer: the replay froze until restart).
				break;
			}
			break;
		case MissingPredecessor:
			if (block.getBlockType() == BlockType.BLOCKTYPE_INITIAL
					&& getBlockWrap(block.getHash(), blockStore).getBlockEvaluation().getSolid() > 0) {
				throw new RuntimeException("Should not happen");
			}
			blockStore.updateBlockEvaluationSolid(block.getHash(), 0);
			break;
		case Success:
			// If already set, nothing to do here... (read only the small
			// evaluation row — avoids re-reading + decompressing the whole block)
			BlockEvaluation storedEval = blockStore.getBlockEvaluationsByhashs(block.getHash());
			// P5: this copy VALIDATED but the stored copy was marked INVALID. The
			// block hash does not commit memo/dataSignature/PQ bundles, so a relay
			// can flip them and keep the hash; the first stored copy must not be
			// permanent. Only the solid < 0 case pays the write — the normal
			// first-solidify path does not.
			if (storedEval != null && storedEval.getSolid() < 0) {
				blockStore.replaceStoredBlockBytes(block);
				// The cached block is the old (invalid) copy; drop it so readers
				// see the bytes that were just validated.
				if (cacheBlockService != null) {
					cacheBlockService.evictBlock(block, blockStore);
				}
			}
			if (storedEval != null && storedEval.getSolid() == 2) {
				// EXCEPT when a solid beacon's reward row went missing behind
				// our back (row archival / pruning while the bytes survived):
				// the short-circuit would leave it permanently invisible to
				// GHOST/fork choice, which walk the txreward chain only.
				// Re-delivery of the archived beacon must rebuild the row.
				if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON
						&& blockStore.getRewardChainLength(block.getHash()) < 0) {
					solidifyReward(block, blockStore);
				}
				// A stateful handler re-runs BOTH idempotent connect halves on
				// re-delivery so missing generic output rows and missing type
				// rows (tokens, orders, contract events) are repaired from the
				// block bytes; handlers with no connect state stay cheap.
				if (repairConnectOnReconnect(block)) {
					connectUTXOs(block, blockStore);
					connectTypeSpecificUTXOs(block, blockStore);
				}
				return;
			}
			connectUTXOs(block, blockStore);
			connectTypeSpecificUTXOs(block, blockStore);
			calculateBlockOrderMatchingResult(block, blockStore);

			if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON && !setChainlengthSuccess) {
				// If we don't want to set the chainlength success, initialize as
				// missing calc
				blockStore.updateBlockEvaluationSolid(block.getHash(), 1);
			} else {
				// normal update
				blockStore.updateBlockEvaluationSolid(block.getHash(), 2);
			}
			if (block.getBlockType() == BlockType.BLOCKTYPE_BEACON) {
				solidifyReward(block, blockStore);
				// Evict after promotion: see the MissingCalculation case above.
				break;
			}

			break;
		case Invalid:
			if (block != null)
				blockStore.updateBlockEvaluationSolid(block.getHash(), -1);
			break;
		}
		if (block != null)
			cacheBlockService.evictBlockEvaluation(block.getHash());
	}

	/** True when the registered handler for this block type opts into connect repair. */
	private boolean repairConnectOnReconnect(Block block) {
		if (block == null) {
			return false;
		}
		net.bigtai.server.service.base.handler.BlockTypeHandler handler =
				blockTypeHandlerRegistry == null ? null
						: blockTypeHandlerRegistry.get(block.getBlockType()).orElse(null);
		if (handler != null) {
			return handler.repairConnectOnReconnect();
		}
		// No registered handler: repair still runs (and fails closed) for a
		// protocol block type whose connect state is required.
		return ServiceBaseConnect.connectStateRequiredFor(null, block.getBlockType());
	}

	/**
	 * Bounded-work parallel variant. pos.parallelSolidify (default true) +
	 * a non-null {@code storeSupplier} enable it; each candidate block is
	 * EVALUATED read-only on its own short-lived connection, then decisions
	 * are applied sequentially on the caller's transactional store in the
	 * original height order. This keeps confirm-connect cycles fixed-cost at
	 * backlog depth instead of O(backlog) sequential verification.
	 */
	/**
	 * A copy of {@code source} carrying only {@code blocks} as referenced
	 * blocks. Used so solidification and solidity checks touch only references
	 * the shared verdict actually accepted/selected, never declared-but-deferred
	 * or vetoed references.
	 */
	public static RewardInfo rewardInfoWithBlocks(RewardInfo source,
			java.util.Collection<Sha256Hash> blocks) {
		java.util.Set<Sha256Hash> selected = new java.util.LinkedHashSet<>();
		if (blocks != null) {
			for (Sha256Hash hash : blocks) {
				if (hash != null) {
					selected.add(hash);
				}
			}
		}
		RewardInfo copy = new RewardInfo(source.getPrevRewardHash(), selected,
				source.getChainlength());
		copy.setOrdermatchingResult(source.getOrdermatchingResult());
		copy.setContractResult(source.getContractResult());
		return copy;
	}

	public void solidifyBlocks(RewardInfo currRewardInfo, BlockStoreInterface store) throws BlockStoreException {
		solidifyBlocks(currRewardInfo, store, null);
	}

	public void solidifyBlocks(RewardInfo currRewardInfo, BlockStoreInterface store,
			java.util.function.Supplier<BlockStoreInterface> storeSupplier) throws BlockStoreException {
		Comparator<Block> comparator = Comparator.comparingLong(Block::getHeight).thenComparing(Block::getHash);
		TreeSet<Block> referencedBlocks = new TreeSet<>(comparator);
		for (Sha256Hash hash : currRewardInfo.getBlocks()) {
			Block block = getBlock(hash, store);
			if (block != null)
				referencedBlocks.add(block);
		}
		boolean parallel = Boolean.parseBoolean(System.getProperty("pos.parallelSolidify", "true"))
				&& storeSupplier != null && referencedBlocks.size() > 1
				&& !Boolean.parseBoolean(System.getProperty("pos.solidifyParallelDisable", "false"));

		if (!parallel) {
			for (Block block : referencedBlocks) {
				solidifyWaiting(block, store);
			}
			return;
		}

		int threads = Math.min(Integer.getInteger("pos.solidifyParallelism",
				Runtime.getRuntime().availableProcessors() / 2), referencedBlocks.size());
		ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, threads));
		try {
			Map<Block, SolidityState> decided = new HashMap<>();
			List<java.util.concurrent.CompletableFuture<Void>> futures = new ArrayList<>();
			for (Block b0 : referencedBlocks) {
				futures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
					BlockStoreInterface s0 = null;
					try {
						s0 = storeSupplier.get();
						SolidityState st = evaluateSolidityForParallel(b0, s0);
						synchronized (decided) {
							decided.put(b0, st);
						}
					} catch (Exception ex) {
						synchronized (decided) {
							decided.put(b0, null); // marker: fall back sequentially
						}
					} finally {
						if (s0 != null) try { s0.close(); } catch (Exception ignore) {}
					}
				}, pool));
			}
			java.util.concurrent.CompletableFuture.allOf(
					futures.toArray(new java.util.concurrent.CompletableFuture[0])).join();

			for (Block b : referencedBlocks) {
				SolidityState st = decided.getOrDefault(b, null);
				if (st == null) { solidifyWaiting(b, store); continue; }
				if (SolidityState.State.MissingPredecessor.equals(st.getState())) {
					// PARITY GUARD: parallel readers cannot see writes still
					// pending in this connect's open batch transaction —
					// re-resolve on the MAIN store exactly as legacy did.
					Block prev = store.get(b.getPrevBlockHash());
					Block prevBranch = store.get(b.getPrevBranchBlockHash());
					if (prev != null && prevBranch != null && allInputsExist(b, store)) {
						// P4 fix: MissingPredecessor is decided BEFORE the
						// conservation and signature checks, so forcing Success
						// here declared an unvalidated block valid. Re-run the real
						// check on the main store, as the sequential path does; a
						// block whose input is created earlier in the same batch is
						// then validated instead of assumed.
						st = newServiceBaseCheck().checkSolidity(b, false, store, false);
					}
				}
				solidifyBlock(b, st, false, store);
			}
		} finally {
			pool.shutdownNow();
		}
	}

	/** READ-ONLY evaluation for the parallel phase: returns the final state
	 *  that legacy solidifyWaiting would hand to solidifyBlock. */
	private SolidityState evaluateSolidityForParallel(Block block, BlockStoreInterface s)
			throws BlockStoreException {
		// M1 (2026-12-04 review): never short-circuit on this node's
		// isTxValidated flag. The flag survives a reorg reset, so a block whose
		// inputs moved to another branch could be declared Success without a
		// real check. Always re-run checkSolidity.
		SolidityState st = newServiceBaseCheck().checkSolidity(block, false, s, false);
		if (SolidityState.State.MissingPredecessor.equals(st.getState())
				&& s.get(block.getPrevBlockHash()) != null
				&& s.get(block.getPrevBranchBlockHash()) != null
				&& allInputsExist(block, s)) {
			// P4 parity: the block must be re-checked on the MAIN
			// (transactional) store, which may see a predecessor written earlier
			// in this batch. Returning Success here would bypass that re-check
			// entirely — this evaluator runs before the main-thread branch that
			// calls checkSolidity.
			return st;
		}
		return st;
	}

	public void solidifyBlocksLegacy(RewardInfo currRewardInfo, BlockStoreInterface store) throws BlockStoreException {
		for (Block block : referencedSorted(currRewardInfo, store)) {
			solidifyWaiting(block, store);
		}
	}

	private TreeSet<Block> referencedSorted(RewardInfo currRewardInfo, BlockStoreInterface store) throws BlockStoreException {
		Comparator<Block> comparator = Comparator.comparingLong(Block::getHeight).thenComparing(Block::getHash);
		TreeSet<Block> referencedBlocks = new TreeSet<>(comparator);
		for (Sha256Hash hash : currRewardInfo.getBlocks()) {
			Block block = getBlock(hash, store);
			if (block != null)
				referencedBlocks.add(block);
		}
		return referencedBlocks;
	}

	/** Overridable so a test can observe the sequential path's re-check. */
	protected ServiceBaseCheck newSolidityChecker() {
		return newServiceBaseCheck();
	}

	public void solidifyWaiting(Block block, BlockStoreInterface store) throws BlockStoreException {		BlockEvaluation eval = store.getBlockEvaluationsByhashs(block.getHash());
		if (eval != null && eval.getSolid() == 2) {
			return;
		}
		// M6 (2026-12-03 review): do NOT force Success from the local
		// "already validated" flags. The earlier P4 claim that this path
		// re-checks was wrong: a block marked tx-validated at ingest (mempool
		// producer shortcut) could be solidified without the type-specific /
		// conflict rules ever running again. Always re-run checkSolidity on the
		// sequential path too.
		SolidityState solidityState = newSolidityChecker().checkSolidity(block, false, store, false);
		if (SolidityState.State.MissingPredecessor.equals(solidityState.getState())) {
			// R2: only force-solid when the missing dependency is a PREDECESSOR
			// BLOCK that has since arrived. A MissingPredecessor caused by a
			// NON-EXISTENT input UTXO must NOT be force-solided: that would
			// bypass the type-specific handler and solidify a block spending
			// phantom outputs (a consensus hole). When the predecessor / UTXO
			// source has arrived, the regular checkSolidity pass below would have
			// returned Success on its own.
			Block prev = store.get(block.getPrevBlockHash());
			Block prevBranch = store.get(block.getPrevBranchBlockHash());
			if (prev != null && prevBranch != null && allInputsExist(block, store)) {
				solidifyBlock(block, SolidityState.getSuccessState(), false, store);
			} else {
				solidifyBlock(block, solidityState, false, store);
			}
		} else {
			solidifyBlock(block, solidityState, false, store);
		}
	}

	/**
	 * True when every non-coinbase input of every transaction in the block
	 * resolves to a stored UTXO.
	 */
	private boolean allInputsExist(Block block, BlockStoreInterface store) throws BlockStoreException {
		for (Transaction tx : block.getTransactions()) {
			if (tx.isCoinBase()) {
				continue;
			}
			for (TransactionInput in : tx.getInputs()) {
				if (store.getTransactionOutput(in.getOutpoint().getBlockHash(),
						in.getOutpoint().getTxHash(), in.getOutpoint().getIndex()) == null) {
					return false;
				}
			}
		}
		return true;
	}

	public boolean getUTXOConfirmed(TransactionOutPoint txout, BlockStoreInterface store) throws BlockStoreException {
		return store.getOutputConfirmation(txout.getBlockHash(), txout.getTxHash(), txout.getIndex());
	}

	public BlockEvaluation getUTXOSpender(TransactionOutPoint txout, BlockStoreInterface store)
			throws BlockStoreException {
		return store.getTransactionOutputSpender(txout.getBlockHash(), txout.getTxHash(), txout.getIndex());
	}

	public long getCurrentMaxHeight(TXReward maxConfirmedReward, BlockStoreInterface store) throws BlockStoreException {
		// TXReward maxConfirmedReward = store.getMaxConfirmedReward();
		if (maxConfirmedReward == null)
			return NetworkParameters.FORWARD_BLOCK_HORIZON;
		return store.get(maxConfirmedReward.getBlockHash()).getHeight() + NetworkParameters.FORWARD_BLOCK_HORIZON;
	}

	public long getCurrentCutoffHeight(TXReward maxConfirmedReward, BlockStoreInterface store)
			throws BlockStoreException {
		// TXReward maxConfirmedReward = store.getMaxConfirmedReward();
		if (maxConfirmedReward == null)
			return 0;
		long chainlength = Math.max(0, maxConfirmedReward.getChainLength() - NetworkParameters.CHAINLENGTH_CUTOFF);
		TXReward confirmedAtHeightReward = store.getRewardConfirmedAtHeight(chainlength);
		if (confirmedAtHeightReward == null) {
			// Diverged/collapsed confirmed chain (e.g. a node that fell behind
			// onto a minority fork and restarted): no confirmed reward exists
			// at the cutoff chainlength. Returning 0 disables staleness
			// pruning for this pass (orphans are still age-pruned) instead of
			// NPE-spinning the sync worker forever — the node must keep
			// syncing its way back. Loud on purpose: this state needs
			// operator attention (see attackvector §26).
			logger.warn(
					"SECURITY/STABILITY: no confirmed reward at cutoff chainlength {} (max confirmed {}); "
							+ "disabling staleness cutoff this pass",
					chainlength,
					maxConfirmedReward.getChainLength());
			return 0;
		}
		return store.get(confirmedAtHeightReward.getBlockHash()).getHeight();
	}

	/**
	 * Get the {@link Script} from the script bytes or return Script of empty byte
	 * array.
	 */
	protected Script getScript(byte[] scriptBytes) {
		try {
			return new Script(scriptBytes);
		} catch (Exception e) {
			return new Script(new byte[0]);
		}
	}

	/**
	 * Get the address from the {@link Script} if it exists otherwise return empty
	 * string "".
	 *
	 * @param script The script.
	 * @return The address.
	 */
	protected String getScriptAddress(@Nullable Script script) {
		String address = "";
		try {
			if (script != null) {
				address = script.getToAddress(networkParameters, true).toString();
			}
		} catch (Exception e) {
		}
		return address;
	}

	public TokensumsMap checkToken(BlockStoreInterface store) throws BlockStoreException, UTXOProviderException {

		TokensumsMap tokensumset = new TokensumsMap();

		Map<String, BigInteger> tokensumsInitial = tokensumInitial(store);
		Set<String> tokenids = tokensumsInitial.keySet();
		for (String tokenid : tokenids) {
			Tokensums tokensums = new Tokensums();
			tokensums.setTokenid(tokenid);
			tokensums.setUtxos(getOutputs(tokenid, store));
			tokensums.setOrders(orders(tokenid, store));
			tokensums.setInitial(tokensumsInitial.get(tokenid));
			tokensums.setContracts(contracts(tokenid, store));
			tokensums.calculate();
			tokensumset.getTokensumsMap().put(tokenid, tokensums);
		}
		return tokensumset;
	}

	private List<OrderRecord> orders(String tokenid, BlockStoreInterface store) throws BlockStoreException {
		// Order tables exist on every layer (the reward pipeline reads them);
		// always query.
		return store.getAllOpenOrdersSorted(null, tokenid);

	}

	private List<ContractEventRecord> contracts(String tokenid, BlockStoreInterface store) throws BlockStoreException {
		// Contract event rows live in the contract-capable store only; the
		// registered L1 contract extension owns that schema.
		net.bigtai.server.service.base.handler.ContractExecutionExtension extension =
				net.bigtai.server.service.base.handler.ContractExecutionExtensionRegistry.get().orElse(null);
		if (extension == null) {
			return new java.util.ArrayList<ContractEventRecord>();
		}
		return extension.openContractEvents(tokenid, store);
	}

	public Map<String, BigInteger> tokensumInitial(BlockStoreInterface store) throws BlockStoreException {

		return store.getTokenAmountMap();
	}

	private List<UTXO> getOutputs(String tokenid, BlockStoreInterface store) throws UTXOProviderException {
		// Must be sorted with the key of
		return store.getOpenAllOutputs(tokenid);
	}

	public void checkExecutionChained(BlockStoreInterface store, Set<BlockWrap> blocks) throws BlockStoreException {
	}

	public boolean checkExists(Set<BlockWrap> allApproved, BlockWrap newBlock) {
		for (BlockWrap b : allApproved) {
			if (b.getBlockHash().equals(newBlock.getBlockHash())) {
				return true;
			}
		}
		return false;
	}

}
