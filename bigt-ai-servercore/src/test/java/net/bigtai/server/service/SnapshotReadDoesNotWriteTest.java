package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * H-12 (phase-2 review): a snapshot must never be persisted by a READ path.
 * {@code getValidatorSnapshot} used to derive the boundary row and save it as a
 * side effect, so a read-only/replaying store, an evidence check, or a fork
 * verification could mutate the election state of the node.
 */
class SnapshotReadDoesNotWriteTest {

    @Test
    void readingAMissingBoundarySnapshotDoesNotSaveIt() throws Exception {
        NetworkParameters params = TestParams.get();
        RecordingStore store = new RecordingStore(params);
        Block boundary = store.boundary;

        List<StakeRecord> read = SlotService.getValidatorSnapshot(5L, boundary.getHash(),
                store.proxy(), params.getSlotsPerEpoch());

        assertEquals(1, read.size(), "the read must still return the derived chain set");
        assertFalse(store.saved.containsKey("posvalidators/"
                + SlotService.boundarySnapshotKey(5L, boundary.getHash())),
                "a snapshot derived while reading must not be persisted");
        assertEquals(0, store.saveCalls, "the read path must not write any pos_state row");
    }

    private static final class RecordingStore implements InvocationHandler {
        final Map<String, byte[]> pos = new HashMap<>();
        final Map<String, byte[]> saved = new HashMap<>();
        final List<StakeRecord> active;
        final Block boundary;
        int saveCalls;

        RecordingStore(NetworkParameters params) throws Exception {
            active = new ArrayList<>();
            StakeRecord seeded = new StakeRecord(new byte[] { 9 },
                    net.bigtai.core.StakeWeights.MIN_STAKE, null);
            seeded.setActivatedEpoch(0L);
            active.add(seeded);
            Block genesis = UtilGeneseBlock.createGenesis(params);
            boundary = Block.createBlock(params, genesis, genesis);
            boundary.setBlockType(BlockType.BLOCKTYPE_BEACON);
            Transaction rtx = new Transaction(params);
            RewardInfo ri = new RewardInfo();
            ri.setChainlength(5L * params.getSlotsPerEpoch());
            ri.setPrevRewardHash(genesis.getHash());
            ri.setBlocks(new java.util.HashSet<>());
            rtx.setData(ri.toByteArray());
            boundary.addTransaction(rtx);
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] arguments) {
            switch (method.getName()) {
                case "getPosState":
                    return pos.get(arguments[0] + "/" + arguments[1]);
                case "savePosState":
                    saveCalls++;
                    saved.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    return null;
                case "getActiveStakeDepositsOnAncestry":
                    return new ArrayList<>(active);
                case "getActiveStakeDeposits":
                    return new ArrayList<>(active);
                case "get":
                    return boundary.getHash().equals(arguments[0]) ? boundary : null;
                case "getRewardChainLength":
                    return 5L;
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
