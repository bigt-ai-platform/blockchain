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
 * H11 commit–reveal: the epoch seed is a pure function of the ancestry's
 * commit/reveal set. Two stores holding the same blocks derive the same seed,
 * and a node whose local tip is different (but shares the boundary ancestry)
 * derives the same seed too.
 */
class RandaoCommitRevealDeterminismTest {

    private BootstrapWindowTestSupport support;

    @BeforeEach
    void setUp() {
        support = new BootstrapWindowTestSupport();
    }

    @Test
    void twoStoresWithTheSameCommitRevealAncestryDeriveTheSameSeed() throws Exception {
        PQKey keyA = support.earlyRandaoValidator(4, 1_000);
        PQKey keyB = support.earlyRandaoValidator(4, 2_000);
        support.addSeed(keyA, 1_000);
        support.addSeed(keyB, 1_000);

        Block tip = support.chainWithRandao(6, keyA, keyB);
        long slot = 6 * support.spe + 1;

        BlockStoreInterface first = support.store();
        BlockStoreInterface second = support.store();
        Sha256Hash boundary = RandaoService.boundaryHashForAncestry(tip, slot, support.spe, first);
        assertNotNull(boundary, "precondition: the slot has a commit/reveal boundary");

        byte[] seedFirst = RandaoService.seedForAncestry(tip, slot, support.spe, first);
        byte[] seedSecond = RandaoService.seedForAncestry(tip, slot, support.spe, second);

        assertArrayEquals(seedFirst, seedSecond,
                "H11: two stores over the same commit/reveal ancestry must derive the same seed");
        assertNotEquals(boundary.toString(), Sha256Hash.wrap(seedFirst).toString(),
                "H11: a commit/reveal set exists, so the seed must not be the bare boundary hash");
    }

    @Test
    void aNodeWithADifferentLocalTipDerivesTheSameSeed() throws Exception {
        PQKey keyA = support.earlyRandaoValidator(4, 3_000);
        PQKey keyB = support.earlyRandaoValidator(4, 4_000);
        support.addSeed(keyA, 1_000);
        support.addSeed(keyB, 1_000);

        Block tip = support.chainWithRandao(6, keyA, keyB);
        long slot = 6 * support.spe + 1;
        BlockStoreInterface store = support.store();

        byte[] fromTip = RandaoService.seedForAncestry(tip, slot, support.spe, store);

        // A different local tip above the same boundary (a sibling branch that
        // shares every block the seed reads).
        Block differentTip = support.beacon(tip, 7 * support.spe, 7 * support.spe, 91_001);
        byte[] fromDifferentTip = RandaoService.seedForAncestry(differentTip, slot, support.spe, store);

        assertArrayEquals(fromTip, fromDifferentTip,
                "H11: a node's local tip must not change the seed for the same boundary ancestry");
    }
}
