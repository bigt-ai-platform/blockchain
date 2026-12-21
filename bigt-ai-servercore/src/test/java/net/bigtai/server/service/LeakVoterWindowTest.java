package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
        fixture.deposit(online, net.bigtai.server.service.StakeService.MIN_STAKE);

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
        fixture.deposit(online, net.bigtai.server.service.StakeService.MIN_STAKE);

        // The only votes are for epochs 1..4 and 11. Epoch 8 is more than one
        // epoch away, so no canonical target is in range.
        Set<String> voters = CasperService.votersInEpochWindow(LeakBondFixture.LEAK_EPOCH - 3,
                fixture.boundary, fixture.proxy(), fixture.slots, null);

        assertTrue(voters.isEmpty(),
                "a vote outside the canonical target epochs (+/-1) is not online");
    }

    /**
     * 2026-12-21 review item 8 (decision 3): a stalling coalition voting a
     * NON-canonical target must not be counted online and must be leaked.
     */
    @Test
    void aVoteForANonCanonicalTargetIsNotOnline() throws Exception {
        LeakBondFixture fixture = new LeakBondFixture();
        PQKey coalition = PQKey.createNew();
        PQKey finalityVoter = PQKey.createNew();
        fixture.buildChain(coalition, List.of(finalityVoter), true);
        fixture.deposit(finalityVoter, net.bigtai.server.service.StakeService.MIN_STAKE);

        Set<String> voters = CasperService.votersInEpochWindow(LeakBondFixture.LEAK_EPOCH,
                fixture.boundary, fixture.proxy(), fixture.slots, null);

        assertFalse(voters.contains(Utils.HEX.encode(coalition.getPubKey())),
                "an embedded vote with a wrong target checkpoint is not proof of being online");
    }

    @Test
    void aPrunedBeaconInTheWindowReadsBranchFactsAndKeepsTheSameVoterSet() throws Exception {
        LeakBondFixture fixture = new LeakBondFixture();
        PQKey online = PQKey.createNew();
        fixture.buildChain(online, List.of(online));
        fixture.deposit(online, StakeService.MIN_STAKE);
        Set<String> full = CasperService.votersInEpochWindow(LeakBondFixture.LEAK_EPOCH,
                fixture.boundary, fixture.proxy(), fixture.slots, null);
        String onlineHex = Utils.HEX.encode(online.getPubKey());
        assertTrue(full.contains(onlineHex));

        fixture.recordFacts();
        // Block 5 carries epoch 4's finality votes. Pruning it must not stop
        // the window walk before the justified source checkpoint is derived.
        fixture.prune(fixture.blockAt(LeakBondFixture.FINALIZED_EPOCH + 1L));
        Set<String> pruned = CasperService.votersInEpochWindow(LeakBondFixture.LEAK_EPOCH,
                fixture.boundary, fixture.proxy(), fixture.slots, null);
        assertEquals(full, pruned,
                "physical pruning must not change the inactivity-leak online voter set");
    }

    /**
     * 2026-12-23 review (C3): the leak voter window must REFUSE a vote whose
     * target is canonical for the leak epoch but whose source checkpoint is not
     * justified on the chain. This drives the real fold path, not a helper.
     */
    @Test
    void aCanonicalTargetVoteWithAnUnjustifiedSourceIsNotOnline() throws Exception {
        LeakBondFixture fixture = new LeakBondFixture();
        PQKey coalition = PQKey.createNew();
        PQKey finalityVoter = PQKey.createNew();
        // The coalition votes for LEAK_EPOCH but sources epoch 8, which the
        // chain never justified (only epochs 1..4 are finalized).
        fixture.buildChain(List.of(finalityVoter),
                List.of(LeakBondFixture.OnlineVote.unjustifiedSource(coalition,
                        LeakBondFixture.LEAK_EPOCH, 8L, null)),
                null);
        fixture.deposit(finalityVoter, net.bigtai.server.service.StakeService.MIN_STAKE);
        fixture.deposit(coalition, net.bigtai.server.service.StakeService.MIN_STAKE);

        Set<String> voters = CasperService.votersInEpochWindow(LeakBondFixture.LEAK_EPOCH,
                fixture.boundary, fixture.proxy(), fixture.slots, null);

        assertFalse(voters.contains(Utils.HEX.encode(coalition.getPubKey())),
                "a vote with an unjustified source checkpoint must not prove the validator online");
    }

    @Test
    void anExcludedEquivocatorStaysOut() throws Exception {
        LeakBondFixture fixture = new LeakBondFixture();
        PQKey online = PQKey.createNew();
        fixture.buildChain(online, List.of(online));
        fixture.deposit(online, net.bigtai.server.service.StakeService.MIN_STAKE);
        String hex = Utils.HEX.encode(online.getPubKey());

        Set<String> voters = CasperService.votersInEpochWindow(LeakBondFixture.LEAK_EPOCH,
                fixture.boundary, fixture.proxy(), fixture.slots, Set.of(hex));

        assertFalse(voters.contains(hex));
    }
}
