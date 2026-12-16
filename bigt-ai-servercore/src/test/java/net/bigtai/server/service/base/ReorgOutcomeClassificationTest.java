package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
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
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * Phase 2: the reconnect outcome carries a quarantine candidate ONLY for a
 * deterministic consensus-invalid verdict. Missing dependencies, store failures
 * and interruptions remain retryable.
 */
class ReorgOutcomeClassificationTest {

    private final NetworkParameters params = new TestParams();
    private final Block genesis = UtilGeneseBlock.createGenesis(params);

    private Block newHead() {
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        b.setHeight(1);
        b.setLastMiningRewardBlock(1);
        b.setTime(genesis.getTimeSeconds() + 1);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(genesis.getHash(), new HashSet<>(), 1).toByteArray());
        b.addTransaction(tx);
        b.invalidateTransactionHashes();
        return b;
    }

    private ServiceVerifyReward.ReorgOutcome attempt(Block newHead, RuntimeException failure)
            throws Exception {
        ServiceVerifyReward verifier = new ServiceVerifyReward(mock(ServerConfiguration.class),
                params, mock(CacheBlockService.class), Json.jsonmapper()) {
            @Override
            public Block findSplit(Block newChainHead, Block oldChainHead, BlockStoreInterface store) {
                return genesis;
            }

            @Override
            protected LinkedList<Block> getPartialChain(Block higher, Block lower,
                    BlockStoreInterface store) {
                LinkedList<Block> out = new LinkedList<>();
                if (higher.getHash().equals(newHead.getHash())) {
                    out.add(newHead);
                }
                return out;
            }

            @Override
            protected SolidityState probeWinnerSolidity(Block winning, BlockStoreInterface store) {
                return SolidityState.getSuccessState();
            }

            @Override
            public void verifyRewardChainConfirmReferenced(Block block, BlockStoreInterface store) {
                throw failure;
            }
        };
        return verifier.handleNewBestChainAttempt(newHead, store(newHead, newHead.getHash()),
                null, false);
    }

    @Test
    void transientReconnectFailuresDoNotProduceAQuarantineCandidate() throws Exception {
        Block head = newHead();
        for (RuntimeException transientFailure : List.of(
                new net.bigtai.exception.VerificationException.MissingDependencyException("missing ref"),
                new net.bigtai.server.data.TransientCheckException("store read failed"),
                new net.bigtai.exception.VerificationException.ForkChoiceLossException(
                        "beacon loses slot to a currently confirmed marker"),
                new net.bigtai.exception.VerificationException(new IllegalStateException("generic wrapper")),
                new RuntimeException(new java.io.InterruptedIOException("interrupted")))) {
            ServiceVerifyReward.ReorgOutcome outcome = attempt(head, transientFailure);
            assertTrue(outcome.reconnectFailed(), transientFailure.toString());
            assertNull(outcome.rejected(), "transient failure must not quarantine: "
                    + transientFailure);
            assertNull(outcome.rejectionReason());
        }
    }

    @Test
    void deterministicConsensusInvalidFailureProducesARejectedOutcome() throws Exception {
        Block head = newHead();
        ServiceVerifyReward.ReorgOutcome outcome = attempt(head,
                new net.bigtai.exception.VerificationException("bad beacon signature"));
        assertTrue(outcome.reconnectFailed());
        assertEquals(head.getHash(), outcome.rejected());
        assertFalse(outcome.rejectionReason() == null || outcome.rejectionReason().isEmpty(),
                "the verdict carries its reason");
    }

    private BlockStoreInterface store(Block newHead, Sha256Hash tipHash) {
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        blocks.put(newHead.getHash(), newHead);
        InvocationHandler handler = (proxy, method, args) -> {
            switch (method.getName()) {
                case "get":
                    return blocks.get((Sha256Hash) args[0]);
                case "getMaxConfirmedReward": {
                    TXReward tip = new TXReward();
                    tip.setBlockHash(genesis.getHash());
                    tip.setChainLength(0L);
                    return tip;
                }
                case "getRewardChainLength":
                    return ((Sha256Hash) args[0]).equals(genesis.getHash()) ? 0L : 1L;
                case "getPosState":
                case "getBlockEvaluationsByhashs":
                case "getRewardChainChildren":
                case "getActiveStakeDepositsOnAncestry":
                    return null;
                case "toString":
                    return "ReorgClassificationStore";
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
        };
        return (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, handler);
    }
}
