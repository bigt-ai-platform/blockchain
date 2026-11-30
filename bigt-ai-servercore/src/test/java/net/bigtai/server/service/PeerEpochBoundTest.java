package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * H-3 (phase-2 review): the epoch a peer advertises is multiplied by the epoch
 * length. {@code 2^59 * 32} overflows to 0, so the boundary walk fell through
 * to GENESIS and a peer could "finalize" epoch 2^59 at the genesis hash. The
 * multiplication is exact and an advertised epoch beyond this node's chain is
 * rejected.
 */
class PeerEpochBoundTest {

    @Test
    void anOverflowingEpochHasNoBoundary() throws Exception {
        NetworkParameters params = TestParams.get();
        RecordingStore store = new RecordingStore(params);

        assertNull(CasperService.epochBoundaryHash(1L << 59, store.tip.getHash(), 10L,
                params.getSlotsPerEpoch(), store.proxy()),
                "2^59 * slotsPerEpoch must not overflow into epoch 0's boundary");
    }

    @Test
    void aPeerCannotAdoptAnAnchorFarBeyondThisNodesChain() throws Exception {
        NetworkParameters params = TestParams.get();
        RecordingStore store = new RecordingStore(params);
        CasperService casper = new CasperService();
        set(casper, "networkParameters", params);

        assertFalse(casper.adoptFinalizedAnchor(1L << 59,
                UtilGeneseBlock.createGenesis(params).getHash(), store.proxy()),
                "an anchor epoch of 2^59 must be rejected");
        assertFalse(casper.isCheckpointFinalized(1L << 59));
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static final class RecordingStore implements InvocationHandler {
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Map<String, byte[]> pos = new HashMap<>();
        final Block tip;
        final TXReward reward;

        RecordingStore(NetworkParameters params) throws Exception {
            Block genesis = UtilGeneseBlock.createGenesis(params);
            blocks.put(genesis.getHash(), genesis);
            Block b = Block.createBlock(params, genesis, genesis);
            b.setBlockType(BlockType.BLOCKTYPE_BEACON);
            Transaction rtx = new Transaction(params);
            RewardInfo ri = new RewardInfo();
            ri.setChainlength(10L);
            ri.setPrevRewardHash(genesis.getHash());
            ri.setBlocks(new HashSet<>());
            rtx.setData(ri.toByteArray());
            b.addTransaction(rtx);
            blocks.put(b.getHash(), b);
            tip = b;
            reward = new TXReward(b.getHash(), true, false, genesis.getHash(), null, 10L);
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
                    return reward;
                case "getPosState":
                    return pos.get(arguments[0] + "/" + arguments[1]);
                case "savePosState":
                    pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    return null;
                case "deletePosState":
                    pos.remove(arguments[0] + "/" + arguments[1]);
                    return null;
                case "getPosStateKeysByServicePrefix":
                    return new HashSet<String>();
                case "getRewardConfirmed":
                    return true;
                case "getRewardChainLength":
                    return 10L;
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
