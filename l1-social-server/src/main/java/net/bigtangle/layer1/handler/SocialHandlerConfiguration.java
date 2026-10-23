package net.bigtangle.layer1.handler;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import jakarta.annotation.PostConstruct;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Configuration;

import net.bigtangle.bridge.BridgeConfiguration;
import net.bigtangle.bridge.ChainIssuanceKey;
import net.bigtangle.core.BlockType;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.service.base.ServiceBase;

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
        ServiceBase.registerGlobalHandler(BlockType.BLOCKTYPE_CROSSTANGLE,
                () -> new SocialCrosstangleHandler(issuancePubKeyHex, networkParameters));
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
