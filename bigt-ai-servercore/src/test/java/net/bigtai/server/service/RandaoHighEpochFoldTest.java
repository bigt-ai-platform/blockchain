package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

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
import net.bigtai.params.TestParams;

/**
 * Latest-review finding 1: RANDAO must consume the same justified fold as
 * finality. A production-size boundary epoch beyond the bounded inclusion walk
 * still needs its real B-1/B-2 source checkpoints, so a seed starting from
 * genesis-only justification drops every commitment and falls back to the
 * checkpoint hash.
 */
class RandaoHighEpochFoldTest {

    @Test
    void highBoundaryEpochKeepsCommitmentAndRevealBeyondTheLookbackWindow() throws Exception {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(8L);
        long slots = params.getSlotsPerEpoch();
        long boundaryEpoch = 14L; // > ATTESTATION_LOOKBACK_EPOCHS (10)
        CasperService.useAttestationPolicy(params);
        CasperService.clearJustifiedOnAncestryCache();

        PQKey validator = PQKey.fromMLDSA(seed(51_000));
        net.bigtai.core.ValidatorPubkeyIndex.register(validator.getPubKey());
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);
        StakeRecord active = new StakeRecord(validator.getPubKey(), StakeService.MIN_STAKE,
                validator.getPubKeyHash());
        active.setActivatedEpoch(0L);
        store.saveStakeDeposit(active);

        byte[] reveal = Sha256Hash.of("high-epoch-reveal".getBytes(StandardCharsets.UTF_8)).getBytes();
        byte[] commitment = RandaoService.randaoCommitment(reveal, validator.getPubKey(), boundaryEpoch);

        Map<Long, Block> byChainlength = new HashMap<>();
        byChainlength.put(0L, genesis);
        Block prev = genesis;
        long top = (boundaryEpoch + 1L) * slots - 1L;
        for (long cl = 1L; cl <= top; cl++) {
            List<AttestationData> votes = new ArrayList<>();
            // Sequential canonical votes for epochs 1..B-1. Each embeds at
            // e*slots+1 (after the e*slots boundary exists), with source e-1.
            if (cl > slots && cl <= boundaryEpoch * slots && (cl - 1L) % slots == 0L) {
                long e = (cl - 1L) / slots;
                if (e >= 1L && e <= boundaryEpoch - 1L) {
                    Sha256Hash source = byChainlength.get((e - 1L) * slots).getHash();
                    Sha256Hash target = byChainlength.get(e * slots).getHash();
                    votes.add(vote(params, validator, slots, e, e - 1L, source, target,
                            e == boundaryEpoch - 1L ? commitment : null, null));
                }
            }
            if (cl == boundaryEpoch * slots + 1L) {
                // Reveal for B with the real canonical B-1 source checkpoint.
                votes.add(vote(params, validator, slots, boundaryEpoch, boundaryEpoch - 1L,
                        byChainlength.get((boundaryEpoch - 1L) * slots).getHash(),
                        byChainlength.get(boundaryEpoch * slots).getHash(), null, reveal));
            }
            Block b = beacon(params, prev, cl, votes, (int) cl + 9000);
            store.putBlock(b, cl, true);
            byChainlength.put(cl, b);
            prev = b;
        }

        RandaoService.CommitRevealVotes votes = RandaoService.collectCommitRevealVotes(
                prev, boundaryEpoch, slots, store.proxy());
        String pk = Utils.HEX.encode(validator.getPubKey());
        assertArrayEquals(commitment, votes.commitments.get(pk),
                "the high-epoch commitment must survive the justified fold");
        assertArrayEquals(reveal, votes.reveals.get(pk),
                "the high-epoch reveal must survive the justified fold");
    }

    private AttestationData vote(TestParams params, PQKey key, long slots, long targetEpoch,
            long sourceEpoch, Sha256Hash sourceCheckpoint, Sha256Hash targetCheckpoint,
            byte[] commitment, byte[] reveal) {
        AttestationData att = new AttestationData();
        long assigned = AttestationData.assignedSlot(key.getPubKey(), targetEpoch, slots);
        att.setSlot(assigned);
        att.setEpoch(params.getEpochForSlot(assigned));
        att.setSourceEpoch(sourceEpoch);
        att.setTargetEpoch(targetEpoch);
        att.setSourceCheckpoint(sourceCheckpoint);
        att.setTargetCheckpoint(targetCheckpoint);
        att.setValidatorPubkey(key.getPubKey());
        att.setRandaoCommitment(commitment);
        att.setRandaoReveal(reveal);
        AttestationSigner.sign(att, key, params);
        return att;
    }

    private Block beacon(TestParams params, Block prev, long chainlength,
            List<AttestationData> votes, int salt) throws Exception {
        Block b = Block.createBlock(params, prev, prev);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(chainlength);
        b.setTime(1_700_000_000L + salt * 1_000L + chainlength);
        RewardInfo ri = new RewardInfo(prev.getHash(), new HashSet<>(), chainlength);
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(chainlength, chainlength / params.getSlotsPerEpoch(), salt,
                prev.getHash());
        sd.setAttestations(votes);
        sd.setAttestationRoot(CasperService.computeAttestationRoot(votes));
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        b.invalidateTransactionHashes();
        return b;
    }

    private static byte[] seed(int value) {
        byte[] seed = new byte[32];
        java.nio.ByteBuffer.wrap(seed).putInt(value);
        return seed;
    }
}
