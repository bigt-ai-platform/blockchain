package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.core.ValidatorPubkeyIndex;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.RandaoService;
import net.bigtai.server.service.SlotService;

/**
 * F-1/F-2 follow-up (2026-12-23 review): the bootstrap pre-check must elect
 * from the same set the proposer and the non-bootstrap verifier use (the
 * boundary snapshot when one exists), and a transient seed failure must defer
 * instead of falling through to the capped scan that rejects a signer sorting
 * past 1024.
 */
class BootstrapElectionSetTest {

    private static final int VALIDATORS = 1025;

    @Test
    void snapshotElectionWinsOverTheAnchorActiveSetInAnOpenBootstrapWindow() throws Exception {
        BootstrapWindowTestSupport s = new BootstrapWindowTestSupport();
        s.deterministicTimes = true;
        long spe = s.spe;

        // 1023 validators active at anchor chain epoch 2, plus one extra
        // validator that activates at epoch 3 and is only in the snapshot set.
        // The resulting 1024-seat set fits the deterministic cap.
        int fitting = 1023;
        List<StakeRecord> records = new ArrayList<>();
        List<PQKey> signers = new ArrayList<>();
        for (int i = 0; i < fitting + 1; i++) {
            PQKey key = s.deterministicKey(i + 1);
            ValidatorPubkeyIndex.register(key.getPubKey());
            StakeRecord r = new StakeRecord(key.getPubKey(),
                    net.bigtai.core.StakeWeights.MIN_STAKE,
                    key.getPubKeyHash());
            r.setActivatedEpoch(0L);
            records.add(r);
            signers.add(key);
        }
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < records.size(); i++) {
            order.add(i);
        }
        order.sort(Comparator.comparing(i -> Utils.HEX.encode(records.get(i).getPubkey())));
        StakeRecord extra = records.get(order.get(order.size() - 1));
        PQKey extraSigner = signers.get(order.get(order.size() - 1));
        extra.setActivatedEpoch(3L);
        for (int i : order) {
            StakeRecord r = records.get(i);
            if (r == extra) {
                continue;
            }
            r.setActivatedEpoch(2L);
            s.activeSet.add(r);
        }
        s.activeSet.add(extra);

        Block anchor = s.beacon(s.genesis, 2L * spe, 2L * spe, 41);
        List<StakeRecord> anchorEligible = s.store().getActiveStakeDepositsOnAncestry(2L,
                anchor.getHash());
        assertEquals(fitting, anchorEligible.size(),
                "precondition: anchor active set excludes the epoch-3 extra key");

        List<StakeRecord> snapshotSet = new ArrayList<>();
        snapshotSet.addAll(anchorEligible);
        snapshotSet.add(extra);
        assertEquals(fitting + 1, snapshotSet.size());

        // Find a slot whose snapshot election picks the extra (last sorted) key
        // and whose anchor-active election picks someone else.
        long chosenSlot = -1L;
        long chosenEpoch = -1L;
        for (long epoch = 3; epoch < 6000 && chosenSlot < 0; epoch++) {
            long mixSlot = epoch * spe;
            byte[] mix = RandaoService.seedForAncestry(anchor, mixSlot, spe, s.store());
            for (long k = 0; k < spe; k++) {
                long slot = epoch * spe + k;
                long snapshotIdx = SlotService.selectProposerForSlot(slot, snapshotSet, mix);
                long anchorIdx = SlotService.selectProposerForSlot(slot, anchorEligible, mix);
                if (snapshotIdx == snapshotSet.size() - 1
                        && anchorIdx != snapshotSet.size() - 1) {
                    chosenSlot = slot;
                    chosenEpoch = epoch;
                    break;
                }
            }
        }
        assertTrue(chosenSlot > 0, "fixture must find a slot electing the extra snapshot key");

        long laggedEpoch = chosenEpoch - 2L;
        SlotService.snapshotValidatorsForEpoch(laggedEpoch, anchor.getHash(), s.store(), spe, 3L);
        Block beacon = s.signedBeacon(anchor, chosenSlot, 2L * spe + 1L, 43, extraSigner,
                Collections.emptyList());
        ServiceBaseCheck check = s.check();
        assertTrue(check.verifyProposerSignature(beacon, s.store()),
                "the snapshot-elected proposer must authenticate even though its key is only "
                        + "in the boundary snapshot");
        assertTrue(check.verifyBeaconSlotData(beacon, s.store()),
                "the full SlotData verifier must accept the same snapshot-elected beacon");
    }

    @Test
    void bootstrapProposerDefersWhenTheSeedAncestryIsUnavailableBeyondTheCap() throws Exception {
        BootstrapWindowTestSupport s = new BootstrapWindowTestSupport();
        s.deterministicTimes = true;
        long spe = s.spe;

        List<StakeRecord> records = new ArrayList<>();
        List<PQKey> signers = new ArrayList<>();
        for (int i = 0; i < VALIDATORS; i++) {
            PQKey key = s.deterministicKey(i + 1);
            ValidatorPubkeyIndex.register(key.getPubKey());
            StakeRecord r = new StakeRecord(key.getPubKey(),
                    net.bigtai.core.StakeWeights.MIN_STAKE,
                    key.getPubKeyHash());
            r.setActivatedEpoch(0L);
            records.add(r);
            signers.add(key);
        }
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < records.size(); i++) {
            order.add(i);
        }
        order.sort(Comparator.comparing(i -> Utils.HEX.encode(records.get(i).getPubkey())));
        for (int i : order) {
            s.activeSet.add(records.get(i));
        }
        PQKey signer = signers.get(order.get(order.size() - 1));

        // Ancestor at chainlength -1 (its reward position is not derivable)
        // below a parent at chainlength spe-1: the fixed seed checkpoint walk
        // needs that position, so seed derivation defers while eligibility,
        // the finality walk and the capped scan are all derivable.
        Block underivable = beaconWithPrev(s, s.genesis, 1L, -1L, 41,
                s.genesis.getHash());
        Block parent = beaconWithPrev(s, s.genesis, spe - 1, spe - 1, 42,
                underivable.getHash());
        Block beacon = s.signedBeacon(parent, 2L * spe, spe, 43, signer, Collections.emptyList());
        ServiceBaseCheck check = s.check();
        assertThrows(TransientCheckException.class,
                () -> check.verifyProposerSignature(beacon, s.store()),
                "an unavailable seed ancestry must defer, not reject a >1024 signer through the cap");
    }

    private Block beaconWithPrev(BootstrapWindowTestSupport s, Block parent, long slot,
            long chainlength, int discriminator, Sha256Hash rewardPrev) throws Exception {
        Block b = Block.createBlock(s.params, parent, parent);
        b.setTime(1_700_000_000L + chainlength);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(rewardPrev);
        ri.setBlocks(new HashSet<>());
        Transaction rtx = new Transaction(s.params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(slot, slot / s.spe, discriminator, parent.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        b.addTransaction(SlotDataCodec.toTransaction(s.params, sd));
        s.blocks.put(b.getHash(), b);
        return b;
    }
}
