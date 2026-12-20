package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.core.StakeRecord;

/**
 * 2026-12-21 review item 34: applyStakeBlock silently rejects a STAKE for a
 * slashed/exiting key or one that re-points the withdrawal credentials. The
 * verifier now applies the same rule, so such a block is Invalid instead of
 * confirming with no effect.
 */
class StakeLifecycleRejectionTest {

    private static final byte[] CREDS = new byte[] { 1, 2, 3 };

    @Test
    void aSlashedOrExitingRowIsRejected() {
        StakeRecord slashed = new StakeRecord(new byte[] { 9 }, BigInteger.TEN, CREDS);
        slashed.setSlashed(true);
        assertTrue(ServiceBaseCheck.stakeLifecycleRejects(slashed, CREDS));

        StakeRecord exiting = new StakeRecord(new byte[] { 9 }, BigInteger.TEN, CREDS);
        exiting.setExiting(true);
        assertTrue(ServiceBaseCheck.stakeLifecycleRejects(exiting, CREDS));
        assertFalse(ServiceBaseCheck.stakeLifecycleRejects(exiting, new byte[] { 4, 5, 6 }, true),
                "a branch-accepted re-stake after a finalized release starts a new generation");
        assertTrue(ServiceBaseCheck.stakeLifecycleRejects(slashed, CREDS, true),
                "a slashed generation can never be replaced by a re-stake");
    }

    @Test
    void aCredentialChangeIsRejectedButAGenesisSeedMayBeReplaced() {
        StakeRecord row = new StakeRecord(new byte[] { 9 }, BigInteger.TEN, CREDS);
        row.setActivatedEpoch(0);
        assertTrue(ServiceBaseCheck.stakeLifecycleRejects(row, new byte[] { 4, 5, 6 }));
        assertFalse(ServiceBaseCheck.stakeLifecycleRejects(row, CREDS));
        assertFalse(ServiceBaseCheck.stakeLifecycleRejects(null, CREDS));
    }
}
