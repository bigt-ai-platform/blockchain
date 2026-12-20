package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
}
