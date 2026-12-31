package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.CasperService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * The reorg monotone-finality guard must derive its finalized anchor from the
 * current tip's own ancestry, never from this node's in-memory Casper
 * checkpoint. A local checkpoint at genesis must not open a below-finality
 * reorg when the chain itself proves epoch 1 finalized.
 */
class ReorgFinalityChainDerivedTest {

    @Test
    void belowFinalitySplitDefersEvenWhenLocalCheckpointIsGenesis() throws Exception {
        NetworkParameters params = new TestParams();
        params.setSlotsPerEpoch(8L);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);

        Block aPrev = genesis;
        Block split = null;
        for (long cl = 1; cl <= 17; cl++) {
            Block a = beacon(params, aPrev, cl, 0L);
            blocks.put(a.getHash(), a);
            if (cl == 7) {
                split = a;
            }
            aPrev = a;
        }
        Block head = aPrev;

        Block bPrev = split;
        for (long cl = 8; cl <= 18; cl++) {
            Block b = beacon(params, bPrev, cl, 1L);
            blocks.put(b.getHash(), b);
            bPrev = b;
        }
        Block newChainHead = bPrev;

        Map<String, byte[]> pos = new HashMap<>();
        pos.put("ancckpt/fold_" + Utils.HEX.encode(head.getHash().getBytes()),
                ("V|2\nH|" + head.getHash() + "|17|0|1|1\nG|1\n")
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        TXReward tip = new TXReward(head.getHash(), true, false, null, null, 17L);
        BlockStoreInterface store = store(params, blocks, pos, tip);
        final Block splitPoint = split;

        ServiceVerifyReward verifier = new ServiceVerifyReward(
                mock(ServerConfiguration.class), params, null, Json.jsonmapper()) {
            @Override
            public Block findSplit(Block newHead, Block oldHead, BlockStoreInterface s) {
                return splitPoint;
            }

            @Override
            protected LinkedList<Block> getPartialChain(Block higher, Block lower, BlockStoreInterface s) {
                return new LinkedList<>();
            }
        };
        // A local in-memory checkpoint at genesis would have permitted the
        // sibling branch; the chain-derived anchor at epoch 1 (cl 8) must refuse.
        CasperService localCasper = mock(CasperService.class);
        verifier.setCasperServiceProvider(new org.springframework.beans.factory.ObjectProvider<>() {
            @Override
            public CasperService getObject() {
                return localCasper;
            }

            @Override
            public CasperService getObject(Object... args) {
                return localCasper;
            }

            @Override
            public CasperService getIfAvailable() {
                return localCasper;
            }

            @Override
            public CasperService getIfUnique() {
                return localCasper;
            }
        });

        ServiceVerifyReward.ReorgOutcome outcome = verifier.handleNewBestChainAttempt(
                newChainHead, store, null, false);
        assertEquals(ServiceVerifyReward.ReorgStatus.DEFERRED, outcome.status(),
                "a below-finality split must defer off the ancestry-derived anchor, "
                        + "not the local Casper checkpoint");
    }

    private static Block beacon(NetworkParameters params, Block parent, long chainlength, long salt) {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setTime(parent.getTimeSeconds() + 1_000L + salt * 500L + chainlength);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new HashSet<>());
        Transaction tx = new Transaction(params);
        tx.setData(ri.toByteArray());
        b.addTransaction(tx);
        b.invalidateTransactionHashes();
        return b;
    }

    private static BlockStoreInterface store(NetworkParameters params, Map<Sha256Hash, Block> blocks,
            Map<String, byte[]> pos, TXReward tip) {
        return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                ReorgFinalityChainDerivedTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "get":
                            return blocks.get(args[0]);
                        case "getRewardChainLength": {
                            Block b = blocks.get(args[0]);
                            if (b == null || b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                                return -1L;
                            }
                            return new RewardInfo().parseChecked(
                                    b.getTransactions().get(0).getData()).getChainlength();
                        }
                        case "getRewardConfirmed":
                            return false;
                        case "getPosState":
                            return pos.get(args[0] + "/" + args[1]);
                        case "getMaxConfirmedReward":
                            return tip;
                        case "getParams":
                            return params;
                        case "toString":
                            return "reorgFinalityStore";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            Class<?> rt = method.getReturnType();
                            if (!rt.isPrimitive()) {
                                return null;
                            }
                            if (rt == boolean.class) {
                                return false;
                            }
                            if (rt == long.class) {
                                return 0L;
                            }
                            if (rt == int.class) {
                                return 0;
                            }
                            return 0;
                    }
                });
    }
}
