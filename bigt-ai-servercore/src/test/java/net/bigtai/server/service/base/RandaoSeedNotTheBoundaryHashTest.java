package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.server.service.RandaoService;
import net.bigtai.store.BlockStoreInterface;

/**
 * H11 commit–reveal: when the boundary ancestry carries a commit/reveal set,
 * the election seed is the epoch mix, NOT the boundary block hash. Changing the
 * committed value changes the seed (the commitment set is an input).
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
    void commitRevealSeedIsNotTheBoundaryHash() throws Exception {
        PQKey keyA = support.earlyRandaoValidator(4, 11_000);
        PQKey keyB = support.earlyRandaoValidator(4, 12_000);
        support.addSeed(keyA, 1_000);
        support.addSeed(keyB, 1_000);

        Block tip = support.chainWithRandao(6, keyA, keyB);
        long slot = 6 * support.spe + 1;
        Sha256Hash boundary = RandaoService.boundaryHashForAncestry(tip, slot, support.spe, store);
        assertNotNull(boundary, "precondition: the slot has a boundary beacon");

        byte[] seed = RandaoService.seedForAncestry(tip, slot, support.spe, store);

        assertNotEquals(boundary.toString(), Sha256Hash.wrap(seed).toString(),
                "H11: a commit/reveal ancestry must not use the boundary block hash as the seed");
    }

    @Test
    void changingACommitmentChangesTheSeed() throws Exception {
        PQKey keyA = support.earlyRandaoValidator(4, 13_000);
        PQKey keyB = support.earlyRandaoValidator(4, 14_000);

        BootstrapWindowTestSupport first = new BootstrapWindowTestSupport();
        first.addSeed(keyA, 1_000);
        first.addSeed(keyB, 1_000);
        Block tipFirst = first.chainWithRandao(6, keyA, keyB);

        Map<String, byte[]> tampered = new HashMap<>();
        tampered.put(Utils.HEX.encode(keyA.getPubKey()) + ":4",
                Sha256Hash.of(new byte[] { 4, 2 }).getBytes());
        BootstrapWindowTestSupport second = new BootstrapWindowTestSupport();
        second.addSeed(keyA, 1_000);
        second.addSeed(keyB, 1_000);
        Block tipSecond = second.chainWithRandao(6, tampered, null, keyA, keyB);

        long slot = 6 * support.spe + 1;
        byte[] seedFirst = RandaoService.seedForAncestry(tipFirst, slot, support.spe, first.store());
        byte[] seedSecond = RandaoService.seedForAncestry(tipSecond, slot, support.spe, second.store());

        assertFalse(java.util.Arrays.equals(seedFirst, seedSecond),
                "H11: the committed set must be an input to the seed");
    }
}
