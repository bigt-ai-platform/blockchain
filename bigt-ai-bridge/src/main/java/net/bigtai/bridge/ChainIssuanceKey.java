package net.bigtai.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * An L1 chain's mint-authorizing issuance pubkey shipped with the build, so
 * every node validates CROSSTANGLE mints the same way regardless of its own
 * bridge settings.
 */
public final class ChainIssuanceKey {

    /** Effective mint-authorizing rule for one chain. */
    public record Rule(java.util.List<String> pubKeyHexList, int required, boolean genesisFixed) {
        public Rule {
            pubKeyHexList = pubKeyHexList == null
                    ? java.util.List.of() : java.util.List.copyOf(pubKeyHexList);
            required = Math.max(1, required);
        }
    }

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

    /**
     * Resolves the mint-authorizing key for the running chain.
     *
     * <p>A MAIN chain always uses the key shipped with the build, so no node can
     * disagree with the others about which mints are valid regardless of its own
     * bridge settings.</p>
     *
     * <p>A TEST chain ({@link TestParams} and the per-chain test params built on
     * it) has no production issuance secret to match — the shipped key belongs to
     * an operator-held key the test harness does not have. There an explicitly
     * configured {@code bridge.issuancePubKeyHex} wins, which is what the
     * fulltest/e2e harnesses use to sign their own peg-ins with a deterministic
     * key. Every node in such a harness receives the same value, so the chain
     * still agrees on the key.</p>
     */
    public static String resolve(NetworkParameters networkParameters, String configuredPubKeyHex)
            throws IOException {
        if (networkParameters instanceof TestParams && configuredPubKeyHex != null
                && !configuredPubKeyHex.isBlank()) {
            return configuredPubKeyHex.trim();
        }
        return read(resourceFor(networkParameters));
    }

    /**
     * C2: resolves the whole issuance rule (authorized keys + M-of-N
     * threshold). A genesis-fixed rule in {@link NetworkParameters} always
     * wins; otherwise the legacy single shipped/configured key is a 1-of-1
     * rule.
     */
    public static Rule resolveRule(NetworkParameters networkParameters, String configuredPubKeyHex)
            throws IOException {
        if (networkParameters != null) {
            java.util.List<String> fixed = networkParameters
                    .getIssuanceChainPubKeys(networkParameters.getChainId());
            if (fixed != null && !fixed.isEmpty()) {
                return new Rule(fixed, networkParameters.getIssuanceChainSignersRequired(), true);
            }
        }
        return new Rule(java.util.List.of(resolve(networkParameters, configuredPubKeyHex)), 1, false);
    }
}
