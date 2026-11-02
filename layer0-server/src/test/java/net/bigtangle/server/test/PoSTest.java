package net.bigtangle.server.test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import net.bigtangle.core.AttestationData;
import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.Coin;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.RewardInfo;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.SlotData;
import net.bigtangle.core.StakeRecord;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.TXReward;
import net.bigtangle.core.UTXO;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.core.Utils;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.service.CasperService;
import net.bigtangle.server.service.FeeService;
import net.bigtangle.server.service.GhostService;
import net.bigtangle.server.service.RandaoService;
import net.bigtangle.server.service.SlashingService;
import net.bigtangle.server.service.SlotService;
import net.bigtangle.server.service.StakeService;
import net.bigtangle.server.service.StoreService;
import net.bigtangle.utils.Json;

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
    private net.bigtangle.server.service.ValidatorDutyService validatorDutyService;

        @Autowired
        private net.bigtangle.server.service.PosActivityService posActivityService;

    private PQKey validatorKey;

        @Test
        public void testOnDemandWithdrawalIsTrackedAndReversible() throws Exception {
                long previousActivation = net.bigtangle.server.service.OnDemandConsensus.activationHeight();
                boolean wasEnabled = posActivityService.isEnabled();
                try {
                        net.bigtangle.server.service.OnDemandConsensus.configure(2);
                        org.springframework.test.util.ReflectionTestUtils.setField(posActivityService, "enabled", true);
                        makeRewardBlock();
                        StakeRecord exiting = new StakeRecord(validatorKey.getPubKey(), StakeService.MIN_STAKE, new byte[32]);
                        store.saveStakeDeposit(exiting);
                        store.updateStakeExit(validatorKey.getPubKey(), 0);
                        assertEquals(net.bigtangle.server.service.PosActivityService.State.DRAINING,
                                        posActivityService.evaluate(store).state());
                        Block proposal = slotService.proposeBeaconBlock(slotService.getCurrentSlot(), RewardService.TEST_PROPOSER, store);
                        assertNotNull(proposal);
                        blockGraph.updateChain(false);
                        assertTrue(store.getRewardConfirmed(proposal.getHash()));
                        assertNull(store.getStakeDeposit(validatorKey.getPubKey()));
                        assertTrue(net.bigtangle.server.service.OnDemandConsensus.hasLifecycleChanges(proposal.getHash(), store));
                        assertEquals(net.bigtangle.server.service.PosActivityService.State.DRAINING,
                                        posActivityService.evaluate(store).state());
                        net.bigtangle.server.service.OnDemandConsensus.revertLifecycle(proposal.getHash(), store);
                        StakeRecord restored = store.getStakeDeposit(validatorKey.getPubKey());
                        assertNotNull(restored);
                        assertTrue(restored.isExiting());
                        assertEquals(0, restored.getWithdrawableEpoch());
                        assertEquals(exiting.getAmount(), restored.getAmount());
                } finally {
                        net.bigtangle.server.service.OnDemandConsensus.configure(previousActivation);
                        org.springframework.test.util.ReflectionTestUtils.setField(posActivityService, "enabled", wasEnabled);
                }
        }

        @Test
        public void testOnDemandSnapshotsStayBoundToTheirParent() throws Exception {
                long previousActivation = net.bigtangle.server.service.OnDemandConsensus.activationHeight();
                try {
                        net.bigtangle.server.service.OnDemandConsensus.configure(2);
                        Block parent = makeRewardBlock();
                        byte[] frozen = store.getPosState("ondemand", "snapshot_" + parent.getHash());
                        store.saveStakeDeposit(new StakeRecord(validatorKey.getPubKey(), StakeService.MIN_STAKE, new byte[32]));
                            store.updateStakeActivation(validatorKey.getPubKey(), 0);
                        net.bigtangle.server.service.OnDemandConsensus.recordSnapshot(parent, networkParameters.getSlotsPerEpoch(), store);
                        assertArrayEquals(frozen, store.getPosState("ondemand", "snapshot_" + parent.getHash()));
                        assertEquals(1, net.bigtangle.server.service.OnDemandConsensus.snapshot(parent.getHash(), store).validators().size());
                        Block sibling = networkParameters.getDefaultSerializer().makeBlock(parent.bitcoinSerialize());
                            sibling.setTime(sibling.getTimeSeconds() + 1);
                        net.bigtangle.server.service.OnDemandConsensus.recordSnapshot(sibling, networkParameters.getSlotsPerEpoch(), store);
                        assertEquals(2, net.bigtangle.server.service.OnDemandConsensus.snapshot(sibling.getHash(), store).validators().size());
                        store.deletePosState("ondemand", "snapshot_" + parent.getHash());
                        assertThrows(net.bigtangle.exception.BlockStoreException.class,
                                        () -> net.bigtangle.server.service.OnDemandConsensus.proposer(slotService.getCurrentSlot(), parent.getHash(), store));
                } finally {
                        net.bigtangle.server.service.OnDemandConsensus.configure(previousActivation);
                }
        }

    @Test
    public void testOnDemandProposalSettlesFeesAndResumesAfterLongGap() throws Exception {
        long previousActivation = net.bigtangle.server.service.OnDemandConsensus.activationHeight();
        boolean wasEnabled = posActivityService.isEnabled();
        try {
            net.bigtangle.server.service.OnDemandConsensus.configure(2);
            org.springframework.test.util.ReflectionTestUtils.setField(posActivityService, "enabled", true);
            Block parent = makeRewardBlock();
            assertTrue(store.getRewardConfirmed(parent.getHash()));
            assertFalse(net.bigtangle.server.service.OnDemandConsensus.snapshot(parent.getHash(), store)
                    .validators().isEmpty());
            assertEquals(net.bigtangle.server.service.PosActivityService.State.IDLE,
                    posActivityService.evaluate(store).state());

            Block work = batchTransactions(wallet.feeTransaction(null), parent, parent);
            assertNotNull(work);
            assertTrue(posActivityService.evaluate(store).runDuties());
            long slot = slotService.getCurrentSlot();
            Block proposal = slotService.proposeBeaconBlock(slot, RewardService.TEST_PROPOSER, store);
            assertNotNull(proposal);
            RewardInfo reward = new RewardInfo().parseChecked(proposal.getTransactions().get(0).getData());
            assertTrue(reward.getBlocks().contains(work.getHash()));
            BigInteger paid = proposal.getTransactions().stream().skip(1)
                    .flatMap(transaction -> transaction.getOutputs().stream())
                    .map(output -> output.getValue().getValue()).reduce(BigInteger.ZERO, BigInteger::add);
            assertEquals(SlotService.computeFeeSurplus(work, store, networkParameters), paid);
            assertTrue(paid.signum() > 0);
            Block omittedPayout = networkParameters.getDefaultSerializer().makeBlock(proposal.bitcoinSerialize());
            org.springframework.test.util.ReflectionTestUtils.setField(omittedPayout, "transactions",
                    new ArrayList<>(List.of(omittedPayout.getTransactions().get(0),
                            omittedPayout.getTransactions().get(omittedPayout.getTransactions().size() - 1))));
            omittedPayout.invalidateTransactionHashes();
            net.bigtangle.exception.VerificationException omittedReward = assertThrows(
                    net.bigtangle.exception.VerificationException.class,
                    () -> new net.bigtangle.server.service.base.ServiceBaseCheck(serverConfiguration,
                            networkParameters, cacheBlockService, Json.jsonmapper())
                            .checkSolidity(omittedPayout, true, store));
            assertTrue(omittedReward.getMessage().contains("does not match fees"));
            new net.bigtangle.server.service.base.ServiceBaseCheck(serverConfiguration, networkParameters,
                    cacheBlockService, Json.jsonmapper()).checkSolidity(proposal, true, store);
            blockGraph.updateChain(false);
            assertTrue(store.getRewardConfirmed(proposal.getHash()));
            assertEquals(net.bigtangle.server.service.PosActivityService.State.DRAINING,
                    posActivityService.evaluate(store).state());

            org.springframework.test.util.ReflectionTestUtils.setField(posActivityService, "enabled", false);
            Block continuation = slotService.proposeBeaconBlock(slot + 32 * 100,
                    RewardService.TEST_PROPOSER, store);
            assertNotNull(continuation);
            RewardInfo next = new RewardInfo().parseChecked(continuation.getTransactions().get(0).getData());
            assertFalse(next.getBlocks().contains(work.getHash()));
            assertEquals(0, continuation.getTransactions().stream().skip(1)
                    .flatMap(transaction -> transaction.getOutputs().stream()).count());
        } finally {
            net.bigtangle.server.service.OnDemandConsensus.configure(previousActivation);
            org.springframework.test.util.ReflectionTestUtils.setField(posActivityService, "enabled", wasEnabled);
        }
    }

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

        @Test
        public void testOnDemandWorkFinalizesThenIdlesAndWakesAgain() throws Exception {
                long previousActivation = net.bigtangle.server.service.OnDemandConsensus.activationHeight();
                boolean wasEnabled = posActivityService.isEnabled();
                try {
                        net.bigtangle.server.service.OnDemandConsensus.configure(2);
                        org.springframework.test.util.ReflectionTestUtils.setField(posActivityService, "enabled", true);
                        Block parent = makeRewardBlock();
                        Block work = batchTransactions(wallet.feeTransaction(null), parent, parent);
                        assertNotNull(work);
                        long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
                        long startSlot = slotService.getCurrentSlot() - 12 * slotsPerEpoch;
                        long proposalCount = 0;
                        for (long offset = 0; offset < 10 * slotsPerEpoch; offset++) {
                                long slot = startSlot + offset;
                                TXReward tip = store.getMaxConfirmedReward();
                                long chainEpoch = tip.getChainLength() / slotsPerEpoch;
                                long target = casperService.highestConfirmableEpoch(store, chainEpoch);
                                CasperService.Checkpoint source = casperService.getJustifiedCheckpoint(store);
                                if (source != null && target > source.getEpoch()
                                                && slot == AttestationData.assignedSlot(RewardService.TEST_PROPOSER.getPubKey(),
                                                                slot / slotsPerEpoch, slotsPerEpoch)) {
                                        AttestationData vote = new AttestationData();
                                        vote.setSlot(slot);
                                        vote.setEpoch(slot / slotsPerEpoch);
                                        vote.setSourceEpoch(source.getEpoch());
                                        vote.setTargetEpoch(target);
                                        vote.setSourceCheckpoint(source.getBlockHash());
                                        vote.setTargetCheckpoint(casperService.ensureCheckpoint(target, store).getBlockHash());
                                        vote.setBeaconBlockHash(tip.getBlockHash());
                                        vote.setValidatorPubkey(RewardService.TEST_PROPOSER.getPubKey());
                                        vote.setSignature(RewardService.TEST_PROPOSER.sign(vote.getMessageHash()).serialize());
                                        casperService.processVote(vote, store);
                                }
                                Block proposal = slotService.proposeBeaconBlock(slot, RewardService.TEST_PROPOSER, store);
                                if (proposal == null) {
                                        assertEquals(net.bigtangle.server.service.PosActivityService.State.IDLE,
                                                        posActivityService.evaluate(store).state());
                                        break;
                                }
                                proposalCount++;
                                blockGraph.updateChain(false);
                                assertTrue(store.getRewardConfirmed(proposal.getHash()), "proposal did not confirm at " + offset);
                                casperService.finalizeCheckpoint(Math.max(0,
                                                store.getMaxConfirmedReward().getChainLength() / slotsPerEpoch - 1), store);
                        }
                        assertTrue(proposalCount > slotsPerEpoch, "work must be drained through checkpoint finality");
                        assertEquals(net.bigtangle.server.service.PosActivityService.State.IDLE,
                                        posActivityService.evaluate(store).state());
                        casperService.restoreState();
                            cacheBlockService.evictMaxConfirmedReward();
                            cacheBlockService.evictBlockEvaluation();
                            cacheBlockService.evictBlock();
                        assertEquals(net.bigtangle.server.service.PosActivityService.State.IDLE,
                                        posActivityService.evaluate(store).state());
                        Block tip = store.get(store.getMaxConfirmedReward().getBlockHash());
                        assertNotNull(batchTransactions(wallet.feeTransaction(null), tip, tip));
                        assertEquals(net.bigtangle.server.service.PosActivityService.State.ACTIVE,
                                        posActivityService.evaluate(store).state());
                        assertNotNull(slotService.proposeBeaconBlock(slotService.getCurrentSlot(),
                                        RewardService.TEST_PROPOSER, store));
                } finally {
                        net.bigtangle.server.service.OnDemandConsensus.configure(previousActivation);
                        org.springframework.test.util.ReflectionTestUtils.setField(posActivityService, "enabled", wasEnabled);
                }
        }

    /** Signs an attestation with the validator's ML-DSA key, moved to its assigned slot of the epoch. */
    private void signAttestation(PQKey key, AttestationData att) {
        long spe = networkParameters.getSlotsPerEpoch();
        att.setSlot(AttestationData.assignedSlot(key.getPubKey(), att.getSlot() / spe, spe));
        net.bigtangle.server.service.AttestationSigner.sign(att, key, networkParameters);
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

        net.bigtangle.core.SlotData sd = new net.bigtangle.core.SlotData(slot, epoch, 0,
                Sha256Hash.of("parent".getBytes()));
        sd.setAttestations(List.of(att));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(List.of(att)));

        Block prev = UtilGeneseBlock.createGenesis(networkParameters);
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
        Block c = Block.createBlock(networkParameters, genesis, genesis);
        c.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction crtx = new Transaction(networkParameters);
        RewardInfo cri = new RewardInfo();
        cri.setChainlength(1);
        cri.setPrevRewardHash(genesis.getHash());
        cri.setBlocks(new java.util.HashSet<>());
        crtx.setData(cri.toByteArray());
        c.addTransaction(crtx);
        store.put(c);
        store.insertReward(c.getHash(), genesis.getHash(), 1);
        store.updateRewardConfirmed(c.getHash(), true);

        // Vote beacon V, descending from C, carrying an attestation targeting C.
        Block v = Block.createBlock(networkParameters, c, c);
        v.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction vrtx = new Transaction(networkParameters);
        RewardInfo vri = new RewardInfo();
        vri.setChainlength(2);
        vri.setPrevRewardHash(c.getHash());
        vri.setBlocks(new java.util.HashSet<>());
        vrtx.setData(vri.toByteArray());
        v.addTransaction(vrtx);

        AttestationData att = signedVoteFor(v1, slot, base.getEpoch(), epoch, base.getBlockHash(), c.getHash());
        net.bigtangle.core.SlotData sd = new net.bigtangle.core.SlotData(slot, epoch, 0, c.getHash());
        sd.setAttestations(List.of(att));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(List.of(att)));
        Transaction slotTx = slotDataTx(sd);
        v.addTransaction(slotTx);
        store.put(v);
        store.insertReward(v.getHash(), c.getHash(), 2);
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
        att.setEpoch(slot / 32);
        att.setSourceEpoch(0);
        att.setTargetEpoch(slot / 32);
        att.setBeaconBlockHash(Sha256Hash.of("beacon1".getBytes()));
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
        assertTrue(votes.containsKey(att.getBeaconBlockHash()),
                "ghost votes should contain the attested block");
        assertTrue(votes.get(att.getBeaconBlockHash()) > 0,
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
        try {
            // Simulate the PoS harness config (POS_SLOT_INTERVAL_MS=2000). In
            // production every service reads the same pos.slotIntervalMs, so the
            // slot producer, the far-future gate and the stake activation epoch
            // must all agree on the interval.
            org.springframework.test.util.ReflectionTestUtils
                    .setField(slotService, "slotIntervalMs", 2000L);
            org.springframework.test.util.ReflectionTestUtils
                    .setField(casperService, "slotIntervalMs", 2000L);
            org.springframework.test.util.ReflectionTestUtils
                    .setField(stakeService, "slotIntervalMs", 2000L);

            // The wall-clock epoch must match the slot-derived epoch.
            long slot = slotService.getCurrentSlot();
            long epoch = slotService.getEpochForSlot(slot);
            assertEquals(epoch, slotService.epochAt(System.currentTimeMillis()),
                    "epochAt must use the configured slot interval");

            // A valid attestation for the CURRENT slot must be accepted, not
            // rejected as far-future.
            AttestationData att = new AttestationData();
            att.setSlot(slot);
            att.setEpoch(epoch);
            att.setSourceEpoch(0);
            att.setTargetEpoch(epoch);
            att.setBeaconBlockHash(Sha256Hash.of("beacon-short-slot".getBytes()));
            att.setValidatorPubkey(validatorKey.getPubKey());
            signAttestation(validatorKey, att);

            store.saveStakeDeposit(new StakeRecord(
                    validatorKey.getPubKey(), StakeService.MIN_STAKE,
                    validatorKey.getPubKeyHash()));
            stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

            casperService.processVote(att, store);

            Map<Sha256Hash, Long> votes = store.getSummedAttestationVotes();
            assertTrue(votes.containsKey(att.getBeaconBlockHash()),
                    "current-slot attestation must be accepted, not rejected as far-future");
            assertTrue(votes.get(att.getBeaconBlockHash()) > 0,
                    "vote weight must be positive");

            // A genuinely far-future attestation must STILL be rejected.
            AttestationData farFuture = new AttestationData();
            farFuture.setSlot(slot);
            farFuture.setEpoch(epoch);
            farFuture.setSourceEpoch(0);
            farFuture.setTargetEpoch(epoch + 1000);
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
        Block c1Beacon = chainBeacon(genesis, 1, 32, List.of());
        casperService.ensureCheckpoint(1, c1Beacon.getHash());
        CasperService.Checkpoint source = casperService.getJustifiedCheckpoint();
        assertNotNull(source, "genesis checkpoint must be justified");
        Sha256Hash c1 = c1Beacon.getHash();

        // One active validator with the full MIN_STAKE votes source -> c1 (signed).
        AttestationData att = new AttestationData();
        att.setSlot(64);
        att.setEpoch(2);
        att.setSourceEpoch(source.getEpoch());
        att.setTargetEpoch(1);
        att.setBeaconBlockHash(c1);
        att.setSourceCheckpoint(source.getBlockHash());
        att.setTargetCheckpoint(c1);
        att.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, att);
        chainBeacon(c1Beacon, 2, 95, List.of(att));

        casperService.finalizeCheckpoint(1, store);

        assertTrue(casperService.isCheckpointJustified(1),
                "checkpoint 1 must be justified with full stake voting");
        assertTrue(casperService.isCheckpointFinalized(1),
                "checkpoint 1 must be finalized when its parent is finalized");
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
    public void testSlashingWithdrawableOverwritesOnReconfirmation() throws Exception {
        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), StakeService.MIN_STAKE, validatorKey.getPubKeyHash()));
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        // A SLASHING block for this validator with a valid payload. It needs a
        // real chain parent so its hash (the store-level refund/reporter mint
        // key) is computable.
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

        // The first confirming beacon sets the withdrawable epoch...
        stakeService.applySlashingConfirmed(slashBlock, 10, store);
        StakeRecord slashed = store.getStakeDeposit(validatorKey.getPubKey());
        assertTrue(slashed.isSlashed());
        assertEquals(10 + StakeService.withdrawalDelayEpochs(networkParameters.getSlotsPerEpoch()), slashed.getWithdrawableEpoch());

        // ...and a re-confirming beacon (e.g. after the first beacon was
        // unconfirmed) OVERWRITES it, so a stale epoch can never be frozen by a
        // keep-first guard.
        stakeService.applySlashingConfirmed(slashBlock, 20, store);
        slashed = store.getStakeDeposit(validatorKey.getPubKey());
        assertEquals(20 + StakeService.withdrawalDelayEpochs(networkParameters.getSlotsPerEpoch()), slashed.getWithdrawableEpoch());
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
        seeded.setBlockHash(Sha256Hash.of("stakeblock".getBytes()));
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
        att1.setBeaconBlockHash(Sha256Hash.of("headA".getBytes()));
        att1.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, att1);

        AttestationData att2 = new AttestationData();
        att2.setSlot(5);
        att2.setBeaconBlockHash(Sha256Hash.of("headB".getBytes()));
        att2.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, att2);

        stakeService.submitSlashing(att1, att2, store);

        StakeRecord slashed = store.getStakeDeposit(validatorKey.getPubKey());
        assertTrue(slashed.isSlashed(),
                "validator must be slashed via the consensus SLASHING block");
    }

    @Test
    public void testGradedSlashingMintsRefund() throws Exception {
        // Graded slashing (Ethereum 1/32 penalty): the bonded output is burned,
        // but amount - amount/32 is minted back to the slashed validator as a
        // store-level refund UTXO keyed to the slashing block. Net burn = 1/32,
        // not 100%.
        StakeRecord seeded = new StakeRecord(validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash());
        seeded.setBlockHash(Sha256Hash.of("stakeblock".getBytes()));
        seeded.setTxHash(Sha256Hash.of("staketx".getBytes()));
        store.saveStakeDeposit(seeded);
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        makeRewardBlock();
        mcmcService.update(store);
        blockGraph.confirmDo(store);

        AttestationData att1 = new AttestationData();
        att1.setSlot(5);
        att1.setBeaconBlockHash(Sha256Hash.of("headA".getBytes()));
        att1.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, att1);

        AttestationData att2 = new AttestationData();
        att2.setSlot(5);
        att2.setBeaconBlockHash(Sha256Hash.of("headB".getBytes()));
        att2.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, att2);

        // Build the consensus SLASHING block directly (mirrors
        // submitSlashing) so the block reference is in scope.
        TXReward maxReward = store.getMaxConfirmedReward();
        Block head = store.get(maxReward.getBlockHash());
        Block slashBlock = Block.createBlock(networkParameters, head, head);
        slashBlock.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(StakeService.SLASHING_DATA_CLASS);
        tx.setData(Json.jsonmapper().writeValueAsBytes(Map.of(
                "attestation1", att1, "attestation2", att2)));
        slashBlock.addTransaction(tx);

        stakeService.applySlashingBlock(slashBlock, store);

        StakeRecord slashed = store.getStakeDeposit(validatorKey.getPubKey());
        assertTrue(slashed.isSlashed());

        Sha256Hash mintHash = slashBlock.getTransactions().get(0).getHash();
        UTXO refund = store.getTransactionOutput(slashBlock.getHash(), mintHash, 1);
        assertNotNull(refund, "a refund UTXO must be minted for the slashed bond");
        BigInteger expected = StakeService.MIN_STAKE
                .subtract(StakeService.MIN_STAKE.divide(BigInteger.valueOf(StakeService.SLASH_PENALTY_DIVISOR)));
        assertEquals(expected, refund.getValue().getValue(),
                "refund = amount - amount/32 (net burn is exactly 1/32)");
        assertEquals(slashBlock.getHash(), refund.getBlockHash(),
                "the refund is keyed to the slashing block");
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

        StakeRecord exiting = store.getStakeDeposit(validatorKey.getPubKey());
        assertNotNull(exiting);
        assertTrue(exiting.isExiting(), "validator must be marked exiting");
        assertFalse(exiting.isSlashed(), "voluntary exit must NOT mark slashed");
        // The withdrawable epoch is set at CONFIRMATION (from the confirming
        // beacon's chain epoch), not at save; here it is still pending.
        assertTrue(exiting.getWithdrawableEpoch() < 0, "withdrawable epoch is set at confirmation");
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
        store.saveStakeDeposit(new StakeRecord(
                validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash()));
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);

        Sha256Hash headA = Sha256Hash.of("headA".getBytes());
        Sha256Hash headB = Sha256Hash.of("headB".getBytes());
        long stake = StakeService.MIN_STAKE.longValue();

        // The confirmed head is commonly unchanged between slots: re-votes for
        // the same head must be idempotent, not additive.
        ghostService.processAttestation(vote(1, headA), store);
        ghostService.processAttestation(vote(2, headA), store);
        ghostService.processAttestation(vote(3, headA), store);
        assertEquals(stake, ghostService.getForkChoiceVotes().get(headA).longValue(),
                "re-votes for the same head must not accumulate weight");

        // Switching the head retracts the old weight completely.
        ghostService.processAttestation(vote(4, headB), store);
        assertNull(ghostService.getForkChoiceVotes().get(headA),
                "retracted head must lose the weight");
        assertEquals(stake, ghostService.getForkChoiceVotes().get(headB).longValue());

        // Persisted state agrees with memory (one latest row per validator).
        Map<Sha256Hash, Long> summed = store.getSummedAttestationVotes();
        assertNull(summed.get(headA), "retracted vote must be deleted from the store");
        assertEquals(stake, summed.get(headB).longValue());
    }

    private AttestationData vote(long slot, Sha256Hash head) {
        AttestationData att = new AttestationData();
        att.setSlot(slot);
        att.setEpoch(slot / 32);
        att.setSourceEpoch(0);
        att.setTargetEpoch(slot / 32);
        att.setBeaconBlockHash(head);
        att.setValidatorPubkey(validatorKey.getPubKey());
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
        return net.bigtangle.core.Address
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

        Map<String, BigInteger> plan = net.bigtangle.server.service.EpochRewardService
                .planEpochRewards(BigInteger.valueOf(1000), vals, null, networkParameters);

        assertEquals(BigInteger.valueOf(166), plan.get(rewardAddress(v1)), "pro-rata share 100/600");
        assertEquals(BigInteger.valueOf(333), plan.get(rewardAddress(v2)), "pro-rata share 200/600");
        assertEquals(BigInteger.valueOf(501), plan.get(rewardAddress(v3)),
                "last validator receives the rounding remainder");
        assertEquals(BigInteger.valueOf(1000),
                plan.values().stream().reduce(BigInteger.ZERO, BigInteger::add),
                "the split must conserve the pool exactly");

        // Determinism: same inputs -> identical plan (proposer and validators agree).
        assertEquals(plan, net.bigtangle.server.service.EpochRewardService
                .planEpochRewards(BigInteger.valueOf(1000), vals, null, networkParameters));

        // Theft detection: moving a single unit to another validator breaks equality.
        Map<String, BigInteger> stolen = new java.util.LinkedHashMap<>(plan);
        stolen.put(rewardAddress(v1), plan.get(rewardAddress(v1)).add(BigInteger.ONE));
        stolen.put(rewardAddress(v3), plan.get(rewardAddress(v3)).subtract(BigInteger.ONE));
        assertNotEquals(plan, stolen, "a manipulated split must differ from the plan");

        // Empty/zero cases.
        assertTrue(net.bigtangle.server.service.EpochRewardService
                .planEpochRewards(BigInteger.ZERO, vals, null, networkParameters).isEmpty());
        assertTrue(net.bigtangle.server.service.EpochRewardService
                .planEpochRewards(BigInteger.valueOf(1000), List.of(), null, networkParameters).isEmpty());

        // Voter filter: only validators in the voters set are paid.
        java.util.Set<String> voters = java.util.Set.of(Utils.HEX.encode(v1.getPubKey()));
        Map<String, BigInteger> filtered = net.bigtangle.server.service.EpochRewardService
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
        Block b1 = chainBeacon(genesis, 1, e1 * 32, List.of());
        Block b2 = chainBeacon(b1, 2, e2 * 32, List.of());
        CasperService.Checkpoint cp1 = casperService.ensureCheckpoint(e1, b1.getHash());
        CasperService.Checkpoint cp2 = casperService.ensureCheckpoint(e2, b2.getHash());

        // Vote for epoch e1, THEN for epoch e2. With latest-vote-only accounting
        // the second vote would erase the first; per-epoch records must keep it.
        chainBeacon(b2, 3, e2 * 32 + 31, List.of(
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
        Block b1 = chainBeacon(genesis, 1, e1 * 32, List.of());
        CasperService.Checkpoint cp1 = casperService.ensureCheckpoint(e1, b1.getHash());

        // Epoch e1 justifies and finalizes (parent = finalized base).
        Block v1 = chainBeacon(b1, 2, e1 * 32 + 31, List.of(
                signedVote(e1 * 32, base.getEpoch(), e1, base.getBlockHash(), cp1.getBlockHash())));
        casperService.finalizeCheckpoint(e1, store);
        assertTrue(casperService.isCheckpointFinalized(e1));

        // Epoch e2 NEVER justifies (no votes, no checkpoint). Epoch e3
        // justifies (source = e1), but its parent (epoch e2) is not finalized:
        // with a strict finalized-parent rule, finalization would stall here.
        Block b3 = chainBeacon(v1, 3, e3 * 32, List.of());
        CasperService.Checkpoint cp3 = casperService.ensureCheckpoint(e3, b3.getHash());
        Block v3 = chainBeacon(b3, 4, e3 * 32 + 31, List.of(
                signedVote(e3 * 32, e1, e3, cp1.getBlockHash(), cp3.getBlockHash())));
        casperService.finalizeCheckpoint(e3, store);
        assertTrue(casperService.isCheckpointJustified(e3));
        assertFalse(casperService.isCheckpointFinalized(e3),
                "epoch e3 cannot finalize while its parent never justified");

        // Epoch e4 justifies with source = epoch e3: the consecutive-epoch
        // supermajority link finalizes epoch e3, and epoch e4 follows.
        Block b4 = chainBeacon(v3, 5, e4 * 32, List.of());
        CasperService.Checkpoint cp4 = casperService.ensureCheckpoint(e4, b4.getHash());
        chainBeacon(b4, 6, e4 * 32 + 31, List.of(
                signedVote(e4 * 32, e3, e4, cp3.getBlockHash(), cp4.getBlockHash())));
        casperService.finalizeCheckpoint(e4, store);
        assertTrue(casperService.isCheckpointJustified(e4));
        assertTrue(casperService.isCheckpointFinalized(e3),
                "the consecutive link must finalize the justified parent (recovery)");
        assertTrue(casperService.isCheckpointFinalized(e4),
                "finality resumes after a skipped epoch");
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
        List<StakeRecord> sel = SlotService.selectionValidators(320, store, networkParameters.getSlotsPerEpoch()); // 320/32 - 2 = 8
        assertFalse(sel.isEmpty(), "empty snapshot must fall back to the live set");
        assertTrue(Arrays.equals(sel.get(0).getPubkey(), validatorKey.getPubKey()));
    }

    // ========= Withdrawal processing =========

    @Test
    public void testProcessWithdrawals() throws Exception {
        registerValidator();
        store.updateStakeExit(validatorKey.getPubKey(), 5);

        stakeService.processWithdrawals(4, store);
        assertNotNull(store.getStakeDeposit(validatorKey.getPubKey()),
                "not yet withdrawable before the withdrawable epoch");

        stakeService.processWithdrawals(5, store);
        assertNull(store.getStakeDeposit(validatorKey.getPubKey()),
                "bond released once the chain reaches the withdrawable epoch");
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
        net.bigtangle.core.SlotData sd = new net.bigtangle.core.SlotData(slot, slot / 32, 0, parentHash);
        sd.setProposerSignature(signer.sign(sd.getMessageHash()).serialize());
        Transaction slotTx = slotDataTx(sd);
        b.addTransaction(slotTx);
        return b;
    }

    private void seedValidatorWithBeaconParent() throws Exception {
        StakeRecord seeded = new StakeRecord(validatorKey.getPubKey(), StakeService.MIN_STAKE,
                validatorKey.getPubKeyHash());
        seeded.setBlockHash(Sha256Hash.of("stakeblock".getBytes()));
        seeded.setTxHash(Sha256Hash.of("staketx".getBytes()));
        store.saveStakeDeposit(seeded);
        stakeService.activateValidator(validatorKey.getPubKey(), 0, store);
        makeRewardBlock();
        mcmcService.update(store);
        blockGraph.confirmDo(store);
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

        long slot = 10_000L;
        net.bigtangle.core.SlotData sd1 = new net.bigtangle.core.SlotData(slot, slot / 32, 0,
                Sha256Hash.of("parentA".getBytes()));
        sd1.setProposerSignature(validatorKey.sign(sd1.getMessageHash()).serialize());
        net.bigtangle.core.SlotData sd2 = new net.bigtangle.core.SlotData(slot, slot / 32, 0,
                Sha256Hash.of("parentB".getBytes()));
        sd2.setProposerSignature(validatorKey.sign(sd2.getMessageHash()).serialize());

        assertTrue(StakeService.isProposalEquivocation(sd1, sd2, validatorKey.getPubKey()),
                "two different signed SlotDatas for one slot are equivocation");

        net.bigtangle.core.SlotData sdOtherSlot = new net.bigtangle.core.SlotData(slot + 1,
                (slot + 1) / 32, 0, Sha256Hash.of("parentA".getBytes()));
        sdOtherSlot.setProposerSignature(validatorKey.sign(sdOtherSlot.getMessageHash()).serialize());
        assertFalse(StakeService.isProposalEquivocation(sd1, sdOtherSlot, validatorKey.getPubKey()),
                "different slots are not equivocation");
        assertFalse(StakeService.isProposalEquivocation(sd1, sd1, validatorKey.getPubKey()),
                "identical content is not equivocation");
        assertFalse(StakeService.isProposalEquivocation(sd1, sd2, PQKey.createNew().getPubKey()),
                "signatures under another key prove nothing");

        stakeService.submitProposalSlashing(sd1, sd2, store);
        StakeRecord slashed = store.getStakeDeposit(validatorKey.getPubKey());
        assertTrue(slashed.isSlashed(),
                "validator must be slashed via the consensus proposal-equivocation block");
    }

    @Test
    public void testSlotSightingDetectsEquivocation() throws Exception {
        seedValidatorWithBeaconParent();
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);

        long slot = 10_100L;
        Block b1 = makeSignedBeacon(genesis, genesis.getHash(), 1, slot, Sha256Hash.of("pA".getBytes()));
        store.put(b1);
        stakeService.checkSlotSightingForEquivocation(b1, store);
        assertFalse(store.getStakeDeposit(validatorKey.getPubKey()).isSlashed(),
                "a single beacon for a slot is not an equivocation");

        Block b2 = makeSignedBeacon(genesis, genesis.getHash(), 1, slot, Sha256Hash.of("pB".getBytes()));
        store.put(b2);
        stakeService.checkSlotSightingForEquivocation(b2, store);
        assertTrue(store.getStakeDeposit(validatorKey.getPubKey()).isSlashed(),
                "a second, different beacon for the same slot must slash the proposer");
    }

    @Test
    public void testSightingIgnoresForgedBeaconsAndCaps() throws Exception {
        seedValidatorWithBeaconParent();
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);

        // A beacon whose SlotData is signed by a NON-elected key is never recorded.
        long forgedSlot = 20_100L;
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
        long capSlot = 20_200L;
        for (int i = 1; i <= 5; i++) {
            Block b = makeSignedBeacon(genesis, genesis.getHash(), 1, capSlot,
                    Sha256Hash.of(("cap" + i).getBytes()));
            store.put(b);
            stakeService.checkSlotSightingForEquivocation(b, store);
        }
        String row = new String(store.getPosState("pos", "slotsight_" + capSlot),
                java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(2, row.split(",").length,
                "sightings stop once the equivocating proposer is slashed (out of the active set)");
        assertTrue(store.getStakeDeposit(validatorKey.getPubKey()).isSlashed(),
                "the equivocation was detected and slashed");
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
        validatorDutyService.setValidatorKey(validatorKey);

        validatorDutyService.performDuty();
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
        store.saveStakeDeposit(new StakeRecord(key.getPubKey(), StakeService.MIN_STAKE,
                key.getPubKeyHash()));
        stakeService.activateValidator(key.getPubKey(), 0, store);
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
        Block b1 = chainBeacon(genesis, 1, e1 * 32, List.of());
        CasperService.Checkpoint cp1 = casperService.ensureCheckpoint(e1, b1.getHash());

        // Healthy network: all four vote for e1 -> full-stake 2/3 justification.
        List<AttestationData> e1Votes = new java.util.ArrayList<>();
        for (PQKey k : List.of(v1, v2, v3, v4)) {
            e1Votes.add(signedVoteFor(k, e1 * 32, base.getEpoch(), e1, base.getBlockHash(),
                    cp1.getBlockHash()));
        }
        Block tip = chainBeacon(b1, 2, e1 * 32 + 31, e1Votes);
        casperService.finalizeCheckpoint(e1, store);
        assertTrue(casperService.isCheckpointJustified(e1), "all validators voting justifies");
        assertTrue(casperService.isCheckpointFinalized(e1));

        // v3 + v4 go offline: only half the stake votes for e2. This must STALL.
        Block b2 = chainBeacon(tip, 3, e2 * 32, List.of());
        CasperService.Checkpoint cp2 = casperService.ensureCheckpoint(e2, b2.getHash());
        long cl = 4;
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
        // REAL inactivity leak: when finality is stalled past the threshold,
        // validators that stopped voting have their ACTUAL bonded balance
        // reduced quadratically at the epoch boundary (chain-read voter set),
        // so the online majority regains 2/3 of the reduced total and finality
        // resumes. This drives the boundary application directly and asserts
        // the balance bleed is real, reorg-revertible, and restores the 2/3
        // supermajority for the online set.
        PQKey v1 = PQKey.createNew();
        PQKey v2 = PQKey.createNew();
        PQKey v3 = PQKey.createNew();
        PQKey v4 = PQKey.createNew();
        registerValidator(v1);

        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);

        // LIVE finalized anchor: checkpoint 1 over beacon C (chainlength 1),
        // justified+finalized by an on-chain full-stake vote (beacon V) while
        // v1 is the ONLY validator (2/3 of total requires full stake here).
        // The store-view finalized lookup requires a live reward row, and the
        // genesis checkpoint is pinned at chainlength 0, so it never passes
        // the filter.
        Block c = chainBeacon(genesis, 1, 32, List.of());
        casperService.ensureCheckpoint(1, c.getHash());
        CasperService.Checkpoint source = casperService.getJustifiedCheckpoint();
        assertNotNull(source, "genesis checkpoint must be justified");
        Block v = chainBeacon(c, 2, 63, List.of(signedVoteFor(v1, 32, source.getEpoch(), 1,
                source.getBlockHash(), c.getHash())));
        casperService.finalizeCheckpoint(1, store);
        assertTrue(casperService.isCheckpointFinalized(1),
                "checkpoint 1 must finalize — the leak needs a live finalized anchor");

        // The remaining validators join AFTER the anchor exists.
        for (PQKey k : List.of(v2, v3, v4)) {
            registerValidator(k);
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
        Block b = Block.createBlock(networkParameters, v, v);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(networkParameters);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(3);
        ri.setPrevRewardHash(v.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        AttestationData att1 = signedVoteFor(v1, slot, base.getEpoch(), epoch,
                base.getBlockHash(), Sha256Hash.of(("leakB-" + epoch).getBytes()));
        AttestationData att2 = signedVoteFor(v2, slot, base.getEpoch(), epoch,
                base.getBlockHash(), Sha256Hash.of(("leakB-" + epoch).getBytes()));
        net.bigtangle.core.SlotData sd = new net.bigtangle.core.SlotData(slot, epoch, 0, v.getHash());
        sd.setAttestations(List.of(att1, att2));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(List.of(att1, att2)));
        Transaction slotTx = slotDataTx(sd);
        b.addTransaction(slotTx);
        store.put(b);
        store.insertReward(b.getHash(), v.getHash(), 3);
        store.updateRewardConfirmed(b.getHash(), true);

        assertEquals(2, CasperService.votersForEpoch(epoch, store, networkParameters.getSlotsPerEpoch()).size(),
                "only the online validators are in the chain-read voter set");

        // No leak below the threshold: the online set alone cannot justify.
        assertEquals(StakeService.MIN_STAKE.multiply(BigInteger.valueOf(4)),
                stakeService.getTotalActiveStake(store));

        // Apply the leak at the epoch boundary.
        casperService.applyInactivityLeak(epoch, b, store);
        long delay = epoch - base.getEpoch();
        long delayCanonical = delay * slotsPerEpoch / CasperService.CANONICAL_SLOTS_PER_EPOCH;
        long div = CasperService.INACTIVITY_LEAK_DIVISOR + delayCanonical * delayCanonical;
        BigInteger leaked = StakeService.MIN_STAKE
                .multiply(BigInteger.valueOf(CasperService.INACTIVITY_LEAK_DIVISOR))
                .divide(BigInteger.valueOf(div));
        assertEquals(leaked, store.getStakeDeposit(v3.getPubKey()).getAmount(),
                "offline validator v3 must be leaked for real (balance reduced)");
        assertEquals(leaked, store.getStakeDeposit(v4.getPubKey()).getAmount(),
                "offline validator v4 must be leaked for real (balance reduced)");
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
        byte[] resp = net.bigtangle.utils.OkHttp3Util.post(
                contextRoot + net.bigtangle.params.ReqCmd.getOptimisticFinality.name(), "{}".getBytes());
        net.bigtangle.response.OptimisticFinalityResponse of = Json.jsonmapper()
                .readValue(resp, net.bigtangle.response.OptimisticFinalityResponse.class);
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
