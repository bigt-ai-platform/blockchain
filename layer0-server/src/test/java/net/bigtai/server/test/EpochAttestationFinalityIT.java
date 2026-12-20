package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.server.service.AttestationSigner;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.StakeService;
import net.bigtai.store.BlockStoreInterface;

/** Post-quantum attestations: one ML-DSA vote per validator per epoch still justifies a checkpoint. */
public class EpochAttestationFinalityIT extends AbstractIntegrationTest {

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

    private Block beacon(Block parent, long chainlength, SlotData sd) throws Exception {
        Block b = Block.createBlock(networkParameters, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction rtx = new Transaction(networkParameters);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        if (sd != null) {
            b.addTransaction(slotDataTx(sd));
        }
        store.put(b);
        store.insertReward(b.getHash(), parent.getHash(), chainlength);
        store.updateRewardConfirmed(b.getHash(), true);
        return b;
    }

    private AttestationData vote(PQKey key, long epoch, CasperService.Checkpoint base, Sha256Hash target) {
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

    @Test
    public void oneVotePerValidatorJustifiesAndIsEmbeddedOnce() throws Exception {
        List<PQKey> validators = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            PQKey k = PQKey.createNew();
            store.saveStakeDeposit(new StakeRecord(k.getPubKey(), StakeService.MIN_STAKE, k.getPubKeyHash()));
            stakeService.activateValidator(k.getPubKey(), 0, store);
            validators.add(k);
        }
        CasperService.Checkpoint base = casperService.getLastFinalizedCheckpoint();
        long epoch = base.getEpoch() + 1;
        long spe = networkParameters.getSlotsPerEpoch();
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block checkpoint = beacon(genesis, epoch * spe, null);

        Block tip = checkpoint;
        List<AttestationData> votes = new ArrayList<>();
        for (int i = 0; i < validators.size(); i++) {
            AttestationData v = vote(validators.get(i), epoch, base, checkpoint.getHash());
            assertTrue(v.authentic(networkParameters), "a vote at the assigned slot must be accepted");
            votes.add(v);
            SlotData sd = new SlotData(v.getSlot(), epoch, i, tip.getHash());
            sd.setAttestations(List.of(v));
            sd.setAttestationRoot(CasperService.computeAttestationRoot(List.of(v)));
            tip = beacon(tip, epoch * spe + 1 + i, sd);
        }

        assertEquals(0, casperService.notYetEmbedded(votes, tip.getHash(), store).size(),
                "votes already carried by an ancestor beacon must not be embedded again");

        // C1 epoch-end stake snapshot at (epoch+1)*spe-1.
        beacon(tip, (epoch + 1) * spe - 1, null);
        casperService.ensureCheckpoint(epoch, checkpoint.getHash());
        casperService.finalizeCheckpoint(epoch, store);
        assertTrue(casperService.isCheckpointJustified(epoch),
                "one ML-DSA vote per validator per epoch must justify the checkpoint");
    }

    @Test
    public void oneOfThreeVotesDoesNotJustify() throws Exception {
        List<PQKey> validators = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            PQKey k = PQKey.createNew();
            store.saveStakeDeposit(new StakeRecord(k.getPubKey(), StakeService.MIN_STAKE, k.getPubKeyHash()));
            stakeService.activateValidator(k.getPubKey(), 0, store);
            validators.add(k);
        }
        CasperService.Checkpoint base = casperService.getLastFinalizedCheckpoint();
        long epoch = base.getEpoch() + 1;
        long spe = networkParameters.getSlotsPerEpoch();
        Block checkpoint = beacon(UtilGeneseBlock.createGenesis(networkParameters), epoch * spe, null);
        AttestationData v = vote(validators.get(0), epoch, base, checkpoint.getHash());
        SlotData sd = new SlotData(v.getSlot(), epoch, 0, checkpoint.getHash());
        sd.setAttestations(List.of(v));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(List.of(v)));
        Block voteBeacon = beacon(checkpoint, epoch * spe + 1, sd);
        beacon(voteBeacon, (epoch + 1) * spe - 1, null);

        casperService.ensureCheckpoint(epoch, checkpoint.getHash());
        casperService.finalizeCheckpoint(epoch, store);
        assertFalse(casperService.isCheckpointJustified(epoch), "1 of 3 votes is below the 2/3 threshold");
    }
}
