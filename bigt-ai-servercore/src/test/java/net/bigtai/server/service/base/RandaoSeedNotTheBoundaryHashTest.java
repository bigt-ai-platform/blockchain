package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.server.service.RandaoService;
import net.bigtai.store.BlockStoreInterface;

/**
 * H11 (2026-12-01 review): once the ancestry has a finalized epoch, the
 * proposer-election seed is NOT the boundary block hash. It mixes the finalized
 * checkpoint with the ML-DSA signatures that finalized it, so the proposer of
 * the boundary block cannot grind the seed by choosing its hash/contents.
 *
 * <p>Red against the old rule: the seed was exactly the boundary beacon's hash,
 * and changing an attestation signature (which changes the finalizing set) left
 * the seed untouched.
 */
class RandaoSeedNotTheBoundaryHashTest {

    private BootstrapWindowTestSupport support;
    private BlockStoreInterface store;

    @BeforeEach
    void setUp() {
        support = new BootstrapWindowTestSupport();
        store = support.store();
    }

    @Test
    void finalizedAncestrySeedIsTheSignatureMixNotTheBoundaryHash() throws Exception {
        PQKey keyA = PQKey.createNew();
        PQKey keyB = PQKey.createNew();
        support.addSeed(keyA, 1_000);
        support.addSeed(keyB, 1_000);

        Block tip = support.chainWithFinalityAtEpochOne(6, keyA, keyB);
        long slot = 6 * support.spe + 1;
        Sha256Hash boundary = RandaoService.boundaryHashForAncestry(tip, slot, support.spe, store);
        assertNotNull(boundary, "precondition: the slot has a boundary beacon");

        byte[] seed = RandaoService.seedForAncestry(tip, slot, support.spe, store);

        assertNotEquals(boundary.toString(), Sha256Hash.wrap(seed).toString(),
                "H11: a finalized ancestry must not use the boundary block hash as the seed");
    }

    @Test
    void changingAnAttestationSignatureChangesTheSeed() throws Exception {
        PQKey keyA = PQKey.createNew();
        PQKey keyB = PQKey.createNew();

        // Two otherwise identical finalized chains whose finalizing votes carry
        // DIFFERENT (still valid) validator signatures.
        BootstrapWindowTestSupport first = new BootstrapWindowTestSupport();
        first.addSeed(keyA, 1_000);
        first.addSeed(keyB, 1_000);
        Block tipFirst = first.chainWithFinalityAtEpochOne(6, keyA, keyB);

        BootstrapWindowTestSupport second = new BootstrapWindowTestSupport();
        second.addSeed(keyA, 1_000);
        second.addSeed(keyB, 1_000);
        Block tipSecond = second.chainWithFinalityAtEpochOne(6, 7L, keyA, keyB);

        // Precondition: the two fixtures really differ.
        assertFalse(tipFirst.getHash().equals(tipSecond.getHash()),
                "precondition: different signatures produce different blocks");

        long slot = 6 * support.spe + 1;
        byte[] seedFirst = RandaoService.seedForAncestry(tipFirst, slot, support.spe, first.store());
        byte[] seedSecond = RandaoService.seedForAncestry(tipSecond, slot, support.spe, second.store());

        assertFalse(java.util.Arrays.equals(seedFirst, seedSecond),
                "H11: the seed must depend on the finalizing validator signatures");
    }

}
