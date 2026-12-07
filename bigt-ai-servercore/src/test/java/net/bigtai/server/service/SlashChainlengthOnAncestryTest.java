package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * STK-N22 (2026-12-13 review): the correlation penalty numerator must count
 * slashes recorded on the anchor's branch, not a branch-blind per-pubkey row.
 */
class SlashChainlengthOnAncestryTest {

    private final NetworkParameters params = TestParams.get();

    @Test
    void onlyBranchConfirmedSlashPositionsCount() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block onBranch = beacon(genesis, genesis.getHash(), 100L);
        Block anchor = beacon(onBranch, onBranch.getHash(), 200L);
        Block offBranch = beacon(genesis, genesis.getHash(), 150L);

        byte[] pubkey = new byte[33];
        pubkey[0] = 9;
        String pk = Utils.HEX.encode(pubkey);

        Sha256Hash generation = Sha256Hash.of("generation".getBytes(StandardCharsets.UTF_8));
        Map<String, byte[]> branchRows = new HashMap<>();
        branchRows.put(pk + ":" + onBranch.getHash(),
                ("100:" + generation).getBytes(StandardCharsets.UTF_8));
        branchRows.put(pk + ":" + offBranch.getHash(),
                ("150:" + generation).getBytes(StandardCharsets.UTF_8));

        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        blocks.put(onBranch.getHash(), onBranch);
        blocks.put(anchor.getHash(), anchor);
        blocks.put(offBranch.getHash(), offBranch);
        Store store = new Store(blocks, branchRows, pk, "150", generation);

        assertEquals(100L, StakeService.slashChainlengthOnAncestry(pubkey, anchor.getHash(), 200L,
                store.proxy()),
                "an off-branch slash must not win over the slash on this ancestry");
    }

    private Block beacon(Block parent, Sha256Hash prevRewardHash, long chainlength) {
        Block block = Block.createBlock(params, parent, parent);
        block.setBlockType(BlockType.BLOCKTYPE_BEACON);
        block.setHeight(chainlength);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevRewardHash, new java.util.HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private static final class Store implements InvocationHandler {
        private final Map<Sha256Hash, Block> blocks;
        private final Map<String, byte[]> branchRows;
        private final String pubkeyHex;
        private final String legacyPosition;
        private final Sha256Hash generation;

        Store(Map<Sha256Hash, Block> blocks, Map<String, byte[]> branchRows, String pubkeyHex,
                String legacyPosition, Sha256Hash generation) {
            this.blocks = blocks;
            this.branchRows = branchRows;
            this.pubkeyHex = pubkeyHex;
            this.legacyPosition = legacyPosition;
            this.generation = generation;
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "get":
                    return blocks.get(args[0]);
                case "getPosStateByServicePrefix": {
                    Map<String, byte[]> out = new HashMap<>();
                    String prefix = (String) args[1];
                    for (Map.Entry<String, byte[]> e : branchRows.entrySet()) {
                        if (e.getKey().startsWith(prefix)) {
                            out.put(e.getKey(), e.getValue());
                        }
                    }
                    return out;
                }
                case "getStakeDeposit": {
                    net.bigtai.core.StakeRecord row = new net.bigtai.core.StakeRecord(
                            (byte[]) args[0], java.math.BigInteger.ONE, null);
                    row.setBlockHash(generation);
                    return row;
                }
                case "getPosState":
                    if ("posslash".equals(args[0]) && pubkeyHex.equals(args[1])) {
                        return legacyPosition.getBytes(StandardCharsets.UTF_8);
                    }
                    return null;
                case "getRewardChainLength":
                    return -1L;
                case "toString":
                    return "slash-ancestry-store";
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
                    return null;
            }
        }
    }
}
