package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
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
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * H1 (2026-12-01 review): the voter set that decides the epoch reward split —
 * and the election set behind it — must be derived from the beacon's PARENT,
 * never from the block being checked and never from this node's confirmed tip.
 *
 * <p>Scenario: validator A attested the rewarded epoch on the parent, and
 * validator B attested it only on a later beacon. A node whose confirmed tip is
 * that later beacon would include B if it walked its own tip; a node that
 * evaluates the beacon against its parent must not. Two nodes at different tips
 * then compute different splits for the same beacon — the proposer's payout is
 * rejected on every node that confirmed one more beacon.
 */
class RewardVoterSetAnchoredOnParentTest {

    private NetworkParameters params;
    private long spe;

    @BeforeEach
    void setUp() {
        params = TestParams.get();
        spe = params.getSlotsPerEpoch();
        CasperService.resetEquivocationState();
    }

    @AfterEach
    void tearDown() {
        CasperService.resetEquivocationState();
    }

    @Test
    void theRewardVoterSetIsTheParentsNotTheNodesTip() throws Exception {
        PQKey joinedOnParent = PQKey.createNew();
        PQKey joinedAfterParent = PQKey.createNew();

        long parentChainlength = 6 * spe;
        long rewardedEpoch = parentChainlength / spe - 2; // SlotService.rewardVoterEpoch
        Block genesis = UtilGeneseBlock.createGenesis(params);

        // The parent beacon carries A's attestation for the rewarded epoch.
        Block parent = beacon(params, genesis, parentChainlength, 6 * spe, 1,
                vote(joinedOnParent, rewardedEpoch, 6 * spe - 1, genesis.getHash(),
                        Sha256Hash.of("parent-a".getBytes())));
        // A later confirmed beacon on top of the parent carries B's attestation.
        // B therefore "joins" the voter set only ABOVE the parent.
        Block tip = beacon(params, parent, parentChainlength + 1, 6 * spe + 1, 2,
                vote(joinedAfterParent, rewardedEpoch, 6 * spe, genesis.getHash(),
                        Sha256Hash.of("tip-b".getBytes())));
        // The beacon under evaluation extends the parent (not the tip).
        Block evaluated = beacon(params, parent, parentChainlength + 1, 6 * spe + 1, 3,
                (AttestationData) null);

        FakeStore store = new FakeStore(params, tip, parentChainlength + 1);
        store.blocks.put(genesis.getHash(), genesis);
        store.blocks.put(parent.getHash(), parent);
        store.blocks.put(tip.getHash(), tip);
        // The evaluated beacon is deliberately NOT stored: validity is a function
        // of the parent state, and the verifier must not need its own row.
        store.chainlengths.put(parent.getHash(), parentChainlength);
        store.chainlengths.put(tip.getHash(), parentChainlength + 1);

        Set<String> parentAnchored = Set.of(Utils.HEX.encode(joinedOnParent.getPubKey()));
        Set<String> tipAnchored = Set.of(Utils.HEX.encode(joinedOnParent.getPubKey()),
                Utils.HEX.encode(joinedAfterParent.getPubKey()));

        assertEquals(tipAnchored, CasperService.votersForEpoch(rewardedEpoch, store.proxy(), spe),
                "precondition: the old tip walk sees the validator that joined after the parent");
        assertNotEquals(parentAnchored, tipAnchored,
                "precondition: the parent and tip views must differ for this test to prove anything");

        assertEquals(parentAnchored, SlotService.rewardVotersFor(evaluated, store.proxy(), spe),
                "the reward voter set must be read from the beacon's PARENT ancestry, "
                        + "not from this node's confirmed tip");
    }

    @Test
    void twoNodesAtDifferentTipsAgreeOnTheRewardVoterSet() throws Exception {
        PQKey joinedOnParent = PQKey.createNew();
        PQKey joinedAfterParent = PQKey.createNew();

        long parentChainlength = 6 * spe;
        long rewardedEpoch = parentChainlength / spe - 2;
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block parent = beacon(params, genesis, parentChainlength, 6 * spe, 1,
                vote(joinedOnParent, rewardedEpoch, 6 * spe - 1, genesis.getHash(),
                        Sha256Hash.of("p2-a".getBytes())));
        Block tip = beacon(params, parent, parentChainlength + 1, 6 * spe + 1, 2,
                vote(joinedAfterParent, rewardedEpoch, 6 * spe, genesis.getHash(),
                        Sha256Hash.of("t2-b".getBytes())));
        Block evaluated = beacon(params, parent, parentChainlength + 1, 6 * spe + 1, 3,
                (AttestationData) null);

        FakeStore behind = new FakeStore(params, parent, parentChainlength);
        FakeStore ahead = new FakeStore(params, tip, parentChainlength + 1);
        for (FakeStore s : List.of(behind, ahead)) {
            s.blocks.put(genesis.getHash(), genesis);
            s.blocks.put(parent.getHash(), parent);
            s.blocks.put(tip.getHash(), tip);
            s.chainlengths.put(parent.getHash(), parentChainlength);
            s.chainlengths.put(tip.getHash(), parentChainlength + 1);
        }

        assertEquals(SlotService.rewardVotersFor(evaluated, behind.proxy(), spe),
                SlotService.rewardVotersFor(evaluated, ahead.proxy(), spe),
                "a node one beacon ahead must compute the SAME reward voter set");
        assertEquals(Set.of(Utils.HEX.encode(joinedOnParent.getPubKey())),
                SlotService.rewardVotersFor(evaluated, ahead.proxy(), spe));
    }

    // ---- fixture -------------------------------------------------------------

    private AttestationData vote(PQKey key, long targetEpoch, long slot, Sha256Hash canonicalCheckpoint,
            Sha256Hash head) {
        AttestationData a = new AttestationData();
        a.setSlot(slot);
        a.setEpoch(slot / Math.max(1, spe));
        a.setSourceEpoch(0);
        a.setTargetEpoch(targetEpoch);
        a.setBeaconBlockHash(head);
        a.setTargetCheckpoint(canonicalCheckpoint);
        a.setSourceCheckpoint(canonicalCheckpoint);
        a.setValidatorPubkey(key.getPubKey());
        net.bigtai.core.ValidatorPubkeyIndex.register(key.getPubKey());
        // Consensus counts only authentic votes: at the validator's assigned slot.
        a.setSlot(net.bigtai.core.AttestationData.assignedSlot(a.getValidatorPubkey(),
                a.getSlot() / params.getSlotsPerEpoch(), params.getSlotsPerEpoch()));
        net.bigtai.server.service.CasperService.useAttestationPolicy(params);
        AttestationSigner.sign(a, key, params);
        return a;
    }

    private Block beacon(NetworkParameters params, Block parent, long chainlength, long slot,
            int proposerIndex, AttestationData attestation) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        SlotData sd = new SlotData(slot, slot / Math.max(1, spe), proposerIndex, parent.getHash());
        List<AttestationData> atts = new ArrayList<>();
        if (attestation != null) {
            atts.add(attestation);
        }
        sd.setAttestations(atts);
        sd.setAttestationRoot(CasperService.computeAttestationRoot(atts));
        b.addTransaction(SlotDataCodec.toTransaction(params, sd));
        return b;
    }

    private static final class FakeStore implements InvocationHandler {
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Map<Sha256Hash, Long> chainlengths = new HashMap<>();
        final Block tipBlock;
        final long tipChainlength;
        final Map<String, byte[]> posState = new HashMap<>();

        FakeStore(NetworkParameters params, Block tipBlock, long tipChainlength) {
            this.tipBlock = tipBlock;
            this.tipChainlength = tipChainlength;
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "get":
                    return blocks.get(args[0]);
                case "getMaxConfirmedReward":
                    return new TXReward(tipBlock.getHash(), true, false, Sha256Hash.ZERO_HASH,
                            Sha256Hash.ZERO_HASH, tipChainlength);
                case "getRewardChainLength": {
                    Long cl = chainlengths.get(args[0]);
                    return cl == null ? -1L : cl;
                }
                case "getRewardConfirmed":
                    return Boolean.TRUE;
                case "getActiveStakeDeposits":
                case "getActiveStakeDepositsOnAncestry":
                    return new ArrayList<StakeRecord>();
                case "getPosState":
                    return posState.get(args[0] + "/" + args[1]);
                case "savePosState":
                    posState.put(args[0] + "/" + args[1], (byte[]) args[2]);
                    return null;
                case "getPosStateByServicePrefix":
                case "getPosStateKeysByServicePrefix":
                    return new HashSet<String>();
                case "deletePosStateByServiceKeyRange":
                    return null;
                case "toString":
                    return "FakeStore";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    return defaultValue(method.getReturnType());
            }
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) {
            return null;
        }
        if (type == boolean.class) {
            return Boolean.FALSE;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == double.class) {
            return 0d;
        }
        if (type == float.class) {
            return 0f;
        }
        if (type == short.class) {
            return (short) 0;
        }
        if (type == byte.class) {
            return (byte) 0;
        }
        if (type == char.class) {
            return (char) 0;
        }
        return null;
    }
}
