package net.bigtai.server.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;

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
import net.bigtai.core.ValidatorPubkeyIndex;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * K9 fixture: two divergent reward branches with per-branch effective stake and
 * embedded votes. The store returns each branch's stake set from its OWN tip
 * (the H12 chain-derived read), so the hybrid gate can be driven directly
 * without PostgreSQL.
 */
final class GhostForkChoiceTestSupport {

    final NetworkParameters params;
    final Map<String, byte[]> pos = new HashMap<>();
    final Map<Sha256Hash, Block> blocks = new HashMap<>();
    final Map<Sha256Hash, List<StakeRecord>> stakeByTip = new HashMap<>();
    final Block genesis;
    final Block shared;
    final Block currentMid;
    final Block candidateMid;
    final Block current;
    final Block candidate;

    // Votes are embedded into a MID block so the TIP block hash (the map key
    // the store is read by) never changes after the fixture is built.
    Block currentVoteHolder() {
        return currentMid;
    }

    Block candidateVoteHolder() {
        return candidateMid;
    }

    GhostForkChoiceTestSupport() {
        this(TestParams.get());
    }

    GhostForkChoiceTestSupport(NetworkParameters params) {
        this.params = params;
        genesis = UtilGeneseBlock.createGenesis(params);
        blocks.put(genesis.getHash(), genesis);
        shared = beacon(genesis, 1, 1);
        currentMid = beacon(shared, 2, 2);
        candidateMid = beacon(shared, 2, 3);
        current = beacon(currentMid, 3, 5);
        candidate = beacon(candidateMid, 4, 6);
    }

    GhostService ghost(CasperService casper) throws Exception {
        GhostService g = new GhostService();
        set(g, "networkParameters", params);
        @SuppressWarnings("unchecked")
        ObjectProvider<ValidatorDutyService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        set(g, "validatorDutyServiceProvider", provider);
        if (casper != null) {
            set(g, "casperService", casper);
        }
        return g;
    }

    static CasperService casperFinalizedAt(Sha256Hash finalizedHash) {
        CasperService casper = mock(CasperService.class);
        CasperService.Checkpoint cp = new CasperService.Checkpoint(finalizedHash, 0);
        when(casper.getLastFinalizedCheckpoint(any())).thenReturn(cp);
        when(casper.getJustifiedCheckpoint(any())).thenReturn(cp);
        return casper;
    }

    /** Sets the active stake set read from {@code tip}'s ancestry. */
    void stakeAt(Block tip, List<StakeRecord> records) {
        stakeByTip.put(tip.getHash(), records);
    }

    static StakeRecord stake(PQKey key, long amount) {
        ValidatorPubkeyIndex.register(key.getPubKey());
        StakeRecord r = new StakeRecord(key.getPubKey(), BigInteger.valueOf(amount), key.getPubKeyHash());
        r.setActivatedEpoch(0);
        return r;
    }

    /** Embeds a signed vote naming {@code target} into {@code holder}. */
    void embedVote(Block holder, PQKey voter, Sha256Hash target, long slot) {
        ValidatorPubkeyIndex.register(voter.getPubKey());
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(1);
        a.setSourceEpoch(0);
        a.setTargetEpoch(1);
        a.setBeaconBlockHash(target);
        a.setSourceCheckpoint(shared.getHash());
        a.setTargetCheckpoint(target);
        a.setValidatorPubkey(voter.getPubKey());
        // Consensus counts only authentic votes: at the validator's assigned slot.
        a.setSlot(net.bigtai.core.AttestationData.assignedSlot(a.getValidatorPubkey(),
                a.getSlot() / params.getSlotsPerEpoch(), params.getSlotsPerEpoch()));
        net.bigtai.server.service.CasperService.useAttestationPolicy(params);
        AttestationSigner.sign(a, voter, params);
        embed(holder, a);
    }

    private void embed(Block holder, AttestationData vote) {
        SlotData sd = null;
        Transaction slotTx = null;
        for (Transaction t : holder.getTransactions()) {
            if (SlotDataCodec.isSlotData(t.getDataClassName())) {
                try {
                    sd = SlotDataCodec.decode(t);
                } catch (java.io.IOException e) {
                    throw new AssertionError(e);
                }
                slotTx = t;
                break;
            }
        }
        if (sd == null) {
            throw new IllegalStateException("holder has no SlotData");
        }
        List<AttestationData> votes = sd.getAttestations() == null
                ? new ArrayList<>() : new ArrayList<>(sd.getAttestations());
        votes.add(vote);
        sd.setAttestations(votes);
        sd.setAttestationRoot(CasperService.computeAttestationRoot(votes));
        try {
            slotTx.setData(SlotDataCodec.encodeCompact(sd));
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        slotTx.resetHash();
        holder.invalidateTransactionHashes();
    }

    BlockStoreInterface store() {
        return new FakeStore().proxy();
    }

    /**
     * Seeds the durable ancestry checkpoint snapshot at {@code tip} so
     * chain-derived finality sees {@code highestFinalizedEpoch} without
     * replaying real embedded votes.
     */
    void markFinalizedAt(Block tip, long highestFinalizedEpoch) {
        long cl = 0L;
        try {
            cl = new RewardInfo().parseChecked(
                    tip.getTransactions().get(0).getData()).getChainlength();
        } catch (Exception ignored) {
            cl = tip.getHeight();
        }
        String key = "ancckpt/fold_" + net.bigtai.core.Utils.HEX.encode(tip.getHash().getBytes());
        pos.put(key, ("V|2\nH|" + tip.getHash() + "|" + cl + "|" + highestFinalizedEpoch
                + "|" + highestFinalizedEpoch + "|1\nG|1\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private Block beacon(Block parent, long chainlength, int discriminator) {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(chainlength * params.getSlotsPerEpoch(),
                chainlength, discriminator, parent.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        try {
            b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        blocks.put(b.getHash(), b);
        return b;
    }

    private static void set(GhostService g, String name, Object value) throws Exception {
        Field f = GhostService.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(g, value);
    }

    private final class FakeStore implements java.lang.reflect.InvocationHandler {
        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) throws Throwable {
            switch (method.getName()) {
                case "get":
                    return blocks.get(arguments[0]);
                case "getRewardChainLength": {
                    Block b = blocks.get(arguments[0]);
                    if (b == null || b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                        return -1L;
                    }
                    try {
                        return new RewardInfo().parseChecked(b.getTransactions().get(0).getData())
                                .getChainlength();
                    } catch (Exception e) {
                        return -1L;
                    }
                }
                case "getRewardConfirmed":
                    // Not a confirmed single-path store: a sibling block must be
                    // walked to, not assumed confirmed. This is what makes the
                    // finality-descent guard observable in the fixture.
                    return false;
                case "getRewardConfirmedAtHeight":
                    // Same fixture contract: no canonical confirmed reward row.
                    return null;
                case "getActiveStakeDepositsOnAncestry": {
                    Sha256Hash tip = (Sha256Hash) arguments[1];
                    List<StakeRecord> records = stakeByTip.get(tip);
                    return records != null ? new ArrayList<>(records) : new ArrayList<StakeRecord>();
                }
                case "getMaxConfirmedReward":
                    return null;
                case "getPosState":
                    return pos.get(arguments[0] + "/" + arguments[1]);
                case "savePosState":
                    pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    return null;
                case "deletePosState":
                    pos.remove(arguments[0] + "/" + arguments[1]);
                    return null;
                case "toString":
                    return "GhostForkChoiceFakeStore";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == arguments[0];
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        }
    }
}
