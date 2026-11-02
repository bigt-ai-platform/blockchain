package net.bigtangle.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import net.bigtangle.core.Block;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.RewardInfo;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.StakeRecord;
import net.bigtangle.core.TXReward;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.server.data.ChainBlockQueue;
import net.bigtangle.server.service.StakeService;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.util.ArrayList;
import java.util.List;

/**
 * Long-chain / stale-backlog regression coverage (plan fix-pos-beacon-forks.md
 * §5, incidents 2-4): the fresh hermetic mesh cannot reproduce the production
 * wedges, because they all need a DIRTY queue/backlog state on a long chain —
 * a stuck sub-tip entry, a deferred beacon whose parent never arrived, or a
 * rowless beacon replayed after row archival. Each is staged here directly.
 *
 * <p>
 * Behavior under test (all fixed in b9da5e5a0 / e8952fae6):
 * <ul>
 * <li>the connect pass must NOT early-return when every queued entry sits
 * below the confirmed tip (the maxQueuedCl=9405 vs tip 17361 stall),</li>
 * <li>a deferred beacon (missing prevReward) stays queued, retryable, and
 * must not abort the pass for the entries behind it,</li>
 * <li>a stored-but-rowless beacon (archived txreward row) re-delivered by
 * sync must be reconnected with its reward row REBUILT, not dropped,</li>
 * <li>at depth (a 150-block competing branch, the 2026-09-11 wedge scale) a
 * reorg splitting ABOVE finality must still proceed — the DAG-height vs
 * reward-chainlength guard misfire must not return at scale.</li>
 * </ul>
 *
 * <p>
 * Integration test (Spring context + PostgreSQL), named {@code *IT} so the
 * failsafe plugin runs it in {@code mvn verify}.
 */
public class StaleBacklogIT extends AbstractIntegrationTest {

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

    private Block makeUnsyncedRewardBlock(Sha256Hash prevReward, Sha256Hash tip) throws Exception {
        net.bigtangle.server.core.BlockWrap trunkWrap = blockService.getBlockWrap(tip, store);
        net.bigtangle.server.core.BlockWrap branchWrap = blockService.getBlockWrap(tip, store);
        assertNotNull(trunkWrap, "tip must resolve");
        Block block = rewardService.createMiningRewardBlock(prevReward, trunkWrap, branchWrap, false, store);
        assertNotNull(block, "unsynced beacon must be created");
        return block;
    }

    private void connectBranchStep(Block b) throws Exception {
        blockGraph.addFromSync(b, true, store);
        syncBlockService.connectingOrphans(store);
        blockGraph.processChainConnected(store, false, false);
        blockGraph.updateChain(false);
    }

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
     * Builds a beacon the way pre-0.6.13 proposers did: DAG height from the
     * trunk/branch tips ONLY, without the prevReward height term — its DAG
     * height lags its reward chainlength (the wedge shape).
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
        block.setBlockType(net.bigtangle.core.BlockType.BLOCKTYPE_BEACON);
        // NOTE: deliberately DAG-only height. The current builder folds the
        // reward parent's height into the DAG height, which makes the wedge
        // unreproducible.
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

    private boolean isQueued(Sha256Hash hash) throws Exception {
        List<ChainBlockQueue> q = store.selectChainblockqueue(false, 5000);
        for (ChainBlockQueue cb : q) {
            if (Sha256Hash.wrap(cb.getHash()).equals(hash)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A deferred beacon (its prevReward was never synced) must stay QUEUED —
     * dropping it would fork the chain — while the entries behind it still
     * connect in the same pass. The queue must never head-of-line-block the
     * chain (the per-entry isolation fix).
     */
    @Test
    public void testMissingParentBeaconDefersWithoutBlockingLaterBeacons() throws Exception {
        List<Block> chainA = new ArrayList<>();
        Block c4 = buildChain(4, chainA);
        assertEquals(4L, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "precondition: canonical chain confirmed at cl 4");

        // A valid cl-5 beacon whose prevRewardHash is rewritten to a
        // never-stored hash: delivered by a peer before its parent. Solidity
        // cannot resolve it — the pass must DEFER (keep queued), not drop.
        Block deferred = makeUnsyncedRewardBlock(c4.getHash(), c4.getHash());
        Sha256Hash missingParent = Sha256Hash.of("never-synced-parent".getBytes());
        Transaction tx = deferred.getTransactions().get(0);
        RewardInfo ri = new RewardInfo().parseChecked(tx.getData());
        ri.setPrevRewardHash(missingParent);
        tx.setData(ri.toByteArray());
        deferred.invalidateTransactionHashes();
        blockGraph.addFromSync(deferred, true, store);
        blockGraph.processChainConnected(store, false, false);
        blockGraph.updateChain(false);

        assertTrue(isQueued(deferred.getHash()),
                "a beacon with a missing prevReward must stay queued (retryable), not be dropped");
        assertEquals(4L, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "tip must not move while the parent is missing");

        // Fresh beacons behind it in the queue must still connect — one bad
        // entry must not abort the whole pass.
        Block b5 = makeUnsyncedRewardBlock(c4.getHash(), c4.getHash());
        assertFalse(b5.getHash().equals(deferred.getHash()), "fresh beacon must differ from the deferred one");
        connectBranchStep(b5);
        TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
        assertEquals(b5.getHash(), tip.getBlockHash(),
                "a deferred entry must not head-of-line-block the beacons behind it");
        assertEquals(5L, tip.getChainLength());

        // The deferred entry survives further passes untouched.
        blockGraph.processChainConnected(store, false, false);
        blockGraph.updateChain(false);
        assertTrue(isQueued(deferred.getHash()), "deferred entry must remain queued across passes");
    }

    /**
     * 2026-10-28 ORDER ordereu2: thousands of never-connectable sibling beacons
     * at the confirmed tip's chainlength (re-queued by every sync page) filled the
     * ascending connect window, so the canonical tip+1 beacon was never examined.
     */
    @Test
    public void testDeadSiblingsAtTipNeverStarveTheNextBeacon() throws Exception {
        List<Block> chainA = new ArrayList<>();
        Block c4 = buildChain(4, chainA);
        Block c3 = chainA.get(2);
        store.deleteAllChainBlockQueue();
        int previousLimit = serverConfiguration.getSyncblocks();
        serverConfiguration.setSyncblocks(3);
        try {
            for (int i = 0; i < 3; i++) {
                Block dead = makeUnsyncedRewardBlock(c3.getHash(), c3.getHash());
                Transaction tx = dead.getTransactions().get(0);
                RewardInfo ri = new RewardInfo().parseChecked(tx.getData());
                ri.setPrevRewardHash(Sha256Hash.of(("dead-sibling-parent-" + i).getBytes()));
                tx.setData(ri.toByteArray());
                dead.invalidateTransactionHashes();
                blockGraph.addFromSync(dead, true, store);
            }
            Block b5 = makeUnsyncedRewardBlock(c4.getHash(), c4.getHash());
            blockGraph.addFromSync(b5, true, store);
            assertEquals(3, store.selectChainblockqueueUnrewarded(false, 3).stream()
                    .filter(cb -> cb.getChainlength() == 4L).count(),
                    "precondition: an ascending window holds only the dead tip siblings");

            blockGraph.processChainConnected(store, false, false);
            blockGraph.updateChain(false);

            TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
            assertEquals(b5.getHash(), tip.getBlockHash(),
                    "dead siblings at the tip must not starve the beacon that extends it");
            assertEquals(5L, tip.getChainLength());
        } finally {
            serverConfiguration.setSyncblocks(previousLimit);
            store.deleteAllChainBlockQueue();
        }
    }

    /**
     * A stored-but-rowless beacon re-delivered by sync (queue replay after
     * txreward-row archival) must be RECONNECTED with its reward row rebuilt
     * — not dropped, and without wedging the connect pass (bug.md §8
     * follow-up: the getRewardPrevBlockHash PSQLException on a missing row).
     */
    @Test
    public void testRowlessBeaconReplayReconnectsAndRebuildsRewardRow() throws Exception {
        List<Block> chainA = new ArrayList<>();
        Block c3 = buildChain(3, chainA);
        Block b1 = makeUnsyncedRewardBlock(c3.getHash(), c3.getHash());
        connectBranchStep(b1);
        assertEquals(4L, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "precondition: B1 connected at cl 4");

        // Simulate row archival: bytes stay in the blocks table, the txreward
        // row is gone (prod shape after queue-hygiene archival / row pruning).
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM txreward WHERE blockhash = ?")) {
            ps.setBytes(1, b1.getHash().getBytes());
            assertEquals(1, ps.executeUpdate(), "the txreward row must exist before archival");
        }
        assertEquals(-1L, store.getRewardChainLength(b1.getHash()), "row must be gone after archival");
        assertNotNull(store.get(b1.getHash()), "block bytes must survive archival");

        // Peer re-delivers the archived beacon: it must be re-connected and
        // its reward row rebuilt from the stored bytes + RewardInfo.
        connectBranchStep(b1);
        assertEquals(4L, store.getRewardChainLength(b1.getHash()),
                "reconnecting a rowless beacon must rebuild its txreward row");
        assertFalse(isQueued(b1.getHash()), "reconnected beacon must leave the queue");

        // The chain keeps advancing on top of the recovered row.
        Block b2 = makeUnsyncedRewardBlock(b1.getHash(), b1.getHash());
        connectBranchStep(b2);
        TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
        assertEquals(b2.getHash(), tip.getBlockHash(), "chain must extend after the reconnect");
        assertEquals(5L, tip.getChainLength());
    }

    /**
     * The KAFKA/GOSSIP re-delivery shape of the same archival: bytes exist, the
     * txreward row is gone, so ingest used to skip the block entirely — no queue
     * row, invisible to GHOST and to the connect pass, and no path ever
     * re-requested it. This is the 2026-10-03 ORDER rollout stall: peers logged
     * "connected received chain block" for the height while a node sat frozen
     * below it until a restart replayed the sync path. Ingest must re-queue the
     * stored-but-rowless beacon (idempotent; duplicate queue inserts are
     * ignored) and the connect pass must rebuild the reward row.
     */
    @Test
    public void testRowlessBeaconKafkaReDeliveryRequeuesAndReconnects() throws Exception {
        List<Block> chainA = new ArrayList<>();
        Block c3 = buildChain(3, chainA);
        Block b1 = makeUnsyncedRewardBlock(c3.getHash(), c3.getHash());
        connectBranchStep(b1);
        assertEquals(4L, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "precondition: B1 connected at cl 4");

        // Row archival: bytes stay, txreward row deleted.
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM txreward WHERE blockhash = ?")) {
            ps.setBytes(1, b1.getHash().getBytes());
            assertEquals(1, ps.executeUpdate(), "the txreward row must exist before archival");
        }
        assertNotNull(store.get(b1.getHash()), "block bytes must survive archival");
        assertFalse(isQueued(b1.getHash()), "no queue entry after the row is archived");

        // Kafka re-delivers the stored bytes (the production stall path).
        blockService.addConnectedFromKafka(b1.getHash().getBytes(), b1.bitcoinSerialize());
        assertTrue(isQueued(b1.getHash()),
                "re-delivered rowless beacon must be re-queued instead of skipped");

        // The chain driver pass rebuilds the archived reward row.
        blockGraph.processChainConnected(store, false, false);
        blockGraph.updateChain(false);
        assertEquals(4L, store.getRewardChainLength(b1.getHash()),
                "connect pass must rebuild the archived reward row from the re-queued bytes");
        assertFalse(isQueued(b1.getHash()), "reconnected beacon must leave the queue");
    }

    /**
     * Kafka echo of a block already stored (own proposal, or P2P arrived first)
     * is a delivery, not a failure: it must not sit in the consumer retry
     * buffer for 30 replays and then be logged as dropped (2026-10-29 L0 hk1).
     */
    @Test
    public void testKafkaReDeliveryOfStoredBlockCountsAsDelivered() throws Exception {
        List<Block> chainA = new ArrayList<>();
        Block c3 = buildChain(3, chainA);
        assertNotNull(store.get(c3.getHash()), "precondition: block stored");
        assertTrue(blockService.addConnectedFromKafka(c3.getHash().getBytes(), c3.bitcoinSerialize()).isPresent(),
                "re-delivery of a stored block must report success");
    }

    /**
     * The 2026-09-11 wedge at production scale: a 150-block competing branch
     * growing past a finalized checkpoint, its split block carrying a LOW DAG
     * height (built the legacy way on stale tips). The reorg onto the winning
     * branch must proceed — the guard must compare reward-chainlength to
     * reward-chainlength at depth, not freeze the canonical chain.
     */
    @Test
    public void testDeepBranchReorgAboveFinalityProceedsAtScale() throws Exception {
        Sha256Hash genesis = UtilGeneseBlock.createGenesis(networkParameters).getHash();
        // Canonical chain A: 40 beacons in ONE build (buildChain roots at
        // genesis), the split at cl 41 built the legacy way (DAG height ~1).
        // Finalized checkpoint at cl 20 / epoch 25 — far below the split in
        // reward terms, ABOVE the split's DAG height: the exact misfire shape
        // (finLen > split DAG height, split cl > finLen).
        List<Block> chainA = new ArrayList<>();
        buildChain(40, chainA);
        Sha256Hash finalizedHash = chainA.get(19).getHash();
        String val = finalizedHash.toString() + ",true,true";
        store.savePosState("casper", "ckpt_25", val.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        casperService.restoreState();
        assertEquals(40L, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "precondition: canonical chain confirmed at cl 40");

        // Legacy-height split at cl 41 (ABOVE finality in reward terms) and a
        // 150-block winning branch on top, delivered block-by-block.
        Block a41 = makeLegacyHeightRewardBlock(chainA.get(39).getHash(), genesis);
        assertTrue(a41.getHeight() < 20,
                "precondition: split block DAG height below finLen (the wedge shape)");
        List<Block> chainB = new ArrayList<>();
        chainB.add(a41);
        Sha256Hash prevReward = a41.getHash();
        Block bHead = a41;
        for (int i = 0; i < 150; i++) {
            bHead = makeUnsyncedRewardBlock(prevReward, genesis);
            chainB.add(bHead);
            connectBranchStep(bHead);
            // This test synthesizes the branch with the harness proposer. Once
            // enough of the branch confirms to finalize an epoch, strict
            // proposer election switches on and that synthetic signer is no
            // longer the elected proposer. Keep the pre-snapshot bootstrap
            // election window open; election itself is covered elsewhere.
            store.savePosState("randao",
                    net.bigtangle.server.service.RandaoService.FINALIZED_SELECTION_EPOCH_KEY,
                    "0".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            prevReward = bHead.getHash();
        }
        // 2/3 attest the branch tip so it wins fork choice.
        attestTo(bHead.getHash(), validators.get(0));
        attestTo(bHead.getHash(), validators.get(1));
        blockGraph.processChainConnected(store, false, false);
        blockGraph.updateChain(false);

        TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
        assertEquals(bHead.getHash(), tip.getBlockHash(),
                "a 150-block branch splitting above finality must be adoptable despite the low split DAG height");
        assertEquals(191L, tip.getChainLength(), "the winning branch must confirm to its full depth");
    }

    /**
     * 2026-09-26 L0 eu2 head-of-line livelock: the connect pass takes the queue
     * in chainlength order under a hard limit, and on a lagging node the head of
     * that window is nothing but rows the node has ALREADY confirmed (sync
     * re-delivers blocks it holds). Every pass pruned that dead prefix and
     * returned before it ever looked at a row that could extend the chain — on
     * eu2 the first 1000 rows were 1000/1000 connected while 5059 queued rows
     * above the tip were never examined, so the node froze at its own tip and
     * the batch producer paused behind the "full" backlog.
     *
     * <p>
     * The work window must be built from rows NOT yet in the reward chain
     * (connected rows are pruned on a separate pass), so a rowless beacon
     * sitting behind a full prefix of dead weight is still reconnected.
     */
    @Test
    public void testConnectedQueueDeadWeightNeverStarvesTheConnectWindow() throws Exception {
        List<Block> chainA = new ArrayList<>();
        Block c3 = buildChain(3, chainA);
        Block b1 = makeUnsyncedRewardBlock(c3.getHash(), c3.getHash());
        connectBranchStep(b1);
        assertEquals(4L, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "precondition: B1 connected at cl 4");

        // Rowless beacon: bytes present, txreward row gone — the entry that has
        // to reach the connect window.
        try (Connection c = dataSource.getConnection();
                PreparedStatement ps = c.prepareStatement("DELETE FROM txreward WHERE blockhash = ?")) {
            ps.setBytes(1, b1.getHash().getBytes());
            assertEquals(1, ps.executeUpdate(), "the txreward row must exist before archival");
        }
        assertEquals(-1L, store.getRewardChainLength(b1.getHash()), "row must be gone after archival");

        // Re-delivery of the blocks this node ALREADY confirmed. They sort
        // first by chainlength, so with a plain ascending window-limited select
        // they are all the pass ever sees.
        store.deleteAllChainBlockQueue();
        int previousLimit = serverConfiguration.getSyncblocks();
        serverConfiguration.setSyncblocks(3);
        try {
            for (Block b : chainA) {
                store.insertChainBlockQueue(new ChainBlockQueue(b.getHash().getBytes(),
                        b.unsafeBitcoinSerialize(), store.getRewardChainLength(b.getHash()), false,
                        System.currentTimeMillis()));
            }
            store.insertChainBlockQueue(new ChainBlockQueue(b1.getHash().getBytes(),
                    b1.unsafeBitcoinSerialize(), 4L, false, System.currentTimeMillis()));
            assertEquals(3, store.selectChainblockqueue(false, serverConfiguration.getSyncblocks()).size(),
                    "precondition: the plain ascending window is filled with connected rows");
            assertEquals(3, store.selectChainblockqueueConnected(false, serverConfiguration.getSyncblocks()).size(),
                    "precondition: those window rows are exactly the connected ones");
            assertEquals(1, store.selectChainblockqueueUnrewarded(false, serverConfiguration.getSyncblocks()).size(),
                    "precondition: the unrewarded window holds only the rowless beacon");

            blockGraph.processChainConnected(store, false, false);

            assertEquals(4L, store.getRewardChainLength(b1.getHash()),
                    "a rowless beacon behind a full prefix of connected rows must still be reconnected");
            assertFalse(isQueued(b1.getHash()), "reconnected beacon must leave the queue");
            TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
            assertEquals(b1.getHash(), tip.getBlockHash(), "the confirmed tip must be rebuilt");
            assertEquals(4L, tip.getChainLength(), "confirmed chainlength must be rebuilt");

            // The dead prefix is pruned out of the queue on its own pass.
            assertEquals(0, store.selectChainblockqueueConnected(false, 100).size(),
                    "connected rows must be pruned from the queue");
        } finally {
            serverConfiguration.setSyncblocks(previousLimit);
            store.deleteAllChainBlockQueue();
        }
    }

    /**
     * A non-chain block stored while a predecessor was not yet solid keeps its
     * bytes at solid=0 (MissingPredecessor). The stored bytes then make every
     * re-delivery look like an "echo" (BlockService.addConnectedBlock), and
     * the beacon reference sweep cannot use an unsolid block — so nothing ever
     * re-checks it. Production 2026-10-29: three token creations sat at
     * solid=0 on all three ORDER nodes while their parents had been solid for
     * minutes. The repair sweep must re-run the connect check and promote them.
     */
    @Test
    public void deferredNonChainBlockIsPromotedByRepairSweep() throws Exception {
        List<Block> chain = new ArrayList<>();
        Block tip = buildChain(3, chain);

        Block side = createAndAddNextBlockWithTransaction(tip, tip, createTestTransaction());
        assertEquals(2, store.getBlockEvaluationsByhashs(side.getHash()).getSolid(),
                "a freshly connected side block must be solid");

        // Simulate the ingest-time deferral: bytes present, unconfirmed, and
        // solidity left at MissingPredecessor because the predecessor was not
        // solid yet (the exact production shape).
        store.updateBlockEvaluationSolid(side.getHash(), 0);
        store.updateBlockEvaluationConfirmed(side.getHash(), false);
        cacheBlockService.evictBlockEvaluation(side.getHash());
        net.bigtangle.core.BlockEvaluation deferredEval = store.getBlockEvaluationsByhashs(side.getHash());
        assertEquals(0, deferredEval.getSolid(), "precondition: the side block is deferred");
        assertFalse(deferredEval.isConfirmed(), "precondition: the side block is unconfirmed");

        assertTrue(store.deferredNonChainHashes(0, 100).contains(side.getHash()),
                "a deferred non-chain block must be visible to the repair sweep");

        blockGraph.recheckDeferredBlocks(store);

        assertEquals(2, store.getBlockEvaluationsByhashs(side.getHash()).getSolid(),
                "the repair sweep must promote the deferred block once its predecessor is solid");
        assertFalse(store.deferredNonChainHashes(0, 100).contains(side.getHash()),
                "a promoted block must leave the deferred set");
    }
}
