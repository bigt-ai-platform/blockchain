package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.server.service.RandaoService;
import net.bigtai.store.BlockStoreInterface;

/**
 * H11 commit–reveal anti-grind: the seed for a slot is read from the boundary
 * block's PRE-boundary ancestry. Two candidate boundary blocks with different
 * hashes/contents but the same parent therefore cannot select a different
 * seed — the boundary proposer cannot shop for a favourable proposer.
 */
class RandaoBoundaryProposerCannotChooseSeedTest {

    private BootstrapWindowTestSupport support;
    private BlockStoreInterface store;

    @BeforeEach
    void setUp() {
        support = new BootstrapWindowTestSupport();
        store = support.store();
    }

    @Test
    void twoCandidateBoundaryBlocksWithTheSameAncestryCannotChooseTheSeed() throws Exception {
        PQKey keyA = support.earlyRandaoValidator(4, 7_000);
        PQKey keyB = support.earlyRandaoValidator(4, 8_000);
        support.addSeed(keyA, 1_000);
        support.addSeed(keyB, 1_000);

        // Production-shaped chain: per-slot beacons through epoch 6, with the
        // commit/reveal votes embedded one slot after each assigned slot.
        Block tip = support.chainWithRandao(6, keyA, keyB);
        long slot = 6 * support.spe + 1;
        Sha256Hash canonicalBoundary = RandaoService.boundaryHashForAncestry(tip, slot, support.spe,
                store);
        assertNotNull(canonicalBoundary, "precondition: the slot has a boundary beacon");

        // The boundary block is the last beacon of epoch 4; its parent is the
        // block every candidate boundary shares.
        Block sharedParent = support.blockAtSlot(4 * support.spe + support.spe - 2);
        assertNotNull(sharedParent, "precondition: the boundary parent is in the fixture");
        long boundaryChainlength = 4 * support.spe + support.spe - 1;
        Block competingBoundary = support.beacon(sharedParent, 4 * support.spe + support.spe - 1,
                boundaryChainlength, 92_001);
        Block competingAnchor = support.beacon(competingBoundary, 5 * support.spe,
                boundaryChainlength + 1, 92_002);

        Sha256Hash competingBoundaryHash = RandaoService.boundaryHashForAncestry(competingAnchor,
                slot, support.spe, store);
        assertNotEquals(canonicalBoundary.toString(), competingBoundaryHash.toString(),
                "precondition: the two candidate boundary blocks have different hashes");

        byte[] canonicalSeed = RandaoService.seedForAncestry(tip, slot, support.spe, store);
        byte[] competingSeed = RandaoService.seedForAncestry(competingAnchor, slot, support.spe, store);

        assertArrayEquals(canonicalSeed, competingSeed,
                "H11: the boundary block's bytes must not select the seed");
        assertNotEquals(canonicalBoundary.toString(), Sha256Hash.wrap(canonicalSeed).toString(),
                "H11: a commit/reveal set exists, so the seed is not the boundary hash");
        assertNotEquals(competingBoundaryHash.toString(), Sha256Hash.wrap(competingSeed).toString(),
                "H11: the competing boundary hash must not be the seed either");
    }

    /**
     * 2026-12-22 review item 36: with no commit/reveal set the seed used to be
     * the boundary block hash, so the boundary proposer could grind its own
     * block bytes. The fallback is now mixed from the PRE-boundary anchor,
     * which two competing boundary blocks share.
     */
    @Test
    void withoutACommitmentSetTheBoundaryBytesCannotChooseTheSeed() throws Exception {
        // No validators => no votes => no commit/reveal set on the ancestry.
        Block tip = support.chainWithRandao(6);
        long slot = 6 * support.spe + 1;

        Block sharedParent = support.blockAtSlot(4 * support.spe + support.spe - 2);
        assertNotNull(sharedParent, "precondition: the boundary parent is in the fixture");
        long boundaryChainlength = 4 * support.spe + support.spe - 1;
        Block competingBoundary = support.beacon(sharedParent, 4 * support.spe + support.spe - 1,
                boundaryChainlength, 93_001);
        Block competingAnchor = support.beacon(competingBoundary, 5 * support.spe,
                boundaryChainlength + 1, 93_002);

        byte[] canonicalSeed = RandaoService.seedForAncestry(tip, slot, support.spe, store);
        byte[] competingSeed = RandaoService.seedForAncestry(competingAnchor, slot, support.spe, store);

        assertArrayEquals(canonicalSeed, competingSeed,
                "item 36: the no-commitment fallback must not commit to the boundary block bytes");
        assertNotEquals(RandaoService.boundaryHashForAncestry(tip, slot, support.spe, store).toString(),
                Sha256Hash.wrap(canonicalSeed).toString(),
                "item 36: the fallback is no longer the boundary hash");
    }
}
