package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import net.bigtai.server.service.RandaoService;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.base.L0ConsensusFixGate;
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
     * Phase-1 acceptance test for C2 (see plan/l0-consensus-redesign.md §5).
     *
     * <p>The proposer seed must be a function of the beacon's own ancestry, so
     * rewriting this node's local finality rows may not change it. Today
     * {@code RandaoService.selectionMixForSlot} returns exactly those rows, so
     * the assertion fails: two honest nodes with different finalized tips elect
     * different proposers for the same slot.
     *
     * <p>Disabled rather than deleted: removing {@code @Disabled} is the
     * definition of done for the C2 phase.
     */
    @Test
    @Disabled("C2 (phase 1): the seed is still the node-local randao/fseed")
    public void proposerSeedIsIndependentOfLocalFinality() throws Exception {
        activateValidators(3);
        buildConfirmedChain(CHAIN_LENGTH);

        long slot = 2L * networkParameters.getSlotsPerEpoch() + 5;
        store.savePosState("randao", RandaoService.FINALIZED_SELECTION_SEED_KEY,
                Sha256Hash.of("node-A-finalized".getBytes()).getBytes());
        byte[] onNodeA = RandaoService.selectionMixForSlot(slot,
                networkParameters.getSlotsPerEpoch(), store);

        store.savePosState("randao", RandaoService.FINALIZED_SELECTION_SEED_KEY,
                Sha256Hash.of("node-B-finalized".getBytes()).getBytes());
        byte[] onNodeB = RandaoService.selectionMixForSlot(slot,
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
        assertEquals(hex(expected), onNodeA,
                "C2: the seed must be the boundary beacon's hash");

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
        System.setProperty(L0ConsensusFixGate.EPOCH_PROPERTY, "0");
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
            assertNull(store.getPosState("posvalidators", "validators_0"),
                    "C7: unconfirming the boundary beacon must revert the legacy row");
            assertNull(store.getPosState("posvalidators",
                    SlotService.boundarySnapshotKey(0, crossing.getHash())),
                    "C7: unconfirming the boundary beacon must revert the keyed row");
        } finally {
            System.clearProperty(L0ConsensusFixGate.EPOCH_PROPERTY);
        }
    }

    /**
     * The acceptance test phase 1 was gated on: ONE beacon, evaluated under two
     * different node-local finality views, is accepted by both. Before C2 the
     * seed was the local finalized checkpoint, so at most one of the two views
     * agreed with the proposer and the other deferred a valid beacon.
     *
     * <p>Also asserts the election is actually enforced in this fixture (a
     * non-elected signer is refused), so a bootstrap-window pass cannot make the
     * first assertion vacuous.
     */
    @Test
    public void sameBeaconIsAcceptedUnderTwoDifferentFinalizedTips() throws Exception {
        System.setProperty(L0ConsensusFixGate.EPOCH_PROPERTY, "0");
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
            int impostorIdx = (int) ((electedIdx + 1) % snapshot.size());
            PQKey impostor = keyFor(validators, snapshot.get(impostorIdx));
            Block refused = impostor == null ? null : beaconWithSlotData(trunk, slot, impostor);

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
            assertTrue(refused == null || !checker.verifyProposerSignature(refused, store),
                    "the election must be enforced here: a non-elected signer must be refused");
        } finally {
            System.clearProperty(L0ConsensusFixGate.EPOCH_PROPERTY);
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
        sd.setProposerSignature(signer.sign(sd.getMessageHash()).serialize());
        beacon.addTransaction(net.bigtai.core.SlotDataCodec.toTransaction(networkParameters, sd));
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
     * C3: a beacon claiming a slot far beyond the chain it descends from is
     * refused, while a beacon within the horizon is not. Chain-derived, so no
     * node's clock can move the verdict.
     */
    @Test
    public void slotFarBeyondTheChainHorizonIsRefused() throws Exception {
        System.setProperty(L0ConsensusFixGate.EPOCH_PROPERTY, "0");
        try {
            List<PQKey> validators = activateValidators(3);
            long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
            List<Block> chain = buildConfirmedChain((int) (2 * slotsPerEpoch + 2));
            Block trunk = chain.get(chain.size() - 1);
            store.savePosState("randao", RandaoService.FINALIZED_SELECTION_EPOCH_KEY,
                    "1".getBytes(StandardCharsets.UTF_8));

            long parentChainlength = store.getRewardChainLength(trunk.getHash());
            assertTrue(parentChainlength >= 0, "precondition: the parent chainlength is known");

            long normalSlot = 2 * slotsPerEpoch + 5;
            List<StakeRecord> snapshot = SlotService.getValidatorSnapshot(0, store);
            long idx = SlotService.selectProposerForSlot(normalSlot, snapshot,
                    RandaoService.seedForAncestry(trunk, normalSlot, slotsPerEpoch, store));
            PQKey elected = keyFor(validators, snapshot.get((int) idx));
            store.savePosState("randao", RandaoService.FINALIZED_SELECTION_SEED_KEY, trunk.getHash().getBytes());

            ServiceBaseCheck checker = new ServiceBaseCheck(serverConfiguration, networkParameters,
                    cacheBlockService, jsonmapper);

            Block normal = beaconWithSlotData(trunk, normalSlot, elected);
            assertTrue(checker.verifyBeaconSlotData(normal, store),
                    "a beacon inside the horizon must pass the slot-data predicate");

            // The attack: a slot three epochs beyond the chain it descends from.
            long farSlot = parentChainlength + 3 * slotsPerEpoch;
            long farIdx = SlotService.selectProposerForSlot(farSlot, snapshot,
                    RandaoService.seedForAncestry(trunk, farSlot, slotsPerEpoch, store));
            PQKey farSigner = farIdx >= 0 && farIdx < snapshot.size()
                    ? keyFor(validators, snapshot.get((int) farIdx)) : elected;
            long before = ServiceBaseCheck.futureSlotRefusals();
            Block far = beaconWithSlotData(trunk, farSlot, farSigner);

            assertFalse(checker.verifyBeaconSlotData(far, store),
                    "C3: a slot beyond the chain horizon must be refused");
            assertEquals(before + 1, ServiceBaseCheck.futureSlotRefusals(),
                    "the refusal must be counted, so the guard is observable on a live mesh");
        } finally {
            System.clearProperty(L0ConsensusFixGate.EPOCH_PROPERTY);
        }
    }

    /**
     * C3: once the election epoch is active, the bootstrap window may only
     * authenticate keys in the ACTIVE set of the source epoch. It used to accept
     * any deposit ever made, including slashed and still-inactive ones.
     */
    @Test
    public void bootstrapAuthenticationUsesTheActiveSetOnceGated() throws Exception {
        System.setProperty(L0ConsensusFixGate.EPOCH_PROPERTY, "0");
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
            System.clearProperty(L0ConsensusFixGate.EPOCH_PROPERTY);
        }
    }

    /** Minimal beacon carrying only SlotData signed by {@code signer}. */
    private Block beaconSignedBy(Block parent, long slot, PQKey signer) throws Exception {
        Block beacon = Block.createBlock(networkParameters, parent, parent);
        beacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        beacon.setHeight(parent.getHeight() + 1);
        net.bigtai.core.SlotData sd = new net.bigtai.core.SlotData(slot,
                networkParameters.getEpochForSlot(slot), 0, parent.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(net.bigtai.server.service.CasperService.computeAttestationRoot(sd.getAttestations()));
        sd.setProposerSignature(signer.sign(sd.getMessageHash()).serialize());
        beacon.addTransaction(net.bigtai.core.SlotDataCodec.toTransaction(networkParameters, sd));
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
        System.setProperty(L0ConsensusFixGate.EPOCH_PROPERTY, "0");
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
            System.clearProperty(L0ConsensusFixGate.EPOCH_PROPERTY);
        }
    }

    /**
     * C9, first consumer of the evaluation point: an EXIT is valid iff the
     * deposit was NOT slashed at the exit's PARENT. A node that has already
     * applied a later slash must still accept a historical exit the mesh
     * confirmed; today it rejects it, which is the C9 defect.
     */
    @Test
    public void exitIsEvaluatedAgainstItsParentNotTheLocalTip() throws Exception {
        System.setProperty(L0ConsensusFixGate.EPOCH_PROPERTY, "0");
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

            System.clearProperty(L0ConsensusFixGate.EPOCH_PROPERTY);
            assertNotEquals(net.bigtai.server.data.SolidityState.State.Success,
                    checker.checkSolidity(exit, false, store, false).getState(),
                    "legacy behaviour (gate off) rejects the same exit — that is the defect");
        } finally {
            System.clearProperty(L0ConsensusFixGate.EPOCH_PROPERTY);
        }
    }

    /** An EXIT block on {@code parent}, signed by {@code validator}, nonce = parent chainlength. */
    private Block exitBlock(Block parent, PQKey validator, long nonce) throws Exception {
        Block exit = Block.createBlock(networkParameters, parent, parent);
        exit.setBlockType(BlockType.BLOCKTYPE_EXIT);
        exit.setHeight(parent.getHeight() + 1);
        byte[] pub = validator.getPubKey();
        java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(pub.length + 8);
        buf.put(pub);
        buf.putLong(nonce);
        byte[] signature = validator.sign(Sha256Hash.of(buf.array())).serialize();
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
        System.setProperty(L0ConsensusFixGate.EPOCH_PROPERTY, "0");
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
                    "C1: an unconfirmed stake must not be in the active set");

            // The same deposit IS active with the gate off — that is the defect.
            System.clearProperty(L0ConsensusFixGate.EPOCH_PROPERTY);
            assertTrue(hasDeposit(store.getActiveStakeDeposits(0), unconfirmed),
                    "legacy behaviour counts the unconfirmed stake as active");
        } finally {
            System.clearProperty(L0ConsensusFixGate.EPOCH_PROPERTY);
        }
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
        System.setProperty(L0ConsensusFixGate.EPOCH_PROPERTY, "0");
        try {
            PQKey only = PQKey.createNew();
            StakeRecord pending = new StakeRecord(only.getPubKey(), StakeService.MIN_STAKE,
                    only.getPubKeyHash());
            pending.setBlockHash(Sha256Hash.of("pending-stake-block".getBytes()));
            pending.setTxHash(Sha256Hash.of("pending-stake-tx".getBytes()));
            pending.setActivatedEpoch(0);
            store.saveStakeDeposit(pending);

            long before = L0ConsensusFixGate.confirmedStakeFallback();
            List<StakeRecord> active = store.getActiveStakeDeposits(0);

            assertTrue(hasDeposit(active, only),
                    "liveness: the unfiltered set is used when filtering would empty the validator set");
            assertEquals(before + 1, L0ConsensusFixGate.confirmedStakeFallback(),
                    "the fallback must be counted, so a live mesh can see it happening");
        } finally {
            System.clearProperty(L0ConsensusFixGate.EPOCH_PROPERTY);
        }
    }
}
