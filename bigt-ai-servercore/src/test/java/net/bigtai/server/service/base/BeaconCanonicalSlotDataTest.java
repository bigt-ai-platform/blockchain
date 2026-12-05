package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;

/**
 * VAL-N1 (2026-12-11 review): the proposer commitment is computed from a
 * REBUILT SlotData transaction, so the wire transaction must be byte-identical
 * to its canonical encoding. Otherwise a relayer can change a hash flag byte or
 * a non-consensus field and keep the signature valid while changing the block
 * hash.
 */
class BeaconCanonicalSlotDataTest {

    @Test
    void aNonCanonicalHashFlagIsRejected() throws Exception {
        SlotData sd = new SlotData(32, 1, 0, Sha256Hash.of("parent".getBytes()));
        sd.setProposerSignature(new byte[] { 1 });
        byte[] encoded = SlotDataCodec.encodeCompact(sd);

        // Layout: version(1) + slot(8) + epoch(8) + proposerIndex(8) + feePool(8),
        // then the first hash flag (parentHash).
        encoded[33] = 0x02;

        assertThrows(java.io.IOException.class, () -> SlotDataCodec.decodeCompact(encoded),
                "a hash flag other than 0/1 must not decode");
    }

    @Test
    void anAlteredLockTimeBreaksCanonicality() throws Exception {
        BootstrapWindowTestSupport support = new BootstrapWindowTestSupport();
        Block beacon = support.beacon(support.genesis, 10, 1, 7);

        Transaction slotTx = null;
        for (Transaction tx : beacon.getTransactions()) {
            if (SlotDataCodec.isSlotData(tx.getDataClassName())) {
                slotTx = tx;
                break;
            }
        }
        SlotData sd = SlotDataCodec.of(beacon);
        ServiceBaseCheck check = support.check();

        assertTrue(canonical(check, beacon, slotTx, sd), "the fixture is canonical");

        slotTx.setLockTime(123456789L);
        assertFalse(canonical(check, beacon, slotTx, sd),
                "an altered lock time changes the wire bytes but not the commitment preimage");
    }

    private static boolean canonical(ServiceBaseCheck check, Block block, Transaction tx, SlotData sd)
            throws Exception {
        Method m = ServiceBaseCheck.class.getDeclaredMethod("slotDataTransactionCanonical",
                Block.class, Transaction.class, SlotData.class);
        m.setAccessible(true);
        return (boolean) m.invoke(check, block, tx, sd);
    }
}
