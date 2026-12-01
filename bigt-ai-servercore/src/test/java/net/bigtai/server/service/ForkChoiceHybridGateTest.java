package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.StakeRecord;
import net.bigtai.store.BlockStoreInterface;

/**
 * K9 (2026-12-01 review): fork choice used to count distinct validators while
 * finality weighs effective stake. The hybrid gate adopts a branch only when
 * BOTH a strict majority of validators AND a strict majority of the branch's
 * effective stake support it; a one-dimensional majority never adopts.
 *
 * <p>Red against the validator-only rule: a candidate with a validator
 * majority and 3/203 of the stake was adopted before. The stake-majority /
 * validator-minority case is the symmetric guard, and the both-majorities case
 * keeps the legitimate adoption path alive.
 */
class ForkChoiceHybridGateTest {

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
    void validatorMajorityWithoutStakeMajorityIsNotAdopted() throws Exception {
        PQKey smallA = PQKey.createNew();
        PQKey smallB = PQKey.createNew();
        PQKey smallC = PQKey.createNew();
        PQKey bigA = PQKey.createNew();
        PQKey bigB = PQKey.createNew();
        List<StakeRecord> active = List.of(
                GhostForkChoiceTestSupport.stake(smallA, 1),
                GhostForkChoiceTestSupport.stake(smallB, 1),
                GhostForkChoiceTestSupport.stake(smallC, 1),
                GhostForkChoiceTestSupport.stake(bigA, 100),
                GhostForkChoiceTestSupport.stake(bigB, 100));
        support.stakeAt(support.current, active);
        support.stakeAt(support.candidate, active);

        // 3 of 5 validators (60%) but only 3 of 203 stake (~1.5%).
        support.embedVote(support.candidateVoteHolder(), smallA, support.candidateMid.getHash(), 10);
        support.embedVote(support.candidateVoteHolder(), smallB, support.candidateMid.getHash(), 11);
        support.embedVote(support.candidateVoteHolder(), smallC, support.candidateMid.getHash(), 12);
        support.embedVote(support.currentVoteHolder(), bigA, support.current.getHash(), 13);
        support.embedVote(support.currentVoteHolder(), bigB, support.current.getHash(), 14);

        GhostService ghost = support.ghost(
                GhostForkChoiceTestSupport.casperFinalizedAt(support.genesis.getHash()));
        BlockStoreInterface store = support.store();

        assertFalse(ghost.shouldAdoptBranch(store, support.current.getHash(),
                        support.candidate.getHash(), 5),
                "a validator majority with a stake MINORITY must not steer the branch");
        assertFalse(ghost.shouldAdoptBranch(store, support.candidate.getHash(),
                        support.current.getHash(), 5),
                "the mirror direction must not adopt the stake-heavy branch through the fork "
                        + "order either: it lacks a validator majority");
    }

    @Test
    void stakeMajorityWithoutValidatorMajorityIsNotAdopted() throws Exception {
        PQKey smallA = PQKey.createNew();
        PQKey smallB = PQKey.createNew();
        PQKey smallC = PQKey.createNew();
        PQKey bigA = PQKey.createNew();
        PQKey bigB = PQKey.createNew();
        List<StakeRecord> active = List.of(
                GhostForkChoiceTestSupport.stake(smallA, 1),
                GhostForkChoiceTestSupport.stake(smallB, 1),
                GhostForkChoiceTestSupport.stake(smallC, 1),
                GhostForkChoiceTestSupport.stake(bigA, 100),
                GhostForkChoiceTestSupport.stake(bigB, 100));
        support.stakeAt(support.current, active);
        support.stakeAt(support.candidate, active);

        // 2 of 5 validators (40%) but 200 of 203 stake (~98%). The candidate is
        // also longer, so the old rule adopted it through the fork order.
        support.embedVote(support.candidateVoteHolder(), bigA, support.candidateMid.getHash(), 10);
        support.embedVote(support.candidateVoteHolder(), bigB, support.candidateMid.getHash(), 11);
        support.embedVote(support.currentVoteHolder(), smallA, support.current.getHash(), 12);

        GhostService ghost = support.ghost(
                GhostForkChoiceTestSupport.casperFinalizedAt(support.genesis.getHash()));
        BlockStoreInterface store = support.store();

        assertFalse(ghost.shouldAdoptBranch(store, support.current.getHash(),
                        support.candidate.getHash(), 5),
                "a stake majority with a validator MINORITY must not be adopted, even when the "
                        + "deterministic fork order prefers the longer branch");
    }

    @Test
    void bothMajoritiesAdopt() throws Exception {
        PQKey keyA = PQKey.createNew();
        PQKey keyB = PQKey.createNew();
        PQKey keyC = PQKey.createNew();
        List<StakeRecord> active = List.of(
                GhostForkChoiceTestSupport.stake(keyA, 100),
                GhostForkChoiceTestSupport.stake(keyB, 100),
                GhostForkChoiceTestSupport.stake(keyC, 1));
        support.stakeAt(support.current, active);
        support.stakeAt(support.candidate, active);

        support.embedVote(support.candidateVoteHolder(), keyA, support.candidateMid.getHash(), 10);
        support.embedVote(support.candidateVoteHolder(), keyB, support.candidateMid.getHash(), 11);
        support.embedVote(support.currentVoteHolder(), keyC, support.current.getHash(), 12);

        GhostService ghost = support.ghost(
                GhostForkChoiceTestSupport.casperFinalizedAt(support.genesis.getHash()));

        assertTrue(ghost.shouldAdoptBranch(support.store(), support.current.getHash(),
                        support.candidate.getHash(), 3),
                "2/3 validators AND >1/2 stake is consensus and must adopt");
    }
}
