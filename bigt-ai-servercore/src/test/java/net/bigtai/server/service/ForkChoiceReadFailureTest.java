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
}
