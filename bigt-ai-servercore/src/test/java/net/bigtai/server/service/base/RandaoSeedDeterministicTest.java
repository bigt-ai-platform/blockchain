package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.server.service.RandaoService;
import net.bigtai.store.BlockStoreInterface;

/**
 * H11: the election seed is a pure function of the beacon ancestry. Two stores
 * that hold the same blocks (two views of one chain, e.g. a proposer and a
 * verifier) must derive byte-identical seeds from real ancestry reads.
 */
class RandaoSeedDeterministicTest {

    private BootstrapWindowTestSupport support;

    @BeforeEach
    void setUp() {
        support = new BootstrapWindowTestSupport();
    }

    @Test
    void twoStoresWithTheSameFinalizedAncestryDeriveTheSameSeed() throws Exception {
        PQKey keyA = PQKey.createNew();
        PQKey keyB = PQKey.createNew();
        support.addSeed(keyA, 1_000);
        support.addSeed(keyB, 1_000);

        Block tip = support.chainWithFinalityAtEpochOne(6, keyA, keyB);
        long slot = 6 * support.spe + 1;

        BlockStoreInterface first = support.store();
        BlockStoreInterface second = support.store();

        Sha256Hash boundaryFirst = RandaoService.boundaryHashForAncestry(tip, slot, support.spe, first);
        Sha256Hash boundarySecond = RandaoService.boundaryHashForAncestry(tip, slot, support.spe, second);
        assertNotNull(boundaryFirst, "precondition: a boundary beacon exists");
        assertNotNull(boundarySecond, "precondition: a boundary beacon exists");

        byte[] seedFirst = RandaoService.seedForAncestry(tip, slot, support.spe, first);
        byte[] seedSecond = RandaoService.seedForAncestry(tip, slot, support.spe, second);

        assertArrayEquals(seedFirst, seedSecond,
                "two stores over the same finalized ancestry must derive the same seed");
    }

    @Test
    void blocksAboveTheBoundaryDoNotChangeTheSeed() throws Exception {
        PQKey keyA = PQKey.createNew();
        PQKey keyB = PQKey.createNew();
        support.addSeed(keyA, 1_000);
        support.addSeed(keyB, 1_000);

        Block tip = support.chainWithFinalityAtEpochOne(6, keyA, keyB);
        long slot = 6 * support.spe + 1;
        BlockStoreInterface store = support.store();

        byte[] fromTip = RandaoService.seedForAncestry(tip, slot, support.spe, store);
        // An anchor also above the boundary (a sibling one epoch later) must
        // still resolve the same fixed boundary. Build it on the same parent.
        Block anchorAbove = support.beacon(tip, 7 * support.spe, 7 * support.spe, 4242);
        byte[] fromLater = RandaoService.seedForAncestry(anchorAbove, slot, support.spe, store);

        assertArrayEquals(fromTip, fromLater,
                "blocks above the boundary must not move the slot's seed");
    }
}
