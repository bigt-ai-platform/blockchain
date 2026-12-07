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
        for (int i = 0; i < 3; i++) {
            byte[] pk = new byte[] { 2, (byte) i };
            transitions.add(new AncestryChurnReplay.Transition(hash("join-" + i), pk, 10, 5, true, 0L));
        }
        // 64 pre-existing active validators (no transition of their own) -> cap 2.
        Map<Sha256Hash, Long> activations = AncestryChurnReplay.stakeActivations(transitions, 64L);
        // Two of the three new joins fit at epoch 5; the third moves to epoch 6.
        // The admitted pair depends on the hash order, so assert the multiset.
        long atFive = activations.values().stream().filter(v -> v == 0L).count();
        long atSix = activations.values().stream()
                .filter(v -> v == 6L + StakeService.activationDelayEpochs()).count();
        assertEquals(2, atFive, "cap 2 admits two joins at epoch 5");
        assertEquals(1, atSix, "the third join defers to epoch 6");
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
                new AncestryChurnReplay.Transition(hash("exit-a"), a, 11, 2, false, -1L),
                new AncestryChurnReplay.Transition(hash("b"), b, 12, 2, true, 0L)));
        // Per-type counters: the STAKE and EXIT caps are independent. a joins at
        // 2, its exit applies at 2 (EXIT slot), and b (STAKE) defers to 3 because
        // the STAKE slot is taken.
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
