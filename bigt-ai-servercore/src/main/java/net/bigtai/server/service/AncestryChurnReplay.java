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

    /** One confirmed slash affecting a validator's active status from an epoch. */
    public record SlashOffence(long confirmPosition, long epoch, byte[] pubkey) {
    }

    private static final class State {
        final long activation;
        long exitEpoch = -1;
        long slashEpoch = -1;

        State(long activation) {
            this.activation = activation;
        }
    }

    private AncestryChurnReplay() {
    }

    /** Churn-admission result for one branch transition stream. */
    public record Replay(Map<Sha256Hash, Long> stakeActivations,
            Map<Sha256Hash, Long> applyEpochs) {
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
        return replay(transitions, seedActiveCount).stakeActivations();
    }

    /**
     * Full churn-admission replay: the STAKE activation and the APPLY epoch of
     * every admitted transition (including EXIT, whose deferral determines the
     * position at which the branch fold retires the validator).
     */
    public static Replay replay(List<Transition> transitions, long seedActiveCount) {
        return replay(transitions, seedActiveCount, List.of());
    }

    /**
     * As {@link #replay(List, long)} including confirmed SLASHING offences in
     * the active-validator count used for the per-epoch churn cap, so a slash
     * lowers the cap exactly as the live confirmed active set does. Seed-only
     * exits/slashes without a STAKE transition are also removed from the seed
     * active count from their effective epoch onward.
     */
    public static Replay replay(List<Transition> transitions, long seedActiveCount,
            List<SlashOffence> slashOffences) {
        Map<Sha256Hash, Long> out = new LinkedHashMap<>();
        Map<Sha256Hash, Long> applyEpochs = new LinkedHashMap<>();
        if (transitions == null || transitions.isEmpty()) {
            return new Replay(out, applyEpochs);
        }
        List<Transition> ordered = new ArrayList<>(transitions);
        ordered.sort(Comparator.comparingLong(Transition::confirmPosition)
                .thenComparing(t -> t.blockHash().toString()));
        List<SlashOffence> offences = slashOffences == null
                ? new ArrayList<>() : new ArrayList<>(slashOffences);
        offences.removeIf(o -> o == null || o.pubkey() == null);
        offences.sort(Comparator.comparingLong(SlashOffence::confirmPosition)
                .thenComparing(o -> Utils.HEX.encode(o.pubkey())));
        java.util.Set<String> stakedPubkeys = new java.util.HashSet<>();
        for (Transition t : ordered) {
            if (t != null && t.stake() && t.pubkey() != null) {
                stakedPubkeys.add(Utils.HEX.encode(t.pubkey()));
            }
        }
        Map<String, Map<Long, Integer>> used = new HashMap<>();
        Map<String, State> states = new LinkedHashMap<>();
        Map<String, Long> seedOffenceEpoch = new HashMap<>();
        int offenceIndex = 0;
        for (Transition t : ordered) {
            if (t.pubkey() == null) {
                continue;
            }
            while (offenceIndex < offences.size()
                    && offences.get(offenceIndex).confirmPosition() <= t.confirmPosition()) {
                SlashOffence offence = offences.get(offenceIndex++);
                String offenceKey = Utils.HEX.encode(offence.pubkey());
                State offenceState = states.get(offenceKey);
                if (offenceState != null) {
                    long at = Math.max(0L, offence.epoch());
                    offenceState.slashEpoch = offenceState.slashEpoch < 0
                            ? at : Math.min(offenceState.slashEpoch, at);
                } else if (!stakedPubkeys.contains(offenceKey)) {
                    long at = Math.max(0L, offence.epoch());
                    Long prior = seedOffenceEpoch.get(offenceKey);
                    if (prior == null || at < prior) {
                        seedOffenceEpoch.put(offenceKey, at);
                    }
                }
            }
            String type = t.stake() ? "STAKE" : "EXIT";
            Map<Long, Integer> usedByEpoch = used.computeIfAbsent(type, k -> new HashMap<>());
            long epoch = Math.max(0L, t.applyEpoch());
            int guard = 0;
            while (usedByEpoch.getOrDefault(epoch, 0) >= cap(activeAt(epoch, states, seedOffenceEpoch,
                    seedActiveCount, stakedPubkeys)) && guard++ < 10_000) {
                epoch++;
            }
            usedByEpoch.merge(epoch, 1, Integer::sum);
            applyEpochs.put(t.blockHash(), epoch);
            String pubkeyHex = Utils.HEX.encode(t.pubkey());
            State state = states.get(pubkeyHex);
            if (t.stake()) {
                if (state == null || state.exitEpoch >= 0 || state.slashEpoch >= 0) {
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
            } else if (!stakedPubkeys.contains(pubkeyHex)) {
                // A genesis/legacy seed EXIT has no STAKE transition state;
                // retire it from the seed active count at its applied epoch.
                Long prior = seedOffenceEpoch.get(pubkeyHex);
                if (prior == null || epoch < prior) {
                    seedOffenceEpoch.put(pubkeyHex, epoch);
                }
            }
        }
        return new Replay(out, applyEpochs);
    }

    static long cap(long activeValidators) {
        return StakeService.churnLimit(activeValidators);
    }

    private static long activeAt(long epoch, Map<String, State> states,
            Map<String, Long> seedOffenceEpoch, long seedActiveCount,
            java.util.Set<String> stakedPubkeys) {
        long n = 0;
        for (State s : states.values()) {
            if (s.activation <= epoch && (s.exitEpoch < 0 || s.exitEpoch > epoch)
                    && (s.slashEpoch < 0 || s.slashEpoch > epoch)) {
                n++;
            }
        }
        long seedOffences = 0;
        for (Map.Entry<String, Long> e : seedOffenceEpoch.entrySet()) {
            if (!stakedPubkeys.contains(e.getKey()) && e.getValue() != null
                    && e.getValue() <= epoch) {
                seedOffences++;
            }
        }
        return Math.max(0L, seedActiveCount - seedOffences) + n;
    }
}
