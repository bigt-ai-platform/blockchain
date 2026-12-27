package net.bigtai.server.layer0.handler;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import java.util.function.Supplier;

import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import net.bigtai.bridge.AnchorService;
import net.bigtai.bridge.BridgeService;
import net.bigtai.core.BlockType;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.handler.TokenCreationHandler;
import net.bigtai.server.config.BlockTypeHandlerRegistryConfiguration;
import net.bigtai.server.service.base.ServiceBase;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry;
import net.bigtai.server.stablecoin.StablecoinPolicyHandler;
import net.bigtai.server.stablecoin.StablecoinTransferHandler;

/**
 * Registers all Layer-0 {@link net.bigtai.server.service.base.handler.BlockTypeHandler}
 * implementations globally so every {@code ServiceBase} instance created at
 * runtime includes them via {@link ServiceBase#registerGlobalHandler}.
 */
@Configuration
@Import(BlockTypeHandlerRegistryConfiguration.class)
public class Layer0HandlerConfiguration {

	@Autowired
	private BlockTypeHandlerRegistry handlerRegistry;

	@Autowired
	private ApplicationContext handlerOwner;


	@Autowired
	private AnchorService anchorService;

	@Autowired
	private BridgeService bridgeService;

	@Autowired
	private NetworkParameters networkParameters;

	@PostConstruct
	public void registerHandlers() {
		// C2: reject genesis-vault spends outside a valid VaultReleaseInfo
		// CROSSTANGLE in every block type through the chain-agnostic servercore
		// hook.
		net.bigtai.server.service.base.handler.VaultSpendPolicyRegistry.register(
				new net.bigtai.bridge.BridgeVaultSpendPolicy());
		register(BlockType.BLOCKTYPE_TOKEN_CREATION,
				TokenCreationHandler::new);
		register(BlockType.BLOCKTYPE_BEACON, RewardHandler::new);
		// Stablecoin code is consensus-relevant on a chain that accepts the
		// policy block type (production and test L0 both do). A parameter set
		// without the policy type keeps the original no-op TRANSFER handler
		// and never registers the policy handler or pays for policy lookups.
		boolean stablecoinPolicy =
				networkParameters.getAllowedBlockTypes().contains(BlockType.BLOCKTYPE_STABLECOIN_POLICY);
		if (stablecoinPolicy) {
			register(BlockType.BLOCKTYPE_TRANSFER,
					StablecoinTransferHandler::new);
			register(BlockType.BLOCKTYPE_STABLECOIN_POLICY,
					StablecoinPolicyHandler::new);
		} else {
			register(BlockType.BLOCKTYPE_TRANSFER,
					NoOpConfirmHandler::new);
		}
		register(BlockType.BLOCKTYPE_CROSSTANGLE,
				() -> new L0AnchorHandler(anchorService, bridgeService));
		register(BlockType.BLOCKTYPE_INITIAL,
				NoOpConfirmHandler::new);
	}

	/**
	 * Register the handler in this context's own registry (for runtime services
	 * built by this context) and in the owner-scoped table (for legacy services
	 * constructed directly in tests). The owner token keeps two contexts that
	 * share a chain id or parameter instance isolated.
	 */
	private void register(BlockType type, Supplier<BlockTypeHandler> supplier) {
		handlerRegistry.register(type, supplier.get());
		ServiceBase.registerGlobalHandler(handlerOwner, networkParameters, type, supplier);
	}
}
