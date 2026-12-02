package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.Utils;
import net.bigtai.server.service.RandaoService;

/**
 * H11 commit–reveal: a reveal that is not the preimage of its prior commitment
 * is ignored. It contributes no entropy and cannot move the seed, so it is
 * indistinguishable from a validator that withheld its reveal. This keeps the
 * commitment set — fixed before the epoch — authoritative.
 */
class RandaoRevealMustMatchCommitmentTest {

    private static final long TARGET_EPOCH = 4;

    private static Map<String, byte[]> perKey(PQKey... keys) {
        Map<String, byte[]> m = new HashMap<>();
        for (PQKey key : keys) {
            m.put(Utils.HEX.encode(key.getPubKey()) + ":" + TARGET_EPOCH, null);
        }
        return m;
    }

    private static Map<String, byte[]> wrongReveals(PQKey... keys) {
        Map<String, byte[]> m = new HashMap<>();
        for (PQKey key : keys) {
            m.put(Utils.HEX.encode(key.getPubKey()) + ":" + TARGET_EPOCH,
                    net.bigtai.core.Sha256Hash.of(new byte[] { 9, 9, 9 }).getBytes());
        }
        return m;
    }

    @Test
    void aMismatchedRevealContributesNothingAndCannotMoveTheSeed() throws Exception {
        BootstrapWindowTestSupport seedSupport = new BootstrapWindowTestSupport();
        PQKey keyA = seedSupport.earlyRandaoValidator(TARGET_EPOCH, 5_000);
        PQKey keyB = seedSupport.earlyRandaoValidator(TARGET_EPOCH, 6_000);

        BootstrapWindowTestSupport valid = new BootstrapWindowTestSupport();
        valid.addSeed(keyA, 1_000);
        valid.addSeed(keyB, 1_000);
        Block validTip = valid.chainWithRandao(6, keyA, keyB);

        BootstrapWindowTestSupport mismatched = new BootstrapWindowTestSupport();
        mismatched.addSeed(keyA, 1_000);
        mismatched.addSeed(keyB, 1_000);
        Block mismatchedTip = mismatched.chainWithRandao(6, null, wrongReveals(keyA, keyB), keyA, keyB);

        BootstrapWindowTestSupport missing = new BootstrapWindowTestSupport();
        missing.addSeed(keyA, 1_000);
        missing.addSeed(keyB, 1_000);
        Block missingTip = missing.chainWithRandao(6, null, perKey(keyA, keyB), keyA, keyB);

        long slot = 6 * valid.spe + 1;
        byte[] validSeed = RandaoService.seedForAncestry(validTip, slot, valid.spe, valid.store());
        byte[] mismatchedSeed = RandaoService.seedForAncestry(mismatchedTip, slot, mismatched.spe,
                mismatched.store());
        byte[] missingSeed = RandaoService.seedForAncestry(missingTip, slot, missing.spe, missing.store());

        assertArrayEquals(missingSeed, mismatchedSeed,
                "H11: a reveal that does not match its commitment must contribute nothing");
        assertFalse(java.util.Arrays.equals(validSeed, missingSeed),
                "H11: a valid reveal must contribute entropy to the seed");
    }
}
