package net.bigtangle.server.layer0.handler;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;

import net.bigtangle.bridge.AnchorService;
import net.bigtangle.bridge.BridgeService;
import net.bigtangle.core.BlockType;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.handler.TokenCreationHandler;
import net.bigtangle.server.service.base.ServiceBase;
import net.bigtangle.server.stablecoin.StablecoinPolicyHandler;
import net.bigtangle.server.stablecoin.StablecoinTransferHandler;

/**
 * Registers all Layer-0 {@link net.bigtangle.server.service.base.handler.BlockTypeHandler}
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
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_TOKEN_CREATION, TokenCreationHandler::new);
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_BEACON, RewardHandler::new);
		// Stablecoin code is only consensus-relevant on a chain that accepts
		// the policy block type (today Layer0TestParams; production L0 does
		// not). Every other L0 keeps the original no-op TRANSFER handler and
		// never registers the policy handler or pays for policy lookups.
		boolean stablecoinPolicy =
				networkParameters.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_STABLECOIN_POLICY);
		if (stablecoinPolicy) {
			ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_TRANSFER, StablecoinTransferHandler::new);
			ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_STABLECOIN_POLICY, StablecoinPolicyHandler::new);
		} else {
			ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_TRANSFER, NoOpConfirmHandler::new);
		}
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CROSSTANGLE,
				() -> new L0AnchorHandler(anchorService, bridgeService));
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_INITIAL, NoOpConfirmHandler::new);
	}
}
