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
        assertFalse(ServiceBaseCheck.finalizedSeedConverged(0, 39000, 66072),
                "fsep<=0 means no finalized seed: never enforce strict election");
    }

    @Test
    public void laggingNodeKeepsWindowOpen() {
        // eu2 at the wedge: tip 39000, peers finalized 66072.
        assertFalse(ServiceBaseCheck.finalizedSeedConverged(4874, 39000, 66072),
                "confirmed tip below peers' finalized checkpoint must stay lenient");
    }

    @Test
    public void convergedNodeEnforcesElection() {
        assertTrue(ServiceBaseCheck.finalizedSeedConverged(8259, 73032, 66072),
                "tip at/after peers' finalized checkpoint enforces strict election");
    }

    @Test
    public void unknownPeerFinalityDoesNotDisableElection() {
        // Without a peer reference we cannot disprove convergence: trust the seed.
        assertTrue(ServiceBaseCheck.finalizedSeedConverged(8259, 73032, -1),
                "unknown peer finalized length must not permanently relax election");
    }
}
