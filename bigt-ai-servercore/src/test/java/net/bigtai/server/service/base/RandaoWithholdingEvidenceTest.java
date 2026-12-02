package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.server.service.RandaoService;
import net.bigtai.server.service.SlashingService;

/**
 * H11 missing-reveal DETECTION (2026-12-02). No consensus rule reads these
 * markers and no value moves; the tests pin the evidence boundary so a future
 * penalty cannot be built on a wider (and unsafe) predicate.
 *
 * <p>The only evidence is a commitment-bearing validator whose INCLUDED
 * boundary attestation omits, or corrupts, the matching reveal. A validator
 * whose boundary attestation was censored has no included vote and is never
 * marked; a validator with no prior commitment is never marked.
 */
class RandaoWithholdingEvidenceTest {

    private static final long BOUNDARY_EPOCH = 4;
    private static final int LAST_EPOCH = 6;

    private static String pk(PQKey key) {
        return Utils.HEX.encode(key.getPubKey());
    }

    private static AttestationData att(PQKey key, long targetEpoch, Sha256Hash head,
            byte[] commitment, byte[] reveal) {
        AttestationData a = new AttestationData();
        a.setSlot(targetEpoch * 32 + 1);
        a.setEpoch(targetEpoch);
        a.setSourceEpoch(Math.max(0, targetEpoch - 1));
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(head);
        a.setTargetCheckpoint(head);
        a.setValidatorPubkey(key.getPubKey());
        a.setRandaoCommitment(commitment);
        a.setRandaoReveal(reveal);
        return a;
    }

    private static Map<String, byte[]> override(String key, byte[] value) {
        Map<String, byte[]> m = new HashMap<>();
        m.put(key, value);
        return m;
    }

    private static PQKey seeded(BootstrapWindowTestSupport support, int start) {
        PQKey key = support.earlyRandaoValidator(BOUNDARY_EPOCH, start);
        support.addSeed(key, 1_000);
        return key;
    }

    private static Set<String> withheldAfterSeed(BootstrapWindowTestSupport support, Block tip) {
        long slot = LAST_EPOCH * support.spe + 1;
        byte[] seed = RandaoService.seedForAncestry(tip, slot, support.spe, support.store());
        assertNotNull(seed, "the fixture must derive an election seed");
        return RandaoService.withheldAtBoundary(BOUNDARY_EPOCH, support.store());
    }

    @Test
    void aValidRevealIsNotEvidence() throws Exception {
        BootstrapWindowTestSupport support = new BootstrapWindowTestSupport();
        PQKey a = seeded(support, 5_000);
        PQKey b = seeded(support, 6_000);
        Block tip = support.chainWithRandao(LAST_EPOCH, a, b);

        assertTrue(withheldAfterSeed(support, tip).isEmpty(),
                "a commitment plus its matching reveal is honest");
    }

    @Test
    void anIncludedEmptyRevealIsRecorded() throws Exception {
        BootstrapWindowTestSupport support = new BootstrapWindowTestSupport();
        PQKey a = seeded(support, 5_000);
        PQKey b = seeded(support, 6_000);
        // b signs an included attestation for the boundary epoch with no reveal.
        Block tip = support.chainWithRandao(LAST_EPOCH, null,
                override(pk(b) + ":" + BOUNDARY_EPOCH, null), a, b);

        assertEquals(Set.of(pk(b)), withheldAfterSeed(support, tip),
                "an included empty reveal after a commitment is evidence");
        // The durable row is what an operator/penalty pass would read.
        String row = "withheld_" + String.format("%010d", BOUNDARY_EPOCH) + "_" + pk(b);
        assertEquals("empty", new String(support.store().getPosState("randao", row)));
    }

    @Test
    void anIncludedInvalidRevealIsRecorded() throws Exception {
        BootstrapWindowTestSupport support = new BootstrapWindowTestSupport();
        PQKey a = seeded(support, 5_000);
        PQKey b = seeded(support, 6_000);
        Block tip = support.chainWithRandao(LAST_EPOCH, null,
                override(pk(b) + ":" + BOUNDARY_EPOCH,
                        Sha256Hash.of(new byte[] { 7, 7, 7 }).getBytes()), a, b);

        assertEquals(Set.of(pk(b)), withheldAfterSeed(support, tip),
                "a present but non-matching reveal has the same effect as withholding");
    }

    @Test
    void aCensoredBoundaryVoteIsNotEvidence() throws Exception {
        BootstrapWindowTestSupport support = new BootstrapWindowTestSupport();
        PQKey a = seeded(support, 5_000);
        PQKey b = seeded(support, 6_000);
        // b committed to the boundary epoch from epoch 3, but its epoch-4
        // attestation is dropped: no included boundary vote at all.
        Block tip = support.chainWithRandao(LAST_EPOCH, null,
                override(pk(b) + ":" + BOUNDARY_EPOCH, null),
                Set.of(pk(b) + ":" + BOUNDARY_EPOCH), a, b);

        assertTrue(withheldAfterSeed(support, tip).isEmpty(),
                "a censored boundary vote must never become evidence");
    }

    @Test
    void missingCommitmentIsNotEvidence() throws Exception {
        BootstrapWindowTestSupport support = new BootstrapWindowTestSupport();
        PQKey a = seeded(support, 5_000);
        PQKey b = seeded(support, 6_000);
        // No commitment for the boundary epoch (carried by epoch 3), and an
        // empty reveal at the boundary: nothing was promised, so nothing is
        // withheld.
        Block tip = support.chainWithRandao(LAST_EPOCH,
                override(pk(b) + ":" + BOUNDARY_EPOCH, null),
                override(pk(b) + ":" + BOUNDARY_EPOCH, null), a, b);

        assertTrue(withheldAfterSeed(support, tip).isEmpty(),
                "a validator with no prior commitment cannot withhold");
    }

    @Test
    void theOffencePredicateIsExact() {
        PQKey key = PQKey.createNew();
        long epoch = 7;
        byte[] secret = RandaoService.randaoSecret(RandaoService.validatorSeedMaterial(key), epoch);
        byte[] commitment = RandaoService.randaoCommitment(secret, key.getPubKey(), epoch);
        Sha256Hash head = Sha256Hash.of(new byte[] { 1 });

        AttestationData prev = att(key, epoch - 1, head, commitment, null);
        AttestationData honest = att(key, epoch, head, null, secret);
        AttestationData empty = att(key, epoch, head, null, null);
        AttestationData invalid = att(key, epoch, head, null, new byte[] { 9 });
        AttestationData noCommitment = att(key, epoch - 1, head, null, null);

        assertFalse(RandaoService.isWithholding(prev, honest), "a matching reveal is honest");
        assertTrue(RandaoService.isWithholding(prev, empty), "an omitted reveal is the offence");
        assertTrue(RandaoService.isWithholding(prev, invalid), "a non-matching reveal is the offence");
        assertFalse(RandaoService.isWithholding(noCommitment, empty), "nothing was promised");
        assertFalse(RandaoService.isWithholding(prev, att(key, epoch + 1, head, null, null)),
                "only the epoch the commitment targets is covered");
        assertFalse(RandaoService.isWithholding(prev, att(PQKey.createNew(), epoch, head, null, null)),
                "different validators are unrelated");
        assertFalse(RandaoService.isWithholding(empty, prev), "the predicate is directional");
    }

    @Test
    void theSlashingHistoryDetectsTheOffence() {
        SlashingService slashing = new SlashingService();
        PQKey offender = PQKey.createNew();
        PQKey honest = PQKey.createNew();
        long epoch = 7;
        Sha256Hash head = Sha256Hash.of(new byte[] { 2 });

        byte[] offenderSecret = RandaoService.randaoSecret(
                RandaoService.validatorSeedMaterial(offender), epoch);
        AttestationData offenderPrev = att(offender, epoch - 1, head,
                RandaoService.randaoCommitment(offenderSecret, offender.getPubKey(), epoch), null);
        AttestationData offenderCur = att(offender, epoch, head, null, null);

        byte[] honestSecret = RandaoService.randaoSecret(
                RandaoService.validatorSeedMaterial(honest), epoch);
        AttestationData honestPrev = att(honest, epoch - 1, head,
                RandaoService.randaoCommitment(honestSecret, honest.getPubKey(), epoch), null);
        AttestationData honestCur = att(honest, epoch, head, null, honestSecret);

        assertNull(slashing.checkRandaoWithholding(offenderPrev), "the commitment alone is not evidence");
        assertEquals(offenderPrev.getTargetEpoch(),
                slashing.checkRandaoWithholding(offenderCur).getTargetEpoch(),
                "the prior commitment attestation is the evidence");

        assertNull(slashing.checkRandaoWithholding(honestPrev));
        assertNull(slashing.checkRandaoWithholding(honestCur), "a revealed validator is not evidence");
    }

    @Test
    void detectionIsDeterministicAcrossNodes() throws Exception {
        // Two independent fixtures with the same validators: the evidence is a
        // function of the chain, not of local delivery order or state. The
        // second derivation may be served from the process-wide seed cache; it
        // must still persist its own store's rows.
        BootstrapWindowTestSupport first = new BootstrapWindowTestSupport();
        PQKey a1 = seeded(first, 5_000);
        PQKey b1 = seeded(first, 6_000);
        Block tip1 = first.chainWithRandao(LAST_EPOCH, null,
                override(pk(b1) + ":" + BOUNDARY_EPOCH, null), a1, b1);

        BootstrapWindowTestSupport second = new BootstrapWindowTestSupport();
        PQKey a2 = seeded(second, 5_000);
        PQKey b2 = seeded(second, 6_000);
        Block tip2 = second.chainWithRandao(LAST_EPOCH, null,
                override(pk(b2) + ":" + BOUNDARY_EPOCH, null), a2, b2);

        assertEquals(Set.of(pk(b1)), withheldAfterSeed(first, tip1));
        assertEquals(Set.of(pk(b2)), withheldAfterSeed(second, tip2));
        assertEquals(withheldAfterSeed(first, tip1), withheldAfterSeed(second, tip2),
                "every node with the same boundary ancestry derives the same evidence");
    }
}
