package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.Collections;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.server.service.RandaoService;
import net.bigtai.store.BlockStoreInterface;

/**
 * H11 (2026-12-01 review): a proposer must NOT be able to choose the election
 * seed by varying the boundary block. Two candidate boundary blocks with
 * different hashes and identical finalized attestations on their shared ancestry
 * must yield the SAME seed — the seed is a function of the finalizing signatures,
 * not of the boundary bytes.
 *
 * <p>Red against the old rule: the seed was the candidate boundary hash, so the
 * two candidates let a proposer shop for a favourable proposer.
 */
class RandaoSeedUnpredictableToProposerTest {

    private BootstrapWindowTestSupport support;
    private BlockStoreInterface store;

    @BeforeEach
    void setUp() {
        support = new BootstrapWindowTestSupport();
        store = support.store();
    }

    @Test
    void twoCandidateBoundaryBlocksCannotChooseTheSeed() throws Exception {
        PQKey keyA = PQKey.createNew();
        PQKey keyB = PQKey.createNew();
        support.addSeed(keyA, 1_000);
        support.addSeed(keyB, 1_000);

        // b1..b6; b3 carries the votes that finalize epoch 1.
        Block tip = support.chainWithFinalityAtEpochOne(6, keyA, keyB);
        Block b3 = support.lastVoteBlock;

        // The canonical boundary for a slot in epoch 6 is the epoch-4 beacon.
        // Create a competing epoch-4 boundary on the SAME parent (b3), then an
        // anchor above it so the election walks to the competing boundary.
        Block competingBoundary = support.beacon(b3, 4 * support.spe, 4 * support.spe, 9_001,
                Collections.emptyList());
        Block competingAnchor = support.beacon(competingBoundary, 5 * support.spe, 5 * support.spe,
                9_002, Collections.emptyList());

        long slot = 6 * support.spe + 1;
        Sha256Hash canonicalBoundary = RandaoService.boundaryHashForAncestry(tip, slot, support.spe, store);
        Sha256Hash competingBoundaryHash = RandaoService.boundaryHashForAncestry(competingAnchor, slot,
                support.spe, store);
        assertNotEquals(canonicalBoundary.toString(), competingBoundaryHash.toString(),
                "precondition: the two candidate boundary blocks have different hashes");

        byte[] canonicalSeed = RandaoService.seedForAncestry(tip, slot, support.spe, store);
        byte[] competingSeed = RandaoService.seedForAncestry(competingAnchor, slot, support.spe, store);

        assertArrayEquals(canonicalSeed, competingSeed,
                "H11: the boundary block's bytes must not select the seed");
        assertNotEquals(canonicalBoundary.toString(), Sha256Hash.wrap(canonicalSeed).toString(),
                "H11: the seed must not be the boundary hash");
        assertNotEquals(competingBoundaryHash.toString(), Sha256Hash.wrap(competingSeed).toString(),
                "H11: the seed must not be the competing boundary hash");
    }
}
