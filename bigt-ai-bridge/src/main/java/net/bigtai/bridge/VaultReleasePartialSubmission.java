package net.bigtai.bridge;

import java.io.IOException;

import net.bigtai.utils.Json;

/** Wire wrapper for submitting one operator partial signature to a coordinator. */
public final class VaultReleasePartialSubmission {

    private VaultReleaseRequest request;
    private VaultReleasePartialSignature partial;

    public VaultReleasePartialSubmission() {
    }

    public VaultReleasePartialSubmission(VaultReleaseRequest request,
            VaultReleasePartialSignature partial) {
        this.request = request;
        this.partial = partial;
    }

    public VaultReleaseRequest getRequest() { return request; }
    public void setRequest(VaultReleaseRequest request) { this.request = request; }
    public VaultReleasePartialSignature getPartial() { return partial; }
    public void setPartial(VaultReleasePartialSignature partial) { this.partial = partial; }

    public byte[] toBytes() throws IOException {
        return Json.jsonmapper().writeValueAsBytes(this);
    }

    public static VaultReleasePartialSubmission fromBytes(byte[] data) throws IOException {
        if (data == null || data.length == 0) {
            return null;
        }
        return Json.jsonmapper().readValue(data, VaultReleasePartialSubmission.class);
    }
}
