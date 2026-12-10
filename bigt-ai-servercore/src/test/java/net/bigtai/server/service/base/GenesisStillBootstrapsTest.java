package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.store.BlockStoreInterface;

/**
 * H10 (2026-12-01 review): the genesis escape hatch is exactly the
 * pre-finality region. Before any finalized epoch, a genesis seed authenticates
 * the first STAKE-confirming beacons even when no validator snapshot exists
 * yet. The first finality closes the window and the transition is one-way.
 */
class GenesisStillBootstrapsTest {

    private BootstrapWindowTestSupport support;
    private ServiceBaseCheck check;
    private BlockStoreInterface store;

    @BeforeEach
    void setUp() {
        ServiceBaseCheck.clearVerificationCaches();
        support = new BootstrapWindowTestSupport();
        check = support.check();
        store = support.store();
    }

    @AfterEach
    void tearDown() {
        ServiceBaseCheck.clearVerificationCaches();
    }

    @Test
    void genesisSeedsAuthenticateBeforeTheFirstFinalityAndTheWindowThenStaysClosed() throws Exception {
        PQKey seed = PQKey.createNew();
        support.addSeed(seed, 1_000);

        // Genesis has no active set yet: the first beacons confirm the STAKE
        // deposits, so the boundary read is empty and the genesis seed is the
        // only authentication path.
        long slot1 = 1 * support.spe;
        Block b1 = support.beacon(support.genesis, slot1, slot1, 1);
        support.emptyActiveAnchors.add(b1.getHash());
        long slot2 = 2 * support.spe;
        Block firstStake = support.signedBeacon(b1, slot2, slot2, 2, seed, new ArrayList<>());

        assertTrue(check.bootstrapWindow(store, 0, slot2, firstStake),
                "before any finalized epoch the window is open");
        assertTrue(check.verifyProposerSignature(firstStake, store),
                "a genesis seed authenticates the first STAKE-confirming beacon");

        // C1 (2026-12-17 review): finality now reads the validator set at the
        // epoch boundary itself. The bootstrap read above is the one that models
        // a missing snapshot; once the chain carries the certificate, epoch 1's
        // boundary set is derivable, so the certificate can close the window.
        support.emptyActiveAnchors.remove(b1.getHash());

        // The chain now carries the certificate that finalizes epoch 1.
        Block b2 = support.beacon(b1, slot2, slot2, 22);
        Block b3 = support.beacon(b2, 3 * support.spe, 3 * support.spe, 3,
                List.of(support.vote(seed, 1, support.genesis.getHash(), b1.getHash()),
                        support.vote(seed, 2, b1.getHash(), b2.getHash())));
        Block b4 = support.beacon(b3, 4 * support.spe, 4 * support.spe, 4);
        Block afterFinality = support.beacon(b4, 5 * support.spe, 5 * support.spe, 5);

        assertFalse(check.bootstrapWindow(store, 3, 5 * support.spe, afterFinality),
                "the first finalized epoch closes the window");

        // One-way: another empty epoch does not reopen it.
        Block later = support.beacon(afterFinality, 6 * support.spe, 6 * support.spe, 6);
        assertFalse(check.bootstrapWindow(store, 4, 6 * support.spe, later),
                "the window never reopens after the first finality");
    }
}
