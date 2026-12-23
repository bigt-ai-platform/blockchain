package net.bigtai.layer1.handler;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;

import net.bigtai.bridge.BridgeConfiguration;
import net.bigtai.bridge.ChainIssuanceKey;
import net.bigtai.core.BlockType;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.base.ServiceBase;

@Configuration
public class SocialHandlerConfiguration {

    static final String ISSUANCE_PUBKEY_RESOURCE = "/social-issuance.pub";

    @Autowired
    private NetworkParameters networkParameters;

    @Autowired
    private BridgeConfiguration bridgeConfiguration;

    @PostConstruct
    public void registerHandlers() throws Exception {
        // Main chains validate against the key shipped with the build; a TEST
        // chain takes the configured bridge key instead (see ChainIssuanceKey).
        String issuancePubKeyHex = ChainIssuanceKey.resolve(networkParameters,
                bridgeConfiguration.getIssuancePubKeyHex());
        ServiceBase.registerGlobalHandler(networkParameters, BlockType.BLOCKTYPE_CROSSTANGLE,
                () -> ChainIssuanceKey.handler(issuancePubKeyHex, networkParameters));
    }

    static String readIssuancePubKey() throws Exception {
        try (InputStream in = SocialHandlerConfiguration.class.getResourceAsStream(ISSUANCE_PUBKEY_RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("missing " + ISSUANCE_PUBKEY_RESOURCE);
            }
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII).trim();
        }
    }
}
