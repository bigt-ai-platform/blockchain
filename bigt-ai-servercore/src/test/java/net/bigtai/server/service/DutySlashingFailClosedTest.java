package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;

/**
 * Phase A #6 (2026-12-19 review): proposal/attestation slashing protection was
 * fail-open — a failed duty-state read or write left the guard believing there
 * was no prior signature, so a restart could double-sign. It must fail CLOSED
 * until the state is known again.
 */
class DutySlashingFailClosedTest {

    private final Sha256Hash head = Sha256Hash.of("head".getBytes());
    private final Sha256Hash target = Sha256Hash.of("target".getBytes());

    @Test
    void anUnreadableDutyStateRefusesToSign() {
        ValidatorDutyService duty = new ValidatorDutyService();
        duty.markDutyStateUnreliable();
        assertFalse(duty.mayPropose(10), "a proposal must not be signed without known duty state");
        assertFalse(duty.mayAttest(10, head, target), "an attestation must not be signed either");
    }

    @Test
    void aKnownDutyStateRestoresNormalSigning() {
        ValidatorDutyService duty = new ValidatorDutyService();
        duty.markDutyStateUnreliable();
        duty.markDutyStateReliable();
        assertTrue(duty.mayPropose(10));
        assertTrue(duty.mayAttest(10, head, target));
    }
}
