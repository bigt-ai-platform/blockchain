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
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.BlockTypeHandlerRegistryConfiguration;
import net.bigtai.server.service.base.ServiceBase;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry;

@Configuration
@Import(BlockTypeHandlerRegistryConfiguration.class)
public class PaymentHandlerConfiguration {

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
        register(BlockType.BLOCKTYPE_TRANSFER,
                TransferHandler::new);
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
