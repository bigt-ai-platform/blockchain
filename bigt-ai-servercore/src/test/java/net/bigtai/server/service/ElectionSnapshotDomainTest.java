package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.StakeRecord;
import net.bigtai.store.BlockStoreInterface;

/**
 * F-04 (2026-11-29 review): the frozen {@code validators_} set was derived with
 * a WALL-CLOCK slot epoch while {@code activated_epoch} is a CHAIN epoch, so
 * {@code activated_epoch <= ?} admitted every deposit and the activation delay
 * was bypassed. Every snapshot now uses the boundary beacon's chain epoch.
 */
class ElectionSnapshotDomainTest {

    @Test
    void snapshotQueriesTheChainEpochDomain() throws Exception {
        RecordingStore store = new RecordingStore();
        // Legacy KEY domain (wall epoch 1000), chain-domain active-set query 7.
        SlotService.snapshotValidatorsForEpoch(1000L, null, store.proxy(), 32, 7L);
        assertEquals(7L, store.queriedEpoch, "the active set must use the boundary CHAIN epoch");
    }

    /**
     * K4 follow-up: every boundary row is derived in the chain domain, so the
     * wall epoch can never leak the activation delay into the election.
     */
    @Test
    void everyBoundaryUsesTheChainDomain() throws Exception {
        RecordingStore store = new RecordingStore();
        // Wall epoch 1000, boundary chain epoch 9 (activation - 1).
        SlotService.snapshotValidatorsForEpoch(1000L, null, store.proxy(), 32, 9L);
        assertEquals(9L, store.queriedEpoch,
                "the first G2-consumed boundary must not fall back to the wall epoch");
    }

    @Test
    void emptyActiveSetIsNeverFrozen() throws Exception {
        RecordingStore store = new RecordingStore();
        store.active = List.of();
        SlotService.snapshotValidatorsForEpoch(1000L, null, store.proxy(), 32, 7L);
        assertNull(store.pos.get("posvalidators/validators_1000"),
                "an empty set would make the epoch unproposable");
    }

    /**
     * The election set is a chain fact: selection always resolves the beacon's
     * ancestry anchor (the boundary-keyed snapshot read depends on it).
     */
    @Test
    void selectionResolvesTheAncestryAnchor() throws Exception {
        RecordingStore store = new RecordingStore();
        boolean[] resolved = { false };
        SlotService.selectionValidators(64L, () -> {
            resolved[0] = true;
            return null;
        }, store.proxy(), 32);
        org.junit.jupiter.api.Assertions.assertTrue(resolved[0],
                "selection must resolve the ancestry anchor");
    }

    private static final class RecordingStore implements java.lang.reflect.InvocationHandler {
        final Map<String, byte[]> pos = new java.util.HashMap<>();
        List<StakeRecord> active = List.of(activeValidator());
        private static StakeRecord activeValidator() {
            StakeRecord record = new StakeRecord(new byte[] { 1 },
                    net.bigtai.core.StakeWeights.MIN_STAKE, null);
            record.setActivatedEpoch(0L);
            return record;
        }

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
