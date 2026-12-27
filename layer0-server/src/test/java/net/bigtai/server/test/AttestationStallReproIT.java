package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.server.service.StakeService;

/**
 * Reproduction of the 2026-09-12 live L0 3-way split (eu1 cl 4267 / eu2 cl
 * 5449 / eu3 cl 5956, 18h without a single attestation or finality).
 *
 * <p>Root cause 1 — boundary abstain trap: the attestation target epoch is the
 * live chain epoch {@code tip.chainlength / slotsPerEpoch}, but the epoch
 * boundary is only derivable when {@code tip.chainlength > epoch *
 * slotsPerEpoch}. With the confirmed tip frozen EXACTLY at a boundary (the
 * live eu2 tip sat at 5448 = 681*8, eu3 at 5952 = 744*8), the top epoch's
 * checkpoint is transient on every slot and the old duty logic abstained
 * forever — which froze confirmations, which kept the tip at the boundary.
 *
 * <p>Root cause 2 — laggard lockout: the old processVote gate rejected any
 * vote whose target epoch sat more than {@code ATTEST_MAX_STALE_EPOCHS=8}
 * below the node's chain epoch. A validator that fell behind (eu1, epoch 533
 * vs 681/744) could never vote again on any healthy node, so fork choice lost
 * its weight and the epochs could never re-align.
 */
public class AttestationStallReproIT extends AbstractIntegrationTest {

    @org.springframework.beans.factory.annotation.Autowired
    private StakeService stakeService;

    @org.springframework.beans.factory.annotation.Autowired
    private net.bigtai.server.service.SlotService slotService;

    private PQKey validatorKey;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        ghostService.restoreState();
        casperService.restoreState();
        validatorKey = PQKey.createNew();
    }

    private void registerValidator(PQKey key) throws Exception {
        // Fund at the effective-balance cap: the test builds ten epochs with
        // no attestations, so the inactivity leak keeps reducing the stake.
        // A smaller deposit is leaked below the active-set minimum and the
        // chain loses its proposer before the target epoch.
        store.saveStakeDeposit(new StakeRecord(
                key.getPubKey(), StakeService.MAX_EFFECTIVE_BALANCE, key.getPubKeyHash()));
        stakeService.activateValidator(key.getPubKey(), 0, store);
    }

    /** Builds beacons until the confirmed tip reaches {@code targetCl}. */
    private void buildToChainlength(int targetCl, List<net.bigtai.core.Block> out) throws Exception {
        int guard = 0;
        while (confirmedChainlength() < targetCl) {
            assertTrue(++guard < targetCl + 100, "chain stalled before reaching cl " + targetCl);
            TXReward tip = store.getMaxConfirmedReward();
            net.bigtai.core.Sha256Hash prev = tip != null ? tip.getBlockHash()
                    : net.bigtai.core.UtilGeneseBlock.createGenesis(networkParameters).getHash();
            net.bigtai.core.Block b = makeRewardBlock(prev, prev, prev);
            assertNotNull(b, "beacon must be created");
            out.add(b);
        }
    }

    private long confirmedChainlength() throws Exception {
        TXReward tip = store.getMaxConfirmedReward();
        return tip == null ? 0 : tip.getChainLength();
    }

    private void signAttestation(PQKey key, AttestationData att) {
        net.bigtai.server.service.AttestationSigner.sign(att, key, networkParameters);
    }

    /**
     * Live eu2/eu3 state: confirmed tip exactly at an epoch boundary. The top
     * epoch's checkpoint is transient (never canonical), so the old duty logic
     * abstains on every slot. The fallback must resolve the last canonical
     * (cached, chain-derived) checkpoint so attestation production continues.
     */
    @Test
    public void confirmedTipAtEpochBoundaryMustNotStallAttestation() throws Exception {
        registerValidator(validatorKey);
        long sp = networkParameters.getSlotsPerEpoch();
        List<net.bigtai.core.Block> out = new ArrayList<>();
        buildToChainlength((int) sp, out);

        long liveEpoch = net.bigtai.server.service.SlotService.currentChainEpoch(store, sp);
        assertEquals(1, liveEpoch, "live chain epoch must be 1 at tip cl == slotsPerEpoch");

        // THE TRAP (repro): tip.chainlength == 1*sp is NOT > 1*sp, so the top
        // epoch's boundary is underivable and its checkpoint is transient.
        assertNull(casperService.epochBoundaryHash(1, store),
                "repro precondition: boundary underivable while the tip sits at the boundary");
        net.bigtai.server.service.CasperService.Checkpoint transientCp =
                casperService.ensureCheckpoint(1, store);
        assertFalse(casperService.isCanonicalCheckpoint(1, transientCp.getBlockHash()),
                "old duty logic had no canonical target at the live epoch — it abstained here forever");

        // THE FIX: the last canonical checkpoint (epoch 0, genesis boundary —
        // derivable at any chainlength) becomes the vote target, so votes keep
        // flowing during the stall instead of freezing the mesh.
        long fallback = casperService.highestCanonicalEpoch();
        assertEquals(0, fallback, "genesis checkpoint (epoch 0) must be the fallback target");
        assertTrue(casperService.isCanonicalCheckpoint(fallback,
                        casperService.ensureCheckpoint(fallback, store).getBlockHash()),
                "fallback target must be canonical and derivable");
    }

    /**
     * The live L0 fork at cl 48430 happened exactly on an epoch boundary: with
     * the target epoch derived from the LIVE tip but the checkpoint from a
     * possibly stale per-node cache, the three validators attested different
     * boundaries. The target must instead be a pure function of the store's
     * confirmed tip — the same on every node that confirmed the same chain.
     */
    @Test
    public void confirmableEpochIsDeterministicFromStoreTip() throws Exception {
        registerValidator(validatorKey);
        long sp = networkParameters.getSlotsPerEpoch();
        List<net.bigtai.core.Block> out = new ArrayList<>();

        // Tip sits EXACTLY on the epoch-1 boundary (cl == sp): epoch 1's own
        // boundary is not derivable yet, so the deterministic target is 0.
        buildToChainlength((int) sp, out);
        assertEquals(0L, casperService.highestConfirmableEpoch(store, 5),
                "tip on the boundary must fall back to the last complete epoch");

        // One block past the boundary flips the derivable epoch to 1.
        buildToChainlength((int) sp + 1, out);
        assertEquals(1L, casperService.highestConfirmableEpoch(store, 5),
                "tip past the boundary makes the next epoch derivable");
        assertEquals(1L, casperService.highestConfirmableEpoch(store, 9),
                "the cap never raises the derivable epoch");
    }

    /**
     * Live eu1 state: a validator far behind the chain epoch must still be
     * counted. With the old fixed-window gate a vote more than 8 epochs below
     * the chain epoch was rejected on every healthy node. With the
     * justified-floor gate it is accepted (and below-justified votes are still
     * rejected).
     */
    @Test
    public void laggardVoteFarBelowChainEpochMustStillCount() throws Exception {
        registerValidator(validatorKey);
        long sp = networkParameters.getSlotsPerEpoch();
        List<net.bigtai.core.Block> out = new ArrayList<>();
        // chain epoch 10: a fixed 8-epoch window would reject any target < 2.
        buildToChainlength((int) (10 * sp), out);
        assertEquals(10, net.bigtai.server.service.SlotService.currentChainEpoch(store, sp));

        // A vote is only authentic at the validator's assigned slot of its own
        // epoch (AttestationData.authentic). Use an old epoch so the vote is a
        // true laggard targeting epoch 0, far below the chain epoch.
        long voteEpoch = 0;
        long slot = AttestationData.assignedSlot(validatorKey.getPubKey(), voteEpoch, sp);
        // C-2: GHOST weight is derived from the target block's branch, so use a
        // confirmed block that exists in this store (the first built beacon).
        Sha256Hash voteTarget = out.get(0).getHash();
        AttestationData att = new AttestationData();
        att.setSlot(slot);
        att.setEpoch(voteEpoch);
        att.setSourceEpoch(0);
        att.setTargetEpoch(0);
        att.setBeaconBlockHash(voteTarget);
        att.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, att);

        casperService.processVote(att, store);

        List<AttestationData> saved = store.getAttestationsForSlot(att.getSlot());
        assertFalse(saved.isEmpty(), "laggard vote must be persisted, not silently dropped");
        Map<Sha256Hash, Long> votes = store.getSummedAttestationVotes();
        assertTrue(votes.containsKey(voteTarget) && votes.get(voteTarget) > 0,
                "laggard vote must carry fork-choice weight so the mesh can re-converge");
    }

    /**
     * The justified floor still holds: votes targeting checkpoints below the
     * highest justified checkpoint are superseded and rejected.
     */
    @Test
    public void voteBelowJustifiedCheckpointIsStillRejected() throws Exception {
        registerValidator(validatorKey);
        long sp = networkParameters.getSlotsPerEpoch();
        List<net.bigtai.core.Block> out = new ArrayList<>();
        buildToChainlength((int) (3 * sp), out);

        Sha256Hash jHash = out.get((int) (2 * sp) - 1).getHash();
        String val = jHash.toString() + ",true,true";
        store.savePosState("casper", "ckpt_2", val.getBytes(StandardCharsets.UTF_8));
        casperService.restoreState();
        assertNotNull(casperService.getJustifiedCheckpoint());
        assertEquals(2, casperService.getJustifiedCheckpoint().getEpoch());

        long slot = slotService.getCurrentSlot();
        AttestationData att = new AttestationData();
        att.setSlot(slot);
        att.setEpoch(slot / 32);
        att.setSourceEpoch(2);
        att.setTargetEpoch(1);
        att.setBeaconBlockHash(Sha256Hash.of("below-justified-head".getBytes()));
        att.setValidatorPubkey(validatorKey.getPubKey());
        signAttestation(validatorKey, att);

        casperService.processVote(att, store);

        assertTrue(store.getSummedAttestationVotes().isEmpty(),
                "votes below the justified checkpoint must be rejected");
    }
}
