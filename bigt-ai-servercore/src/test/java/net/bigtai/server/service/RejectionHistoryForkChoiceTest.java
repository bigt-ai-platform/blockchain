package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreService;

/**
 * Phase 2 regression: fork choice is a function of chain/verified-block state,
 * not node-local rejection history; persistent verdicts are context + wire
 * proof bound.
 */
class RejectionHistoryForkChoiceTest {

    private final NetworkParameters params = new TestParams();

    private Block block(String tag) {
        Block b = Block.setBlock7(params, Sha256Hash.of(("prev-" + tag).getBytes()),
                Sha256Hash.of(("branch-" + tag).getBytes()),
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        b.setTime(1_700_000_000L + tag.hashCode());
        return b;
    }

    @Test
    void differentRejectionHistoriesSelectTheSameGhostTip() throws Exception {
        Block root = block("root");
        Block childA = block("child-a");
        Block childB = block("child-b");
        // Equal-weight siblings with no SlotData are ordered by the earlier
        // block time (never by the hash).
        String expected = childA.getTimeSeconds() <= childB.getTimeSeconds()
                ? childA.getHash().toString() : childB.getHash().toString();

        FakeStore shared = new FakeStore();
        shared.blocks.put(root.getHash(), root);
        shared.blocks.put(childA.getHash(), childA);
        shared.blocks.put(childB.getHash(), childB);
        shared.children.put(root.getHash(), new ArrayList<>(List.of(childA.getHash(), childB.getHash())));

        GhostService nodeA = ghost();
        GhostService nodeB = ghost();
        // One node rejected a sibling during its own reconnect attempt; the
        // other never saw the failure. Fork choice must not depend on this hint.
        nodeA.rejectBlock(childA.getHash());
        nodeA.rejectBlock(childB.getHash());

        Sha256Hash tipA = nodeA.executeGhost(root.getHash(), shared.proxy());
        Sha256Hash tipB = nodeB.executeGhost(root.getHash(), shared.proxy());
        assertEquals(expected, tipA.toString(), "retry hints must not change GHOST");
        assertEquals(tipA, tipB, "delivery/rejection history must not split fork choice");
    }

    @Test
    void retryHintEvictionIsOrderedNotClearAll() {
        GhostService ghost = new GhostService();
        Sha256Hash first = Sha256Hash.of("first".getBytes());
        ghost.rejectBlock(first);
        // Fill to the default bound; the first-inserted hint is evicted alone.
        for (int i = 0; i < 8192; i++) {
            ghost.rejectBlock(Sha256Hash.of(("hint-" + i).getBytes()));
        }
        assertFalse(ghost.isRejected(first), "oldest retry hint evicted");
        assertTrue(ghost.isRejected(Sha256Hash.of("hint-1".getBytes())),
                "newer retry hints survive an ordered eviction");
    }

    @Test
    void consensusInvalidVerdictIsContextAndWireBoundAndSurvivesRestart() {
        Block bad = block("invalid");
        Block other = block("other");
        FakeStore store = new FakeStore();
        store.blocks.put(bad.getHash(), bad);
        store.blocks.put(other.getHash(), other);
        BlockStoreInterface first = store.proxy();
        assertFalse(BlockStoreService.isConsensusInvalid(bad, first),
                "no verdict before a deterministic rejection");

        BlockStoreService.markConsensusInvalid(bad, first, "invalid signature proof");
        assertTrue(BlockStoreService.isConsensusInvalid(bad, first));
        assertFalse(BlockStoreService.isConsensusInvalid(other, first));

        // "Restart": a fresh store proxy over the same durable rows.
        FakeStore restarted = new FakeStore();
        restarted.blocks.putAll(store.blocks);
        restarted.pos.putAll(store.pos);
        assertTrue(BlockStoreService.isConsensusInvalid(bad, restarted.proxy()),
                "a genuinely invalid block stays rejected after restart");
    }

    @Test
    void unsubstantiatedOrTransientFailuresAreNotConsensusInvalid() {
        assertTrue(net.bigtai.server.service.base.ServiceVerifyReward
                .isDeterministicConsensusInvalid(
                        new net.bigtai.exception.VerificationException("bad signature")));
        assertFalse(net.bigtai.server.service.base.ServiceVerifyReward
                .isDeterministicConsensusInvalid(
                        new net.bigtai.exception.VerificationException.MissingDependencyException("missing")));
        assertFalse(net.bigtai.server.service.base.ServiceVerifyReward
                .isDeterministicConsensusInvalid(
                        new net.bigtai.server.data.TransientCheckException("store read failed")));
        assertFalse(net.bigtai.server.service.base.ServiceVerifyReward
                .isDeterministicConsensusInvalid(
                        new net.bigtai.exception.BlockStoreException("connection lost")));
        assertFalse(net.bigtai.server.service.base.ServiceVerifyReward
                .isDeterministicConsensusInvalid(new java.io.InterruptedIOException("interrupted")));
        assertFalse(net.bigtai.server.service.base.ServiceVerifyReward
                .isDeterministicConsensusInvalid(
                        new VerificationWrapper(new net.bigtai.server.data.TransientCheckException("read"))),
                "a verification wrapper around a transient cause is not a verdict");
    }

    @Test
    void explicitBlockInvalidVerdictSurvivesGenericWrappers() {
        net.bigtai.exception.BlockInvalidException invalid =
                new net.bigtai.exception.BlockInvalidException("STAKE proof of possession does not verify");
        assertEquals(net.bigtai.server.service.base.ServiceVerifyReward.FailureVerdict.CONSENSUS_INVALID,
                net.bigtai.server.service.base.ServiceVerifyReward.classifyFailure(invalid));
        assertEquals(net.bigtai.server.service.base.ServiceVerifyReward.FailureVerdict.CONSENSUS_INVALID,
                net.bigtai.server.service.base.ServiceVerifyReward.classifyFailure(
                        new net.bigtai.exception.VerificationException("wrapped generic wrapper", invalid)));
        assertEquals(net.bigtai.server.service.base.ServiceVerifyReward.FailureVerdict.CONSENSUS_INVALID,
                net.bigtai.server.service.base.ServiceVerifyReward.classifyFailure(
                        new net.bigtai.exception.BlockStoreException("wrapped", invalid)));
        assertTrue(net.bigtai.server.service.base.ServiceVerifyReward
                .isDeterministicConsensusInvalid(
                        new net.bigtai.exception.VerificationException("context", invalid)));
    }

    @Test
    void forkChoiceLossAndGenericVerificationWrappersRemainRetryable() {
        net.bigtai.exception.VerificationException forkLoss =
                new net.bigtai.exception.VerificationException.ForkChoiceLossException(
                        "beacon loses slot to confirmed marker");
        assertEquals(net.bigtai.server.service.base.ServiceVerifyReward.FailureVerdict.FORK_CHOICE_LOSS,
                net.bigtai.server.service.base.ServiceVerifyReward.classifyFailure(forkLoss));
        assertFalse(net.bigtai.server.service.base.ServiceVerifyReward
                .isDeterministicConsensusInvalid(forkLoss));

        net.bigtai.exception.VerificationException genericWrapper =
                new net.bigtai.exception.VerificationException(new IllegalStateException("boom"));
        assertEquals(net.bigtai.server.service.base.ServiceVerifyReward.FailureVerdict.UNCLASSIFIED,
                net.bigtai.server.service.base.ServiceVerifyReward.classifyFailure(genericWrapper),
                "a generic VerificationException(cause) wrapper is not an explicit verdict");
        assertFalse(net.bigtai.server.service.base.ServiceVerifyReward
                .isDeterministicConsensusInvalid(genericWrapper));

        net.bigtai.exception.VerificationException genericMessageWrapper =
                new net.bigtai.exception.VerificationException("context failed",
                        new IllegalStateException("boom"));
        assertFalse(net.bigtai.server.service.base.ServiceVerifyReward
                .isDeterministicConsensusInvalid(genericMessageWrapper));

        net.bigtai.exception.VerificationException legacyForkLoss =
                new net.bigtai.exception.VerificationException(
                        " .sameSlot is failed: beacon loses slot 1 to confirmed marker");
        assertEquals(net.bigtai.server.service.base.ServiceVerifyReward.FailureVerdict.FORK_CHOICE_LOSS,
                net.bigtai.server.service.base.ServiceVerifyReward.classifyFailure(legacyForkLoss));
        assertFalse(net.bigtai.server.service.base.ServiceVerifyReward
                .isDeterministicConsensusInvalid(legacyForkLoss));
    }

    @Test
    void storeReadFailureOnValidityVerdictDefersGhostInsteadOfSelectingBlock() throws Exception {
        Block root = block("defer-root");
        Block child = block("defer-child");
        FakeStore store = new FakeStore();
        store.blocks.put(root.getHash(), root);
        store.blocks.put(child.getHash(), child);
        store.children.put(root.getHash(), new ArrayList<>(List.of(child.getHash())));
        BlockStoreInterface proxy = store.proxy();
        BlockStoreService.markConsensusInvalid(child, proxy, "invalid signature proof");
        store.failPosReads = true;

        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> BlockStoreService.isConsensusInvalid(child, proxy),
                "a pos_state read error must not be reported as 'not invalid'");
        GhostService ghost = ghost();
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> ghost.executeGhost(root.getHash(), proxy),
                "GHOST must defer instead of treating an unreadable proof as valid");
    }

    private static final class VerificationWrapper
            extends net.bigtai.exception.VerificationException {
        private static final long serialVersionUID = 1L;

        VerificationWrapper(Throwable cause) {
            super("wrapped", cause);
        }
    }

    private GhostService ghost() throws Exception {
        GhostService g = new GhostService();
        set(g, "networkParameters", params);
        return g;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static final class FakeStore implements InvocationHandler {
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final Map<Sha256Hash, List<Sha256Hash>> children = new HashMap<>();
        final Map<String, byte[]> pos = new LinkedHashMap<>();
        boolean failPosReads;

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "get":
                    return blocks.get((Sha256Hash) args[0]);
                case "getRewardChainChildren": {
                    List<Sha256Hash> list = children.get((Sha256Hash) args[0]);
                    return list == null ? new ArrayList<>() : new ArrayList<>(list);
                }
                case "getBlockEvaluationsByhashs":
                case "getMaxConfirmedReward":
                    return null;
                case "getPosState":
                    if (failPosReads) {
                        throw new net.bigtai.exception.BlockStoreException("injected pos read failure");
                    }
                    return pos.get(args[0] + "/" + args[1]);
                case "savePosState":
                    pos.put(args[0] + "/" + args[1], (byte[]) args[2]);
                    return null;
                case "deletePosState":
                    pos.remove(args[0] + "/" + args[1]);
                    return null;
                case "toString":
                    return "FakeStore";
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
        }
    }
}
