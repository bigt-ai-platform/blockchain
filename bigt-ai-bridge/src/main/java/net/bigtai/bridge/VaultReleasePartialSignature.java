package net.bigtai.bridge;

import java.io.IOException;

import net.bigtai.utils.Json;

/**
 * C4 (2026-12-25 review): one operator's partial signature over a
 * {@link VaultReleaseRequest#getTxDigest()}. Operators sign independently; the
 * signatures are ordinary ML-DSA signatures, not a threshold aggregate, and
 * are combined in redeem-script order by {@link VaultReleaseCombiner}.
 */
public final class VaultReleasePartialSignature {

    private String operatorPubkey;
    private String signature;

    public VaultReleasePartialSignature() {
    }

    public VaultReleasePartialSignature(String operatorPubkey, String signature) {
        this.operatorPubkey = operatorPubkey;
        this.signature = signature;
    }

    public String getOperatorPubkey() { return operatorPubkey; }
    public void setOperatorPubkey(String operatorPubkey) { this.operatorPubkey = operatorPubkey; }
    public String getSignature() { return signature; }
    public void setSignature(String signature) { this.signature = signature; }

    public byte[] toBytes() throws IOException {
        return Json.jsonmapper().writeValueAsBytes(this);
    }

    public static VaultReleasePartialSignature fromBytes(byte[] data) throws IOException {
        if (data == null || data.length == 0) {
            return null;
        }
        return Json.jsonmapper().readValue(data, VaultReleasePartialSignature.class);
    }

    public static VaultReleasePartialSignature fromJson(String json) throws IOException {
        if (json == null || json.isBlank()) {
            return null;
        }
        return Json.jsonmapper().readValue(json, VaultReleasePartialSignature.class);
    }

    public boolean structurallyValid() {
        return operatorPubkey != null && !operatorPubkey.isBlank()
                && signature != null && !signature.isBlank();
    }

    @Override
    public String toString() {
        return "VaultReleasePartialSignature{operator=" + operatorPubkey + "}";
    }
}
