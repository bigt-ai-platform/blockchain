package net.bigtangle.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * The finalized-seeded proposer election may only be enforced once this node's
 * finality has CONVERGED with the mesh.
 *
 * <p>{@code RandaoService.selectionMixForSlot} returns this node's LATEST
 * finalized checkpoint hash as the election seed. While the node is replaying
 * history its finalized checkpoint is behind the peers', so the seed differs
 * from the mesh's and the locally elected proposer never matches the beacons
 * actually produced at those heights — strict election then rejects every
 * honest foreign beacon and the node freezes at its tip forever (eu2 wedged at
 * cl 39000; the next beacon deferred as "MissingCalculation" on a dependency
 * that was in fact the solid confirmed tip). The guard keeps the bootstrap
 * window open until the confirmed tip reaches the peers' finalized checkpoint.
 */
public class FinalizedSelectionSeedGuardTest {

    @Test
    public void noFinalizedSeedKeepsWindowOpen() {
        assertFalse(ServiceBaseCheck.finalizedSeedConverged(0, 38992, 66072),
                "fsep<=0 means no finalized seed: never enforce strict election");
    }

    @Test
    public void laggingFinalityKeepsWindowOpen() {
        // eu2 at the wedge: its finalized checkpoint is cl 38992 (fsep 4874)
        // while the mesh has finalized 66072 — the confirmed tip being at the
        // head does not matter, the SEED comes from the finalized checkpoint.
        assertFalse(ServiceBaseCheck.finalizedSeedConverged(4874, 38992, 66072),
                "finalized checkpoint behind the peers' must stay lenient");
    }

    @Test
    public void tipAtPeersFinalizedButOwnFinalityBehindStaysLenient() {
        // The exact trap the confirmed-tip test would have missed.
        assertFalse(ServiceBaseCheck.finalizedSeedConverged(4874, 38992, 66072),
                "tip reaching the peer finalized height must not enable strict election while own finality lags");
    }

    @Test
    public void convergedNodeEnforcesElection() {
        assertTrue(ServiceBaseCheck.finalizedSeedConverged(8259, 66072, 66072),
                "finalized checkpoint at/after the peers' enforces strict election");
    }

    @Test
    public void unknownPeerFinalityDoesNotDisableElection() {
        // Without a peer reference we cannot disprove convergence: trust the seed.
        assertTrue(ServiceBaseCheck.finalizedSeedConverged(8259, 66072, -1),
                "unknown peer finalized length must not permanently relax election");
    }
}
