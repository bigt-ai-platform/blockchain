package net.bigtai.l1.prediction.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.l1.prediction.contract.PredictionContractExecutor.Event;

/**
 * Unit tests for the prediction-market state machine: conservation of the
 * vault invariant (design doc §3.4), the resolver/dispute ladder (§3.3), the
 * staked optimistic oracle (phase 4) and multi-outcome complete sets (phase 5).
 * Events are driven directly with their UTXO-burn amounts, which is what the
 * executor computes from blocks before applying.
 */
public class PredictionEngineTest {

    private static final BigInteger S = new BigInteger("1000");
    private static final String COLL = "coll-token";
    private static final String YES = "yes-token";
    private static final String NO = "no-token";
    private static final String A = "a-token";
    private static final String B = "b-token";
    private static final String ALICE = "alice";
    private static final String BOB = "bob";
    private static final String R1 = "resolver1";
    private static final String R2 = "resolver2";
    private static final String R3 = "resolver3";

    private final PredictionContractExecutor executor = new PredictionContractExecutor();
    private final PredictionConfig cfg = new PredictionConfig("contract-1", S, COLL, YES, NO, "question?", 1000, 100,
            500, BigInteger.TEN, List.of(R1, R2, R3), 2);
    private final PredictionConfig multiCfg = new PredictionConfig("contract-3", S, COLL, List.of(YES, A, B),
            "multi?", 1000, 100, 500, BigInteger.TEN, List.of(R1, R2, R3), 2, false, BigInteger.TEN, 60);
    private final PredictionState state = PredictionState.fresh();
    private final TreeMap<String, TreeMap<String, BigInteger>> payouts = new TreeMap<>();

    private Event event(String id, String beneficiary, String action, String outcome, long time) {
        Event e = new Event();
        e.blockHash = Sha256Hash.of(id.getBytes(StandardCharsets.UTF_8));
        e.beneficiary = beneficiary;
        e.action = action;
        e.outcome = outcome;
        e.blockTimeSec = time;
        // Engine-level tests exercise the activated rules; a failed action is
        // refunded only when a destination is proven in production.
        e.payoutScript = new byte[] { 1 };
        return e;
    }

    private static void burn(Event e, String token, String amount) {
        BigInteger v = new BigInteger(amount);
        if (COLL.equals(token)) e.burnCollateral = e.burnCollateral.add(v);
        else e.burns.merge(token, v, BigInteger::add);
    }

    private Event burning(String id, String beneficiary, String action, String outcome, long time, String token,
            String amount) {
        Event e = event(id, beneficiary, action, outcome, time);
        burn(e, token, amount);
        return e;
    }

    private void apply(Event e, long now) {
        executor.applyEvent(state, cfg, e, payouts, now, true);
    }

    private final PredictionConfig stakedCfg = new PredictionConfig("contract-2", S, COLL, YES, NO, "staked?", 1000,
            100, 500, BigInteger.TEN, List.of(), 1, true, BigInteger.TEN, 60);

    private void applyStaked(Event e, long now) {
        executor.applyEvent(state, stakedCfg, e, payouts, now, true);
    }

    private void livenessStaked(long now) {
        executor.applyLiveness(state, stakedCfg, now, payouts, true);
    }

    private Event createEvent(String id) {
        Event c = event(id, ALICE, "create", "", 1);
        burn(c, YES, "1000");
        burn(c, NO, "1000");
        return c;
    }

    private void stakedCreate() {
        applyStaked(createEvent("create"), 1);
        assertTrue(state.initialized);
    }

    private BigInteger payoutOf(String beneficiary, String token) {
        return payouts.getOrDefault(beneficiary, new TreeMap<>()).getOrDefault(token, BigInteger.ZERO);
    }

    @Test
    public void createSplitMergeKeepsConservation() {
        apply(createEvent("create"), 1);
        assertTrue(state.initialized);
        assertEquals(S, state.vault(YES));
        assertEquals(S, state.vault(NO));
        assertEquals(BigInteger.ZERO, state.vaultCollateral);
        state.checkConservation(cfg);

        apply(burning("split", BOB, "split", "", 2, COLL, "100"), 2);
        assertEquals(new BigInteger("900"), state.vault(YES));
        assertEquals(new BigInteger("900"), state.vault(NO));
        assertEquals(new BigInteger("100"), state.vaultCollateral);
        assertEquals(new BigInteger("100"), payoutOf(BOB, YES));
        assertEquals(new BigInteger("100"), payoutOf(BOB, NO));
        state.checkConservation(cfg);

        Event m = burning("merge", BOB, "merge", "", 3, YES, "40");
        burn(m, NO, "40");
        apply(m, 3);
        assertEquals(new BigInteger("940"), state.vault(YES));
        assertEquals(new BigInteger("60"), state.vaultCollateral);
        assertEquals(new BigInteger("40"), payoutOf(BOB, COLL));
        state.checkConservation(cfg);
    }

    @Test
    public void oneResolverIdentityCannotSatisfyTwoSeatsWithCaseVariants() {
        apply(createEvent("create"), 1);
        apply(event("resolve-a", "resolver1", "resolve", "yes", 1001), 1001);
        assertEquals(1, state.votes.size());

        apply(event("resolve-b", "RESOLVER1", "resolve", "no", 1002), 1002);
        assertEquals(1, state.votes.size(),
                "case variants of one resolver are one seat, not two");
        assertFalse(state.quorumReached(cfg), "one identity must not reach a 2-of-3 quorum");
        assertEquals(NO, state.votes.values().iterator().next());

        apply(event("resolve-c", "resolver2", "resolve", "no", 1003), 1003);
        assertTrue(state.quorumReached(cfg), "two distinct identities do reach the quorum");
    }

    @Test
    public void preActivationAliasesCannotReachQuorumAndThePendingStateIsReopened() throws Exception {
        apply(createEvent("create"), 1);
        // A checkpoint written below activation recorded the same key twice
        // under different spellings and reached a 2-of-3 quorum.
        PredictionState legacy = PredictionState.fromBytes(state.toBytes());
        legacy.votes.put("resolver1", YES);
        legacy.votes.put("RESOLVER1", YES);
        legacy.status = PredictionState.PENDING;
        legacy.disputeDeadlineSec = 1100;

        legacy.reconcileIdentityAliases(cfg);
        assertEquals(1, legacy.votes.size(), "one identity is one vote");
        assertEquals(PredictionState.OPEN, legacy.status,
                "a quorum that only existed through duplicate spellings must be reopened");

        // The hardened liveness must not finalize the reopened market from the
        // old duplicate tally; a second distinct resolver still can.
        TreeMap<String, TreeMap<String, BigInteger>> aliasPayouts = new TreeMap<>();
        executor.applyLiveness(legacy, cfg, 1100, aliasPayouts, true);
        assertFalse(PredictionState.FINAL.equals(legacy.status),
                "no quorum means no pending resolution to finalize");
        executor.applyEvent(legacy, cfg, event("resolve-b", "resolver2", "resolve", "yes", 1100), aliasPayouts,
                1100, true, d -> true);
        assertTrue(PredictionState.PENDING.equals(legacy.status));
        executor.applyLiveness(legacy, cfg, 1201, aliasPayouts, true);
        assertEquals(PredictionState.FINAL, legacy.status);
        assertEquals(YES, legacy.outcome);
    }

    @Test
    public void stakedCheckpointAliasesUseOneWeightAndOnePayoutEntitlement() {
        PredictionState legacy = PredictionState.fresh();
        legacy.initialized = true;
        legacy.status = PredictionState.VOTING;
        legacy.proposalOutcome = YES;
        legacy.challengeOutcome = NO;
        legacy.proposer = ALICE;
        legacy.proposerBond = BigInteger.TEN;
        legacy.challenger = BOB;
        legacy.challengerBond = BigInteger.TEN;
        legacy.voteDeadlineSec = 50;
        // One identity stored under two spellings that backed opposite
        // outcomes. The old aggregate weights counted 10 for each side while
        // the merged voter map paid all 20 to the canonical side.
        legacy.voteOutcomeByVoter.put("VOTER", YES);
        legacy.voteAmountByVoter.put("VOTER", BigInteger.TEN);
        legacy.voteOutcomeByVoter.put("voter", NO);
        legacy.voteAmountByVoter.put("voter", BigInteger.TEN);
        legacy.voteWeights.put(YES, BigInteger.TEN);
        legacy.voteWeights.put(NO, BigInteger.TEN);

        legacy.reconcileIdentityAliases(stakedCfg);
        assertEquals(1, legacy.voteOutcomeByVoter.size(), "one identity is one voter");
        assertEquals(1, legacy.voteAmountByVoter.size(), "the bonded amount is merged, not lost");
        assertEquals(new BigInteger("20"), legacy.voteWeights.get(YES),
                "resolution weight uses the same canonical side as payout");
        assertNull(legacy.voteWeights.get(NO));

        TreeMap<String, TreeMap<String, BigInteger>> aliasPayouts = new TreeMap<>();
        executor.applyLiveness(legacy, stakedCfg, 51, aliasPayouts, true);
        assertEquals(YES, legacy.outcome, "the canonical vote backs the proposal");
        assertEquals(BigInteger.ZERO,
                aliasPayouts.getOrDefault("voter", new TreeMap<>()).getOrDefault(COLL, BigInteger.ZERO),
                "the dropped spelling receives no separate payout");
        assertEquals(new BigInteger("26"),
                aliasPayouts.getOrDefault("VOTER", new TreeMap<>()).getOrDefault(COLL, BigInteger.ZERO),
                "the canonical voter is paid its merged stake plus its share of the loser bond");
        assertEquals(new BigInteger("13"),
                aliasPayouts.getOrDefault(ALICE, new TreeMap<>()).getOrDefault(COLL, BigInteger.ZERO),
                "the proposer's bond and bonus remain funded");
    }

    @Test
    public void duplicateOutcomeTokenIdsAreRejectedOnlyByHardenedValidation() {
        PredictionConfig duplicate = new PredictionConfig("duplicate-outcomes", S, COLL, List.of(YES, YES), "q?",
                1000, 100, 500, BigInteger.TEN, List.of(), 1, false, BigInteger.TEN, 60);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> PredictionContractExecutor.requireDistinctOutcomes(duplicate),
                "hardened validation must reject duplicate outcome ids");
    }

    @Test
    public void duplicateCanonicalCommitteeIdentitiesAreRejectedAtHardenedValidation() {
        PredictionConfig duplicateCommittee = new PredictionConfig("duplicate-committee", S, COLL, "aa", "bb", "q?",
                1000, 100, 500, BigInteger.TEN, List.of("PQ-R1", "pq-r1"), 1, false, BigInteger.TEN, 60);
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> PredictionContractExecutor.requireDistinctCommittee(duplicateCommittee),
                "two spellings of one resolver must not satisfy a two-member quorum");
    }

    @Test
    public void unequalMergeIsRefusedAndAllBurnedTokensAreRefunded() {
        apply(createEvent("create"), 1);
        apply(burning("split", BOB, "split", "", 2, COLL, "100"), 2);
        assertEquals(new BigInteger("900"), state.vault(YES));
        assertEquals(new BigInteger("900"), state.vault(NO));
        assertEquals(new BigInteger("100"), state.vaultCollateral);

        // 10 YES + 7 NO is not a complete set: no 7-collateral payout and no
        // 3 YES silently consumed.
        Event m = burning("merge-unequal", BOB, "merge", "", 3, YES, "10");
        burn(m, NO, "7");
        apply(m, 3);
        assertEquals(new BigInteger("900"), state.vault(YES));
        assertEquals(new BigInteger("900"), state.vault(NO));
        assertEquals(new BigInteger("100"), state.vaultCollateral);
        assertEquals(new BigInteger("110"), payoutOf(BOB, YES));
        assertEquals(new BigInteger("107"), payoutOf(BOB, NO));
        assertEquals(BigInteger.ZERO, payoutOf(BOB, COLL));
        state.checkConservation(cfg);
    }

    @Test
    public void unequalMergeBelowActivationKeepsHistoricalMinimum() {
        PredictionState legacy = PredictionState.fresh();
        TreeMap<String, TreeMap<String, BigInteger>> legacyPayouts = new TreeMap<>();
        executor.applyEvent(legacy, cfg, createEvent("legacy-create"), legacyPayouts, 1, false, d -> true);
        executor.applyEvent(legacy, cfg, burning("legacy-split", BOB, "split", "", 2, COLL, "100"),
                legacyPayouts, 2, false, d -> true);

        Event m = burning("legacy-merge", BOB, "merge", "", 3, YES, "10");
        burn(m, NO, "7");
        executor.applyEvent(legacy, cfg, m, legacyPayouts, 3, false, d -> true);
        // Pre-activation replay retains the old min(YES,NO) result.
        assertEquals(new BigInteger("7"),
                legacyPayouts.getOrDefault(BOB, new TreeMap<>()).getOrDefault(COLL, BigInteger.ZERO));
        assertEquals(new BigInteger("907"), legacy.vault(YES));
        assertEquals(new BigInteger("907"), legacy.vault(NO));
        legacy.checkConservation(cfg);
    }

    @Test
    public void resolveQuorumFinalizesAndRedeemPaysWinner() {
        apply(createEvent("create"), 1);
        apply(burning("split", BOB, "split", "", 2, COLL, "100"), 2);

        apply(event("r1", R1, "resolve", "yes", 1001), 1001);
        assertFalse(PredictionState.PENDING.equals(state.status));
        apply(event("r2", R2, "resolve", "yes", 1002), 1002);
        assertTrue(PredictionState.PENDING.equals(state.status));
        assertEquals(1102, state.disputeDeadlineSec);

        executor.applyLiveness(state, cfg, 1101, payouts, true);
        assertTrue(PredictionState.PENDING.equals(state.status));
        executor.applyLiveness(state, cfg, 1102, payouts, true);
        assertTrue(PredictionState.FINAL.equals(state.status));
        assertEquals(YES, state.outcome);

        apply(burning("redeem", BOB, "redeem", "", 1103, YES, "30"), 1103);
        assertEquals(new BigInteger("30"), payoutOf(BOB, COLL));
        assertEquals(new BigInteger("70"), state.vaultCollateral);
        state.checkConservation(cfg);
    }

    @Test
    public void disputeSlashesBondAndReopensResolution() {
        apply(createEvent("create"), 1);
        apply(burning("split", BOB, "split", "", 2, COLL, "100"), 2);
        apply(event("r1", R1, "resolve", "yes", 1001), 1001);
        apply(event("r2", R2, "resolve", "yes", 1002), 1002);
        assertTrue(PredictionState.PENDING.equals(state.status));

        apply(burning("dispute", ALICE, "dispute", "no", 1050, COLL, "10"), 1050);
        assertEquals(1, state.disputes);
        assertTrue(PredictionState.OPEN.equals(state.status));
        assertTrue(state.votes.isEmpty());
        // bond of 10 split across 3 resolvers: 3 each, remainder 1 burned
        assertEquals(new BigInteger("3"), payoutOf(R1, COLL));
        assertEquals(new BigInteger("3"), payoutOf(R2, COLL));
        assertEquals(new BigInteger("3"), payoutOf(R3, COLL));

        apply(event("r1b", R1, "resolve", "no", 1060), 1060);
        apply(event("r2b", R2, "resolve", "no", 1061), 1061);
        assertTrue(PredictionState.PENDING.equals(state.status));
        executor.applyLiveness(state, cfg, 1161, payouts, true);
        assertTrue(PredictionState.FINAL.equals(state.status));
        assertEquals(NO, state.outcome);

        apply(burning("redeem", BOB, "redeem", "", 1200, NO, "50"), 1200);
        assertEquals(new BigInteger("50"), payoutOf(BOB, COLL));
        state.checkConservation(cfg);
    }

    @Test
    public void disputeSlashSkipsCommitteeMembersWithoutAPayoutDestination() {
        apply(createEvent("create"), 1);
        apply(burning("split", BOB, "split", "", 2, COLL, "100"), 2);
        apply(event("r1", R1, "resolve", "yes", 1001), 1001);
        apply(event("r2", R2, "resolve", "yes", 1002), 1002);
        assertTrue(PredictionState.PENDING.equals(state.status));

        // R3 never submitted an event, so a PQ R3 has no script. Its share is
        // burned; the two payable resolvers still receive theirs.
        executor.applyEvent(state, cfg, burning("dispute", ALICE, "dispute", "no", 1050, COLL, "10"),
                payouts, 1050, true, member -> !R3.equals(member));
        assertEquals(new BigInteger("3"), payoutOf(R1, COLL));
        assertEquals(new BigInteger("3"), payoutOf(R2, COLL));
        assertEquals(BigInteger.ZERO, payoutOf(R3, COLL));
        state.checkConservation(cfg);
    }

    @Test
    public void resolverIdentityAndPayoutDestinationAreSeparate() {
        List<String> identities = List.of("pq-r1", "pq-r2", "pq-r3");
        PredictionConfig c = new PredictionConfig("contract-payout", S, COLL, YES, NO, "q?", 1000, 100, 500,
                BigInteger.TEN, identities, 2, false, BigInteger.TEN, 60,
                java.util.Map.of("pq-r1", "pay-1", "pq-r2", "pay-2", "pq-r3", "pay-3"));
        PredictionState market = PredictionState.fresh();
        TreeMap<String, TreeMap<String, BigInteger>> proceeds = new TreeMap<>();

        Event create = event("create", ALICE, "create", "", 1);
        burn(create, YES, "1000");
        burn(create, NO, "1000");
        executor.applyEvent(market, c, create, proceeds, 1, true, destination -> true);
        assertTrue(market.initialized);

        // The resolver authenticates as its PQ identity; the committee list
        // stores that identity, not the payout address.
        executor.applyEvent(market, c, event("res-1", "pq-r1", "resolve", "yes", 1001), proceeds, 1001, true,
                destination -> true);
        assertFalse(PredictionState.PENDING.equals(market.status));
        executor.applyEvent(market, c, event("res-2", "pq-r2", "resolve", "yes", 1002), proceeds, 1002, true,
                destination -> true);
        assertTrue(PredictionState.PENDING.equals(market.status));

        executor.applyEvent(market, c, burning("dispute", ALICE, "dispute", "no", 1050, COLL, "10"), proceeds,
                1050, true, destination -> true);
        assertEquals(new BigInteger("3"), proceeds.get("pay-1").get(COLL));
        assertEquals(new BigInteger("3"), proceeds.get("pay-2").get(COLL));
        assertEquals(new BigInteger("3"), proceeds.get("pay-3").get(COLL));
        assertFalse(proceeds.containsKey("pq-r1"), "shares go to the configured payout destination");
    }

    @Test
    public void preActivationIgnoresTheCommitteePayoutMapping() {
        List<String> identities = List.of("pq-r1", "pq-r2", "pq-r3");
        PredictionConfig c = new PredictionConfig("contract-legacy-payout", S, COLL, YES, NO, "q?", 1000, 100,
                500, BigInteger.TEN, identities, 2, false, BigInteger.TEN, 60,
                java.util.Map.of("pq-r1", "pay-1", "pq-r2", "pay-2", "pq-r3", "pay-3"));
        PredictionState market = PredictionState.fresh();
        TreeMap<String, TreeMap<String, BigInteger>> proceeds = new TreeMap<>();

        Event create = event("create", ALICE, "create", "", 1);
        burn(create, YES, "1000");
        burn(create, NO, "1000");
        executor.applyEvent(market, c, create, proceeds, 1, false, destination -> true);
        executor.applyEvent(market, c, event("res-1", "pq-r1", "resolve", "yes", 1001), proceeds, 1001, false,
                destination -> true);
        executor.applyEvent(market, c, event("res-2", "pq-r2", "resolve", "yes", 1002), proceeds, 1002, false,
                destination -> true);
        executor.applyEvent(market, c, burning("dispute", ALICE, "dispute", "no", 1050, COLL, "10"), proceeds,
                1050, false, destination -> true);

        assertEquals(new BigInteger("3"), proceeds.get("pq-r1").get(COLL),
                "below activation the resolver identity is still the payout key");
        assertFalse(proceeds.containsKey("pay-1"),
                "the committeePayout mapping must not change a pre-activation payout");
    }

    @Test
    public void autoInvalidRedeemsCompleteSets() {
        apply(createEvent("create"), 1);
        apply(burning("split", BOB, "split", "", 2, COLL, "100"), 2);

        executor.applyLiveness(state, cfg, 1500, payouts, true);
        assertTrue(PredictionState.FINAL.equals(state.status));
        assertEquals("invalid", state.outcome);

        // complete set: burn 40 YES + 40 NO -> 40 collateral
        Event r = burning("redeem", BOB, "redeem", "", 1501, YES, "40");
        burn(r, NO, "40");
        apply(r, 1501);
        assertEquals(new BigInteger("40"), payoutOf(BOB, COLL));
        state.checkConservation(cfg);

        // unmatched remainder: an unequal set is refused, both token burns are
        // returned, and no collateral is minted.
        Event r2 = burning("redeem2", ALICE, "redeem", "", 1502, YES, "25");
        burn(r2, NO, "15");
        apply(r2, 1502);
        assertEquals(BigInteger.ZERO, payoutOf(ALICE, COLL));
        assertEquals(new BigInteger("25"), payoutOf(ALICE, YES));
        assertEquals(new BigInteger("15"), payoutOf(ALICE, NO));
        assertEquals(new BigInteger("40"), state.redeemed(YES));
        state.checkConservation(cfg);
    }

    @Test
    public void guardsRejectInvalidTransitionsAndRefundTheirBurns() {
        // split before create does not change state, but the collateral it
        // burned must come back instead of being silently consumed.
        apply(burning("split0", BOB, "split", "", 1, COLL, "50"), 1);
        assertFalse(state.initialized);
        assertEquals(new BigInteger("50"), payoutOf(BOB, COLL));

        apply(createEvent("create"), 1);

        // double create ignored; the escrowed outcome tokens are returned
        apply(createEvent("create2"), 2);
        assertEquals(S, state.vault(YES));
        assertEquals(S, payoutOf(ALICE, YES));
        assertEquals(S, payoutOf(ALICE, NO));

        // split above vault stock ignored; collateral returned
        apply(burning("split-big", BOB, "split", "", 3, COLL, "1001"), 3);
        assertEquals(S, state.vault(YES));
        assertEquals(new BigInteger("1051"), payoutOf(BOB, COLL));

        // merge with mismatched sides ignored; both legs returned
        Event mm = burning("merge-bad", BOB, "merge", "", 4, YES, "10");
        burn(mm, NO, "9");
        apply(mm, 4);
        assertEquals(S, state.vault(YES));
        assertEquals(new BigInteger("10"), payoutOf(BOB, YES));
        assertEquals(new BigInteger("9"), payoutOf(BOB, NO));

        // resolve before resolutionTime ignored
        apply(event("early", R1, "resolve", "yes", 999), 999);
        assertTrue(state.votes.isEmpty());

        // non-committee resolve ignored
        apply(event("stranger", BOB, "resolve", "yes", 1001), 1001);
        assertTrue(state.votes.isEmpty());

        // redeem before FINAL ignored; the burned winner token is returned
        apply(burning("early-redeem", BOB, "redeem", "", 1002, YES, "10"), 1002);
        assertEquals(S, state.vault(YES));
        assertEquals(new BigInteger("20"), payoutOf(BOB, YES));
    }

    @Test
    public void preActivationKeepsTheHistoricalPredictionResult() {
        apply(createEvent("create"), 1);
        apply(burning("split-first", BOB, "split", "", 2, COLL, "600"), 2);

        // Below the activation boundary a failed split keeps the old
        // consume-the-collateral result; replay of a historical beacon is
        // unchanged.
        Event losing = burning("split-losing", ALICE, "split", "", 3, COLL, "600");
        assertFalse(executor.applyEvent(state, cfg, losing, payouts, 3, false));
        assertEquals(BigInteger.ZERO, payoutOf(ALICE, COLL));

        apply(event("r1", R1, "resolve", "yes", 1001), 1001);
        apply(event("r2", R2, "resolve", "yes", 1002), 1002);
        assertTrue(PredictionState.PENDING.equals(state.status));
        // ... and the old liveness order still lets auto-invalidation win over
        // the pending quorum when both deadlines have passed.
        executor.applyLiveness(state, cfg, 1700, payouts, false);
        assertEquals("invalid", state.outcome);
    }

    @Test
    public void splitThatCannotBeFilledRefundsItsCollateral() {
        apply(createEvent("create"), 1);
        apply(burning("split-first", BOB, "split", "", 2, COLL, "600"), 2);
        assertEquals(new BigInteger("600"), payoutOf(BOB, YES));
        assertEquals(new BigInteger("600"), payoutOf(BOB, NO));

        // The vault keeps only 400 of each outcome, so this valid-looking
        // split cannot be filled. It must not consume ALICE's 600 collateral.
        apply(burning("split-losing", ALICE, "split", "", 3, COLL, "600"), 3);
        assertEquals(new BigInteger("600"), payoutOf(ALICE, COLL),
                "the unfillable split receives an explicit collateral refund");
        assertEquals(BigInteger.ZERO, payoutOf(ALICE, YES));
        assertEquals(BigInteger.ZERO, payoutOf(ALICE, NO));
        assertEquals(new BigInteger("600"), state.vaultCollateral);
        assertEquals(new BigInteger("400"), state.vault(YES));
        state.checkConservation(cfg);
    }

    @Test
    public void checkpointRoundTrips() {
        apply(createEvent("create"), 1);
        apply(burning("split", BOB, "split", "", 2, COLL, "123"), 2);
        apply(event("r1", R1, "resolve", "no", 1001), 1001);

        PredictionState back = PredictionState.fromBytes(state.toBytes());
        assertEquals(state.initialized, back.initialized);
        assertEquals(state.status, back.status);
        assertEquals(state.outcome, back.outcome);
        assertEquals(state.vault(YES), back.vault(YES));
        assertEquals(state.vault(NO), back.vault(NO));
        assertEquals(state.vaultCollateral, back.vaultCollateral);
        assertEquals(state.redeemed(YES), back.redeemed(YES));
        assertEquals(state.redeemed(NO), back.redeemed(NO));
        assertEquals(state.votes, back.votes);
        assertEquals(state.disputeDeadlineSec, back.disputeDeadlineSec);
        back.checkConservation(cfg);
    }

    @Test
    public void oddAmountsNeverCreateValue() {
        apply(createEvent("create"), 1);
        String[] amounts = { "33", "7", "1", "101", "2" };
        for (int i = 0; i < amounts.length; i++) {
            apply(burning("split" + i, BOB, "split", "", 10 + i, COLL, amounts[i]), 10 + i);
            state.checkConservation(cfg);
        }
        assertEquals(new BigInteger("144"), state.vaultCollateral);
        // vault stock never went negative and payouts match the burns exactly
        assertEquals(new BigInteger("144"), payoutOf(BOB, YES));
        assertEquals(new BigInteger("144"), payoutOf(BOB, NO));
        // merge an odd subset back
        Event m = burning("merge", BOB, "merge", "", 20, YES, "31");
        burn(m, NO, "31");
        apply(m, 20);
        state.checkConservation(cfg);
        assertEquals(new BigInteger("113"), state.vaultCollateral);
        assertNull(state.outcome);
    }

    // --- multi-outcome complete sets (phase 5) -----------------------------

    @Test
    public void multiOutcomeSplitMergeKeepsConservation() {
        Event c = event("mcreate", ALICE, "create", "", 1);
        burn(c, YES, "1000");
        burn(c, A, "1000");
        burn(c, B, "1000");
        executor.applyEvent(state, multiCfg, c, payouts, 1, true);
        assertTrue(state.initialized);
        assertEquals(S, state.vault(YES));
        assertEquals(S, state.vault(A));
        assertEquals(S, state.vault(B));
        state.checkConservation(multiCfg);

        // split C collateral mints C of EACH of the three outcomes
        applyMulti(burning("msplit", BOB, "split", "", 2, COLL, "100"), 2);
        assertEquals(new BigInteger("100"), payoutOf(BOB, YES));
        assertEquals(new BigInteger("100"), payoutOf(BOB, A));
        assertEquals(new BigInteger("100"), payoutOf(BOB, B));
        assertEquals(new BigInteger("100"), state.vaultCollateral);
        state.checkConservation(multiCfg);

        // merge requires all three legs present
        Event shortMerge = burning("mmerge-bad", BOB, "merge", "", 3, YES, "30");
        burn(shortMerge, A, "30");
        applyMulti(shortMerge, 3);
        assertEquals(new BigInteger("100"), state.vaultCollateral);

        Event m = burning("mmerge", BOB, "merge", "", 4, YES, "30");
        burn(m, A, "30");
        burn(m, B, "30");
        applyMulti(m, 4);
        assertEquals(new BigInteger("70"), state.vaultCollateral);
        state.checkConservation(multiCfg);
    }

    @Test
    public void multiOutcomeResolvePaysWinningTokenOnly() {
        Event c = event("mcreate", ALICE, "create", "", 1);
        burn(c, YES, "1000");
        burn(c, A, "1000");
        burn(c, B, "1000");
        executor.applyEvent(state, multiCfg, c, payouts, 1, true);
        applyMulti(burning("msplit", BOB, "split", "", 2, COLL, "100"), 2);

        // a committee member names the A token as the winner
        applyMulti(event("r1", R1, "resolve", A, 1001), 1001);
        applyMulti(event("r2", R2, "resolve", A, 1002), 1002);
        assertTrue(PredictionState.PENDING.equals(state.status));
        executor.applyLiveness(state, multiCfg, 1102, payouts, true);
        assertTrue(PredictionState.FINAL.equals(state.status));
        assertEquals(A, state.outcome);

        applyMulti(burning("redeem", BOB, "redeem", "", 1103, A, "40"), 1103);
        assertEquals(new BigInteger("40"), payoutOf(BOB, COLL));
        // losing outcomes are worthless
        applyMulti(burning("redeem-lose", BOB, "redeem", "", 1104, YES, "40"), 1104);
        assertEquals(new BigInteger("40"), payoutOf(BOB, COLL));
        state.checkConservation(multiCfg);
    }

    @Test
    public void multiOutcomeInvalidRedeemsEveryLeg() {
        Event c = event("mcreate", ALICE, "create", "", 1);
        burn(c, YES, "1000");
        burn(c, A, "1000");
        burn(c, B, "1000");
        executor.applyEvent(state, multiCfg, c, payouts, 1, true);
        applyMulti(burning("msplit", BOB, "split", "", 2, COLL, "100"), 2);

        executor.applyLiveness(state, multiCfg, 1500, payouts, true);
        assertEquals("invalid", state.outcome);

        // complete set across all three legs: 25 each -> 25 collateral
        Event r = burning("mredeem", BOB, "redeem", "", 1501, YES, "25");
        burn(r, A, "25");
        burn(r, B, "25");
        applyMulti(r, 1501);
        assertEquals(new BigInteger("25"), payoutOf(BOB, COLL));
        state.checkConservation(multiCfg);

        // an incomplete set is refused: no minimum-leg payout, every burned
        // leg is returned instead of being silently consumed
        Event r2 = burning("mredeem2", ALICE, "redeem", "", 1502, YES, "10");
        burn(r2, A, "6");
        burn(r2, B, "4");
        applyMulti(r2, 1502);
        assertEquals(BigInteger.ZERO, payoutOf(ALICE, COLL));
        assertEquals(new BigInteger("10"), payoutOf(ALICE, YES));
        assertEquals(new BigInteger("6"), payoutOf(ALICE, A));
        assertEquals(new BigInteger("4"), payoutOf(ALICE, B));
        state.checkConservation(multiCfg);
    }

    private void applyMulti(Event e, long now) {
        executor.applyEvent(state, multiCfg, e, payouts, now, true);
    }

    // --- staked optimistic oracle (phase 4) --------------------------------

    @Test
    public void stakedProposalFinalizesAndRefundsProposerBond() {
        stakedCreate();
        applyStaked(burning("split", BOB, "split", "", 2, COLL, "100"), 2);

        // anyone may propose after resolutionTime with the bond (no committee)
        applyStaked(burning("propose", BOB, "resolve", "yes", 1001, COLL, "10"), 1001);
        assertTrue(PredictionState.PENDING.equals(state.status));
        assertEquals(BOB, state.proposer);
        assertEquals(YES, state.proposalOutcome);

        // still live inside the challenge window
        livenessStaked(1100);
        assertTrue(PredictionState.PENDING.equals(state.status));

        // window closes with no challenge: proposal stands, bond returned
        livenessStaked(1101);
        assertTrue(PredictionState.FINAL.equals(state.status));
        assertEquals(YES, state.outcome);
        assertEquals(new BigInteger("10"), payoutOf(BOB, COLL));

        applyStaked(burning("redeem", BOB, "redeem", "", 1102, YES, "30"), 1102);
        assertEquals(new BigInteger("40"), payoutOf(BOB, COLL));
        state.checkConservation(stakedCfg);
    }

    @Test
    public void stakedBondBelowMinimumIsIgnored() {
        stakedCreate();
        // under-bonded proposal is rejected (still OPEN)
        applyStaked(burning("weak", BOB, "resolve", "yes", 1001, COLL, "9"), 1001);
        assertTrue(PredictionState.OPEN.equals(state.status));
        assertNull(state.proposer);
        // exactly the minimum is accepted, and the proposer need not be a committee member
        applyStaked(burning("ok", BOB, "resolve", "yes", 1001, COLL, "10"), 1001);
        assertTrue(PredictionState.PENDING.equals(state.status));
    }

    @Test
    public void stakedProposalBeforeResolutionTimeIsIgnored() {
        stakedCreate();
        applyStaked(burning("early", BOB, "resolve", "yes", 999, COLL, "10"), 999);
        assertTrue(PredictionState.OPEN.equals(state.status));
        assertNull(state.proposer);
    }

    @Test
    public void stakedChallengeAndVoteSlashesTheLiar() {
        stakedCreate();
        applyStaked(burning("split", BOB, "split", "", 2, COLL, "100"), 2);

        // BOB proposes YES with a 10 bond; ALICE challenges NO with a 10 bond
        applyStaked(burning("propose", BOB, "resolve", "yes", 1001, COLL, "10"), 1001);
        applyStaked(burning("challenge", ALICE, "dispute", "no", 1050, COLL, "10"), 1050);
        assertTrue(PredictionState.VOTING.equals(state.status));
        assertEquals(1110, state.voteDeadlineSec);

        // CAROL backs NO with 20; DAVE backs YES with 5 -> NO wins 30 vs 15
        applyStaked(burning("vote-no", "carol", "vote", "no", 1060, COLL, "20"), 1060);
        applyStaked(burning("vote-yes", "dave", "vote", "yes", 1061, COLL, "5"), 1061);

        livenessStaked(1110);
        assertTrue(PredictionState.FINAL.equals(state.status));
        assertEquals(NO, state.outcome);

        // loser BOB's 10-bond is shared among the NO winners proportional to stake:
        // ALICE (challenger, 10) -> 10 + 10*10/30 = 13; CAROL (20) -> 20 + 20*10/30 = 26
        assertEquals(new BigInteger("13"), payoutOf(ALICE, COLL));
        assertEquals(new BigInteger("26"), payoutOf("carol", COLL));
        assertEquals(BigInteger.ZERO, payoutOf(BOB, COLL));
        assertEquals(BigInteger.ZERO, payoutOf("dave", COLL));
        state.checkConservation(stakedCfg);

        // NO holders redeem against the vault
        applyStaked(burning("redeem", BOB, "redeem", "", 1111, NO, "40"), 1111);
        assertEquals(new BigInteger("40"), payoutOf(BOB, COLL));
        state.checkConservation(stakedCfg);
    }

    @Test
    public void stakedTieVoidsAndRefundsBothBonds() {
        stakedCreate();
        applyStaked(burning("split", BOB, "split", "", 2, COLL, "100"), 2);
        applyStaked(burning("propose", BOB, "resolve", "yes", 1001, COLL, "10"), 1001);
        applyStaked(burning("challenge", ALICE, "dispute", "no", 1050, COLL, "10"), 1050);

        livenessStaked(1110);
        assertTrue(PredictionState.FINAL.equals(state.status));
        assertEquals("invalid", state.outcome);
        assertEquals(new BigInteger("10"), payoutOf(BOB, COLL));
        assertEquals(new BigInteger("10"), payoutOf(ALICE, COLL));
        state.checkConservation(stakedCfg);
    }

    @Test
    public void stakedTieRefundsEveryVoterStake() {
        stakedCreate();
        applyStaked(burning("split", BOB, "split", "", 2, COLL, "100"), 2);
        applyStaked(burning("propose", BOB, "resolve", "yes", 1001, COLL, "10"), 1001);
        applyStaked(burning("challenge", ALICE, "dispute", "no", 1050, COLL, "10"), 1050);
        applyStaked(burning("vote-yes", "carol", "vote", "yes", 1060, COLL, "5"), 1060);
        applyStaked(burning("vote-no", "dave", "vote", "no", 1061, COLL, "5"), 1061);

        // 10 + 5 == 10 + 5: a real tie, not merely equal bonds.
        livenessStaked(1110);
        assertTrue(PredictionState.FINAL.equals(state.status));
        assertEquals("invalid", state.outcome);
        assertEquals(new BigInteger("10"), payoutOf(BOB, COLL), "proposer bond returned");
        assertEquals(new BigInteger("10"), payoutOf(ALICE, COLL), "challenger bond returned");
        assertEquals(new BigInteger("5"), payoutOf("carol", COLL), "winning-side voter stake returned");
        assertEquals(new BigInteger("5"), payoutOf("dave", COLL), "losing-side voter stake returned on a tie");
        state.checkConservation(stakedCfg);
    }

    @Test
    public void pendingQuorumIsNotReplacedByAutoInvalidation() {
        apply(createEvent("create"), 1);
        apply(event("r1", R1, "resolve", "yes", 1001), 1001);
        apply(event("r2", R2, "resolve", "yes", 1002), 1002);
        assertTrue(PredictionState.PENDING.equals(state.status));

        // resolutionTime + autoInvalidSec == 1500. A market that already
        // reached quorum must still finalize its voted outcome when it is
        // first touched after that deadline (it was simply quiet).
        executor.applyLiveness(state, cfg, 1700, payouts, true);
        assertTrue(PredictionState.FINAL.equals(state.status));
        assertEquals(YES, state.outcome);
        state.checkConservation(cfg);
    }

    @Test
    public void stakedNoProposalAutoInvalidates() {
        stakedCreate();
        applyStaked(burning("split", BOB, "split", "", 2, COLL, "100"), 2);
        livenessStaked(1500);
        assertTrue(PredictionState.FINAL.equals(state.status));
        assertEquals("invalid", state.outcome);
        state.checkConservation(stakedCfg);
    }

    @Test
    public void stakedCheckpointRoundTrips() {
        stakedCreate();
        applyStaked(burning("split", BOB, "split", "", 2, COLL, "100"), 2);
        applyStaked(burning("propose", BOB, "resolve", "yes", 1001, COLL, "10"), 1001);
        applyStaked(burning("challenge", ALICE, "dispute", "no", 1050, COLL, "10"), 1050);
        applyStaked(burning("vote", "carol", "vote", "no", 1060, COLL, "20"), 1060);

        PredictionState back = PredictionState.fromBytes(state.toBytes());
        assertEquals(state.status, back.status);
        assertEquals(state.proposer, back.proposer);
        assertEquals(state.proposalOutcome, back.proposalOutcome);
        assertEquals(state.proposerBond, back.proposerBond);
        assertEquals(state.challenger, back.challenger);
        assertEquals(state.challengeOutcome, back.challengeOutcome);
        assertEquals(state.challengerBond, back.challengerBond);
        assertEquals(state.voteWeights, back.voteWeights);
        assertEquals(state.voteOutcomeByVoter, back.voteOutcomeByVoter);
        assertEquals(state.voteAmountByVoter, back.voteAmountByVoter);
        assertEquals(state.voteDeadlineSec, back.voteDeadlineSec);
    }

    @Test
    void payoutDestinationsSurviveTheCheckpoint() {
        // A bond refund may be owed several beacons after the beneficiary's
        // event is no longer referenced, so the script must be durable state.
        PredictionState withScripts = PredictionState.fresh();
        withScripts.payoutScripts.put(ALICE, "76a91400ff88ac");
        PredictionState back = PredictionState.fromBytes(withScripts.toBytes());
        assertEquals("76a91400ff88ac", back.payoutScripts.get(ALICE));
    }
}
