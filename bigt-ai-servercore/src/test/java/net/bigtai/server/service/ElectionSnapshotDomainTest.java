package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.StakeRecord;
import net.bigtai.server.service.base.L0ConsensusFixGate;
import net.bigtai.store.BlockStoreInterface;

/**
 * F-04 (2026-11-29 review): the frozen {@code validators_} set was derived with
 * a WALL-CLOCK slot epoch while {@code activated_epoch} is a CHAIN epoch, so
 * {@code activated_epoch <= ?} admitted every deposit and the activation delay
 * was bypassed. Under the new gate the boundary beacon's chain epoch is used.
 */
class ElectionSnapshotDomainTest {

    @AfterEach
    void clearGates() {
        System.clearProperty(L0ConsensusFixGate.ELECTION_SNAPSHOT_EPOCH_PROPERTY);
        System.clearProperty(L0ConsensusFixGate.EPOCH_PROPERTY);
    }

    @Test
    void gatedSnapshotQueriesTheChainEpochDomain() throws Exception {
        System.setProperty(L0ConsensusFixGate.ELECTION_SNAPSHOT_EPOCH_PROPERTY, "0");
        RecordingStore store = new RecordingStore();
        // Legacy KEY domain (wall epoch 1000), chain-domain active-set query 7.
        SlotService.snapshotValidatorsForEpoch(1000L, null, store.proxy(), 32, 7L);
        assertEquals(7L, store.queriedEpoch, "the active set must use the boundary CHAIN epoch");
    }

    @Test
    void ungatedSnapshotKeepsTheLegacyWallEpoch() throws Exception {
        // Gate A active, new snapshot gate unset: reproduce the deployed
        // behaviour exactly (wall epoch passed to getActiveStakeDeposits).
        System.setProperty(L0ConsensusFixGate.EPOCH_PROPERTY, "0");
        RecordingStore store = new RecordingStore();
        SlotService.snapshotValidatorsForEpoch(1000L, null, store.proxy(), 32, 7L);
        assertEquals(1000L, store.queriedEpoch);
    }

    /**
     * K4 follow-up: the boundary beacon at {@code activation - 1} is the FIRST
     * row a G2 reader consumes, even though the gate is not active for that
     * boundary epoch. It must still be derived in the chain domain; otherwise
     * the wall epoch leaks the activation delay into the first G2 epoch.
     */
    @Test
    void gateConfiguredAtAFutureEpochUsesTheChainDomainForThePriorBoundary() throws Exception {
        System.setProperty(L0ConsensusFixGate.EPOCH_PROPERTY, "0"); // Gate A active
        System.setProperty(L0ConsensusFixGate.ELECTION_SNAPSHOT_EPOCH_PROPERTY, "10"); // G2 at A=10
        RecordingStore store = new RecordingStore();
        // Wall epoch 1000, boundary chain epoch 9 (activation - 1).
        SlotService.snapshotValidatorsForEpoch(1000L, null, store.proxy(), 32, 9L);
        assertEquals(9L, store.queriedEpoch,
                "the first G2-consumed boundary must not fall back to the wall epoch");
    }

    @Test
    void emptyActiveSetIsNeverFrozen() throws Exception {
        System.setProperty(L0ConsensusFixGate.ELECTION_SNAPSHOT_EPOCH_PROPERTY, "0");
        RecordingStore store = new RecordingStore();
        store.active = List.of();
        SlotService.snapshotValidatorsForEpoch(1000L, null, store.proxy(), 32, 7L);
        assertNull(store.pos.get("posvalidators/validators_1000"),
                "an empty set would make the epoch unproposable");
    }

    /**
     * Sixth-review finding 5: with G2 unset, the ancestry anchor must not be
     * resolved at all, so the selection/validation hot path does not pay a
     * {@code getMaxConfirmedReward()} query it cannot use.
     */
    @Test
    void ungatedSelectionDoesNotResolveTheAncestryAnchor() throws Exception {
        RecordingStore store = new RecordingStore();
        SlotService.selectionValidators(64L, () -> {
            throw new AssertionError("gate-off selection resolved the ancestry anchor");
        }, store.proxy(), 32);
    }

    private static final class RecordingStore implements java.lang.reflect.InvocationHandler {
        final Map<String, byte[]> pos = new java.util.HashMap<>();
        List<StakeRecord> active = List.of(
                new StakeRecord(new byte[] { 1 }, BigInteger.TEN, null));
        long queriedEpoch = Long.MIN_VALUE;

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) {
            switch (method.getName()) {
                case "getActiveStakeDeposits":
                    queriedEpoch = (Long) arguments[0];
                    return active;
                case "getPosState":
                    return pos.get(arguments[0] + "/" + arguments[1]);
                case "savePosState":
                    pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                    return null;
                case "getMaxConfirmedReward":
                    return null;
                case "toString":
                    return "RecordingStore";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == arguments[0];
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        }
    }
}
