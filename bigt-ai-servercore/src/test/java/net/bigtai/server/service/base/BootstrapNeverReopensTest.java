package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.store.BlockStoreInterface;

/**
 * H10 (2026-12-01 review): once the ancestry finalized, NO later state — a
 * stale local finality marker, a marker pointing at a forked block, or a chain
 * that keeps growing without finalizing — may reopen the window. The transition
 * is one-way and is a pure function of the ancestry.
 */
class BootstrapNeverReopensTest {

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
    void staleAndForkedLocalMarkersWithALargeLagCannotReopenTheWindow() throws Exception {
        PQKey voter = PQKey.createNew();
        support.addSeed(voter, 1_000);
        Block last = support.chainWithFinalityAtEpochOne(5, voter);

        // Local finality state a replaying node could hold: a parked fsep and a
        // ckpt row that names a block on no branch. Neither is an input to the
        // window predicate, but the old implementation merged them through the
        // lag test on some nodes.
        support.pos.put("randao/finalized_selection_epoch", "1".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        support.pos.put("casper/ckpt_9", (net.bigtai.core.Sha256Hash.of(new byte[] { 9 })
                + ",true,true").getBytes(java.nio.charset.StandardCharsets.UTF_8));

        // Keep growing the chain with empty epochs so the current lag becomes
        // arbitrarily large. The finalized epoch stays on the ancestry.
        Block prev = last;
        for (int epoch = 6; epoch <= 40; epoch++) {
            long slot = epoch * support.spe;
            prev = support.beacon(prev, slot, slot, epoch);
            assertFalse(check.bootstrapWindow(store, epoch - 2, slot, prev),
                    "the window must stay closed at epoch " + epoch
                            + " — a lag (or a forked local marker) must not reopen it");
        }
    }
}
