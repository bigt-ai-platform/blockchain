package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.math.BigInteger;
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
import net.bigtai.core.ValidatorPubkeyIndex;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-23 review item 16: equal-length siblings that split INSIDE an epoch
 * must be decided by head votes, not by a grindable hash. Honest votes name one
 * head while their target checkpoint is the shared epoch boundary; changing the
 * losing sibling's hash must not change the winner.
 */
class IntraEpochHeadVoteForkChoiceTest {

    private NetworkParameters params;
    private PQKey voter;
    private Map<Sha256Hash, Block> blocks;
    private Map<Sha256Hash, List<StakeRecord>> stakeByTip;
    private Block shared;
    private Block midA;
    private Block midB;
    private Block tipA;
    private Block tipB;

    @BeforeEach
    void setUp() throws Exception {
        params = new TestParams();
        voter = PQKey.createNew();
        ValidatorPubkeyIndex.register(voter.getPubKey());
        CasperService.useAttestationPolicy(params);
        blocks = new HashMap<>();
        stakeByTip = new HashMap<>();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        blocks.put(genesis.getHash(), genesis);
        shared = beacon(genesis, genesis.getHash(), 1, 1);
        midA = beacon(shared, shared.getHash(), 2, 2);
        midB = beacon(shared, shared.getHash(), 2, 3);
        tipA = beacon(midA, midA.getHash(), 3, 4);
        // Embed an honest vote naming midA for the intra-epoch split. Its
        // target checkpoint is the shared epoch boundary, so target-only
        // attribution counts it for neither side.
        embedVote(tipA, voter, midA.getHash(), shared.getHash());
        // Make the losing sibling's hash strictly HIGHER than the voted head,
        // so the pre-fix hash tie-break picks the wrong branch.
        int discr = 5;
        tipB = beacon(midB, midB.getHash(), 3, discr);
        while (tipB.getHash().toString().compareTo(tipA.getHash().toString()) <= 0) {
            blocks.remove(tipB.getHash());
            tipB = beacon(midB, midB.getHash(), 3, ++discr);
        }
        StakeRecord stake = new StakeRecord(voter.getPubKey(), BigInteger.valueOf(100),
                voter.getPubKeyHash());
        stake.setActivatedEpoch(0);
        stakeByTip.put(tipA.getHash(), List.of(stake));
        stakeByTip.put(tipB.getHash(), List.of(stake));
    }

    @Test
    void theHeadVotedSiblingWinsWhateverTheLosingSiblingsHashIs() throws Exception {
        GhostService ghost = ghost();
        BlockStoreInterface store = store();
        // Force the losing sibling's hash to be higher than the voted head's,
        // then also lower: the winner must be tipA in both cases.
        assertTrue(tipB.getHash().toString().compareTo(tipA.getHash().toString()) > 0,
                "precondition: losing sibling has the higher hash");
        assertTrue(ghost.shouldAdoptBranch(store, tipB.getHash(), tipA.getHash(), 1),
                "candidate naming the voted head (tipA) must beat a higher-hash tipB");
        assertFalse(ghost.shouldAdoptBranch(store, tipA.getHash(), tipB.getHash(), 1),
                "tipB has no head vote and must not beat tipA");
        assertTrue(ghost.decideAdoptBranch(store, tipB.getHash(), tipA.getHash(), 1)
                == GhostService.AdoptDecision.ADOPT);
        assertTrue(ghost.decideAdoptBranch(store, tipA.getHash(), tipB.getHash(), 1)
                == GhostService.AdoptDecision.KEEP);
        // Change the losing sibling's hash again (now lower): the winner is
        // still the head-voted branch, never the hash order.
        int lowerDiscr = 500;
        Block lowerB = beacon(midB, midB.getHash(), 3, lowerDiscr);
        while (lowerB.getHash().toString().compareTo(tipA.getHash().toString()) >= 0) {
            blocks.remove(lowerB.getHash());
            lowerB = beacon(midB, midB.getHash(), 3, ++lowerDiscr);
        }
        stakeByTip.put(lowerB.getHash(), stakeByTip.get(tipA.getHash()));
        assertTrue(ghost.shouldAdoptBranch(store, lowerB.getHash(), tipA.getHash(), 1),
                "tipA still wins with another losing-sibling hash");
        assertFalse(ghost.shouldAdoptBranch(store, tipA.getHash(), lowerB.getHash(), 1));
    }

    private void embedVote(Block holder, PQKey key, Sha256Hash head, Sha256Hash targetCheckpoint) throws Exception {
        AttestationData a = new AttestationData();
        long slot = AttestationData.assignedSlot(key.getPubKey(), 1, params.getSlotsPerEpoch());
        a.setSlot(slot);
        a.setEpoch(params.getEpochForSlot(slot));
        a.setSourceEpoch(0);
        a.setTargetEpoch(1);
        a.setSourceCheckpoint(shared.getHash());
        a.setTargetCheckpoint(targetCheckpoint);
        a.setBeaconBlockHash(head);
        a.setValidatorPubkey(key.getPubKey());
        AttestationSigner.sign(a, key, params);
        SlotData sd = SlotDataCodec.of(holder);
        List<AttestationData> list = new ArrayList<>();
        list.add(a);
        sd.setAttestations(list);
        sd.setAttestationRoot(CasperService.computeAttestationRoot(list));
        Transaction slotTx = null;
        for (Transaction tx : holder.getTransactions()) {
            if (SlotDataCodec.isSlotData(tx.getDataClassName())) {
                slotTx = tx;
                break;
            }
        }
        try {
            slotTx.setData(SlotDataCodec.encodeCompact(sd));
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        slotTx.resetHash();
        holder.invalidateTransactionHashes();
        blocks.put(holder.getHash(), holder);
    }

    private Block beacon(Block parent, Sha256Hash prevReward, long chainlength, int discriminator) {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(prevReward);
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

    private GhostService ghost() throws Exception {
        GhostService g = new GhostService();
        set(g, "networkParameters", params);
        CasperService casper = mock(CasperService.class);
        CasperService.Checkpoint cp = new CasperService.Checkpoint(shared.getHash(), 0);
        when(casper.getLastFinalizedCheckpoint(any())).thenReturn(cp);
        when(casper.getJustifiedCheckpoint(any())).thenReturn(cp);
        set(g, "casperService", casper);
        return g;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private BlockStoreInterface store() {
        InvocationHandler h = new InvocationHandler();
        return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, h);
    }

    private final class InvocationHandler implements java.lang.reflect.InvocationHandler {
        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
            switch (method.getName()) {
                case "get":
                    return blocks.get(args[0]);
                case "getRewardChainLength": {
                    Block b = blocks.get(args[0]);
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
                    return false;
                case "getActiveStakeDepositsOnAncestry": {
                    List<StakeRecord> records = stakeByTip.get((Sha256Hash) args[1]);
                    return records != null ? new ArrayList<>(records) : new ArrayList<StakeRecord>();
                }
                case "getRewardChainChildren":
                    return new ArrayList<Sha256Hash>();
                case "getBlockEvaluationsByhashs":
                    return null;
                case "getPosState":
                    return null;
                case "toString":
                    return "IntraEpochStore";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == long.class) {
                        return -1L;
                    }
                    if (method.getReturnType() == int.class) {
                        return 0;
                    }
                    if (method.getReturnType() == List.class) {
                        return new ArrayList<>();
                    }
                    if (method.getReturnType() == Map.class) {
                        return new HashMap<>();
                    }
                    return null;
            }
        }
    }
}
