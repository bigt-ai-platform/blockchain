package net.bigtangle.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.RewardInfo;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.StakeRecord;
import net.bigtangle.core.TXReward;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.server.service.StakeService;

/**
 * Regression coverage for the 2026-09-11 live L0 wedge: the monotone-finality
 * guard in {@code ServiceVerifyReward.handleNewBestChain} compared
 * {@code splitPoint.getHeight()} (DAG height) against the finalized REWARD
 * chainlength. DAG height lags chainlength when beacons build on stale DAG
 * tips, so a reorg splitting ABOVE finality in reward terms was refused
 * whenever the split block's DAG height sat at/below {@code finLen} — the
 * canonical chain froze at cl 2274 / epoch 283 with a 150-block unconfirmable
 * branch. The guard must compare reward-chainlength to reward-chainlength.
 *
 * <p>These are integration tests (Spring context + PostgreSQL + full block
 * graph), named {@code *IT} so the failsafe plugin runs them in
 * {@code mvn verify}.
 */
public class ReorgFinalityGuardIT extends AbstractIntegrationTest {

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
    }

    /** Builds a beacon chain of {@code n} beacons from genesis, returning the head. */
    private Block buildChain(int n, List<Block> out) throws Exception {
        Sha256Hash prev = UtilGeneseBlock.createGenesis(networkParameters).getHash();
        Block head = null;
        for (int i = 0; i < n; i++) {
            head = makeRewardBlock(prev, prev, prev);
            assertNotNull(head, "beacon " + i + " must be created");
            out.add(head);
            prev = head.getHash();
        }
        blockGraph.updateChain(false);
        return head;
    }

    /** Casts validator attestation votes for the given beacon head. */
    private void attestTo(Sha256Hash head, PQKey k) throws Exception {
        net.bigtangle.core.AttestationData att = new net.bigtangle.core.AttestationData();
        att.setSlot(1);
        att.setEpoch(0);
        att.setSourceEpoch(0);
        att.setTargetEpoch(0);
        att.setBeaconBlockHash(head);
        att.setValidatorPubkey(k.getPubKey());
        net.bigtangle.server.service.AttestationSigner.sign(att, k, networkParameters);
        ghostService.processAttestation(att, store);
    }

    /**
     * Persists a finalized Casper checkpoint the way the live node does
     * (pos_state service='casper', key='ckpt_&lt;epoch&gt;') and reloads it,
     * so the monotone-finality guard sees it via getLastFinalizedCheckpoint.
     */
    private void persistFinalizedCheckpoint(long epoch, Sha256Hash hash) throws Exception {
        String val = hash.toString() + ",true,true";
        store.savePosState("casper", "ckpt_" + epoch, val.getBytes(StandardCharsets.UTF_8));
        casperService.restoreState();
    }

    /**
     * Builds a beacon the way pre-0.6.13 proposers did: DAG height from the
     * trunk/branch tips ONLY, without the prevReward height term the current
     * builder adds. Built on a stale tip, the block's DAG height lags its
     * reward chainlength — the production shape behind the L0 wedge, where the
     * reward-split block sat at cl 2272 with DAG height 2263 while finLen was
     * 2264. Mirrors RewardService.createMiningRewardBlock minus that one term;
     * the block otherwise goes through the normal save/connect path.
     */
    private Block makeLegacyHeightRewardBlock(Sha256Hash prevRewardHash, Sha256Hash staleTip) throws Exception {
        net.bigtangle.server.core.BlockWrap trunkWrap = blockService.getBlockWrap(staleTip, store);
        net.bigtangle.server.core.BlockWrap branchWrap = blockService.getBlockWrap(staleTip, store);
        assertNotNull(trunkWrap, "stale tip must resolve");
        Block r1 = trunkWrap.getBlock();
        Block r2 = branchWrap.getBlock();
        Block prevRewardBlock = store.get(prevRewardHash);
        assertNotNull(prevRewardBlock, "prevReward must resolve");
        long currentTime = Math.max(System.currentTimeMillis() / 1000,
                Math.max(prevRewardBlock.getTimeSeconds(), Math.max(r1.getTimeSeconds(), r2.getTimeSeconds())));
        Block block = Block.createBlock(networkParameters, r1, r2);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        // NOTE: deliberately DAG-only height. The current builder adds
        // Math.max(prevRewardBlock.getHeight(), ...) here, which forces test
        // heights to track chainlengths and makes the wedge unreproducible.
        net.bigtangle.server.service.base.ServiceBaseReward serviceBase =
                new net.bigtangle.server.service.base.ServiceBaseReward(
                        serverConfiguration, networkParameters, cacheBlockService, jsonmapper);
        net.bigtangle.server.service.base.ServiceBaseConnect.RewardBuilderResult result =
                serviceBase.calcRewardInfo(trunkWrap, branchWrap, prevRewardHash, currentTime, store);
        Transaction tx = result.getTx();
        RewardInfo currRewardInfo = new RewardInfo().parseChecked(tx.getData());
        block.setLastMiningRewardBlock(currRewardInfo.getChainlength());
        block.setTime(currentTime);
        block.addTransaction(tx);
        tx.setData(currRewardInfo.toByteArray());
        // Every beacon must carry a signed SlotData; keep the legacy DAG
        // height while satisfying the proposer-authentication rule.
        block.addTransaction(rewardService.slotDataTx(prevRewardBlock, r1, store));
        blockSaveService.saveBlock(block, store);
        blockGraph.updateChain(false);
        return block;
    }

    /**
     * Builds a beacon object WITHOUT saving it (no bytes, no rows) — like a
     * block just received from a peer before addFromSync. The caller must
     * queue + drain it (connectBranchStep) before building its successor,
     * because the builder reads back the reward parent. Unlike makeRewardBlock
     * the block stays invisible to fork choice until it is queued.
     */
    private Block makeUnsyncedRewardBlock(Sha256Hash prevReward, Sha256Hash tip) throws Exception {
        net.bigtangle.server.core.BlockWrap trunkWrap = blockService.getBlockWrap(tip, store);
        net.bigtangle.server.core.BlockWrap branchWrap = blockService.getBlockWrap(tip, store);
        assertNotNull(trunkWrap, "stale tip must resolve");
        Block block = rewardService.createMiningRewardBlock(prevReward, trunkWrap, branchWrap, false, store);
        assertNotNull(block, "unsynced beacon must be created");
        assertTrue(store.getRewardChainLength(block.getHash()) < 0, "new block must arrive rowless");
        return block;
    }

    /** Queues one peer-delivered block and drains the queue (sync arrival). */
    private void connectBranchStep(Block b) throws Exception {
        blockGraph.addFromSync(b, true, store);
        syncBlockService.connectingOrphans(store);
        blockGraph.processChainConnected(store, false, false);
        blockGraph.updateChain(false);
    }

    /**
     * Production L0 wedge (2026-09-11): the canonical chain stalled because the
     * monotone-finality guard compared the split block's DAG height against the
     * finalized reward chainlength. A reorg splitting ABOVE finality in reward
     * terms (split cl 5 &gt; finLen 4) was refused because the split block's DAG
     * height (~1, built on stale tips) sat below finLen — every later reorg
     * refused, canonical chain frozen while the winning branch grew
     * unconfirmable. The guard must compare reward-chainlength to
     * reward-chainlength.
     */
    @Test
    public void testReorgAboveFinalityAllowedDespiteLowSplitDagHeight() throws Exception {
        Sha256Hash genesis = UtilGeneseBlock.createGenesis(networkParameters).getHash();
        // Canonical chain A, confirmed to cl 6. A at CL 5 is built the legacy
        // way on the stale genesis tips, so the reward-split block sits at
        // DAG height ~1 while carrying chainlength 5.
        List<Block> chainA = new ArrayList<>();
        buildChain(4, chainA);
        Block a5 = makeLegacyHeightRewardBlock(chainA.get(3).getHash(), genesis);
        chainA.add(a5);
        Block aHead = makeRewardBlock();
        chainA.add(aHead);
        blockGraph.updateChain(false);
        assertEquals(6L, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "precondition: canonical chain confirmed at cl 6");
        assertTrue(a5.getHeight() < 4, "precondition: split block DAG height below finLen");

        // Finalize epoch 5 on A at chainlength 4.
        persistFinalizedCheckpoint(5, chainA.get(3).getHash());
        assertEquals(4L,
                store.getRewardChainLength(
                        casperService.getLastFinalizedCheckpoint(store).getBlockHash()),
                "precondition: finalized chainlength is 4");

        // Competing branch B from A at CL 5 (ABOVE finality), 4 long (CL 6..9,
        // longer than A), on a different stale tip (A at CL 1) so its blocks
        // differ from A's. Delivered block-by-block like live sync traffic and
        // attested by 2/3 at the end so it wins fork choice.
        List<Block> chainB = new ArrayList<>();
        Sha256Hash prevReward = a5.getHash();
        Block bHead = null;
        for (int i = 0; i < 4; i++) {
            bHead = makeUnsyncedRewardBlock(prevReward, chainA.get(0).getHash());
            chainB.add(bHead);
            connectBranchStep(bHead);
            prevReward = bHead.getHash();
        }
        assertFalse(bHead.getHash().equals(aHead.getHash()), "fork B must differ from chain A");
        attestTo(bHead.getHash(), validators.get(0));
        attestTo(bHead.getHash(), validators.get(1));
        blockGraph.processChainConnected(store, false, false);
        blockGraph.updateChain(false);
        // connectBranchStep already drained the queue (each B block was stored
        // as an unconfirmed parallel branch), and the automatic reconcile sweep
        // is disabled in tests — so processChainConnected after attestTo is a
        // no-op. Drive one explicit reconcile pass so the 2/3 gossip votes
        // actually re-rank the fork choice the way the production 15 s sweep
        // would. Without this the assertion only passes when the GHOST
        // equal-weight hash tie-break happened to prefer B during the build.
        blockGraph.reconcileParallelBranches(store);

        TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
        assertEquals(bHead.getHash(), tip.getBlockHash(),
                "reorg splitting above finality in reward terms must proceed "
                        + "even when the split block's DAG height is below finLen");
        assertEquals(9L, tip.getChainLength());
        assertFalse(getBlockEvaluation(aHead.getHash(), store).isConfirmed(),
                "displaced A head must be un-confirmed after the allowed reorg");
    }

    /**
     * The guard must still refuse a reorg that would unwind finalized history
     * in reward terms: fork from A at CL 3 (at/below finLen 4) — tip stays put
     * even though the competing branch is longer.
     */
    @Test
    public void testReorgAtOrBelowFinalityStillRefused() throws Exception {
        List<Block> chainA = new ArrayList<>();
        Block aHead = buildChain(6, chainA);
        assertEquals(6L, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "precondition: canonical chain confirmed at cl 6");
        persistFinalizedCheckpoint(5, chainA.get(3).getHash());

        // Longer competing branch from A at CL 3 (below finality), on a
        // different stale tip so it really forks. Delivered block-by-block.
        List<Block> chainB = new ArrayList<>();
        Sha256Hash prevReward = chainA.get(2).getHash();
        Block bHead = null;
        for (int i = 0; i < 6; i++) {
            bHead = makeUnsyncedRewardBlock(prevReward, chainA.get(0).getHash());
            chainB.add(bHead);
            connectBranchStep(bHead);
            prevReward = bHead.getHash();
        }
        assertFalse(bHead.getHash().equals(aHead.getHash()), "fork B must differ from chain A");
        attestTo(bHead.getHash(), validators.get(0));
        attestTo(bHead.getHash(), validators.get(1));
        // Final evaluation; the guard must still refuse. Explicit reconcile
        // mirrors the production sweep so the same fork-choice code path that
        // would try to adopt B is exercised against the finality veto.
        blockGraph.processChainConnected(store, false, false);
        blockGraph.updateChain(false);
        blockGraph.reconcileParallelBranches(store);

        TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
        assertEquals(aHead.getHash(), tip.getBlockHash(),
                "a branch splitting at/below finality must never reorg the confirmed chain");
        assertEquals(6L, tip.getChainLength(), "confirmed chainlength must not go backwards");
    }
}
