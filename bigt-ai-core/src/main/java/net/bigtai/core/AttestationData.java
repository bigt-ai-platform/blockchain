package net.bigtai.core;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;

public class AttestationData {

    /**
     * 2026-12-23 review item 2: consensus field bounds. The RANDAO secret and
     * commitment are 32-byte hashes; the whole attestation (pubkey + signature
     * + fields) is bounded so a padded vote cannot make every honest beacon
     * exceed the transaction cap. Both bounds are chain rules, so every node
     * agrees.
     */
    public static final int MAX_RANDAO_FIELD_BYTES = 32;
    /**
     * H1 (latest review): the bridge checkpoint sidecar signature is a full
     * ML-DSA-87 bundle, so the whole-attestation bound must account for it as
     * well as bound it independently. Without these, a relay could pad or
     * strip the sidecar (the vote signature did not cover it) and block
     * certificate construction.
     */
    public static final int MAX_BRIDGE_SIGNATURE_BYTES = 8 * 1024;
    public static final int MAX_SERIALIZED_BYTES = 16 * 1024;

    private long slot;
    private long epoch;
    private long sourceEpoch = -1;
    private long targetEpoch = -1;
    private Sha256Hash beaconBlockHash;
    private Sha256Hash sourceCheckpoint;
    private Sha256Hash targetCheckpoint;
    private byte[] validatorPubkey;
    /**
     * H11 commit–reveal RANDAO: commitment to the validator's secret for the
     * NEXT epoch ({@code epoch + 1} in the attestation's target-epoch domain).
     * Nullable; absent on attestations produced before the commit–reveal
     * carrier existed (and on non-validator fixtures).
     */
    private byte[] randaoCommitment;
    /**
     * H11 commit–reveal RANDAO: the validator's secret for the epoch this
     * attestation votes in. Nullable; absent on attestations that predate the
     * carrier or fixtures/validators that do not produce a reveal.
     */
    private byte[] randaoReveal;
    /**
     * ML-DSA signature by the validator key over
     * {@link #signingHash(net.bigtai.params.NetworkParameters)}.
     */
    private byte[] signature;
    /**
     * Sidecar signature (not part of the consensus attestation message) over
     * the bridge checkpoint transition digest. It is carried by the validator
     * gossip/full-attestation record and used to build bridge certificates.
     */
    private byte[] bridgeCheckpointSignature;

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
            // H11 commit–reveal carrier: nullable, length-framed (-1 = absent),
            // so the existing ML-DSA attestation signature covers both fields.
            writeFramed(dos, randaoCommitment);
            writeFramed(dos, randaoReveal);
            // H1: bind the bridge checkpoint sidecar signature to the vote
            // signature so a relay can neither strip nor swap it.
            writeFramed(dos, bridgeCheckpointSignature);
            dos.flush();
            return Sha256Hash.of(baos.toByteArray());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * Domain tag of the attestation signature. Bump the version on a chain
     * reset that keeps validator keys, so a vote signed for the old chain can
     * never verify on the new one.
     */
    private static final byte[] SIGNING_DOMAIN =
            "bigtai/attestation/v1".getBytes(java.nio.charset.StandardCharsets.UTF_8);

    /**
     * L0-2 (2026-12-02): the hash the validator actually signs — the message
     * hash bound to the chain it votes on (network id and chain id). The
     * message hash alone names no chain, so a key that validates on two chains
     * (L0 and ORDER, say) produced two "authentic" votes for the same target
     * epoch with different checkpoints: a slashable double vote and a finality
     * exclusion manufactured from honest behaviour. {@link #getMessageHash()}
     * stays the attestation's identity (dedup, evidence, ordering).
     */
    /** Framed size of this attestation, mirroring the SlotData encoding. */
    public int serializedSize() {
        int size = 8 * 4 + 32 * 3;
        size += 4 + (validatorPubkey == null ? 0 : validatorPubkey.length);
        size += 4 + (randaoCommitment == null ? 0 : randaoCommitment.length);
        size += 4 + (randaoReveal == null ? 0 : randaoReveal.length);
        size += 4 + (signature == null ? 0 : signature.length);
        size += 4 + (bridgeCheckpointSignature == null ? 0 : bridgeCheckpointSignature.length);
        return size;
    }

    /** True when the RANDAO fields and the whole attestation are within bounds. */
    public boolean withinByteBounds() {
        boolean commitmentOk = randaoCommitment == null
                || randaoCommitment.length == MAX_RANDAO_FIELD_BYTES;
        boolean revealOk = randaoReveal == null
                || randaoReveal.length == MAX_RANDAO_FIELD_BYTES;
        boolean bridgeOk = bridgeCheckpointSignature == null
                || (bridgeCheckpointSignature.length > 0
                        && bridgeCheckpointSignature.length <= MAX_BRIDGE_SIGNATURE_BYTES);
        return commitmentOk && revealOk && bridgeOk
                && serializedSize() <= MAX_SERIALIZED_BYTES;
    }

    public Sha256Hash signingHash(net.bigtai.params.NetworkParameters params) {
        if (params == null) {
            throw new IllegalArgumentException("attestation signing needs the chain parameters");
        }
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            writeFramed(dos, SIGNING_DOMAIN);
            writeFramed(dos, utf8(params.getId()));
            writeFramed(dos, utf8(params.getChainId()));
            dos.write(getMessageHash().getBytes());
            dos.flush();
            return Sha256Hash.of(baos.toByteArray());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    private static byte[] utf8(String value) {
        return value == null ? null : value.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    }

    private static void writeFramed(DataOutputStream dos, byte[] value) throws IOException {
        if (value == null) {
            dos.writeInt(-1);
            return;
        }
        dos.writeInt(value.length);
        dos.write(value);
    }

    public long getSlot() { return slot; }
    public void setSlot(long s) { this.slot = s; }

    /**
     * Verifies this attestation's ML-DSA signature against the validator key,
     * over the chain-bound {@link #signingHash}. The signature binds every
     * field AND the chain, so a forged/unsigned attestation, or one signed for
     * another chain, can never slash a validator or influence justification.
     */
    public boolean verifySignature(net.bigtai.params.NetworkParameters params) {
        if (signature == null || signature.length == 0 || validatorPubkey == null || params == null) {
            return false;
        }
        // Pure function of (chain, message, signature): the same attestation is
        // checked by the beacon solidity path, the crypto prewarm, and every
        // GHOST/Casper walk.
        Sha256Hash signing = signingHash(params);
        Sha256Hash key = verdictKey(signing);
        Boolean cached = VERDICTS.get(key);
        if (cached != null) {
            return cached;
        }
        boolean ok = verifyUncached(signing);
        if (VERDICTS.size() >= VERDICT_CACHE_MAX) {
            VERDICTS.clear();
        }
        VERDICTS.put(key, ok);
        return ok;
    }

    /** Cache key binding the chain, the full signed content AND the signature bytes. */
    public Sha256Hash verdictKey(net.bigtai.params.NetworkParameters params) {
        return verdictKey(signingHash(params));
    }

    private Sha256Hash verdictKey(Sha256Hash signing) {
        byte[] m = signing.getBytes();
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

    private boolean verifyUncached(Sha256Hash signing) {
        try {
            return net.bigtai.crypto.pq.PQScriptUtils.verifyPQ(
                    PQKey.fromPublicOnly(validatorPubkey).getPublicKeyBytes(), signature, signing);
        } catch (Exception e) {
            return false;
        }
    }

    /** Consensus check: attested at the validator's assigned slot of the epoch, with a valid signature. */
    public boolean authentic(net.bigtai.params.NetworkParameters params) {
        if (validatorPubkey == null) {
            return false;
        }
        long spe = params.getSlotsPerEpoch();
        if (slot != assignedSlot(validatorPubkey, slot / spe, spe)) {
            return false;
        }
        return verifySignature(params);
    }

    /**
     * Balanced-schedule authenticity: the slot is the one deterministic
     * round-robin slot assigned to this validator in the frozen active set for
     * the epoch seed, and the signature verifies on this chain.
     */
    public boolean authentic(net.bigtai.params.NetworkParameters params, byte[] epochSeed,
            java.util.Collection<byte[]> activePubkeys) {
        if (validatorPubkey == null) {
            return false;
        }
        long spe = params.getSlotsPerEpoch();
        long epoch = slot / Math.max(1L, spe);
        if (slot != AttestationSchedule.assignedSlot(validatorPubkey, epoch, spe, epochSeed,
                activePubkeys)) {
            return false;
        }
        return verifySignature(params);
    }

    /** The single slot of {@code epoch} at which a validator attests. */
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

    /**
     * Balanced assignment overload. The active set and epoch seed must be the
     * frozen chain facts at the same anchor on every node.
     */
    public static long assignedSlot(byte[] validatorPubkey, long epoch, long slotsPerEpoch,
            byte[] epochSeed, java.util.Collection<byte[]> activePubkeys) {
        return AttestationSchedule.assignedSlot(validatorPubkey, epoch, slotsPerEpoch, epochSeed,
                activePubkeys);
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
    public byte[] getRandaoCommitment() { return randaoCommitment; }
    public void setRandaoCommitment(byte[] c) { this.randaoCommitment = c; }
    public byte[] getRandaoReveal() { return randaoReveal; }
    public void setRandaoReveal(byte[] r) { this.randaoReveal = r; }
    public byte[] getSignature() { return signature; }
    public void setSignature(byte[] s) { this.signature = s; }
    public byte[] getBridgeCheckpointSignature() { return bridgeCheckpointSignature; }
    public void setBridgeCheckpointSignature(byte[] s) { this.bridgeCheckpointSignature = s; }
}
