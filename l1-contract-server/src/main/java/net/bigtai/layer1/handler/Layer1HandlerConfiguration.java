package net.bigtai.layer1.handler;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;

import net.bigtai.bridge.BridgeConfiguration;
import net.bigtai.bridge.ChainIssuanceKey;
import net.bigtai.core.BlockType;
import net.bigtai.l1.contract.handler.EVMTransactionHandler;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.handler.TokenCreationHandler;
import net.bigtai.server.service.base.ServiceBase;

/**
 * Registers all Layer-1 {@link net.bigtai.server.service.base.handler.BlockTypeHandler}
 * implementations globally so every {@code ServiceBase} instance created at
 * runtime includes them via {@link ServiceBase#registerGlobalHandler}.
 */
@Configuration
public class Layer1HandlerConfiguration {

	@Autowired
	private NetworkParameters networkParameters;

	@Autowired
	private BridgeConfiguration bridgeConfiguration;

	@PostConstruct
	public void registerHandlers() throws Exception {
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_CONTRACT_EVENT,
				ContractEventHandler::new);
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
				ContractEventCancelHandler::new);
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_EVM_DEPLOY,
				EVMTransactionHandler::new);
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_EVM_CALL,
				EVMTransactionHandler::new);
		// The EVM shell allows token creation but does not load l1-order's
		// handler configuration; register the shared core handler here.
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_TOKEN_CREATION,
				TokenCreationHandler::new);
		// The key is resolved from the running chain's id.
		String issuancePubKeyHex = ChainIssuanceKey.resolve(networkParameters,
				bridgeConfiguration.getIssuancePubKeyHex());
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_CROSSTANGLE,
				() -> ChainIssuanceKey.handler(issuancePubKeyHex, networkParameters));
	}
}
