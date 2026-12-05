package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.ChainBlockQueue;

/**
 * FC-N2 (2026-12-11 review): self-signed {@code tip+1} beacons share the honest
 * beacon's chainlength. Ordered only by chainlength, a flood of rows whose
 * parent never arrives can fill the entire connect window forever. The window
 * must put rows whose parent is already stored first, with a deterministic
 * tie-break.
 */
class ChainQueuePrioritizationTest {

    @Test
    void aConnectableRowBeatsASameChainlengthFloodWhoseParentIsMissing() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        long tip = 1L;
        long tipPlusOne = tip + 1;

        List<ChainBlockQueue> rows = new ArrayList<>();
        // 300 forged tip+1 rows: earlier inserttime, so the old order put them
        // ahead of the honest row; their parent is not stored.
        for (int i = 0; i < 300; i++) {
            Sha256Hash missingParent = Sha256Hash.of(("missing-" + i).getBytes());
            rows.add(queueRow(params, genesis, missingParent, tipPlusOne, 0L, "junk-" + i));
        }
        ChainBlockQueue honest = queueRow(params, genesis, genesis.getHash(), tipPlusOne, 9_999L, "honest");
        rows.add(honest);

        BlockStoreService service = new BlockStoreService();
        set(service, "networkParameters", params);
        Method m = BlockStoreService.class.getDeclaredMethod("prioritizeConnectable",
                List.class, BlockStoreInterface.class);
        m.setAccessible(true);
        m.invoke(service, rows, storeKnowing(genesis));

        assertEquals(honest, rows.get(0),
                "the row whose parent is already stored must be scanned first");
    }

    private static ChainBlockQueue queueRow(NetworkParameters params, Block genesis,
            Sha256Hash rewardParent, long chainlength, long inserttime, String tag) {
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(rewardParent);
        ri.setBlocks(new HashSet<>());
        Transaction rtx = new Transaction(params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        Transaction tagTx = new Transaction(params);
        tagTx.setData(tag.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        b.addTransaction(tagTx);
        return new ChainBlockQueue(b.getHash().getBytes(), b.unsafeBitcoinSerialize(),
                chainlength, false, inserttime);
    }

    private static BlockStoreInterface storeKnowing(Block known) {
        return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                ChainQueuePrioritizationTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if (method.getName().equals("get")) {
                        return known.getHash().equals(args[0]) ? known : null;
                    }
                    if (method.getName().equals("toString")) {
                        return "known-parent-store";
                    }
                    if (method.getName().equals("hashCode")) {
                        return System.identityHashCode(proxy);
                    }
                    if (method.getName().equals("equals")) {
                        return proxy == args[0];
                    }
                    return null;
                });
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
