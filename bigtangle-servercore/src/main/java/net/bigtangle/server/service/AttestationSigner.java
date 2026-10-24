package net.bigtangle.server.service;

import net.bigtangle.core.AttestationData;
import net.bigtangle.core.PQKey;
import net.bigtangle.params.NetworkParameters;

/** Signs an attestation with the validator's ML-DSA key. */
public final class AttestationSigner {

    private AttestationSigner() {
    }

    public static void sign(AttestationData att, PQKey key, NetworkParameters params) {
        att.setSignature(key.sign(att.getMessageHash()).serialize());
    }
}
