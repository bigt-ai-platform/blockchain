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
                "a validator majority with a stake MINORITY must not adopt itself over the "
                        + "stake-majority branch");
        assertTrue(ghost.shouldAdoptBranch(store, support.candidate.getHash(),
                        support.current.getHash(), 5),
                "the mirror direction must converge on the stake-majority branch: with each side "
                        + "holding a different one-dimensional majority, keeping both tips is a "
                        + "permanent split and the stake side is the one finality can use");
    }

    /**
     * 2026-12-02: the validator/stake split must not deadlock. Both nodes see
     * the same two branch views, so the validator-majority side moves to the
     * stake-majority branch and the stake-majority side keeps it — one outcome,
     * not one keep per node.
     */
    @Test
    void aValidatorAndStakeSplitConvergesOnTheStakeBranch() {
        assertFalse(GhostService.decideAdoptHybrid(true, false, false, true, true),
                "the validator-majority branch must not adopt itself in a split");
        assertTrue(GhostService.decideAdoptHybrid(false, true, true, false, false),
                "the stake-majority branch wins the split regardless of the fork order");
    }

    /**
     * The full K9 table. Only two-dimensional consensus is adopted outright; a
     * split resolves to the stake-majority branch; every other case (including
     * one-dimensional majorities with no counter-majority) follows the
     * deterministic branch order in BOTH directions — otherwise a longer
     * unsupported branch and a shorter majority branch each keep their tip.
     */
    @Test
    void theHybridDecisionTableUsesTheBranchOrderUnlessConsensusExists() {
        // candidate both majorities, or current both.
        assertTrue(GhostService.decideAdoptHybrid(true, false, true, false, false));
        assertFalse(GhostService.decideAdoptHybrid(false, true, false, true, true));
        // candidate validator only / stake only, current has nothing: order.
        assertTrue(GhostService.decideAdoptHybrid(true, false, false, false, true));
        assertFalse(GhostService.decideAdoptHybrid(true, false, false, false, false));
        assertTrue(GhostService.decideAdoptHybrid(false, false, true, false, true));
        assertFalse(GhostService.decideAdoptHybrid(false, false, true, false, false));
        // current validator only / stake only, candidate has nothing: order,
        // NOT an unconditional "keep" (that was the permanent split).
        assertTrue(GhostService.decideAdoptHybrid(false, true, false, false, true));
        assertFalse(GhostService.decideAdoptHybrid(false, true, false, false, false));
        assertTrue(GhostService.decideAdoptHybrid(false, false, false, true, true));
        assertFalse(GhostService.decideAdoptHybrid(false, false, false, true, false));
        // split: stake wins regardless of the order.
        assertTrue(GhostService.decideAdoptHybrid(false, true, true, false, false));
        assertFalse(GhostService.decideAdoptHybrid(true, false, false, true, true));
        // both sides hold the same one-dimensional majority: order.
        assertTrue(GhostService.decideAdoptHybrid(false, false, true, true, true));
        assertFalse(GhostService.decideAdoptHybrid(false, false, true, true, false));
        assertTrue(GhostService.decideAdoptHybrid(true, true, false, false, true));
        assertFalse(GhostService.decideAdoptHybrid(true, true, false, false, false));
        // no majority anywhere: order.
        assertTrue(GhostService.decideAdoptHybrid(false, false, false, false, true));
        assertFalse(GhostService.decideAdoptHybrid(false, false, false, false, false));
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
