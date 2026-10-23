package net.bigtangle.layer1.handler;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;

import net.bigtangle.bridge.BridgeConfiguration;
import net.bigtangle.bridge.ChainIssuanceKey;
import net.bigtangle.core.BlockType;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.service.base.ServiceBase;

@Configuration
public class PaiHandlerConfiguration {

    @Autowired
    private NetworkParameters networkParameters;

    @Autowired
    private BridgeConfiguration bridgeConfiguration;

    @PostConstruct
    public void registerHandlers() throws Exception {
        ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CONTRACT_EVENT, PaiStakeHandler::new);
        ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CONTRACT_EVENT, PaiRewardHandler::new);
        ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CONTRACT_EVENT, PaiReputationHandler::new);
        ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL, PaiCancelHandler::new);
        String issuancePubKeyHex = ChainIssuanceKey.resolve(networkParameters,
                bridgeConfiguration.getIssuancePubKeyHex());
        ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CROSSTANGLE,
                () -> ChainIssuanceKey.handler(issuancePubKeyHex, networkParameters));
    }
}
