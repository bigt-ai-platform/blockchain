package net.bigtai.server.layer1.handler;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;

import net.bigtai.bridge.BridgeConfiguration;
import net.bigtai.bridge.ChainIssuanceKey;
import net.bigtai.core.BlockType;
import net.bigtai.params.NetworkParameters;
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
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_USERDATA, UserDataHandler::new);
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_NFT, NftHandler::new);
		String issuancePubKeyHex = ChainIssuanceKey.resolve(networkParameters,
				bridgeConfiguration.getIssuancePubKeyHex());
		ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CROSSTANGLE,
				() -> ChainIssuanceKey.handler(issuancePubKeyHex, networkParameters));
	}
}
