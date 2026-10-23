package net.bigtangle.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import net.bigtangle.params.NetworkParameters;

/**
 * An L1 chain's mint-authorizing issuance pubkey shipped with the build, so
 * every node validates CROSSTANGLE mints the same way regardless of its own
 * bridge settings.
 */
public final class ChainIssuanceKey {

    private ChainIssuanceKey() {
    }

    public static String resourceFor(NetworkParameters networkParameters) {
        return "/" + networkParameters.getChainId().toLowerCase(Locale.ROOT) + "-issuance.pub";
    }

    public static String read(String resource) throws IOException {
        try (InputStream in = ChainIssuanceKey.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("missing issuance key resource " + resource);
            }
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII).trim();
        }
    }

    public static L1CrosstangleHandler handler(String issuancePubKeyHex, NetworkParameters networkParameters) {
        BridgeConfiguration chainRules = new BridgeConfiguration();
        chainRules.setIssuancePubKeyHex(issuancePubKeyHex);
        return new L1CrosstangleHandler(chainRules, networkParameters);
    }
}
