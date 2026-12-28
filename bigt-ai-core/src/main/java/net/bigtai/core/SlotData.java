package net.bigtai.core;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.List;

public class SlotData {

    private long slot;
    private long epoch;
    private long proposerIndex;
    private Sha256Hash parentHash;
    private Sha256Hash dagStateRoot;
    /**
     * R12 boundary-beacon state-snapshot commitment (32 bytes). It is
     * {@link Sha256Hash#ZERO_HASH} on every non-epoch-start beacon and a
     * non-zero {@code SHA256("BIGT-FSS-COMMIT-V1" || snapshotBodyHash)} on an
     * epoch-start boundary beacon once a finalized checkpoint can be selected.
     */
    private Sha256Hash snapshotCommitment = Sha256Hash.ZERO_HASH;
    private Sha256Hash[] attestationRoots;
    private long feePool;
    private byte[] proposerSignature;
    /** Mandatory per-block proposer RANDAO reveal (32 bytes), covered by the beacon commitment. */
    private byte[] proposerReveal;
    /** Deterministic root over the attestations included with this beacon (inclusion commitment). */
    private Sha256Hash attestationRoot;
    /**
     * The full (signed) attestations included with this beacon. Serialized as
     * part of the SlotData JSON but NOT hashed into {@link #getMessageHash()} —
     * {@link #attestationRoot} (which IS in the message hash) commits to them.
     */
    private List<AttestationData> attestations;

    public SlotData() {}

    /**
     * Canonical hash over every committed SlotData field except the proposer
     * signature. It is NOT the signed message since C-9: the proposer signs
     * {@link BeaconCommitment} (the whole beacon). This hash is kept for
     * compatibility and for state that is keyed by the SlotData alone
     * (attestation-integrity memoization, logs).
     */
    public Sha256Hash getMessageHash() {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream dos = new DataOutputStream(baos);
            dos.writeLong(slot);
            dos.writeLong(epoch);
            dos.writeLong(proposerIndex);
            dos.writeLong(feePool);
            dos.write(parentHash != null ? parentHash.getBytes() : new byte[32]);
            dos.write(dagStateRoot != null ? dagStateRoot.getBytes() : new byte[32]);
            dos.write(attestationRoot != null ? attestationRoot.getBytes() : new byte[32]);
            dos.write(getSnapshotCommitment().getBytes());
            if (proposerReveal == null) {
                dos.writeInt(-1);
            } else {
                dos.writeInt(proposerReveal.length);
                dos.write(proposerReveal);
            }
            dos.flush();
            return Sha256Hash.of(baos.toByteArray());
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    public SlotData(long slot, long epoch, long proposerIndex, Sha256Hash parentHash) {
        this.slot = slot;
        this.epoch = epoch;
        this.proposerIndex = proposerIndex;
        this.parentHash = parentHash;
    }

    public long getSlot() { return slot; }
    public void setSlot(long s) { this.slot = s; }
    public long getEpoch() { return epoch; }
    public void setEpoch(long e) { this.epoch = e; }
    public long getProposerIndex() { return proposerIndex; }
    public void setProposerIndex(long i) { this.proposerIndex = i; }
    public Sha256Hash getParentHash() { return parentHash; }
    public void setParentHash(Sha256Hash h) { this.parentHash = h; }
    public Sha256Hash getDagStateRoot() { return dagStateRoot; }
    public void setDagStateRoot(Sha256Hash h) { this.dagStateRoot = h; }
    public Sha256Hash getSnapshotCommitment() {
        return snapshotCommitment == null ? Sha256Hash.ZERO_HASH : snapshotCommitment;
    }
    public void setSnapshotCommitment(Sha256Hash h) {
        this.snapshotCommitment = h == null ? Sha256Hash.ZERO_HASH : h;
    }
    public boolean hasNonZeroSnapshotCommitment() {
        return !Sha256Hash.ZERO_HASH.equals(getSnapshotCommitment());
    }
    public Sha256Hash[] getAttestationRoots() { return attestationRoots; }
    public void setAttestationRoots(Sha256Hash[] a) { this.attestationRoots = a; }

    public long getFeePool() { return feePool; }
    public void setFeePool(long feePool) { this.feePool = feePool; }

    public byte[] getProposerSignature() { return proposerSignature; }
    public void setProposerSignature(byte[] proposerSignature) { this.proposerSignature = proposerSignature; }

    public byte[] getProposerReveal() { return proposerReveal; }
    public void setProposerReveal(byte[] proposerReveal) { this.proposerReveal = proposerReveal; }

    public Sha256Hash getAttestationRoot() { return attestationRoot; }
    public void setAttestationRoot(Sha256Hash attestationRoot) { this.attestationRoot = attestationRoot; }

    /**
     * Copy of this SlotData with an EMPTY proposer signature. The beacon
     * commitment (C-9) is computed over the beacon header with the SlotData
     * signature zeroed, so producers and verifiers must agree byte-for-byte on
     * this canonical form. Every other field (including the attestation list
     * order) is preserved.
     */
    public SlotData copyWithoutProposerSignature() {
        SlotData c = new SlotData();
        c.slot = slot;
        c.epoch = epoch;
        c.proposerIndex = proposerIndex;
        c.parentHash = parentHash;
        c.dagStateRoot = dagStateRoot;
        c.snapshotCommitment = getSnapshotCommitment();
        c.attestationRoots = attestationRoots == null ? null : attestationRoots.clone();
        c.feePool = feePool;
        c.attestationRoot = attestationRoot;
        c.attestations = attestations;
        c.proposerSignature = new byte[0];
        c.proposerReveal = proposerReveal;
        return c;
    }

    public List<AttestationData> getAttestations() { return attestations; }
    public void setAttestations(List<AttestationData> attestations) { this.attestations = attestations; }
}
