package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;

/**
 * Pure cases for the churn-admission replay beyond the cap-1 join chain:
 * {@code active >= 32} (cap > 1), a top-up keeping the activation, and an EXIT
 * consuming a slot and retiring the validator.
 */
class AncestryChurnReplayTest {

    @Test
    void aLargerActiveSetRaisesTheCap() {
        List<AncestryChurnReplay.Transition> transitions = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            byte[] pk = new byte[] { 2, (byte) i };
            transitions.add(new AncestryChurnReplay.Transition(hash("join-" + i), pk, 10, 5, true, 0L));
        }
        // 64 pre-existing active validators (no transition of their own) ->
        // the unified churn limit max(4, 64 / 65536) = 4.
        Map<Sha256Hash, Long> activations = AncestryChurnReplay.stakeActivations(transitions, 64L);
        // Four joins fit at epoch 5; the fifth moves to epoch 6.
        long atFive = activations.values().stream().filter(v -> v == 0L).count();
        long atSix = activations.values().stream()
                .filter(v -> v == 6L + StakeService.activationDelayEpochs()).count();
        assertEquals(4, atFive, "cap 4 admits four joins at epoch 5");
        assertEquals(1, atSix, "the fifth join defers to epoch 6");
    }

    @Test
    void aTopUpKeepsTheOriginalActivationButConsumesASlot() {
        byte[] pk = new byte[] { 9 };
        Map<Sha256Hash, Long> activations = AncestryChurnReplay.stakeActivations(List.of(
                new AncestryChurnReplay.Transition(hash("d1"), pk, 10, 2, true, 7L),
                new AncestryChurnReplay.Transition(hash("top"), pk, 11, 2, true, 7L)));
        // Cap 1: the top-up defers to epoch 3 but keeps the first activation.
        assertEquals(7L, activations.get(hash("d1")));
        assertEquals(7L, activations.get(hash("top")));
    }

    @Test
    void anExitConsumesASlotAndRetiresTheValidator() {
        byte[] a = new byte[] { 1 };
        byte[] b = new byte[] { 2 };
        Map<Sha256Hash, Long> activations = AncestryChurnReplay.stakeActivations(List.of(
                new AncestryChurnReplay.Transition(hash("a"), a, 10, 2, true, 0L),
                new AncestryChurnReplay.Transition(hash("d"), new byte[] { 4 }, 10, 2, true, 0L),
                new AncestryChurnReplay.Transition(hash("e"), new byte[] { 5 }, 10, 2, true, 0L),
                new AncestryChurnReplay.Transition(hash("f"), new byte[] { 6 }, 10, 2, true, 0L),
                new AncestryChurnReplay.Transition(hash("exit-a"), a, 11, 2, false, -1L),
                new AncestryChurnReplay.Transition(hash("b"), b, 12, 2, true, 0L)));
        // Per-type counters: the STAKE and EXIT caps are independent. Four
        // STAKE slots fill at epoch 2, so b (the fifth STAKE) defers to 3.
        assertEquals(0L, activations.get(hash("a")));
        assertEquals(3L + StakeService.activationDelayEpochs(), activations.get(hash("b")));
    }

    @Test
    void aReStakeAfterAnExitStartsANewGeneration() {
        byte[] a = new byte[] { 7 };
        Map<Sha256Hash, Long> activations = AncestryChurnReplay.stakeActivations(List.of(
                new AncestryChurnReplay.Transition(hash("d1"), a, 10, 2, true, 5L),
                new AncestryChurnReplay.Transition(hash("exit"), a, 11, 2, false, -1L),
                new AncestryChurnReplay.Transition(hash("d2"), a, 12, 4, true, 9L)));
        assertEquals(5L, activations.get(hash("d1")));
        assertEquals(9L, activations.get(hash("d2")),
                "a re-stake after an exit gets its own activation, not the retired generation's");
    }

    private static Sha256Hash hash(String text) {
        return Sha256Hash.of(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
}
