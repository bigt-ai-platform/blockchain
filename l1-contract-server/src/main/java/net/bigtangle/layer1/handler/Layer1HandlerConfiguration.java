package net.bigtangle.layer1.handler;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;

import net.bigtangle.bridge.BridgeConfiguration;
import net.bigtangle.bridge.ChainIssuanceKey;
import net.bigtangle.core.BlockType;
import net.bigtangle.l1.contract.handler.EVMTransactionHandler;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.handler.TokenCreationHandler;
import net.bigtangle.server.service.base.ServiceBase;

/**
 * Registers all Layer-1 {@link net.bigtangle.server.service.base.handler.BlockTypeHandler}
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
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CONTRACT_EVENT, ContractEventHandler::new);
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL, ContractEventCancelHandler::new);
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_EVM_DEPLOY, EVMTransactionHandler::new);
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_EVM_CALL, EVMTransactionHandler::new);
		// The EVM shell allows token creation but does not load l1-order's
		// handler configuration; register the shared core handler here.
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_TOKEN_CREATION, TokenCreationHandler::new);
		// Also loaded by l1-evm-server; the key is resolved from the running chain's id.
		String issuancePubKeyHex = ChainIssuanceKey.resolve(networkParameters,
				bridgeConfiguration.getIssuancePubKeyHex());
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CROSSTANGLE,
				() -> ChainIssuanceKey.handler(issuancePubKeyHex, networkParameters));
	}
}
