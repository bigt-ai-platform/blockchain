package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.TXReward;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.RandaoService;
import net.bigtai.store.BlockStoreInterface;

/**
 * F-05 (2026-11-29 review): the bootstrap election window was held open by
 * {@code serverConfiguration.getPeerFinalizedChainLength()}, which is the MAX of
 * every peer's advertised claim. One peer could therefore disable strict
 * proposer election indefinitely. The gated predicate uses only this node's own
 * chain-derived finality lag.
 */
class BootstrapWindowPredicateTest {

    @AfterEach
    void clearGate() {
        System.clearProperty(L0ConsensusFixGate.BOOTSTRAP_WINDOW_EPOCH_PROPERTY);
    }

    @Test
    void chainDerivedConvergenceIsPeerIndependent() {
        assertFalse(ServiceBaseCheck.finalizedSeedConvergedOnChain(0, 100, 4),
                "no finalized seed yet");
        assertTrue(ServiceBaseCheck.finalizedSeedConvergedOnChain(5, 7, 4));
        assertTrue(ServiceBaseCheck.finalizedSeedConvergedOnChain(5, 9, 4));
        assertFalse(ServiceBaseCheck.finalizedSeedConvergedOnChain(5, 10, 4),
                "finality is too far behind the confirmed tip");
        assertFalse(ServiceBaseCheck.finalizedSeedConvergedOnChain(-1, 10, 4));
    }

    @Test
    void legacyPeerPredicateIsUnchangedWhenTheGateIsOff() {
        assertFalse(L0ConsensusFixGate.bootstrapWindowActive(0));
        assertFalse(ServiceBaseCheck.finalizedSeedConverged(0, 100, -1));
        // A peer claim above the local finalized position keeps the old window
        // open — this is exactly the behaviour the gate replaces.
        assertFalse(ServiceBaseCheck.finalizedSeedConverged(5, 100, 200));
        assertTrue(ServiceBaseCheck.finalizedSeedConverged(5, 200, 100));
        assertTrue(ServiceBaseCheck.finalizedSeedConverged(5, 100, -1));
    }

    @Test
    void gateActivatesAtItsEpoch() {
        System.setProperty(L0ConsensusFixGate.BOOTSTRAP_WINDOW_EPOCH_PROPERTY, "12");
        assertFalse(L0ConsensusFixGate.bootstrapWindowActive(11));
        assertTrue(L0ConsensusFixGate.bootstrapWindowActive(12));
    }

    /**
     * Second-review finding: the pure helper was tested, but nothing drove the
     * live predicate with G5 active and a hostile peer claim. A regression that
     * moved the gate check below the peer read (or dropped the early return)
     * would have passed every existing test.
     */
    @Test
    void activeGateIgnoresAnEnormousPeerFinalizedChainlength() throws Exception {
        System.setProperty(L0ConsensusFixGate.BOOTSTRAP_WINDOW_EPOCH_PROPERTY, "0");
        NetworkParameters params = TestParams.get();
        ServerConfiguration config = mock(ServerConfiguration.class);
        when(config.getPeerFinalizedChainLength()).thenReturn(Long.MAX_VALUE);
        ServiceBaseCheck check = new ServiceBaseCheck(config, params, null, null);
        // Constructor wiring must not decide the predicate.
        org.mockito.Mockito.clearInvocations(config);

        long slots = params.getSlotsPerEpoch();
        long[] tipChainlength = { 7L * slots };
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState("randao", RandaoService.FINALIZED_SELECTION_EPOCH_KEY))
                .thenReturn("5".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        TXReward tip = mock(TXReward.class);
        when(tip.getChainLength()).thenAnswer(invocation -> tipChainlength[0]);
        when(store.getMaxConfirmedReward()).thenReturn(tip);

        Method predicate = ServiceBaseCheck.class.getDeclaredMethod(
                "finalizedSelectionSeedIsChainFact", BlockStoreInterface.class);
        predicate.setAccessible(true);

        assertTrue((Boolean) predicate.invoke(check, store),
                "lag 2 <= 4 must converge even while a peer advertises MAX_VALUE");
        verify(config, never()).getPeerFinalizedChainLength();

        tipChainlength[0] = 100L * slots;
        assertFalse((Boolean) predicate.invoke(check, store),
                "lag 95 > 4 must keep the bootstrap window open on local evidence only");
        verify(config, never()).getPeerFinalizedChainLength();
    }
}
