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
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.server.service.AttestationSigner;
import net.bigtai.server.service.StakeService;

/**
 * C-8 (2026-11-30 review): a side-branch beacon must pass the FULL beacon check
 * before it is connected or can be counted by fork choice.
 *
 * <p>
 * The sync path ({@code addFromSync} → connect queue) used
 * {@code ServiceBaseCheck.checkChainSolidity}, which only checked the reward
 * link and referenced blocks. The proposer election, the slot sequence and the
 * embedded-attestation integrity were never run there, so a heavier branch
 * carrying a beacon signed by a staker who was not that slot's proposer was
 * stored and became a fork-choice candidate.
 *
 * <p>
 * The fixture builds three branches from genesis in a scratch store, then
 * replays them through the real sync path on a fresh node:
 * <ul>
 * <li>canonical: 8 valid beacons (confirmed);</li>
 * <li>valid side branch: 10 beacons, the head embedding three authentic
 * attestations, so it is accepted and becomes the confirmed head;</li>
 * <li>invalid side branch: 12 valid beacons plus a HEADER-valid beacon that
 * reuses its parent's slot and is signed by a different active staker — i.e.
 * signed by someone who is not the elected proposer for that already-proposed
 * slot. That branch is heavier than the confirmed one but must neither be
 * connected nor adopted.</li>
 * </ul>
 */
public class SideBranchBeaconValidationIT extends AbstractIntegrationTest {

    private static final int CANONICAL_LENGTH = 8;
    private static final int VALID_BRANCH_LENGTH = 24;
    private static final int INVALID_PREFIX_LENGTH = 12;

    @org.springframework.beans.factory.annotation.Autowired
    private StakeService stakeService;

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
            validators.add(k);
            store.saveStakeDeposit(new StakeRecord(k.getPubKey(), StakeService.MIN_STAKE, k.getPubKeyHash()));
            stakeService.activateValidator(k.getPubKey(), 0, store);
        }
        rewardService.ensureTestProposer(store);
    }

    /**
     * Reward blocks carry a second-granularity timestamp, so two chains built in
     * the same second from the same genesis are byte-identical. Crossing the
     * boundary makes the branches genuinely diverge.
     */
    private void awaitNextSecond() throws InterruptedException {
        long now = System.currentTimeMillis();
        Thread.sleep(1000 - (now % 1000) + 5);
    }

    /** Builds and CONFIRMS a beacon chain of {@code n} beacons from genesis. */
    private List<Block> buildLocalChain(int n) throws Exception {
        List<Block> out = new ArrayList<>();
        Sha256Hash prev = UtilGeneseBlock.createGenesis(networkParameters).getHash();
        for (int i = 0; i < n; i++) {
            Block b = makeRewardBlock(prev, prev, prev);
            assertNotNull(b, "beacon " + i + " must be created");
            out.add(b);
            prev = b.getHash();
        }
        blockGraph.updateChain(false);
        return out;
    }

    private List<byte[]> serialize(List<Block> chain) {
        List<byte[]> out = new ArrayList<>();
        for (Block b : chain) {
            out.add(b.unsafeBitcoinSerialize());
        }
        return out;
    }

    private SlotData slotDataOf(Block b) throws Exception {
        for (Transaction tx : b.getTransactions()) {
            if (SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
                return SlotDataCodec.decode(tx);
            }
        }
        return null;
    }

    /**
     * Rebuilds {@code template} with a different SlotData (keeps the reward
     * transaction and the header fields that decide the reward-chain position).
     */
    private Block rebuildWithSlotData(Block template, SlotData sd) throws Exception {
        Block parent = store.get(template.getPrevBlockHash());
        assertNotNull(parent, "template parent must be stored");
        Block block = Block.createBlock(networkParameters, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(template.getHeight());
        block.setTime(template.getTimeSeconds());
        block.setLastMiningRewardBlock(template.getLastMiningRewardBlock());
        block.addTransaction(template.getTransactions().get(0));
        block.addTransaction(slotDataTx(sd));
        block.invalidateTransactionHashes();
        return block;
    }

    /** An authentic attestation over {@code target}, attributable to {@code beaconHead}. */
    private AttestationData vote(PQKey key, long targetEpoch, Sha256Hash source, Sha256Hash target,
            Sha256Hash beaconHead) {
        long spe = networkParameters.getSlotsPerEpoch();
        AttestationData a = new AttestationData();
        a.setSlot(AttestationData.assignedSlot(key.getPubKey(), targetEpoch, spe));
        a.setEpoch(targetEpoch);
        a.setSourceEpoch(Math.max(0L, targetEpoch - 1));
        a.setTargetEpoch(targetEpoch);
        a.setSourceCheckpoint(source);
        a.setTargetCheckpoint(target);
        a.setBeaconBlockHash(beaconHead);
        a.setValidatorPubkey(key.getPubKey());
        AttestationSigner.sign(a, key, networkParameters);
        return a;
    }

    /**
     * A valid head for a branch: three authentic attestations naming a block of
     * the same branch as their target, so the branch is retained by fork choice
     * instead of being replaced by an unvoted (but longer) sibling.
     */
    private Block validBranchHead(Block parent, Block votedTarget, List<PQKey> voters) throws Exception {
        Block template = rewardService.createMiningRewardBlock(parent.getHash(),
                blockService.getBlockWrap(parent.getHash(), store),
                blockService.getBlockWrap(parent.getHash(), store), false, store);
        assertNotNull(template, "branch head template must be created");
        SlotData sd = slotDataOf(template);
        assertNotNull(sd, "template must carry SlotData");
        List<AttestationData> votes = new ArrayList<>();
        for (PQKey k : voters) {
            // The votes must not be future-dated relative to the beacon that
            // embeds them (C6). The branch head still sits in epoch 0 here, so
            // target epoch 0; its assigned slots are all <= 31 and the head slot
            // is above that once the branch is long enough.
            votes.add(vote(k, 0, votedTarget.getPrevBlockHash(), votedTarget.getHash(),
                    votedTarget.getHash()));
        }
        sd.setAttestations(votes);
        sd.setAttestationRoot(net.bigtai.server.service.CasperService.computeAttestationRoot(votes));
        // Sign over the NEW commitment (attestations and the rebuilt block are
        // part of it).
        Block head = rebuildWithSlotData(template, sd);
        // Sign with a REGISTERED validator from the branch's own voter set. The
        // harness proposer (RewardService.TEST_PROPOSER) is a genesis seed too,
        // but the positive control below must not depend on that seed being
        // eligible at this anchor.
        signSlotData(head, sd, voters.get(0));
        return head;
    }

    /**
     * A beacon that re-declares its parent's slot and is signed by a staker other
     * than the one that proposed it. The proposer signature is authentic (the
     * signer is an active staker), so only the slot sequence and the elected
     * proposer rule make it invalid.
     */
    private Block invalidProposerOnAnAlreadyProposedSlot(Block parent, PQKey signer) throws Exception {
        Block template = rewardService.createMiningRewardBlock(parent.getHash(),
                blockService.getBlockWrap(parent.getHash(), store),
                blockService.getBlockWrap(parent.getHash(), store), false, store);
        assertNotNull(template, "invalid head template must be created");
        SlotData sd = slotDataOf(template);
        SlotData parentSd = slotDataOf(parent);
        assertNotNull(sd, "template must carry SlotData");
        assertNotNull(parentSd, "parent must carry SlotData");
        long reusedSlot = parentSd.getSlot();
        sd.setSlot(reusedSlot);
        sd.setEpoch(networkParameters.getEpochForSlot(reusedSlot));
        Block invalid = rebuildWithSlotData(template, sd);
        signSlotData(invalid, sd, signer);
        assertEquals(reusedSlot, slotDataOf(invalid).getSlot(),
                "precondition: the invalid beacon reuses its parent's slot");
        return invalid;
    }

    /** Delivers header-valid bytes through exactly the path sync uses. */
    private void deliverFromSync(List<byte[]> blocks) throws Exception {
        for (byte[] data : blocks) {
            blockGraph.addFromSync(networkParameters.getDefaultSerializer().makeBlock(data), true, store);
        }
        syncBlockService.connectingOrphans(store);
        syncBlockService.requestMissingReferenced(store);
        blockGraph.processChainConnected(store, false, false);
        blockGraph.updateChain(false);
    }

    @Test
    public void unelectedSideBranchBeaconIsNotConnectedOrAdopted() throws Exception {
        // ---------------------------------------------------------------
        // BUILD PHASE: produce the BYTES of the two competing branches in a
        // scratch store state, so the replay below starts from a clean node.
        // ---------------------------------------------------------------
        List<Block> invalidPrefix = buildLocalChain(INVALID_PREFIX_LENGTH);

        // The invalid head: cl+1, a valid DAG/hash chain but a full-check-invalid
        // beacon signed by a staker who did not have the slot.
        Block invalidHead = invalidProposerOnAnAlreadyProposedSlot(
                invalidPrefix.get(invalidPrefix.size() - 1), validators.get(0));
        List<byte[]> invalidBranch = serialize(invalidPrefix);
        invalidBranch.add(invalidHead.unsafeBitcoinSerialize());
        assertTrue(invalidHead.getLastMiningRewardBlock() > INVALID_PREFIX_LENGTH,
                "precondition: the rejected head would extend the branch");

        awaitNextSecond();
        List<Block> validBranch = buildLocalChain(VALID_BRANCH_LENGTH);
        // Its head carries three authentic votes for the branch, so an
        // unvoted longer sibling cannot displace it by mere length.
        Block validHead = validBranchHead(validBranch.get(validBranch.size() - 1),
                validBranch.get(validBranch.size() - 2), validators);
        List<byte[]> validBytes = serialize(validBranch);
        validBytes.add(validHead.unsafeBitcoinSerialize());

        // ---------------------------------------------------------------
        // REPLAY PHASE: a fresh node confirms only its own canonical chain and
        // then receives both branches through addFromSync.
        // ---------------------------------------------------------------
        resetStore();
        for (PQKey k : validators) {
            store.saveStakeDeposit(new StakeRecord(k.getPubKey(), StakeService.MIN_STAKE, k.getPubKeyHash()));
            stakeService.activateValidator(k.getPubKey(), 0, store);
        }
        rewardService.ensureTestProposer(store);
        ghostService.restoreState();
        casperService.restoreState();

        awaitNextSecond();
        List<Block> canonical = buildLocalChain(CANONICAL_LENGTH);
        Block canonicalHead = canonical.get(canonical.size() - 1);
        assertEquals(canonicalHead.getHash(), cacheBlockService.getMaxConfirmedReward(store).getBlockHash(),
                "precondition: the node confirms its own short canonical chain");

        // 1. POSITIVE CONTROL: a valid side branch is still accepted.
        deliverFromSync(validBytes);
        assertEquals(validHead.getHash(), cacheBlockService.getMaxConfirmedReward(store).getBlockHash(),
                "a valid side branch must still be connected and adopted");
        assertEquals(validHead.getHash(), store.get(validHead.getHash()).getHash(),
                "the valid branch head must be stored");

        // 2. NEGATIVE: a heavier branch whose head is signed by someone who is
        //    not the slot's proposer must never be connected or adopted. The
        //    queue archives rejected BYTES (so a peer can be re-asked), but the
        //    beacon must not enter the reward chain: that is what makes it
        //    visible to GHOST / fork choice.
        deliverFromSync(invalidBranch);

        assertTrue(store.getRewardChainLength(invalidHead.getHash()) < 0,
                "C-8: a side-branch beacon that is not signed by the slot's elected proposer "
                        + "must be rejected before it is connected to the reward chain / fork choice");
        assertFalse(invalidHead.getHash()
                        .equals(cacheBlockService.getMaxConfirmedReward(store).getBlockHash()),
                "C-8: the invalid branch must never become the confirmed head");
        // The confirmed head is still the valid branch head, a real connected beacon.
        assertEquals(validHead.getHash(), cacheBlockService.getMaxConfirmedReward(store).getBlockHash(),
                "the confirmed head must stay on the valid branch");
        assertNotNull(store.get(validHead.getHash()), "the confirmed head must be stored");
        assertEquals(BlockType.BLOCKTYPE_BEACON, store.get(validHead.getHash()).getBlockType(),
                "the confirmed head must be a real connected beacon");
    }
}
