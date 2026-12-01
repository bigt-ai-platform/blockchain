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
 * H10 (2026-12-01 review): a node replaying from genesis keeps its LOCAL
 * finality view parked at the genesis checkpoint while the blocks it replays
 * already carry the finalizing attestations. The window must follow the
 * REPLAYED ancestry, not the parked local marker: once the replayed ancestry
 * is finalized, exactly the elected proposer is accepted.
 */
class ColdStartReplayClosesOnAncestryTest {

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
    void replayAcceptsExactlyTheElectedProposerWithLocalFinalityParked() throws Exception {
        PQKey keyA = PQKey.createNew();
        PQKey keyB = PQKey.createNew();
        support.addSeed(keyA, 1_000);
        support.addSeed(keyB, 1_000);

        Block b21 = support.chainWithFinalityAtEpochOne(21, keyA, keyB);

        // A cold-start node's own markers: finality parked at epoch 1 and no
        // ckpt row at all. The predicate must not read these.
        support.pos.put("randao/finalized_selection_epoch", "1".getBytes(java.nio.charset.StandardCharsets.UTF_8));

        long slot = 22 * support.spe;
        Block candidateA = support.signedBeacon(b21, slot, slot, 1, keyA, new ArrayList<>());
        Block candidateB = support.signedBeacon(b21, slot, slot, 2, keyB, new ArrayList<>());

        assertFalse(check.bootstrapWindow(store, 20, slot, candidateA),
                "the replayed ancestry is finalized, so the window is closed");

        List<StakeRecord> active = SlotService.getValidatorSnapshot(20, b21.getHash(), store, support.spe);
        byte[] mix = RandaoService.seedForAncestry(candidateA, slot, support.spe, store);
        long expected = SlotService.selectProposerForSlot(slot, active, mix);
        String elected = Utils.HEX.encode(active.get((int) expected).getPubkey());
        Block electedBeacon = elected.equals(Utils.HEX.encode(keyA.getPubKey())) ? candidateA : candidateB;
        Block nonElectedBeacon = elected.equals(Utils.HEX.encode(keyA.getPubKey())) ? candidateB : candidateA;

        assertTrue(check.verifyProposerSignature(electedBeacon, store),
                "the elected proposer of the finalized replayed ancestry is accepted");
        assertFalse(check.verifyProposerSignature(nonElectedBeacon, store),
                "the parked local finality must not reopen membership authentication");
    }
}
