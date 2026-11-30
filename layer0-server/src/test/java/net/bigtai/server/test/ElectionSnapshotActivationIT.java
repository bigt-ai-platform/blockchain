package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import net.bigtai.core.StakeRecord;
import net.bigtai.core.Utils;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.base.L0ConsensusFixGate;
import net.bigtai.store.BlockStoreInterface;

/**
 * K4/F-04: a deposit must not enter the frozen election snapshot before its
 * activation epoch. The snapshot's active-set query uses the boundary beacon's
 * CHAIN epoch (not its wall-clock slot epoch), so the activation delay is not
 * bypassed.
 */
public class ElectionSnapshotActivationIT extends AbstractIntegrationTest {

    @Autowired
    private StakeService stakeService;

    private BlockStoreInterface store;
    private byte[] pubkey;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        store = storeService.getStore();
        // Gate A is live (0) in the deployed mesh. The ELECTION-SNAPSHOT gate is
        // only configured for the activation under test below, so the first
        // boundary row a G2 reader consumes is the one at activation - 1.
        System.setProperty(L0ConsensusFixGate.EPOCH_PROPERTY, "0");
        pubkey = new byte[32];
        for (int i = 0; i < pubkey.length; i++) {
            pubkey[i] = (byte) (0xA0 + i);
        }
    }

    @AfterEach
    public void tearDown() throws Exception {
        System.clearProperty(L0ConsensusFixGate.ELECTION_SNAPSHOT_EPOCH_PROPERTY);
        System.clearProperty(L0ConsensusFixGate.EPOCH_PROPERTY);
        if (store != null && pubkey != null) {
            store.releaseStakeDeposit(pubkey);
        }
    }

    @Test
    public void aFreshDepositIsNotFrozenBeforeItsActivationEpoch() throws Exception {
        long spe = networkParameters.getSlotsPerEpoch();
        long current = SlotService.currentChainEpoch(store, spe);
        long activated = current + 5;
        // Configure the ELECTION-SNAPSHOT gate to activate at the deposit's
        // activation epoch. The boundary at activated - 1 is written before the
        // activation epoch but is the first row the G2 reader consumes; the old
        // code derived it with the wall epoch and admitted this deposit.
        System.setProperty(L0ConsensusFixGate.ELECTION_SNAPSHOT_EPOCH_PROPERTY, Long.toString(activated));
        StakeRecord deposit = new StakeRecord(pubkey, StakeService.MIN_STAKE, pubkey);
        deposit.setActivatedEpoch(activated);
        store.saveStakeDeposit(deposit);

        long snapshotEpoch = 1_000_000L + (System.nanoTime() & 0xFFFF);
        SlotService.snapshotValidatorsForEpoch(snapshotEpoch, null, store, spe, activated - 1);
        assertFalse(contains(SlotService.getValidatorSnapshot(snapshotEpoch, store)),
                "a deposit inside its activation delay must not be frozen, even at activation - 1");

        store.deletePosState("posvalidators", "validators_" + snapshotEpoch);
        SlotService.snapshotValidatorsForEpoch(snapshotEpoch, null, store, spe, activated);
        assertTrue(contains(SlotService.getValidatorSnapshot(snapshotEpoch, store)),
                "at its activation epoch the deposit may enter the snapshot");
        store.deletePosState("posvalidators", "validators_" + snapshotEpoch);
    }

    private boolean contains(List<StakeRecord> snapshot) {
        if (snapshot == null) {
            return false;
        }
        String hex = Utils.HEX.encode(pubkey);
        for (StakeRecord r : snapshot) {
            if (hex.equals(Utils.HEX.encode(r.getPubkey()))) {
                return true;
            }
        }
        return false;
    }
}
