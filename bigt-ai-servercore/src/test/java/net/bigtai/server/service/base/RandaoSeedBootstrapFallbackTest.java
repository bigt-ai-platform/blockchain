package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.Collections;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.server.service.RandaoService;
import net.bigtai.store.BlockStoreInterface;

/**
 * H11: before the ancestry has any commit/reveal set for the boundary epoch, the
 * bootstrap fallback is derived from the PRE-boundary reward anchor — a CHAIN
 * fact, not the boundary block's own bytes (2026-12-22 item 36), and never this
 * node's {@code randao/fseed}/{@code fsep} or wall clock. Once the
 * commit–reveal carrier exists on the ancestry it takes over.
 */
class RandaoSeedBootstrapFallbackTest {

    private BootstrapWindowTestSupport support;
    private BlockStoreInterface store;

    @BeforeEach
    void setUp() {
        support = new BootstrapWindowTestSupport();
        store = support.store();
    }

    @Test
    void beforeFinalityTheSeedIsTheChainBoundaryAndIgnoresLocalFseed() throws Exception {
        Block prev = support.genesis;
        Block b4 = null;
        for (int epoch = 1; epoch <= 6; epoch++) {
            Block b = support.beacon(prev, epoch * support.spe, epoch * support.spe, epoch,
                    Collections.emptyList());
            if (epoch == 4) {
                b4 = b;
            }
            prev = b;
        }
        Block tip = prev;
        long slot = 6 * support.spe + 1;

        // A local finalized marker must not enter the seed.
        support.pos.put("randao/fseed", Sha256Hash.of(new byte[] { 1, 2, 3 }).getBytes());
        support.pos.put("randao/fsep", "5".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        Sha256Hash boundary = RandaoService.boundaryHashForAncestry(tip, slot, support.spe, store);
        assertEquals(b4.getHash(), boundary, "precondition: the epoch-4 beacon is the boundary");

        byte[] seed = RandaoService.seedForAncestry(tip, slot, support.spe, store);
        org.junit.jupiter.api.Assertions.assertFalse(
                java.util.Arrays.equals(b4.getHash().getBytes(), seed),
                "item 36: the fallback must not be the boundary hash its proposer can grind");
        org.junit.jupiter.api.Assertions.assertFalse(
                java.util.Arrays.equals(seed, Sha256Hash.of(new byte[] { 1, 2, 3 }).getBytes()),
                "the node-local randao/fseed must never drive the seed");
    }

    @Test
    void theFallbackIsStableForEveryAnchorAboveTheBoundary() throws Exception {
        Block prev = support.genesis;
        for (int epoch = 1; epoch <= 6; epoch++) {
            prev = support.beacon(prev, epoch * support.spe, epoch * support.spe, epoch,
                    Collections.emptyList());
        }
        long slot = 6 * support.spe + 1;
        byte[] fromTip = RandaoService.seedForAncestry(prev, slot, support.spe, store);
        Block later = support.beacon(prev, 7 * support.spe, 7 * support.spe, 5_000,
                Collections.emptyList());
        byte[] fromLater = RandaoService.seedForAncestry(later, slot, support.spe, store);

        assertArrayEquals(fromTip, fromLater,
                "the pre-finality fallback is a chain fact independent of the local tip");
    }
}
