package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;

/**
 * Critical 1 (2026-12-19 review): a confirmed initial issuance could be copied
 * into a new TOKEN_CREATION block and minted again, because an index-0 issuance
 * had no conflict point. The rule: an initial issuance is unique per
 * {@code (tokenid, index 0)}; a later block carrying the same issuance is
 * invalid unless the previously confirmed issuer IS this block (a re-validation
 * of the same block must stay idempotent).
 */
class TokenInitialIssuanceUniquenessTest {

    @Test
    void aRepeatedIssuanceFromAnotherBlockIsADuplicate() {
        assertTrue(ServiceBaseCheck.duplicateInitialIssuance(
                Sha256Hash.of("issuer".getBytes()), Sha256Hash.of("replay".getBytes())));
    }

    @Test
    void revalidatingTheSameBlockIsNotADuplicate() {
        Sha256Hash same = Sha256Hash.of("issuer".getBytes());
        assertFalse(ServiceBaseCheck.duplicateInitialIssuance(same, same));
    }

    @Test
    void theFirstIssuanceIsNotADuplicate() {
        assertFalse(ServiceBaseCheck.duplicateInitialIssuance(null, Sha256Hash.of("first".getBytes())));
    }
}
