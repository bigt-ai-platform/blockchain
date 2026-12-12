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
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-20 review item 2: a proposer must not NAME a block the confirming
 * verifier rejects. {@code ServiceVerifyReward} turns a referenced block's
 * FailState into an Invalid beacon; if the sweep keeps re-naming it every slot
 * the head never advances (the initial-issuance replay halt).
 *
 * <p>Before the fix the sweep only filtered on type, missing dependency and
 * spent inputs, so this candidate was referenced forever.
 */
class ProducerSweepSkipsVerifierRejectedBlockTest {

    @Test
    void aVerifierRejectedCandidateIsNotReferenced() throws Exception {
        NetworkParameters params = TestParams.get();
        Block goodBlock = Block.setBlock7(params, Sha256Hash.of("prev".getBytes()),
                Sha256Hash.of("branch".getBytes()), BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Block invalidBlock = Block.setBlock7(params, Sha256Hash.of("prev-invalid".getBytes()),
                Sha256Hash.of("branch".getBytes()), BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Sha256Hash good = goodBlock.getHash();
        Sha256Hash invalid = invalidBlock.getHash();

        BlockStoreInterface store = proxyStore(List.of(invalid, good));

        ServiceBaseConfirmation sweep = new ServiceBaseConfirmation(new ServerConfiguration(), params,
                new CacheBlockService(), new ObjectMapper()) {
            @Override
            protected BlockWrap getCachedBlockWrap(Sha256Hash hash, BlockStoreInterface s) {
                Block b = invalid.equals(hash) ? invalidBlock : goodBlock;
                return new BlockWrap(b, BlockEvaluation.buildInitial(b), params);
            }

            @Override
            public boolean hasMissingDependency(BlockWrap wrap, BlockStoreInterface s) {
                return false;
            }

            @Override
            public void rehabilitateInvalidBlocks(BlockStoreInterface s, long cutoffheight) {
            }

            @Override
            protected SolidityState checkReferencedBlockForSweep(Block block, BlockStoreInterface s) {
                return invalid.equals(block.getHash())
                        ? SolidityState.getFailState()
                        : SolidityState.getSuccessState();
            }

            @Override
            public void connectUTXOs(Block block, List<net.bigtai.core.Transaction> txs,
                    BlockStoreInterface s) {
            }

            @Override
            public void connectUTXOs(Block block, BlockStoreInterface s) {
            }

            @Override
            protected void connectTypeSpecificUTXOs(Block block, BlockStoreInterface s) {
            }

            @Override
            public void calculateBlockOrderMatchingResult(Block block, BlockStoreInterface s) {
            }
        };

        Set<BlockWrap> blocks = new HashSet<>();
        sweep.addAllUnconfirmedBlocks(blocks, 0L, null, false, store, null);

        assertEquals(1, blocks.size(), "only the valid candidate is referenced");
        assertEquals(good, blocks.iterator().next().getBlockHash());
        assertFalse(blocks.stream().anyMatch(b -> invalid.equals(b.getBlockHash())),
                "a block the verifier rejects must never be named by a beacon");
        assertTrue(ServiceBaseConfirmation.conflictParked.contains(invalid),
                "a deterministically invalid block is parked so it is not re-offered");
    }

    @Test
    void aThrownVerdictDoesNotEmptyTheReferenceSet() throws Exception {
        NetworkParameters params = TestParams.get();
        Block goodBlock = Block.setBlock7(params, Sha256Hash.of("prev".getBytes()),
                Sha256Hash.of("branch".getBytes()), BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Block throwingBlock = Block.setBlock7(params, Sha256Hash.of("prev-throw".getBytes()),
                Sha256Hash.of("branch".getBytes()), BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Sha256Hash good = goodBlock.getHash();
        Sha256Hash throwing = throwingBlock.getHash();

        BlockStoreInterface store = proxyStore(List.of(throwing, good));

        ServiceBaseConfirmation sweep = new ServiceBaseConfirmation(new ServerConfiguration(), params,
                new CacheBlockService(), new ObjectMapper()) {
            @Override
            protected BlockWrap getCachedBlockWrap(Sha256Hash hash, BlockStoreInterface s) {
                Block b = throwing.equals(hash) ? throwingBlock : goodBlock;
                return new BlockWrap(b, BlockEvaluation.buildInitial(b), params);
            }

            @Override
            public boolean hasMissingDependency(BlockWrap wrap, BlockStoreInterface s) {
                return false;
            }

            @Override
            public void rehabilitateInvalidBlocks(BlockStoreInterface s, long cutoffheight) {
            }

            @Override
            protected SolidityState checkReferencedBlockForSweep(Block block, BlockStoreInterface s) {
                if (throwing.equals(block.getHash())) {
                    throw new net.bigtai.exception.VerificationException.InvalidTransactionException(
                            "thrown verdict");
                }
                return SolidityState.getSuccessState();
            }

            @Override
            public void connectUTXOs(Block block, List<net.bigtai.core.Transaction> txs,
                    BlockStoreInterface s) {
            }

            @Override
            public void connectUTXOs(Block block, BlockStoreInterface s) {
            }

            @Override
            protected void connectTypeSpecificUTXOs(Block block, BlockStoreInterface s) {
            }

            @Override
            public void calculateBlockOrderMatchingResult(Block block, BlockStoreInterface s) {
            }
        };

        Set<BlockWrap> blocks = new HashSet<>();
        sweep.addAllUnconfirmedBlocks(blocks, 0L, null, false, store, null);

        assertEquals(1, blocks.size(), "the good candidate is still referenced");
        assertEquals(good, blocks.iterator().next().getBlockHash());
        assertFalse(blocks.stream().anyMatch(b -> throwing.equals(b.getBlockHash())));
    }

    private static BlockStoreInterface proxyStore(List<Sha256Hash> candidates) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                ProducerSweepSkipsVerifierRejectedBlockTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        switch (method.getName()) {
                            case "hashesFromNonChainHeigth":
                                return new ArrayList<>(candidates);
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
    }
}
