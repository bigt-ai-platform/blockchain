package net.bigtai.layer1.handler;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;

import net.bigtai.bridge.BridgeConfiguration;
import net.bigtai.bridge.ChainIssuanceKey;
import net.bigtai.core.BlockType;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.base.ServiceBase;

@Configuration
public class PaymentHandlerConfiguration {

    @Autowired
    private NetworkParameters networkParameters;

    @Autowired
    private BridgeConfiguration bridgeConfiguration;

    @PostConstruct
    public void registerHandlers() throws Exception {
        ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_TRANSFER,
                TransferHandler::new);
        String issuancePubKeyHex = ChainIssuanceKey.resolve(networkParameters,
                bridgeConfiguration.getIssuancePubKeyHex());
        ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_CROSSTANGLE,
                () -> ChainIssuanceKey.handler(issuancePubKeyHex, networkParameters));
    }
}
