package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

/**
 * Phase 6c part 2: the bounded leak replay compounds in epoch order, skips
 * voters, and never goes below zero.
 */
class InactivityLeakReplayTest {

    @Test
    void appliesInEpochOrderAndSkipsVoters() {
        Map<String, BigInteger> amounts = Map.of(
                "a", BigInteger.valueOf(1000),
                "b", BigInteger.valueOf(1000));

        List<InactivityLeakReplay.EpochLeak> leaks = List.of(
                new InactivityLeakReplay.EpochLeak(2,
                        Map.of("b", BigInteger.valueOf(984), "c", BigInteger.valueOf(500)),
                        Set.of(), 1L, 32L),
                new InactivityLeakReplay.EpochLeak(1,
                        Map.of("a", BigInteger.valueOf(1000), "b", BigInteger.valueOf(1000)),
                        Set.of("a"), 1L, 32L));

        Map<String, BigInteger> reduced = InactivityLeakReplay.reduce(amounts, leaks);

        // Epoch 1: a is a voter (untouched); b 1000 -> 984.
        // Epoch 2: b 984 -> 968; c is not in the read and is ignored.
        assertEquals(BigInteger.valueOf(1000), reduced.get("a"));
        assertEquals(BigInteger.valueOf(968), reduced.get("b"));
        assertEquals(null, reduced.get("c"));
    }

    @Test
    void neverGoesBelowZeroAndIgnoresDuplicateEpochs() {
        Map<String, BigInteger> amounts = Map.of("tiny", BigInteger.ONE);
        List<InactivityLeakReplay.EpochLeak> leaks = List.of(
                new InactivityLeakReplay.EpochLeak(5, Map.of("tiny", BigInteger.ONE), Set.of(), 1L, 32L),
                // A duplicate epoch is a caller bug and must not reduce twice.
                new InactivityLeakReplay.EpochLeak(5, Map.of("tiny", BigInteger.ONE), Set.of(), 1L, 32L));

        Map<String, BigInteger> reduced = InactivityLeakReplay.reduce(amounts, leaks);
        assertEquals(BigInteger.ZERO, reduced.get("tiny"));
    }
}
