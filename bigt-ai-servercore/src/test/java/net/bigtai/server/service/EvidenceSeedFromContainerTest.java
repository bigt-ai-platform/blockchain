package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * H-5 (phase-2 review): the proposer named by a SLASHING proof must be elected
 * with the seed of the block that CARRIES the evidence (the container's
 * ancestry), not with this node's current confirmed tip. The old code combined
 * a container-derived validator set with a tip-derived seed, so two nodes could
 * authenticate different proposers for the same evidence.
 */
class EvidenceSeedFromContainerTest {

    @Test
    void evidenceSeedComesFromTheContainerNotTheLocalTip() throws Exception {
        NetworkParameters params = TestParams.get();
        long slotsPerEpoch = params.getSlotsPerEpoch();
        RecordingStore store = new RecordingStore(params);
        long slot = 4 * slotsPerEpoch; // epoch 4: seed boundary is epoch 2

        byte[] mixFromContainer = RandaoService.seedForAncestry(store.container, slot, slotsPerEpoch,
                store.proxy());
        byte[] mixFromLocalTip = RandaoService.seedForAncestry(store.localTip, slot, slotsPerEpoch,
                store.proxy());
        assertNotEquals(Sha256Hash.wrap(mixFromContainer), Sha256Hash.wrap(mixFromLocalTip),
                "precondition: the two branches must yield different election seeds");

        long chosenSlot = -1;
        long idxContainer = -1;
        long idxTip = -1;
        for (long s = slot; s < slot + slotsPerEpoch; s++) {
            long a = SlotService.selectProposerForSlot(s, store.validators, mixFromContainer);
            long b = SlotService.selectProposerForSlot(s, store.validators, mixFromLocalTip);
            if (a != b) {
                chosenSlot = s;
                idxContainer = a;
                idxTip = b;
                break;
            }
        }
        org.junit.jupiter.api.Assertions.assertTrue(chosenSlot >= 0,
                "precondition: some slot in the epoch must elect differently under the two seeds");

        byte[] elected = StakeService.expectedProposerPubkeyForEvidence(store.container, chosenSlot,
                store.proxy(), slotsPerEpoch);

        assertArrayEquals(store.validators.get((int) idxContainer).getPubkey(), elected,
                "the evidence proposer must follow the container's ancestry seed");
        assertNotEquals(idxTip, idxContainer);
    }

    private static final class RecordingStore implements InvocationHandler {
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final List<StakeRecord> validators = new ArrayList<>();
        final Block localTip;
        final Block container;
        final TXReward tip;

        RecordingStore(NetworkParameters params) throws Exception {
            Block genesis = UtilGeneseBlock.createGenesis(params);
            blocks.put(genesis.getHash(), genesis);
            // Two branches that diverge BEFORE the seed boundary (epoch 2), so
            // their pre-boundary hashes differ. Sibling boundary blocks that
            // share a parent now yield the same fallback seed (2026-12-22
            // item 36), so the branches must diverge earlier to test the seed
            // source.
            long s = params.getSlotsPerEpoch();
            Block a1 = beacon(params, genesis, 0, 0);
            Block a2 = beacon(params, a1, 0, s);
            Block a3 = beacon(params, a2, 0, 2 * s);
            Block b1 = beacon(params, genesis, 1, 0);
            Block b2 = beacon(params, b1, 1, s);
            Block b3 = beacon(params, b2, 1, 2 * s);
            for (Block b : List.of(a1, a2, a3, b1, b2, b3)) {
                blocks.put(b.getHash(), b);
            }
            localTip = a3;
            container = b3;
            tip = new TXReward(a3.getHash(), true, false, genesis.getHash(), null, 1L);
            StakeRecord first = new StakeRecord(new byte[] { 1, 1 },
                    net.bigtai.core.StakeWeights.MIN_STAKE, null);
            first.setActivatedEpoch(0L);
            validators.add(first);
            StakeRecord second = new StakeRecord(new byte[] { 2, 2 },
                    net.bigtai.core.StakeWeights.MIN_STAKE, null);
            second.setActivatedEpoch(0L);
            validators.add(second);
        }

        private Block beacon(NetworkParameters params, Block parent, int proposerIndex, long slot)
                throws Exception {
            Block b = Block.createBlock(params, parent, parent);
            b.setBlockType(BlockType.BLOCKTYPE_BEACON);
            Transaction rtx = new Transaction(params);
            RewardInfo ri = new RewardInfo();
            ri.setChainlength(slot);
            ri.setPrevRewardHash(parent.getHash());
            ri.setBlocks(new HashSet<>());
            rtx.setData(ri.toByteArray());
            b.addTransaction(rtx);
            SlotData sd = new SlotData(slot, slot / params.getSlotsPerEpoch(), proposerIndex,
                    parent.getHash());
            b.addTransaction(SlotDataCodec.toTransaction(params, sd));
            b.setTime(parent.getTimeSeconds() + 1 + proposerIndex);
            return b;
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] arguments) {
            switch (method.getName()) {
                case "get":
                    return blocks.get(arguments[0]);
                case "getMaxConfirmedReward":
                    return tip;
                case "getActiveStakeDepositsOnAncestry":
                    return new ArrayList<>(validators);
                case "getActiveStakeDeposits":
                    return new ArrayList<>(validators);
                case "getPosState":
                    return null;
                case "getBlockEvaluationsByhashs":
                    return null;
                case "toString":
                    return "RecordingStore";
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
