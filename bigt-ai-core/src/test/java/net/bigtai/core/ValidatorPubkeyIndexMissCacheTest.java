package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * V5 (2026-12-05 review): a junk beacon can reference random attester hash160s.
 * A miss must not walk the stake table on every retry, but a key registered
 * after the miss must still resolve.
 */
class ValidatorPubkeyIndexMissCacheTest {

    @AfterEach
    void tearDown() {
        ValidatorPubkeyIndex.clear();
        ValidatorPubkeyIndex.setFallback(null);
    }

    /**
     * VAL-4 (review 2026-12-05): a failed lookup is missing state, not a miss.
     * It must propagate and must not be cached, so the retry reaches the store.
     */
    @Test
    void aFailedLookupPropagatesAndIsNotMemoizedAsAMiss() {
        AtomicInteger lookups = new AtomicInteger();
        ValidatorPubkeyIndex.setFallback(hash -> {
            lookups.incrementAndGet();
            throw new PubkeyLookupException("store unavailable", new RuntimeException("db down"));
        });
        byte[] hash = Utils.sha256hash160(new byte[] { 4, 3, 2, 1 });

        org.junit.jupiter.api.Assertions.assertThrows(PubkeyLookupException.class,
                () -> ValidatorPubkeyIndex.resolve(hash));
        org.junit.jupiter.api.Assertions.assertThrows(PubkeyLookupException.class,
                () -> ValidatorPubkeyIndex.resolve(hash));
        assertEquals(2, lookups.get(), "a failed lookup must not be cached as a miss");
    }

    @Test
    void aRepeatedMissIsCachedButALaterRegistrationStillResolves() {
        AtomicInteger lookups = new AtomicInteger();
        ValidatorPubkeyIndex.setFallback(hash -> {
            lookups.incrementAndGet();
            return null;
        });
        byte[] missing = Utils.sha256hash160(new byte[] { 1, 2, 3, 4 });

        assertNull(ValidatorPubkeyIndex.resolve(missing));
        assertNull(ValidatorPubkeyIndex.resolve(missing));
        assertEquals(1, lookups.get(), "a repeated miss must not hit the store again");

        byte[] full = new byte[] { 9, 8, 7, 6, 5 };
        ValidatorPubkeyIndex.register(full);
        assertArrayEquals(full, ValidatorPubkeyIndex.resolve(Utils.sha256hash160(full)),
                "registration must win over a cached miss");
    }
}
