/*******************************************************************************
 *  Copyright   2018  Inasset GmbH.
 *
 *******************************************************************************/
package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.ReqCmd;
import net.bigtai.response.GetBlockListResponse;
import net.bigtai.server.service.GhostService;
import net.bigtai.server.service.RequesterSeedDiscovery;
import net.bigtai.server.service.StakeService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * Local reproduction of the PRODUCTION sync/divergence problem:
 *
 * node B falls behind on its OWN fork while node A builds a longer canonical
 * chain. The sync path (addFromSync → connectingOrphans → requestMissingReferenced
 * → processChainConnected) must pull A's chain and, because fork choice is
 * LMD-GHOST (attestation weight from the highest justified checkpoint), B must
 * reorg onto A's GHOST-winning head — NOT merely the longer chain.
 */
public class SyncForkTest extends AbstractIntegrationTest {

    @org.springframework.beans.factory.annotation.Autowired
    private GhostService ghostService;
    @org.springframework.beans.factory.annotation.Autowired
    private StakeService stakeService;
    @org.springframework.beans.factory.annotation.Autowired
    private net.bigtai.server.service.CasperService casperService;
    @org.springframework.beans.factory.annotation.Autowired
    private RequesterSeedDiscovery requesterSeedDiscovery;

    private List<PQKey> validators;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        // Clear the shared GhostService in-memory fork-choice votes so tests in
        // the same JVM cannot leak stale attestations into a fresh store.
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

    /**
     * Reward blocks carry a second-granularity wall-clock timestamp and are
     * otherwise derived from the same genesis and validator set, so two chains
     * built from genesis inside the SAME second are byte-identical — not a
     * competing fork at all, and the "remote" gap ancestors turn out to be
     * locally confirmed. Crossing the second boundary first makes the branch
     * genuinely diverge instead of only sometimes.
     */
    private void awaitNextSecond() throws InterruptedException {
        long now = System.currentTimeMillis();
        Thread.sleep(1000 - (now % 1000) + 5);
    }

    /** Serializes a chain so it can be replayed as if synced from a remote node. */
    private List<byte[]> serializeChain(List<Block> chain) {
        List<byte[]> out = new ArrayList<>();
        for (Block b : chain) {
            out.add(b.unsafeBitcoinSerialize());
        }
        return out;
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
        att.setSlot(net.bigtai.core.AttestationData.assignedSlot(k.getPubKey(), 0,
                networkParameters.getSlotsPerEpoch()));
        net.bigtai.server.service.AttestationSigner.sign(att, k, networkParameters);
        ghostService.processAttestation(att, store);
        observeVote(att);
    }

    @Test
    public void testSyncDivergedNodeReorgsToGhostWinningChain() throws Exception {
        // ---- Node A: canonical chain of 6 beacons, 2 validators attest to its head.
        List<Block> chainA = new ArrayList<>();
        Block aHead = buildChain(6, chainA);
        attestTo(aHead.getHash(), validators.get(0));
        attestTo(aHead.getHash(), validators.get(1));

        // GHOST must select A's head as the fork-choice winner (2 votes deep on A).
        Sha256Hash ghostHead = ghostService.executeGhost(ghostService.getDagRoot(store), store);
        assertEquals(aHead.getHash(), ghostHead, "GHOST head must be A's head after attestations");

        List<byte[]> remoteABlocks = serializeChain(chainA);

        // ---- Node B: a node that diverged and built its OWN shorter fork.
        // Reset the store to simulate a fresh/different node, then build a
        // competing 3-beacon fork from genesis (different content → different
        // hashes). Its attestation view still prefers A (votes persist in the
        // shared GhostService gossip view — B heard A's attestations via gossip).
        // Validator 3 votes DIRECTLY on B's head: a direct-weight implementation
        // would then pick B at the fork (its head carries 1 vote immediately),
        // while LMD-GHOST subtree accumulation correctly prefers A (2 votes deep).
        resetStore();
        List<Block> chainB = new ArrayList<>();
        awaitNextSecond();
        Block bHead = buildChain(3, chainB);
        assertFalse(bHead.getHash().equals(aHead.getHash()), "fork B must differ from chain A");
        assertFalse(chainB.get(0).getHash().equals(chainA.get(0).getHash()),
                "chainB must genuinely diverge from chainA at the first beacon");
        attestTo(bHead.getHash(), validators.get(2));
        // B's own fork is locally confirmed.
        TXReward before = cacheBlockService.getMaxConfirmedReward(store);
        assertEquals(bHead.getHash(), before.getBlockHash());

        // ---- Sync: B pulls A's chain through the exact sync code path.
        // 1. addFromSync — the path requestBlocks/syncChain uses for chain blocks.
        for (byte[] data : remoteABlocks) {
            Block b = networkParameters.getDefaultSerializer().makeBlock(data);
            blockGraph.addFromSync(b, true, store);
        }
        // 2. connectingOrphans — retries queued beacons whose parents just arrived.
        syncBlockService.connectingOrphans(store);
        // 3. requestMissingReferenced — actively fetches the fork-gap ancestors.
        syncBlockService.requestMissingReferenced(store);
        // 4. processChainConnected — drain the queue, run fork choice + reorg.
        blockGraph.processChainConnected(store, false, false);
        blockGraph.updateChain(false);

        // ---- Assert: B has converged onto A's canonical head.
        TXReward after = cacheBlockService.getMaxConfirmedReward(store);
        assertEquals(aHead.getHash(), after.getBlockHash(),
                "B must reorg onto A's GHOST-winning head after sync");
        assertEquals(6L, after.getChainLength());

        // The loser fork must be rolled back (unconfirmed).
        assertFalse(getBlockEvaluation(bHead.getHash(), store).isConfirmed(),
                "loser fork B head must be un-confirmed after reorg");
        // A's head must be confirmed.
        assertTrue(getBlockEvaluation(aHead.getHash(), store).isConfirmed(),
                "A's head must be confirmed after reorg");
    }

    /**
     * C1b end to end: a reorg driven through the REAL sync path must revert a
     * STAKE transition that was applied at CONFIRM.
     *
     * <p>
     * This is the wiring nothing else covered. The unit-style fixtures call
     * {@code applyConfirmed}/{@code applyUnconfirmed} directly; here the stake
     * block is a genuine signed deposit, confirmed by a beacon of the losing
     * branch through {@code verifyRewardChainConfirmReferenced}, and then undone
     * by {@code unconfirmBlocks}. It also covers the reason the unwind is keyed
     * by CONFIRMING BEACON: the unwind set contains only reward-chain blocks, so
     * the referenced stake block is never in it.
     */
    @Test
    public void reorgThroughTheSyncPathRevertsAStakeAppliedAtConfirm() throws Exception {
        System.setProperty(net.bigtai.server.service.base.L0ConsensusFixGate.STATE_TRANSITION_EPOCH_PROPERTY, "0");
        try {
            // ---- Node A: canonical chain of 6 beacons, attested by two validators.
            List<Block> chainA = new ArrayList<>();
            Block aHead = buildChain(6, chainA);
            attestTo(aHead.getHash(), validators.get(0));
            attestTo(aHead.getHash(), validators.get(1));
            List<byte[]> remoteA = serializeChain(chainA);

            // ---- Node B: diverged, and holds a real validated STAKE block.
            resetStore();
            PQKey staker = PQKey.createNew();
            Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
            UTXO funded = new UTXO();
            funded.setHash(genesis.getTransactions().get(0).getHash());
            funded.setIndex(2_100_000_000L);
            funded.setValue(new net.bigtai.core.Coin(
                    StakeService.MIN_STAKE.add(java.math.BigInteger.valueOf(100_000)),
                    net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID));
            funded.setCoinbase(true);
            funded.setScript(net.bigtai.script.ScriptBuilder.createOutputScript(staker));
            funded.setAddress(net.bigtai.core.Address
                    .fromHash160(networkParameters, Utils.sha256hash160(staker.getPubKey())).toBase58());
            funded.setBlockHash(genesis.getHash());
            funded.setTokenid(net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID_STRING);
            funded.setConfirmed(true);
            funded.setSpent(false);
            store.addUnspentTransactionOutput(new ArrayList<>(List.of(funded)));

            // The exact production path: builds, signs and saves a STAKE block.
            stakeService.processDeposit(funded, staker.getPubKey(), staker, store);
            // The freshly saved block is not confirmed yet, so it is found by its
            // parent (the confirmed tip), not by the confirmed-only seeding query.
            Block stake = null;
            for (Sha256Hash child : store.getBlocksByPrevHash(
                    cacheBlockService.getMaxConfirmedReward(store).getBlockHash())) {
                Block candidate = store.get(child);
                if (candidate != null && candidate.getBlockType() == BlockType.BLOCKTYPE_STAKE) {
                    stake = candidate;
                }
            }
            assertNotNull(stake, "precondition: a genuine signed STAKE block was saved");

            // B builds its own shorter chain; a beacon of it must reference and so
            // CONFIRM the stake block.
            awaitNextSecond();
            List<Block> chainB = new ArrayList<>();
            Block bHead = buildChain(3, chainB);
            assertTrue(getBlockEvaluation(stake.getHash(), store).isConfirmed(),
                    "precondition: a beacon of B's chain confirmed the STAKE block");

            StakeRecord applied = store.getStakeDeposit(staker.getPubKey());
            assertNotNull(applied, "C1b: the deposit must be applied at CONFIRM, not at save");
            assertTrue(applied.getActivatedEpoch() >= 0);
            assertEquals(1, store.getStakeBondsByBlock(stake.getHash()).size(),
                    "C6: the confirm-time apply must record the bond");

            // ---- Sync A's longer, GHOST-winning chain.
            for (byte[] data : remoteA) {
                blockGraph.addFromSync(networkParameters.getDefaultSerializer().makeBlock(data), true, store);
            }
            syncBlockService.connectingOrphans(store);
            syncBlockService.requestMissingReferenced(store);
            blockGraph.processChainConnected(store, false, false);
            blockGraph.updateChain(false);

            // ---- The reorg must have unwound B, and with it the stake.
            assertEquals(aHead.getHash(), cacheBlockService.getMaxConfirmedReward(store).getBlockHash(),
                    "node B must adopt A's head");
            assertFalse(getBlockEvaluation(bHead.getHash(), store).isConfirmed(), "B's head must be un-confirmed");
            assertFalse(getBlockEvaluation(stake.getHash(), store).isConfirmed(),
                    "the referenced stake block must be un-confirmed by the unwind");

            StakeRecord after = store.getStakeDeposit(staker.getPubKey());
            assertNotNull(after, "the deposit row is deactivated, not deleted");
            assertTrue(after.getActivatedEpoch() < 0,
                    "C1b: the live unwind must revert the stake applied at confirm "
                            + "(activatedEpoch=" + after.getActivatedEpoch() + ")");
            assertEquals(0, store.getStakeBondsByBlock(stake.getHash()).size(),
                    "C6: the bond must be removed with the reverted deposit");
        } finally {
            System.clearProperty(
                    net.bigtai.server.service.base.L0ConsensusFixGate.STATE_TRANSITION_EPOCH_PROPERTY);
        }
    }

    /**
     * A FOREIGN chain's INITIAL block (cross-chain anchor — e.g. the L0 genesis
     * that social beacons reference) must be persisted by addFromSync: connect
     * needs it as a predecessor, but it is never on the local reward chain.
     * Reproduces the fixture behind the 2026-09-28 social cold-start wedge.
     */
    @Test
    public void foreignInitialBlockFromSyncIsStored() throws Exception {
        Block foreign = UtilGeneseBlock.createGenesis(net.bigtai.params.MainNetParams.get());
        if (foreign.getHash().equals(UtilGeneseBlock.createGenesis(networkParameters).getHash())) {
            foreign = UtilGeneseBlock.createGenesis(net.bigtai.params.TestParams.get());
        }
        assertFalse(foreign.getHash().equals(UtilGeneseBlock.createGenesis(networkParameters).getHash()),
                "fixture must differ from the local genesis");
        assertEquals(BlockType.BLOCKTYPE_INITIAL, foreign.getBlockType());

        blockGraph.addFromSync(foreign, true, store);
        assertNotNull(store.get(foreign.getHash()), "foreign INITIAL from sync must be stored");
        assertEquals(2, getBlockEvaluation(foreign.getHash(), store).getSolid(),
                "foreign INITIAL must be marked solid=2");
        assertTrue(getBlockEvaluation(foreign.getHash(), store).isConfirmed(),
                "foreign INITIAL must be confirmed");
    }

    /**
     * Persists a checkpoint the way the live node does (pos_state
     * service='casper', key='ckpt_&lt;epoch&gt;', value "hash,justified,finalized")
     * and reloads the in-memory Casper state from it.
     */
    private void persistCheckpoint(long epoch, Sha256Hash hash, boolean justified, boolean finalized)
            throws Exception {
        String val = hash.toString() + "," + justified + "," + finalized;
        store.savePosState("casper", "ckpt_" + epoch, val.getBytes(StandardCharsets.UTF_8));
        casperService.restoreState();
    }

    /** Builds {@code n} reward blocks continuing from {@code prev}, then confirms them. */
    private Block buildChainFrom(Sha256Hash prev, int n, List<Block> out) throws Exception {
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

    /**
     * A node whose HIGHEST JUSTIFIED checkpoint lives on its own losing branch
     * must still adopt a LONGER branch that shares finality — with a material
     * length lead AND with no material lead at all, where only the
     * deterministic fork order can break a vote tie.
     *
     * <p>Reproduces the 2026-09-26 L0 state: split cl 63957, finalized cl 63952
     * (shared by both branches), but the pinned node's justified checkpoint sat
     * at cl 64688 on its own branch — so every gate refused the longer chain
     * ("Reorg refused … justified checkpoint epoch 8086" every ~24 s) and eu1
     * stayed ~440 blocks behind eu2/eu3 indefinitely. After the material-lead
     * fix unpinned that case, the mesh still deadlocked with three tips within
     * 52 blocks and justified epochs 7994/8086/8129 on three different
     * branches: the tallies tied 1-1 and `forkOrder=false` forever because the
     * order was still anchored on the branch-local justified checkpoint.
     */
    @Test
    public void branchLocalJustifiedCheckpointDoesNotPinTheShorterNode() throws Exception {
        // Shared prefix, replayed on a fresh node so it is real confirmed history.
        List<Block> all = new ArrayList<>();
        buildChain(3, all);
        Sha256Hash forkPoint = all.get(all.size() - 1).getHash();
        List<byte[]> sharedSer = serializeChain(all);

        resetStore();
        // resetStore wipes the stake deposits added in setUp, and branch
        // reconciliation refuses to run without live validators.
        for (PQKey k : validators) {
            store.saveStakeDeposit(new StakeRecord(k.getPubKey(), StakeService.MIN_STAKE, k.getPubKeyHash()));
            stakeService.activateValidator(k.getPubKey(), 0, store);
        }
        rewardService.ensureTestProposer(store);
        for (byte[] data : sharedSer) {
            blockGraph.addFromSync(networkParameters.getDefaultSerializer().makeBlock(data), true, store);
        }
        syncBlockService.connectingOrphans(store);
        syncBlockService.requestMissingReferenced(store);
        blockGraph.processChainConnected(store, false, false);
        blockGraph.updateChain(false);
        assertEquals(3L, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "shared prefix must be confirmed first");

        // FINALITY on the shared prefix (chainlength 3 > 0): common ground for
        // both branches.
        persistCheckpoint(1, forkPoint, true, true);

        // The node's own SHORT branch, confirmed (cl 6).
        awaitNextSecond();
        List<Block> chainShort = new ArrayList<>();
        Block shortHead = buildChainFrom(forkPoint, 3, chainShort);
        assertEquals(6L, cacheBlockService.getMaxConfirmedReward(store).getChainLength());

        // BRANCH-LOCAL JUSTIFIED checkpoint — epoch 5 exists only on the short
        // branch, i.e. the pinned-node state from prod.
        persistCheckpoint(5, shortHead.getHash(), true, false);
        assertNotNull(casperService.getJustifiedCheckpoint(store), "local justified checkpoint must be live");
        assertEquals(shortHead.getHash(), casperService.getJustifiedCheckpoint(store).getBlockHash(),
                "the justified checkpoint must be branch-local");
        assertEquals(forkPoint, casperService.getLastFinalizedCheckpoint(store).getBlockHash(),
                "finality must stay on the shared prefix");

        // The LONG branch (cl 9) arrives. Default pos.forkOrderLengthLead is
        // 128, so this is NOT a material lead: only the deterministic fork
        // order (length-first, anchored on the shared FINALIZED checkpoint) can
        // prefer it over the branch carrying the local justified checkpoint.
        awaitNextSecond();
        List<Block> chainLong = new ArrayList<>();
        Block longHead = buildChainFrom(forkPoint, 6, chainLong);
        assertFalse(longHead.getHash().equals(shortHead.getHash()), "branches must diverge");
        assertEquals(9L, store.getRewardChainLength(longHead.getHash()),
                "the competing branch must be stored with its own chainlength");

        // The order must be decisive and antisymmetric even though the local
        // justified checkpoint is branch-local and no material lead applies.
        assertTrue(ghostService.shouldAdoptBranch(store, shortHead.getHash(), longHead.getHash(), 3),
                "a longer branch sharing finality must win the fork order even when the "
                        + "local justified checkpoint is branch-local");
        assertFalse(ghostService.shouldAdoptBranch(store, longHead.getHash(), shortHead.getHash(), 3),
                "the order must never prefer the shorter branch back");

        // One more block on the winning branch, pushed through the sync /
        // connect path — this is the path that logged
        // "Reorg refused: … justified checkpoint epoch 8086" in prod.
        Block tip = makeRewardBlock(longHead.getHash(), longHead.getHash(), longHead.getHash());
        blockGraph.addFromSync(tip, true, store);
        syncBlockService.connectingOrphans(store);
        syncBlockService.requestMissingReferenced(store);
        blockGraph.processChainConnected(store, false, false);
        blockGraph.updateChain(false);
        // updateChain only sweeps every pos.reconcileMinIntervalMs (15 s
        // default), so drive the parallel-branch sweep directly here.
        blockGraph.reconcileParallelBranches(store);

        TXReward after = cacheBlockService.getMaxConfirmedReward(store);
        assertTrue(after.getChainLength() >= 9,
                "the node must reorg onto the longer branch instead of pinning on its own "
                        + "justified checkpoint (cl was " + after.getChainLength() + ")");
        assertTrue(after.getBlockHash().equals(longHead.getHash())
                        || after.getBlockHash().equals(tip.getHash()),
                "the confirmed head must be on the longer branch, not "
                        + shortHead.getHash());
        assertFalse(shortHead.getHash().equals(after.getBlockHash()),
                "the branch carrying the stale justified checkpoint must no longer be confirmed");
        // The adoption abandoned the branch that carried the local justified
        // checkpoint. Leaving it justified would keep validators voting from an
        // off-chain source, which peers cannot count (finality froze at 32M/64M
        // after the 2026-09-26 L0 convergence) — it must be demoted, with the
        // finalized anchor untouched.
        assertEquals(forkPoint, casperService.getJustifiedCheckpoint(store).getBlockHash(),
                "the orphaned branch-local justified checkpoint must be demoted after the reorg");
        assertEquals(forkPoint, casperService.getLastFinalizedCheckpoint(store).getBlockHash(),
                "finality must survive the demotion");
    }

    /**
     * A node whose justified checkpoint is BEHIND the supermajority's must still
     * count the supermajority's votes when their SOURCE checkpoint is a canonical
     * ANCESTOR of the target — even though this node never justified that source
     * itself.
     *
     * <p>Reproduces the 2026-09-26 L0 stall: eu1/eu2 justified at epoch 7994
     * (the shared finalized anchor, after their branch-local justified
     * checkpoints were demoted) while eu3 justified at 8194. eu2/eu3's votes for
     * 8194 carried source=8193, which eu1/eu2 had not justified, so the
     * chain-read vote sum counted only their own 32M of the 64M needed and
     * finality stayed frozen. The source must count as an ancestor of the
     * target, not only as a locally justified checkpoint.
     */
    @Test
    public void laggingNodeCountsVotesSourcedFromCanonicalAncestor() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        // Anchor A (epoch-1 boundary): the source the supermajority votes from
        // and a block this node has NOT justified.
        Block anchor = confirmedBeacon(genesis, genesis.getHash(), 1L, null, List.of());
        // Target T (epoch-2 boundary), descending from A on the same chain.
        Block target = confirmedBeacon(anchor, anchor.getHash(), 2L, null, List.of());

        long targetEpoch = 2;
        long slot = targetEpoch * networkParameters.getSlotsPerEpoch();
        AttestationData v0 = signedVote(validators.get(0), slot, 1, targetEpoch,
                anchor.getHash(), target.getHash());
        AttestationData v1 = signedVote(validators.get(1), slot, 1, targetEpoch,
                anchor.getHash(), target.getHash());
        // Vote beacon V carries the supermajority votes for T (2 of 3).
        confirmedBeacon(target, target.getHash(), 3L, slot, List.of(v0, v1));

        assertFalse(casperService.isCheckpointJustified(1),
                "precondition: the source checkpoint must NOT be locally justified");

        casperService.ensureCheckpoint(targetEpoch, target.getHash());
        casperService.finalizeCheckpoint(targetEpoch, store);

        assertTrue(casperService.isCheckpointJustified(targetEpoch),
                "votes whose source is a canonical ancestor must count even though this node "
                        + "never justified that source (lagging-node finality recovery)");
    }

    /** Persists and confirms a BEACON, optionally carrying SlotData attestations. */
    private Block confirmedBeacon(Block prev, Sha256Hash prevRewardHash, long chainlength,
            Long slot, List<AttestationData> attestations) throws Exception {
        Block b = Block.createBlock(networkParameters, prev, prev);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(networkParameters);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(prevRewardHash);
        ri.setBlocks(new HashSet<>());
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
        store.put(b);
        store.insertReward(b.getHash(), prevRewardHash, chainlength);
        store.updateRewardConfirmed(b.getHash(), true);
        return b;
    }

    /** Signs a checkpoint vote with the validator's ML-DSA key at its assigned slot of the epoch. */
    private AttestationData signedVote(PQKey key, long slot, long sourceEpoch, long targetEpoch,
            Sha256Hash source, Sha256Hash target) {
        long spe = networkParameters.getSlotsPerEpoch();
        AttestationData att = new AttestationData();
        att.setSlot(AttestationData.assignedSlot(key.getPubKey(), slot / spe, spe));
        att.setEpoch(slot / spe);
        att.setSourceEpoch(sourceEpoch);
        att.setTargetEpoch(targetEpoch);
        att.setBeaconBlockHash(target);
        att.setSourceCheckpoint(source);
        att.setTargetCheckpoint(target);
        att.setValidatorPubkey(key.getPubKey());
        net.bigtai.server.service.AttestationSigner.sign(att, key, networkParameters);
        return att;
    }

    @Test
    public void testGhostAccumulatesSubtreeWeight() throws Exception {
        // Votes land on the TIP; the walk must accumulate them up the branch so
        // the fork point follows the branch carrying the attestations.
        List<Block> chainA = new ArrayList<>();
        Block aHead = buildChain(4, chainA);
        attestTo(aHead.getHash(), validators.get(0));
        attestTo(aHead.getHash(), validators.get(1));

        // Add a competing single-beacon fork (different content) on the same
        // store, with ONE direct vote on its head. A direct-weight walk picks B
        // (its head has 1 vote immediately at the fork); subtree accumulation
        // correctly prefers A (2 votes deep on the longer branch).
        List<Block> chainB = new ArrayList<>();
        Block bHead = buildChain(1, chainB);
        assertFalse(bHead.getHash().equals(aHead.getHash()));
        attestTo(bHead.getHash(), validators.get(2));

        Sha256Hash ghostHead = ghostService.executeGhost(ghostService.getDagRoot(store), store);
        assertEquals(aHead.getHash(), ghostHead,
                "GHOST must follow the branch whose deep tip carries the attestation weight");
    }

    /**
     * A queued beacon whose BYTES are already stored but which has no
     * reward-chain row must still be connected, not deleted on the
     * bytes-existence check. GHOST/fork choice walk the txreward chain only, so
     * dropping the queue row there orphans the beacon and every descendant from
     * fork choice forever (bug.md defect #4 / plan §5 D2).
     */
    @Test
    public void testStoredButUnrewardedQueuedBeaconIsConnected() throws Exception {
        List<Block> chain = new ArrayList<>();
        Block head = buildChain(3, chain);
        // Simulate the production state where the bytes survive but the reward
        // row was lost (archived copy / sync without connect). Only the HEAD's
        // row is removed so the rest of the chain stays valid and the head can
        // be reconnected by the normal extend-head path.
        deleteRewardRow(head.getHash());
        // Make the head non-solid as well, so the reconnect re-runs solidifyReward
        // and re-inserts its txreward row (the production state of a block whose
        // bytes were synced/archived before it was ever connected).
        store.updateBlockEvaluationSolid(head.getHash(), 0);
        // The row was removed behind the cache's back, so the connect pass must
        // re-derive the confirmed tip from the DB.
        cacheBlockService.evictMaxConfirmedReward();
        assertTrue(store.get(head.getHash()) != null, "precondition: bytes present");
        assertTrue(store.getRewardChainLength(head.getHash()) < 0,
                "precondition: beacon has bytes but no reward-chain row");

        // The head is (re-)delivered into the chain queue as gossip/sync would.
        blockGraph.addFromSync(head, true, store);
        blockGraph.processChainConnected(store, false, false);

        assertTrue(store.getRewardChainLength(head.getHash()) >= 0,
                "queued beacon with pre-existing bytes must be connected, not dropped");
        assertEquals(head.getHash(), cacheBlockService.getMaxConfirmedReward(store).getBlockHash(),
                "the reconnected beacon must become the confirmed tip again");
    }

    /**
     * A SHORTER competing branch must never reorg the confirmed chain. Without
     * the monotonicity guard a GHOST walk that wanders into an old branch could
     * "win" and revert the confirmed prefix — the live L0 mesh rolled back from
     * chainlength 17361 to ~9415 this way.
     */
    @Test
    public void shorterCompetingBranchNeverReorgsConfirmedChain() throws Exception {
        List<Block> chainA = new ArrayList<>();
        Block aHead = buildChain(6, chainA);
        assertEquals(6L, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "precondition: canonical chain confirmed at cl 6");

        // A competing, SHORTER fork from genesis (different content -> different
        // hashes) delivered through the sync/connect path.
        List<Block> chainB = new ArrayList<>();
        Block bHead = buildChain(3, chainB);
        assertFalse(bHead.getHash().equals(aHead.getHash()), "fork B must differ from chain A");
        blockGraph.addFromSync(bHead, true, store);
        blockGraph.processChainConnected(store, false, false);

        TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
        assertEquals(aHead.getHash(), tip.getBlockHash(),
                "a shorter branch must not replace the confirmed chain");
        assertEquals(6L, tip.getChainLength(), "confirmed chainlength must not go backwards");
    }

    /**
     * bug1.md: the fork-gap ancestors below a split were never fetched.
     *
     * <p>{@code requestBlocks} only pulls from {@code min(myLength,
     * remoteLength)} upward, so the diverged node holds the remote chain's TAIL
     * and is missing everything between the split and its own tip. Those
     * ancestors are reachable only through {@code requestMissingReferenced},
     * whose batch fetch asked requesters in order and stopped at the FIRST one
     * that answered — but a peer on the other fork answers 200 with an empty
     * list for hashes it does not hold. The peer that actually HOLDS the gap
     * was therefore never asked, every round fetched nothing, and no branch
     * could ever connect: the permanent fork described in bug1.md.
     *
     * <p>The batch fetch must fall through to the next requester, and the walk
     * must then continue through the WHOLE gap in one pass (a just-fetched
     * block is still only in the pending-connect queue, so expanding it from
     * the store alone advanced a single ancestor per sync tick).
     */
    @Test
    public void testBatchFetchFallsThroughRequesterThatHoldsNothing() throws Exception {
        // ---- The remote canonical chain (what the OTHER nodes hold). ----
        List<Block> chainA = new ArrayList<>();
        buildChain(6, chainA);
        Map<String, byte[]> holdings = new HashMap<>();
        for (Block b : chainA) {
            holdings.put(Utils.HEX.encode(b.getHash().getBytes()), b.unsafeBitcoinSerialize());
        }

        // ---- This node diverged and confirmed its OWN 3-beacon fork. ----
        resetStore();
        List<Block> chainB = new ArrayList<>();
        awaitNextSecond();
        Block bHead = buildChain(3, chainB);
        assertFalse(bHead.getHash().equals(chainA.get(5).getHash()), "fork B must differ from chain A");
        assertFalse(chainB.get(0).getHash().equals(chainA.get(0).getHash()),
                "chainB must genuinely diverge from chainA at the first beacon");
        assertEquals(3L, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "precondition: local fork confirmed at chainlength 3");

        // requestBlocks pulls chainlength >= min(3, 6) = 3, so A3..A6 are
        // delivered while A1/A2 — the fork gap — stay absent locally.
        for (int i = 2; i < chainA.size(); i++) {
            blockGraph.addFromSync(chainA.get(i), true, store);
        }
        assertTrue(queuedHashes().contains(chainA.get(2).getHash()), "precondition: remote tail A3 queued");
        assertFalse(queuedHashes().contains(chainA.get(1).getHash()), "precondition: gap ancestor A2 absent");

        // First peer ANSWERS the batch endpoint but holds nothing (it is on
        // fork A); the second peer HOLDS the missing ancestors.
        com.sun.net.httpserver.HttpServer decoy = startBatchPeer(new HashMap<String, byte[]>());
        com.sun.net.httpserver.HttpServer holder = startBatchPeer(holdings);
        String originalRequester = serverConfiguration.getRequester();
        try {
            serverConfiguration.setRequester(batchPeerUrl(decoy) + "," + batchPeerUrl(holder));
            requesterSeedDiscovery.refresh();
            assertEquals(List.of(batchPeerUrl(decoy), batchPeerUrl(holder)),
                    requesterSeedDiscovery.getRequesters(), "test setup: decoy must be asked first");

            // Mirror the production entry query so a silent early return of
            // requestMissingReferenced is never mistaken for a fetch failure.
            List<net.bigtai.server.data.ChainBlockQueue> prodCbs = store
                    .selectChainblockqueue(false, serverConfiguration.getSyncblocks());
            assertFalse(prodCbs.isEmpty(),
                    "precondition: production queue query sees pending beacons, syncblocks="
                            + serverConfiguration.getSyncblocks());
            for (net.bigtai.server.data.ChainBlockQueue cbq : prodCbs) {
                assertEquals(net.bigtai.core.BlockType.BLOCKTYPE_BEACON,
                        networkParameters.getDefaultSerializer().makeBlock(cbq.getBlock()).getBlockType(),
                        "precondition: queued block is a beacon");
            }

            syncBlockService.requestMissingReferenced(store);

            Set<Sha256Hash> queued = queuedHashes();
            String diag = diagnostic(bHead, chainA, queued, prodCbs);
            assertTrue(queued.contains(chainA.get(1).getHash()),
                    "A2 must be fetched from the peer that HOLDS it, not from the first peer that merely ANSWERS"
                            + diag);
            assertTrue(queued.contains(chainA.get(0).getHash()),
                    "the walk must continue past the first ancestor and pull the rest of the gap in one pass" + diag);
        } finally {
            serverConfiguration.setRequester(originalRequester);
            decoy.stop(0);
            holder.stop(0);
            requesterSeedDiscovery.refresh();
        }
    }

    /** In-process peer serving {@code getBlocksByHashList} from {@code holdings}. */
    private com.sun.net.httpserver.HttpServer startBatchPeer(final Map<String, byte[]> holdings) throws Exception {
        com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer
                .create(new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/" + ReqCmd.getBlocksByHashList, exchange -> {
            byte[] resp;
            try {
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                @SuppressWarnings("unchecked")
                Map<String, Object> request = Json.jsonmapper().readValue(body, Map.class);
                @SuppressWarnings("unchecked")
                List<String> hexs = (List<String>) request.get("hashHexs");
                List<byte[]> out = new ArrayList<>();
                if (hexs != null) {
                    for (String hex : hexs) {
                        byte[] data = holdings.get(hex);
                        if (data != null) {
                            out.add(data);
                        }
                    }
                }
                resp = Json.jsonmapper().writeValueAsBytes(GetBlockListResponse.create(out));
            } catch (Exception e) {
                resp = new byte[0];
            }
            try {
                exchange.sendResponseHeaders(200, resp.length == 0 ? -1 : resp.length);
                if (resp.length > 0) {
                    exchange.getResponseBody().write(resp);
                }
            } catch (Exception ignore) {
                // client gave up — nothing to do
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    private String batchPeerUrl(com.sun.net.httpserver.HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    private Set<Sha256Hash> queuedHashes() throws Exception {
        Set<Sha256Hash> out = new HashSet<>();
        for (net.bigtai.server.data.ChainBlockQueue cb : store.selectChainblockqueue(false, 10_000)) {
            out.add(Sha256Hash.wrap(cb.getHash()));
        }
        return out;
    }

    /**
     * Reproduces the inputs {@code requestMissingReferenced} derives, so that a
     * silent early return (nothing listed as missing) can be explained from the
     * failure message alone.
     */
    private String diagnostic(Block bHead, List<Block> chainA, Set<Sha256Hash> queued,
            List<net.bigtai.server.data.ChainBlockQueue> prodCbs) throws Exception {
        StringBuilder sb = new StringBuilder();
        TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
        sb.append(" [confirmedTip=").append(Utils.HEX.encode(tip.getBlockHash().getBytes()));
        sb.append(" cl=").append(tip.getChainLength());
        sb.append(" bHead=").append(Utils.HEX.encode(bHead.getHash().getBytes())).append(']');
        Set<Sha256Hash> confirmed = new HashSet<>();
        List<String> chain = new ArrayList<>();
        Sha256Hash cur = tip.getBlockHash();
        int guard = 0;
        while (cur != null && confirmed.add(cur) && guard++ < 100) {
            chain.add(Utils.HEX.encode(cur.getBytes()).substring(0, 8));
            Block b = store.get(cur);
            if (b == null) {
                chain.add("<no-bytes>");
                break;
            }
            if (b.getBlockType() == net.bigtai.core.BlockType.BLOCKTYPE_INITIAL) {
                chain.add("<initial>");
                break;
            }
            try {
                cur = new net.bigtai.core.RewardInfo().parseChecked(b.getTransactions().get(0).getData())
                        .getPrevRewardHash();
            } catch (Exception e) {
                chain.add("<parse-fail:" + e.getMessage() + ">");
                break;
            }
        }
        sb.append(" [confirmedChain=").append(chain).append(']');
        sb.append(" [A2InConfirmed=").append(confirmed.contains(chainA.get(1).getHash())).append(']');
        sb.append(" [queuedLocal=").append(shortHexes(queued)).append(']');
        List<String> prod = new ArrayList<>();
        for (net.bigtai.server.data.ChainBlockQueue cb : prodCbs) {
            Sha256Hash h = Sha256Hash.wrap(cb.getHash());
            prod.add(Utils.HEX.encode(h.getBytes()).substring(0, 8) + (confirmed.contains(h) ? "*" : "")
                    + (h.equals(chainA.get(1).getHash()) ? "!" : ""));
        }
        sb.append(" [prodCbs=").append(prod).append(']');
        return sb.toString();
    }

    private String shortHexes(Set<Sha256Hash> set) {
        List<String> out = new ArrayList<>();
        for (Sha256Hash h : set) {
            out.add(Utils.HEX.encode(h.getBytes()).substring(0, 8));
        }
        return out.toString();
    }

    private void deleteRewardRow(Sha256Hash hash) throws Exception {
        try (java.sql.PreparedStatement ps = ((net.bigtai.store.DatabaseFullBlockStoreBase) store)
                .getConnection().prepareStatement("delete from txreward where blockhash = ?")) {
            ps.setBytes(1, hash.getBytes());
            ps.executeUpdate();
        }
    }
}
