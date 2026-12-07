package net.bigtai.server.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;

/**
 * Phase 6b (2026-12-13 review): reference replay of the churn admission for
 * confirmed STAKE/EXIT transitions. It mirrors {@code PosTransitionService}:
 *
 * <ul>
 * <li>transitions are admitted in {@code (confirming position, block hash)} order;</li>
 * <li>the cap is {@code max(1, activeAt(epoch) / 32)} per apply epoch, and both
 * STAKE (join/top-up) and EXIT (leave) consume a slot;</li>
 * <li>a transition that finds its epoch full moves to the next epoch and is
 * re-evaluated there;</li>
 * <li>an admitted STAKE activates at its base delay when it applies in its own
 * epoch, or at {@code applyEpoch + activationDelayEpochs()} when deferred; a
 * top-up keeps the validator's existing activation.</li>
 * </ul>
 *
 * <p>
 * This is the reference the fold uses to derive an activation for a validator
 * whose branch this node never applied (no {@code stakeact} fact). It is not
 * wired into a production reader yet; {@code ChurnReplayEquivalenceDbTest}
 * proves it matches the real apply path for the deferral chain.
 */
public final class AncestryChurnReplay {

    /** One confirmed STAKE or EXIT transition. */
    public record Transition(Sha256Hash blockHash, byte[] pubkey, long confirmPosition, long applyEpoch,
            boolean stake, long baseActivation) {
    }

    private static final class State {
        final long activation;
        long exitEpoch = -1;

        State(long activation) {
            this.activation = activation;
        }
    }

    private AncestryChurnReplay() {
    }

    /**
     * Activation per STAKE block after churn admission. EXIT transitions do not
     * produce an entry but consume a slot and retire the validator for the active
     * count.
     */
    public static Map<Sha256Hash, Long> stakeActivations(List<Transition> transitions) {
        return stakeActivations(transitions, 0L);
    }

    /**
     * As {@link #stakeActivations(List)}, with {@code seedActiveCount} genesis
     * seeds included in the active count used for the cap (they activate at 0 and
     * have no STAKE transition). The cap is a coarse division by 32, so seeds
     * only matter near a boundary.
     */
    public static Map<Sha256Hash, Long> stakeActivations(List<Transition> transitions, long seedActiveCount) {
        Map<Sha256Hash, Long> out = new LinkedHashMap<>();
        if (transitions == null || transitions.isEmpty()) {
            return out;
        }
        List<Transition> ordered = new ArrayList<>(transitions);
        ordered.sort(Comparator.comparingLong(Transition::confirmPosition)
                .thenComparing(t -> t.blockHash().toString()));
        Map<String, Map<Long, Integer>> used = new HashMap<>();
        Map<String, State> states = new LinkedHashMap<>();
        for (Transition t : ordered) {
            if (t.pubkey() == null) {
                continue;
            }
            String type = t.stake() ? "STAKE" : "EXIT";
            Map<Long, Integer> usedByEpoch = used.computeIfAbsent(type, k -> new HashMap<>());
            long epoch = Math.max(0L, t.applyEpoch());
            int guard = 0;
            while (usedByEpoch.getOrDefault(epoch, 0) >= cap(seedActiveCount + activeAt(epoch, states))
                    && guard++ < 10_000) {
                epoch++;
            }
            usedByEpoch.merge(epoch, 1, Integer::sum);
            String pubkeyHex = Utils.HEX.encode(t.pubkey());
            State state = states.get(pubkeyHex);
            if (t.stake()) {
                if (state == null || state.exitEpoch >= 0) {
                    // N3 (2026-12-14 review): a STAKE after an exit starts a new
                    // generation. The live path only admits it once the old row
                    // is gone, so it gets its own activation; treating it as a
                    // top-up kept the retired generation's activation.
                    long activation = epoch == t.applyEpoch()
                            ? t.baseActivation()
                            : epoch + StakeService.activationDelayEpochs();
                    out.put(t.blockHash(), activation);
                    states.put(pubkeyHex, new State(activation));
                } else {
                    // A top-up keeps the validator's existing activation.
                    out.put(t.blockHash(), state.activation);
                }
            } else if (state != null) {
                state.exitEpoch = epoch;
            }
        }
        return out;
    }

    static long cap(long activeValidators) {
        return Math.max(1L, activeValidators / 32L);
    }

    private static long activeAt(long epoch, Map<String, State> states) {
        long n = 0;
        for (State s : states.values()) {
            if (s.activation <= epoch && (s.exitEpoch < 0 || s.exitEpoch > epoch)) {
                n++;
            }
        }
        return n;
    }
}
