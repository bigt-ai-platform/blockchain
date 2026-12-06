package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.PubkeyLookupException;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * FC-N1 (2026-12-11 review): a fork-choice read failure must defer the pass.
 * {@code shouldAdoptBranch} used to fold a store/key lookup failure inside the
 * current branch's lookback into an empty vote map, so the material-length
 * shortcut could adopt a minority branch on the strength of a DB error.
 */
class ForkChoiceReadFailureTest {

    private GhostForkChoiceTestSupport support;

    @BeforeEach
    void setUp() {
        net.bigtai.server.service.base.ServiceBaseCheck.clearVerificationCaches();
        support = new GhostForkChoiceTestSupport();
    }

    @AfterEach
    void tearDown() {
        net.bigtai.server.service.base.ServiceBaseCheck.clearVerificationCaches();
    }

    @Test
    void aStoreFailureInTheCurrentLookbackDefersInsteadOfDeciding() throws Exception {
        GhostService ghost = support.ghost(
                GhostForkChoiceTestSupport.casperFinalizedAt(support.genesis.getHash()));
        BlockStoreInterface store = storeFailingAt(support.store(), support.currentMid.getHash(),
                new BlockStoreException("injected lookback failure"));

        assertThrows(TransientCheckException.class,
                () -> ghost.shouldAdoptBranch(store, support.current.getHash(),
                        support.candidate.getHash(), 3),
                "a read failure in the current branch's ancestry is not a vote tally");
    }

    @Test
    void aPubkeyLookupFailureInTheCurrentLookbackDefersInsteadOfDeciding() throws Exception {
        GhostService ghost = support.ghost(
                GhostForkChoiceTestSupport.casperFinalizedAt(support.genesis.getHash()));
        BlockStoreInterface store = storeFailingAt(support.store(), support.currentMid.getHash(),
                new PubkeyLookupException("injected key lookup failure", null));

        assertThrows(TransientCheckException.class,
                () -> ghost.shouldAdoptBranch(store, support.current.getHash(),
                        support.candidate.getHash(), 3),
                "a missing validator key is missing state, not a losing tally");
    }

    /**
     * FC-N7 (2026-12-12 review): the confirmed-chain LMD walk used to catch every
     * failure and return the votes seen so far. A node with one unreadable
     * ancestry block therefore under-counted the branch and could choose a
     * different GHOST head than its peers.
     */
    @Test
    void aChainWalkReadFailureDefersInsteadOfReturningAPartialVoteMap() throws Exception {
        GhostService ghost = support.ghost(null);
        BlockStoreInterface store = storeFailingAt(support.store(), support.currentMid.getHash(),
                new BlockStoreException("injected ancestry failure"));

        assertThrows(TransientCheckException.class,
                () -> ghost.deriveChainForkChoiceVotesFrom(support.current.getHash(), store),
                "an unreadable ancestry block is a deferral, not a smaller vote map");
    }

    @Test
    void aChainWalkMissingBlockDefersInsteadOfReturningAPartialVoteMap() throws Exception {
        GhostService ghost = support.ghost(null);
        BlockStoreInterface store = storeMissingAt(support.store(), support.currentMid.getHash());

        assertThrows(TransientCheckException.class,
                () -> ghost.deriveChainForkChoiceVotesFrom(support.current.getHash(), store),
                "an unstored intermediate block must defer, not end the walk early");
    }

    @Test
    void aTipReadFailureDefersInsteadOfUsingOnlyTheGossipView() throws Exception {
        GhostService ghost = support.ghost(null);
        BlockStoreInterface store = storeFailingMethod(support.store(), "getMaxConfirmedReward",
                new BlockStoreException("injected confirmed-tip failure"));

        assertThrows(TransientCheckException.class,
                () -> ghost.executeGhost(support.genesis.getHash(), store),
                "a failed confirmed-tip read must not collapse to 'the chain has no votes'");
    }

    /** Delegates every call to {@code delegate} but throws at {@code failHash}. */
    private static BlockStoreInterface storeFailingAt(BlockStoreInterface delegate, Sha256Hash failHash,
            Throwable failure) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                ForkChoiceReadFailureTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if (method.getName().equals("get") && args != null && args.length == 1
                            && failHash.equals(args[0])) {
                        throw failure;
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** Delegates every call but returns null at {@code missingHash}. */
    private static BlockStoreInterface storeMissingAt(BlockStoreInterface delegate, Sha256Hash missingHash) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                ForkChoiceReadFailureTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if (method.getName().equals("get") && args != null && args.length == 1
                            && missingHash.equals(args[0])) {
                        return null;
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    /** Delegates every call but throws when {@code methodName} is invoked. */
    private static BlockStoreInterface storeFailingMethod(BlockStoreInterface delegate, String methodName,
            Throwable failure) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                ForkChoiceReadFailureTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if (method.getName().equals(methodName)) {
                        throw failure;
                    }
                    try {
                        return method.invoke(delegate, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
