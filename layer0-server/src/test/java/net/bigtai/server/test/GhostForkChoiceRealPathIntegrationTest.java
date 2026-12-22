package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Utils;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.StakeService;

/**
 * C-2 (2026-12-23 re-review): real proposer + real confirmation path on
 * PostgreSQL. The elected proposer must build on the branch-derived GHOST head
 * regardless of an unconfirmed local STAKE row or wall clock, and a gossiped
 * vote whose target block is not stored must carry zero weight rather than
 * falling back to node-local stake.
 */
public class GhostForkChoiceRealPathIntegrationTest extends AbstractIntegrationTest {

    @Autowired
    private StakeService stakeService;

    @Autowired
    private SlotService slotService;

    private List<PQKey> validators;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        ghostService.restoreState();
        casperService.restoreState();
        validators = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            PQKey k = PQKey.createNew();
            StakeRecord rec = new StakeRecord(k.getPubKey(), StakeService.MIN_STAKE, k.getPubKeyHash());
            store.saveStakeDeposit(rec);
            stakeService.activateValidator(k.getPubKey(), 0, store);
            validators.add(k);
        }
    }

    @Test
    public void realProposerExtendsTheBranchHeadDespiteLocalStakeAndClockNoise() throws Exception {
        long startSlot = 1;
        Block b1 = slotService.proposeBeaconBlock(startSlot, electedKey(startSlot), store);
        assertNotNull(b1, "the real proposer must build the first beacon");
        blockGraph.updateChain(false);
        TXReward confirmed = cacheBlockService.getMaxConfirmedReward(store);
        assertNotNull(confirmed, "the proposed beacon must confirm through the real path");
        long chainlength = confirmed.getChainLength();
        assertTrue(chainlength >= 1, "the real confirmation path must advance the chain");

        Sha256Hash root = confirmed.getBlockHash();
        Sha256Hash headBefore = ghostService.executeGhost(root, store);
        long proposerBefore = slotService.selectProposer(startSlot + 1, store);

        // Node-local noise: an unconfirmed STAKE row for a validator that was
        // never confirmed on the branch, plus a far-away wall clock.
        PQKey localOnly = PQKey.createNew();
        StakeRecord unconfirmed = new StakeRecord(localOnly.getPubKey(), StakeService.MIN_STAKE,
                localOnly.getPubKeyHash());
        unconfirmed.setBlockHash(Sha256Hash.of("local-unconfirmed-stake".getBytes()));
        unconfirmed.setActivatedEpoch(0L);
        store.saveStakeDeposit(unconfirmed);
        store.savePosState("pos", "slotsight_" + (startSlot + 1),
                b1.getHash().getBytes());

        long realSeconds = System.currentTimeMillis() / 1000L;
        Utils.setMockClock(realSeconds + 500L);
        try {
            assertEquals(headBefore, ghostService.executeGhost(root, store),
                    "an unconfirmed local STAKE row and a moved wall clock must not change GHOST");
            assertEquals(proposerBefore, slotService.selectProposer(startSlot + 1, store),
                    "the expected proposer must not depend on node-local stake or wall clock");
        } finally {
            Utils.unsetMockClock();
        }

        // The real proposer builds on that same branch head and the real
        // confirmation path accepts the new beacon.
        Block b2 = slotService.proposeBeaconBlock(startSlot + 1, electedKey(startSlot + 1), store);
        assertNotNull(b2, "the real proposer must build the next beacon on the same head");
        RewardInfo ri = new RewardInfo().parseChecked(b2.getTransactions().get(0).getData());
        assertNotNull(ri);
        assertEquals(b1.getHash(), ri.getPrevRewardHash(),
                "the proposer must extend the branch-derived GHOST head");
        blockGraph.updateChain(false);
        long after = cacheBlockService.getMaxConfirmedReward(store).getChainLength();
        assertEquals(chainlength + 1, after,
                "the real confirmation path must confirm the proposed beacon");
    }

    @Test
    public void gossipedVoteForAnUnstoredTargetGetsZeroWeightNotLocalStake() throws Exception {
        PQKey voter = validators.get(0);
        AttestationData attestation = new AttestationData();
        attestation.setSlot(1L);
        attestation.setEpoch(0L);
        attestation.setSourceEpoch(0L);
        attestation.setTargetEpoch(0L);
        attestation.setValidatorPubkey(voter.getPubKey());
        attestation.setBeaconBlockHash(Sha256Hash.of("unstored-target-block".getBytes()));
        attestation.setSourceCheckpoint(Sha256Hash.ZERO_HASH);
        attestation.setTargetCheckpoint(Sha256Hash.ZERO_HASH);

        ghostService.processAttestation(attestation, store);

        boolean persisted = false;
        for (net.bigtai.store.BlockStoreInterface.LatestVote vote : store.getLatestAttestationVotes()) {
            if (java.util.Arrays.equals(voter.getPubKey(), vote.pubkey)) {
                persisted = true;
                break;
            }
        }
        assertFalse(persisted,
                "a vote whose target block has no branch bytes must carry zero weight, "
                        + "not fall back to the node-local stake table");
        assertTrue(ghostService.branchVoteWeight(Sha256Hash.of("unstored-target-block".getBytes()), store) == 0L,
                "the unstored target branch has no derived vote weight");
    }

    private PQKey electedKey(long slot) throws Exception {
        long spe = networkParameters.getSlotsPerEpoch();
        List<StakeRecord> set = SlotService.selectionValidators(slot,
                (Block) slotService.confirmedTipBlock(store), store, spe);
        long idx = slotService.selectProposer(slot, store);
        assertNotNull(idx >= 0 && idx < set.size(), "slot " + slot + " must have an elected proposer");
        byte[] pub = set.get((int) idx).getPubkey();
        for (PQKey k : validators) {
            if (java.util.Arrays.equals(k.getPubKey(), pub)) {
                return k;
            }
        }
        throw new IllegalStateException("slot " + slot + " elects a key the test does not hold");
    }
}
