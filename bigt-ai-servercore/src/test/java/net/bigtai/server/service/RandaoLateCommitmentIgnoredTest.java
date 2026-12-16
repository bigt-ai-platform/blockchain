package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
 * 2026-12-22 review item 10: a commitment for epoch {@code B} only enters the
 * election seed when it was embedded below chainlength {@code B*S}, and the
 * first accepted commitment per validator/epoch wins.
 *
 * <p>This tests the fold's selection directly: comparing seeds across chains
 * would also compare their (different) boundary hashes, which are an input to
 * the mix.
 */
class RandaoLateCommitmentIgnoredTest {

    private static final long BOUNDARY_EPOCH = 2L;

    private long S;
    private TestParams params;
    private PQKey validator;
    private Block genesis;

    @BeforeEach
    void setUp() {
        params = new TestParams();
        S = params.getSlotsPerEpoch();
        validator = PQKey.fromMLDSA(seed(21_000));
        net.bigtai.core.ValidatorPubkeyIndex.register(validator.getPubKey());
        CasperService.useAttestationPolicy(params);
        genesis = UtilGeneseBlock.createGenesis(params);
    }

    @Test
    void aCommitmentEmbeddedAtTheCutoffIsIgnored() throws Exception {
        Chain chain = chain(2 * S, commitment("late"), -1, null);
        RandaoService.CommitRevealVotes votes = RandaoService.collectCommitRevealVotes(
                chain.tip, BOUNDARY_EPOCH, S, store(chain.blocks));

        assertFalse(votes.commitments.containsKey(Utils.HEX.encode(validator.getPubKey())),
                "a commitment embedded at or after B*S must not enter the seed");
    }

    @Test
    void aCommitmentEmbeddedBeforeTheCutoffIsAccepted() throws Exception {
        byte[] early = commitment("early");
        Chain chain = chain(2 * S - 1, early, -1, null);
        RandaoService.CommitRevealVotes votes = RandaoService.collectCommitRevealVotes(
                chain.tip, BOUNDARY_EPOCH, S, store(chain.blocks));

        assertArrayEquals(early, votes.commitments.get(Utils.HEX.encode(validator.getPubKey())),
                "an on-time commitment must still be an input to the seed");
    }

    @Test
    void theFirstAcceptedCommitmentWins() throws Exception {
        byte[] first = commitment("first");
        byte[] second = commitment("second");
        Chain chain = chain(2 * S - 2, first, 2 * S - 1, second);
        RandaoService.CommitRevealVotes votes = RandaoService.collectCommitRevealVotes(
                chain.tip, BOUNDARY_EPOCH, S, store(chain.blocks));

        assertArrayEquals(first, votes.commitments.get(Utils.HEX.encode(validator.getPubKey())),
                "the first accepted commitment per validator/epoch must win");
    }

    private Chain chain(long firstEmbed, byte[] firstCommitment, long secondEmbed,
            byte[] secondCommitment) throws Exception {
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        Map<Long, Block> byChainlength = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        byChainlength.put(0L, genesis);
        Block prev = genesis;
        for (long chainlength = 1; chainlength <= 3 * S - 1; chainlength++) {
            List<AttestationData> votes = new ArrayList<>();
            if (chainlength == firstEmbed || chainlength == secondEmbed) {
                Sha256Hash targetBoundary = byChainlength.get(S).getHash();
                if (chainlength == firstEmbed) {
                    votes.add(vote(firstCommitment, targetBoundary));
                }
                if (chainlength == secondEmbed) {
                    votes.add(vote(secondCommitment, targetBoundary));
                }
            }
            Block b = Block.createBlock(params, prev, prev);
            b.setBlockType(BlockType.BLOCKTYPE_BEACON);
            RewardInfo ri = new RewardInfo();
            ri.setChainlength(chainlength);
            ri.setPrevRewardHash(prev.getHash());
            ri.setBlocks(new HashSet<>());
            Transaction rtx = new Transaction(params);
            rtx.setData(ri.toByteArray());
            b.addTransaction(rtx);
            SlotData sd = new SlotData(chainlength, chainlength / S, (int) chainlength,
                    prev.getHash());
            sd.setAttestations(votes);
            sd.setAttestationRoot(CasperService.computeAttestationRoot(votes));
            b.addTransaction(SlotDataCodec.toTransaction(params, sd));
            blocks.put(b.getHash(), b);
            byChainlength.put(chainlength, b);
            prev = b;
        }
        return new Chain(blocks, prev);
    }

    private BlockStoreInterface store(Map<Sha256Hash, Block> blocks) throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(any(Sha256Hash.class)))
                .thenAnswer(invocation -> blocks.get(invocation.getArgument(0)));
        when(store.isBlockPruned(any(Sha256Hash.class))).thenReturn(false);
        when(store.getRewardChainLength(any(Sha256Hash.class))).thenReturn(-1L);
        return store;
    }

    private AttestationData vote(byte[] commitment, Sha256Hash targetBoundary) {
        AttestationData att = new AttestationData();
        long assigned = AttestationData.assignedSlot(validator.getPubKey(), 1, S);
        att.setSlot(assigned);
        att.setEpoch(1);
        att.setSourceEpoch(0);
        att.setTargetEpoch(1);
        att.setSourceCheckpoint(genesis.getHash());
        att.setTargetCheckpoint(targetBoundary);
        att.setValidatorPubkey(validator.getPubKey());
        att.setRandaoCommitment(commitment);
        AttestationSigner.sign(att, validator, params);
        return att;
    }

    private static byte[] commitment(String label) {
        return Sha256Hash.of(label.getBytes()).getBytes();
    }

    private static byte[] seed(int value) {
        byte[] seed = new byte[32];
        java.nio.ByteBuffer.wrap(seed).putInt(value);
        return seed;
    }

    private static final class Chain {
        final Map<Sha256Hash, Block> blocks;
        final Block tip;

        Chain(Map<Sha256Hash, Block> blocks, Block tip) {
            this.blocks = blocks;
            this.tip = tip;
        }
    }
}
