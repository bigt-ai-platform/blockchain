package net.bigtai.l1.ordermatch;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;

import net.bigtai.bridge.BridgeConfiguration;
import net.bigtai.bridge.ChainIssuanceKey;
import net.bigtai.core.BlockType;
import net.bigtai.l1.order.security.SecurityActionHandler;
import net.bigtai.l1.order.security.SecurityClaimHandler;
import net.bigtai.l1.order.order.OrderMatchingConfirmation;
import net.bigtai.l1.order.order.OrderTransactionValidator;
import net.bigtai.l1.order.security.SecurityTokenPolicy;
import net.bigtai.l1.prediction.handler.PredictionContractEventCancelHandler;
import net.bigtai.l1.prediction.handler.PredictionContractEventHandler;
import net.bigtai.layer1.handler.OrderCancelHandler;
import net.bigtai.layer1.handler.OrderOpenHandler;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.handler.TokenCreationHandler;
import net.bigtai.server.service.TransactionDataValidatorRegistry;
import net.bigtai.server.service.base.ServiceBase;
import net.bigtai.server.service.base.handler.OrderConfirmationExtensionRegistry;
import net.bigtai.server.service.base.handler.TokenCreationPolicyRegistry;
import net.bigtai.server.stablecoin.StablecoinPolicyHandler;
import net.bigtai.server.stablecoin.StablecoinTransferHandler;

/**
 * Registers all Layer-1 {@link net.bigtai.server.service.base.handler.BlockTypeHandler}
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
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_ORDER_OPEN,
				OrderOpenHandler::new);
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_ORDER_CANCEL,
				OrderCancelHandler::new);
		// Token creation was handled by the fallback switch on L1-order; the
		// handler delegates to the same base checks and adds the stablecoin
		// mint eligibility veto at confirmation.
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_TOKEN_CREATION,
				TokenCreationHandler::new);
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_STABLECOIN_POLICY,
				StablecoinPolicyHandler::new);
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_TRANSFER,
				StablecoinTransferHandler::new);
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_SECURITY_ACTION,
				SecurityActionHandler::new);
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_SECURITY_CLAIM,
				SecurityClaimHandler::new);
		// Prediction-market contract events (create/split/merge/resolve/...)
		// and their pre-resolution voids. The engine executes on this chain;
		// the L1-prediction server was merged into this module.
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_CONTRACT_EVENT,
				PredictionContractEventHandler::new);
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
				PredictionContractEventCancelHandler::new);
		String issuancePubKeyHex = ChainIssuanceKey.resolve(networkParameters,
				bridgeConfiguration.getIssuancePubKeyHex());
		ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_CROSSTANGLE,
				() -> ChainIssuanceKey.handler(issuancePubKeyHex, networkParameters));
	}
}
