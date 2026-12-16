package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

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
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;

/**
 * Latest-review finding 1: on a dense chain past the bounded inclusion walk,
 * rewards, leak voter sets and local checkpoint justification must consume the
 * same branch-local justified fold (with persisted justification seeds) as
 * finality, never a genesis-only fold over the truncated window.
 */
class HighEpochVoteConsumersTest {

    private static final long SLOTS = 8L;
    private static final long EPOCH = 14L; // > ATTESTATION_LOOKBACK_EPOCHS (10)

    @Test
    void rewardVoterSetSeesVotesBeyondTheBoundedInclusionWindow() throws Exception {
        Fixture f = buildDenseChain();
        Set<String> voters = CasperService.votersForEpoch(EPOCH, f.tip.getHash(),
                f.store.proxy(), SLOTS);

        assertTrue(voters.contains(f.validatorHex),
                "the high-epoch reward voter must survive the justified fold");
    }

    @Test
    void leakOnlineVoterSetSeesVotesBeyondTheBoundedInclusionWindow() throws Exception {
        Fixture f = buildDenseChain();
        Set<String> voters = CasperService.votersInEpochWindow(EPOCH, f.tip,
                f.store.proxy(), SLOTS, null);

        assertTrue(voters.contains(f.validatorHex),
                "an online high-epoch validator must not be treated as offline");
    }

    @Test
    void localCheckpointJustificationSeesVotesBeyondTheBoundedInclusionWindow() throws Exception {
        Fixture f = buildDenseChain();
        CasperService casper = new CasperService();
        Field field = CasperService.class.getDeclaredField("networkParameters");
        field.setAccessible(true);
        field.set(casper, f.params);

        casper.finalizeCheckpoint(EPOCH, f.store.proxy());

        assertTrue(casper.isCheckpointJustified(EPOCH),
                "local checkpoint justification must count the high-epoch votes");
        assertTrue(casper.isCheckpointFinalized(EPOCH - 1),
                "the consecutive-epoch link must finalize the parent checkpoint");
        assertFalse(casper.isCheckpointJustified(EPOCH + 1));
    }

    private Fixture buildDenseChain() throws Exception {
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(SLOTS);
        CasperService.useAttestationPolicy(params);
        CasperService.clearJustifiedOnAncestryCache();
        CasperService.resetEquivocationState();

        PQKey validator = PQKey.fromMLDSA(seed(61_000));
        net.bigtai.core.ValidatorPubkeyIndex.register(validator.getPubKey());
        BranchTestStore store = new BranchTestStore(params);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        store.putBlock(genesis, 0L, true);
        StakeRecord active = new StakeRecord(validator.getPubKey(), StakeService.MIN_STAKE,
                validator.getPubKeyHash());
        active.setActivatedEpoch(0L);
        store.saveStakeDeposit(active);

        Map<Long, Block> byChainlength = new HashMap<>();
        byChainlength.put(0L, genesis);
        Block prev = genesis;
        long top = (EPOCH + 1L) * SLOTS;
        for (long cl = 1L; cl <= top; cl++) {
            List<AttestationData> votes = new ArrayList<>();
            if (cl > SLOTS && (cl - 1L) % SLOTS == 0L) {
                long e = (cl - 1L) / SLOTS;
                if (e >= 1L && e <= EPOCH) {
                    Sha256Hash source = byChainlength.get((e - 1L) * SLOTS).getHash();
                    Sha256Hash target = byChainlength.get(e * SLOTS).getHash();
                    votes.add(vote(params, validator, e, e - 1L, source, target));
                }
            }
            Block b = beacon(params, prev, cl, votes, (int) cl + 9100);
            store.putBlock(b, cl, true);
            byChainlength.put(cl, b);
            prev = b;
        }
        store.maxConfirmedReward = new TXReward(prev.getHash(), true, false,
                Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, top);
        return new Fixture(params, store, prev, Utils.HEX.encode(validator.getPubKey()));
    }

    private AttestationData vote(TestParams params, PQKey key, long targetEpoch,
            long sourceEpoch, Sha256Hash sourceCheckpoint, Sha256Hash targetCheckpoint) {
        AttestationData att = new AttestationData();
        long assigned = AttestationData.assignedSlot(key.getPubKey(), targetEpoch, SLOTS);
        att.setSlot(assigned);
        att.setEpoch(params.getEpochForSlot(assigned));
        att.setSourceEpoch(sourceEpoch);
        att.setTargetEpoch(targetEpoch);
        att.setSourceCheckpoint(sourceCheckpoint);
        att.setTargetCheckpoint(targetCheckpoint);
        att.setValidatorPubkey(key.getPubKey());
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
        SlotData sd = new SlotData(chainlength, chainlength / SLOTS, salt, prev.getHash());
        sd.setAttestations(new ArrayList<>(votes));
        sd.setAttestationRoot(CasperService.computeAttestationRoot(votes));
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        b.invalidateTransactionHashes();
        return b;
    }

    private static byte[] seed(int value) {
        byte[] seed = new byte[32];
        ByteBuffer.wrap(seed).putInt(value);
        return seed;
    }

    private static final class Fixture {
        final TestParams params;
        final BranchTestStore store;
        final Block tip;
        final String validatorHex;

        Fixture(TestParams params, BranchTestStore store, Block tip, String validatorHex) {
            this.params = params;
            this.store = store;
            this.tip = tip;
            this.validatorHex = validatorHex;
        }
    }
}
