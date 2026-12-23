package net.bigtai.l1.ordermatch;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import java.util.function.Supplier;

import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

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
import net.bigtai.server.config.BlockTypeHandlerRegistryConfiguration;
import net.bigtai.server.service.base.ServiceBase;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry;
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
@Import(BlockTypeHandlerRegistryConfiguration.class)
public class OrderMatchHandlerConfiguration {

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
		TokenCreationPolicyRegistry.register(new SecurityTokenPolicy());
		OrderConfirmationExtensionRegistry.register(new OrderMatchingConfirmation());
		TransactionDataValidatorRegistry.register(new OrderTransactionValidator(networkParameters));
		register(BlockType.BLOCKTYPE_ORDER_OPEN,
				OrderOpenHandler::new);
		register(BlockType.BLOCKTYPE_ORDER_CANCEL,
				OrderCancelHandler::new);
		// Token creation was handled by the fallback switch on L1-order; the
		// handler delegates to the same base checks and adds the stablecoin
		// mint eligibility veto at confirmation.
		register(BlockType.BLOCKTYPE_TOKEN_CREATION,
				TokenCreationHandler::new);
		register(BlockType.BLOCKTYPE_STABLECOIN_POLICY,
				StablecoinPolicyHandler::new);
		register(BlockType.BLOCKTYPE_TRANSFER,
				StablecoinTransferHandler::new);
		register(BlockType.BLOCKTYPE_SECURITY_ACTION,
				SecurityActionHandler::new);
		register(BlockType.BLOCKTYPE_SECURITY_CLAIM,
				SecurityClaimHandler::new);
		// Prediction-market contract events (create/split/merge/resolve/...)
		// and their pre-resolution voids. The engine executes on this chain;
		// the L1-prediction server was merged into this module.
		register(BlockType.BLOCKTYPE_CONTRACT_EVENT,
				PredictionContractEventHandler::new);
		register(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL,
				PredictionContractEventCancelHandler::new);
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
