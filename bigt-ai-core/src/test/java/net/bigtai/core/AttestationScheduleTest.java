package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class AttestationScheduleTest {

    private static byte[] key(int marker) {
        byte[] key = new byte[32];
        key[0] = (byte) (marker >>> 24);
        key[1] = (byte) (marker >>> 16);
        key[2] = (byte) (marker >>> 8);
        key[3] = (byte) marker;
        for (int i = 4; i < key.length; i++) {
            key[i] = (byte) (marker * 17 + i);
        }
        return key;
    }

    private static List<byte[]> keys(int count) {
        List<byte[]> keys = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            keys.add(key(i));
        }
        return keys;
    }

    @Test
    void n1024IsExactlyBalancedAt128PerSlot() {
        byte[] seed = Sha256Hash.of("finalized-epoch-seed".getBytes(StandardCharsets.UTF_8)).getBytes();
        List<byte[]> active = keys(1024);
        Map<String, Long> byKey = AttestationSchedule.slotByPubkey(active, 7L, 8L, seed);
        long[] counts = new long[8];
        for (long slot : byKey.values()) {
            assertTrue(slot >= 7L * 8L && slot < 8L * 8L);
            counts[(int) (slot % 8L)]++;
        }
        for (int i = 0; i < counts.length; i++) {
            assertEquals(128L, counts[i], "slot " + i);
        }
        // Input order must not change the schedule.
        Collections.reverse(active);
        assertEquals(byKey, AttestationSchedule.slotByPubkey(active, 7L, 8L, seed));
    }

    @Test
    void n2048WithSixteenSlotsIsAlsoExactlyBalanced() {
        byte[] seed = Sha256Hash.of("n2048".getBytes(StandardCharsets.UTF_8)).getBytes();
        List<AttestationSchedule.Assignment> schedule =
                AttestationSchedule.assignments(keys(2048), 0L, 16L, seed);
        assertEquals(2048, schedule.size());
        assertEquals(2048, new HashSet<>(schedule.stream().map(AttestationSchedule.Assignment::pubkeyHex).toList()).size());
        long[] counts = new long[16];
        for (AttestationSchedule.Assignment a : schedule) {
            counts[(int) (a.slot() % 16L)]++;
        }
        for (long count : counts) {
            assertEquals(128L, count);
        }
        for (int i = 0; i < schedule.size(); i++) {
            if (i > 0) {
                assertTrue(schedule.get(i - 1).slot() <= schedule.get(i).slot(),
                        "sorted by slot");
                if (schedule.get(i - 1).slot() == schedule.get(i).slot()) {
                    assertTrue(schedule.get(i - 1).rank() < schedule.get(i).rank(),
                            "same slot sorted by rank");
                }
            }
        }
    }

    @Test
    void remainderSlotsDifferByAtMostOne() {
        byte[] seed = Sha256Hash.of("short".getBytes(StandardCharsets.UTF_8)).getBytes();
        Map<String, Long> byKey = AttestationSchedule.slotByPubkey(keys(10), 2L, 8L, seed);
        long[] counts = new long[8];
        for (long slot : byKey.values()) {
            counts[(int) (slot % 8L)]++;
        }
        int twos = 0;
        for (long count : counts) {
            assertTrue(count == 1 || count == 2, "balanced remainder: " + count);
            if (count == 2) {
                twos++;
            }
        }
        assertEquals(2, twos);
    }

    @Test
    void seedAndEpochChangeAssignmentAndTargetMustBeActive() {
        List<byte[]> active = keys(32);
        byte[] seed1 = Sha256Hash.of("seed1".getBytes(StandardCharsets.UTF_8)).getBytes();
        byte[] seed2 = Sha256Hash.of("seed2".getBytes(StandardCharsets.UTF_8)).getBytes();
        Map<String, Long> one = AttestationSchedule.slotByPubkey(active, 1L, 8L, seed1);
        Map<String, Long> two = AttestationSchedule.slotByPubkey(active, 1L, 8L, seed2);
        Map<String, Long> otherEpoch = AttestationSchedule.slotByPubkey(active, 2L, 8L, seed1);
        assertFalse(one.equals(two), "chain-derived seed must rotate slots");
        assertFalse(one.equals(otherEpoch), "epoch must advance the absolute slot range");
        byte[] target = active.get(3);
        assertEquals(one.get(Utils.HEX.encode(target)), AttestationSchedule.assignedSlot(
                target, 1L, 8L, seed1, active));
        assertEquals(-1L, AttestationSchedule.assignedSlot(key(999), 1L, 8L, seed1, active));
        assertEquals(-1L, AttestationSchedule.assignedSlot(target, 1L, 8L, seed1, List.of()));
    }

    @Test
    void duplicatesAreRejectedAndEmptySetIsSafe() {
        List<byte[]> duplicate = new ArrayList<>(List.of(key(1), key(1)));
        assertThrows(IllegalArgumentException.class,
                () -> AttestationSchedule.assignments(duplicate, 0L, 8L, new byte[32]));
        assertTrue(AttestationSchedule.assignments(List.of(), 0L, 8L, new byte[32]).isEmpty());
        assertThrows(IllegalArgumentException.class,
                () -> AttestationSchedule.assignments(keys(2), 0L, 0L, new byte[32]));
    }
}
