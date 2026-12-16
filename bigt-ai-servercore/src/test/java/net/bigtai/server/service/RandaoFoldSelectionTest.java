package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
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
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-23 review item 2: RANDAO consumes the same ordered VoteFoldResult
 * selected view as finality/voters. A copy that was invalid at its embedding
 * position must not contribute a commitment or suppress a later valid reveal.
 */
class RandaoFoldSelectionTest {

    private static final long BOUNDARY_EPOCH = 2L;

    private long S;
    private net.bigtai.params.TestParams params;
    private PQKey validator;
    private Block genesis;

    @BeforeEach
    void setUp() {
        params = new net.bigtai.params.TestParams();
        S = params.getSlotsPerEpoch();
        validator = PQKey.fromMLDSA(seed(31_000));
        net.bigtai.core.ValidatorPubkeyIndex.register(validator.getPubKey());
        CasperService.useAttestationPolicy(params);
        genesis = UtilGeneseBlock.createGenesis(params);
    }

    @Test
    void earlierInvalidCopyCannotContributeCommitmentOrSuppressLaterValidReveal() throws Exception {
        byte[] goodReveal = Sha256Hash.of("good-reveal".getBytes(StandardCharsets.UTF_8)).getBytes();
        byte[] badReveal = Sha256Hash.of("bad-reveal".getBytes(StandardCharsets.UTF_8)).getBytes();
        byte[] goodCommitment = RandaoService.randaoCommitment(
                goodReveal, validator.getPubKey(), BOUNDARY_EPOCH);
        byte[] badCommitment = Sha256Hash.of("bad-commitment".getBytes(StandardCharsets.UTF_8)).getBytes();

        Chain chain = buildChain(goodReveal, badReveal, goodCommitment, badCommitment);
        RandaoService.CommitRevealVotes votes = RandaoService.collectCommitRevealVotes(
                chain.tip, BOUNDARY_EPOCH, S, store(chain.blocks));

        String pk = Utils.HEX.encode(validator.getPubKey());
        assertArrayEquals(goodCommitment, votes.commitments.get(pk),
                "an earlier copy invalid at its embedding position must not supply the commitment");
        assertArrayEquals(goodReveal, votes.reveals.get(pk),
                "an earlier invalid copy must not suppress a later valid reveal");
    }

    private Chain buildChain(byte[] goodReveal, byte[] badReveal, byte[] goodCommitment,
            byte[] badCommitment) throws Exception {
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        Map<Long, Block> byChainlength = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        byChainlength.put(0L, genesis);
        Block prev = genesis;
        for (long chainlength = 1; chainlength <= 3 * S - 1; chainlength++) {
            List<AttestationData> votes = new ArrayList<>();
            Sha256Hash boundary1 = chainlength > S ? byChainlength.get(S).getHash() : null;
            Sha256Hash boundary2 = chainlength > 2 * S ? byChainlength.get(2 * S).getHash() : null;
            if (chainlength == S + 1) {
                // Earlier target-1 copy with a non-canonical source checkpoint at
                // its embedding position (same target, so no equivocation).
                votes.add(vote(1, 0, 1, Sha256Hash.of("wrong-source-1".getBytes()),
                        boundary1, badCommitment, null));
            } else if (chainlength == S + 2) {
                // First valid copy for epoch 1 (justifies epoch 1 for the reveal).
                votes.add(vote(1, 0, 1, genesis.getHash(), boundary1, goodCommitment, null));
            } else if (chainlength == 2 * S + 1) {
                // Earlier target-2 copy with a wrong source checkpoint at its position.
                votes.add(vote(2, 1, 2, Sha256Hash.of("wrong-source-2".getBytes()),
                        boundary2, null, badReveal));
            } else if (chainlength == 2 * S + 2) {
                // Later valid copy with a different reveal.
                votes.add(vote(2, 1, 2, boundary1, boundary2, null, goodReveal));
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

    private AttestationData vote(long targetEpoch, long sourceEpoch, long declaredEpoch,
            Sha256Hash sourceCheckpoint, Sha256Hash targetCheckpoint,
            byte[] commitment, byte[] reveal) {
        AttestationData att = new AttestationData();
        long assigned = AttestationData.assignedSlot(validator.getPubKey(), declaredEpoch, S);
        att.setSlot(assigned);
        att.setEpoch(declaredEpoch);
        att.setSourceEpoch(sourceEpoch);
        att.setTargetEpoch(targetEpoch);
        att.setSourceCheckpoint(sourceCheckpoint);
        att.setTargetCheckpoint(targetCheckpoint);
        att.setValidatorPubkey(validator.getPubKey());
        att.setRandaoCommitment(commitment);
        att.setRandaoReveal(reveal);
        AttestationSigner.sign(att, validator, params);
        return att;
    }

    private BlockStoreInterface store(Map<Sha256Hash, Block> blocks) throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(any(Sha256Hash.class)))
                .thenAnswer(invocation -> blocks.get(invocation.getArgument(0)));
        when(store.isBlockPruned(any(Sha256Hash.class))).thenReturn(false);
        when(store.getRewardChainLength(any(Sha256Hash.class))).thenReturn(-1L);
        when(store.getActiveStakeDepositsOnAncestry(anyLong(), any(Sha256Hash.class)))
                .thenAnswer(invocation -> {
                    StakeRecord record = new StakeRecord(validator.getPubKey(),
                            BigInteger.TEN, validator.getPubKeyHash());
                    record.setActivatedEpoch(0L);
                    return new ArrayList<>(List.of(record));
                });
        return store;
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
