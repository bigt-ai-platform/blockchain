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
 * K11/F-11: finality is evaluated on a schedule, but attestations can be
 * included AFTER the first tick for their epoch. A later evaluation of the SAME
 * checkpoint must be able to justify it; the earlier "not justified" verdict
 * must not be sticky.
 */
public class LateInclusionFinalityIT extends AbstractIntegrationTest {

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
    public void aVoteIncludedAfterTheFirstTickStillJustifiesItsEpoch() throws Exception {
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
        casperService.ensureCheckpoint(epoch, checkpoint.getHash());

        // First tick: no attestations included yet.
        casperService.finalizeCheckpoint(epoch, store);
        assertFalse(casperService.isCheckpointJustified(epoch), "precondition: no votes yet");

        // Votes are included afterwards (three of three).
        Block tip = checkpoint;
        for (int i = 0; i < validators.size(); i++) {
            AttestationData v = vote(validators.get(i), epoch, base, checkpoint.getHash());
            SlotData sd = new SlotData(v.getSlot(), epoch, i, tip.getHash());
            sd.setAttestations(List.of(v));
            sd.setAttestationRoot(CasperService.computeAttestationRoot(List.of(v)));
            tip = beacon(tip, epoch * spe + 1 + i, sd);
        }

        // C1 epoch-end stake snapshot at (epoch+1)*spe-1.
        beacon(tip, (epoch + 1) * spe - 1, null);
        // A later evaluation of the same epoch must observe the late votes.
        casperService.finalizeCheckpoint(epoch, store);
        assertTrue(casperService.isCheckpointJustified(epoch),
                "late inclusion must justify the epoch on a later tick");
    }

    @Test
    public void aVoteEmbeddedAfterTheInclusionWindowDoesNotJustifyItsEpoch() throws Exception {
        List<PQKey> validators = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            PQKey k = PQKey.createNew();
            store.saveStakeDeposit(new StakeRecord(k.getPubKey(), StakeService.MIN_STAKE, k.getPubKeyHash()));
            stakeService.activateValidator(k.getPubKey(), 0, store);
            validators.add(k);
        }

        long spe = networkParameters.getSlotsPerEpoch();
        long targetEpoch = 1L;
        long lastEpoch = targetEpoch + CasperService.ATTESTATION_LOOKBACK_EPOCHS + 1L;
        CasperService.Checkpoint base = casperService.getLastFinalizedCheckpoint();

        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        store.put(genesis);
        Block prev = genesis;
        Block target = null;
        Block tip = null;
        for (long epoch = 1; epoch <= lastEpoch; epoch++) {
            SlotData sd = null;
            if (epoch == lastEpoch) {
                // A quorum of valid votes for epoch 1, embedded one epoch after
                // (1 + W) * slots - worth of positions. Validation rejects
                // this, and the fold must ignore it too.
                List<AttestationData> votes = new ArrayList<>();
                for (PQKey key : validators) {
                    votes.add(vote(key, targetEpoch, base, target.getHash()));
                }
                sd = new SlotData(votes.get(0).getSlot(), targetEpoch, 0L, target.getHash());
                sd.setAttestations(votes);
                sd.setAttestationRoot(CasperService.computeAttestationRoot(votes));
            }
            Block b = beacon(prev, epoch * spe, sd);
            if (epoch == targetEpoch) {
                target = b;
            }
            prev = b;
            tip = b;
        }

        long highest = casperService.highestJustifiedEpochOnAncestry(tip, Long.MAX_VALUE, store);
        assertTrue(highest < targetEpoch,
                "a vote embedded beyond (target + W) * slotsPerEpoch must not justify the epoch");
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
