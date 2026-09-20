package net.bigtangle.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.Sha256Hash;
import net.bigtangle.server.data.SolidityState;

/**
 * A non-success solidity state on a winning beacon must be retryable whenever
 * it names something to fetch or wait for — a missing DAG parent, or a
 * dependency that is present but not yet solid. Only a genuine Invalid state
 * (no dependency to fetch) is a real consensus failure.
 *
 * <p>Regression for the L0 wedge: a node whose winning beacon was valid but
 * locally unsolid (solid=1) rejected it as non-retryable and, in builds with
 * the fork-choice quarantine, permanently quarantined the block and froze the
 * node behind a beacon the rest of the mesh had already confirmed.
 */
public class ServiceVerifyRewardRetryableTest {

    private static Sha256Hash h(int b) {
        return Sha256Hash.of(new byte[] { (byte) b });
    }

    @Test
    public void missingDependencyStatesAreRetryable() {
        assertTrue(ServiceVerifyReward.isRetryableMissingDependency(SolidityState.from(h(1), true)),
                "directly missing predecessor must be retryable");
        assertTrue(ServiceVerifyReward.isRetryableMissingDependency(SolidityState.from(h(2), false)),
                "non-directly missing predecessor must be retryable");
        assertTrue(ServiceVerifyReward.isRetryableMissingDependency(SolidityState.fromMissingCalculation(h(3))),
                "unsolid predecessor (MissingCalculation) must be retryable");
        assertTrue(ServiceVerifyReward
                .isRetryableMissingDependency(new SolidityState(SolidityState.State.Invalid, h(4), false)),
                "Invalid that still names a dependency to fetch is retryable");
    }

    @Test
    public void bareInvalidIsNotRetryable() {
        assertFalse(ServiceVerifyReward.isRetryableMissingDependency(SolidityState.getFailState()),
                "genuine Invalid with no dependency to fetch must stay non-retryable");
    }
}
