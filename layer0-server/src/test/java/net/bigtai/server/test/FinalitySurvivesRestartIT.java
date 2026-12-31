package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.CasperService.Checkpoint;

/**
 * Regression guard for the restart-preservation defect class (plan
 * fix-pos-beacon-forks.md §3): Casper checkpoints are durably persisted to
 * {@code pos_state} ({@code ckpt_<epoch>} rows) and must be reloaded intact at
 * startup. A node whose finality resets to the genesis root-of-trust after a
 * restart loses its finalized anchor — the fork-choice guard then re-roots at
 * floor level and a stale/backward branch can win, the 2026-09-10 chain
 * collapse.
 *
 * <p>A "restart" here is faithful to what a fresh process sees: the store
 * connection is closed and reopened (fresh pooled connection), EVERY in-memory
 * cache is evicted, and casper/ghost state is reloaded from Postgres via
 * {@code restoreState()} — exactly the {@code @PostConstruct} path a JVM boot
 * runs. The Spring context itself is reused (same as production: one process,
 * state lives in the DB).
 *
 * <p>Integration test (Spring context + PostgreSQL), named {@code *IT} so the
 * failsafe plugin runs it in {@code mvn verify}.
 */
public class FinalitySurvivesRestartIT extends AbstractIntegrationTest {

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

    /**
     * Persists finalized/justified checkpoints the way the live node does
     * (pos_state service='casper', key='ckpt_&lt;epoch&gt;', value
     * "hash,justified,finalized") and reloads the in-memory state from them.
     */
    private void persistCheckpoint(long epoch, Sha256Hash hash, boolean justified, boolean finalized) throws Exception {
        String val = hash.toString() + "," + justified + "," + finalized;
        store.savePosState("casper", "ckpt_" + epoch, val.getBytes(StandardCharsets.UTF_8));
        casperService.restoreState();
    }

    /**
     * Simulates a process restart WITHOUT bouncing the JVM: close the store
     * (returns the pooled connection), evict every in-memory cache, reopen a
     * fresh store, and reload all PoS state from Postgres — the same
     * state a restarted node boots with.
     */
    private void restartNode() throws Exception {
        store.close();
        cacheBlockService.evictMaxConfirmedReward();
        cacheBlockService.evictBlock();
        cacheBlockService.evictOutputs();
        cacheBlockService.evictAccountBalance();
        cacheBlockService.evictAllTransactionOutputs();
        store = storeService.getStore();
        ghostService.restoreState();
        casperService.restoreState();
        mcmcService.update(store);
    }

    private void assertCheckpoint(Checkpoint cp, long epoch, Sha256Hash hash) {
        assertNotNull(cp, "finalized checkpoint must exist");
        assertEquals(epoch, cp.getEpoch(), "finalized epoch must be preserved");
        assertEquals(hash, cp.getBlockHash(), "finalized checkpoint block must be preserved");
        assertTrue(cp.isJustified(), "restored checkpoint must stay justified");
        assertTrue(cp.isFinalized(), "restored checkpoint must stay finalized");
    }

    /**
     * Persists the durable ancestry checkpoint snapshot the live confirmation
     * path writes for a chain-derived finalized epoch.
     */
    private void persistChainFinality(Block head, long epoch) throws Exception {
        long cl = store.getRewardChainLength(head.getHash());
        assertTrue(cl >= epoch * networkParameters.getSlotsPerEpoch(),
                "precondition: chain must reach the finalized epoch boundary");
        String fold = "V|2\nH|" + head.getHash() + "|" + cl + "|" + epoch + "|" + epoch + "|1\nG|1\n";
        store.savePosState("ancckpt",
                "fold_" + Utils.HEX.encode(head.getHash().getBytes()),
                fold.getBytes(StandardCharsets.UTF_8));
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

    /** Casts validator attestation votes for the given beacon head. */
    private void attestTo(Sha256Hash head, PQKey k) throws Exception {
        net.bigtai.core.AttestationData att = new net.bigtai.core.AttestationData();
        att.setSlot(1);
        att.setEpoch(0);
        att.setSourceEpoch(0);
        att.setTargetEpoch(0);
        att.setBeaconBlockHash(head);
        att.setValidatorPubkey(k.getPubKey());
        net.bigtai.server.service.AttestationSigner.sign(att, k, networkParameters);
        ghostService.processAttestation(att, store);
    }

    /**
     * Builds a beacon object WITHOUT saving it (no bytes, no rows) — like a
     * block just received from a peer before addFromSync.
     */
    private Block makeUnsyncedRewardBlock(Sha256Hash prevReward, Sha256Hash tip) throws Exception {
        net.bigtai.server.core.BlockWrap trunkWrap = blockService.getBlockWrap(tip, store);
        net.bigtai.server.core.BlockWrap branchWrap = blockService.getBlockWrap(tip, store);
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
     * A finalized checkpoint persisted to pos_state must survive a restart:
     * after closing/reopening the store with all caches evicted, the restored
     * checkpoint has the same epoch/hash/flags, its txreward row is intact,
     * restoreState is idempotent, and the node keeps extending the chain off
     * the restored state.
     */
    @Test
    public void testRestartCannotTransferFinalityToConfirmedSibling() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block previous = genesis;
        Sha256Hash originalBoundary = null;
        Sha256Hash confirmedBoundary = null;
        long boundaryLength = networkParameters.getSlotsPerEpoch();
        for (long chainLength = 1; chainLength <= boundaryLength + 1; chainLength++) {
            Block confirmed = Block.createBlock(networkParameters, previous, previous);
            confirmed.setBlockType(net.bigtai.core.BlockType.BLOCKTYPE_BEACON);
            net.bigtai.core.RewardInfo reward = new net.bigtai.core.RewardInfo(
                    previous.getHash(), new java.util.HashSet<>(), chainLength);
            net.bigtai.core.Transaction transaction = new net.bigtai.core.Transaction(networkParameters);
            transaction.setData(reward.toByteArray());
            confirmed.addTransaction(transaction);
            store.put(confirmed);
            store.insertReward(confirmed.getHash(), previous.getHash(), chainLength);
            store.updateRewardConfirmed(confirmed.getHash(), true);
            if (chainLength == boundaryLength) {
                confirmedBoundary = confirmed.getHash();
                Block sibling = Block.createBlock(networkParameters, previous, genesis);
                sibling.setBlockType(net.bigtai.core.BlockType.BLOCKTYPE_BEACON);
                sibling.addTransaction(transaction);
                store.put(sibling);
                store.insertReward(sibling.getHash(), previous.getHash(), chainLength);
                originalBoundary = sibling.getHash();
            }
            previous = confirmed;
        }
        assertNotNull(originalBoundary);
        assertTrue(!originalBoundary.equals(confirmedBoundary));
        String checkpoint = originalBoundary + ",true,true";
        store.savePosState("casper", "ckpt_1", checkpoint.getBytes(StandardCharsets.UTF_8));
        store.commitDatabaseBatchWrite();

        restartNode();
        assertCheckpoint(casperService.getLastFinalizedCheckpoint(), 1, originalBoundary);
        assertEquals(0L, casperService.getLastFinalizedCheckpoint(store).getEpoch(),
                "a stored sibling checkpoint must not become chain-derived consensus finality");
        assertEquals(checkpoint, new String(store.getPosState("casper", "ckpt_1"), StandardCharsets.UTF_8));
        assertEquals(confirmedBoundary, casperService.epochBoundaryHash(1, store));

        restartNode();
        assertCheckpoint(casperService.getLastFinalizedCheckpoint(), 1, originalBoundary);
        assertEquals(0L, casperService.getLastFinalizedCheckpoint(store).getEpoch(),
                "chain-derived finality must stay independent of the stored checkpoint ledger");
        assertEquals(checkpoint, new String(store.getPosState("casper", "ckpt_1"), StandardCharsets.UTF_8));
    }

    @Test
    public void testFinalizedCheckpointSurvivesRestart() throws Exception {
        List<Block> chainA = new ArrayList<>();
        Block aHead = buildChain(6, chainA);
        assertEquals(6L, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "precondition: canonical chain confirmed at cl 6");
        Sha256Hash finalizedHash = chainA.get(3).getHash();
        persistCheckpoint(5, finalizedHash, true, true);
        // Normal Casper shape: the child of the finalized checkpoint is the
        // highest justified one.
        persistCheckpoint(6, chainA.get(4).getHash(), true, false);

        Checkpoint pre = casperService.getLastFinalizedCheckpoint();
        assertCheckpoint(pre, 5, finalizedHash);
        assertEquals(0L, casperService.getLastFinalizedCheckpoint(store).getEpoch(),
                "chain-derived consensus finality stays genesis without ancestry finality");
        assertEquals(4L, store.getRewardChainLength(finalizedHash),
                "precondition: finalized block reward chainlength intact");

        restartNode();

        Checkpoint post = casperService.getLastFinalizedCheckpoint();
        assertCheckpoint(post, 5, finalizedHash);
        assertEquals(4L, store.getRewardChainLength(finalizedHash),
                "finalized block reward chainlength must survive the restart");
        Checkpoint justified = casperService.getJustifiedCheckpoint();
        assertNotNull(justified, "justified checkpoint must survive the restart");
        assertEquals(6, justified.getEpoch(), "justified epoch must be preserved");
        // Restore is idempotent: reloading again must not reset to genesis.
        casperService.restoreState();
        assertCheckpoint(casperService.getLastFinalizedCheckpoint(), 5, finalizedHash);

        // The restarted node keeps operating off the restored state.
        Block grown = makeRewardBlock();
        assertNotNull(grown, "chain must extend after restart");
        blockGraph.updateChain(false);
        TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
        assertEquals(7L, tip.getChainLength(), "chainlength must advance after the restart");
        assertTrue(store.getRewardChainLength(finalizedHash) == 4L,
                "finalized history must stay anchored while the chain advances");
    }

    /**
     * After a restart the monotone-finality guard must still be ARMED off the
     * restored checkpoint: a longer competing branch splitting at/below the
     * restored finalized chainlength is refused — a restart must never open a
     * window for below-finality reorgs (the 2026-09-10 stale-branch collapse).
     */
    @Test
    public void testRestoredFinalityStillRefusesBelowFinalityReorg() throws Exception {
        long originalSlots = networkParameters.getSlotsPerEpoch();
        networkParameters.setSlotsPerEpoch(1L);
        try {
            List<Block> chainA = new ArrayList<>();
            Block aHead = buildChain(6, chainA);
            Sha256Hash finalizedHash = chainA.get(3).getHash();
            persistCheckpoint(4, finalizedHash, true, true);
            persistChainFinality(aHead, 4);
            restartNode();
            assertCheckpoint(casperService.getLastFinalizedCheckpoint(), 4, finalizedHash);
            assertEquals(4L, casperService.getLastFinalizedCheckpoint(store).getEpoch(),
                    "restored ancestry snapshot must preserve chain-derived finality");
            assertEquals(finalizedHash, casperService.getLastFinalizedCheckpoint(store).getBlockHash(),
                    "restored chain-derived finalized block must be preserved");

            // Longer competing branch from A at cl 3 (at/below the restored
            // finality 4), on a different stale tip so it really forks. Delivered
            // block-by-block like live sync traffic, attested by 2/3 so it would
            // win GHOST if the guard were disarmed.
            List<Block> chainB = new ArrayList<>();
            Sha256Hash prevReward = chainA.get(2).getHash();
            Block bHead = null;
            for (int i = 0; i < 6; i++) {
                bHead = makeUnsyncedRewardBlock(prevReward, chainA.get(0).getHash());
                chainB.add(bHead);
                connectBranchStep(bHead);
                prevReward = bHead.getHash();
            }
            attestTo(bHead.getHash(), validators.get(0));
            attestTo(bHead.getHash(), validators.get(1));
            blockGraph.processChainConnected(store, false, false);
            blockGraph.updateChain(false);

            TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
            assertEquals(aHead.getHash(), tip.getBlockHash(),
                    "after a restart the restored finalized checkpoint must still refuse a below-finality reorg");
            assertEquals(6L, tip.getChainLength(),
                    "confirmed chainlength must not go backwards after a restart");
        } finally {
            networkParameters.setSlotsPerEpoch(originalSlots);
        }
    }

    /**
     * The operator's weak-subjectivity pin must never LOWER a restored
     * finalized epoch (plan §3 item 3): re-running restoreState with the pin
     * set to an epoch at/below the restored finality keeps the restored
     * checkpoint, and a pin CONFLICTING with the stored chain fails closed.
     */
    @Test
    public void testWeakSubjectivityPinNeverLowersRestoredEpoch() throws Exception {
        List<Block> chainA = new ArrayList<>();
        buildChain(6, chainA);
        Sha256Hash finalizedHash = chainA.get(3).getHash();
        persistCheckpoint(5, finalizedHash, true, true);
        Checkpoint pre = casperService.getLastFinalizedCheckpoint();
        assertCheckpoint(pre, 5, finalizedHash);

        // Pin at the SAME epoch/hash as the restored checkpoint: reload must
        // keep the restored (already finalized) state unchanged.
        String pin = "5:" + finalizedHash.toString();
        Object original = org.springframework.test.util.ReflectionTestUtils.getField(casperService,
                "weakSubjectivityCheckpoint");
        org.springframework.test.util.ReflectionTestUtils.setField(casperService, "weakSubjectivityCheckpoint", pin);
        try {
            casperService.restoreState();
            assertCheckpoint(casperService.getLastFinalizedCheckpoint(), 5, finalizedHash);

            // A pin at a LOWER epoch than the restored finality must never
            // lower the anchor: the highest restored checkpoint wins.
            Sha256Hash lower = chainA.get(1).getHash();
            org.springframework.test.util.ReflectionTestUtils.setField(casperService, "weakSubjectivityCheckpoint",
                    "1:" + lower);
            casperService.restoreState();
            assertCheckpoint(casperService.getLastFinalizedCheckpoint(), 5, finalizedHash);
            assertEquals(5, casperService.getJustifiedCheckpoint().getEpoch(),
                    "a low pin must not lower the justified checkpoint either");

            // A pin that CONFLICTS with the stored chain must fail closed.
            Sha256Hash bogus = Sha256Hash.of("bogus-anchor".getBytes(StandardCharsets.UTF_8));
            org.springframework.test.util.ReflectionTestUtils.setField(casperService, "weakSubjectivityCheckpoint",
                    "5:" + bogus);
            try {
                casperService.restoreState();
                org.junit.jupiter.api.Assertions.fail(
                        "a conflicting weak-subjectivity anchor must prevent startup (fail-closed)");
            } catch (IllegalStateException expected) {
                // expected: anchor conflicts with the stored chain
            }
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(casperService, "weakSubjectivityCheckpoint",
                    original);
            casperService.restoreState();
        }
    }
}
