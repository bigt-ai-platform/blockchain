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
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Utils;
import net.bigtai.server.service.RandaoService;
import net.bigtai.server.service.SlotService;
import net.bigtai.store.BlockStoreInterface;

/**
 * H10 (2026-12-01 review): the bootstrap window is a property of the chain's
 * history, not of the current finality lag. An ancestry that HAS finalized an
 * epoch keeps the window closed even when this chain's tip is 20 epochs past
 * that finality — the shape of a long finality stall.
 *
 * <p>Red against the old rule: it only searched the last
 * {@code BOOTSTRAP_FINALITY_LAG_EPOCHS} (4) epochs, found no finality there,
 * and reopened the window, so any active-set key was accepted for the slot.
 */
class BootstrapWindowFinalityLagTest {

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
    void aTwentyEpochFinalityLagDoesNotReopenTheWindow() throws Exception {
        PQKey keyA = PQKey.createNew();
        PQKey keyB = PQKey.createNew();
        support.addSeed(keyA, 1_000);
        support.addSeed(keyB, 1_000);

        // The ancestry finalized epoch 1 in b3; the chain then ran 18 more
        // epochs WITHOUT finalizing anything (the stall).
        Block b21 = support.chainWithFinalityAtEpochOne(21, keyA, keyB);
        long slot = 22 * support.spe;
        Block candidateA = support.signedBeacon(b21, slot, slot, 1, keyA, new ArrayList<>());
        Block candidateB = support.signedBeacon(b21, slot, slot, 2, keyB, new ArrayList<>());

        assertFalse(check.bootstrapWindow(store, 20, slot, candidateA),
                "an ancestry that finalized epoch 1 stays out of the bootstrap window even "
                        + "20 epochs later — the old lag rule reopened it");

        List<StakeRecord> active = SlotService.getValidatorSnapshot(20, b21.getHash(), store, support.spe);
        assertTrue(active != null && active.size() == 2, "the boundary snapshot exists for the election");
        byte[] mix = RandaoService.seedForAncestry(candidateA, slot, support.spe, store);
        long expected = SlotService.selectProposerForSlot(slot, active, mix);
        assertTrue(expected >= 0 && expected < active.size(), "one elected proposer");
        String elected = Utils.HEX.encode(active.get((int) expected).getPubkey());
        String keyAHex = Utils.HEX.encode(keyA.getPubKey());

        Block electedBeacon = elected.equals(keyAHex) ? candidateA : candidateB;
        Block nonElectedBeacon = elected.equals(keyAHex) ? candidateB : candidateA;
        assertTrue(check.verifyProposerSignature(electedBeacon, store),
                "the elected proposer is accepted once the ancestry is finalized");
        assertFalse(check.verifyProposerSignature(nonElectedBeacon, store),
                "a non-elected active-set key is rejected — bootstrap membership must not be reachable");
    }
}
