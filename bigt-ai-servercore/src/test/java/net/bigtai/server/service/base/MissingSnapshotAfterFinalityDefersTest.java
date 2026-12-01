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
 * H10 (2026-12-01 review): after the ancestry finalized, the membership
 * fallback is gone. A beacon whose boundary validator snapshot is missing is a
 * MISSING CHAIN FACT: the predicate returns false so the caller defers and
 * retries, instead of authenticating any active-set member.
 *
 * <p>The second test builds the identical shape BEFORE finality and shows the
 * genesis-seed fallback still authenticates there, so the post-finality false
 * is the new rule and not a broken fixture.
 */
class MissingSnapshotAfterFinalityDefersTest {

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
    void postFinalityBeaconWithNoBoundarySnapshotIsDeferred() throws Exception {
        PQKey voter = PQKey.createNew();
        support.addSeed(voter, 1_000);

        Block b1 = support.beacon(support.genesis, support.spe, support.spe, 1);
        Block b2 = support.beacon(b1, 2 * support.spe, 2 * support.spe, 2);
        Block b3 = support.beacon(b2, 3 * support.spe, 3 * support.spe, 3,
                List.of(support.vote(voter, 1, support.genesis.getHash(), b1.getHash()),
                        support.vote(voter, 2, b1.getHash(), b2.getHash())));
        Block b4 = support.beacon(b3, 4 * support.spe, 4 * support.spe, 4);
        // The boundary snapshot for the checked beacon is missing: the boundary
        // beacon's ancestry active set reads empty (a node that has not derived
        // it yet), not an empty VALIDATOR SET.
        support.emptyActiveAnchors.add(b4.getHash());

        long slot = 5 * support.spe;
        Block candidate = support.signedBeacon(b4, slot, slot, 5, voter, new ArrayList<>());

        assertFalse(check.verifyProposerSignature(candidate, store),
                "a finalized ancestry with no boundary snapshot must DEFER, never authenticate "
                        + "the active-set member by membership");
    }

    @Test
    void theSameShapeBeforeFinalityStillAuthenticatesByGenesisSeed() throws Exception {
        PQKey voter = PQKey.createNew();
        support.addSeed(voter, 1_000);

        Block b1 = support.beacon(support.genesis, support.spe, support.spe, 1);
        Block b2 = support.beacon(b1, 2 * support.spe, 2 * support.spe, 2);
        Block b3 = support.beacon(b2, 3 * support.spe, 3 * support.spe, 3);
        Block b4 = support.beacon(b3, 4 * support.spe, 4 * support.spe, 4);
        support.emptyActiveAnchors.add(b4.getHash());

        long slot = 5 * support.spe;
        Block candidate = support.signedBeacon(b4, slot, slot, 5, voter, new ArrayList<>());

        assertTrue(check.verifyProposerSignature(candidate, store),
                "before finality the window is open and the genesis seed authenticates");
    }
}
