package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.server.service.StakeService;
import net.bigtai.utils.Json;

/**
 * Direction-based reconciliation tallies — the 2026-10-02 ORDER finality
 * freeze.
 *
 * <p>After a first-wins sibling split the old tally in
 * {@code GhostService.shouldAdoptBranch} attributed each validator's latest
 * vote to the branch carrying its HIGHEST-slot embedded COPY (copy-slot
 * comparison), never consulting the vote's {@code beaconBlockHash}. A proposer
 * embeds whatever gossip it hears, so a branch could claim every validator
 * merely by embedding their attestations about the OTHER branch: a fake
 * supermajority that flip-flopped as embeds starved and re-extended. Live
 * symptom: the same node logging `candidate=0 current=4 → adopt=false` and
 * `candidate=4 current=0 → adopt=true` minutes apart, confirmed tips
 * oscillating across siblings (eu1/eu5 flipped Q→P→Q within five minutes),
 * checkpoint attempts fragmenting at 32–64M of the 106.7M needed, and
 * finality frozen at epoch 2527 since 06:13.
 *
 * <p>The fix: a validator's latest embedded vote counts for the branch it
 * NAMES (walked down to the reward-chain split), so copies sitting on the
 * candidate about the current branch count for the CURRENT branch, and
 * vice versa. Each fixture below pins one direction of that attribution plus
 * its antisymmetric complement — under the old copy-slot rule both first
 * assertions return the WRONG answer (adopt/keep inverted).
 */
public class VoteDirectionReconcileTest extends AbstractIntegrationTest {

    @org.springframework.beans.factory.annotation.Autowired
    private StakeService stakeService;

    private List<PQKey> validators;
    private long blockNonce;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        blockNonce = 0;
        validators = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            PQKey k = PQKey.createNew();
            validators.add(k);
            store.saveStakeDeposit(new StakeRecord(k.getPubKey(), StakeService.MIN_STAKE, k.getPubKeyHash()));
            stakeService.activateValidator(k.getPubKey(), 0, store);
        }
    }

    /**
     * Persists and confirms a BEACON, optionally carrying SlotData
     * attestations. Direct store writes (like the sync-fork fixtures): no
     * connect pass runs, so the confirmed tip never moves under the test.
     */
    private Block confirmedBeacon(Block prev, Sha256Hash prevRewardHash, long chainlength,
            Long slot, List<AttestationData> attestations) throws Exception {
        Block b = Block.createBlock(networkParameters, prev, prev);
        b.setBlockType(net.bigtai.core.BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(networkParameters);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(prevRewardHash);
        ri.setBlocks(new java.util.HashSet<>());
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        if (slot != null) {
            net.bigtai.core.SlotData sd = new net.bigtai.core.SlotData(slot,
                    slot / networkParameters.getSlotsPerEpoch(), 0, prev.getHash());
            sd.setAttestations(attestations);
            sd.setAttestationRoot(
                    net.bigtai.server.service.CasperService.computeAttestationRoot(attestations));
            Transaction slotTx = slotDataTx(sd);
            b.addTransaction(slotTx);
        }
        // Give every fixture block a distinct time so two sibling no-SlotData
        // beacons built in the same wall-clock second cannot accidentally
        // collide into one hash and hide the branch comparison below.
        b.setTime(1_700_000_000L + blockNonce++);
        store.put(b);
        store.insertReward(b.getHash(), prevRewardHash, chainlength);
        // K3/C4: the canonical reward chain holds at most ONE confirmed row per
        // chainlength. This fixture builds parallel branches, so stand the
        // previous sibling down first, exactly as the reorg unwind does.
        net.bigtai.core.TXReward existing = store.getRewardConfirmedAtHeight(chainlength);
        if (existing != null && existing.getBlockHash() != null
                && !existing.getBlockHash().equals(b.getHash())) {
            store.updateRewardConfirmed(existing.getBlockHash(), false);
        }
        store.updateRewardConfirmed(b.getHash(), true);
        return b;
    }

    /** One signed vote per validator naming {@code target} as both head and target. */
    private List<AttestationData> headVotes(long slot, Sha256Hash source, Sha256Hash target)
            throws Exception {
        return headVotes(slot, source, target, target);
    }

    /** One signed vote per validator: head vote names {@code head}, target commits to {@code target}. */
    private List<AttestationData> headVotes(long slot, Sha256Hash source, Sha256Hash head, Sha256Hash target)
            throws Exception {
        List<AttestationData> out = new ArrayList<>();
        for (PQKey k : validators) {
            AttestationData att = new AttestationData();
            att.setSlot(AttestationData.assignedSlot(k.getPubKey(), slot / networkParameters.getSlotsPerEpoch(),
                    networkParameters.getSlotsPerEpoch()));
            att.setEpoch(slot / networkParameters.getSlotsPerEpoch());
            att.setSourceEpoch(0);
            att.setTargetEpoch(0);
            att.setBeaconBlockHash(head);
            att.setSourceCheckpoint(source);
            att.setTargetCheckpoint(target);
            att.setValidatorPubkey(k.getPubKey());
            net.bigtai.server.service.AttestationSigner.sign(att, k, networkParameters);
            out.add(att);
        }
        return out;
    }

    private long totalValidators() throws Exception {
        return store.getActiveStakeDeposits().size();
    }

    /**
     * The incident shape, direction 1: the CANDIDATE branch embeds the only
     * (freshest) copies of every validator's votes, but those votes NAME the
     * current branch's head. Copy-slot attribution counted all of them for the
     * candidate — a 3-of-3 fake supermajority that adopted and then flip-flopped
     * on the next embed. Direction attribution must count them for the branch
     * they name: keep the current tip, and adopt it in the mirror direction.
     */
    @Test
    public void votesNamingCurrentKeepItDespiteCandidateCopyFreshness() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block s = confirmedBeacon(genesis, genesis.getHash(), 1L, null, List.of());

        // Current branch tip (cl 2): no SlotData — it embeds NO vote copies.
        Block current = confirmedBeacon(s, s.getHash(), 2L, null, List.of());
        // Candidate branch tip (cl 2): embeds all three validators' votes at
        // slot 11, every one of them naming CURRENT's head — the freshest
        // copies live on the candidate, but the votes point the other way.
        List<AttestationData> votes = headVotes(11L, s.getHash(), current.getHash());
        Block candidate = confirmedBeacon(s, s.getHash(), 2L, 11L, votes);

        assertFalse(current.getHash().equals(candidate.getHash()), "branches must diverge");
        assertEquals(2L, store.getRewardChainLength(current.getHash()), "current tip at cl 2");
        assertEquals(2L, store.getRewardChainLength(candidate.getHash()), "candidate tip at cl 2");

        long total = totalValidators();
        assertFalse(ghostService.shouldAdoptBranch(store, current.getHash(), candidate.getHash(), total),
                "votes naming the current branch must keep it, even though the candidate "
                        + "embeds the freshest copies of them (copy-slot rule adopted here)");
        assertTrue(ghostService.shouldAdoptBranch(store, candidate.getHash(), current.getHash(), total),
                "antisymmetry: with current/candidate swapped the same votes now name the "
                        + "candidate, so the decision must invert to adopt");
    }

    /**
     * The incident shape, direction 2 (mirror): the CURRENT branch embeds the
     * vote copies, but they NAME the candidate's head — the majority has
     * switched sides and said so. Copy-slot attribution counted them for the
     * current branch and refused forever (the other wedge: `candidate=0
     * current=4` pinning a starved branch). Direction attribution must follow
     * the votes: adopt the candidate, refuse it in the mirror direction.
     */
    @Test
    public void votesNamingCandidateAdoptDespiteCopiesSittingOnCurrent() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block s = confirmedBeacon(genesis, genesis.getHash(), 1L, null, List.of());

        // Candidate branch tip (cl 2): no SlotData — embeds NO vote copies.
        Block candidate = confirmedBeacon(s, s.getHash(), 2L, null, List.of());
        // Current branch tip (cl 2): embeds all three validators' votes at
        // slot 10, every one of them naming the CANDIDATE's head.
        List<AttestationData> votes = headVotes(10L, s.getHash(), candidate.getHash());
        Block current = confirmedBeacon(s, s.getHash(), 2L, 10L, votes);

        assertFalse(current.getHash().equals(candidate.getHash()), "branches must diverge");
        assertEquals(2L, store.getRewardChainLength(current.getHash()), "current tip at cl 2");
        assertEquals(2L, store.getRewardChainLength(candidate.getHash()), "candidate tip at cl 2");

        long total = totalValidators();
        assertTrue(ghostService.shouldAdoptBranch(store, current.getHash(), candidate.getHash(), total),
                "votes naming the candidate must adopt it, even though the copies sit on the "
                        + "current branch (copy-slot rule refused here)");
        assertFalse(ghostService.shouldAdoptBranch(store, candidate.getHash(), current.getHash(), total),
                "antisymmetry: with current/candidate swapped the same votes now name the "
                        + "current branch, so the decision must invert to keep");
    }

    /**
     * The 2026-12-23 item 16 rule: when every vote's target checkpoint is
     * shared history at/below the fork split, target attribution alone leaves
     * the tallies at zero. The vote's named HEAD decides the branch then (so a
     * proposer cannot grind a same-target sibling inside the epoch by
     * resampling its hash); the branch the heads name wins regardless of which
     * branch embeds the copy or which branch is longer by one block.
     */
    @Test
    public void sharedTargetVotesAttributeToTheHeadTheyName() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block s = confirmedBeacon(genesis, genesis.getHash(), 1L, null, List.of());

        // Short branch (cl 2) and long branch (cl 3), siblings of s.
        Block shortBranch = confirmedBeacon(s, s.getHash(), 2L, null, List.of());
        Block longMid = confirmedBeacon(s, s.getHash(), 2L, null, List.of());
        // The long branch embeds all three validators' votes whose HEADS name
        // the short branch, but whose TARGETS commit to the shared split s.
        List<AttestationData> votes = headVotes(11L, genesis.getHash(),
                shortBranch.getHash(), s.getHash());
        Block longTip = confirmedBeacon(longMid, longMid.getHash(), 3L, 11L, votes);

        assertEquals(3L, store.getRewardChainLength(longTip.getHash()), "long tip at cl 3");
        assertEquals(2L, store.getRewardChainLength(shortBranch.getHash()), "short tip at cl 2");

        long total = totalValidators();
        // The votes sit on longTip but their heads name shortBranch; item 16
        // attributes shared-target votes to that named head, in both directions.
        assertTrue(ghostService.shouldAdoptBranch(store, longTip.getHash(), shortBranch.getHash(), total),
                "shared-target votes whose heads name shortBranch support shortBranch as candidate");
        assertFalse(ghostService.shouldAdoptBranch(store, shortBranch.getHash(), longTip.getHash(), total),
                "antisymmetry: with shortBranch current the same votes keep it");
    }
}
