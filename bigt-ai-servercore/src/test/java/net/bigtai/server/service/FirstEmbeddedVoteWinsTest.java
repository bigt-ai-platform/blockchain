package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-23 review item 4: the fold keeps the FIRST EMBEDDED vote per
 * (validator, target epoch, target checkpoint), not the one with the highest
 * signer-chosen slot. A pivotal validator can no longer un-justify an epoch by
 * embedding a back-dated copy with a wrong source; the pair is slashable.
 */
class FirstEmbeddedVoteWinsTest {

    private TestParams params;
    private PQKey validator;
    private long s;

    @BeforeEach
    void setUp() {
        params = new TestParams();
        s = params.getSlotsPerEpoch();
        validator = PQKey.fromMLDSA(seed(31_000));
        net.bigtai.core.ValidatorPubkeyIndex.register(validator.getPubKey());
        CasperService.useAttestationPolicy(params);
    }

    @Test
    void theEarliestEmbeddedVoteWinsOverAHigherSlotCopy() throws Exception {
        Sha256Hash target = Sha256Hash.of("target".getBytes());
        Sha256Hash wrongSource = Sha256Hash.of("wrong-source".getBytes());

        AttestationData good = vote(1L, target, Sha256Hash.of("source".getBytes()));
        // Same target epoch/checkpoint, higher signer-chosen slot, wrong source.
        AttestationData bad = vote(2L, target, wrongSource);

        Map<Sha256Hash, Block> chain = chain(good, bad);
        Block tip = tip(chain);
        Map<String, AttestationData> included = CasperService.includedAttestationsFrom(
                tip.getHash(), store(chain), s);

        AttestationData chosen = included.get(Utils.HEX.encode(validator.getPubKey())
                + ":" + targetEpoch() + ":" + target);
        assertNotNull(chosen);
        assertEquals(good.getMessageHash(), chosen.getMessageHash(),
                "the first embedded vote must win, not the higher slot");
        assertTrue(SlashingService.isDoubleVote(good, bad),
                "same target epoch and checkpoint with different signed data is a double vote");
    }

    private AttestationData vote(long epoch, Sha256Hash targetCheckpoint, Sha256Hash sourceCheckpoint) {
        AttestationData att = new AttestationData();
        long slot = AttestationData.assignedSlot(validator.getPubKey(), epoch, s);
        att.setSlot(slot);
        att.setEpoch(epoch);
        att.setSourceEpoch(0L);
        att.setTargetEpoch(targetEpoch());
        att.setBeaconBlockHash(Sha256Hash.of("head".getBytes()));
        att.setSourceCheckpoint(sourceCheckpoint);
        att.setTargetCheckpoint(targetCheckpoint);
        att.setValidatorPubkey(validator.getPubKey());
        AttestationSigner.sign(att, validator, params);
        return att;
    }

    private long targetEpoch() {
        return 1L;
    }

    private Map<Sha256Hash, Block> chain(AttestationData good, AttestationData bad) throws Exception {
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        Block prev = UtilGeneseBlock.createGenesis(params);
        blocks.put(prev.getHash(), prev);
        Block b1 = beacon(prev, AttestationData.assignedSlot(validator.getPubKey(), 1, s), 1L,
                List.of(good));
        Block b2 = beacon(b1, AttestationData.assignedSlot(validator.getPubKey(), 2, s), 2L,
                List.of(bad));
        Block b3 = beacon(b2, 3 * s, 3L, List.of());
        for (Block b : List.of(b1, b2, b3)) {
            blocks.put(b.getHash(), b);
        }
        return blocks;
    }

    private Block beacon(Block parent, long slot, long chainlength, List<AttestationData> votes)
            throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(slot, slot / s, (int) chainlength, parent.getHash());
        sd.setAttestations(new ArrayList<>(votes));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        return b;
    }

    private Block tip(Map<Sha256Hash, Block> blocks) throws Exception {
        for (Block b : blocks.values()) {
            if (b.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                continue;
            }
            RewardInfo ri = new RewardInfo().parseChecked(b.getTransactions().get(0).getData());
            if (ri.getChainlength() == 3L) {
                return b;
            }
        }
        return null;
    }

    private BlockStoreInterface store(Map<Sha256Hash, Block> blocks) throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(any(Sha256Hash.class)))
                .thenAnswer(invocation -> blocks.get(invocation.getArgument(0)));
        when(store.isBlockPruned(any(Sha256Hash.class))).thenReturn(false);
        when(store.getRewardChainLength(any(Sha256Hash.class))).thenReturn(-1L);
        return store;
    }

    private static byte[] seed(int value) {
        byte[] seed = new byte[32];
        java.nio.ByteBuffer.wrap(seed).putInt(value);
        return seed;
    }
}
