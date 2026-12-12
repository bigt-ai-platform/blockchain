package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;

/**
 * 2026-12-20 review item 10: the slashing history was evictable and pruned by
 * the validator's own newest target.
 *
 * <ul>
 *   <li>4096 filler votes that differ only in slot/head/source epoch pushed the
 *       real vote out of the bounded list;</li>
 *   <li>the 18-epoch cut was relative to the newest vote (a single in-bound
 *       far-future vote moved it) and ran before the surround scan.</li>
 * </ul>
 * History is keyed by {@code (target epoch, target checkpoint)} and pruned
 * against the CHAIN epoch, retaining 20 epochs.
 */
class SlashingHistoryEvictionTest {

    @Test
    void sourceEpochFillerVotesCannotEvictTheRealVote() {
        SlashingService slashing = new SlashingService();
        AttestationData real = vote(5, 1_000, "real-head", "real-target", 4);
        assertNull(slashing.checkDoubleVote(real));

        // > MAX_VOTE_HISTORY fillers: same target/checkpoint, everything else
        // different. The old identity kept every one and evicted `real`.
        for (int i = 0; i < 5_000; i++) {
            AttestationData filler = vote(5, 2_000 + i, "filler-" + i, "real-target", i);
            filler.setSourceEpoch(i);
            slashing.checkDoubleVote(filler);
        }

        AttestationData conflict = vote(5, 1_000, "other-head", "real-target", 4);
        AttestationData evidence = slashing.checkDoubleVote(conflict);
        assertNotNull(evidence,
                "the real vote must survive filler traffic with the same target/checkpoint");
        assertEquals(real.getBeaconBlockHash(), evidence.getBeaconBlockHash());
    }

    @Test
    void anInBoundFarFutureVoteCannotMoveThePruneCut() {
        SlashingService slashing = new SlashingService();
        AttestationData old = vote(5, 1_000, "old-head", "target-5", 4);
        assertNull(slashing.checkDoubleVote(old));

        // In-bound future target while the chain is only at epoch 6. The old
        // cut (newestTarget - 18) pruned target 5 immediately.
        assertNull(slashing.checkDoubleVote(vote(1_000, 2_000, "future-head", "target-1000", 5), 6L),
                "a future-target vote is not a double vote");

        AttestationData conflict = vote(5, 1_000, "other-head", "target-5", 4);
        AttestationData evidence = slashing.checkDoubleVote(conflict, 6L);
        assertNotNull(evidence, "pruning is against the chain epoch, not the newest target");
        assertEquals(old.getBeaconBlockHash(), evidence.getBeaconBlockHash());
    }

    @Test
    void aDifferentTargetCheckpointStaysDistinctEvidence() {
        SlashingService slashing = new SlashingService();
        AttestationData a = vote(5, 1_000, "head-a", "target-a", 4);
        assertNull(slashing.checkDoubleVote(a));
        AttestationData b = vote(5, 1_000, "head-b", "target-b", 4);
        assertNotNull(slashing.checkDoubleVote(b),
                "two target checkpoints for one epoch are a form-(b) double vote");
    }

    private static AttestationData vote(long targetEpoch, long slot, String head, String target,
            long sourceEpoch) {
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(slot / 32);
        a.setSourceEpoch(sourceEpoch);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes()));
        a.setSourceCheckpoint(Sha256Hash.of(("source-" + sourceEpoch).getBytes()));
        a.setTargetCheckpoint(Sha256Hash.of(target.getBytes()));
        a.setValidatorPubkey(new byte[] { 1, 2, 3, 4 });
        a.setSignature(Sha256Hash.of(("sig-" + head + slot).getBytes()).getBytes());
        return a;
    }
}
