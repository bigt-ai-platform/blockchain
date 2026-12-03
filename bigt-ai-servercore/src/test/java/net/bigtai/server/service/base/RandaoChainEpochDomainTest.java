package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.server.service.RandaoService;
import net.bigtai.store.BlockStoreInterface;

/**
 * H1 (2026-12-03 review): commit/reveal epochs are CHAIN epochs
 * (chainlength / slotsPerEpoch), while {@code boundaryEpochForSlot} is a
 * SLOT-domain epoch. On a real chain the wall-clock slot is millions of epochs
 * ahead of chainlength, so the old lookup never found a commitment: the seed
 * silently fell back to the boundary hash while missing-reveal slashing still
 * applied.
 *
 * <p>The fixture keeps chainlength local and shifts the slots by 2,000,000
 * epochs, exactly the production shape.
 */
class RandaoChainEpochDomainTest {

    @Test
    void theCommitRevealEpochComesFromTheBoundaryChainlengthNotTheSlotEpoch() throws Exception {
        BootstrapWindowTestSupport support = new BootstrapWindowTestSupport();
        support.slotEpochOffset = 2_000_000L;
        PQKey keyA = support.earlyRandaoValidator(4, 21_000);
        PQKey keyB = support.earlyRandaoValidator(4, 22_000);
        support.addSeed(keyA, 1_000);
        support.addSeed(keyB, 1_000);

        Block tip = support.chainWithRandao(6, keyA, keyB);
        long slot = (6 + support.slotEpochOffset) * support.spe + 1;
        BlockStoreInterface store = support.store();

        Sha256Hash boundary = RandaoService.boundaryHashForAncestry(tip, slot, support.spe, store);
        assertNotNull(boundary, "precondition: the slot has a boundary beacon");

        byte[] seed = RandaoService.seedForAncestry(tip, slot, support.spe, store);
        assertNotEquals(boundary.toString(), Sha256Hash.wrap(seed).toString(),
                "H1: a commit/reveal set exists at the CHAIN boundary epoch, so the seed must "
                        + "not be the bare boundary hash");
    }

    @Test
    void twoStoresOverTheSameChainDeriveTheSameSeed() throws Exception {
        BootstrapWindowTestSupport support = new BootstrapWindowTestSupport();
        support.slotEpochOffset = 2_000_000L;
        PQKey keyA = support.earlyRandaoValidator(4, 23_000);
        PQKey keyB = support.earlyRandaoValidator(4, 24_000);
        support.addSeed(keyA, 1_000);
        support.addSeed(keyB, 1_000);
        Block tip = support.chainWithRandao(6, keyA, keyB);
        long slot = (6 + support.slotEpochOffset) * support.spe + 1;

        byte[] first = RandaoService.seedForAncestry(tip, slot, support.spe, support.store());
        byte[] second = RandaoService.seedForAncestry(tip, slot, support.spe, support.store());
        assertArrayEquals(first, second,
                "H1: the commit/reveal seed must be identical on two stores holding the same chain");
    }
}
