/*******************************************************************************
 *  Copyright   2018  Inasset GmbH.
 *
 *******************************************************************************/
package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.PQKey;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.StakeService;
import net.bigtai.store.DatabaseFullBlockStoreBase;

/**
 * Multi-validator slot-advance test (plan/fix-pos-beacon-forks.md §7): with 3
 * equal-stake validators and no chain-derived validator snapshot, a proposer
 * that builds one beacon per slot makes the canonical chain advance one beacon
 * per slot with no sibling chainlengths.
 *
 * <p>Deliberately does NOT assert any "only the lowest-pubkey validator is
 * accepted" rule: tightening the pre-snapshot window that way rejects honest
 * live beacons (the deposit set is only eventually consistent across nodes) and
 * stalled the 3-node prod mesh. The pre-snapshot window is closed by WRITING the
 * validator snapshot on confirmation
 * ({@code ServiceVerifyReward.processConfirmedPosState}); this test covers the
 * production/confirmation half.
 */
public class MultiValidatorSlotAdvanceTest extends AbstractIntegrationTest {

    @org.springframework.beans.factory.annotation.Autowired
    private StakeService stakeService;

    @org.springframework.beans.factory.annotation.Autowired
    private SlotService slotService;

    private List<PQKey> validators;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        // Same-JVM shared services: drop stale fork-choice/casper state.
        ghostService.restoreState();
        casperService.restoreState();
        validators = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            PQKey k = PQKey.createNew();
            StakeRecord rec = new StakeRecord(k.getPubKey(), StakeService.MIN_STAKE, k.getPubKeyHash());
            store.saveStakeDeposit(rec);
            stakeService.activateValidator(k.getPubKey(), 0, store);
            validators.add(k);
        }
    }

    @Test
    public void canonicalChainAdvancesOneBeaconPerSlotWithoutSiblings() throws Exception {
        long spe = networkParameters.getSlotsPerEpoch();
        // C3 (unconditional) refuses a slot far ahead of the chain, so start
        // near genesis; slot 1 is not an epoch-start slot -> no fee-pool path.
        long startSlot = 1;
        int slots = 4;

        long before = cacheBlockService.getMaxConfirmedReward(store).getChainLength();
        for (int i = 0; i < slots; i++) {
            Block b = slotService.proposeBeaconBlock(startSlot + i, electedKey(startSlot + i), store);
            assertNotNull(b, "a registered validator must produce a beacon at slot " + (startSlot + i));
            blockGraph.updateChain(false);
        }

        TXReward after = cacheBlockService.getMaxConfirmedReward(store);
        assertEquals(before + slots, after.getChainLength(),
                "the canonical chain must advance one beacon per proposed slot");
        assertEquals(0, siblingHeights(),
                "no two confirmed beacons may share a chainlength");
    }

    /** The private key of the slot's elected proposer (all candidates are test keys). */
    private PQKey electedKey(long slot) throws Exception {
        long spe = networkParameters.getSlotsPerEpoch();
        List<StakeRecord> set = SlotService.selectionValidators(slot,
                (Block) slotService.confirmedTipBlock(store), store, spe);
        long idx = slotService.selectProposer(slot, store);
        assertNotNull(idx >= 0 && idx < set.size(), "slot " + slot + " must have an elected proposer");
        byte[] pub = set.get((int) idx).getPubkey();
        for (PQKey k : validators) {
            if (java.util.Arrays.equals(k.getPubKey(), pub)) {
                return k;
            }
        }
        throw new IllegalStateException("slot " + slot + " elects a key the test does not hold");
    }

    /** Number of confirmed chainlengths carrying more than one txreward row. */
    private long siblingHeights() throws Exception {
        try (java.sql.PreparedStatement ps = ((DatabaseFullBlockStoreBase) store).getConnection().prepareStatement(
                "select count(*) from (select chainlength from txreward where confirmed "
                        + "group by chainlength having count(*) > 1) s")) {
            try (java.sql.ResultSet rs = ps.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }
}
