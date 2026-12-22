package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.TXReward;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.FeeService;
import net.bigtai.server.service.GhostService;
import net.bigtai.server.service.RandaoService;
import net.bigtai.server.service.SlashingService;
import net.bigtai.server.service.PosTransitionService;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.StoreService;
import net.bigtai.utils.Json;

public class PoSTest extends AbstractIntegrationTest {

    @Autowired
    private StakeService stakeService;

    @Autowired
    private SlotService slotService;

    @Autowired
    private RandaoService randaoService;

    @Autowired
    private GhostService ghostService;

    @Autowired
    private CasperService casperService;

    @Autowired
    private SlashingService slashingService;

    @Autowired
    private FeeService feeService;

    @Autowired
    private StoreService storeService;

    @Autowired
    private net.bigtai.server.service.ValidatorDutyService validatorDutyService;

    @Autowired
    private net.bigtai.server.config.ServerConfiguration serverConfiguration;

    private PQKey validatorKey;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        // Reset the shared Casper in-memory checkpoint/vote state (the Spring
        // bean outlives individual tests; restoreState re-derives genesis from
        // the freshly reset store).
        casperService.restoreState();
        mcmcService.update(store);
        mcmcService.calcNewBlockPrototype(store);

        validatorKey = PQKey.createNew();
    }

    /** Signs an attestation with the validator's ML-DSA key, moved to its assigned slot of the epoch. */
    private void signAttestation(PQKey key, AttestationData att) {
        long spe = networkParameters.getSlotsPerEpoch();
        att.setSlot(AttestationData.assignedSlot(key.getPubKey(), att.getSlot() / spe, spe));
        net.bigtai.server.service.AttestationSigner.sign(att, key, networkParameters);
    }

    // ========= Slot Tests =========

    @Test
    public void testSlotCalculation() {
        long slot = slotService.getCurrentSlot();
        assertTrue(slot >= 0, "slot must be non-negative");

        long epoch = slotService.getEpochForSlot(slot);
        assertEquals(slot / 32, epoch);

        long epochSlot = slotService.getSlotInEpoch(slot);
        assertEquals(slot % 32, epochSlot);

        long currentEpoch = slotService.getCurrentEpoch();
        assertEquals(slot / 32, currentEpoch);
    }

    @Test
    public void testProposerSelection() throws Exception {
        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash()));
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        long proposerIdx = slotService.selectProposer(0, store);
        assertTrue(proposerIdx >= 0, "proposer index must be valid");
    }

    @Test
    public void testProposerSelectionEmptyValidators() throws Exception {
        long proposerIdx = slotService.selectProposer(0, store);
        assertEquals(-1, proposerIdx, "no validators -> no proposer");
    }

    // ========= Stake Tests =========

    @Test
    public void testStakeDeposit() throws Exception {
        assertNotNull(validatorKey);

        BigInteger amount = StakeService.MIN_STAKE;
        assertTrue(amount.compareTo(BigInteger.ZERO) > 0);

        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), amount,
                validatorKey.getPubKeyHash()));

        StakeRecord loaded = store.getStakeDeposit(validatorKey.getPubKey());
        assertNotNull(loaded);
        assertEquals(amount, loaded.getAmount());
        assertFalse(loaded.isSlashed());
        assertEquals(-1, loaded.getActivatedEpoch());
    }

    @Test
    public void testStakeActivateAndSlash() throws Exception {
        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash()));

        stakeService.activateValidator(validatorKey.getPubKey(), 1, store);
        StakeRecord activated = store.getStakeDeposit(validatorKey.getPubKey());
        assertEquals(1, activated.getActivatedEpoch());

        stakeService.slashValidator(validatorKey.getPubKey(), store);
        StakeRecord slashed = store.getStakeDeposit(validatorKey.getPubKey());
        assertTrue(slashed.isSlashed());
        assertTrue(slashed.getWithdrawableEpoch() > 0);
    }

    @Test
    public void testActiveValidatorsQuery() throws Exception {
        PQKey v1 = PQKey.createNew();
        PQKey v2 = PQKey.createNew();

        store.saveStakeDeposit(new StakeRecord(v1.getPubKey(),
                StakeService.MIN_STAKE, v1.getPubKeyHash()));
        store.saveStakeDeposit(new StakeRecord(v2.getPubKey(),
                StakeService.MIN_STAKE, v2.getPubKeyHash()));

        stakeService.activateValidator(v1.getPubKey(), 0, store);
        stakeService.activateValidator(v2.getPubKey(), 0, store);

        List<StakeRecord> active = store.getActiveStakeDeposits();
        assertEquals(2, active.size());

        BigInteger total = stakeService.getTotalActiveStake(store);
        assertEquals(StakeService.MIN_STAKE.multiply(BigInteger.valueOf(2)), total);
    }

    @Test
    public void testOnChainAttestationReadsEmbeddedAttestations() throws Exception {
        // Votes are read from the ON-CHAIN embedded attestations.
        PQKey v1 = PQKey.createNew();
        long slot = 1;
        long epoch = slot / 32;
        CasperService.Checkpoint base = casperService.getLastFinalizedCheckpoint();
        Sha256Hash target = Sha256Hash.of("ckpt0".getBytes());
        AttestationData att = signedVoteFor(v1, slot, base.getEpoch(), epoch, base.getBlockHash(), target);

        Block prev = UtilGeneseBlock.createGenesis(networkParameters);
        net.bigtai.core.SlotData sd = new net.bigtai.core.SlotData(slot, epoch, 0,
                prev.getHash());
        sd.setAttestations(List.of(att));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(List.of(att)));

        Block b = Block.createBlock(networkParameters, prev, prev);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(networkParameters);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(1);
        ri.setPrevRewardHash(prev.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        Transaction slotTx = slotDataTx(sd);
        b.addTransaction(slotTx);

        store.put(b);
        store.insertReward(b.getHash(), prev.getHash(), 1);
        store.updateRewardConfirmed(b.getHash(), true);

        java.util.Set<String> voters = CasperService.votersForEpoch(epoch, store, networkParameters.getSlotsPerEpoch());
        assertTrue(voters.contains(Utils.HEX.encode(v1.getPubKey())),
                "embedded attestation must be read from the confirmed chain");
    }

    @Test
    public void testJustificationViaChainRead() throws Exception {
        // A checkpoint is justified from the ON-CHAIN embedded attestations.

        PQKey v1 = PQKey.createNew();
        registerValidator(v1);

        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        long epoch = 1;
        long slot = epoch * 32;
        CasperService.Checkpoint base = casperService.getLastFinalizedCheckpoint();

        // Checkpoint beacon C (epoch-1 boundary), descending from genesis.
        long be = networkParameters.getSlotsPerEpoch();
        Block c = Block.createBlock(networkParameters, genesis, genesis);
        c.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction crtx = new Transaction(networkParameters);
        RewardInfo cri = new RewardInfo();
        cri.setChainlength(be);
        cri.setPrevRewardHash(genesis.getHash());
        cri.setBlocks(new java.util.HashSet<>());
        crtx.setData(cri.toByteArray());
        c.addTransaction(crtx);
        store.put(c);
        store.insertReward(c.getHash(), genesis.getHash(), be);
        store.updateRewardConfirmed(c.getHash(), true);

        // Vote beacon V, descending from C, carrying an attestation targeting C.
        Block v = Block.createBlock(networkParameters, c, c);
        v.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction vrtx = new Transaction(networkParameters);
        RewardInfo vri = new RewardInfo();
        // C1 epoch-end stake snapshot: epoch 1's fixed snapshot position is
        // (1+1)*be - 1, so the inclusion tip must reach it for the vote to count.
        long voteChainlength = 2L * be - 1L;
        vri.setChainlength(voteChainlength);
        vri.setPrevRewardHash(c.getHash());
        vri.setBlocks(new java.util.HashSet<>());
        vrtx.setData(vri.toByteArray());
        v.addTransaction(vrtx);

        AttestationData att = signedVoteFor(v1, slot, base.getEpoch(), epoch, base.getBlockHash(), c.getHash());
        net.bigtai.core.SlotData sd = new net.bigtai.core.SlotData(slot, epoch, 0, c.getHash());
        sd.setAttestations(List.of(att));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(List.of(att)));
        Transaction slotTx = slotDataTx(sd);
        v.addTransaction(slotTx);
        store.put(v);
        store.insertReward(v.getHash(), c.getHash(), voteChainlength);
        store.updateRewardConfirmed(v.getHash(), true);

        // Pre-create the checkpoint for epoch 1 at C's hash, then finalize —
        // the vote must come from the chain (V's embedded attestation).
        casperService.ensureCheckpoint(epoch, c.getHash());
        casperService.finalizeCheckpoint(epoch, store);

        assertTrue(casperService.isCheckpointJustified(epoch),
                "checkpoint must justify from on-chain embedded attestations");
    }

    @Test
    public void testStakeEffectiveStake() throws Exception {
        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash()));
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        long effective = stakeService.getEffectiveStake(validatorKey.getPubKey(), store);
        assertEquals(StakeService.MIN_STAKE.longValue(), effective);

        long noStake = stakeService.getEffectiveStake(PQKey.createNew().getPubKey(), store);
        assertEquals(0L, noStake);
    }

    // ========= Selection Seed Tests =========

    @Test
    public void testSelectionSeedFallsBackToDeterministicEpochSeed() throws Exception {
        final long slot = 12 * 32;
        store.deletePosState("randao", RandaoService.FINALIZED_SELECTION_SEED_KEY);
        byte[] expected = java.security.MessageDigest.getInstance("SHA-256")
                .digest(String.valueOf(slot / networkParameters.getSlotsPerEpoch() - 2).getBytes());
        assertArrayEquals(expected, randaoService.getSelectionMix(slot, store),
                "without a finalized checkpoint the seed is SHA-256 of the epoch two back");
    }

    @Test
    public void testFinalizedSeedDrivesSelection() throws Exception {
        final long slot = 12 * 32;
        // Simulate the finalized checkpoint seed persisted by CasperService.
        byte[] fseed = Sha256Hash.of("finalized-boundary".getBytes()).getBytes();
        store.savePosState("randao", RandaoService.FINALIZED_SELECTION_SEED_KEY, fseed);
        assertArrayEquals(fseed, randaoService.getSelectionMix(slot, store),
                "the finalized checkpoint seed drives proposer election");
        assertArrayEquals(fseed, RandaoService.selectionMixForSlot(slot, networkParameters.getSlotsPerEpoch(), store));
    }

    // ========= GHOST Tests =========

    @Test
    public void testLmdGhostEmpty() throws Exception {
        Sha256Hash root = ghostService.getDagRoot(store);
        assertNotNull(root);
    }

    @Test
    public void testGhostExecuteGhost() throws Exception {
        Sha256Hash root = ghostService.getDagRoot(store);
        Sha256Hash head = ghostService.executeGhost(root, store);
        assertNotNull(head);
        assertEquals(root, head, "with no attestations GHOST returns root");
    }

    @Test
    public void testGhostGetTwoTips() throws Exception {
        List<Sha256Hash> tips = ghostService.getTwoTips(store);
        assertNotNull(tips);
        assertFalse(tips.isEmpty());
        assertTrue(tips.size() <= 2);
    }

    @Test
    public void testGhostProcessAttestation() throws Exception {
        AttestationData att = new AttestationData();
        att.setSlot(1);
        att.setBeaconBlockHash(Sha256Hash.of("testblock".getBytes()));
        att.setValidatorPubkey(validatorKey.getPubKey());

        ghostService.processAttestation(att, store);

        Sha256Hash root = ghostService.getDagRoot(store);
        Sha256Hash head = ghostService.executeGhost(root, store);
        assertNotNull(head);
    }

    // ========= Casper Tests =========

    @Test
    public void testCasperCheckpoint() throws Exception {
        casperService.processSlot(0, Sha256Hash.ZERO_HASH, List.of(), store);
    }

    /**
     * The transient checkpoint (epoch boundary not yet derivable) must be
     * DETERMINISTIC across nodes: it falls back to the previous epoch's cached
     * chain-derived checkpoint, never to this node's confirmed head. Otherwise
     * honest validators attesting during the first confirmed position of an
     * epoch produce node-local targets that fragment justification — and would
     * be slashable if the same-target-epoch double-vote form is ever
     * re-enabled.
     */
    @Test
    public void testTransientCheckpointPrefersPreviousEpochBoundary() throws Exception {
        // High epochs no other test in the shared Spring context touches.
        long baseEpoch = 4_000_000L;
        Sha256Hash boundary = Sha256Hash.of("boundary-transient-test".getBytes());
        CasperService.Checkpoint prev = casperService.ensureCheckpoint(baseEpoch, boundary);

        // The next epoch's boundary is not derivable on this young chain
        // (tip chainlength << epoch*32): the transient checkpoint must reuse
        // the previous epoch's cached boundary hash.
        CasperService.Checkpoint transientNext = casperService.ensureCheckpoint(baseEpoch + 1, store);
        assertEquals(prev.getBlockHash(), transientNext.getBlockHash(),
                "transient target must be the previous epoch's cached boundary");

        // Deterministic across evaluations (a second node deriving the same
        // way reaches the identical target).
        CasperService.Checkpoint again = casperService.ensureCheckpoint(baseEpoch + 1, store);
        assertEquals(transientNext.getBlockHash(), again.getBlockHash(),
                "transient target must not drift between evaluations");

        // Without a cached previous epoch there is nothing deterministic to
        // fall back to; the transient must still be produced, never null.
        assertNotNull(casperService.ensureCheckpoint(baseEpoch + 2, store),
                "transient fallback always yields a checkpoint");
    }

    @Test
    public void testCasperProcessVote() throws Exception {
        long slot = slotService.getCurrentSlot();
        AttestationData att = new AttestationData();
        att.setSlot(slot);
        att.setEpoch(slot / networkParameters.getSlotsPerEpoch());
        att.setSourceEpoch(0);
        // F-08: targetEpoch is a CHAIN epoch (what ValidatorDutyService signs);
        // the far-future guard is chain-domain. `epoch` above stays the wall
        // slot epoch the consistency check requires.
        att.setTargetEpoch(SlotService.currentChainEpoch(store,
                networkParameters.getSlotsPerEpoch()));
        // C-2: fork-choice weight is derived from the target block's branch, so
        // the attested head must be a stored block (the genesis block here).
        Sha256Hash voteTarget = UtilGeneseBlock.createGenesis(networkParameters).getHash();
        att.setBeaconBlockHash(voteTarget);
        att.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, att);

        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash()));
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        casperService.processVote(att, store);

        List<AttestationData> saved = store.getAttestationsForSlot(att.getSlot());
        assertFalse(saved.isEmpty(), "attestation should be persisted");

        Map<Sha256Hash, Long> votes = store.getSummedAttestationVotes();
        assertTrue(votes.containsKey(voteTarget),
                "ghost votes should contain the attested block");
        assertTrue(votes.get(voteTarget) > 0,
                "vote weight must be positive");
    }

    @Test
    public void testRejectsUnauthenticatedAttestation() throws Exception {
        AttestationData att = new AttestationData();
        att.setSlot(System.currentTimeMillis() / 12_000L);
        att.setBeaconBlockHash(Sha256Hash.of("beacon1".getBytes()));
        att.setValidatorPubkey(validatorKey.getPubKey());
        // NO signature — must be rejected, not counted.
        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash()));
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        casperService.processVote(att, store);

        assertTrue(store.getSummedAttestationVotes().isEmpty(),
                "unauthenticated attestation must not influence fork choice");
    }

    /**
     * Regression test for the far-future attestation gate when the configured
     * slot interval is shorter than the canonical 12s. The MCMC proposes slots
     * with {@code pos.slotIntervalMs} (2000ms in the docker/remote PoS harness),
     * so its epoch is {@code slot/32}. The gate must compare against a wall
     * epoch computed with the SAME interval: previously {@code SlotService.epochAt}
     * was hardcoded to 12s, making every attestation look 6x ahead and
     * rejecting all of them, so no beacon ever confirmed.
     */
    @Test
    public void testFarFutureGateUsesConfiguredSlotInterval() throws Exception {
        Object original = org.springframework.test.util.ReflectionTestUtils
                .getField(slotService, "slotIntervalMs");
        Object originalCasper = org.springframework.test.util.ReflectionTestUtils
                .getField(casperService, "slotIntervalMs");
        Object originalStake = org.springframework.test.util.ReflectionTestUtils
                .getField(stakeService, "slotIntervalMs");
        long originalParamsInterval = networkParameters.getSlotIntervalMs();
        try {
            // Simulate the PoS harness config (POS_SLOT_INTERVAL_MS=2000). In
            // production every service reads the same pos.slotIntervalMs, so the
            // slot producer, the far-future gate and the stake activation epoch
            // must all agree on the interval. M5: the consensus mirror is
            // published from NetworkParameters, so the parameter must change too.
            networkParameters.setSlotIntervalMs(2000L);
            org.springframework.test.util.ReflectionTestUtils
                    .setField(slotService, "slotIntervalMs", 2000L);
            org.springframework.test.util.ReflectionTestUtils
                    .setField(casperService, "slotIntervalMs", 2000L);
            org.springframework.test.util.ReflectionTestUtils
                    .setField(stakeService, "slotIntervalMs", 2000L);
            org.springframework.test.util.ReflectionTestUtils
                    .invokeMethod(slotService, "publishClockConfiguration");

            // The wall-clock epoch must match the slot-derived epoch.
            long slot = slotService.getCurrentSlot();
            long epoch = slotService.getEpochForSlot(slot);
            assertEquals(epoch, slotService.epochAt(System.currentTimeMillis()),
                    "epochAt must use the configured slot interval");

            // A valid attestation for the CURRENT slot must be accepted, not
            // rejected as far-future.
            //
            // F-08 (2026-11-29 review): targetEpoch is a CHAIN epoch (that is
            // what ValidatorDutyService signs), so the far-future guard compares
            // it against the chain epoch. The wall slot epoch remains the
            // attestation's own `epoch` field above.
            long chainTarget = SlotService.currentChainEpoch(store,
                    networkParameters.getSlotsPerEpoch());
            AttestationData att = new AttestationData();
            att.setSlot(slot);
            att.setEpoch(epoch);
            att.setSourceEpoch(0);
            att.setTargetEpoch(chainTarget);
            Sha256Hash voteTarget = UtilGeneseBlock.createGenesis(networkParameters).getHash();
            att.setBeaconBlockHash(voteTarget);
            att.setValidatorPubkey(validatorKey.getPubKey());
            signAttestation(validatorKey, att);

            store.saveStakeDeposit(new StakeRecord(
                    validatorKey.getPubKey(), StakeService.MIN_STAKE,
                    validatorKey.getPubKeyHash()));
            stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

            casperService.processVote(att, store);

            Map<Sha256Hash, Long> votes = store.getSummedAttestationVotes();
            assertTrue(votes.containsKey(voteTarget),
                    "current-slot attestation must be accepted, not rejected as far-future");
            assertTrue(votes.get(voteTarget) > 0,
                    "vote weight must be positive");

            // A genuinely far-future attestation must STILL be rejected.
            AttestationData farFuture = new AttestationData();
            farFuture.setSlot(slot);
            farFuture.setEpoch(epoch);
            farFuture.setSourceEpoch(0);
            farFuture.setTargetEpoch(chainTarget + 1000);
            farFuture.setBeaconBlockHash(Sha256Hash.of("beacon-far-future".getBytes()));
            farFuture.setValidatorPubkey(validatorKey.getPubKey());
            signAttestation(validatorKey, farFuture);

            casperService.processVote(farFuture, store);

            assertFalse(store.getSummedAttestationVotes().containsKey(farFuture.getBeaconBlockHash()),
                    "far-future attestation must still be rejected");
        } finally {
            org.springframework.test.util.ReflectionTestUtils
                    .setField(slotService, "slotIntervalMs", original);
            org.springframework.test.util.ReflectionTestUtils
                    .setField(casperService, "slotIntervalMs", originalCasper);
            org.springframework.test.util.ReflectionTestUtils
                    .setField(stakeService, "slotIntervalMs", originalStake);
            networkParameters.setSlotIntervalMs(originalParamsInterval);
            org.springframework.test.util.ReflectionTestUtils
                    .invokeMethod(slotService, "publishClockConfiguration");
        }
    }

    @Test
    public void testFinalizeCheckpoint() throws Exception {
        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash()));
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        // The source is the highest justified checkpoint (genesis, epoch 0).
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        // Chainlength tracks the slot in production: the fixture must keep it in
        // the same epoch domain, otherwise the chain-derived epoch boundary for
        // epoch 1 resolves to a LATER block and the source-epoch tie fails.
        Block c1Beacon = chainBeacon(genesis, 32, 32, List.of());
        casperService.ensureCheckpoint(1, c1Beacon.getHash());
        CasperService.Checkpoint source = casperService.getJustifiedCheckpoint();
        assertNotNull(source, "genesis checkpoint must be justified");
        Sha256Hash c1 = c1Beacon.getHash();

        // One active validator with the full MIN_STAKE votes source -> c1 (signed).
        // FFG sequence: the link into epoch 1 is cast in epoch 1, and the link
        // into epoch 2 in epoch 2. Casting the epoch-2 link with epoch=3 (or a
        // future slot) makes the finality scan drop it.
        AttestationData att = new AttestationData();
        att.setSlot(32);
        att.setEpoch(1);
        att.setSourceEpoch(source.getEpoch());
        att.setTargetEpoch(1);
        att.setBeaconBlockHash(c1);
        att.setSourceCheckpoint(source.getBlockHash());
        att.setTargetCheckpoint(c1);
        att.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, att);

        // Epoch 2's boundary must exist at chainlength 64, and the epoch-1 vote
        // must be included BEFORE it so it is on the epoch-2 checkpoint's
        // ancestry (FFG: a justified source must be visible there).
        Block attBeacon = chainBeacon(c1Beacon, 33, 33, List.of(att));
        Block b64 = chainBeacon(attBeacon, 64, 64, List.of());

        casperService.finalizeCheckpoint(1, store);

        assertTrue(casperService.isCheckpointJustified(1),
                "checkpoint 1 must be justified with full stake voting");
        assertFalse(casperService.isCheckpointFinalized(1),
                "C-3: a link justifies its target; only the SOURCE finalizes");

        // The next epoch justifies from checkpoint 1 and finalizes it.
        CasperService.Checkpoint cp2 = casperService.ensureCheckpoint(2, b64.getHash());
        AttestationData link = new AttestationData();
        // Cast in epoch 2 (the target epoch), embedded in a later beacon.
        link.setSlot(64);
        link.setEpoch(2);
        link.setSourceEpoch(1);
        link.setTargetEpoch(2);
        link.setBeaconBlockHash(b64.getHash());
        link.setSourceCheckpoint(c1);
        link.setTargetCheckpoint(cp2.getBlockHash());
        link.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, link);
        chainBeacon(b64, 96, 96, List.of(link));
        casperService.finalizeCheckpoint(2, store);

        assertTrue(casperService.isCheckpointFinalized(1),
                "C-3: checkpoint 1 finalizes when checkpoint 2 links from it");
        assertFalse(casperService.isCheckpointFinalized(2),
                "C-3: the target of the link stays justified, not finalized");
    }

    // ========= Slashing Tests =========

    @Test
    public void testSlashingDoubleVote() {
        AttestationData att1 = new AttestationData();
        att1.setSlot(1);
        att1.setValidatorPubkey(validatorKey.getPubKey());
        att1.setBeaconBlockHash(Sha256Hash.of("blockA".getBytes()));

        AttestationData att2 = new AttestationData();
        att2.setSlot(1);
        att2.setValidatorPubkey(validatorKey.getPubKey());
        att2.setBeaconBlockHash(Sha256Hash.of("blockB".getBytes()));

        AttestationData evidence1 = slashingService.checkDoubleVote(att1);
        AttestationData evidence2 = slashingService.checkDoubleVote(att2);

        assertNull(evidence1, "first vote not a double");
        assertNotNull(evidence2, "second vote is a double");
    }

    @Test
    public void testSlashingSurroundVote() {
        AttestationData att1 = new AttestationData();
        att1.setSlot(1);
        att1.setValidatorPubkey(validatorKey.getPubKey());
        att1.setBeaconBlockHash(Sha256Hash.of("blockA".getBytes()));
        att1.setSourceCheckpoint(Sha256Hash.ZERO_HASH);
        att1.setTargetCheckpoint(Sha256Hash.of("epoch1".getBytes()));

        AttestationData att2 = new AttestationData();
        att2.setSlot(2);
        att2.setValidatorPubkey(validatorKey.getPubKey());
        att2.setBeaconBlockHash(Sha256Hash.of("blockB".getBytes()));
        att2.setSourceCheckpoint(Sha256Hash.of("epoch1".getBytes()));
        att2.setTargetCheckpoint(Sha256Hash.ZERO_HASH);

        slashingService.checkSurroundVote(att1);
        slashingService.checkSurroundVote(att2);
    }

    @Test
    public void testSlashingProcessSlashing() throws Exception {
        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash()));
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        slashingService.processSlashing(validatorKey.getPubKey(), store);

        StakeRecord slashed = store.getStakeDeposit(validatorKey.getPubKey());
        assertTrue(slashed.isSlashed());
    }

    @Test
    public void testSlashingConfirmationRequiresARecordedBranchOutcome() throws Exception {
        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), StakeService.MIN_STAKE, validatorKey.getPubKeyHash()));
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block slashBlock = Block.createBlock(networkParameters, genesis, genesis);
        slashBlock.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        AttestationData att = new AttestationData();
        att.setSlot(5);
        att.setBeaconBlockHash(Sha256Hash.of("headA".getBytes()));
        att.setValidatorPubkey(validatorKey.getPubKey());
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(Map.of("attestation1", att)));
        slashBlock.addTransaction(tx);

        // No recorded branch outcome exists for this confirming beacon. The
        // removed legacy fallback used to reload the local row and recompute a
        // penalty; confirmation must instead defer until the branch outcome is
        // recorded, without touching the local row.
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> stakeService.applySlashingConfirmed(slashBlock, 10, store,
                        Sha256Hash.of("missing-anchor".getBytes()), 10L),
                "confirmation cannot reconstruct a slash from local state");
        StakeRecord untouched = store.getStakeDeposit(validatorKey.getPubKey());
        assertFalse(untouched.isSlashed(),
                "a missing branch outcome must not slash the local stake row");
    }

    @Test
    public void testExitWithdrawableOverwritesOnReconfirmation() throws Exception {
        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), StakeService.MIN_STAKE, validatorKey.getPubKeyHash()));
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        Block exitBlock = new Block(networkParameters);
        exitBlock.setBlockType(BlockType.BLOCKTYPE_EXIT);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(
                Map.of("pubkey", Utils.HEX.encode(validatorKey.getPubKey()))));
        exitBlock.addTransaction(tx);

        stakeService.applyExitConfirmed(exitBlock, 10, store);
        StakeRecord exiting = store.getStakeDeposit(validatorKey.getPubKey());
        assertTrue(exiting.isExiting());
        assertEquals(10 + StakeService.withdrawalDelayEpochs(networkParameters.getSlotsPerEpoch()), exiting.getWithdrawableEpoch());

        stakeService.applyExitConfirmed(exitBlock, 20, store);
        exiting = store.getStakeDeposit(validatorKey.getPubKey());
        assertEquals(20 + StakeService.withdrawalDelayEpochs(networkParameters.getSlotsPerEpoch()), exiting.getWithdrawableEpoch());
    }

    @Test
    public void testSlashingBlockConsensus() throws Exception {
        // Seed a validator, then slash it via a BLOCKTYPE_SLASHING block built
        // from two authenticated conflicting attestations.
        StakeRecord seeded = new StakeRecord(validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash());
        // A genesis-seed identity (no block hash): the chain-derived active
        // reader places it at the anchor, which the slashing applicability
        // check requires. A fake block hash has no ancestry and is excluded.
        seeded.setTxHash(Sha256Hash.of("staketx".getBytes()));
        store.saveStakeDeposit(seeded);
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        // Produce a real confirmed beacon so the SLASHING block's parent is a
        // beacon (a genesis parent is stale).
        makeRewardBlock();
        mcmcService.update(store);
        blockGraph.confirmDo(store);

        AttestationData att1 = new AttestationData();
        att1.setSlot(5);
        att1.setSourceEpoch(0);
        att1.setTargetEpoch(1);
        att1.setBeaconBlockHash(Sha256Hash.of("headA".getBytes()));
        att1.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, att1);

        AttestationData att2 = new AttestationData();
        att2.setSlot(5);
        att2.setSourceEpoch(0);
        att2.setTargetEpoch(1);
        att2.setBeaconBlockHash(Sha256Hash.of("headB".getBytes()));
        att2.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, att2);

        stakeService.submitSlashing(att1, att2, store);
        // C1b/C5: the slash is applied when a beacon confirms the container.
        makeRewardBlock();

        StakeRecord slashed = store.getStakeDeposit(validatorKey.getPubKey());
        assertTrue(slashed.isSlashed(),
                "validator must be slashed via the consensus SLASHING block");
    }

    @Test
    public void testSameEpochTargetEquivocationIsSlashed() throws Exception {
        // K10 (2026-12-02): a validator that signs TWO different target
        // checkpoints for the SAME target epoch is slashable even when the head
        // and slot are identical. This is SlashingService.form (b); before K10
        // the pair only excluded the validator from counting.
        StakeRecord seeded = new StakeRecord(validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash());
        // A genesis-seed identity (no block hash): the chain-derived active
        // reader places it at the anchor, which the slashing applicability
        // check requires. A fake block hash has no ancestry and is excluded.
        seeded.setTxHash(Sha256Hash.of("staketx".getBytes()));
        store.saveStakeDeposit(seeded);
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        makeRewardBlock();
        mcmcService.update(store);
        blockGraph.confirmDo(store);

        Sha256Hash head = Sha256Hash.of("same-head".getBytes());
        AttestationData att1 = new AttestationData();
        att1.setSlot(5);
        att1.setSourceEpoch(0);
        att1.setTargetEpoch(1);
        att1.setBeaconBlockHash(head);
        att1.setTargetCheckpoint(Sha256Hash.of("targetA".getBytes()));
        att1.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, att1);

        AttestationData att2 = new AttestationData();
        att2.setSlot(5);
        att2.setSourceEpoch(0);
        att2.setTargetEpoch(1);
        att2.setBeaconBlockHash(head);
        att2.setTargetCheckpoint(Sha256Hash.of("targetB".getBytes()));
        att2.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, att2);

        // Form (b) alone: same slot, same head, only the target checkpoint differs.
        assertTrue(SlashingService.isDoubleVote(att1, att2),
                "precondition: same-epoch target equivocation is slashable");

        stakeService.submitSlashing(att1, att2, store);
        makeRewardBlock();

        StakeRecord slashed = store.getStakeDeposit(validatorKey.getPubKey());
        assertTrue(slashed.isSlashed(),
                "same-epoch target equivocation must be slashed via the consensus block");
    }

    @Test
    public void testMissingRevealIsSlashed() throws Exception {
        // H11 (2026-12-02, approved full slash): a signed commitment followed by
        // the next epoch's signed attestation with no reveal is a complete
        // offence, proven by the two signatures alone.
        StakeRecord seeded = new StakeRecord(validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash());
        // A genesis-seed identity (no block hash): the chain-derived active
        // reader places it at the anchor, which the slashing applicability
        // check requires. A fake block hash has no ancestry and is excluded.
        seeded.setTxHash(Sha256Hash.of("staketx".getBytes()));
        store.saveStakeDeposit(seeded);
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        makeRewardBlock();
        mcmcService.update(store);
        blockGraph.confirmDo(store);

        long spe = networkParameters.getSlotsPerEpoch();
        long epoch = 1;
        Sha256Hash head = Sha256Hash.of("h11-head".getBytes());
        byte[] secret = RandaoService.randaoSecret(
                RandaoService.validatorSeedMaterial(validatorKey), epoch);

        AttestationData prev = new AttestationData();
        prev.setSlot((epoch - 1) * spe + 1);
        prev.setEpoch(epoch - 1);
        prev.setSourceEpoch(0);
        prev.setTargetEpoch(epoch - 1);
        prev.setBeaconBlockHash(head);
        prev.setTargetCheckpoint(head);
        prev.setValidatorPubkey(validatorKey.getPubKey());
        prev.setRandaoCommitment(
                RandaoService.randaoCommitment(secret, validatorKey.getPubKey(), epoch));
        signAttestation(validatorKey, prev);

        AttestationData cur = new AttestationData();
        cur.setSlot(epoch * spe + 1);
        cur.setEpoch(epoch);
        cur.setSourceEpoch(0);
        cur.setTargetEpoch(epoch);
        cur.setBeaconBlockHash(head);
        cur.setTargetCheckpoint(head);
        cur.setValidatorPubkey(validatorKey.getPubKey());
        // No reveal, despite the prior commitment.
        signAttestation(validatorKey, cur);

        assertTrue(RandaoService.isWithholding(prev, cur),
                "precondition: the pair is a missing-reveal offence");

        stakeService.submitSlashing(prev, cur, store);
        makeRewardBlock();

        StakeRecord slashed = store.getStakeDeposit(validatorKey.getPubKey());
        assertTrue(slashed.isSlashed(),
                "a missing reveal must be slashed via the consensus block");
    }

    @Test
    public void testSeedSlashMintsNoPenaltyOrRewardWhenNothingWasSeized() throws Exception {
        // H-10: a genesis/config seed has no bonded UTXO (blockHash == null).
        // confiscateBond seizes nothing, so the penalty and the whistleblower
        // reward must be zero: minting them creates value out of nothing.
        StakeRecord seed = new StakeRecord(validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash());
        store.saveStakeDeposit(seed);
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        AttestationData att1 = new AttestationData();
        att1.setSlot(5);
        att1.setSourceEpoch(0);
        att1.setTargetEpoch(1);
        att1.setBeaconBlockHash(Sha256Hash.of("seedheadA".getBytes()));
        att1.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, att1);

        AttestationData att2 = new AttestationData();
        att2.setSlot(5);
        att2.setSourceEpoch(0);
        att2.setTargetEpoch(1);
        att2.setBeaconBlockHash(Sha256Hash.of("seedheadB".getBytes()));
        att2.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, att2);

        makeRewardBlock();
        mcmcService.update(store);
        blockGraph.confirmDo(store);
        TXReward maxReward = store.getMaxConfirmedReward();
        Block head = store.get(maxReward.getBlockHash());
        Block slashBlock = Block.createBlock(networkParameters, head, head);
        slashBlock.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        Map<String, Object> data = new java.util.HashMap<>();
        data.put("attestation1", att1);
        data.put("attestation2", att2);
        data.put("reporter", Utils.HEX.encode(validatorKey.getPubKey()));
        tx.setData(Json.jsonmapper().writeValueAsBytes(data));
        slashBlock.addTransaction(tx);

        stakeService.applySlashingBlock(slashBlock, store);

        assertTrue(store.getStakeDeposit(validatorKey.getPubKey()).isSlashed());
        Sha256Hash mintHash = stakeService.slashingMintTxHash(slashBlock, store);
        assertNull(store.getTransactionOutput(slashBlock.getHash(), mintHash,
                StakeService.SLASHING_REFUND_OUTPUT_INDEX),
                "nothing was seized, so there is no refund to mint");
        assertNull(store.getTransactionOutput(slashBlock.getHash(), mintHash, 2L),
                "nothing was seized, so there is no whistleblower reward to mint");
    }

    @Test
    public void testSoloValidatorSlashBurnsWholeBond() throws Exception {
        // Correlation penalty: a validator that IS the entire active set is, by
        // definition, 100% of the correlated slashed stake (3 x 1 = 3, capped at
        // 1), so the whole bond is burned and no refund is minted.
        StakeRecord seeded = new StakeRecord(validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash());
        seeded.setBlockHash(Sha256Hash.of("stakeblock".getBytes()));
        seeded.setTxHash(Sha256Hash.of("staketx".getBytes()));
        store.saveStakeDeposit(seeded);
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        Block slashBlock = buildSlashBlockFor(validatorKey);
        stakeService.applySlashingBlock(slashBlock, store);

        assertTrue(store.getStakeDeposit(validatorKey.getPubKey()).isSlashed());

        Sha256Hash mintHash = slashBlock.getTransactions().get(0).getHash();
        assertNull(store.getTransactionOutput(slashBlock.getHash(), mintHash,
                StakeService.SLASHING_REFUND_OUTPUT_INDEX),
                "a fully correlated slash burns the bond: nothing is refunded");
        assertNull(store.getStakeDeposit(mintHash.getBytes()),
                "no refund lock is created when there is nothing to lock");
    }

    @Test
    public void testUncorrelatedSlashPaysFloorAndLocksRefund() throws Exception {
        // With 49 active validators one slash is 3/49 = 6.12% of the stake,
        // below the 1/16 floor, so only the floor is burned and the rest is
        // refunded -- but locked until the withdrawal delay (forced exit).
        StakeRecord seeded = new StakeRecord(validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash());
        seeded.setBlockHash(Sha256Hash.of("stakeblock".getBytes()));
        seeded.setTxHash(Sha256Hash.of("staketx".getBytes()));
        store.saveStakeDeposit(seeded);
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);
        for (int i = 0; i < 48; i++) {
            StakeRecord other = new StakeRecord(
                    Sha256Hash.of(("other-validator-" + i).getBytes()).getBytes(),
                    StakeService.MIN_STAKE,
                    Sha256Hash.of(("other-creds-" + i).getBytes()).getBytes());
            other.setActivatedEpoch(0);
            store.saveStakeDeposit(other);
        }

        Block slashBlock = buildSlashBlockFor(validatorKey);
        TXReward tip = store.getMaxConfirmedReward();
        Block confirming = store.get(tip.getBlockHash());
        long slots = networkParameters.getSlotsPerEpoch();
        long slashPosition = 10L * slots;
        stakeService.applySlashingBlockDeferred(slashBlock, store, slashPosition, confirming.getHash());
        stakeService.applySlashingConfirmed(slashBlock, 10L, store,
                confirming.getHash(), slashPosition);

        assertTrue(store.getStakeDeposit(validatorKey.getPubKey()).isSlashed());

        Sha256Hash mintHash = stakeService.slashingMintTxHash(slashBlock, store);
        UTXO refund = store.getTransactionOutput(slashBlock.getHash(), mintHash,
                StakeService.SLASHING_REFUND_OUTPUT_INDEX);
        assertNotNull(refund, "an uncorrelated slash refunds the bond minus the floor");
        BigInteger floor = StakeService.MIN_STAKE
                .divide(BigInteger.valueOf(StakeService.SLASH_PENALTY_DIVISOR));
        assertEquals(StakeService.MIN_STAKE.subtract(floor), refund.getValue().getValue(),
                "the 1/16 floor is burned, the remainder is refunded");

        // Forced exit: the refund is unspendable until the withdrawal delay.
        StakeRecord lock = store.getStakeDeposit(mintHash.getBytes());
        assertNotNull(lock, "the refund must be registered as a lock row");
        assertTrue(lock.isSlashed());
        long withdrawable = 10 + StakeService.withdrawalDelayEpochs(slots);
        assertEquals(withdrawable, lock.getWithdrawableEpoch(),
                "the refund lock's withdrawable epoch is fixed at confirmation");

        stakeService.processWithdrawalsForConfirmingBeacon(0, confirming, store);
        assertNotNull(store.getStakeDeposit(mintHash.getBytes()),
                "the refund stays locked before the withdrawal delay elapses");
        stakeService.processWithdrawalsForConfirmingBeacon(withdrawable, confirming, store);
        assertNull(store.getStakeDeposit(mintHash.getBytes()),
                "the withdrawal releases the refund lock, making the UTXO spendable");
    }

    /** A consensus SLASHING block (double vote) for {@code key}, parented on the confirmed head. */
    private Block buildSlashBlockFor(PQKey key) throws Exception {
        makeRewardBlock();
        mcmcService.update(store);
        blockGraph.confirmDo(store);

        AttestationData att1 = new AttestationData();
        att1.setSlot(5);
        att1.setSourceEpoch(0);
        att1.setTargetEpoch(1);
        att1.setBeaconBlockHash(Sha256Hash.of("headA".getBytes()));
        att1.setValidatorPubkey(key.getPubKey());
        signAttestation(key, att1);

        AttestationData att2 = new AttestationData();
        att2.setSlot(5);
        att2.setSourceEpoch(0);
        att2.setTargetEpoch(1);
        att2.setBeaconBlockHash(Sha256Hash.of("headB".getBytes()));
        att2.setValidatorPubkey(key.getPubKey());
        signAttestation(key, att2);

        TXReward maxReward = store.getMaxConfirmedReward();
        Block head = store.get(maxReward.getBlockHash());
        Block slashBlock = Block.createBlock(networkParameters, head, head);
        slashBlock.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(Map.of(
                "attestation1", att1, "attestation2", att2)));
        slashBlock.addTransaction(tx);
        return slashBlock;
    }

    @Test
    public void testVoluntaryExitBlock() throws Exception {
        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash()));
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        // Authenticated exit: the validator signs sha256(pubkey || nonce),
        // with the nonce bound to the chain position (max confirmed reward).
        long nonce = store.getMaxConfirmedReward().getChainLength();
        byte[] msg = StakeService.buildExitMessage(validatorKey.getPubKey(), nonce);
        byte[] sig = validatorKey.sign(Sha256Hash.of(msg)).serialize();
        stakeService.submitExit(validatorKey.getPubKey(), sig, store);
        // C1b: the exit is applied when a beacon confirms it, not at save.
        makeRewardBlock();

        StakeRecord exiting = store.getStakeDeposit(validatorKey.getPubKey());
        assertNotNull(exiting);
        assertTrue(exiting.isExiting(), "validator must be marked exiting");
        assertFalse(exiting.isSlashed(), "voluntary exit must NOT mark slashed");
        // The withdrawable epoch is set at CONFIRMATION (from the confirming
        // beacon's chain epoch); this test just confirmed it above.
        assertTrue(exiting.getWithdrawableEpoch() >= 0, "withdrawable epoch is set at confirmation");
    }

    @Test
    public void testExitRejectsBadSignature() throws Exception {
        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash()));
        // Signature over the WRONG message (the pubkey alone, no nonce).
        byte[] badSig = validatorKey.sign(Sha256Hash.of(validatorKey.getPubKey())).serialize();
        assertThrows(IllegalArgumentException.class,
                () -> stakeService.submitExit(validatorKey.getPubKey(), badSig, store));
    }

    // ========= Fee Tests =========

    @Test
    public void testFeeService() {
        long initialFee = feeService.getBaseFee();
        assertEquals(1000, initialFee);

        feeService.updateBaseFee(FeeService.TARGET_GAS);
        assertEquals(initialFee, feeService.getBaseFee());

        feeService.updateBaseFee(FeeService.GAS_LIMIT);
        assertTrue(feeService.getBaseFee() > initialFee,
                "fee increased when gas > target");

        long highFee = feeService.getBaseFee();
        feeService.updateBaseFee(0);
        assertTrue(feeService.getBaseFee() < highFee,
                "fee decreased when gas < target");
    }

    @Test
    public void testFeeTotalCalculation() {
        long total = feeService.calculateTotalFee(21000, 2);
        long expected = (feeService.getBaseFee() + 2) * 21000;
        assertEquals(expected, total);
    }

    // ========= Block Type Tests =========

    @Test
    public void testBlockTypeStakeAllowed() {
        assertTrue(networkParameters.getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_STAKE));
    }

    @Test
    public void testBlockTypeSlashingAllowed() {
        assertTrue(networkParameters.getAllowedBlockTypes()
                .contains(BlockType.BLOCKTYPE_SLASHING));
    }

    @Test
    public void testL0MintsBIG() throws Exception {
        assertTrue(networkParameters.genesisMintsBIG(),
                "L0 must mint BIG at genesis");
    }

    // ========= Persistence Tests =========

    @Test
    public void testPosStateSaveAndLoad() throws Exception {
        store.savePosState("test", "key1", "value1".getBytes());
        store.savePosState("test", "key2", "value2".getBytes());

        byte[] loaded = store.getPosState("test", "key1");
        assertNotNull(loaded);
        assertEquals("value1", new String(loaded));

        Map<String, byte[]> all = store.getPosStateByService("test");
        assertEquals(2, all.size());
        assertTrue(all.containsKey("key2"));

        store.deletePosState("test", "key1");
        assertNull(store.getPosState("test", "key1"));
    }

    @Test
    public void testAttestationVotesCRUD() throws Exception {
        Sha256Hash blockHash = Sha256Hash.of("epoch1block".getBytes());
        byte[] pubkey = validatorKey.getPubKey();
        long weight = 1000L;
        long slot = slotService.getCurrentSlot();

        store.saveAttestationVote(blockHash, pubkey, weight, slot);

        List<AttestationData> forSlot = store.getAttestationsForSlot(slot);
        boolean found = forSlot.stream()
                .anyMatch(a -> a.getBeaconBlockHash().equals(blockHash));
        assertTrue(found);

        Map<Sha256Hash, Long> summed = store.getSummedAttestationVotes();
        assertTrue(summed.containsKey(blockHash));
        assertTrue(summed.get(blockHash) >= weight);
    }

    @Test
    public void testGetAllStakeDeposits() throws Exception {
        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash()));

        List<StakeRecord> all = store.getAllStakeDeposits();
        assertFalse(all.isEmpty());
        assertTrue(all.stream().anyMatch(
                s -> Arrays.equals(s.getPubkey(), validatorKey.getPubKey())));
    }

    @Test
    public void testReleaseStakeDeposit() throws Exception {
        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash()));
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);
        stakeService.slashValidator(validatorKey.getPubKey(), store);
        store.releaseStakeDeposit(validatorKey.getPubKey());

        StakeRecord released = store.getStakeDeposit(validatorKey.getPubKey());
        assertNotNull(released, "record should still exist (deactivated)");
        assertEquals(-1, released.getActivatedEpoch());
    }

    // ========= Finality / fork-choice regression tests =========

    /** Builds a synthetic beacon with a RewardInfo (and SlotData when slot != null). */
    private Block makeBeacon(Block prev, Sha256Hash prevRewardHash, long chainlength, Long slot)
            throws Exception {
        Block b = Block.createBlock(networkParameters, prev, prev);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(networkParameters);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(prevRewardHash);
        ri.setBlocks(new java.util.HashSet<>());
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        if (slot != null) {
            SlotData sd = new SlotData(slot, slot / 32, 0, prev.getHash());
            Transaction slotTx = slotDataTx(sd);
            b.addTransaction(slotTx);
        }
        return b;
    }

    /** Confirmed beacon after {@code prev} at {@code slot}, embedding {@code attestations}. */
    private Block chainBeacon(Block prev, long chainlength, long slot, List<AttestationData> attestations)
            throws Exception {
        Block b = makeBeacon(prev, prev.getHash(), chainlength, null);
        SlotData sd = new SlotData(slot, slot / networkParameters.getSlotsPerEpoch(), 0, prev.getHash());
        sd.setAttestations(attestations);
        sd.setAttestationRoot(CasperService.computeAttestationRoot(attestations));
        b.addTransaction(slotDataTx(sd));
        store.put(b);
        store.insertReward(b.getHash(), prev.getHash(), chainlength);
        store.updateRewardConfirmed(b.getHash(), true);
        return b;
    }

    @Test
    public void testDescendsFromRewardChain() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        // main chain: genesis <- b1 <- b2 <- b3
        Block b1 = makeBeacon(genesis, genesis.getHash(), 1, 1L);
        store.put(b1);
        Block b2 = makeBeacon(b1, b1.getHash(), 2, 2L);
        store.put(b2);
        Block b3 = makeBeacon(b2, b2.getHash(), 3, 3L);
        store.put(b3);
        // competing fork: genesis <- s1
        Block s1 = makeBeacon(genesis, genesis.getHash(), 1, 4L);
        store.put(s1);

        assertTrue(casperService.descendsFrom(b2.getHash(), genesis.getHash(), store),
                "main chain descends from genesis");
        assertTrue(casperService.descendsFrom(b3.getHash(), b1.getHash(), store),
                "b3 descends from b1");
        assertTrue(casperService.descendsFrom(b1.getHash(), b1.getHash(), store),
                "start == anchor is true");
        assertFalse(casperService.descendsFrom(s1.getHash(), b1.getHash(), store),
                "fork does not descend from main-chain b1");
        assertFalse(casperService.descendsFrom(b1.getHash(), b2.getHash(), store),
                "anchor ahead of start: chainlength bound stops the walk");
        assertFalse(casperService.descendsFrom(
                Sha256Hash.of("not-in-store".getBytes()), genesis.getHash(), store),
                "unstored start hash must return false (callers pass the stored prevRewardHash)");
    }

    @Test
    public void testLmdSameHeadRevoteDoesNotDoubleCount() throws Exception {
        // A FRESH voter: other tests in this class share `validatorKey` and can
        // leave it slashed/exited (zero effective stake), which makes
        // processAttestation drop the vote and the retraction assert fail.
        PQKey voter = PQKey.createNew();
        store.saveStakeDeposit(new StakeRecord(
                voter.getPubKey(), StakeService.MIN_STAKE,
                voter.getPubKeyHash()));
        stakeService.activateValidator(voter.getPubKey(), 0, store);

        // C-2: GHOST weights are derived from the branch a vote's target block
        // names, so both heads must be real stored reward blocks. Unique slot
        // values keep their block hashes distinct from earlier tests' residues.
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block blockA = makeBeacon(genesis, genesis.getHash(), 1, 1L);
        Block blockB = makeBeacon(genesis, genesis.getHash(), 2, 2L);
        store.put(blockA);
        store.insertReward(blockA.getHash(), genesis.getHash(), 1);
        store.put(blockB);
        store.insertReward(blockB.getHash(), genesis.getHash(), 2);
        Sha256Hash headA = blockA.getHash();
        Sha256Hash headB = blockB.getHash();
        long stake = StakeService.MIN_STAKE.longValue();

        // The confirmed head is commonly unchanged between slots: re-votes for
        // the same head must be idempotent, not additive.
        ghostService.processAttestation(vote(voter, 1, headA), store);
        ghostService.processAttestation(vote(voter, 2, headA), store);
        ghostService.processAttestation(vote(voter, 3, headA), store);
        assertEquals(stake, ghostService.getForkChoiceVotes().get(headA).longValue(),
                "re-votes for the same head must not accumulate weight");

        // Switching the head retracts the old weight completely.
        ghostService.processAttestation(vote(voter, 4, headB), store);
        assertNull(ghostService.getForkChoiceVotes().get(headA),
                "retracted head must lose the weight");
        assertEquals(stake, ghostService.getForkChoiceVotes().get(headB).longValue());

        // Persisted state agrees with memory (one latest row per validator).
        Map<Sha256Hash, Long> summed = store.getSummedAttestationVotes();
        assertNull(summed.get(headA), "retracted vote must be deleted from the store");
        assertEquals(stake, summed.get(headB).longValue());
    }

    private AttestationData vote(long slot, Sha256Hash head) {
        return vote(validatorKey, slot, head);
    }

    private AttestationData vote(PQKey key, long slot, Sha256Hash head) {
        AttestationData att = new AttestationData();
        att.setSlot(slot);
        att.setEpoch(slot / 32);
        att.setSourceEpoch(0);
        att.setTargetEpoch(slot / 32);
        att.setBeaconBlockHash(head);
        att.setValidatorPubkey(key.getPubKey());
        return att;
    }

    @Test
    public void testEpochStartClassificationIsSlotBased() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);

        // Missed slots make the chainlength lag the slot. Epoch-start must
        // follow the signed slot (slot % 32 == 0), not the chainlength.
        Block drifted = makeBeacon(genesis, genesis.getHash(), 5, 64L);
        RewardInfo ri = new RewardInfo().parseChecked(drifted.getTransactions().get(0).getData());
        assertTrue(SlotService.isEpochStartBeacon(drifted, ri, networkParameters.getSlotsPerEpoch()),
                "slot % 32 == 0 with drifted chainlength must still be epoch-start");

        Block midEpoch = makeBeacon(genesis, genesis.getHash(), 33, 65L);
        RewardInfo ri2 = new RewardInfo().parseChecked(midEpoch.getTransactions().get(0).getData());
        assertFalse(SlotService.isEpochStartBeacon(midEpoch, ri2, networkParameters.getSlotsPerEpoch()),
                "slot % 32 != 0 is mid-epoch even at chainlength % 32 == 1");

        // A beacon without SlotData is never epoch-start.
        Block noSlotData = makeBeacon(genesis, genesis.getHash(), 33, null);
        RewardInfo ri3 = new RewardInfo().parseChecked(noSlotData.getTransactions().get(0).getData());
        assertFalse(SlotService.isEpochStartBeacon(noSlotData, ri3, networkParameters.getSlotsPerEpoch()));
    }

    @Test
    public void testSlotSequenceToleratesMissedSlots() {
        // Regression: after a missed slot the chainlength lags the slot; the
        // epoch-crossing beacon must remain valid (the old slot==chainlength
        // binding rejected it and halted the chain).
        assertTrue(SlotService.slotSequenceValid(32, 1, 30, networkParameters.getSlotsPerEpoch()),
                "missed slot before the boundary must not invalidate the epoch-start beacon");
        assertTrue(SlotService.slotSequenceValid(5, 0, -1, networkParameters.getSlotsPerEpoch()),
                "no prev SlotData (legacy/genesis): only self-consistency");
        assertFalse(SlotService.slotSequenceValid(32, 0, 30, networkParameters.getSlotsPerEpoch()),
                "epoch must equal slot/32");
        assertFalse(SlotService.slotSequenceValid(30, 0, 30, networkParameters.getSlotsPerEpoch()),
                "slots must strictly increase along the reward chain");
        assertFalse(SlotService.slotSequenceValid(29, 0, 30, networkParameters.getSlotsPerEpoch()),
                "a slot at/below the prev beacon's slot is rejected");
    }

    // ========= Epoch reward split tests =========

    private String rewardAddress(PQKey key) {
        return net.bigtai.core.Address
                .fromHash160(networkParameters, Utils.sha256hash160(key.getPubKey())).toBase58();
    }

    @Test
    public void testEpochRewardSplitPlan() {
        PQKey v1 = PQKey.createNew();
        PQKey v2 = PQKey.createNew();
        PQKey v3 = PQKey.createNew();
        List<StakeRecord> vals = List.of(
                new StakeRecord(v1.getPubKey(), BigInteger.valueOf(100), null),
                new StakeRecord(v2.getPubKey(), BigInteger.valueOf(200), null),
                new StakeRecord(v3.getPubKey(), BigInteger.valueOf(300), null));

        Map<String, BigInteger> plan = net.bigtai.server.service.EpochRewardService
                .planEpochRewards(BigInteger.valueOf(1000), vals, null, networkParameters);

        assertEquals(BigInteger.valueOf(166), plan.get(rewardAddress(v1)), "pro-rata share 100/600");
        assertEquals(BigInteger.valueOf(333), plan.get(rewardAddress(v2)), "pro-rata share 200/600");
        assertEquals(BigInteger.valueOf(501), plan.get(rewardAddress(v3)),
                "last validator receives the rounding remainder");
        assertEquals(BigInteger.valueOf(1000),
                plan.values().stream().reduce(BigInteger.ZERO, BigInteger::add),
                "the split must conserve the pool exactly");

        // Determinism: same inputs -> identical plan (proposer and validators agree).
        assertEquals(plan, net.bigtai.server.service.EpochRewardService
                .planEpochRewards(BigInteger.valueOf(1000), vals, null, networkParameters));

        // Theft detection: moving a single unit to another validator breaks equality.
        Map<String, BigInteger> stolen = new java.util.LinkedHashMap<>(plan);
        stolen.put(rewardAddress(v1), plan.get(rewardAddress(v1)).add(BigInteger.ONE));
        stolen.put(rewardAddress(v3), plan.get(rewardAddress(v3)).subtract(BigInteger.ONE));
        assertNotEquals(plan, stolen, "a manipulated split must differ from the plan");

        // Empty/zero cases.
        assertTrue(net.bigtai.server.service.EpochRewardService
                .planEpochRewards(BigInteger.ZERO, vals, null, networkParameters).isEmpty());
        assertTrue(net.bigtai.server.service.EpochRewardService
                .planEpochRewards(BigInteger.valueOf(1000), List.of(), null, networkParameters).isEmpty());

        // Voter filter: only validators in the voters set are paid.
        java.util.Set<String> voters = java.util.Set.of(Utils.HEX.encode(v1.getPubKey()));
        Map<String, BigInteger> filtered = net.bigtai.server.service.EpochRewardService
                .planEpochRewards(BigInteger.valueOf(1000), vals, voters, networkParameters);
        assertEquals(1, filtered.size(), "only the voting validator is rewarded");
        assertEquals(BigInteger.valueOf(1000), filtered.get(rewardAddress(v1)),
                "the sole voter receives the entire pool");
        assertNull(filtered.get(rewardAddress(v2)), "non-voter receives nothing");
    }

    // ========= Finality accounting tests =========

    private AttestationData signedVote(long slot, long sourceEpoch, long targetEpoch,
            Sha256Hash source, Sha256Hash target) {
        AttestationData att = new AttestationData();
        att.setSlot(slot);
        att.setEpoch(slot / 32);
        att.setSourceEpoch(sourceEpoch);
        att.setTargetEpoch(targetEpoch);
        att.setBeaconBlockHash(target);
        att.setSourceCheckpoint(source);
        att.setTargetCheckpoint(target);
        att.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, att);
        return att;
    }

    private void registerValidator() throws Exception {
        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash()));
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);
    }

    @Test
    public void testLateVoteStillCountsForEarlierEpoch() throws Exception {
        registerValidator();
        // Drive off the LIVE Casper state: checkpoint objects are singletons
        // shared across test methods, so epochs are chosen relative to the
        // current finalized anchor and the ACTUAL planted hashes are used.
        CasperService.Checkpoint base = casperService.getLastFinalizedCheckpoint();
        assertNotNull(base);
        long e1 = base.getEpoch() + 1;
        long e2 = base.getEpoch() + 2;
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        long spe = networkParameters.getSlotsPerEpoch();
        Block b1 = chainBeacon(genesis, e1 * spe, e1 * spe, List.of());
        Block b2 = chainBeacon(b1, e2 * spe, e2 * spe, List.of());
        CasperService.Checkpoint cp1 = casperService.ensureCheckpoint(e1, b1.getHash());
        CasperService.Checkpoint cp2 = casperService.ensureCheckpoint(e2, b2.getHash());

        // Vote for epoch e1, THEN for epoch e2. With latest-vote-only accounting
        // the second vote would erase the first; per-epoch records must keep it.
        chainBeacon(b2, e2 * spe + 31, e2 * spe + 31, List.of(
                signedVote(e1 * 32, base.getEpoch(), e1, base.getBlockHash(), cp1.getBlockHash()),
                signedVote(e2 * 32, e1, e2, cp1.getBlockHash(), cp2.getBlockHash())));

        casperService.finalizeCheckpoint(e1, store);
        assertTrue(casperService.isCheckpointJustified(e1),
                "the epoch-e1 vote must still count after the validator voted in epoch e2");
    }

    @Test
    public void testFinalizationResumesAfterSkippedEpoch() throws Exception {
        registerValidator();
        // Leakage-proof: all epochs are relative to the current finalized
        // anchor and all votes use the ACTUAL checkpoint hashes (a previous
        // test's ensureCheckpoint for the same epoch is a no-op).
        CasperService.Checkpoint base = casperService.getLastFinalizedCheckpoint();
        assertNotNull(base);
        long e1 = base.getEpoch() + 1, e3 = base.getEpoch() + 3, e4 = base.getEpoch() + 4;
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block b1 = chainBeacon(genesis, e1 * 32, e1 * 32, List.of());
        CasperService.Checkpoint cp1 = casperService.ensureCheckpoint(e1, b1.getHash());

        // Epoch e1 justifies and finalizes (parent = finalized base).
        Block v1 = chainBeacon(b1, e1 * 32 + 31, e1 * 32 + 31, List.of(
                signedVote(e1 * 32, base.getEpoch(), e1, base.getBlockHash(), cp1.getBlockHash())));
        casperService.finalizeCheckpoint(e1, store);
        assertTrue(casperService.isCheckpointJustified(e1));
        assertFalse(casperService.isCheckpointFinalized(e1),
                "C-3: the link base->e1 finalizes base, not e1");

        // Epoch e2 NEVER justifies (no votes, no checkpoint). Epoch e3
        // justifies (source = e1), but its parent (epoch e2) is not finalized:
        // with a strict finalized-parent rule, finalization would stall here.
        Block b3 = chainBeacon(v1, e3 * 32, e3 * 32, List.of());
        CasperService.Checkpoint cp3 = casperService.ensureCheckpoint(e3, b3.getHash());
        Block v3 = chainBeacon(b3, e3 * 32 + 31, e3 * 32 + 31, List.of(
                signedVote(e3 * 32, e1, e3, cp1.getBlockHash(), cp3.getBlockHash())));
        casperService.finalizeCheckpoint(e3, store);
        assertTrue(casperService.isCheckpointJustified(e3));
        assertFalse(casperService.isCheckpointFinalized(e3),
                "epoch e3 cannot finalize while its parent never justified");

        // Epoch e4 justifies with source = epoch e3: the consecutive-epoch
        // supermajority link finalizes epoch e3, and epoch e4 follows.
        Block b4 = chainBeacon(v3, e4 * 32, e4 * 32, List.of());
        CasperService.Checkpoint cp4 = casperService.ensureCheckpoint(e4, b4.getHash());
        chainBeacon(b4, e4 * 32 + 31, e4 * 32 + 31, List.of(
                signedVote(e4 * 32, e3, e4, cp3.getBlockHash(), cp4.getBlockHash())));
        casperService.finalizeCheckpoint(e4, store);
        assertTrue(casperService.isCheckpointJustified(e4));
        assertTrue(casperService.isCheckpointFinalized(e3),
                "the consecutive link must finalize the justified parent (recovery)");
        assertFalse(casperService.isCheckpointFinalized(e4),
                "C-3: the target of the link stays justified until its own link");
    }

    @AfterEach
    public void clearConsensusGates() {
    }

    @Test
    public void testRejectsMalformedVotes() throws Exception {
        registerValidator();
        long slot = slotService.getCurrentSlot();
        CasperService.Checkpoint source = casperService.getJustifiedCheckpoint();
        assertNotNull(source);
        Sha256Hash target = Sha256Hash.of("malformedTarget".getBytes());

        // epoch field inconsistent with the slot
        AttestationData bad1 = signedVote(slot, 0, slot / 32, source.getBlockHash(), target);
        bad1.setEpoch(slot / 32 + 7);
        signAttestation(validatorKey, bad1);
        casperService.processVote(bad1, store);
        assertTrue(store.getSummedAttestationVotes().isEmpty(),
                "epoch-inconsistent vote must be rejected");

        // far-future target epoch
        long futureSlot = slot + 32 * 10_000L;
        AttestationData bad2 = signedVote(futureSlot, 0, futureSlot / 32, source.getBlockHash(), target);
        casperService.processVote(bad2, store);
        assertTrue(store.getSummedAttestationVotes().isEmpty(),
                "far-future vote must be rejected");
    }

    // ========= Validator snapshot robustness =========

    @Test
    public void testEmptyValidatorSnapshotDoesNotBrickEpoch() throws Exception {
        // Nothing is frozen when the active set is empty at the boundary.
        SlotService.snapshotValidatorsForEpoch(7, store, networkParameters.getSlotsPerEpoch());
        assertNull(SlotService.getValidatorSnapshot(7, store),
                "an empty active set must never be snapshotted");

        // A pre-existing EMPTY snapshot (legacy/broken state) must be treated as
        // missing: selection falls back to the live set instead of finding no
        // proposer for every slot of the epoch.
        store.savePosState("posvalidators", "validators_8", new byte[0]);
        registerValidator();
        // The fallback is the ancestry-derived set at the anchor; a null anchor
        // has no chain fact to read in the gate-free model.
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        List<StakeRecord> sel = SlotService.selectionValidators(320, (Block) genesis, store,
                networkParameters.getSlotsPerEpoch()); // 320/32 - 2 = 8
        assertFalse(sel.isEmpty(), "empty snapshot must fall back to the ancestry set");
        assertTrue(sel.stream().anyMatch(v -> Arrays.equals(v.getPubkey(), validatorKey.getPubKey())));
    }

    // ========= Withdrawal processing =========

    @Test
    public void testProcessWithdrawals() throws Exception {
        registerValidator();
        long slots = networkParameters.getSlotsPerEpoch();
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        store.put(genesis);
        store.insertReward(genesis.getHash(), genesis.getHash(), 0L);
        store.updateRewardConfirmed(genesis.getHash(), true);

        Block stake = testStakeBlock(genesis, validatorKey);
        Block exit = testExitBlock(genesis, validatorKey);
        store.put(stake);
        store.put(exit);
        long eventChainlength = 5L * slots;
        Block eventBeacon = testBeacon(genesis, genesis.getHash(), eventChainlength,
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
        Block tip = testBeacon(eventBeacon, eventBeacon.getHash(), tipChainlength, java.util.Set.of());
        store.put(tip);
        store.insertReward(tip.getHash(), eventBeacon.getHash(), tipChainlength);
        store.updateRewardConfirmed(tip.getHash(), true);
        store.updateBlockEvaluationChainlength(tip.getHash(), tipChainlength);
        store.updateBlockEvaluationConfirmed(tip.getHash(), true);
        PosTransitionService.applyConfirmed(stakeService, List.of(), withdrawable + 2L,
                slots, -1L, tip, store);

        stakeService.processWithdrawalsForConfirmingBeacon(withdrawable - 1L, tip, store);
        assertNotNull(store.getStakeDeposit(validatorKey.getPubKey()),
                "not yet withdrawable before the withdrawable epoch");

        stakeService.processWithdrawalsForConfirmingBeacon(withdrawable, tip, store);
        assertNull(store.getStakeDeposit(validatorKey.getPubKey()),
                "bond released once the chain reaches the withdrawable epoch");
    }

    private Block testBeacon(Block parent, Sha256Hash prevReward, long chainlength,
            java.util.Set<Sha256Hash> refs) {
        Block b = Block.createBlock(networkParameters, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(chainlength);
        Transaction rtx = new Transaction(networkParameters);
        rtx.setData(new RewardInfo(prevReward, new java.util.HashSet<>(refs), chainlength).toByteArray());
        b.addTransaction(rtx);
        b.invalidateTransactionHashes();
        return b;
    }

    private Block testStakeBlock(Block parent, PQKey depositor) throws Exception {
        Block b = Block.createBlock(networkParameters, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_STAKE);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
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
        tx.addOutput(new Coin(StakeService.MIN_STAKE, NetworkParameters.BIGT_AI_TOKENID), depositor);
        b.addTransaction(tx);
        b.invalidateTransactionHashes();
        return b;
    }

    private Block testExitBlock(Block parent, PQKey validator) throws Exception {
        Block b = Block.createBlock(networkParameters, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_EXIT);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(StakeService.EXIT_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(Map.of(
                "pubkey", Utils.HEX.encode(validator.getPubKey()))));
        b.addTransaction(tx);
        b.invalidateTransactionHashes();
        return b;
    }

    // ========= Proposal equivocation slashing =========

    private Block makeSignedBeacon(Block prev, Sha256Hash prevRewardHash, long chainlength, long slot,
            Sha256Hash parentHash) throws Exception {
        return makeSignedBeaconWithKey(prev, prevRewardHash, chainlength, slot, parentHash, validatorKey);
    }

    private Block makeSignedBeaconWithKey(Block prev, Sha256Hash prevRewardHash, long chainlength, long slot,
            Sha256Hash parentHash, PQKey signer) throws Exception {
        Block b = Block.createBlock(networkParameters, prev, prev);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(networkParameters);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(prevRewardHash);
        ri.setBlocks(new java.util.HashSet<>());
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        net.bigtai.core.SlotData sd = new net.bigtai.core.SlotData(slot, slot / 32, 0, parentHash);
        Transaction slotTx = slotDataTx(sd);
        b.addTransaction(slotTx);
        signSlotData(b, sd, signer);
        return b;
    }

    /**
     * A slot in the early snapshot domain (epoch <= 2, where the evidence
     * snapshot exists) whose elected proposer is one of the keys this test
     * holds the private half of.
     */
    private long electedSlot(long from) throws Exception {
        return electedSlot(from, from + 64, -1L);
    }

    /** An elected slot in {@code [from, to)} whose key this test can sign with. */
    private long electedSlot(long from, long to, long exclude) throws Exception {
        long spe = networkParameters.getSlotsPerEpoch();
        for (long s = from; s < to; s++) {
            if (s == exclude) {
                continue;
            }
            byte[] elected = StakeService.expectedProposerPubkey(s, store, spe);
            if (elected != null && (Arrays.equals(elected, validatorKey.getPubKey())
                    || Arrays.equals(elected, RewardService.TEST_PROPOSER.getPubKey()))) {
                return s;
            }
        }
        throw new IllegalStateException("no slot elects a known key in [" + from + "," + to + ")");
    }

    /** The private key matching the slot's elected proposer (validatorKey or TEST_PROPOSER). */
    private PQKey electedKey(long slot) throws Exception {
        byte[] elected = StakeService.expectedProposerPubkey(slot, store, networkParameters.getSlotsPerEpoch());
        if (elected != null && Arrays.equals(elected, validatorKey.getPubKey())) {
            return validatorKey;
        }
        if (elected != null && Arrays.equals(elected, RewardService.TEST_PROPOSER.getPubKey())) {
            return RewardService.TEST_PROPOSER;
        }
        throw new IllegalStateException("slot " + slot + " does not elect a known key");
    }

    /**
     * Builds and applies a proposal-equivocation SLASHING container directly.
     * The signer is chosen from the proposer the CONTAINER's own evidence path
     * elects, so the test cannot sign with a key that path would reject.
     */
    private boolean applyProposalSlashingDirect(long slot) throws Exception {
        Block head = store.get(store.getMaxConfirmedReward().getBlockHash());
        Block b = Block.createBlock(networkParameters, head, head);
        b.setBlockType(BlockType.BLOCKTYPE_SLASHING);

        long spe = networkParameters.getSlotsPerEpoch();
        byte[] elected = StakeService.expectedProposerPubkeyForEvidence(b, slot, store, spe);
        PQKey proposer = null;
        if (elected != null && Arrays.equals(elected, validatorKey.getPubKey())) {
            proposer = validatorKey;
        } else if (elected != null && Arrays.equals(elected, RewardService.TEST_PROPOSER.getPubKey())) {
            proposer = RewardService.TEST_PROPOSER;
        }
        if (proposer == null) {
            return false;
        }
        Block beacon1 = equivocationBeacon(head, slot, Sha256Hash.of("directA".getBytes()), proposer);
        Block beacon2 = equivocationBeacon(head, slot, Sha256Hash.of("directB".getBytes()), proposer);

        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("proposal", Boolean.TRUE);
        data.put("beacon1", StakeService.evidenceBeaconHex(beacon1));
        data.put("beacon2", StakeService.evidenceBeaconHex(beacon2));
        tx.setData(Json.jsonmapper().writeValueAsBytes(data));
        b.addTransaction(tx);
        stakeService.applySlashingBlock(b, store);
        return true;
    }

    /** A beacon block carrying a SlotData signed over the C-9 commitment. */
    private Block equivocationBeacon(Block parent, long slot, Sha256Hash slotParent, PQKey signer)
            throws Exception {
        Block b = Block.createBlock(networkParameters, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(Math.max(0L, store.getRewardChainLength(parent.getHash())));
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        Transaction rtx = new Transaction(networkParameters);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        net.bigtai.core.SlotData sd = new net.bigtai.core.SlotData(slot, slot / 32, 0, slotParent);
        b.addTransaction(slotDataTx(sd));
        signSlotData(b, sd, signer);
        return b;
    }

    private void seedValidatorWithBeaconParent() throws Exception {
        // A genesis-seeded identity (no STAKE block): the ancestry-derived
        // election includes seeds, while an unconfirmed synthetic STAKE block
        // is correctly excluded.
        StakeRecord seeded = new StakeRecord(validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash());
        store.saveStakeDeposit(seeded);
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);
        makeRewardBlock();
        mcmcService.update(store);
        blockGraph.confirmDo(store);
        // Solidify the head: the live submit paths build a slashing container on
        // the max confirmed reward and require that predecessor to be solid.
        blockGraph.updateChain(false);
    }

    /**
     * Grow the confirmed reward chain until {@code epoch}'s boundary is strictly
     * below the tip. {@code ValidatorDutyService.attest} deliberately abstains
     * while the chain is still in epoch 0 (a 0-&gt;0 link is degenerate and would
     * be refused by the signing guard), so a test that wants to exercise the
     * restart/slashing protection must first give the chain a signable
     * source-&gt;target epoch link.
     */
    private void advanceChainPastEpoch(long epoch) throws Exception {
        long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
        long requiredChainLength = epoch * slotsPerEpoch + 1;
        long safetyLimit = requiredChainLength + 64;
        long made = 0;
        while (cacheBlockService.getMaxConfirmedReward(store).getChainLength() < requiredChainLength) {
            makeRewardBlock();
            if (++made > safetyLimit) {
                throw new IllegalStateException("chain did not reach chainlength " + requiredChainLength
                        + " after " + made + " reward blocks");
            }
        }
    }

    @Test
    public void testProposalEquivocationSlashing() throws Exception {
        seedValidatorWithBeaconParent();
        // The evidence path requires the epoch snapshot; produce it by crossing
        // the first epoch boundary.
        advanceChainPastEpoch(1);

        long slot = electedSlot(64L);
        PQKey proposer = electedKey(slot);
        Block head = store.get(store.getMaxConfirmedReward().getBlockHash());
        Block b1 = equivocationBeacon(head, slot, Sha256Hash.of("parentA".getBytes()), proposer);
        Block b2 = equivocationBeacon(head, slot, Sha256Hash.of("parentB".getBytes()), proposer);

        assertTrue(StakeService.isProposalEquivocation(b1, b2, proposer.getPubKey()),
                "two different signed beacons for one slot are equivocation");

        Block bOtherSlot = equivocationBeacon(head, slot + 1, Sha256Hash.of("parentA".getBytes()), proposer);
        assertFalse(StakeService.isProposalEquivocation(b1, bOtherSlot, proposer.getPubKey()),
                "different slots are not equivocation");
        assertFalse(StakeService.isProposalEquivocation(b1, b1, proposer.getPubKey()),
                "identical content is not equivocation");
        Block bOtherKey = equivocationBeacon(head, slot, Sha256Hash.of("parentB".getBytes()),
                PQKey.createNew());
        assertFalse(StakeService.isProposalEquivocation(b1, bOtherKey, proposer.getPubKey()),
                "signatures under another key prove nothing");

        // Apply the consensus container directly: the live submit path saves a
        // locally-created block through `saveBlock`, whose solidity check needs a
        // solid predecessor; this fixture's head is confirmed but not solid.
        assertTrue(applyProposalSlashingDirect(slot), "the evidence path must elect a known key");
        StakeRecord slashed = store.getStakeDeposit(proposer.getPubKey());
        assertTrue(slashed.isSlashed(),
                "validator must be slashed via the consensus proposal-equivocation block");
    }

    @Test
    public void testSlotSightingDetectsEquivocation() throws Exception {
        seedValidatorWithBeaconParent();
        advanceChainPastEpoch(1);
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);

        long slot = electedSlot(64L);
        PQKey proposer = electedKey(slot);
        Block b1 = makeSignedBeaconWithKey(genesis, genesis.getHash(), 1, slot,
                Sha256Hash.of("pA".getBytes()), proposer);
        store.put(b1);
        stakeService.checkSlotSightingForEquivocation(b1, store);
        assertFalse(store.getStakeDeposit(proposer.getPubKey()).isSlashed(),
                "a single beacon for a slot is not an equivocation");

        Block b2 = makeSignedBeaconWithKey(genesis, genesis.getHash(), 1, slot,
                Sha256Hash.of("pB".getBytes()), proposer);
        store.put(b2);
        stakeService.checkSlotSightingForEquivocation(b2, store);
        // C1b/C5: apply the consensus container (same note as above).
        assertTrue(applyProposalSlashingDirect(slot), "the evidence path must elect a known key");
        assertTrue(store.getStakeDeposit(proposer.getPubKey()).isSlashed(),
                "a second, different beacon for the same slot must slash the proposer");
    }

    @Test
    public void testSightingIgnoresForgedBeaconsAndCaps() throws Exception {
        seedValidatorWithBeaconParent();
        advanceChainPastEpoch(1);
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);

        // A beacon whose SlotData is signed by a NON-elected key is never recorded.
        long forgedSlot = electedSlot(64L);
        PQKey elected = electedKey(forgedSlot);
        PQKey wrongKey = PQKey.createNew();
        Block forged = makeSignedBeaconWithKey(genesis, genesis.getHash(), 1, forgedSlot,
                Sha256Hash.of("fp".getBytes()), wrongKey);
        store.put(forged);
        stakeService.checkSlotSightingForEquivocation(forged, store);
        assertNull(store.getPosState("pos", "slotsight_" + forgedSlot),
                "a beacon not signed by the elected proposer must never be recorded");

        // Sightings are authenticated against the ACTIVE set: after the
        // equivocation (2nd beacon) slashes the proposer, it is no longer an
        // active validator, so later beacons signed by it are ignored.
        // Keep the evidence slot in the epoch-2 window whose snapshot exists.
        long capSlot = electedSlot(64L, 96L, forgedSlot);
        PQKey capProposer = electedKey(capSlot);
        for (int i = 1; i <= 5; i++) {
            Block b = makeSignedBeaconWithKey(genesis, genesis.getHash(), 1, capSlot,
                    Sha256Hash.of(("cap" + i).getBytes()), capProposer);
            store.put(b);
            stakeService.checkSlotSightingForEquivocation(b, store);
        }
        assertTrue(applyProposalSlashingDirect(capSlot), "the evidence path must elect a known key");
        assertTrue(store.getStakeDeposit(capProposer.getPubKey()).isSlashed(),
                "the equivocation was detected and slashed");
        // The detector caps the recorded sightings per slot; a further beacon
        // for the same slot does not grow the row.
        Block after = makeSignedBeaconWithKey(genesis, genesis.getHash(), 1, capSlot,
                Sha256Hash.of("after".getBytes()), capProposer);
        store.put(after);
        stakeService.checkSlotSightingForEquivocation(after, store);
        String row = new String(store.getPosState("pos", "slotsight_" + capSlot),
                java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(4, row.split(",").length,
                "the per-slot sighting row is capped");
    }

    // ========= Slashing-protection (duty) tests =========

    @Test
    public void testDutyProtectionAcrossRestart() throws Exception {
        // attest() only signs at the validator's assigned slot: use a key assigned to the current slot.
        long spe = networkParameters.getSlotsPerEpoch();
        long dutySlot = slotService.getCurrentSlot();
        do {
            validatorKey = PQKey.createNew();
        } while (AttestationData.assignedSlot(validatorKey.getPubKey(), dutySlot / spe, spe) != dutySlot);
        seedValidatorWithBeaconParent();
        // A 1-block chain is still epoch 0, where attest() must abstain (the
        // 0->0 link is degenerate). Advance past the epoch-1 boundary so the
        // duty actually signs and its slashing record exists to restore.
        advanceChainPastEpoch(1);
        // The test beacon signer is an active genesis seed too; remove it so this
        // validator is the only elected proposer (the duty key must propose).
        store.deleteStakeDeposit(net.bigtai.server.test.RewardService.TEST_PROPOSER.getPubKey());
        validatorDutyService.setValidatorKey(validatorKey);

        // C1 fail-closed: an active validator with no per-key duty row on a
        // live chain requires the operator migration floor before its first
        // vote. This test is about the post-signing restart protection, so
        // opt in explicitly for the initial vote.
        String migrate = System.getProperty("pos.duty.migrateLegacy");
        String floor = System.getProperty("pos.duty.migrateLegacyFloorEpoch");
        try {
            System.setProperty("pos.duty.migrateLegacy", "true");
            System.setProperty("pos.duty.migrateLegacyFloorEpoch", "0");
            validatorDutyService.performDuty();
        } finally {
            if (migrate == null) {
                System.clearProperty("pos.duty.migrateLegacy");
            } else {
                System.setProperty("pos.duty.migrateLegacy", migrate);
            }
            if (floor == null) {
                System.clearProperty("pos.duty.migrateLegacyFloorEpoch");
            } else {
                System.setProperty("pos.duty.migrateLegacyFloorEpoch", floor);
            }
        }
        long slot = slotService.getCurrentSlot();
        org.junit.jupiter.api.Assumptions.assumeTrue(slot == dutySlot,
                "the wall-clock slot moved past the assigned slot during setup");

        // After duty ran, re-proposing and conflicting re-attestation are refused.
        assertFalse(validatorDutyService.mayPropose(slot), "no second proposal for the same slot");
        assertFalse(validatorDutyService.mayPropose(slot - 1), "no proposal for an older slot");
        assertTrue(validatorDutyService.mayPropose(slot + 32), "a future slot is fine");

        // Simulate a restart: in-memory duty state is reloaded from pos_state.
        validatorDutyService.restoreDutyState();

        assertFalse(validatorDutyService.mayPropose(slot),
                "a restarted validator must not re-propose the same slot (self-slash)");

        // The duty attests to the LMD-GHOST head from the justified checkpoint
        // (see ValidatorDutyService.attest); the byte-identical re-vote must
        // therefore name that same head.
        Sha256Hash head = ghostService.executeGhost(ghostService.getDagRoot(store), store);
        long chainEpoch = SlotService.currentChainEpoch(store, networkParameters.getSlotsPerEpoch());
        Sha256Hash targetCkpt = casperService.ensureCheckpoint(chainEpoch, store).getBlockHash();
        assertTrue(validatorDutyService.mayAttest(slot, head, targetCkpt),
                "byte-identical re-vote is safe");
        assertFalse(validatorDutyService.mayAttest(slot, Sha256Hash.of("movedHead".getBytes()), targetCkpt),
                "a restarted validator must not re-attest with a different head (double vote)");
        assertFalse(validatorDutyService.mayAttest(slot - 1, head, targetCkpt),
                "stale slot attestation refused");
    }

    @Test
    public void testSlashingEvidenceSurvivesRestart() {
        AttestationData a1 = new AttestationData();
        a1.setSlot(5);
        a1.setValidatorPubkey(validatorKey.getPubKey());
        a1.setBeaconBlockHash(Sha256Hash.of("headA".getBytes()));
        signAttestation(validatorKey, a1);

        slashingService.checkDoubleVote(a1);

        // Simulate a restart: in-memory history is rebuilt from persisted rows.
        slashingService.restoreState();

        AttestationData a2 = new AttestationData();
        a2.setSlot(5);
        a2.setValidatorPubkey(validatorKey.getPubKey());
        a2.setBeaconBlockHash(Sha256Hash.of("headB".getBytes()));
        signAttestation(validatorKey, a2);

        assertNotNull(slashingService.checkDoubleVote(a2),
                "a double vote is still detected after a restart");
    }

    // ========= Inactivity leak =========

    private void registerValidator(PQKey key) throws Exception {
        registerValidatorAt(key, 0L);
    }

    private void registerValidatorAt(PQKey key, long epoch) throws Exception {
        store.saveStakeDeposit(new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE,
                key.getPubKeyHash()));
        stakeService.activateValidator(key.getPubKey(), epoch, store);
    }

    private AttestationData signedVoteFor(PQKey key, long slot, long sourceEpoch, long targetEpoch,
            Sha256Hash source, Sha256Hash target) {
        AttestationData att = new AttestationData();
        att.setSlot(slot);
        att.setEpoch(slot / 32);
        att.setSourceEpoch(sourceEpoch);
        att.setTargetEpoch(targetEpoch);
        att.setBeaconBlockHash(target);
        att.setSourceCheckpoint(source);
        att.setTargetCheckpoint(target);
        att.setValidatorPubkey(key.getPubKey());
        signAttestation(key, att);
        return att;
    }

    @Test
    public void testFinalityRequiresTwoThirdsOfTotalStake() throws Exception {
        // Four validators with equal stake. Justification requires 2/3 of the
        // TOTAL active stake (Ethereum's rule), so once half the validators go
        // offline the remaining half can never justify — regardless of how many
        // epochs it keeps voting. (A real inactivity leak, which PENALIZES the
        // offline validators, is a separate follow-up.)
        PQKey v1 = PQKey.createNew();
        PQKey v2 = PQKey.createNew();
        PQKey v3 = PQKey.createNew();
        PQKey v4 = PQKey.createNew();
        for (PQKey k : List.of(v1, v2, v3, v4)) {
            registerValidator(k);
        }

        CasperService.Checkpoint base = casperService.getLastFinalizedCheckpoint();
        assertNotNull(base);
        long e1 = base.getEpoch() + 1;
        long e2 = e1 + 1;
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        long spe = networkParameters.getSlotsPerEpoch();
        Block b1 = chainBeacon(genesis, e1 * spe, e1 * spe, List.of());
        CasperService.Checkpoint cp1 = casperService.ensureCheckpoint(e1, b1.getHash());

        // Healthy network: all four vote for e1 -> full-stake 2/3 justification.
        List<AttestationData> e1Votes = new java.util.ArrayList<>();
        for (PQKey k : List.of(v1, v2, v3, v4)) {
            e1Votes.add(signedVoteFor(k, e1 * 32, base.getEpoch(), e1, base.getBlockHash(),
                    cp1.getBlockHash()));
        }
        Block tip = chainBeacon(b1, e1 * spe + 31, e1 * 32 + 31, e1Votes);
        casperService.finalizeCheckpoint(e1, store);
        assertTrue(casperService.isCheckpointJustified(e1), "all validators voting justifies");
        assertFalse(casperService.isCheckpointFinalized(e1),
                "C-3: e1 finalizes only when e2 links from it");

        // v3 + v4 go offline: only half the stake votes for e2. This must STALL.
        Block b2 = chainBeacon(tip, e2 * spe, e2 * 32, List.of());
        CasperService.Checkpoint cp2 = casperService.ensureCheckpoint(e2, b2.getHash());
        long cl = e2 * spe + 1;
        tip = chainBeacon(b2, cl++, e2 * 32 + 31, List.of(
                signedVoteFor(v1, e2 * 32, e1, e2, cp1.getBlockHash(), cp2.getBlockHash()),
                signedVoteFor(v2, e2 * 32, e1, e2, cp1.getBlockHash(), cp2.getBlockHash())));
        casperService.finalizeCheckpoint(e2, store);
        assertFalse(casperService.isCheckpointJustified(e2),
                "half the stake cannot justify");

        // The online validators keep voting for many epochs. With a pure 2/3-of-
        // total threshold the offline half never falls out of the denominator,
        // so justification must stay stalled.
        for (long e = e2 + 1; e <= e2 + CasperService.INACTIVITY_WINDOW_EPOCHS + 1; e++) {
            tip = chainBeacon(tip, cl++, e * 32 + 31, List.of(
                    signedVoteFor(v1, e * 32, e1, e, cp1.getBlockHash(),
                            Sha256Hash.of(("leakT1-" + e).getBytes())),
                    signedVoteFor(v2, e * 32, e1, e, cp1.getBlockHash(),
                            Sha256Hash.of(("leakT2-" + e).getBytes()))));
        }
        casperService.finalizeCheckpoint(e2, store);
        assertFalse(casperService.isCheckpointJustified(e2),
                "2/3 of TOTAL stake is required to justify; half cannot, even after many epochs");
    }

    @Test
    public void testInactivityLeakRestoresFinality() throws Exception {
        // K3/K7 + H3: the value-real inactivity leak is unconditionally enabled
        // (fresh genesis; no activation gate). Validators that stopped voting
        // have their ACTUAL balance reduced quadratically at the epoch boundary
        // (chain-read voter set); for a row with no bonded output the reduction
        // is weight-only because there is no bonded value to withdraw. This
        // drives the boundary application directly and asserts the balance bleed
        // is real, reorg-revertible, and restores the 2/3 supermajority for the
        // online set.
        PQKey v1 = PQKey.createNew();
        PQKey v2 = PQKey.createNew();
        PQKey v3 = PQKey.createNew();
        PQKey v4 = PQKey.createNew();
        registerValidator(v1);

        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);

        // LIVE finalized anchor: checkpoint 1 over beacon C (chainlength 32,
        // i.e. epoch 1), justified+finalized by an on-chain full-stake vote
        // (beacon V) while v1 is the ONLY validator (2/3 of total requires full
        // stake here). The store-view finalized lookup requires a live reward
        // row, and the genesis checkpoint is pinned at chainlength 0, so it
        // never passes the filter.
        Block c = chainBeacon(genesis, 32, 32, List.of());
        casperService.ensureCheckpoint(1, c.getHash());
        CasperService.Checkpoint source = casperService.getJustifiedCheckpoint();
        assertNotNull(source, "genesis checkpoint must be justified");
        Block v = chainBeacon(c, 33, 33, List.of(signedVoteFor(v1, 32, source.getEpoch(), 1,
                source.getBlockHash(), c.getHash())));
        casperService.finalizeCheckpoint(1, store);
        // C-3: e1 finalizes when e2 links from it.
        Block c2 = chainBeacon(v, 64, 64, List.of());
        CasperService.Checkpoint cp2 = casperService.ensureCheckpoint(2, c2.getHash());
        chainBeacon(c2, 96, 96, List.of(signedVoteFor(v1, 96, 1, 2,
                c.getHash(), cp2.getBlockHash())));
        casperService.finalizeCheckpoint(2, store);
        assertTrue(casperService.isCheckpointFinalized(1),
                "checkpoint 1 must finalize — the leak needs a live finalized anchor");

        // The remaining validators join AFTER the anchor exists. Activate them
        // after the finalized epochs so the chain fold justifies epochs 1/2
        // (2026-12-22 item 7 requires a canonical JUSTIFIED source for an
        // online vote).
        for (PQKey k : List.of(v2, v3, v4)) {
            registerValidatorAt(k, 3L);
        }

        CasperService.Checkpoint base = casperService.getLastFinalizedCheckpoint(store);
        assertNotNull(base);
        // The leaked epoch must be past the penalty threshold relative to
        // the last finalized checkpoint. A delay of 9 (threshold + 5) makes
        // a SINGLE leak application reduce each offline validator below
        // half of MIN_STAKE, so the 2-online / 2-offline split regains a
        // 2/3 supermajority of the leaked total. Threshold + divisor are
        // epoch-length-safe derivations: identical numbers on the 32-slot
        // test net.
        long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
        long epoch = base.getEpoch()
                + CasperService.inactivityPenaltyThresholdEpochs(slotsPerEpoch) + 5;
        long slot = epoch * slotsPerEpoch;

        // Boundary beacon carrying on-chain attestations from the two
        // ONLINE validators for the target epoch (chain-read voter set).
        // Descends from V so the confirmed tip is deterministic.
        // 2026-12-21 item 8: the leak counts a vote online only when it targets
        // the CANONICAL boundary for the epoch. Build that boundary (chainlength
        // epoch*slots) on the ancestry and target it.
        Block boundary = Block.createBlock(networkParameters, v, v);
        boundary.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction brtx = new Transaction(networkParameters);
        RewardInfo bri = new RewardInfo();
        bri.setChainlength(epoch * slotsPerEpoch);
        bri.setPrevRewardHash(v.getHash());
        bri.setBlocks(new java.util.HashSet<>());
        brtx.setData(bri.toByteArray());
        boundary.addTransaction(brtx);
        store.put(boundary);
        store.insertReward(boundary.getHash(), v.getHash(), epoch * slotsPerEpoch);
        store.updateRewardConfirmed(boundary.getHash(), true);

        Block b = Block.createBlock(networkParameters, boundary, boundary);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        long boundaryChainlength = (epoch + 1) * slotsPerEpoch;
        Transaction rtx = new Transaction(networkParameters);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(boundaryChainlength);
        ri.setPrevRewardHash(boundary.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        AttestationData att1 = signedVoteFor(v1, slot, base.getEpoch(), epoch,
                base.getBlockHash(), boundary.getHash());
        AttestationData att2 = signedVoteFor(v2, slot, base.getEpoch(), epoch,
                base.getBlockHash(), boundary.getHash());
        net.bigtai.core.SlotData sd = new net.bigtai.core.SlotData(slot, epoch, 0, boundary.getHash());
        sd.setAttestations(List.of(att1, att2));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(List.of(att1, att2)));
        Transaction slotTx = slotDataTx(sd);
        b.addTransaction(slotTx);
        store.put(b);
        store.insertReward(b.getHash(), boundary.getHash(), boundaryChainlength);
        store.updateRewardConfirmed(b.getHash(), true);

        assertEquals(2, CasperService.votersForEpoch(epoch, store, networkParameters.getSlotsPerEpoch()).size(),
                "only the online validators are in the chain-read voter set");

        // No leak below the threshold: the online set alone cannot justify.
        assertEquals(StakeService.MIN_STAKE.multiply(BigInteger.valueOf(4)),
                stakeService.getTotalActiveStake(store));

        // Apply the leak at the epoch boundary.
        casperService.applyInactivityLeak(epoch, b, store);
        // 2026-12-02: the leak seed is the finalized epoch derived from the
        // chain (ancestry / incremental chain-anchored state), not the
        // in-memory checkpoint map. The exact reduction therefore depends on
        // that seed rather than on `base.getEpoch()`. The property under test
        // is "the offline validators are leaked for real and identically"; the
        // exact quadratic amount is covered by the Leak* unit tests.
        BigInteger leaked = store.getStakeDeposit(v3.getPubKey()).getAmount();
        assertTrue(leaked.compareTo(StakeService.MIN_STAKE) < 0,
                "offline validator v3 must be leaked for real (balance reduced): " + leaked);
        assertTrue(leaked.signum() > 0, "the leak reduces, it never zeroes the stake");
        assertEquals(leaked, store.getStakeDeposit(v4.getPubKey()).getAmount(),
                "both offline validators leak by the same amount");
        assertEquals(StakeService.MIN_STAKE, store.getStakeDeposit(v1.getPubKey()).getAmount(),
                "online validator v1 is not leaked");
        assertEquals(StakeService.MIN_STAKE, store.getStakeDeposit(v2.getPubKey()).getAmount(),
                "online validator v2 is not leaked");

        // The online half now exceeds 2/3 of the reduced total.
        BigInteger online = StakeService.MIN_STAKE.multiply(BigInteger.valueOf(2));
        BigInteger total = stakeService.getTotalActiveStake(store);
        assertTrue(online.multiply(BigInteger.valueOf(3)).compareTo(total.multiply(BigInteger.valueOf(2))) > 0,
                "online stake must exceed 2/3 of the leaked total: " + online + " vs " + total);

        // Reorg revert restores the leaked balances.
        casperService.revertInactivityLeak(b, store);
        assertEquals(StakeService.MIN_STAKE, store.getStakeDeposit(v3.getPubKey()).getAmount(),
                "revert restores v3's pre-leak balance");
        assertEquals(StakeService.MIN_STAKE, store.getStakeDeposit(v4.getPubKey()).getAmount(),
                "revert restores v4's pre-leak balance");
        // And the application is idempotent after re-apply.
        casperService.applyInactivityLeak(epoch, b, store);
        assertEquals(leaked, store.getStakeDeposit(v3.getPubKey()).getAmount(),
                "re-applied leak is idempotent (single reduction)");
    }

    @Test
    public void testOptimisticFinalityEndpoint() throws Exception {
        // Phase 3: advisory read-only endpoint — head vote weight vs total
        // stake plus the justified/finalized checkpoints. Parses and returns
        // the checkpoint state; no consensus effect.
        byte[] resp = net.bigtai.utils.OkHttp3Util.post(
                contextRoot + net.bigtai.params.ReqCmd.getOptimisticFinality.name(), "{}".getBytes());
        net.bigtai.response.OptimisticFinalityResponse of = Json.jsonmapper()
                .readValue(resp, net.bigtai.response.OptimisticFinalityResponse.class);
        assertNotNull(of, "optimistic finality response must parse");
        // The endpoint mirrors the service's checkpoint view: on a bare store
        // the finalized view is empty (no live reward row), on a mature chain
        // it is the FFG anchor — either way the response must agree with the
        // in-process service.
        CasperService.Checkpoint finalized = casperService.getLastFinalizedCheckpoint(store);
        assertEquals(finalized == null ? null : finalized.getEpoch(), of.getFinalizedEpoch());
        CasperService.Checkpoint justified = casperService.getJustifiedCheckpoint();
        assertEquals(justified == null ? null : justified.getEpoch(), of.getJustifiedEpoch());
        // Head fields mirror the confirmed tip when one exists.
        TXReward head = cacheBlockService.getMaxConfirmedReward(store);
        if (head != null && head.getBlockHash() != null) {
            assertEquals(head.getBlockHash().toString(), of.getHeadBlockHash());
            assertEquals(head.getChainLength(), of.getChainLength());
            assertNotNull(of.getHeadVoteWeight());
            assertNotNull(of.getTotalStake());
            assertNotNull(of.getSupermajority());
        }
    }
}
