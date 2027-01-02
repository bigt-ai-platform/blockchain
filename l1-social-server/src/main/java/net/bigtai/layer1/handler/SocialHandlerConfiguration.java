package net.bigtai.layer1.handler;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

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
import net.bigtai.server.service.base.handler.BlockConfirmationExtensionRegistry;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry;

@Configuration
@Import(BlockTypeHandlerRegistryConfiguration.class)
public class SocialHandlerConfiguration {

	@Autowired
	private BlockTypeHandlerRegistry handlerRegistry;

	@Autowired
	private ApplicationContext handlerOwner;


    static final String ISSUANCE_PUBKEY_RESOURCE = "/social-issuance.pub";

    @Autowired
    private NetworkParameters networkParameters;

    @Autowired
    private BridgeConfiguration bridgeConfiguration;

    @Autowired
    private net.bigtai.l1.social.SocialGroupStore socialGroupStore;

    @PostConstruct
    public void registerHandlers() throws Exception {
        // Group state is derived from confirmed blocks (the records ride in
        // ordinary TRANSFER blocks, so there is no block type to hang it off).
        BlockConfirmationExtensionRegistry.register(
                new net.bigtai.l1.social.SocialGroupConfirmation(socialGroupStore));
        // Main chains validate against the key shipped with the build; a TEST
        // chain takes the configured bridge key instead (see ChainIssuanceKey).
        String issuancePubKeyHex = ChainIssuanceKey.resolve(networkParameters,
                bridgeConfiguration.getIssuancePubKeyHex());
        register(BlockType.BLOCKTYPE_CROSSTANGLE,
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
