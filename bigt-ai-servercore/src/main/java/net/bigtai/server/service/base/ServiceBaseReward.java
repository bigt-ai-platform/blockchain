package net.bigtai.server.service.base;

import java.util.EnumSet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;

/*
 * ServiceBaseReward can create new Reward with the referenced blocks
 */
public class ServiceBaseReward extends ServiceVerifyReward {

	public ServiceBaseReward(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper) {
		super(serverConfiguration, networkParameters, cacheBlockService, jsonmapper);

	}

	public ServiceBaseReward(ServerConfiguration serverConfiguration, NetworkParameters networkParameters,
			CacheBlockService cacheBlockService, ObjectMapper jsonmapper,
			net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry sharedHandlerRegistry) {
		super(serverConfiguration, networkParameters, cacheBlockService, jsonmapper, null, sharedHandlerRegistry);
	}

	public RewardBuilderResult calcRewardInfo(BlockWrap prevTrunk, BlockWrap prevBranch,
			Sha256Hash prevRewardHash, long currentTime, BlockStoreInterface store) throws BlockStoreException {

		// Read previous reward block's data
		long prevChainLength = store.getRewardChainLength(prevRewardHash);

		long cutoffheight = getRewardCutoffHeight(prevRewardHash, store);
		List<BlockType> ordertypes = getListedBlockOfType();

		ServiceBaseConnect serviceBase = newServiceBaseConnect();

		Set<BlockWrap> blocks = new HashSet<>();
		serviceBase.dagBlockHashesFrom(blocks, prevBranch, cutoffheight, prevChainLength, ordertypes, true,
				true, store);
		serviceBase.dagBlockHashesFrom(blocks, prevTrunk, cutoffheight, prevChainLength, ordertypes, true, true,
				store);
		// Keep the reward block set identical to the proposer's prototype
		// (SlotService.calcNewBlockPrototype): reference every eligible
		// unconfirmed block above the cutoff, not only the tip paths.
		serviceBase.addAllUnconfirmedBlocks(blocks, cutoffheight, ordertypes, true, store);
		return calcRewardInfo(false, prevTrunk, prevBranch, prevRewardHash, currentTime,
				serviceBase.getHashSet(blocks), store);
	}

	private List<BlockType> getListedBlockOfType() {
		return rewardEligibleBlockTypes(networkParameters);
	}

	/**
	 * Block types a beacon may reference and reward. This is the single source
	 * of truth for both reward construction paths: {@link ServiceBaseReward}
	 * and the PoS proposer in
	 * {@link net.bigtai.server.service.SlotService}.
	 *
	 * <p>Chain-specific application types come from the network allow-set.
	 * Two types are deliberately excluded: BEACON cannot reward itself, and NFT
	 * was not part of the historical reward set. Keep NFT excluded until a
	 * coordinated activation changes the reward rule on every node.
	 */
	public static List<BlockType> rewardEligibleBlockTypes(NetworkParameters networkParameters) {
		EnumSet<BlockType> ordertypes = EnumSet.of(
				BlockType.BLOCKTYPE_INITIAL,
				BlockType.BLOCKTYPE_TRANSFER,
				BlockType.BLOCKTYPE_TOKEN_CREATION,
				BlockType.BLOCKTYPE_FILE,
				BlockType.BLOCKTYPE_USERDATA,
				BlockType.BLOCKTYPE_GOVERNANCE,
				BlockType.BLOCKTYPE_CROSSTANGLE,
				BlockType.BLOCKTYPE_STAKE,
				BlockType.BLOCKTYPE_SLASHING,
				BlockType.BLOCKTYPE_EXIT);
		ordertypes.addAll(networkParameters.getAllowedBlockTypes());
		ordertypes.remove(BlockType.BLOCKTYPE_BEACON);
		ordertypes.remove(BlockType.BLOCKTYPE_NFT);
		return new ArrayList<>(ordertypes);
	}

}
