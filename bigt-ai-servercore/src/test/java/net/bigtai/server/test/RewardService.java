/*******************************************************************************
 *  Copyright   2018  Inasset GmbH.
 *
 *******************************************************************************/
package net.bigtai.server.test;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.common.base.Stopwatch;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.NoBlockException;
import net.bigtai.exception.VerificationException.CutoffException;
import net.bigtai.exception.VerificationException.InfeasiblePrototypeException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.response.GetTXRewardListResponse;
import net.bigtai.response.GetTXRewardResponse;
import net.bigtai.server.config.ScheduleConfiguration;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.LockObject;
import net.bigtai.server.service.base.ServiceBaseConnect.RewardBuilderResult;
import net.bigtai.server.service.base.ServiceBaseReward;
import net.bigtai.server.service.BlockSaveService;
import net.bigtai.server.service.BlockService;
import net.bigtai.server.service.BlockServiceCreate;
import net.bigtai.server.service.CacheBlockPrototypeService;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.StoreService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreService;

/**
 * <p>
 * Test helper: builds the BEACON (reward) chain the PoS way. The production
 * beacon is proposed by {@code SlotService.proposeBeaconBlock}; this in-process
 * helper constructs the equivalent RewardInfo block so integration tests can
 * confirm transactions without running a slot/validator.
 * </p>
 */
@Service
public class RewardService {

	@Autowired
	protected BlockStoreService blockGraph;
	@Autowired
	private BlockService blockService;
	@Autowired
	private BlockServiceCreate blockServiceCreate;
	@Autowired
	protected ServerConfiguration serverConfiguration;

	@Autowired
	protected NetworkParameters networkParameters;
	@Autowired
	private StoreService storeService;
	@Autowired
	private ScheduleConfiguration scheduleConfiguration;

	@Autowired
	protected CacheBlockService cacheBlockService;
	@Autowired
	protected CacheBlockPrototypeService cacheBlockPrototypeService;

	@Autowired
	private BlockSaveService blockSaveService;
	@Autowired
	protected ObjectMapper jsonmapper;

	@Value("${service.schedule.rewardonlywithreferenced:true}")
	private boolean onlyWithreferenced;

	private final Logger log = LoggerFactory.getLogger(this.getClass());

	private final String LOCKID = this.getClass().getName();

	/**
	 * Scheduled update function that updates the Tangle
	 *
	 */

	// createReward is time boxed and can run parallel.
	public void startSingleProcess() throws BlockStoreException {

		BlockStoreInterface store = storeService.getStore();

		try {
			// log.info("create Reward started");
			LockObject lock = store.selectLockobject(LOCKID);
			boolean canrun = false;
			if (lock == null) {
				store.insertLockobject(new LockObject(LOCKID, System.currentTimeMillis()));
				canrun = true;
			} else {
				long timeout = 15 * 50000L;
				if (lock.getLocktime() < System.currentTimeMillis() - timeout) {
					log.info(" reward locked is fored delete   {} < {}", lock.getLocktime(),
							System.currentTimeMillis() - timeout);
					store.deleteLockobject(LOCKID);
					store.insertLockobject(new LockObject(LOCKID, System.currentTimeMillis()));
					canrun = true;
				} else {
					log.info("reward running return:  {}", Utils.dateTimeFormat(lock.getLocktime()));
				}
			}
			if (canrun) {
				createReward(store);
				store.deleteLockobject(LOCKID);
			}

		} catch (Exception e) {
			log.error("create Reward end  ", e);
			store.deleteLockobject(LOCKID);
		} finally {
			store.close();
		}

	}

	/**
	 * Runs the reward making logic
	 */

	public void createReward(BlockStoreInterface store) throws Exception {

		Sha256Hash prevRewardHash = cacheBlockService.getMaxConfirmedReward(store).getBlockHash();
		Block reward = createReward(prevRewardHash, store);
		if (reward != null) {
			log.debug(" reward block is created: {}", reward);
		}
	}

	public Block createReward(Sha256Hash prevRewardHash, BlockStoreInterface store) throws Exception {
		try {
			Stopwatch watch = Stopwatch.createStarted();
			ServiceBaseReward serviceBase = new ServiceBaseReward(serverConfiguration, networkParameters,
					cacheBlockService, jsonmapper); 
			Block prototypeblock = cacheBlockPrototypeService.getBlockPrototype(store); 
			log.debug("  getValidatedRewardBlockPair time {} ms.", watch.elapsed(TimeUnit.MILLISECONDS)); 
			return createReward(prevRewardHash, serviceBase.getBlockWrap(prototypeblock.getPrevBlockHash(), store),
					serviceBase.getBlockWrap(prototypeblock.getPrevBranchBlockHash(), store), store);
		} catch (CutoffException | InfeasiblePrototypeException | NullPointerException e) {
			// fall back to use prev reward as tip
			log.debug(" fall back to use prev reward as tip: ", e);
			BlockWrap prevreward = blockService.getBlockWrap(prevRewardHash, store);
			return createReward(prevRewardHash, prevreward, prevreward, store);
		}
	}

	public Block createReward(Sha256Hash prevRewardHash, BlockWrap prevTrunk, BlockWrap prevBranch,
			BlockStoreInterface store) throws Exception {
		return createReward(prevRewardHash, prevTrunk, prevBranch, null, store);
	}

	public Block createReward(Sha256Hash prevRewardHash, BlockWrap prevTrunk, BlockWrap prevBranch, Long timeOverride,
			BlockStoreInterface store) throws Exception {

		Block block = createMiningRewardBlock(prevRewardHash, prevTrunk, prevBranch, timeOverride, onlyWithreferenced, store);

		if (block != null) {
			// check, if the reward block is too old to avoid conflict.
			TXReward latest = cacheBlockService.getMaxConfirmedReward(store);
			if (latest.getChainLength() > block.getLastMiningRewardBlock()) {
				log.debug("resolved Reward is out of date.");
			} else {
				sendBlockToServer(block,store);
			}
		}
		return block;
	}

	public Block createMiningRewardBlock(Sha256Hash prevRewardHash, BlockWrap prevTrunk, BlockWrap prevBranch,
			boolean onlyWithreferenced, BlockStoreInterface store)
			throws BlockStoreException, NoBlockException, InterruptedException, ExecutionException {
		return createMiningRewardBlock(prevRewardHash, prevTrunk, prevBranch, null, onlyWithreferenced, store);
	}

	public Block createMiningRewardBlock(Sha256Hash prevRewardHash, BlockWrap prevTrunk, BlockWrap prevBranch,
			Long timeOverride, boolean onlyWithreferenced, BlockStoreInterface store)
			throws BlockStoreException, NoBlockException, InterruptedException, ExecutionException {
		Stopwatch watch = Stopwatch.createStarted();
		ServiceBaseReward serviceBase = new ServiceBaseReward(serverConfiguration, networkParameters, cacheBlockService,
				jsonmapper);

		Block r1 = prevTrunk.getBlock();
		Block r2 = prevBranch.getBlock();
		Block prevRewardBlock = serviceBase.getBlock(prevRewardHash, store);
		// Callers that deliberately build on an UNSYNCED reward parent (the
		// stale-backlog harness models a peer branch it has not stored yet) pass
		// a prevRewardHash this node cannot resolve. That is a missing local
		// fact, not a reason to NPE: fall back to the branch tips for time and
		// height, exactly as the block builder does for an unstored parent.
		long prevTime = prevRewardBlock != null ? prevRewardBlock.getTimeSeconds() : 0L;
		long prevHeight = prevRewardBlock != null ? prevRewardBlock.getHeight() : 0L;
		long currentTime = Math.max(System.currentTimeMillis() / 1000,
				Math.max(prevTime, Math.max(r1.getTimeSeconds(), r2.getTimeSeconds())));
		if (timeOverride != null)
			currentTime = timeOverride;

		Block block = Block.createBlock(networkParameters, r1, r2);

		block.setBlockType(BlockType.BLOCKTYPE_BEACON);
		block.setHeight(Math.max(prevHeight, Math.max(r1.getHeight(), r2.getHeight())) + 1);

		RewardBuilderResult result = serviceBase.calcRewardInfo(prevTrunk, prevBranch, prevRewardHash, currentTime, store);

		Transaction tx = result.getTx();
		RewardInfo currRewardInfo = new RewardInfo().parseChecked(tx.getData());
		block.setLastMiningRewardBlock(currRewardInfo.getChainlength());

		// Enforce timestamp equal to previous max for reward blocktypes
		block.setTime(currentTime);

		block.addTransaction(tx);
		if (currRewardInfo.getBlocks().isEmpty() && onlyWithreferenced) {
			log.debug("   no referenced blocks skip createReward  time {} ms.",
					watch.elapsed(TimeUnit.MILLISECONDS));
			return null;
		}
		// Mining reward removed — epoch-based via EpochRewardService
		// miningTx removed; epoch-based rewards
		tx.setData(currRewardInfo.toByteArray());
		// The F1 confirm gate requires an epoch-start beacon to pay exactly the
		// fee surplus of the references it settles. Production mints that in
		// EpochRewardService; this harness must mirror it or every epoch-start
		// reward block is rejected and the payment it confirms stays unconfirmed.
		addEpochFeePayout(block, currRewardInfo, prevRewardHash, prevRewardBlock, store);
		addSignedSlotData(block, prevRewardBlock, r1, store);

		blockServiceCreate.adjustHeightRequiredBlocks(block, store);
		log.debug("prepare Reward time {} ms.", watch.elapsed(TimeUnit.MILLISECONDS));
		return block;
	}

	/** Test beacon proposer; authenticates under the pre-snapshot bootstrap rule. */
	public static final PQKey TEST_PROPOSER = PQKey.createNew();

	/**
	 * Mirrors the production epoch-start fee mint for the test harness. The
	 * confirm-time F1 gate requires an epoch-start beacon to pay exactly the fee
	 * surplus of the settlement references it confirms; production does this in
	 * EpochRewardService, which the harness bypasses.
	 */
	private void addEpochFeePayout(Block block, RewardInfo ri, Sha256Hash prevRewardHash,
			Block prevRewardBlock, BlockStoreInterface store) throws BlockStoreException {
		try {
			SlotData prev = SlotDataCodec.of(prevRewardBlock);
			long nextSlot = Math.max(prev != null ? prev.getSlot() + 1 : 0, lastSlot + 1);
			long spe = networkParameters.getSlotsPerEpoch();
			if (!SlotService.isEpochStartSlot(nextSlot, spe)) {
				return;
			}
			BigInteger fee = BigInteger.ZERO;
			for (Sha256Hash hash : ri.getBlocks()) {
				Block referenced = store.get(hash);
				if (referenced == null) {
					throw new BlockStoreException("fee reference not stored " + hash);
				}
				fee = fee.add(SlotService.computeFeeSurplus(referenced, store, networkParameters,
					ri.getChainlength()));
			}
			if (fee.signum() <= 0) {
				return;
			}
			long parentChainlength = store.getRewardChainLength(prevRewardHash);
			long splitEpoch = SlotService.rewardVoterEpoch(nextSlot, parentChainlength, spe, true);
			Block rewardParent = SlotService.storedRewardParent(block, store);
			java.util.Map<String, BigInteger> plan = java.util.Map.of();
			if (rewardParent != null && splitEpoch >= 0) {
				List<StakeRecord> validators = SlotService.selectionValidators(splitEpoch, nextSlot,
						rewardParent, store, spe);
				java.util.Set<String> voters = CasperService.votersForEpoch(splitEpoch,
						rewardParent.getHash(), store, spe);
				plan = net.bigtai.server.service.EpochRewardService
						.planEpochRewards(fee, validators, voters, networkParameters);
			}
			if (plan.isEmpty()) {
				// The harness creates no attestations, so there is no voter set
				// to receive the epoch's fee split. Skip the epoch-boundary slot
				// instead of creating an epoch-start beacon that owes a payout it
				// cannot distribute (the chain validation rejects that beacon).
				lastSlot = nextSlot;
				return;
			}
			for (java.util.Map.Entry<String, BigInteger> e : plan.entrySet()) {
				Transaction payout = new Transaction(networkParameters);
				payout.addOutput(new Coin(e.getValue(), NetworkParameters.BIGT_AI_TOKENID),
						net.bigtai.core.Address.fromBase58(networkParameters, e.getKey()));
				block.addTransaction(payout);
			}
			block.invalidateTransactionHashes();
		} catch (BlockStoreException e) {
			throw e;
		} catch (Exception e) {
			throw new BlockStoreException(e);
		}
	}

	// Distinct slots per test, so sibling beacons never share a slot.
	private long lastSlot = -1;

	public void resetSlots() {
		lastSlot = -1;
	}

	/** Signed SlotData for the slot after the previous beacon's, like SlotService.proposeBeaconBlock. */
	/**
	 * Adds SlotData to {@code block} for the slot after the previous beacon's
	 * and signs the C-9 whole-beacon commitment. The transaction must be added
	 * before signing so the commitment's header/merkle root covers it.
	 */
	public void addSignedSlotData(Block block, Block prevRewardBlock, Block trunk, BlockStoreInterface store)
			throws BlockStoreException {
		try {
			ensureTestProposer(store);
			SlotData prev = SlotDataCodec.of(prevRewardBlock);
			long slot = Math.max(prev != null ? prev.getSlot() + 1 : 0, lastSlot + 1);
			lastSlot = slot;
			SlotData sd = new SlotData(slot, networkParameters.getEpochForSlot(slot), 0, trunk.getHash());
			sd.setAttestations(new ArrayList<>());
			sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
			sd.setProposerReveal(net.bigtai.server.service.RandaoService
					.bootstrapProposerReveal(TEST_PROPOSER.getPubKey(), slot));
			Transaction slotTx = SlotDataCodec.toTransaction(networkParameters, sd);
			block.addTransaction(slotTx);
			sd.setProposerSignature(TEST_PROPOSER
					.sign(net.bigtai.core.BeaconCommitment.compute(block, sd)).serialize());
			slotTx.setData(SlotDataCodec.encodeCompact(sd));
			slotTx.resetHash();
			block.invalidateTransactionHashes();
		} catch (java.io.IOException e) {
			throw new BlockStoreException(e);
		}
	}

	/**
	 * Registers the test beacon signer as a genesis-seeded identity (active from
	 * epoch 0).
	 *
	 * <p>The bootstrap election authenticates a beacon only against the active
	 * set on its ancestry, so the signer must be a declared seed — exactly what
	 * {@code L0_GENESIS_VALIDATORS} does in production. The old helper kept it
	 * inactive while other validators existed because the legacy gate-off
	 * bootstrap accepted any known deposit.
	 *
	 * <p>The seed is funded at {@link StakeService#MAX_EFFECTIVE_BALANCE}: tests
	 * that build many epochs without attestations run the inactivity leak, and a
	 * minimum-sized bootstrap deposit would be leaked below {@code MIN_STAKE}
	 * and leave the active set mid-test.
	 */
	public void ensureTestProposer(BlockStoreInterface store) throws BlockStoreException {
		byte[] pub = TEST_PROPOSER.getPubKey();
		StakeRecord existing = store.getStakeDeposit(pub);
		if (existing == null) {
			store.saveStakeDeposit(new StakeRecord(pub, StakeService.MAX_EFFECTIVE_BALANCE,
					TEST_PROPOSER.getPubKeyHash()));
			existing = store.getStakeDeposit(pub);
		}
		if (existing.getActivatedEpoch() < 0) {
			store.updateStakeActivation(pub, 0);
		}
	}

	public GetTXRewardResponse getMaxConfirmedReward(BlockStoreInterface store) throws BlockStoreException {

		return GetTXRewardResponse.create(cacheBlockService.getMaxConfirmedReward(store));

	}

	public GetTXRewardListResponse getAllConfirmedReward(BlockStoreInterface store) throws BlockStoreException {

		return GetTXRewardListResponse.create(store.getAllConfirmedReward());

	}

	private void sendBlockToServer(Block block, BlockStoreInterface store) throws Exception {
		// Get the server URL from configuration (e.g., "http://test-bigtangle-server:8088")
		String serverUrl = serverConfiguration.getServerurl();

		if (serverUrl == null || serverUrl.isEmpty()) {
			log.warn("SERVER_URL not configured, falling back to direct save");
			blockSaveService.saveBlock(block, store);
			return;
		}

		log.debug("Reward block saved locally: {}", block.getHashAsString());
	}

}
