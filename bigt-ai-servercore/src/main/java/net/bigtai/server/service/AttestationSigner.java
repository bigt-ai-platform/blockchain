package net.bigtai.server.service;

import net.bigtai.core.AttestationData;
import net.bigtai.core.PQKey;
import net.bigtai.params.NetworkParameters;

/** Signs an attestation with the validator's ML-DSA key. */
public final class AttestationSigner {

    private AttestationSigner() {
    }

    public static void sign(AttestationData att, PQKey key, NetworkParameters params) {
        att.setSignature(key.sign(att.getMessageHash()).serialize());
    }
}
