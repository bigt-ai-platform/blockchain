package net.bigtai.server.service;

import java.nio.charset.StandardCharsets;

import net.bigtai.core.Address;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;

/**
 * Deterministic destination for value seized by slashing or an inactivity
 * leak. The 100B fixed-supply policy requires penalties to be transferred,
 * not burned: the seized bond is consumed and the same value is minted to
 * this protocol-owned reserve address, so total UTXO value is unchanged.
 *
 * <p>The address is derived only from the chain identity, never from wall
 * clock or node-local configuration. It is intentionally not a validator
 * reward account; releasing reserve value in the future is a fresh-genesis
 * policy decision. The P2PKH script has no known spend key, so ordinary
 * transactions cannot spend the reserve.
 */
public final class PenaltySink {

    private static final byte[] DOMAIN =
            "bigtai/protocol-security-reserve/v1".getBytes(StandardCharsets.UTF_8);

    private PenaltySink() {
    }

    public static byte[] addressHash(NetworkParameters params) {
        if (params == null) {
            throw new IllegalArgumentException("network parameters are required");
        }
        String chainId = params.getChainId() == null ? "" : params.getChainId();
        byte[] chain = chainId.getBytes(StandardCharsets.UTF_8);
        byte[] preimage = new byte[DOMAIN.length + chain.length];
        System.arraycopy(DOMAIN, 0, preimage, 0, DOMAIN.length);
        System.arraycopy(chain, 0, preimage, DOMAIN.length, chain.length);
        return Utils.sha256hash160(preimage);
    }

    public static Address address(NetworkParameters params) {
        return Address.fromHash160(params, addressHash(params));
    }

    public static String addressBase58(NetworkParameters params) {
        return address(params).toBase58();
    }

    public static Script script(NetworkParameters params) {
        return ScriptBuilder.createOutputScript(address(params));
    }
}
