package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;

/**
 * H-9: finality commits justification only onto the block it counted. The
 * cached checkpoint is re-rooted IN PLACE by the repair path, so the counted
 * hash is captured before the vote sums and re-checked at commit time.
 */
class CheckpointCountedHashTest {

    @Test
    void aRerootedCheckpointIsNoLongerTheOneThatWasCounted() throws Exception {
        Sha256Hash counted = Sha256Hash.of("counted-checkpoint".getBytes());
        Sha256Hash rerooted = Sha256Hash.of("rerooted-boundary".getBytes());
        CasperService.Checkpoint cp = new CasperService.Checkpoint(counted, 3);

        assertTrue(CasperService.checkpointStillCounted(cp, 3, counted),
                "an untouched checkpoint is still the counted one");

        setBlockHash(cp, rerooted);
        assertFalse(CasperService.checkpointStillCounted(cp, 3, counted),
                "an in-place re-root must invalidate the counted-hash certificate");

        assertTrue(CasperService.checkpointStillCounted(cp, 3, rerooted),
                "a fresh evaluation re-captures the new hash");
        assertFalse(CasperService.checkpointStillCounted(cp, 2, rerooted),
                "an epoch mismatch is not the same checkpoint");
        assertFalse(CasperService.checkpointStillCounted(cp, 3, null),
                "a null counted hash never certifies");
        assertFalse(CasperService.checkpointStillCounted(null, 3, rerooted),
                "a missing checkpoint never certifies");
    }

    private static void setBlockHash(CasperService.Checkpoint cp, Sha256Hash hash) throws Exception {
        Field f = CasperService.Checkpoint.class.getDeclaredField("blockHash");
        f.setAccessible(true);
        f.set(cp, hash);
    }
}
