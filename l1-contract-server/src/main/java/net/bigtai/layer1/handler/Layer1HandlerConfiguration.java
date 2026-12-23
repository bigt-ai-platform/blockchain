package net.bigtai.layer1.handler;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import java.util.function.Supplier;

import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import net.bigtai.bridge.BridgeConfiguration;
import net.bigtai.bridge.ChainIssuanceKey;
import net.bigtai.core.BlockType;
import net.bigtai.l1.contract.handler.EVMTransactionHandler;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.handler.TokenCreationHandler;
import net.bigtai.server.config.BlockTypeHandlerRegistryConfiguration;
import net.bigtai.server.service.base.ServiceBase;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry;

/**
 * Registers all Layer-1 {@link net.bigtai.server.service.base.handler.BlockTypeHandler}
 * implementations globally so every {@code ServiceBase} instance created at
 * runtime includes them via {@link ServiceBase#registerGlobalHandler}.
 */
@Configuration
@Import(BlockTypeHandlerRegistryConfiguration.class)
public class Layer1HandlerConfiguration {

	@Autowired
	private BlockTypeHandlerRegistry handlerRegistry;

	@Autowired
	private ApplicationContext handlerOwner;


	@Autowired
	private NetworkParameters networkParameters;

	@Autowired
	private BridgeConfiguration bridgeConfiguration;

	@PostConstruct
	public void registerHandlers() throws Exception {
		register(BlockType.BLOCKTYPE_CONTRACT_EVENT,
				ContractEventHandler::new);
		register(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
				ContractEventCancelHandler::new);
		register(BlockType.BLOCKTYPE_EVM_DEPLOY,
				EVMTransactionHandler::new);
		register(BlockType.BLOCKTYPE_EVM_CALL,
				EVMTransactionHandler::new);
		// The EVM shell allows token creation but does not load l1-order's
		// handler configuration; register the shared core handler here.
		register(BlockType.BLOCKTYPE_TOKEN_CREATION,
				TokenCreationHandler::new);
		// The key is resolved from the running chain's id.
		String issuancePubKeyHex = ChainIssuanceKey.resolve(networkParameters,
				bridgeConfiguration.getIssuancePubKeyHex());
		register(BlockType.BLOCKTYPE_CROSSTANGLE,
				() -> ChainIssuanceKey.handler(issuancePubKeyHex, networkParameters));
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
