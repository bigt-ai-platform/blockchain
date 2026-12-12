package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;

/**
 * H1 (2026-12-07 review): the producer's reference sweep must skip the one
 * candidate whose chain read is temporarily unavailable, not cancel the whole
 * proposal (which would leave the slot with zero references).
 */
class ProducerSweepTransientSkipTest {

    @Test
    void oneUnreadableCandidateDoesNotCancelTheProposal() throws Exception {
        NetworkParameters params = TestParams.get();
        Block goodBlock = Block.setBlock7(params, Sha256Hash.of("prev".getBytes()),
                Sha256Hash.of("branch".getBytes()), BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Sha256Hash bad = Sha256Hash.of("bad-candidate".getBytes());
        Sha256Hash good = goodBlock.getHash();

        BlockStoreInterface store = (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        switch (method.getName()) {
                            case "hashesFromNonChainHeigth":
                                return new ArrayList<>(List.of(bad, good));
                            case "toString":
                                return "SweepStore";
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
                                return null;
                        }
                    }
                });

        ServiceBaseConfirmation sweep = new ServiceBaseConfirmation(new ServerConfiguration(), params,
                new CacheBlockService(), new ObjectMapper()) {
            @Override
            protected BlockWrap getCachedBlockWrap(Sha256Hash hash, BlockStoreInterface s) {
                if (bad.equals(hash)) {
                    throw new net.bigtai.server.data.TransientCheckException("candidate read failed");
                }
                return new BlockWrap(goodBlock, BlockEvaluation.buildInitial(goodBlock), params);
            }

            @Override
            public boolean hasMissingDependency(BlockWrap wrap, BlockStoreInterface s) {
                return false;
            }

            @Override
            protected net.bigtai.server.data.SolidityState checkReferencedBlockForSweep(
                    Block block, BlockStoreInterface s) {
                // This unit fixture has no real block content; the verifier hook
                // is covered by ProducerSweepSkipsVerifierRejectedBlockTest.
                return net.bigtai.server.data.SolidityState.getSuccessState();
            }

            @Override
            public void rehabilitateInvalidBlocks(BlockStoreInterface s, long cutoffheight) {
                // no invalid-block rehabilitation in this unit fixture
            }

            @Override
            public void connectUTXOs(Block block, List<net.bigtai.core.Transaction> txs,
                    BlockStoreInterface s) {
                // no UTXO work in this unit fixture
            }

            @Override
            public void connectUTXOs(Block block, BlockStoreInterface s) {
                // no UTXO work in this unit fixture
            }

            @Override
            protected void connectTypeSpecificUTXOs(Block block, BlockStoreInterface s) {
                // no type-specific UTXO work in this unit fixture
            }

            @Override
            public void calculateBlockOrderMatchingResult(Block block, BlockStoreInterface s) {
                // no ORDER matching work in this unit fixture
            }
        };

        Set<BlockWrap> blocks = new HashSet<>();
        sweep.addAllUnconfirmedBlocks(blocks, 0L, null, false, store, null);

        assertEquals(1, blocks.size(), "the good candidate is still referenced");
        assertEquals(good, blocks.iterator().next().getBlockHash());
        assertFalse(blocks.stream().anyMatch(b -> bad.equals(b.getBlockHash())),
                "the unreadable candidate is skipped, not fatal");
        assertTrue(blocks.stream().anyMatch(b -> good.equals(b.getBlockHash())));
    }
}
