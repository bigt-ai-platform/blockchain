package net.bigtai.server.service;

import net.bigtai.core.AttestationData;
import net.bigtai.core.PQKey;
import net.bigtai.params.NetworkParameters;

/** Signs an attestation with the validator's ML-DSA key. */
public final class AttestationSigner {

    private AttestationSigner() {
    }

    /** Signs the chain-bound signing hash, so the vote cannot be replayed on another chain. */
    public static void sign(AttestationData att, PQKey key, NetworkParameters params) {
        att.setSignature(key.sign(att.signingHash(params)).serialize());
    }
}
