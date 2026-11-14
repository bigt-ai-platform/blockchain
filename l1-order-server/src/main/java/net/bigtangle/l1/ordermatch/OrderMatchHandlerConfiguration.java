package net.bigtangle.l1.ordermatch;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;

import net.bigtangle.bridge.BridgeConfiguration;
import net.bigtangle.bridge.ChainIssuanceKey;
import net.bigtangle.core.BlockType;
import net.bigtangle.l1.order.security.SecurityActionHandler;
import net.bigtangle.l1.order.security.SecurityClaimHandler;
import net.bigtangle.l1.order.order.OrderMatchingConfirmation;
import net.bigtangle.l1.order.order.OrderTransactionValidator;
import net.bigtangle.l1.order.security.SecurityTokenPolicy;
import net.bigtangle.l1.prediction.handler.PredictionContractEventCancelHandler;
import net.bigtangle.l1.prediction.handler.PredictionContractEventHandler;
import net.bigtangle.layer1.handler.OrderCancelHandler;
import net.bigtangle.layer1.handler.OrderOpenHandler;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.handler.TokenCreationHandler;
import net.bigtangle.server.service.TransactionDataValidatorRegistry;
import net.bigtangle.server.service.base.ServiceBase;
import net.bigtangle.server.service.base.handler.OrderConfirmationExtensionRegistry;
import net.bigtangle.server.service.base.handler.TokenCreationPolicyRegistry;
import net.bigtangle.server.stablecoin.StablecoinPolicyHandler;
import net.bigtangle.server.stablecoin.StablecoinTransferHandler;

/**
 * Registers all Layer-1 {@link net.bigtangle.server.service.base.handler.BlockTypeHandler}
 * implementations globally so every {@code ServiceBase} instance created at
 * runtime includes them via {@link ServiceBase#registerGlobalHandler}.
 */
@Configuration
public class OrderMatchHandlerConfiguration {

	@Autowired
	private NetworkParameters networkParameters;

	@Autowired
	private BridgeConfiguration bridgeConfiguration;

	@PostConstruct
	public void registerHandlers() throws Exception {
		TokenCreationPolicyRegistry.register(new SecurityTokenPolicy());
		OrderConfirmationExtensionRegistry.register(new OrderMatchingConfirmation());
		TransactionDataValidatorRegistry.register(new OrderTransactionValidator(networkParameters));
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_ORDER_OPEN, OrderOpenHandler::new);
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_ORDER_CANCEL, OrderCancelHandler::new);
		// Token creation was handled by the fallback switch on L1-order; the
		// handler delegates to the same base checks and adds the stablecoin
		// mint eligibility veto at confirmation.
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_TOKEN_CREATION, TokenCreationHandler::new);
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_STABLECOIN_POLICY, StablecoinPolicyHandler::new);
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_TRANSFER, StablecoinTransferHandler::new);
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_SECURITY_ACTION, SecurityActionHandler::new);
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_SECURITY_CLAIM, SecurityClaimHandler::new);
		// Prediction-market contract events (create/split/merge/resolve/...)
		// and their pre-resolution voids. The engine executes on this chain;
		// the L1-prediction server was merged into this module.
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CONTRACT_EVENT, PredictionContractEventHandler::new);
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
				PredictionContractEventCancelHandler::new);
		String issuancePubKeyHex = ChainIssuanceKey.resolve(networkParameters,
				bridgeConfiguration.getIssuancePubKeyHex());
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CROSSTANGLE,
				() -> ChainIssuanceKey.handler(issuancePubKeyHex, networkParameters));
	}
}
