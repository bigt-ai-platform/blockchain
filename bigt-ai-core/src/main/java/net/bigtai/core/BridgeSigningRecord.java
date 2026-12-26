package net.bigtai.core;

import java.util.Locale;

import com.fasterxml.jackson.annotation.JsonIgnore;

/**
 * F5 (2026-12-25 review): one bridge checkpoint signing record carried as
 * slashing evidence. The JSON fields mirror the signed preimage:
 * {@code chainId}, {@code previousEpoch}, {@code previousCheckpoint},
 * {@code epoch}, {@code checkpoint}, {@code validatorSetHash},
 * {@code confirmedBlocksRoot}, {@code signerPubkey} and {@code signature}.
 *
 * <p>The verifier always recomputes the digest from these fields and verifies
 * the signature; it never trusts a digest supplied in evidence.</p>
 */
public final class BridgeSigningRecord {

    private String chainId;
    private long previousEpoch;
    private String previousCheckpoint;
    private long epoch;
    private String checkpoint;
    private String validatorSetHash;
    private String confirmedBlocksRoot;
    private String signerPubkey;
    private String signature;

    public BridgeSigningRecord() {
    }

    public BridgeSigningRecord(String chainId, long previousEpoch,
            String previousCheckpoint, long epoch, String checkpoint,
            String validatorSetHash, String confirmedBlocksRoot, String signerPubkey,
            String signature) {
        this.chainId = chainId;
        this.previousEpoch = previousEpoch;
        this.previousCheckpoint = previousCheckpoint;
        this.epoch = epoch;
        this.checkpoint = checkpoint;
        this.validatorSetHash = validatorSetHash;
        this.confirmedBlocksRoot = confirmedBlocksRoot;
        this.signerPubkey = signerPubkey;
        this.signature = signature;
    }

    public String getChainId() { return chainId; }
    public void setChainId(String chainId) { this.chainId = chainId; }

    public long getPreviousEpoch() { return previousEpoch; }
    public void setPreviousEpoch(long previousEpoch) { this.previousEpoch = previousEpoch; }

    public String getPreviousCheckpoint() { return previousCheckpoint; }
    public void setPreviousCheckpoint(String previousCheckpoint) { this.previousCheckpoint = previousCheckpoint; }

    public long getEpoch() { return epoch; }
    public void setEpoch(long epoch) { this.epoch = epoch; }

    public String getCheckpoint() { return checkpoint; }
    public void setCheckpoint(String checkpoint) { this.checkpoint = checkpoint; }

    public String getValidatorSetHash() { return validatorSetHash; }
    public void setValidatorSetHash(String validatorSetHash) { this.validatorSetHash = validatorSetHash; }

    public String getConfirmedBlocksRoot() { return confirmedBlocksRoot; }
    public void setConfirmedBlocksRoot(String confirmedBlocksRoot) { this.confirmedBlocksRoot = confirmedBlocksRoot; }

    public String getSignerPubkey() { return signerPubkey; }
    public void setSignerPubkey(String signerPubkey) { this.signerPubkey = signerPubkey; }

    public String getSignature() { return signature; }
    public void setSignature(String signature) { this.signature = signature; }

    @JsonIgnore
    public Sha256Hash previousCheckpointHash() {
        return hash(previousCheckpoint);
    }

    @JsonIgnore
    public Sha256Hash checkpointHash() {
        return hash(checkpoint);
    }

    @JsonIgnore
    public Sha256Hash validatorSetHashValue() {
        return hash(validatorSetHash);
    }

    @JsonIgnore
    public Sha256Hash confirmedBlocksRootValue() {
        return hash(confirmedBlocksRoot);
    }

    @JsonIgnore
    public byte[] signerPubkeyBytes() {
        return hex(signerPubkey);
    }

    @JsonIgnore
    public byte[] signatureBytes() {
        return hex(signature);
    }

    @JsonIgnore
    public boolean structurallyValid() {
        if (chainId == null || chainId.isBlank()) {
            return false;
        }
        // F3 (2026-12-26 review): a bridge signing record is a transition
        // previousEpoch -> epoch; a record that does not advance the epoch is
        // structurally inconsistent and is never slashing evidence.
        if (previousEpoch < 0 || epoch <= 0 || previousEpoch >= epoch) {
            return false;
        }
        if (previousCheckpointHash() == null || checkpointHash() == null
                || validatorSetHashValue() == null || confirmedBlocksRootValue() == null) {
            return false;
        }
        byte[] key = signerPubkeyBytes();
        byte[] sig = signatureBytes();
        return key != null && key.length > 0
                && sig != null && sig.length > 0
                && sig.length <= AttestationData.MAX_BRIDGE_SIGNATURE_BYTES;
    }

    /** Recomputed canonical bridge checkpoint digest for this record. */
    @JsonIgnore
    public Sha256Hash digest() {
        if (!structurallyValid()) {
            return null;
        }
        try {
            return BridgeCheckpointDigest.signingDigest(chainId, previousEpoch,
                    previousCheckpointHash(), epoch, checkpointHash(),
                    validatorSetHashValue(), confirmedBlocksRootValue());
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    /** Recomputes the digest and verifies the ML-DSA signature over it. */
    @JsonIgnore
    public boolean verifySignature() {
        Sha256Hash d = digest();
        if (d == null) {
            return false;
        }
        try {
            byte[] key = PQKey.fromPublicOnly(signerPubkeyBytes()).getPublicKeyBytes();
            return net.bigtai.crypto.pq.PQScriptUtils.verifyPQ(key, signatureBytes(), d);
        } catch (Exception invalid) {
            return false;
        }
    }

    @JsonIgnore
    public String signerPubkeyHex() {
        byte[] key = signerPubkeyBytes();
        return key == null ? null : Utils.HEX.encode(key).toLowerCase(Locale.ROOT);
    }

    private static Sha256Hash hash(String hex) {
        byte[] raw = hex(hex);
        if (raw == null || raw.length != Sha256Hash.LENGTH) {
            return null;
        }
        return Sha256Hash.wrap(raw);
    }

    private static byte[] hex(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Utils.HEX.decode(value.trim());
        } catch (RuntimeException invalid) {
            return null;
        }
    }
}
