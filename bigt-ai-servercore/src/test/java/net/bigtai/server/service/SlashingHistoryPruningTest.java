package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;

/**
 * H2 (2026-12-03 review): the slashing history is aged on the CHAIN target
 * epoch, never on the clock/slot epoch.
 *
 * <p>The fixture deliberately sets {@code slot = chainlength + 2,000,000 * spe}:
 * the slot epoch is millions of epochs ahead of the chain target epoch. The old
 * pruner took the newest {@code att.getEpoch()} (the slot epoch), computed a
 * cut millions of epochs in the future, and removed every real chain vote — so
 * the second half of a double vote could never be detected.
 */
class SlashingHistoryPruningTest {

    private static AttestationData vote(long targetEpoch, String head, long slotEpoch) {
        AttestationData a = new AttestationData();
        // The slot is far ahead of the chain length; only `epoch` uses it here.
        a.setSlot(2_000_000L * 32 + targetEpoch);
        a.setEpoch(slotEpoch);
        a.setSourceEpoch(targetEpoch - 1);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes()));
        a.setSourceCheckpoint(Sha256Hash.of(("source-" + head).getBytes()));
        a.setTargetCheckpoint(Sha256Hash.of(("target-" + targetEpoch).getBytes()));
        a.setValidatorPubkey(new byte[] { 1, 2, 3, 4 });
        a.setSignature(Sha256Hash.of(("sig-" + head).getBytes()).getBytes());
        return a;
    }

    @Test
    void aConflictingVoteFromAnEarlierTargetEpochSurvivesAFarAheadSlotEpoch() {
        SlashingService slashing = new SlashingService();

        AttestationData a = vote(5, "head-X", 2_000_005);
        AttestationData c = vote(6, "head-Z", 2_000_006);
        AttestationData b = vote(5, "head-Y", 2_000_005);

        assertNull(slashing.checkDoubleVote(a), "the first vote is not evidence");
        assertNull(slashing.checkDoubleVote(c), "a later, different target is not a double vote");

        AttestationData evidence = slashing.checkDoubleVote(b);
        assertNotNull(evidence,
                "H2: the first vote for target epoch 5 must still be in the history");
        assertEquals(a.getBeaconBlockHash(), evidence.getBeaconBlockHash(),
                "the evidence must be the earlier conflicting vote (A), not the intervening C");
    }

    @Test
    void targetEpochStillFormsTheSlashablePair() {
        SlashingService slashing = new SlashingService();
        AttestationData a = vote(5, "head-X", 2_000_005);
        // Same target epoch, different target checkpoint: form (b).
        AttestationData b = vote(5, "head-Y", 2_000_005);
        b.setTargetCheckpoint(Sha256Hash.of("other-target".getBytes()));

        assertNull(slashing.checkDoubleVote(a));
        assertNotNull(slashing.checkDoubleVote(b));
    }

    @Test
    void unreadableChainEpochDefersPruningInsteadOfUsingTheNewestTarget() {
        SlashingService slashing = new SlashingService();
        AttestationData old = vote(5, "old", 2_000_005);
        assertNull(slashing.checkDoubleVote(old, -1L));
        // A later vote far ahead of the old one must not move the prune cut
        // while the chain epoch is unreadable.
        assertNull(slashing.checkDoubleVote(vote(500, "newer", 2_000_500), -1L));

        AttestationData conflict = vote(5, "old-conflict", 2_000_005);
        conflict.setTargetCheckpoint(Sha256Hash.of("other-target".getBytes()));
        AttestationData evidence = slashing.checkDoubleVote(conflict, -1L);
        assertNotNull(evidence, "the earlier vote must survive a chain-epoch read failure");
        assertEquals(old.getBeaconBlockHash(), evidence.getBeaconBlockHash());
    }
}
