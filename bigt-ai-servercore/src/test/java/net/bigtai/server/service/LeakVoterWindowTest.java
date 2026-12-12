package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.Utils;

/**
 * 2026-12-20 review item 1: the leak's "online" set must be decided on the
 * CHAIN axis. Honest votes carry a wall-clock slot counted from the 2018
 * origin, while a chain epoch is derived from chainlength, so the two ranges
 * never intersect. The chain fact is the chainlength of the beacon embedding
 * the vote; these tests build that chain with {@link LeakBondFixture}, whose
 * votes now use wall-clock slots exactly like {@code ValidatorDutyService}.
 */
class LeakVoterWindowTest {

    @Test
    void aWallClockVoteEmbeddedInTheEpochWindowCountsOnline() throws Exception {
        LeakBondFixture fixture = new LeakBondFixture();
        PQKey online = PQKey.createNew();
        PQKey offline = PQKey.createNew();
        fixture.buildChain(online, List.of(online));

        Set<String> voters = CasperService.votersInEpochWindow(LeakBondFixture.LEAK_EPOCH,
                fixture.boundary, fixture.proxy(), fixture.slots, null);

        assertTrue(voters.contains(Utils.HEX.encode(online.getPubKey())),
                "a validator whose vote is embedded in the epoch window is online");
        assertFalse(voters.contains(Utils.HEX.encode(offline.getPubKey())),
                "a validator with no vote in the window is offline");
    }

    @Test
    void aVoteFromAnotherEpochWindowDoesNotCount() throws Exception {
        LeakBondFixture fixture = new LeakBondFixture();
        PQKey online = PQKey.createNew();
        fixture.buildChain(online, List.of(online));

        // The only votes are for epochs 1..4 and 11. Epoch 10 has none.
        Set<String> voters = CasperService.votersInEpochWindow(LeakBondFixture.LEAK_EPOCH - 1,
                fixture.boundary, fixture.proxy(), fixture.slots, null);

        assertTrue(voters.isEmpty(),
                "a vote embedded in a different epoch's chainlength window is not online");
    }

    @Test
    void anExcludedEquivocatorStaysOut() throws Exception {
        LeakBondFixture fixture = new LeakBondFixture();
        PQKey online = PQKey.createNew();
        fixture.buildChain(online, List.of(online));
        String hex = Utils.HEX.encode(online.getPubKey());

        Set<String> voters = CasperService.votersInEpochWindow(LeakBondFixture.LEAK_EPOCH,
                fixture.boundary, fixture.proxy(), fixture.slots, Set.of(hex));

        assertFalse(voters.contains(hex));
    }
}
