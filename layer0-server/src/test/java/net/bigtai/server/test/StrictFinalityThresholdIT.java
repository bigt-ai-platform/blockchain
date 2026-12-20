package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.server.service.AttestationSigner;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.StakeService;
import net.bigtai.store.BlockStoreInterface;

/**
 * K1/F-01 end-to-end: with the strict-finality gate active, two of three equal
 * validators (exactly 2/3) must NOT justify the checkpoint; two of two must.
 */
public class StrictFinalityThresholdIT extends AbstractIntegrationTest {

    @Autowired
    private CasperService casperService;

    @Autowired
    private StakeService stakeService;

    private BlockStoreInterface store;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        store = storeService.getStore();
    }

    @AfterEach
    public void tearDown() {
    }

    @Test
    public void exactlyTwoOfThreeDoesNotJustifyUnderStrictFinality() throws Exception {
        List<PQKey> validators = validators(3);
        CasperService.Checkpoint base = casperService.getLastFinalizedCheckpoint();
        long epoch = base.getEpoch() + 1;
        long spe = networkParameters.getSlotsPerEpoch();
        Block checkpoint = beacon(UtilGeneseBlock.createGenesis(networkParameters), epoch * spe, null);
        Block tip = checkpoint;
        for (int i = 0; i < 2; i++) {
            AttestationData v = vote(validators.get(i), epoch, base, checkpoint.getHash());
            SlotData sd = new SlotData(v.getSlot(), epoch, i, tip.getHash());
            sd.setAttestations(List.of(v));
            sd.setAttestationRoot(CasperService.computeAttestationRoot(List.of(v)));
            tip = beacon(tip, epoch * spe + 1 + i, sd);
        }
        // C1 epoch-end stake snapshot: epoch 1's snapshot is fixed at 2*spe-1.
        tip = beacon(tip, (epoch + 1) * spe - 1, null);
        casperService.ensureCheckpoint(epoch, checkpoint.getHash());
        casperService.finalizeCheckpoint(epoch, store);
        assertFalse(casperService.isCheckpointJustified(epoch),
                "2 of 3 is exactly 2/3 and must not justify under the strict rule");
    }

    /**
     * N2 (2026-11-30 review): with the deployed 5-validator, 2-host layout, a
     * host outage leaves 3 of 5 equal validators. Strict finality requires MORE
     * than 2/3, so 3/5 is not a certificate. This test documents that outcome;
     * the fresh-reset gate matrix therefore keeps G1 off until the topology or
     * validator set changes.
     */
    @Test
    public void threeOfFiveDoesNotFinalizeUnderStrictFinality() throws Exception {
        List<PQKey> validators = validators(5);
        CasperService.Checkpoint base = casperService.getLastFinalizedCheckpoint();
        long epoch = base.getEpoch() + 1;
        long spe = networkParameters.getSlotsPerEpoch();
        Block checkpoint = beacon(UtilGeneseBlock.createGenesis(networkParameters), epoch * spe, null);
        Block tip = checkpoint;
        for (int i = 0; i < 3; i++) {
            AttestationData v = vote(validators.get(i), epoch, base, checkpoint.getHash());
            SlotData sd = new SlotData(v.getSlot(), epoch, i, tip.getHash());
            sd.setAttestations(List.of(v));
            sd.setAttestationRoot(CasperService.computeAttestationRoot(List.of(v)));
            tip = beacon(tip, epoch * spe + 1 + i, sd);
        }
        tip = beacon(tip, (epoch + 1) * spe - 1, null);
        casperService.ensureCheckpoint(epoch, checkpoint.getHash());
        casperService.finalizeCheckpoint(epoch, store);
        assertFalse(casperService.isCheckpointJustified(epoch),
                "3 of 5 is 60%, below the strict 2/3 bar; a host outage cannot finalize");
    }

    @Test
    public void twoOfTwoJustifiesUnderStrictFinality() throws Exception {
        List<PQKey> validators = validators(2);
        CasperService.Checkpoint base = casperService.getLastFinalizedCheckpoint();
        long epoch = base.getEpoch() + 1;
        long spe = networkParameters.getSlotsPerEpoch();
        Block checkpoint = beacon(UtilGeneseBlock.createGenesis(networkParameters), epoch * spe, null);
        Block tip = checkpoint;
        for (int i = 0; i < 2; i++) {
            AttestationData v = vote(validators.get(i), epoch, base, checkpoint.getHash());
            SlotData sd = new SlotData(v.getSlot(), epoch, i, tip.getHash());
            sd.setAttestations(List.of(v));
            sd.setAttestationRoot(CasperService.computeAttestationRoot(List.of(v)));
            tip = beacon(tip, epoch * spe + 1 + i, sd);
        }
        tip = beacon(tip, (epoch + 1) * spe - 1, null);
        casperService.ensureCheckpoint(epoch, checkpoint.getHash());
        casperService.finalizeCheckpoint(epoch, store);
        assertTrue(casperService.isCheckpointJustified(epoch),
                "unanimous 2 of 2 is strictly above 2/3");
    }

    private List<PQKey> validators(int count) throws Exception {
        List<PQKey> validators = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            PQKey k = PQKey.createNew();
            store.saveStakeDeposit(new StakeRecord(k.getPubKey(), StakeService.MIN_STAKE, k.getPubKeyHash()));
            stakeService.activateValidator(k.getPubKey(), 0, store);
            validators.add(k);
        }
        return validators;
    }

    private Block beacon(Block parent, long chainlength, SlotData sd) throws Exception {
        Block b = Block.createBlock(networkParameters, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        Transaction rtx = new Transaction(networkParameters);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        if (sd != null) {
            b.addTransaction(SlotDataCodec.toTransaction(networkParameters, sd));
        }
        store.put(b);
        store.insertReward(b.getHash(), parent.getHash(), chainlength);
        store.updateRewardConfirmed(b.getHash(), true);
        return b;
    }

    private AttestationData vote(PQKey key, long epoch, CasperService.Checkpoint base, net.bigtai.core.Sha256Hash target) {
        long spe = networkParameters.getSlotsPerEpoch();
        AttestationData a = new AttestationData();
        a.setSlot(AttestationData.assignedSlot(key.getPubKey(), epoch, spe));
        a.setEpoch(epoch);
        a.setSourceEpoch(base.getEpoch());
        a.setTargetEpoch(epoch);
        a.setBeaconBlockHash(target);
        a.setSourceCheckpoint(base.getBlockHash());
        a.setTargetCheckpoint(target);
        a.setValidatorPubkey(key.getPubKey());
        AttestationSigner.sign(a, key, networkParameters);
        return a;
    }
}
