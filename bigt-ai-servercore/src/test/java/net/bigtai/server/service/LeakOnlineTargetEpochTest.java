package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.Utils;

/**
 * H1 regression: the inactivity leak's online set for epoch E must come from
 * canonical, justified-source votes for target epoch E itself. A validator
 * that only votes for the adjacent target epoch E-1 is not online for E, even
 * though the old union of chosen voters for E-1/E/E+1 counted it.
 */
class LeakOnlineTargetEpochTest {

    @Test
    void anAdjacentTargetEpochVoteIsNotOnlineForTheLeakEpoch() throws Exception {
        LeakBondFixture fixture = new LeakBondFixture();
        PQKey online = PQKey.createNew();
        fixture.buildChainWithOnlineVoteTarget(online, List.of(online),
                LeakBondFixture.LEAK_EPOCH - 1L);
        fixture.deposit(online, StakeService.MIN_STAKE);
        String hex = Utils.HEX.encode(online.getPubKey());

        Set<String> voters = CasperService.votersInEpochWindow(LeakBondFixture.LEAK_EPOCH,
                fixture.boundary, fixture.proxy(), fixture.slots, null);

        assertFalse(voters.contains(hex),
                "a vote for target epoch E-1 is not proof of being online for leak epoch E");
    }

    @Test
    void aVoteForTheLeakEpochItselfIsStillOnline() throws Exception {
        LeakBondFixture fixture = new LeakBondFixture();
        PQKey online = PQKey.createNew();
        fixture.buildChain(online, List.of(online));
        fixture.deposit(online, StakeService.MIN_STAKE);
        String hex = Utils.HEX.encode(online.getPubKey());

        Set<String> voters = CasperService.votersInEpochWindow(LeakBondFixture.LEAK_EPOCH,
                fixture.boundary, fixture.proxy(), fixture.slots, null);

        assertTrue(voters.contains(hex),
                "a canonical vote for the leak epoch keeps the validator online");
    }

    /**
     * H1 acceptance: running the real leak application must actually reduce a
     * validator that skipped the leak epoch (voted only an adjacent target) and
     * a target-epoch EQUIVOCATOR (whose first valid copy is in the fold's
     * chosen set), while an every-epoch validator is untouched. Two independent
     * stores must leak the identical amounts.
     */
    @Test
    void skippedAndEquivocatingValidatorsAreLeakedWhileAnEveryEpochValidatorIsUntouched()
            throws Exception {
        PQKey every = PQKey.createNew();
        PQKey skipped = PQKey.createNew();
        PQKey equivocator = PQKey.createNew();
        BigInteger everyInitial = BigInteger.valueOf(1_000_000);
        BigInteger skippedInitial = BigInteger.valueOf(3_000_000);
        BigInteger equivocatorInitial = BigInteger.valueOf(2_000_000);
        List<PQKey> finalityVoters = List.of(every, skipped, equivocator);
        List<LeakBondFixture.OnlineVote> onlineVotes = List.of(
                LeakBondFixture.OnlineVote.target(skipped, LeakBondFixture.LEAK_EPOCH - 1L),
                LeakBondFixture.OnlineVote.equivocating(equivocator, LeakBondFixture.LEAK_EPOCH));

        LeakBondFixture first = leakFixture(finalityVoters, onlineVotes, every,
                every, everyInitial, skipped, skippedInitial, equivocator, equivocatorInitial);
        LeakBondFixture second = leakFixture(finalityVoters, onlineVotes, every,
                every, everyInitial, skipped, skippedInitial, equivocator, equivocatorInitial);

        String everyHex = Utils.HEX.encode(every.getPubKey());
        String skippedHex = Utils.HEX.encode(skipped.getPubKey());
        String equivocatorHex = Utils.HEX.encode(equivocator.getPubKey());
        Set<String> voters = CasperService.votersInEpochWindow(LeakBondFixture.LEAK_EPOCH,
                first.boundary, first.proxy(), first.slots, null);
        assertTrue(voters.contains(everyHex),
                "the every-epoch validator's canonical target-E vote is online");
        assertFalse(voters.contains(skippedHex),
                "an adjacent-target vote is not online for the skipped leak epoch");
        assertFalse(voters.contains(equivocatorHex),
                "a chain-visible target equivocator is excluded even when its first copy is canonical");

        LeakBondFixture.casper(first.params).applyInactivityLeak(LeakBondFixture.LEAK_EPOCH,
                first.boundary, first.proxy());
        LeakBondFixture.casper(second.params).applyInactivityLeak(LeakBondFixture.LEAK_EPOCH,
                second.boundary, second.proxy());

        assertEquals(everyInitial, first.amount(every.getPubKey()),
                "the every-epoch validator is untouched by the leak");
        assertTrue(first.amount(skipped.getPubKey()).compareTo(skippedInitial) < 0,
                "the validator that skipped the leak epoch has its stake reduced");
        assertTrue(first.amount(equivocator.getPubKey()).compareTo(equivocatorInitial) < 0,
                "a chain-visible equivocator is leaked instead of counted online");

        assertEquals(first.amount(every.getPubKey()), second.amount(every.getPubKey()),
                "two stores agree on the untouched validator");
        assertEquals(first.amount(skipped.getPubKey()), second.amount(skipped.getPubKey()),
                "two stores agree on the skipped-epoch leak amount");
        assertEquals(first.amount(equivocator.getPubKey()), second.amount(equivocator.getPubKey()),
                "two stores agree on the equivocator leak amount");
    }

    private static LeakBondFixture leakFixture(List<PQKey> finalityVoters,
            List<LeakBondFixture.OnlineVote> onlineVotes, PQKey everyEpochVoter) throws Exception {
        LeakBondFixture fixture = new LeakBondFixture();
        fixture.buildChain(finalityVoters, onlineVotes, everyEpochVoter);
        return fixture;
    }

    private static LeakBondFixture leakFixture(List<PQKey> finalityVoters,
            List<LeakBondFixture.OnlineVote> onlineVotes, PQKey everyEpochVoter,
            Object... deposits) throws Exception {
        LeakBondFixture fixture = leakFixture(finalityVoters, onlineVotes, everyEpochVoter);
        for (int i = 0; i < deposits.length; i += 2) {
            fixture.deposit((PQKey) deposits[i], (BigInteger) deposits[i + 1]);
        }
        return fixture;
    }
}
