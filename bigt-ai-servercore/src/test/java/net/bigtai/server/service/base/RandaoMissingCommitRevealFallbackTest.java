package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.Collections;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.server.service.RandaoService;
import net.bigtai.store.BlockStoreInterface;

/**
 * H11 commit–reveal fallback: when the boundary's pre-boundary ancestry has no
 * commit/reveal set for that epoch (pre-first-epoch or a cold start), the seed is
 * derived from the boundary's COMMITTED pre-boundary hash (2026-12-22 item 36),
 * never the boundary block's own grindable bytes, a wall-clock value, or this
 * node's {@code randao/fseed}.
 */
class RandaoMissingCommitRevealFallbackTest {

    private BootstrapWindowTestSupport support;
    private BlockStoreInterface store;

    @BeforeEach
    void setUp() {
        support = new BootstrapWindowTestSupport();
        store = support.store();
    }

    @Test
    void beforeAnyCommitRevealTheChainBoundaryIsUsed() throws Exception {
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
        long slot = 6 * support.spe + 1;

        // A node-local finalized marker must not enter the seed.
        support.pos.put("randao/fseed", Sha256Hash.of(new byte[] { 1, 2, 3 }).getBytes());
        support.pos.put("randao/fsep", "5".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        Sha256Hash boundary = RandaoService.boundaryHashForAncestry(prev, slot, support.spe, store);
        assertEquals(b4.getHash(), boundary, "precondition: the epoch-4 beacon is the boundary");

        byte[] seed = RandaoService.seedForAncestry(prev, slot, support.spe, store);
        assertFalse(java.util.Arrays.equals(b4.getHash().getBytes(), seed),
                "item 36: the fallback must not be the boundary hash its proposer can grind");
        assertFalse(java.util.Arrays.equals(seed, Sha256Hash.of(new byte[] { 1, 2, 3 }).getBytes()),
                "the node-local randao/fseed must never drive the seed");
    }

    @Test
    void aMissingPreBoundaryBlockFallsBackInsteadOfUsingAPartialSet() throws Exception {
        PQKey keyA = support.earlyRandaoValidator(4, 15_000);
        PQKey keyB = support.earlyRandaoValidator(4, 16_000);
        support.addSeed(keyA, 1_000);
        support.addSeed(keyB, 1_000);
        Block tip = support.chainWithRandao(6, keyA, keyB);
        long slot = 6 * support.spe + 1;
        Sha256Hash boundary = RandaoService.boundaryHashForAncestry(tip, slot, support.spe, store);

        // Drop a block from epoch 4 that the boundary block's reward ancestry
        // traverses but the boundary-resolution walk does not: the seed must not
        // be derived from the remaining partial attestation set.
        Block missing = support.blockAtSlot(4 * support.spe + 10);
        support.blocks.remove(missing.getHash());

        // 2026-12-23 review item 20: a missing pre-boundary block is missing
        // chain state, not "no commit/reveal set". Defer instead of electing a
        // different proposer on this node only.
        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.server.data.TransientCheckException.class,
                () -> RandaoService.seedForAncestry(tip, slot, support.spe, store));
    }

    @Test
    void finalizedAncestryWithoutCommitRevealFallsBackToTheBoundaryHash() throws Exception {
        PQKey keyA = PQKey.createNew();
        PQKey keyB = PQKey.createNew();
        support.addSeed(keyA, 1_000);
        support.addSeed(keyB, 1_000);

        // Finality exists on the ancestry, but no validator carried a RANDAO
        // commitment/reveal: the commit–reveal set is empty, so the documented
        // chain fallback applies rather than a signature-derived mix.
        Block tip = support.chainWithFinalityAtEpochOne(6, keyA, keyB);
        long slot = 6 * support.spe + 1;
        Sha256Hash boundary = RandaoService.boundaryHashForAncestry(tip, slot, support.spe, store);
        assertEquals(support.blockAtSlot(4 * support.spe).getHash(), boundary,
                "precondition: the epoch-4 beacon is the boundary");

        byte[] seed = RandaoService.seedForAncestry(tip, slot, support.spe, store);
        assertFalse(java.util.Arrays.equals(boundary.getBytes(), seed),
                "item 36: no commit/reveal set must not fall back to the boundary hash");
    }
}
