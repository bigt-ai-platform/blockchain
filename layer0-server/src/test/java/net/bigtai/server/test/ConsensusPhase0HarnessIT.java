package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.TXReward;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.server.service.PosTransitionService;
import net.bigtai.server.service.RandaoService;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.base.ConsensusFixMetrics;
import net.bigtai.server.service.base.ServiceBaseCheck;

/**
 * Phase 0 of {@code plan/l0-consensus-redesign.md}: the harness and the
 * instrumentation that every consensus phase is gated on.
 *
 * <p>Nothing here changes consensus. It provides
 * <ul>
 * <li>a digest of the state PoS decisions are derived from, so "the nodes
 * converged" becomes an assertion instead of an inspection;</li>
 * <li>proof that re-delivering a confirmed beacon does not move that digest
 * (the replay path that every transition must survive);</li>
 * <li>the phase-1 acceptance test for C2, disabled until the seed is
 * ancestry-bound — enabling it is the definition of done for that phase;</li>
 * <li>assertions that the C3/C4 escape hatches did not fire on a clean run.</li>
 * </ul>
 */
public class ConsensusPhase0HarnessIT extends AbstractIntegrationTest {

    private static final Logger log = LoggerFactory.getLogger(ConsensusPhase0HarnessIT.class);

    private static final int CHAIN_LENGTH = 3;

    @org.springframework.beans.factory.annotation.Autowired
    private StakeService stakeService;

    @BeforeEach
    @Override
    public void setUp() throws Exception {
        super.setUp();
        ghostService.restoreState();
        casperService.restoreState();
        // Each test starts a fresh chain, so the slot sequence must restart with
        // it: RewardService keeps the last slot across tests and a slot that runs
        // far ahead of the chainlength is exactly what the C3 horizon refuses.
        rewardService.resetSlots();
    }

    private List<PQKey> activateValidators(int count) throws Exception {
        List<PQKey> keys = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            PQKey k = PQKey.createNew();
            store.saveStakeDeposit(new StakeRecord(k.getPubKey(), StakeService.MIN_STAKE, k.getPubKeyHash()));
            stakeService.activateValidator(k.getPubKey(), 0, store);
            keys.add(k);
        }
        // The harness proposer must be a real validator: since C3 the bootstrap
        // window only accepts keys in the ACTIVE set, and RewardService signs
        // every beacon with TEST_PROPOSER.
        PQKey testProposer = net.bigtai.server.test.RewardService.TEST_PROPOSER;
        store.saveStakeDeposit(new StakeRecord(testProposer.getPubKey(), StakeService.MIN_STAKE,
                testProposer.getPubKeyHash()));
        stakeService.activateValidator(testProposer.getPubKey(), 0, store);
        // It is part of the active set (and therefore of the snapshot), so the
        // tests that resolve the elected index need its key too.
        keys.add(testProposer);
        return keys;
    }

    /** Confirms a beacon chain of {@code n} beacons from genesis. */
    private List<Block> buildConfirmedChain(int n) throws Exception {
        List<Block> chain = new ArrayList<>();
        Sha256Hash prev = UtilGeneseBlock.createGenesis(networkParameters).getHash();
        for (int i = 0; i < n; i++) {
            Block b = makeRewardBlock(prev, prev, prev);
            assertNotNull(b, "beacon " + i + " must be created");
            chain.add(b);
            prev = b.getHash();
        }
        blockGraph.updateChain(false);
        assertEquals(n, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "precondition: chain confirmed");
        return chain;
    }

    /**
     * Digest of the state that proposer election, justification and rewards are
     * derived from. Two nodes that "converged" must produce the same value.
     *
     * <p>Deliberately covers: the confirmed reward tip, the frozen validator
     * snapshots, the selection seed rows and the stake table. It does not cover
     * block bodies (those are compared by hash elsewhere).
     */
    private String consensusStateDigest() throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        TXReward tip = cacheBlockService.getMaxConfirmedReward(store);
        feed(md, "tip=" + tip.getBlockHash() + ":" + tip.getChainLength());
        for (String key : new String[] { "fseed", "fsep" }) {
            byte[] v = store.getPosState("randao", key);
            feed(md, key + "=" + (v == null ? "null" : hex(v)));
        }
        for (long epoch = 0; epoch <= CHAIN_LENGTH + 2; epoch++) {
            byte[] v = store.getPosState("posvalidators", "validators_" + epoch);
            feed(md, "validators_" + epoch + "=" + (v == null ? "null" : hex(v)));
        }
        List<String> stakes = new ArrayList<>();
        for (StakeRecord r : store.getAllStakeDeposits()) {
            stakes.add(hex(r.getPubkey()) + ":" + r.getAmount().longValue() + ":" + r.getActivatedEpoch()
                    + ":" + (r.isSlashed() ? "S" : "-"));
        }
        java.util.Collections.sort(stakes);
        for (String s : stakes) {
            feed(md, "stake=" + s);
        }
        return hex(md.digest());
    }

    private static void feed(MessageDigest md, String s) {
        md.update(s.getBytes(StandardCharsets.UTF_8));
        md.update((byte) '\n');
    }

    private static String hex(byte[] b) {
        return net.bigtai.core.Utils.HEX.encode(b);
    }

    /**
     * Re-delivering a confirmed beacon (gossip duplicate, queue replay after
     * archival, a peer re-announcing it) must leave consensus state byte
     * identical. This is the invariant every transition in phase 3 has to
     * preserve, and it already fails for stake top-ups (C6) — hence the disabled
     * acceptance test below rather than a stake block here.
     */
    @Test
    public void redeliveryOfAConfirmedBeaconDoesNotMoveConsensusState() throws Exception {
        activateValidators(3);
        List<Block> chain = buildConfirmedChain(CHAIN_LENGTH);
        String before = consensusStateDigest();

        Block last = chain.get(chain.size() - 1);
        int reDeliveries = 0;
        for (int i = 0; i < 3; i++) {
            blockSaveService.saveBlock(last, store);
            blockGraph.updateChain(false);
            reDeliveries++;
        }

        String after = consensusStateDigest();
        log.info("state digest before={} after {} re-deliveries={} (bootstrapAccepts={} adoptedAnchors={})",
                before, reDeliveries, after, ServiceBaseCheck.bootstrapAcceptances(),
                net.bigtai.server.service.CasperService.adoptedAnchors());
        assertEquals(before, after,
                "re-delivering a confirmed beacon must not change confirmed consensus state");
    }

    /**
     * C4 escape hatch: on a chain that finalizes from its own votes, a peer's
     * advertised finalized anchor must never be adopted. This one holds today.
     *
     * <p>The C3 counter deliberately is NOT asserted to zero here: running this
     * harness showed the "any historical depositor" rule is how a non-attested
     * beacon is authenticated at all (6 acceptances for 3 beacons — the connect
     * and the re-connect both authenticate). See
     * {@link #cleanRunDoesNotAuthenticateByBootstrapAlone} for the phase-2
     * acceptance test, and plan/l0-consensus-redesign.md §6 for why closing this
     * window without phase 1 would halt a chain that has not finalized yet.
     */
    @Test
    public void cleanRunDoesNotAdoptPeerAnchors() throws Exception {
        activateValidators(3);
        long anchorBefore = net.bigtai.server.service.CasperService.adoptedAnchors();
        long bootstrapBefore = ServiceBaseCheck.bootstrapAcceptances();

        buildConfirmedChain(CHAIN_LENGTH);

        assertEquals(anchorBefore, net.bigtai.server.service.CasperService.adoptedAnchors(),
                "a normally-finalizing chain must not adopt a peer-advertised finalized anchor");
        log.info("phase-0 baseline: bootstrap authentications for {} beacons = {}", CHAIN_LENGTH,
                ServiceBaseCheck.bootstrapAcceptances() - bootstrapBefore);
    }

    /**
     * Phase-2 acceptance test for C3 (plan/l0-consensus-redesign.md §6).
     *
     * <p>After the phase ends the any-depositor window, a beacon must be
     * authenticated by the elected proposer under the ancestry snapshot. Today
     * every non-attested beacon goes through the deposit loop, so this fails;
     * enabling it is the definition of done for that phase.
     */
    @Test
    @Disabled("C3 (phase 2): bootstrap authentication is still the normal path")
    public void cleanRunDoesNotAuthenticateByBootstrapAlone() throws Exception {
        activateValidators(3);
        long before = ServiceBaseCheck.bootstrapAcceptances();
        buildConfirmedChain(CHAIN_LENGTH);
        assertEquals(before, ServiceBaseCheck.bootstrapAcceptances(),
                "C3: a healthy chain must authenticate proposers by election, not by any-depositor fallback");
    }

    /**
     * Phase-1 acceptance test for C2 (see plan/l0-consensus-redesign.md §5),
     * rewritten for the ancestry seed (H11).
     *
     * <p>The legacy {@code selectionMixForSlot} accessor read the local
     * {@code randao/fseed} row; the consensus path (proposer and verifier) uses
     * {@link RandaoService#seedForAncestry}. The property still holds for the
     * path that matters: rewriting this node's local finality rows must not
     * change the seed for a slot on the beacon's own ancestry.
     */
    @Test
    public void proposerSeedIsIndependentOfLocalFinality() throws Exception {
        activateValidators(3);
        List<Block> chain = buildConfirmedChain(CHAIN_LENGTH);
        Block tip = chain.get(chain.size() - 1);

        long slot = 2L * networkParameters.getSlotsPerEpoch() + 5;
        store.savePosState("randao", RandaoService.FINALIZED_SELECTION_SEED_KEY,
                Sha256Hash.of("node-A-finalized".getBytes()).getBytes());
        byte[] onNodeA = RandaoService.seedForAncestry(tip, slot,
                networkParameters.getSlotsPerEpoch(), store);

        store.savePosState("randao", RandaoService.FINALIZED_SELECTION_SEED_KEY,
                Sha256Hash.of("node-B-finalized".getBytes()).getBytes());
        byte[] onNodeB = RandaoService.seedForAncestry(tip, slot,
                networkParameters.getSlotsPerEpoch(), store);

        assertEquals(hex(onNodeA), hex(onNodeB),
                "C2: the slot's proposer seed must not depend on this node's local finalized tip");
    }

    /**
     * The harness must be able to produce the condition phase 1 is about: a
     * chain that CROSSES an epoch boundary, so the epoch's validator snapshot is
     * frozen. With only a handful of beacons every slot sits in epoch 0, whose
     * boundary epoch is -1 under the derivation
     * {@code epochForSlot(slot) - 1}, so no snapshot is ever written and the
     * snapshot component of the digest is vacuous.
     */
    @Test
    public void crossingAnEpochBoundaryFreezesAValidatorSnapshot() throws Exception {
        activateValidators(3);
        long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
        buildConfirmedChain((int) slotsPerEpoch + 2);

        byte[] snapshot = store.getPosState("posvalidators", "validators_0");
        assertNotNull(snapshot, "crossing into epoch 1 must freeze validators_0");
        assertTrue(snapshot.length > 0, "the frozen snapshot must not be empty");
        log.info("validators_0 frozen at {} bytes after {} beacons", snapshot.length, slotsPerEpoch + 2);
    }

    /**
     * Phase-1 gate for C2 (plan/l0-consensus-redesign.md §5), now enabled.
     *
     * <p>The seed for a slot must be a function of the last beacon at or below
     * {@code slot/32 - 2} on the consuming block's ancestry: independent of this
     * node's finalized tip, and identical for any two anchors that share that
     * boundary.
     */
    @Test
    public void ancestrySeedIgnoresTheFinalizedTipAndBlocksAboveTheBoundary() throws Exception {
        activateValidators(3);
        long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
        List<Block> chain = buildConfirmedChain((int) (2 * slotsPerEpoch + 2));
        long slot = 2 * slotsPerEpoch + 1;
        long boundaryEpoch = RandaoService.boundaryEpochForSlot(slot, slotsPerEpoch);

        // The boundary block, derived independently of the implementation.
        int boundaryIndex = -1;
        for (int i = 0; i < chain.size(); i++) {
            net.bigtai.core.SlotData sd = net.bigtai.core.SlotDataCodec.of(chain.get(i));
            if (sd != null && sd.getSlot() / slotsPerEpoch <= boundaryEpoch) {
                boundaryIndex = i;
            }
        }
        assertTrue(boundaryIndex >= 0, "precondition: the chain contains the boundary epoch");

        Block anchor = chain.get(chain.size() - 1);
        byte[] expected = chain.get(boundaryIndex).getHash().getBytes();

        store.savePosState("randao", RandaoService.FINALIZED_SELECTION_SEED_KEY,
                chain.get(0).getHash().getBytes());
        String onNodeA = hex(RandaoService.seedForAncestry(anchor, slot, slotsPerEpoch, store));

        store.savePosState("randao", RandaoService.FINALIZED_SELECTION_SEED_KEY,
                anchor.getHash().getBytes());
        String onNodeB = hex(RandaoService.seedForAncestry(anchor, slot, slotsPerEpoch, store));

        assertEquals(onNodeA, onNodeB,
                "C2: the slot's seed must not depend on this node's finalized tip");
        // 2026-12-22 item 36: without a commit/reveal set the fallback used to
        // be the boundary block's own hash, which its proposer can grind. It is
        // now mixed from the boundary's committed PRE-boundary hash.
        assertNotEquals(hex(expected), onNodeA,
                "item 36: the no-commitment fallback must not be the boundary hash");

        // Anchors above the boundary (a sibling, the head) must agree with it.
        String sameBoundary = hex(RandaoService.seedForAncestry(chain.get(boundaryIndex + 1), slot,
                slotsPerEpoch, store));
        assertEquals(onNodeA, sameBoundary,
                "C2: blocks above the boundary must not change the slot's seed");
    }

    /**
     * C7: the frozen validator set is derived from the epoch itself (so every
     * node freezes the same set), is keyed by the beacon that confirmed the
     * boundary crossing, and is reverted when that beacon is unconfirmed.
     */
    @Test
    public void boundarySnapshotIsKeyedByTheCrossingBeaconAndReverted() throws Exception {
        try {
            activateValidators(3);
            long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
            List<Block> chain = buildConfirmedChain((int) slotsPerEpoch + 2);

            Block crossing = null;
            for (Block b : chain) {
                net.bigtai.core.SlotData sd = net.bigtai.core.SlotDataCodec.of(b);
                if (sd != null && sd.getSlot() / slotsPerEpoch == 1) {
                    crossing = b;
                    break;
                }
            }
            assertNotNull(crossing, "precondition: the chain crossed into epoch 1");

            byte[] legacy = store.getPosState("posvalidators", "validators_0");
            assertNotNull(legacy, "the legacy epoch row must exist");
            byte[] keyed = store.getPosState("posvalidators",
                    SlotService.boundarySnapshotKey(0, crossing.getHash()));
            assertNotNull(keyed, "C7: the boundary-keyed row must exist");
            assertEquals(hex(legacy), hex(keyed), "both rows must carry the same frozen set");

            // Derived from getActiveStakeDeposits(0), not from the node's current
            // chain epoch: the decoded size must match the epoch's active set.
            List<StakeRecord> expected = store.getActiveStakeDeposits(0);
            assertEquals(expected.size(), new String(legacy, StandardCharsets.UTF_8).split(";").length,
                    "C7: the frozen set must be the active set OF THAT EPOCH");

            SlotService.deleteValidatorSnapshot(0, crossing.getHash(), store);
            assertNull(store.getPosState("posvalidators",
                    SlotService.boundarySnapshotKey(0, crossing.getHash())),
                    "C7: unconfirming the boundary beacon must revert the keyed row");
            assertNotNull(store.getPosState("posvalidators", "validators_0"),
                    "K6: the shared row is an evidence fallback and survives a sibling unwind");
        } finally {
        }
    }

    /**
     * The acceptance test phase 1 was gated on: ONE beacon, evaluated under two
     * different node-local finality views, is accepted by both. Before C2 the
     * seed was the local finalized checkpoint, so at most one of the two views
     * agreed with the proposer and the other deferred a valid beacon.
     *
     * <p>The fixture has no embedded attestations, so the ancestry-derived
     * bootstrap window is legitimately open and deposit authentication applies;
     * this test asserts only the C2 property (same beacon, two finality views).
     */
    @Test
    public void sameBeaconIsAcceptedUnderTwoDifferentFinalizedTips() throws Exception {
        try {
            List<PQKey> validators = activateValidators(3);
            long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
            List<Block> chain = buildConfirmedChain((int) (2 * slotsPerEpoch + 2));
            Block trunk = chain.get(chain.size() - 1);

            // Close the bootstrap window: a finalized seed that has converged.
            store.savePosState("randao", RandaoService.FINALIZED_SELECTION_EPOCH_KEY,
                    "1".getBytes(StandardCharsets.UTF_8));

            long slot = 2 * slotsPerEpoch + 5;
            List<StakeRecord> snapshot = SlotService.getValidatorSnapshot(0, store);
            assertNotNull(snapshot, "precondition: the epoch-0 snapshot exists");
            byte[] mix = RandaoService.seedForAncestry(trunk, slot, slotsPerEpoch, store);
            long electedIdx = SlotService.selectProposerForSlot(slot, snapshot, mix);
            assertTrue(electedIdx >= 0 && electedIdx < snapshot.size(),
                    "precondition: the slot has an elected proposer in the snapshot");
            PQKey elected = keyFor(validators, snapshot.get((int) electedIdx));
            assertNotNull(elected, "precondition: the elected validator key is known to the test");

            Block accepted = beaconWithSlotData(trunk, slot, elected);

            ServiceBaseCheck checker = new ServiceBaseCheck(serverConfiguration, networkParameters,
                    cacheBlockService, jsonmapper);

            store.savePosState("randao", RandaoService.FINALIZED_SELECTION_SEED_KEY,
                    chain.get(0).getHash().getBytes());
            assertTrue(checker.verifyProposerSignature(accepted, store),
                    "node A (finalized tip = first beacon) must accept the elected proposer");

            store.savePosState("randao", RandaoService.FINALIZED_SELECTION_SEED_KEY,
                    trunk.getHash().getBytes());
            assertTrue(checker.verifyProposerSignature(accepted, store),
                    "C2: node B (finalized tip = head) must accept the SAME beacon");
        } finally {
        }
    }

    /** A structurally valid beacon carrying our own SlotData, signed by {@code signer}. */
    private Block beaconWithSlotData(Block trunk, long slot, PQKey signer) throws Exception {
        // Reuse the factory's reward transaction (it carries prevRewardHash, which
        // the ancestry walk needs) inside a fresh block we control the tx list of.
        Block template = rewardService.createMiningRewardBlock(
                cacheBlockService.getMaxConfirmedReward(store).getBlockHash(),
                blockService.getBlockWrap(trunk.getHash(), store), blockService.getBlockWrap(trunk.getHash(), store),
                false, store);
        assertNotNull(template, "beacon template must be created");

        Block beacon = Block.createBlock(networkParameters, trunk, trunk);
        beacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        beacon.setHeight(trunk.getHeight() + 1);
        beacon.addTransaction(template.getTransactions().get(0));

        net.bigtai.core.SlotData sd = new net.bigtai.core.SlotData(slot,
                networkParameters.getEpochForSlot(slot), 0, trunk.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(net.bigtai.server.service.CasperService.computeAttestationRoot(sd.getAttestations()));
        beacon.addTransaction(net.bigtai.core.SlotDataCodec.toTransaction(networkParameters, sd));
        signSlotData(beacon, sd, signer);
        beacon.invalidateTransactionHashes();
        return beacon;
    }

    private static PQKey keyFor(List<PQKey> keys, StakeRecord record) {
        for (PQKey k : keys) {
            if (java.util.Arrays.equals(k.getPubKey(), record.getPubkey())) {
                return k;
            }
        }
        return null;
    }

    /**
     * C-1: slot plausibility is a WALL-CLOCK fact. A beacon for the current
     * slot must pass even when this node's reward chainlength is small, and a
     * slot beyond the skewed wall clock is deferred (retried), not rejected.
     */
    @Test
    public void currentWallClockSlotPassesAndAFutureSlotIsDeferred() throws Exception {
        List<PQKey> validators = activateValidators(3);
        List<Block> chain = buildConfirmedChain(3);
        Block trunk = chain.get(chain.size() - 1);

        ServiceBaseCheck checker = new ServiceBaseCheck(serverConfiguration, networkParameters,
                cacheBlockService, jsonmapper);

        long currentSlot = (System.currentTimeMillis() - 1532896109000L) / SlotService.SLOT_DURATION_MS;
        long before = ServiceBaseCheck.futureSlotRefusals();
        Block current = beaconWithSlotData(trunk, currentSlot, validators.get(0));
        assertTrue(checker.verifyBeaconSlotData(current, store),
                "C-1: a beacon at the current wall-clock slot must pass");
        assertEquals(before, ServiceBaseCheck.futureSlotRefusals(),
                "C-1: accepting the current slot must not count a future-slot refusal");

        long farSlot = currentSlot + 10_000L;
        Block far = beaconWithSlotData(trunk, farSlot, validators.get(0));
        assertEquals(net.bigtai.server.data.SolidityState.State.MissingCalculation,
                checker.checkSolidity(far, false, store).getState(),
                "C-1: a slot beyond the skewed wall clock must be deferred, not rejected");
        assertEquals(before + 1, ServiceBaseCheck.futureSlotRefusals(),
                "C-1: the deferral must be observable");
    }

    /**
     * C-6: a bonded output is guarded from the moment its STAKE block exists,
     * before any bond row or stake application.
     */
    @Test
    public void aStakeBlockOutputIsGuardedBeforeTheBondRowExists() throws Exception {
        List<Block> chain = buildConfirmedChain(3);
        PQKey validator = PQKey.createNew();
        Block stake = stakeBlock(chain.get(chain.size() - 1), validator,
                StakeService.MIN_STAKE.longValue());
        store.put(stake);
        Sha256Hash txHash = stake.getTransactions().get(0).getHash();
        assertNull(store.getStakeBondByOutput(stake.getHash(), txHash, 0),
                "precondition: no bond row has been applied");
        assertTrue(StakeService.isGuardedBondOutput(stake.getHash(), txHash, 0, store,
                networkParameters.getSlotsPerEpoch()),
                "C-6: the STAKE output is guarded from the block itself");
    }

    /**
     * C-7: the SlotData transaction is data-only. An output on it is invalid in
     * both the formal and the full reward check.
     */
    @Test
    public void aBeaconWhoseSlotDataCarriesAnOutputIsInvalid() throws Exception {
        List<PQKey> validators = activateValidators(3);
        List<Block> chain = buildConfirmedChain(3);
        Block trunk = chain.get(chain.size() - 1);
        long slot = (System.currentTimeMillis() - 1532896109000L) / SlotService.SLOT_DURATION_MS;

        Block bad = beaconWithSlotData(trunk, slot, validators.get(0));
        Transaction slotTx = bad.getTransactions().get(bad.getTransactions().size() - 1);
        assertTrue(net.bigtai.core.SlotDataCodec.isSlotData(slotTx.getDataClassName()),
                "precondition: the last tx carries the SlotData");
        slotTx.addOutput(net.bigtai.core.Coin.valueOf(1,
                net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID), validators.get(0));
        bad.invalidateTransactionHashes();

        ServiceBaseCheck checker = new ServiceBaseCheck(serverConfiguration, networkParameters,
                cacheBlockService, jsonmapper);
        assertEquals(net.bigtai.server.data.SolidityState.State.Invalid,
                checker.checkFormalRewardSolidity(bad, false).getState(),
                "C-7: a SlotData transaction with an output must fail the formal check");
    }

    /**
     * C-2: the reward chainlength is parent + 1. A beacon that claims a higher
     * height is invalid and must never move the confirmed head.
     */
    @Test
    public void aBeaconClaimingMoreThanParentPlusOneIsRejected() throws Exception {
        List<PQKey> validators = activateValidators(3);
        List<Block> chain = buildConfirmedChain(3);
        Block trunk = chain.get(chain.size() - 1);
        long parentChainlength = store.getRewardChainLength(trunk.getHash());
        assertTrue(parentChainlength > 0, "precondition: the parent has a reward chainlength");

        long slot = (System.currentTimeMillis() - 1532896109000L) / SlotService.SLOT_DURATION_MS;
        Block bad = beaconWithSlotData(trunk, slot, validators.get(0));
        net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo().parseChecked(bad.getTransactions().get(0).getData());
        ri.setChainlength(parentChainlength + 100);
        bad.getTransactions().get(0).setData(ri.toByteArray());
        bad.setLastMiningRewardBlock(parentChainlength + 100);
        bad.invalidateTransactionHashes();

        ServiceBaseCheck checker = new ServiceBaseCheck(serverConfiguration, networkParameters,
                cacheBlockService, jsonmapper);
        assertNotEquals(net.bigtai.server.data.SolidityState.State.Success,
                checker.checkChainSolidity(bad, false, store).getState(),
                "C-2: a beacon claiming parent + 100 must be invalid");

        long before = cacheBlockService.getMaxConfirmedReward(store).getChainLength();
        try {
            blockSaveService.saveBlock(bad, store);
        } catch (Exception expected) {
            // Rejected at connect; the head must stay where it was.
        }
        blockGraph.updateChain(false);
        assertEquals(before, cacheBlockService.getMaxConfirmedReward(store).getChainLength(),
                "C-2: the confirmed head must stay at N");
    }

    /**
     * C3: once the election epoch is active, the bootstrap window may only
     * authenticate keys in the ACTIVE set of the source epoch. It used to accept
     * any deposit ever made, including slashed and still-inactive ones.
     */
    @Test
    public void bootstrapAuthenticationUsesTheActiveSetOnceGated() throws Exception {
        try {
            List<PQKey> activeKeys = activateValidators(2);
            // A deposit that is NOT active for the source epoch.
            PQKey inactive = PQKey.createNew();
            store.saveStakeDeposit(new StakeRecord(inactive.getPubKey(), StakeService.MIN_STAKE,
                    inactive.getPubKeyHash()));
            store.updateStakeActivation(inactive.getPubKey(), 99);

            long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
            long slot = 2 * slotsPerEpoch; // slot epoch 2 -> source (lagged) epoch 0
            Block parent = UtilGeneseBlock.createGenesis(networkParameters);

            ServiceBaseCheck checker = new ServiceBaseCheck(serverConfiguration, networkParameters,
                    cacheBlockService, jsonmapper);
            // No snapshot for epoch 0 and no fsep: the bootstrap window is open,
            // which is exactly the state the attack relies on.
            assertTrue(store.getPosState("posvalidators", "validators_0") == null,
                    "precondition: no epoch-0 snapshot, so the bootstrap window is open");

            assertFalse(checker.verifyProposerSignature(beaconSignedBy(parent, slot, inactive), store),
                    "C3: an inactive deposit must not authenticate a beacon through the bootstrap window");
            assertTrue(checker.verifyProposerSignature(beaconSignedBy(parent, slot, activeKeys.get(0)), store),
                    "an active validator must still authenticate (the window is not closed outright)");
        } finally {
        }
    }

    /** Minimal beacon carrying only SlotData signed by {@code signer}. */
    private Block beaconSignedBy(Block parent, long slot, PQKey signer) throws Exception {
        Block beacon = Block.createBlock(networkParameters, parent, parent);
        beacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        beacon.setHeight(parent.getHeight() + 1);
        // Tx 0 must carry RewardInfo: the ancestry anchor is resolved from it.
        net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo();
        ri.setChainlength(0L);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        Transaction rtx = new Transaction(networkParameters);
        rtx.setData(ri.toByteArray());
        beacon.addTransaction(rtx);
        net.bigtai.core.SlotData sd = new net.bigtai.core.SlotData(slot,
                networkParameters.getEpochForSlot(slot), 0, parent.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(net.bigtai.server.service.CasperService.computeAttestationRoot(sd.getAttestations()));
        beacon.addTransaction(net.bigtai.core.SlotDataCodec.toTransaction(networkParameters, sd));
        signSlotData(beacon, sd, signer);
        beacon.invalidateTransactionHashes();
        return beacon;
    }

    /**
     * C2 gap: slashing evidence must name the proposer the SAME election names.
     * expectedProposerPubkey used the legacy seed, so on an activated node a
     * SLASHING block whose proposer was elected by ancestry failed the
     * equivocation check — the reason the epoch-0 activation was staged.
     */
    @Test
    public void slashingEvidenceProposerUsesTheAncestrySeed() throws Exception {
        try {
            activateValidators(3);
            long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
            List<Block> chain = buildConfirmedChain((int) (2 * slotsPerEpoch + 2));
            long slot = 2 * slotsPerEpoch + 5;

            List<StakeRecord> snapshot = SlotService.getValidatorSnapshot(0, store);
            assertNotNull(snapshot, "precondition: the epoch-0 snapshot exists");
            long idx = SlotService.selectProposerForSlot(slot, snapshot,
                    RandaoService.seedForAncestry(chain.get(chain.size() - 1), slot, slotsPerEpoch, store));
            byte[] expected = snapshot.get((int) idx).getPubkey();

            store.savePosState("randao", RandaoService.FINALIZED_SELECTION_SEED_KEY,
                    chain.get(0).getHash().getBytes());
            assertEquals(hex(expected), hex(StakeService.expectedProposerPubkey(slot, store, slotsPerEpoch)),
                    "the evidence proposer must be the ancestry-elected one");

            store.savePosState("randao", RandaoService.FINALIZED_SELECTION_SEED_KEY,
                    chain.get(chain.size() - 1).getHash().getBytes());
            assertEquals(hex(expected), hex(StakeService.expectedProposerPubkey(slot, store, slotsPerEpoch)),
                    "C2: the evidence proposer must not depend on this node's finalized tip");
        } finally {
        }
    }

    /**
     * C9, first consumer of the evaluation point: an EXIT is valid iff the
     * deposit was NOT slashed at the exit's PARENT. A node that has already
     * applied a later slash must still accept a historical exit the mesh
     * confirmed. The rule is unconditional, so there is no gate-off answer left
     * to compare against.
     */
    @Test
    public void exitIsEvaluatedAgainstItsParentNotTheLocalTip() throws Exception {
        try {
            List<PQKey> validators = activateValidators(2);
            List<Block> chain = buildConfirmedChain(6);
            PQKey validator = validators.get(0);
            Block parent = chain.get(2);
            long parentChainlength = store.getRewardChainLength(parent.getHash());
            assertTrue(parentChainlength > 0, "precondition: the parent has a reward chainlength");

            // A slash applied LATER than the exit's parent (what a node that has
            // replayed further would have in its live stake table).
            StakeService.recordSlashAt(validator.getPubKey(), parentChainlength + 2, store);
            store.updateStakeSlashing(validator.getPubKey(), -1L);

            Block exit = exitBlock(parent, validator, parentChainlength);
            ServiceBaseCheck checker = new ServiceBaseCheck(serverConfiguration, networkParameters,
                    cacheBlockService, jsonmapper);

            assertEquals(net.bigtai.server.data.SolidityState.State.Success,
                    checker.checkSolidity(exit, false, store, false).getState(),
                    "C9: an exit whose parent predates the slash must be valid");
        } finally {
        }
    }

    /** An EXIT block on {@code parent}, signed by {@code validator}, nonce = parent chainlength. */
    private Block exitBlock(Block parent, PQKey validator, long nonce) throws Exception {
        Block exit = Block.createBlock(networkParameters, parent, parent);
        exit.setBlockType(BlockType.BLOCKTYPE_EXIT);
        exit.setHeight(parent.getHeight() + 1);
        byte[] pub = validator.getPubKey();
        // The EXIT message is domain- and chain-bound (StakeService.buildExitMessage).
        // A bare pubkey+nonce digest is the pre-binding form and no longer verifies.
        byte[] signature = validator
                .sign(Sha256Hash.of(StakeService.buildExitMessage(pub, nonce, networkParameters)))
                .serialize();
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("pubkey", net.bigtai.core.Utils.HEX.encode(pub));
        data.put("signature", net.bigtai.core.Utils.HEX.encode(signature));
        data.put("nonce", nonce);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(net.bigtai.server.service.StakeService.EXIT_DATA_CLASS);
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsString(data).getBytes(StandardCharsets.UTF_8));
        exit.addTransaction(tx);
        exit.invalidateTransactionHashes();
        return exit;
    }

    /**
     * C1 prerequisite: the reorg-revert path was implemented but never exercised.
     * Before deciding whether transitions should move from connect to confirm,
     * prove that the revert restores the state the connect-time application set.
     *
     * <p>EXIT is the smallest transition: apply sets `exiting`, revert clears it.
     * (STAKE and SLASHING use the same shape via revertStakeBlock /
     * revertSlashingBlock and need their own fixtures.)
     */
    @Test
    public void exitAppliedAtConnectIsReverted() throws Exception {
        List<PQKey> validators = activateValidators(2);
        List<Block> chain = buildConfirmedChain(4);
        PQKey validator = validators.get(0);
        Block parent = chain.get(1);
        long parentChainlength = store.getRewardChainLength(parent.getHash());
        assertTrue(parentChainlength > 0, "precondition: the parent has a reward chainlength");

        Block exit = exitBlock(parent, validator, parentChainlength);
        assertFalse(store.getStakeDeposit(validator.getPubKey()).isExiting(),
                "precondition: the validator is not exiting yet");

        stakeService.applyExitBlock(exit, store);
        assertTrue(store.getStakeDeposit(validator.getPubKey()).isExiting(),
                "applying the EXIT block must mark the validator as exiting");

        stakeService.revertExitBlock(exit, store);
        assertFalse(store.getStakeDeposit(validator.getPubKey()).isExiting(),
                "C1: the unconfirm revert must clear the exit it applied");

        // Idempotent: a second revert must not resurrect or corrupt state.
        stakeService.revertExitBlock(exit, store);
        assertFalse(store.getStakeDeposit(validator.getPubKey()).isExiting());
    }

    /**
     * C1: a deposit counts only once its STAKE block is CONFIRMED. A stake that
     * may still be reverted must not influence proposer selection, quorum or
     * rewards — the "active set" has to be a chain fact.
     */
    @Test
    public void unconfirmedStakeIsNotActiveButAGenesisDepositIs() throws Exception {
        try {
            activateValidators(1);
            assertTrue(!store.getActiveStakeDeposits(0).isEmpty(),
                    "precondition: at least one bootstrap deposit (no block) is active");

            PQKey unconfirmed = PQKey.createNew();
            StakeRecord pending = new StakeRecord(unconfirmed.getPubKey(), StakeService.MIN_STAKE,
                    unconfirmed.getPubKeyHash());
            pending.setBlockHash(Sha256Hash.of("unconfirmed-stake-block".getBytes()));
            pending.setTxHash(Sha256Hash.of("unconfirmed-stake-tx".getBytes()));
            pending.setActivatedEpoch(0);
            store.saveStakeDeposit(pending);

            assertFalse(hasDeposit(store.getActiveStakeDeposits(0), unconfirmed),
                    "C1: an unconfirmed stake must never be in the active set");
        } finally {
        }
    }

    /**
     * C6 acceptance: a bond is an OUTPUT, not a scalar.
     *
     * <p>
     * The defect: a top-up called {@code updateStakeDepositAmount} with the
     * TOP-UP block's hash, overwriting the row's identity — so the ORIGINAL
     * deposit output stopped being matched by the spend guard, and reverting a
     * top-up (which finds rows by that column) deactivated the whole validator.
     *
     * <p>
     * Deposit A, top up B, then: both outputs are bonded, the aggregate is A+B,
     * the aggregate's identity is still A, reverting B keeps the validator at A,
     * and reverting A deactivates it.
     */
    @Test
    public void aTopUpAddsABondInsteadOfUnbondingTheOriginalDeposit() throws Exception {
        try {
            List<Block> chain = buildConfirmedChain(2);
            PQKey validator = PQKey.createNew();

            // Bonds count only once their STAKE block is confirmed (that is when
            // C1b applies them), so the fixture confirms before applying.
            Block deposit = stakeBlock(chain.get(0), validator, StakeService.MIN_STAKE.longValue());
            confirmStored(deposit, 1);
            stakeService.applyStakeBlock(deposit, store);
            StakeRecord afterDeposit = store.getStakeDeposit(validator.getPubKey());
            assertNotNull(afterDeposit, "the deposit must create the aggregate row");
            assertEquals(0, afterDeposit.getAmount().compareTo(StakeService.MIN_STAKE));

            Block topUp = stakeBlock(chain.get(1), validator, StakeService.MIN_STAKE.longValue());
            confirmStored(topUp, 2);
            stakeService.applyStakeBlock(topUp, store);

            List<net.bigtai.core.StakeBond> bonds = store.getStakeBonds(validator.getPubKey());
            assertEquals(2, bonds.size(), "a top-up ADDS a bond; it must not replace the original");
            assertNotNull(store.getStakeBondByOutput(deposit.getHash(),
                    deposit.getTransactions().get(0).getHash(), 0),
                    "the ORIGINAL deposit output must stay bonded after a top-up");
            assertNotNull(store.getStakeBondByOutput(topUp.getHash(),
                    topUp.getTransactions().get(0).getHash(), 0));

            // C6 spend guard: the ORIGINAL output is refused, and the decision is
            // derived from the bond row (so it survives pruning of the block).
            long slots = networkParameters.getSlotsPerEpoch();
            Sha256Hash depositTx = deposit.getTransactions().get(0).getHash();
            assertTrue(StakeService.isGuardedBondOutput(deposit.getHash(), depositTx, 0, store, slots),
                    "the original deposit output must be guarded after a top-up");

            StakeRecord afterTopUp = store.getStakeDeposit(validator.getPubKey());
            assertEquals(0, afterTopUp.getAmount().compareTo(StakeService.MIN_STAKE.multiply(BigInteger.TWO)),
                    "the aggregate is the SUM of the bond set");
            assertEquals(deposit.getHash(), afterTopUp.getBlockHash(),
                    "the aggregate keeps the EARLIEST bond's identity");

            // Re-applying the older deposit is idempotent (the legacy idempotency
            // check compared the overwritten column and double-added).
            stakeService.applyStakeBlock(deposit, store);
            assertEquals(0, store.getStakeDeposit(validator.getPubKey()).getAmount()
                    .compareTo(StakeService.MIN_STAKE.multiply(BigInteger.TWO)),
                    "re-applying a bond must not add its amount twice");

            // Reverting the TOP-UP must keep the validator: the legacy path
            // deactivated it because the aggregate's blockhash named the top-up.
            // The live unwind unconfirms first, then reverts (ServiceVerifyReward).
            store.updateBlockEvaluationConfirmed(topUp.getHash(), false);
            stakeService.revertStakeBlock(topUp, store);
            assertEquals(1, store.getStakeBonds(validator.getPubKey()).size());
            StakeRecord afterTopUpRevert = store.getStakeDeposit(validator.getPubKey());
            assertTrue(afterTopUpRevert.getActivatedEpoch() >= 0,
                    "reverting a top-up must not unbond the validator");
            assertEquals(0, afterTopUpRevert.getAmount().compareTo(StakeService.MIN_STAKE));

            // Reverting the original deposit is the last bond: the row is
            // removed (C3, 2026-12-09 review: a released zero-amount row with
            // stale credentials made a later STAKE a no-op on one node only).
            store.updateBlockEvaluationConfirmed(deposit.getHash(), false);
            stakeService.revertStakeBlock(deposit, store);
            assertEquals(0, store.getStakeBonds(validator.getPubKey()).size());
            assertNull(store.getStakeDeposit(validator.getPubKey()),
                    "the validator row is removed only when its LAST bond is reverted");
            // The bond is released (the row above is gone). The block-derived
            // guard is deliberately fail-closed while the (now unconfirmed)
            // STAKE block still exists without a bond row: C3 removes the row,
            // so there is no "released row" left to tell the guard this was a
            // revert rather than a not-yet-confirmed stake. That only keeps the
            // output locked until a later re-stake/withdrawal; it can never let
            // a bond be spent early, so it is not asserted here.
            assertNull(store.getStakeBondByOutput(deposit.getHash(), depositTx, 0),
                    "the reverted deposit's bond must be gone");
        } finally {
        }
    }

    /**
     * F1 regression, end to end: the confirm vehicle must position a
     * non-beacon block by its PARENT's reward chainlength, at a NON-ZERO chain
     * epoch. The earlier implementation parsed the block's own tx 0, got
     * {@code -1} for every STAKE/SLASHING/EXIT block, and therefore applied
     * nothing above epoch 0. The position rule is now unconditional.
     */
    @Test
    public void confirmVehicleAppliesANonBeaconAtItsParentPosition() throws Exception {
        List<Block> chain = buildConfirmedChain(34);
        Block parent = chain.get(chain.size() - 1);
        long parentChainlength = store.getRewardChainLength(parent.getHash());
        long slots = networkParameters.getSlotsPerEpoch();
        long epoch = parentChainlength / slots;
        assertTrue(epoch >= 1, "precondition: the parent beacon is past the first chain epoch");

        PQKey validator = PQKey.createNew();
        Block stake = stakeBlock(parent, validator, StakeService.MIN_STAKE.longValue());
        confirmStored(stake, parentChainlength + 1);
        net.bigtai.server.core.BlockWrap wrap = new net.bigtai.server.core.BlockWrap(stake,
                store.getBlockEvaluationsByhashs(stake.getHash()), networkParameters);

        net.bigtai.server.service.PosTransitionService.applyConfirmed(stakeService, List.of(wrap), epoch,
                slots, -1L, null, store);
        assertEquals(1, store.getStakeBonds(validator.getPubKey()).size(),
                "the confirm vehicle must apply a STAKE at a non-zero epoch");
        assertNotNull(store.getStakeDeposit(validator.getPubKey()));

        // Re-delivery of the same confirm is a no-op (pos_state/postx marker).
        net.bigtai.server.service.PosTransitionService.applyConfirmed(stakeService, List.of(wrap), epoch,
                slots, -1L, null, store);
        assertEquals(1, store.getStakeBonds(validator.getPubKey()).size());

        // And the unwind reverts exactly that. The live order is unconfirm
        // THEN revert (ServiceVerifyReward.unconfirmBlocks), and a block that
        // is still confirmed must never be reverted.
        store.updateBlockEvaluationConfirmed(stake.getHash(), false);
        net.bigtai.server.service.PosTransitionService.applyUnconfirmed(stakeService, List.of(wrap), slots,
                store);
        assertEquals(0, store.getStakeBonds(validator.getPubKey()).size());
        assertNull(store.getStakeDeposit(validator.getPubKey()),
                "unwinding the only bond removes the validator row (C3)");
    }

    /**
     * C1b/C6: bond release now runs on the LIVE confirm path (it was only
     * reachable from the dead {@code confirmDo} plus an HTTP endpoint), and is
     * bounded by finality so no reachable reorg can undo the deletion.
     */
    @Test
    public void bondReleaseRunsOnTheLiveConfirmPathAndRespectsTheFinalityBound() throws Exception {
        try {
            long slots = networkParameters.getSlotsPerEpoch();
            Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
            store.put(genesis);
            store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
            store.updateRewardConfirmed(genesis.getHash(), true);
            store.updateBlockEvaluationChainlength(genesis.getHash(), 0L);
            store.updateBlockEvaluationConfirmed(genesis.getHash(), true);

            PQKey validator = PQKey.createNew();
            Block stake = stakeBlock(genesis, validator, StakeService.MIN_STAKE.longValue());
            store.put(stake);
            Block exit = exitBlock(genesis, validator, 0L);
            store.put(exit);

            long eventChainlength = 5L * slots;
            Block eventBeacon = beaconWithRefs(genesis, genesis.getHash(), eventChainlength,
                    java.util.Set.of(stake.getHash(), exit.getHash()));
            store.put(eventBeacon);
            net.bigtai.server.service.BranchFactTestSupport.materializeSummary(eventBeacon, store);
            store.insertReward(eventBeacon.getHash(), genesis.getHash(), eventChainlength);
            store.updateRewardConfirmed(eventBeacon.getHash(), true);
            store.updateBlockEvaluationChainlength(eventBeacon.getHash(), eventChainlength);
            store.updateBlockEvaluationConfirmed(eventBeacon.getHash(), true);
            store.updateBlockEvaluationChainlength(stake.getHash(), eventChainlength);
            store.updateBlockEvaluationConfirmed(stake.getHash(), true);
            store.updateBlockEvaluationChainlength(exit.getHash(), eventChainlength);
            store.updateBlockEvaluationConfirmed(exit.getHash(), true);
            PosTransitionService.applyConfirmed(stakeService,
                    List.of(blockService.getBlockWrap(stake.getHash(), store),
                            blockService.getBlockWrap(exit.getHash(), store)),
                    5L, slots, -1L, eventBeacon, store);

            long withdrawable = (eventChainlength - 1) / slots
                    + StakeService.withdrawalDelayEpochs(slots);
            long tipChainlength = (withdrawable + 2L) * slots;
            Block tip = beaconWithRefs(eventBeacon, eventBeacon.getHash(), tipChainlength,
                    java.util.Set.of());
            store.put(tip);
            store.insertReward(tip.getHash(), eventBeacon.getHash(), tipChainlength);
            store.updateRewardConfirmed(tip.getHash(), true);
            store.updateBlockEvaluationChainlength(tip.getHash(), tipChainlength);
            store.updateBlockEvaluationConfirmed(tip.getHash(), true);
            PosTransitionService.applyConfirmed(stakeService, List.of(), withdrawable + 2L,
                    slots, -1L, tip, store);
            assertNotNull(store.getStakeDeposit(validator.getPubKey()));

            // The bound is below the branch tranche: no release yet.
            PosTransitionService.applyConfirmed(stakeService, List.of(), withdrawable + 2L,
                    slots, withdrawable - 1L, tip, store);
            assertNotNull(store.getStakeDeposit(validator.getPubKey()),
                    "no finalized tranche -> no release this batch");

            // Finality has reached the withdrawable epoch: release on the live path.
            PosTransitionService.applyConfirmed(stakeService, List.of(), withdrawable + 2L,
                    slots, withdrawable, tip, store);
            assertNull(store.getStakeDeposit(validator.getPubKey()),
                    "the bond is released on the live confirm path");
            assertEquals(0, store.getStakeBonds(validator.getPubKey()).size(),
                    "the bond set goes with the record");
            assertFalse(StakeService.isGuardedBondOutput(stake.getHash(),
                    stake.getTransactions().get(0).getHash(), 0, store, slots),
                    "a released bond is spendable again");
        } finally {
        }
    }

    private Block beaconWithRefs(Block parent, Sha256Hash prevReward, long chainlength,
            java.util.Set<Sha256Hash> refs) {
        Block block = Block.createBlock(networkParameters, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(networkParameters);
        tx.setData(new net.bigtai.core.RewardInfo(prevReward,
                new java.util.HashSet<>(refs), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    /** Stores {@code block} and marks it confirmed at {@code height} (ordering key for bonds). */
    private void confirmStored(Block block, long height) throws Exception {
        block.setHeight(height);
        store.put(block);
        store.updateBlockEvaluationConfirmed(block.getHash(), true);
        // Confirmation stamps the confirming beacon's chainlength on the block.
        store.updateBlockEvaluationChainlength(block.getHash(), height);
        if (block.getBlockType() == BlockType.BLOCKTYPE_SLASHING) {
            // The live confirmation path records durable confirming-beacon
            // provenance for non-reward blocks (canonical confirmation reads it).
            TXReward confirmedTip = cacheBlockService.getMaxConfirmedReward(store);
            if (confirmedTip != null && confirmedTip.getBlockHash() != null) {
                store.updateBlockEvaluationConfirmedBatch(
                        List.of(block.getHash()), List.of(height),
                        List.of(confirmedTip.getBlockHash()));
            }
        }
    }

    /**
     * C5 acceptance: one offence, one applying container, across reorgs.
     *
     * <p>
     * Two containers carry the SAME evidence (pair written in opposite order).
     * The first confirmed one applies; the second is a no-op. Reverting the
     * no-op must NOT un-slash (the defect: every confirmed container was
     * revertible in full). Reverting the applying one while the other is still
     * confirmed promotes it; reverting that one too finally un-slashes.
     */
    @Test
    public void duplicateSlashingContainersApplyOnceAndAreNoops() throws Exception {
        try {
            List<Block> chain = buildConfirmedChain(7);
            PQKey validator = PQKey.createNew();
            store.saveStakeDeposit(new StakeRecord(validator.getPubKey(), StakeService.MIN_STAKE,
                    validator.getPubKeyHash()));
            stakeService.activateValidator(validator.getPubKey(), 0, store);

            net.bigtai.core.AttestationData a1 = signedAttestation(validator, "head-a");
            net.bigtai.core.AttestationData a2 = signedAttestation(validator, "head-b");
            Block first = slashingBlock(chain.get(1), a1, a2);
            Block second = slashingBlock(chain.get(1), a2, a1);
            assertNotEquals(first.getHash(), second.getHash(), "precondition: two distinct containers");
            Sha256Hash anchor = chain.get(1).getHash();

            confirmStored(first, 5);
            stakeService.applySlashingBlockDeferred(first, store, 5L, anchor);
            stakeService.applySlashingConfirmed(first, 5L / networkParameters.getSlotsPerEpoch(),
                    store, anchor, 5L);
            assertTrue(store.getStakeDeposit(validator.getPubKey()).isSlashed(), "first container applies");

            long dupBefore = ConsensusFixMetrics.duplicateSlashSkipped();
            confirmStored(second, 6);
            stakeService.applySlashingBlockDeferred(second, store, 6L, anchor);
            assertEquals(dupBefore + 1, ConsensusFixMetrics.duplicateSlashSkipped(),
                    "the second container of the same evidence is a deterministic no-op");
            stakeService.applySlashingConfirmed(second, 6L / networkParameters.getSlotsPerEpoch(),
                    store, anchor, 6L);
            assertTrue(store.getStakeDeposit(validator.getPubKey()).isSlashed(),
                    "a duplicate no-op must not un-slash the validator");
            String secondOutcome = new String(store.getPosState("slashout",
                    net.bigtai.core.Utils.HEX.encode(anchor.getBytes()) + "|" + second.getHash()),
                    StandardCharsets.UTF_8);
            assertTrue(secondOutcome.startsWith("noop"), secondOutcome);

            // A DIFFERENT offence against the already-slashed validator is also
            // a deterministic no-op on this branch.
            net.bigtai.core.AttestationData a3 = signedAttestation(validator, "head-c");
            Block otherOffence = slashingBlock(chain.get(1), a1, a3);
            confirmStored(otherOffence, 7);
            stakeService.applySlashingBlockDeferred(otherOffence, store, 7L, anchor);
            stakeService.applySlashingConfirmed(otherOffence,
                    7L / networkParameters.getSlotsPerEpoch(), store, anchor, 7L);
            assertTrue(store.getStakeDeposit(validator.getPubKey()).isSlashed(),
                    "a different offence after the slash must stay a no-op");
        } finally {
        }
    }

    /**
     * A different offence against a validator already slashed on this branch is
     * a deterministic no-op; corrections happen by replaying another branch,
     * never by undoing individual slash effects.
     */
    @Test
    public void aDifferentOffenceAgainstAnAlreadySlashedValidatorIsANoop() throws Exception {
        try {
            List<Block> chain = buildConfirmedChain(6);
            PQKey validator = PQKey.createNew();
            store.saveStakeDeposit(new StakeRecord(validator.getPubKey(), StakeService.MIN_STAKE,
                    validator.getPubKeyHash()));
            stakeService.activateValidator(validator.getPubKey(), 0, store);

            net.bigtai.core.AttestationData a1 = signedAttestation(validator, "head-a");
            net.bigtai.core.AttestationData a2 = signedAttestation(validator, "head-b");
            net.bigtai.core.AttestationData a3 = signedAttestation(validator, "head-c");
            Block first = slashingBlock(chain.get(1), a1, a2);
            Block different = slashingBlock(chain.get(1), a1, a3);
            Sha256Hash anchor = chain.get(1).getHash();

            confirmStored(first, 5);
            stakeService.applySlashingBlockDeferred(first, store, 5L, anchor);
            stakeService.applySlashingConfirmed(first, 5L / networkParameters.getSlotsPerEpoch(),
                    store, anchor, 5L);
            assertTrue(store.getStakeDeposit(validator.getPubKey()).isSlashed());

            confirmStored(different, 6);
            stakeService.applySlashingBlockDeferred(different, store, 6L, anchor);
            stakeService.applySlashingConfirmed(different,
                    6L / networkParameters.getSlotsPerEpoch(), store, anchor, 6L);
            assertTrue(store.getStakeDeposit(validator.getPubKey()).isSlashed());
            String outcome = new String(store.getPosState("slashout",
                    net.bigtai.core.Utils.HEX.encode(anchor.getBytes()) + "|" + different.getHash()),
                    StandardCharsets.UTF_8);
            assertTrue(outcome.startsWith("noop"), outcome);
        } finally {
        }
    }

    /**
     * The slash ledger used to write NOTHING for a live slash, because the
     * position came from a beacon-only expression ({@code -1} for a SLASHING
     * block). Gate A's EXIT check reads that ledger, so it always fell back to
     * its fail-closed branch. The dedicated gate fixes the ledger without
     * enabling the bond set / confirm-time application.
     */
    @Test
    public void slashLedgerRecordsTheRealPositionUnderItsOwnGate() throws Exception {
        List<Block> chain = buildConfirmedChain(2);
        Block parent = chain.get(1);
        long parentChainlength = store.getRewardChainLength(parent.getHash());
        assertTrue(parentChainlength > 0);

        PQKey recorded = PQKey.createNew();
        PQKey legacy = PQKey.createNew();
        for (PQKey k : List.of(recorded, legacy)) {
            store.saveStakeDeposit(new StakeRecord(k.getPubKey(), StakeService.MIN_STAKE, k.getPubKeyHash()));
            stakeService.activateValidator(k.getPubKey(), 0, store);
        }

        net.bigtai.core.AttestationData a1 = signedAttestation(recorded, "head-a");
        net.bigtai.core.AttestationData a2 = signedAttestation(recorded, "head-b");
        Block slash = slashingBlock(parent, a1, a2);
        confirmStored(slash, parentChainlength + 1);

        try {
            // Without the gate: no row (the historical defect).
            byte[] before = store.getPosState(StakeService.SLASH_LEDGER_SERVICE,
                    net.bigtai.core.Utils.HEX.encode(legacy.getPubKey()));
            assertNull(before, "precondition: no ledger row is written without the gate");

            stakeService.applySlashingBlock(slash, store);

            byte[] row = store.getPosState(StakeService.SLASH_LEDGER_SERVICE,
                    net.bigtai.core.Utils.HEX.encode(recorded.getPubKey()));
            assertNotNull(row, "the ledger must record a live slash once the gate is on");
            assertEquals(parentChainlength,
                    Long.parseLong(new String(row, StandardCharsets.UTF_8).trim()),
                    "the position is the slashing block's parent reward chainlength");
            assertTrue(StakeService.isSlashedAsOf(recorded.getPubKey(), parentChainlength + 10, store));
            assertFalse(StakeService.isSlashedAsOf(recorded.getPubKey(), parentChainlength - 1, store),
                    "a slash does not apply before its own position");
        } finally {
        }
    }

    /**
     * C5: the applying container must be the BEST one by {@code (chainlength,
     * blockHash)}, not merely the first one received. A node that saw the worse
     * container first takes over when the better one arrives.
     */
    @Test
    public void aBetterEvidenceContainerTakesOverTheWorseOneAlreadyApplied() throws Exception {
        try {
            List<Block> chain = buildConfirmedChain(9);
            PQKey validator = PQKey.createNew();
            store.saveStakeDeposit(new StakeRecord(validator.getPubKey(), StakeService.MIN_STAKE,
                    validator.getPubKeyHash()));
            stakeService.activateValidator(validator.getPubKey(), 0, store);

            net.bigtai.core.AttestationData a1 = signedAttestation(validator, "head-a");
            net.bigtai.core.AttestationData a2 = signedAttestation(validator, "head-b");
            Block better = slashingBlock(chain.get(1), a1, a2);
            Block worse = slashingBlock(chain.get(1), a2, a1);
            assertNotEquals(better.getHash(), worse.getHash());
            Sha256Hash anchor = chain.get(1).getHash();

            confirmStored(worse, 9);
            stakeService.applySlashingBlockDeferred(worse, store, 9L, anchor);
            stakeService.applySlashingConfirmed(worse, 9L / networkParameters.getSlotsPerEpoch(),
                    store, anchor, 9L);
            assertTrue(store.getStakeDeposit(validator.getPubKey()).isSlashed());

            confirmStored(better, 5);
            stakeService.applySlashingBlockDeferred(better, store, 5L, anchor);
            stakeService.applySlashingConfirmed(better, 5L / networkParameters.getSlotsPerEpoch(),
                    store, anchor, 5L);
            assertTrue(store.getStakeDeposit(validator.getPubKey()).isSlashed(),
                    "the validator stays slashed across the takeover");
            String betterOutcome = new String(store.getPosState("slashout",
                    net.bigtai.core.Utils.HEX.encode(anchor.getBytes()) + "|" + better.getHash()),
                    StandardCharsets.UTF_8);
            assertTrue(betterOutcome.startsWith("applied"), betterOutcome);
        } finally {
        }
    }

    private net.bigtai.core.AttestationData signedAttestation(PQKey key, String head) {
        long slots = networkParameters.getSlotsPerEpoch();
        net.bigtai.core.AttestationData a = new net.bigtai.core.AttestationData();
        a.setValidatorPubkey(key.getPubKey());
        a.setSlot(net.bigtai.core.AttestationData.assignedSlot(key.getPubKey(), 0, slots));
        a.setEpoch(0);
        a.setSourceEpoch(0);
        a.setTargetEpoch(0);
        a.setBeaconBlockHash(Sha256Hash.of(head.getBytes(StandardCharsets.UTF_8)));
        a.setSignature(key.sign(a.signingHash(networkParameters)).serialize());
        return a;
    }

    private Block slashingBlock(Block parent, net.bigtai.core.AttestationData first,
            net.bigtai.core.AttestationData second) throws Exception {
        Block block = Block.createBlock(networkParameters, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("attestation1", first);
        data.put("attestation2", second);
        tx.setData(net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(data));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    /**
     * Position regression: STAKE/SLASHING/EXIT blocks carry no RewardInfo, so
     * the state-transition epoch must be read from the PARENT's reward
     * chainlength. The F3 fix made {@code evaluationChainlength} do exactly
     * that for every non-beacon type; this test pins the corrected answer (the
     * old beacon-only expression returned -1 for these containers).
     */
    @Test
    public void stateTransitionUsesTheParentPositionOfANonBeaconBlock() throws Exception {
        List<Block> chain = buildConfirmedChain(3);
        PQKey validator = PQKey.createNew();
        Block parent = chain.get(2);
        Block stake = stakeBlock(parent, validator, StakeService.MIN_STAKE.longValue());

        long parentChainlength = store.getRewardChainLength(parent.getHash());
        assertTrue(parentChainlength > 0, "precondition: the parent beacon has a reward chainlength");
        assertEquals(parentChainlength, StakeService.evaluationChainlength(stake, store),
                "a non-beacon block is positioned by its parent beacon");
        assertEquals(parentChainlength, StakeService.chainPositionOf(stake, store),
                "the gate position is the parent beacon's reward chainlength");

    }

    /** A chain-shaped STAKE block carrying one bonded BIG output (no fee input). */
    private Block stakeBlock(Block parent, PQKey depositor, long amount) throws Exception {
        Block block = Block.createBlock(networkParameters, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_STAKE);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (java.io.DataOutputStream out = new java.io.DataOutputStream(bytes)) {
            byte[] pubkey = depositor.getPubKey();
            out.writeInt(pubkey.length);
            out.write(pubkey);
            byte[] creds = depositor.getPubKeyHash();
            out.writeInt(creds.length);
            out.write(creds);
            out.writeInt(0); // proofOfPossession length (absent in fixture)
            byte[] randaoCommitment = net.bigtai.server.service.RandaoService.proposerCommitment(depositor);
            out.writeInt(randaoCommitment == null ? 0 : randaoCommitment.length);
            if (randaoCommitment != null) {
                out.write(randaoCommitment);
            }
        }
        tx.setData(bytes.toByteArray());
        tx.addOutput(new net.bigtai.core.Coin(BigInteger.valueOf(amount),
                net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID), depositor);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private static boolean hasDeposit(List<StakeRecord> deposits, PQKey key) {
        for (StakeRecord d : deposits) {
            if (java.util.Arrays.equals(d.getPubkey(), key.getPubKey())) {
                return true;
            }
        }
        return false;
    }

    /**
     * C1 liveness escape, made observable: when the confirmed-stake filter would
     * leave NO validators, the unfiltered set is used and the fallback is counted.
     * A chain with no proposer does not recover; a quiet bypass does.
     */
    @Test
    public void confirmedStakeFilterFallsBackRatherThanEmptyingTheValidatorSet() throws Exception {
        try {
            PQKey only = PQKey.createNew();
            StakeRecord pending = new StakeRecord(only.getPubKey(), StakeService.MIN_STAKE,
                    only.getPubKeyHash());
            pending.setBlockHash(Sha256Hash.of("pending-stake-block".getBytes()));
            pending.setTxHash(Sha256Hash.of("pending-stake-tx".getBytes()));
            pending.setActivatedEpoch(0);
            store.saveStakeDeposit(pending);

            long before = ConsensusFixMetrics.confirmedStakeFallback();
            List<StakeRecord> active = store.getActiveStakeDeposits(0);

            assertTrue(hasDeposit(active, only),
                    "liveness: the unfiltered set is used when filtering would empty the validator set");
            assertEquals(before + 1, ConsensusFixMetrics.confirmedStakeFallback(),
                    "the fallback must be counted, so a live mesh can see it happening");
        } finally {
        }
    }

    /**
     * C1 (2026-12-03 review): a beacon signed by a staker who is NOT the
     * elected proposer, for a slot that does not advance the chain, must be
     * INVALID — not deferred. The old order ran the "authentic under some local
     * deposit" fallback first, so the beacon was deferred and (worse) received
     * a reward-chain row that made it a fork-choice head.
     */
    @Test
    public void aNonElectedSignerOnAReusedSlotFailsInsteadOfDeferring() throws Exception {
        List<PQKey> validators = activateValidators(4);
        long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
        List<Block> chain = buildConfirmedChain((int) (2 * slotsPerEpoch + 2));
        Block trunk = chain.get(chain.size() - 1);
        store.savePosState("randao", RandaoService.FINALIZED_SELECTION_EPOCH_KEY,
                "1".getBytes(StandardCharsets.UTF_8));

        long parentSlot = net.bigtai.core.SlotDataCodec.of(trunk).getSlot();
        long slot = parentSlot + 1; // a legal future slot, but the parent slot is reused below
        List<StakeRecord> snapshot = SlotService.getValidatorSnapshot(0, store);
        long electedIdx = SlotService.selectProposerForSlot(parentSlot + 1, snapshot,
                RandaoService.seedForAncestry(trunk, slot, slotsPerEpoch, store));
        PQKey elected = keyFor(validators, snapshot.get((int) electedIdx));
        PQKey nonElected = null;
        for (PQKey k : validators) {
            if (!java.util.Arrays.equals(k.getPubKey(), elected.getPubKey())) {
                nonElected = k;
                break;
            }
        }
        assertNotNull(nonElected, "precondition: a second active validator exists");

        // Reuse the parent's slot: the slot sequence is a chain fact and must
        // reject this beacon before any proposer-authenticity deferral.
        Block bad = beaconWithSlotData(trunk, parentSlot, nonElected);

        ServiceBaseCheck checker = new ServiceBaseCheck(serverConfiguration, networkParameters,
                cacheBlockService, jsonmapper);
        assertEquals(net.bigtai.server.data.SolidityState.State.Invalid,
                checker.checkSolidity(bad, false, store).getState(),
                "C1: a non-elected signer that does not advance the slot must FAIL, not defer");
    }

    /**
     * C1 (2026-12-03 review): a genuinely future slot from a non-elected signer
     * may still be deferred while the election converges, but it must NEVER get
     * a reward-chain row. The row is what GHOST walks, so without this guard one
     * staker can become the head on every honest tip.
     */
    @Test
    public void aDeferredNonElectedBeaconGetsNoRewardRowAndIsNotAHead() throws Exception {
        List<PQKey> validators = activateValidators(4);
        long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
        List<Block> chain = buildConfirmedChain((int) (2 * slotsPerEpoch + 2));
        Block trunk = chain.get(chain.size() - 1);
        store.savePosState("randao", RandaoService.FINALIZED_SELECTION_EPOCH_KEY,
                "1".getBytes(StandardCharsets.UTF_8));

        long slot = 2 * slotsPerEpoch + 5;
        List<StakeRecord> snapshot = SlotService.getValidatorSnapshot(0, store);
        long electedIdx = SlotService.selectProposerForSlot(slot, snapshot,
                RandaoService.seedForAncestry(trunk, slot, slotsPerEpoch, store));
        PQKey elected = keyFor(validators, snapshot.get((int) electedIdx));
        PQKey nonElected = null;
        for (PQKey k : validators) {
            if (!java.util.Arrays.equals(k.getPubKey(), elected.getPubKey())) {
                nonElected = k;
                break;
            }
        }
        assertNotNull(nonElected, "precondition: a second active validator exists");

        Block spam = beaconWithSlotData(trunk, slot, nonElected);
        store.put(spam);

        ServiceBaseCheck checker = new ServiceBaseCheck(serverConfiguration, networkParameters,
                cacheBlockService, jsonmapper);
        // This fixture has no embedded finality yet, so the bootstrap window is
        // open and ANY active signer authenticates: checkSolidity legitimately
        // returns Success. The C1 property under test is the deferred
        // "proposer not proven" state, so pin the suppression directly.
        net.bigtai.server.data.SolidityState unproven =
                net.bigtai.server.data.SolidityState.fromUnprovenProposer(trunk.getHash());
        assertFalse(unproven.isBeaconProposerProven());
        checker.solidifyBlock(spam, unproven, false, store);
        assertTrue(store.getRewardChainLength(spam.getHash()) < 0,
                "C1: a beacon whose proposer is not proven must not get a reward-chain row");
        assertFalse(store.getRewardChainChildren(trunk.getHash()).contains(spam.getHash()),
                "C1: the spam beacon must not be a GHOST child of the confirmed tip");
        assertEquals(trunk.getHash(), ghostService.executeGhost(trunk.getHash(), store),
                "C1: GHOST must stay on the confirmed tip, not the spam beacon");
    }

    /**
     * C2 (2026-12-03 review): height is {@code max(parent, parentBranch)+1} and
     * non-negative. A negative or wildly high height used to be accepted and
     * stalled every later beacon.
     */
    @Test
    public void aBeaconWithANegativeOrHugeHeightIsInvalid() throws Exception {
        List<PQKey> validators = activateValidators(3);
        List<Block> chain = buildConfirmedChain(3);
        Block trunk = chain.get(chain.size() - 1);
        long slot = (System.currentTimeMillis() - 1532896109000L) / SlotService.SLOT_DURATION_MS;

        ServiceBaseCheck checker = new ServiceBaseCheck(serverConfiguration, networkParameters,
                cacheBlockService, jsonmapper);

        Block negative = beaconWithSlotData(trunk, slot, validators.get(0));
        negative.setHeight(-5);
        negative.invalidateTransactionHashes();
        assertEquals(net.bigtai.server.data.SolidityState.State.Invalid,
                checker.checkSolidity(negative, false, store).getState(),
                "C2: a negative height is invalid");

        Block huge = beaconWithSlotData(trunk, slot, validators.get(0));
        huge.setHeight(trunk.getHeight() + 1000);
        huge.invalidateTransactionHashes();
        assertEquals(net.bigtai.server.data.SolidityState.State.Invalid,
                checker.checkSolidity(huge, false, store).getState(),
                "C2: parent + 1000 is invalid");
    }
}
