package net.bigtangle.layer1.handler;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;

import net.bigtangle.bridge.BridgeConfiguration;
import net.bigtangle.bridge.L1CrosstangleHandler;
import net.bigtangle.core.BlockType;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.service.base.ServiceBase;

/**
 * Registers all Layer-1 {@link net.bigtangle.server.service.base.handler.BlockTypeHandler}
 * implementations globally so every {@code ServiceBase} instance created at
 * runtime includes them via {@link ServiceBase#registerGlobalHandler}.
 */
@Configuration
public class Layer1HandlerConfiguration {

	@Autowired
	private BridgeConfiguration bridgeConfiguration;

	@Autowired
	private NetworkParameters networkParameters;

	@PostConstruct
	public void registerHandlers() {
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_ORDER_OPEN, OrderOpenHandler::new);
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_ORDER_CANCEL, OrderCancelHandler::new);
		// Prediction-market contract events (create/split/merge/resolve/...)
		// and their pre-resolution voids.
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CONTRACT_EVENT,
				net.bigtangle.l1.prediction.handler.PredictionContractEventHandler::new);
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
				net.bigtangle.l1.prediction.handler.PredictionContractEventCancelHandler::new);
		// CROSSTANGLE is in the L1 allowed-type set, so without a real handler
		// the legacy no-op case would accept unauthenticated zero-input mints.
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CROSSTANGLE,
				() -> new L1CrosstangleHandler(bridgeConfiguration, networkParameters));
	}
}
