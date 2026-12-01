package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.StakeRecord;

/**
 * K9 (2026-12-01 review): the hybrid stake gate is a fork-choice rule and must
 * never let a branch contradict finality. A candidate that does not descend
 * from the last finalized checkpoint is refused even when it holds BOTH a
 * validator and a stake majority; the finality rule itself is unchanged.
 */
class ForkChoiceFinalityStillSafeTest {

    private GhostForkChoiceTestSupport support;

    @BeforeEach
    void setUp() {
        net.bigtai.server.service.base.ServiceBaseCheck.clearVerificationCaches();
        support = new GhostForkChoiceTestSupport();
    }

    @AfterEach
    void tearDown() {
        net.bigtai.server.service.base.ServiceBaseCheck.clearVerificationCaches();
    }

    @Test
    void aHybridMajorityCannotOverturnFinality() throws Exception {
        PQKey keyA = PQKey.createNew();
        PQKey keyB = PQKey.createNew();
        PQKey keyC = PQKey.createNew();
        List<StakeRecord> active = List.of(
                GhostForkChoiceTestSupport.stake(keyA, 100),
                GhostForkChoiceTestSupport.stake(keyB, 100),
                GhostForkChoiceTestSupport.stake(keyC, 1));
        support.stakeAt(support.current, active);
        support.stakeAt(support.candidate, active);

        // The candidate has both majorities (2 of 3 validators, 200 of 201
        // stake), so only the finality descent guard can refuse it.
        support.embedVote(support.candidateVoteHolder(), keyA, support.candidateMid.getHash(), 10);
        support.embedVote(support.candidateVoteHolder(), keyB, support.candidateMid.getHash(), 11);
        support.embedVote(support.currentVoteHolder(), keyC, support.current.getHash(), 12);

        // Finality is on the CURRENT branch; the candidate is its sibling.
        GhostService ghost = support.ghost(
                GhostForkChoiceTestSupport.casperFinalizedAt(support.current.getHash()));

        assertFalse(ghost.shouldAdoptBranch(support.store(), support.current.getHash(),
                        support.candidate.getHash(), 3),
                "a branch finality would contradict must never be adopted, whatever its votes weigh");
    }
}
