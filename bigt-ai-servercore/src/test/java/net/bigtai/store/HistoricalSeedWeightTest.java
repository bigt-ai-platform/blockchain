package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

/**
 * F6 (2026-12-18 review): a genesis seed that re-stakes keeps activation 0 but
 * its row amount becomes the NEW bond. A weight read for an epoch before the
 * replacing STAKE must therefore use the genesis weight, not the later one, or
 * an old epoch's weight changes retroactively and two nodes can disagree about
 * whether it was justified.
 */
class HistoricalSeedWeightTest {

    private static final BigInteger GENESIS = BigInteger.valueOf(100);
    private static final BigInteger RESTAKED = BigInteger.valueOf(250);

    @Test
    void anEpochBeforeTheRestakeUsesTheGenesisWeight() {
        assertEquals(GENESIS,
                DatabaseFullBlockStore.historicalSeedWeight(GENESIS, 5L, 2L, RESTAKED));
    }

    @Test
    void theRestakeEpochAndLaterUseTheCurrentRow() {
        assertNull(DatabaseFullBlockStore.historicalSeedWeight(GENESIS, 5L, 5L, RESTAKED));
        assertNull(DatabaseFullBlockStore.historicalSeedWeight(GENESIS, 5L, 9L, RESTAKED));
    }

    @Test
    void aRecordWithNoGenesisAmountIsLeftAlone() {
        assertNull(DatabaseFullBlockStore.historicalSeedWeight(null, 5L, 2L, RESTAKED));
    }
}
