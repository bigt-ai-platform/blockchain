package net.bigtai.server.layer0.handler;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;

import net.bigtai.bridge.AnchorService;
import net.bigtai.bridge.BridgeService;
import net.bigtai.core.BlockType;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.handler.TokenCreationHandler;
import net.bigtai.server.service.base.ServiceBase;
import net.bigtai.server.stablecoin.StablecoinPolicyHandler;
import net.bigtai.server.stablecoin.StablecoinTransferHandler;

/**
 * Registers all Layer-0 {@link net.bigtai.server.service.base.handler.BlockTypeHandler}
 * implementations globally so every {@code ServiceBase} instance created at
 * runtime includes them via {@link ServiceBase#registerGlobalHandler}.
 */
@Configuration
public class Layer0HandlerConfiguration {

	@Autowired
	private AnchorService anchorService;

	@Autowired
	private BridgeService bridgeService;

	@Autowired
	private NetworkParameters networkParameters;

	@PostConstruct
	public void registerHandlers() {
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_TOKEN_CREATION,
				TokenCreationHandler::new);
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_BEACON, RewardHandler::new);
		// Stablecoin code is only consensus-relevant on a chain that accepts
		// the policy block type (today Layer0TestParams; production L0 does
		// not). Every other L0 keeps the original no-op TRANSFER handler and
		// never registers the policy handler or pays for policy lookups.
		boolean stablecoinPolicy =
				networkParameters.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_STABLECOIN_POLICY);
		if (stablecoinPolicy) {
			ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_TRANSFER,
					StablecoinTransferHandler::new);
			ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_STABLECOIN_POLICY,
					StablecoinPolicyHandler::new);
		} else {
			ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_TRANSFER,
					NoOpConfirmHandler::new);
		}
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_CROSSTANGLE,
				() -> new L0AnchorHandler(anchorService, bridgeService));
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_INITIAL,
				NoOpConfirmHandler::new);
	}
}
