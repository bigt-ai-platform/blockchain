package net.bigtangle.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import net.bigtangle.core.AttestationData;
import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.RewardInfo;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.SlotData;
import net.bigtangle.core.SlotDataCodec;
import net.bigtangle.core.StakeRecord;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.server.service.AttestationSigner;
import net.bigtangle.server.service.CasperService;
import net.bigtangle.server.service.StakeService;
import net.bigtangle.store.BlockStoreInterface;

/** Post-quantum attestations: one ML-DSA vote per validator per epoch still justifies a checkpoint. */
public class EpochAttestationFinalityIT extends AbstractIntegrationTest {

    private static final String[] PROPS = { "bigtangle.mldsaAttestationSlot", "bigtangle.epochAttestationSlot",
            "net.bigtangle.pos.attestationActivation" };

    @Autowired
    private CasperService casperService;

    @Autowired
    private StakeService stakeService;

    private BlockStoreInterface store;
    private final String[] saved = new String[PROPS.length];

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        store = storeService.getStore();
        for (int i = 0; i < PROPS.length; i++) {
            saved[i] = System.getProperty(PROPS[i]);
            System.setProperty(PROPS[i], "0");
        }
    }

    @AfterEach
    public void restore() {
        for (int i = 0; i < PROPS.length; i++) {
            if (saved[i] != null) {
                System.setProperty(PROPS[i], saved[i]);
            } else {
                System.clearProperty(PROPS[i]);
            }
        }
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
            b.addTransaction(SlotDataCodec.toTransaction(networkParameters, b.getHeight(), sd));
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
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block checkpoint = beacon(genesis, 1, null);

        Block tip = checkpoint;
        List<AttestationData> votes = new ArrayList<>();
        for (int i = 0; i < validators.size(); i++) {
            AttestationData v = vote(validators.get(i), epoch, base, checkpoint.getHash());
            assertTrue(v.authentic(networkParameters), "a vote at the assigned slot must be accepted");
            assertTrue(v.getBlsPubkey() == null, "post-quantum votes carry no BLS key");
            votes.add(v);
            SlotData sd = new SlotData(v.getSlot(), epoch, i, tip.getHash());
            sd.setAttestations(List.of(v));
            sd.setAttestationRoot(CasperService.computeAttestationRoot(List.of(v)));
            tip = beacon(tip, 2 + i, sd);
        }

        assertEquals(0, casperService.notYetEmbedded(votes, tip.getHash(), store).size(),
                "votes already carried by an ancestor beacon must not be embedded again");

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
        Block checkpoint = beacon(UtilGeneseBlock.createGenesis(networkParameters), 1, null);
        AttestationData v = vote(validators.get(0), epoch, base, checkpoint.getHash());
        SlotData sd = new SlotData(v.getSlot(), epoch, 0, checkpoint.getHash());
        sd.setAttestations(List.of(v));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(List.of(v)));
        beacon(checkpoint, 2, sd);

        casperService.ensureCheckpoint(epoch, checkpoint.getHash());
        casperService.finalizeCheckpoint(epoch, store);
        assertFalse(casperService.isCheckpointJustified(epoch), "1 of 3 votes is below the 2/3 threshold");
    }
}
