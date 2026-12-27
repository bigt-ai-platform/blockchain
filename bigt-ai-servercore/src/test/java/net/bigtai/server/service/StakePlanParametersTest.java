package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.core.StakeWeights;

/** Fixed 100B staking plan parameters and derived consensus windows. */
class StakePlanParametersTest {

    @Test
    void fixedSupplyStakeParametersAreThePlanValues() {
        assertEquals(BigInteger.valueOf(1_000_000_000_000L), StakeService.MIN_STAKE);
        assertEquals(BigInteger.valueOf(32_000_000_000_000L),
                StakeService.MAX_EFFECTIVE_BALANCE);
        assertEquals(1_024, StakeWeights.MAX_ACTIVE_VALIDATORS);
        assertEquals(256L, StakeWeights.SEAT_LEASE_EPOCHS);
        assertEquals(500, StakeWeights.HYSTERESIS_BPS);
        assertEquals(4, StakeWeights.churnLimit(StakeWeights.MAX_ACTIVE_VALIDATORS));
        assertEquals(5L, StakeService.MAX_SEED_LOOKAHEAD + 1);
    }

    @Test
    void correlationWindowEqualsWithdrawalDelay() {
        assertEquals(1_024L, StakeService.withdrawalDelayEpochs(8));
        assertEquals(StakeService.withdrawalDelayEpochs(8),
                StakeService.correlationPenaltyWindowEpochs(8));
        assertEquals(2_048L, StakeService.correlationPenaltyWindowEpochs(4));
        assertEquals(StakeService.MIN_PER_EPOCH_CHURN_LIMIT,
                StakeService.churnLimit(StakeWeights.MAX_ACTIVE_VALIDATORS));
    }
}
