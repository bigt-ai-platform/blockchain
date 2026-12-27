package net.bigtai.server.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.layer0.params.Layer0Params;
import net.bigtai.layer0.params.Layer0TestParams;
import net.bigtai.params.TestParams;

/**
 * 2026-12-20 review items 12 and 13: the consensus slot interval, single
 * proposer mode and minimum fee are CHAIN parameters. A node-local property may
 * only confirm a production value — two nodes with different properties must
 * fail startup instead of forking. Test params are a disposable harness chain.
 */
class ChainClockConfigurationTest {

    @Test
    void l0ProductionValuesAreFixed() {
        Layer0Params params = new Layer0Params();
        assertEquals(12_000L, params.getSlotIntervalMs());
        assertFalse(params.isSingleProposer());
        assertTrue(params.isFeeScheduleActive());
        assertEquals(500_000L, params.getDefaultFee());
        assertEquals(500_000L, params.getFeeSchedule().getBaseFee());
        assertEquals(10_000L, params.getFeeSchedule().getFeeRatePerKb());
    }

    @Test
    void aMatchingPropertyConfirmsTheProductionValue() {
        Layer0Params params = (Layer0Params) ChainClockConfiguration.apply(
                new Layer0Params(), false, 12_000L, false);
        assertEquals(12_000L, params.getSlotIntervalMs());
        assertFalse(params.isSingleProposer());
    }

    @Test
    void aDisagreeingSlotIntervalFailsStartup() {
        assertThrows(IllegalStateException.class,
                () -> ChainClockConfiguration.apply(new Layer0Params(), false, 6_000L, false));
    }

    @Test
    void aDisagreeingElectionModeFailsStartup() {
        assertThrows(IllegalStateException.class,
                () -> ChainClockConfiguration.apply(new Layer0Params(), false, 12_000L, true));
    }

    @Test
    void aTestChainTakesItsLaunchValues() {
        Layer0TestParams params = (Layer0TestParams) ChainClockConfiguration.apply(
                new Layer0TestParams(), true, 6_000L, true);
        assertEquals(6_000L, params.getSlotIntervalMs());
        assertTrue(params.isSingleProposer());
    }

    @Test
    void theForkOrderLeadIsFixedByTheProductionParams() {
        String previous = System.getProperty("pos.forkOrderLengthLead");
        System.setProperty("pos.forkOrderLengthLead", "999");
        try {
            assertEquals(128L, new Layer0Params().getForkOrderLengthLead(),
                    "the node-local property must not change a consensus lead");
        } finally {
            if (previous == null) {
                System.clearProperty("pos.forkOrderLengthLead");
            } else {
                System.setProperty("pos.forkOrderLengthLead", previous);
            }
        }
    }

    @Test
    void theGenericTestParamsStillTakeTheLaunchValues() {
        TestParams params = (TestParams) ChainClockConfiguration.apply(
                new TestParams(), true, 4_000L, false);
        assertEquals(4_000L, params.getSlotIntervalMs());
    }
}
