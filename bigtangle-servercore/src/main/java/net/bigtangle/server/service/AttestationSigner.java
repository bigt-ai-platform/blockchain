package net.bigtangle.server.service;

import net.bigtangle.core.AttestationData;
import net.bigtangle.core.PQKey;
import net.bigtangle.params.NetworkParameters;

/** Signs an attestation with the scheme the chain requires at its slot. */
public final class AttestationSigner {

    private AttestationSigner() {
    }

    public static void sign(AttestationData att, PQKey key, NetworkParameters params) {
        if (att.getSlot() >= params.mldsaAttestationSlot()) {
            att.setBlsPubkey(null);
            att.setSignature(key.sign(att.getMessageHash()).serialize());
        } else {
            att.setBlsPubkey(RandaoService.blsPubkey(key));
            att.setSignature(RandaoService.blsSign(key, att.getMessageHash().getBytes()));
        }
    }
}
