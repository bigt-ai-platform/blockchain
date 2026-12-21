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
    private Map<Sha256Hash, List<Sha256Hash>> childrenByParent;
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
        childrenByParent = new HashMap<>();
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
        return beaconAt(parent, prevReward, chainlength,
                chainlength * params.getSlotsPerEpoch(), discriminator, 1_700_000_000L + discriminator);
    }

    private Block beaconAt(Block parent, Sha256Hash prevReward, long chainlength, long slot,
            int discriminator, long timeSeconds) {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setTime(timeSeconds);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(prevReward);
        ri.setBlocks(new HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(slot, params.getEpochForSlot(slot),
                discriminator, parent.getHash());
        sd.setAttestations(new ArrayList<>());
        sd.setAttestationRoot(CasperService.computeAttestationRoot(sd.getAttestations()));
        try {
            b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        blocks.put(b.getHash(), b);
        childrenByParent.computeIfAbsent(prevReward, k -> new ArrayList<>()).add(b.getHash());
        return b;
    }

    private GhostService ghost() throws Exception {
        return ghostAt(shared.getHash());
    }

    private GhostService ghostAt(Sha256Hash anchor) throws Exception {
        GhostService g = new GhostService();
        set(g, "networkParameters", params);
        CasperService casper = mock(CasperService.class);
        CasperService.Checkpoint cp = new CasperService.Checkpoint(anchor, 0);
        when(casper.getLastFinalizedCheckpoint(any())).thenReturn(cp);
        when(casper.getJustifiedCheckpoint(any())).thenReturn(cp);
        set(g, "casperService", casper);
        return g;
    }

    @Test
    void equalLengthTieWithoutDistinguishingVotesUsesEarlierSlotNotHash() throws Exception {
        blocks = new HashMap<>();
        stakeByTip = new HashMap<>();
        childrenByParent = new HashMap<>();
        long spe = params.getSlotsPerEpoch();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        blocks.put(genesis.getHash(), genesis);
        Block base = beaconAt(genesis, genesis.getHash(), 1, spe, 1, 1_700_000_100L);
        // First-divergent siblings: A is proposed in an EARLIER slot than B.
        Block midA = beaconAt(base, base.getHash(), 2, 2 * spe, 2, 1_700_000_110L);
        int discr = 3;
        Block midB = beaconAt(base, base.getHash(), 2, 2 * spe + 1, discr, 1_700_000_120L);
        while (midB.getHash().toString().compareTo(midA.getHash().toString()) <= 0) {
            blocks.remove(midB.getHash());
            List<Sha256Hash> kids = childrenByParent.get(base.getHash());
            if (kids != null) {
                kids.remove(midB.getHash());
            }
            midB = beaconAt(base, base.getHash(), 2, 2 * spe + 1, ++discr, 1_700_000_120L);
        }
        assertTrue(midB.getHash().toString().compareTo(midA.getHash().toString()) > 0,
                "precondition: the old hash tie-break would pick the later-slot sibling");
        Block tipA = beaconAt(midA, midA.getHash(), 3, 3 * spe, 4, 1_700_000_130L);
        Block tipB = beaconAt(midB, midB.getHash(), 3, 3 * spe + 1, 5, 1_700_000_140L);
        // No distinguishing vote (the validator voted for the shared ancestor),
        // so only the fork-order tie-break can decide.
        StakeRecord stake = new StakeRecord(voter.getPubKey(), BigInteger.valueOf(100),
                voter.getPubKeyHash());
        stake.setActivatedEpoch(0);
        stakeByTip.put(tipA.getHash(), List.of(stake));
        stakeByTip.put(tipB.getHash(), List.of(stake));
        GhostService ghost = ghostAt(base.getHash());
        BlockStoreInterface store = store();

        assertTrue(ghost.shouldAdoptBranch(store, tipB.getHash(), tipA.getHash(), 1),
                "the earlier-slot sibling tipA must win over tipB");
        assertFalse(ghost.shouldAdoptBranch(store, tipA.getHash(), tipB.getHash(), 1),
                "the later-slot sibling tipB must not displace tipA");
        assertEquals(tipA.getHash(), ghost.executeGhost(base.getHash(), store),
                "GHOST must use the same earlier-slot tie-break as fork order");

        // Re-hash the LOSING branch by changing content/discriminator while
        // keeping its slot and time. The winner must not change.
        Block rehashedMidB = beaconAt(base, base.getHash(), 2, 2 * spe + 1, 900,
                1_700_000_120L);
        Block rehashedTipB = beaconAt(rehashedMidB, rehashedMidB.getHash(), 3, 3 * spe + 1,
                901, 1_700_000_140L);
        stakeByTip.put(rehashedTipB.getHash(), List.of(stake));
        assertTrue(ghost.shouldAdoptBranch(store, rehashedTipB.getHash(), tipA.getHash(), 1),
                "re-hashing the losing sibling must not change the winner");
        assertFalse(ghost.shouldAdoptBranch(store, tipA.getHash(), rehashedTipB.getHash(), 1),
                "tipA still wins against the re-hashed later-slot sibling");
        assertEquals(tipA.getHash(), ghost.executeGhost(base.getHash(), store),
                "re-hashing the losing sibling must not change the GHOST head");

        // Same-slot, same-time siblings with no distinguishing vote are
        // indistinguishable (proposer equivocation): defer, never hash-pick.
        blocks = new HashMap<>();
        stakeByTip = new HashMap<>();
        childrenByParent = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        Block sameBase = beaconAt(genesis, genesis.getHash(), 1, spe, 1, 1_700_000_200L);
        Block sameMidA = beaconAt(sameBase, sameBase.getHash(), 2, 2 * spe, 20,
                1_700_000_210L);
        Block sameMidB = beaconAt(sameBase, sameBase.getHash(), 2, 2 * spe, 21,
                1_700_000_210L);
        Block sameTipA = beaconAt(sameMidA, sameMidA.getHash(), 3, 3 * spe, 22,
                1_700_000_220L);
        Block sameTipB = beaconAt(sameMidB, sameMidB.getHash(), 3, 3 * spe, 23,
                1_700_000_220L);
        stakeByTip.put(sameTipA.getHash(), List.of(stake));
        stakeByTip.put(sameTipB.getHash(), List.of(stake));
        GhostService sameGhost = ghostAt(sameBase.getHash());
        assertEquals(GhostService.AdoptDecision.UNKNOWN,
                sameGhost.decideAdoptBranch(store, sameTipB.getHash(), sameTipA.getHash(), 1),
                "indistinguishable same-slot siblings defer instead of picking by hash");
        assertEquals(GhostService.AdoptDecision.UNKNOWN,
                sameGhost.decideAdoptBranch(store, sameTipA.getHash(), sameTipB.getHash(), 1),
                "antisymmetry: both directions defer, so re-hashing cannot force adoption");
        assertEquals(sameBase.getHash(), sameGhost.executeGhost(sameBase.getHash(), store),
                "GHOST defers on indistinguishable siblings instead of hash-picking a side");

        // Same-slot siblings with DIFFERENT block times still defer: block time
        // is a proposer-controlled header field inside the slot window, so an
        // equivocating proposer must not flip the winner with an earlier stamp.
        blocks = new HashMap<>();
        stakeByTip = new HashMap<>();
        childrenByParent = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        Block timeBase = beaconAt(genesis, genesis.getHash(), 1, spe, 1, 1_700_000_300L);
        Block timeMidA = beaconAt(timeBase, timeBase.getHash(), 2, 2 * spe, 40,
                1_700_000_310L);
        Block timeMidB = beaconAt(timeBase, timeBase.getHash(), 2, 2 * spe, 41,
                1_700_000_320L);
        Block timeTipA = beaconAt(timeMidA, timeMidA.getHash(), 3, 3 * spe, 42,
                1_700_000_330L);
        Block timeTipB = beaconAt(timeMidB, timeMidB.getHash(), 3, 3 * spe, 43,
                1_700_000_340L);
        assertTrue(timeMidA.getTimeSeconds() < timeMidB.getTimeSeconds(),
                "precondition: one same-slot sibling has an earlier block time");
        stakeByTip.put(timeTipA.getHash(), List.of(stake));
        stakeByTip.put(timeTipB.getHash(), List.of(stake));
        GhostService timeGhost = ghostAt(timeBase.getHash());
        assertEquals(GhostService.AdoptDecision.UNKNOWN,
                timeGhost.decideAdoptBranch(store, timeTipB.getHash(), timeTipA.getHash(), 1),
                "same-slot siblings with different times defer instead of picking the earlier time");
        assertEquals(GhostService.AdoptDecision.UNKNOWN,
                timeGhost.decideAdoptBranch(store, timeTipA.getHash(), timeTipB.getHash(), 1),
                "antisymmetry: the earlier timestamp cannot win in either caller direction");
        assertEquals(timeBase.getHash(), timeGhost.executeGhost(timeBase.getHash(), store),
                "GHOST defers on same-slot different-time siblings instead of time-picking");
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
                    return new ArrayList<>(childrenByParent.getOrDefault(
                            (Sha256Hash) args[0], List.of()));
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
