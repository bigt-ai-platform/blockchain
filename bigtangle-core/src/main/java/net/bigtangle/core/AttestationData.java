package net.bigtangle.core;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;

public class AttestationData {

    private long slot;
    private long epoch;
    private long sourceEpoch = -1;
    private long targetEpoch = -1;
    private Sha256Hash beaconBlockHash;
    private Sha256Hash sourceCheckpoint;
    private Sha256Hash targetCheckpoint;
    private byte[] validatorPubkey;
    /** The validator's BLS public key (48-byte compressed G1), registered in its STAKE deposit. */
    private byte[] blsPubkey;
    /** BLS signature (96-byte compressed G2) over {@link #getMessageHash()}. */
    private byte[] signature;

    public AttestationData() {}

    /**
     * Canonical hash of every field except the signature. The attestation
     * signature covers this hash, so slot, epoch, head, checkpoints and
     * validator cannot be altered without invalidating the signature.
     */
    public Sha256Hash getMessageHash() {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            dos.writeLong(slot);
            dos.writeLong(epoch);
            dos.writeLong(sourceEpoch);
            dos.writeLong(targetEpoch);
            dos.write(beaconBlockHash != null ? beaconBlockHash.getBytes() : new byte[32]);
            dos.write(sourceCheckpoint != null ? sourceCheckpoint.getBytes() : new byte[32]);
            dos.write(targetCheckpoint != null ? targetCheckpoint.getBytes() : new byte[32]);
            if (validatorPubkey != null) {
                dos.writeInt(validatorPubkey.length);
                dos.write(validatorPubkey);
            } else {
                dos.writeInt(0);
            }
            if (blsPubkey != null) {
                dos.writeInt(blsPubkey.length);
                dos.write(blsPubkey);
            } else {
                dos.writeInt(0);
            }
            dos.flush();
            return Sha256Hash.of(baos.toByteArray());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public long getSlot() { return slot; }
    public void setSlot(long s) { this.slot = s; }

    /**
     * Verifies this attestation's BLS signature against its embedded BLS public
     * key, over the canonical message hash. The signature binds every field
     * (including the BLS key), so a forged/unsigned attestation can never slash
     * a validator or influence justification.
     */
    public boolean verifySignature() {
        if (signature == null || signature.length == 0 || validatorPubkey == null
                || (blsPubkey != null && blsPubkey.length != 48)) {
            return false;
        }
        // Pure function of (message, signature): the same attestation is checked by
        // the beacon solidity path, the crypto prewarm, and every GHOST/Casper walk.
        Sha256Hash key = verdictKey();
        Boolean cached = VERDICTS.get(key);
        if (cached != null) {
            return cached;
        }
        boolean ok = verifyUncached();
        if (VERDICTS.size() >= VERDICT_CACHE_MAX) {
            VERDICTS.clear();
        }
        VERDICTS.put(key, ok);
        return ok;
    }

    /** Cache key binding the full signed content AND the signature bytes. */
    public Sha256Hash verdictKey() {
        byte[] m = getMessageHash().getBytes();
        byte[] k = new byte[m.length + (signature == null ? 0 : signature.length)];
        System.arraycopy(m, 0, k, 0, m.length);
        if (signature != null) {
            System.arraycopy(signature, 0, k, m.length, signature.length);
        }
        return Sha256Hash.of(k);
    }

    private static final java.util.concurrent.ConcurrentHashMap<Sha256Hash, Boolean> VERDICTS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final int VERDICT_CACHE_MAX = 262_144;

    private boolean verifyUncached() {
        if (blsPubkey == null) {
            try {
                return net.bigtangle.crypto.pq.PQScriptUtils.verifyPQ(
                        PQKey.fromPublicOnly(validatorPubkey).getPublicKeyBytes(), signature, getMessageHash());
            } catch (Exception e) {
                return false;
            }
        }
        return net.bigtangle.crypto.BlsVerify.verify(blsPubkey, getMessageHash().getBytes(), signature);
    }

    /**
     * Consensus check: the signature scheme must be the one active at this slot
     * (BLS before, ML-DSA by the validator key after), a BLS key must be the one
     * the validator registered, and the signature must verify.
     */
    public boolean authentic(net.bigtangle.params.NetworkParameters params) {
        if (validatorPubkey == null) {
            return false;
        }
        if (slot >= params.mldsaAttestationSlot()) {
            if (blsPubkey != null) {
                return false;
            }
        } else {
            if (blsPubkey == null) {
                return false;
            }
            if (slot >= params.attestationBlsBindingSlot()
                    && !java.util.Arrays.equals(ValidatorPubkeyIndex.registeredBls(validatorPubkey), blsPubkey)) {
                return false;
            }
        }
        long spe = params.getSlotsPerEpoch();
        if (slot >= params.epochAttestationSlot() && slot != assignedSlot(validatorPubkey, slot / spe, spe)) {
            return false;
        }
        return verifySignature();
    }

    /** The single slot of {@code epoch} at which a validator attests once attestations are per-epoch. */
    public static long assignedSlot(byte[] validatorPubkey, long epoch, long slotsPerEpoch) {
        byte[] seed = new byte[validatorPubkey.length + 8];
        System.arraycopy(validatorPubkey, 0, seed, 0, validatorPubkey.length);
        for (int i = 0; i < 8; i++) {
            seed[validatorPubkey.length + i] = (byte) (epoch >>> (56 - 8 * i));
        }
        byte[] h = Sha256Hash.of(seed).getBytes();
        long r = ((h[0] & 0xffL) << 24 | (h[1] & 0xffL) << 16 | (h[2] & 0xffL) << 8 | (h[3] & 0xffL)) % slotsPerEpoch;
        return epoch * slotsPerEpoch + r;
    }
    public long getEpoch() { return epoch; }
    public void setEpoch(long e) { this.epoch = e; }
    public long getSourceEpoch() { return sourceEpoch; }
    public void setSourceEpoch(long e) { this.sourceEpoch = e; }
    public long getTargetEpoch() { return targetEpoch; }
    public void setTargetEpoch(long e) { this.targetEpoch = e; }
    public Sha256Hash getBeaconBlockHash() { return beaconBlockHash; }
    public void setBeaconBlockHash(Sha256Hash h) { this.beaconBlockHash = h; }
    public Sha256Hash getSourceCheckpoint() { return sourceCheckpoint; }
    public void setSourceCheckpoint(Sha256Hash h) { this.sourceCheckpoint = h; }
    public Sha256Hash getTargetCheckpoint() { return targetCheckpoint; }
    public void setTargetCheckpoint(Sha256Hash h) { this.targetCheckpoint = h; }
    public byte[] getValidatorPubkey() { return validatorPubkey; }
    public void setValidatorPubkey(byte[] p) { this.validatorPubkey = p; }
    public byte[] getBlsPubkey() { return blsPubkey; }
    public void setBlsPubkey(byte[] p) { this.blsPubkey = p; }
    public byte[] getSignature() { return signature; }
    public void setSignature(byte[] s) { this.signature = s; }
}
