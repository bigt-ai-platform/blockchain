package net.bigtangle.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.AttestationData;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.SlotData;
import net.bigtangle.core.StakeRecord;

public class PosConsensusHardeningTest {

    private static AttestationData att(long slot, long sourceEpoch, long targetEpoch,
            Sha256Hash head, Sha256Hash target) {
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(slot / 32);
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(head);
        a.setTargetCheckpoint(target);
        return a;
    }

    private static Sha256Hash h(int b) {
        return Sha256Hash.of(new byte[] { (byte) b });
    }

    // ---- 1.2: double-vote detection must cover BOTH Ethereum forms ----

    @Test
    public void doubleVoteSameSlotDifferentHead() {
        AttestationData a = att(10, 0, 0, h(1), h(1));
        AttestationData b = att(10, 0, 0, h(2), h(1));
        assertTrue(SlashingService.isDoubleVote(a, b));
    }

    @Test
    public void sameTargetEpochDifferentTargetRootIsNotDoubleVote() {
        // Form (b) is DISABLED: attestation targets are chain-derived, but
        // during the first confirmed position of each epoch the boundary is
        // not yet derivable and the transient target is node-local — two
        // honest attestations in that window legitimately differ in target and
        // must NOT be slashable (see SlashingService.isDoubleVote). Form (b)
        // may only be re-enabled once the target is stable for the whole epoch.
        AttestationData a = att(33, 0, 1, h(1), h(1));
        AttestationData b = att(40, 0, 1, h(2), h(2));
        assertFalse(SlashingService.isDoubleVote(a, b));
    }

    @Test
    public void sameTargetEpochSameTargetRootIsNotDoubleVote() {
        AttestationData a = att(33, 0, 1, h(1), h(1));
        AttestationData b = att(40, 0, 1, h(1), h(1));
        assertFalse(SlashingService.isDoubleVote(a, b));
    }

    @Test
    public void identicalVotesAreNotDoubleVote() {
        AttestationData a = att(10, 0, 0, h(1), h(1));
        AttestationData b = att(10, 0, 0, h(1), h(1));
        assertFalse(SlashingService.isDoubleVote(a, b));
    }

    @Test
    public void differentEpochVotesAreNotDoubleVote() {
        AttestationData a = att(33, 0, 1, h(1), h(1));
        AttestationData b = att(65, 1, 2, h(2), h(2));
        assertFalse(SlashingService.isDoubleVote(a, b));
    }

    // ---- Surround vote (unchanged semantics, now via shared helper) ----

    @Test
    public void surroundVoteNotEnforced() {
        // Surround detection is DISABLED: the source (justified-checkpoint
        // epoch) can regress after a reorg while the wall-clock target never
        // does, which the strict containment test read as a surround on honest
        // votes (see SlashingService.isSurroundVote). Re-enable together with
        // the same-target-epoch double-vote form once attestations target
        // stable chain-epoch boundaries.
        AttestationData a = att(0, 0, 3, h(1), h(1));
        AttestationData b = att(33, 1, 2, h(2), h(2));
        assertFalse(SlashingService.isSurroundVote(a, b));
        assertFalse(SlashingService.isSurroundVote(b, a));
    }

    @Test
    public void nonSurroundVoteNotDetected() {
        AttestationData a = att(0, 0, 1, h(1), h(1));
        AttestationData b = att(33, 0, 2, h(2), h(2));
        assertFalse(SlashingService.isSurroundVote(a, b));
    }

    // ---- 2.2: effective-balance cap bounds per-validator influence ----

    @Test
    public void effectiveBalanceIsCapped() {
        assertEquals(StakeService.MIN_STAKE, StakeService.effectiveBalance(StakeService.MIN_STAKE));
        assertEquals(StakeService.MAX_EFFECTIVE_BALANCE,
                StakeService.effectiveBalance(StakeService.MIN_STAKE.multiply(BigInteger.valueOf(1000))));
        assertEquals(BigInteger.ZERO, StakeService.effectiveBalance(BigInteger.ZERO));
        assertEquals(BigInteger.ZERO, StakeService.effectiveBalance((BigInteger) null));
    }

    @Test
    public void churnLimitHasMinimumAndScales() {
        assertEquals(StakeService.MIN_PER_EPOCH_CHURN_LIMIT, StakeService.churnLimit(0));
        assertEquals(StakeService.MIN_PER_EPOCH_CHURN_LIMIT, StakeService.churnLimit(100));
        assertEquals(StakeService.MIN_PER_EPOCH_CHURN_LIMIT,
                StakeService.churnLimit(StakeService.CHURN_LIMIT_QUOTIENT - 1));
        assertEquals(5, StakeService.churnLimit(5L * StakeService.CHURN_LIMIT_QUOTIENT));
    }

    @Test
    public void proposerSelectionUsesCappedWeight() {
        // Two validators: one with 1000x stake, one with 1x. Capped effective
        // balance makes them equal, so both are selected over many slots.
        List<StakeRecord> validators = new ArrayList<>();
        validators.add(new StakeRecord(new byte[32], StakeService.MIN_STAKE.multiply(BigInteger.valueOf(1000)), null));
        validators.add(new StakeRecord(new byte[32], StakeService.MIN_STAKE, null));
        byte[] mix = Sha256Hash.of("mix".getBytes()).getBytes();

        int count0 = 0;
        int count1 = 0;
        for (long slot = 0; slot < 400; slot++) {
            long idx = SlotService.selectProposerForSlot(slot, validators, mix);
            assertTrue(idx == 0 || idx == 1, "index out of range: " + idx);
            if (idx == 0) {
                count0++;
            } else {
                count1++;
            }
        }
        // With equal effective weight, both must be selected a healthy share of
        // the time (a 1000:1 raw-weight scheme would give ~0 to validator 1).
        assertTrue(count0 > 100, "validator 0 too rarely selected: " + count0);
        assertTrue(count1 > 100, "validator 1 too rarely selected: " + count1);
    }

    @Test
    public void proposerSelectionDeterministic() {
        List<StakeRecord> validators = new ArrayList<>();
        validators.add(new StakeRecord(new byte[32], StakeService.MIN_STAKE, null));
        validators.add(new StakeRecord(new byte[32], StakeService.MIN_STAKE, null));
        byte[] mix = Sha256Hash.of("mix".getBytes()).getBytes();
        long a = SlotService.selectProposerForSlot(42, validators, mix);
        long b = SlotService.selectProposerForSlot(42, validators, mix);
        assertEquals(a, b);
    }

    // ---- 1.3: reorg-safe checkpoint invalidation ----

    @Test
    public void checkpointInvalidationReDerivesAtAndAboveEpoch() {
        CasperService c = new CasperService();
        CasperService.Checkpoint cp5 = c.ensureCheckpoint(5L, h(5));
        CasperService.Checkpoint cp6 = c.ensureCheckpoint(6L, h(6));
        assertSame(cp6, c.ensureCheckpoint(6L, h(6)), "checkpoint is cached");

        c.invalidateCheckpointsFrom(6L, null);

        assertNotSame(cp6, c.ensureCheckpoint(6L, h(6)), "epoch 6 re-derived after invalidation");
        assertSame(cp5, c.ensureCheckpoint(5L, h(5)), "epoch 5 (below floor) is preserved");
    }

    @Test
    public void checkpointInvalidationPreservesGenesis() {
        CasperService c = new CasperService();
        c.ensureCheckpoint(0L, h(0));
        assertTrue(c.isCheckpointFinalized(0));

        c.invalidateCheckpointsFrom(1L, null);

        assertTrue(c.isCheckpointFinalized(0), "genesis checkpoint survives invalidation");
    }

    @Test
    public void checkpointInvalidationNeverDropsFinalized() {
        // A finalized checkpoint is the immutable anchor. A sweep from a low
        // floor (e.g. epoch 1 after a fork reconciliation) must NOT drop it —
        // dropping it collapsed the anchor to genesis (justifiedEpoch flip).
        CasperService c = new CasperService();
        CasperService.Checkpoint cp10 = c.ensureCheckpoint(10L, h(10));
        cp10.finalized = true;

        c.invalidateCheckpointsFrom(1L, null);

        assertSame(cp10, c.ensureCheckpoint(10L, h(10)),
                "finalized checkpoint survives a low-floor invalidation");
        assertTrue(c.isCheckpointFinalized(10), "finalized flag preserved");
    }

    // ---- stall liveness: canonical-epoch fallback for attestation targets ----

    @Test
    public void highestCanonicalEpochIsEmptyWhenNoCheckpoints() {
        CasperService c = new CasperService();
        assertEquals(-1L, c.highestCanonicalEpoch(), "no canonical checkpoint yet");
    }

    @Test
    public void highestCanonicalEpochTracksCacheAndInvalidation() {
        CasperService c = new CasperService();
        c.ensureCheckpoint(4L, h(4));
        c.ensureCheckpoint(7L, h(7));
        assertEquals(7L, c.highestCanonicalEpoch(), "highest cached epoch wins");

        c.invalidateCheckpointsFrom(7L, null);
        assertEquals(4L, c.highestCanonicalEpoch(), "invalidated epoch no longer canonical");
    }

    // ---- invalid-sibling quarantine: fork choice must drop a block that
    //      failed reward verification (else the same unconfirmable winner is
    //      re-selected every tick and the confirmed chain wedges) ----

    @Test
    public void rejectedBlockIsQuarantined() {
        GhostService g = new GhostService();
        Sha256Hash bad = h(77);
        assertFalse(g.isRejected(bad), "not rejected before rejectBlock");
        g.rejectBlock(bad);
        assertTrue(g.isRejected(bad), "rejected after rejectBlock");
        g.rejectBlock(null);
        assertFalse(g.isRejected(h(78)), "unrelated blocks stay selectable");
    }

    // ---- deterministic store-derived attestation target ----

    @Test
    public void highestConfirmableEpochIsZeroCappedAndStoreSafe() {
        CasperService c = new CasperService();
        // No store / no derivable boundary: deterministic floor is genesis.
        assertEquals(0L, c.highestConfirmableEpoch(null, 5), "no store → epoch 0");
        assertEquals(0L, c.highestConfirmableEpoch(null, 0), "zero cap → epoch 0");
    }

    @Test
    public void canonicalCheckpointIsTheCachedHashOnly() {
        CasperService c = new CasperService();
        CasperService.Checkpoint cp = c.ensureCheckpoint(2L, h(2));
        assertTrue(c.isCanonicalCheckpoint(2L, cp.getBlockHash()));
        assertFalse(c.isCanonicalCheckpoint(2L, h(99)), "a different hash at the same epoch is not canonical");
        assertFalse(c.isCanonicalCheckpoint(3L, cp.getBlockHash()), "uncached epoch is not canonical");
    }

    // ---- Inclusion commitment: deterministic attestation root ----

    @Test
    public void attestationRootIsOrderIndependent() {
        AttestationData a = att(1, 0, 0, h(1), h(1));
        AttestationData b = att(2, 0, 0, h(2), h(2));

        List<AttestationData> ab = new ArrayList<>(List.of(a, b));
        List<AttestationData> ba = new ArrayList<>(List.of(b, a));

        assertEquals(CasperService.computeAttestationRoot(ab),
                CasperService.computeAttestationRoot(ba),
                "root must not depend on input order");
    }

    @Test
    public void attestationRootEmptyAndDistinct() {
        assertEquals(Sha256Hash.ZERO_HASH, CasperService.computeAttestationRoot(List.of()));
        assertEquals(Sha256Hash.ZERO_HASH, CasperService.computeAttestationRoot(null));

        AttestationData a = att(1, 0, 0, h(1), h(1));
        AttestationData b = att(2, 0, 0, h(2), h(2));
        assertFalse(CasperService.computeAttestationRoot(List.of(a))
                .equals(CasperService.computeAttestationRoot(List.of(b))),
                "different sets yield different roots");
    }

    @Test
    public void slotDataRoundTripsEmbeddedAttestations() throws Exception {
        SlotData sd = new SlotData(1, 0, 0, h(1));
        List<AttestationData> list = new ArrayList<>(List.of(att(2, 0, 0, h(2), h(2)),
                att(3, 0, 0, h(3), h(3))));
        sd.setAttestations(list);
        sd.setAttestationRoot(CasperService.computeAttestationRoot(list));

        byte[] json = net.bigtangle.utils.Json.jsonmapper().writeValueAsBytes(sd);
        SlotData back = net.bigtangle.utils.Json.jsonmapper().readValue(json, SlotData.class);

        assertEquals(2, back.getAttestations().size(), "embedded attestations survive JSON round-trip");
        assertEquals(CasperService.computeAttestationRoot(back.getAttestations()),
                back.getAttestationRoot(), "root still matches after round-trip");
    }

    @Test
    public void attestationBlsSignatureVerifiesAndDetectsTamper() {
        PQKey key = PQKey.createNew();
        AttestationData a = att(1, 0, 0, h(1), h(1));
        a.setValidatorPubkey(key.getPubKey());
        a.setBlsPubkey(RandaoService.blsPubkey(key));
        a.setSignature(RandaoService.blsSign(key, a.getMessageHash().getBytes()));
        assertTrue(a.verifySignature(), "a BLS-signed attestation must verify");

        // Tampered signature must fail (this is what verifyEmbeddedAttestations
        // and slashing-proof validation rely on).
        byte[] sig = a.getSignature().clone();
        sig[0] ^= 1;
        AttestationData b = att(1, 0, 0, h(1), h(1));
        b.setValidatorPubkey(key.getPubKey());
        b.setBlsPubkey(RandaoService.blsPubkey(key));
        b.setSignature(sig);
        assertFalse(b.verifySignature(), "a tampered signature must not verify");

        // Unsigned attestation must not verify.
        AttestationData c = att(1, 0, 0, h(1), h(1));
        c.setValidatorPubkey(key.getPubKey());
        c.setBlsPubkey(RandaoService.blsPubkey(key));
        assertFalse(c.verifySignature(), "an unsigned attestation must not verify");
    }

    // ---- Per-beacon attestation cap: bounded beacon size ----

    @Test
    public void attestationCapKeepsNewestAndIsDeterministic() {
        int cap = CasperService.MAX_ATTESTATIONS_PER_BEACON;
        List<AttestationData> many = new ArrayList<>();
        for (int i = 0; i < cap + 50; i++) {
            // Slots ascend with i; pubkey hex descends so the tie-break is
            // exercised within the same slot.
            AttestationData a = att(i, 0, i / 32, h(i), h(i));
            a.setValidatorPubkey(new byte[] {(byte) (cap - i), 1});
            many.add(a);
        }

        List<AttestationData> capped = CasperService.capAttestations(many);
        assertEquals(cap, capped.size(), "cap bounds the embedded set");
        long minSlot = capped.stream().mapToLong(AttestationData::getSlot).min().orElse(-1);
        assertEquals(50, minSlot, "the NEWEST slots are kept, oldest dropped");

        // Deterministic regardless of input order (the commitment root must
        // always match the embedded set).
        java.util.Collections.reverse(many);
        assertEquals(CasperService.computeAttestationRoot(capped),
                CasperService.computeAttestationRoot(CasperService.capAttestations(many)),
                "capped selection must be order-independent");
    }

    @Test
    public void attestationCapBelowLimitIsIdentity() {
        List<AttestationData> few = List.of(att(1, 0, 0, h(1), h(1)), att(2, 0, 0, h(2), h(2)));
        assertSame(few, CasperService.capAttestations(few), "under the cap the list passes through");
        assertNull(CasperService.capAttestations(null));
    }

    // ---- Finality lag: votes are never withheld, whatever the justified lag ----

    @Test
    public void finalityLaggingDetectsOnlyLargeTrail() {
        // Justified within LAG (8) of the chain epoch: not lagging.
        assertFalse(ValidatorDutyService.isFinalityLagging(895, 900));
        assertFalse(ValidatorDutyService.isFinalityLagging(892, 900));
        assertFalse(ValidatorDutyService.isFinalityLagging(0, 900), "genesis source is never lagging");
        // Trailing by more than LAG: lagging (but votes continue — see attest()).
        assertTrue(ValidatorDutyService.isFinalityLagging(891, 900));
        assertTrue(ValidatorDutyService.isFinalityLagging(365, 900));
    }
}
