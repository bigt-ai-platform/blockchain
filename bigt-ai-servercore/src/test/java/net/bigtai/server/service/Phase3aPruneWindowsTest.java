package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.store.BlockStoreInterface;

/**
 * Phase 3a / R15: SlotService Include-row cleanup is bounded by the finalized
 * checkpoint C's deterministic windows and leaves missing headers/keys alone.
 */
class Phase3aPruneWindowsTest {

    @Test
    void includeRowsArePrunedOnlyBelowTheR15FinalizedWindows() throws Exception {
        NetworkParameters params = TestParams.get();
        long slots = params.getSlotsPerEpoch();
        long chainEpoch = 100L;
        long finalizedChainlength = 10_000L;
        long checkpointSlot = 32_000L; // value is only compared against slot keys
        Sha256Hash checkpointHash = Sha256Hash.of("finalized-C".getBytes());

        long epochFloor = chainEpoch - SnapshotSelector.epochWindow();
        long slotEpochFloor = checkpointSlot / slots - SnapshotSelector.epochWindow();
        long slotFloor = checkpointSlot - SnapshotSelector.slotWindow(slots);
        long confirmedFloor = SnapshotSelector.confirmedWindowStart(finalizedChainlength, slots);

        FakeStore store = new FakeStore(params);
        store.finalizedHash = checkpointHash;
        store.finalizedChainlength = finalizedChainlength;
        store.checkpointSlot = checkpointSlot;

        // posvalidators: slot-derived epoch window.
        store.put("posvalidators", "validators_" + (slotEpochFloor - 1) + "_aa_chain");
        store.put("posvalidators", "validators_" + slotEpochFloor + "_bb_chain");
        // slotmap: C.slot - W_slot.
        store.put("slotmap", "beacon_" + (slotFloor - 1));
        store.put("slotmap", "beacon_" + slotFloor);
        // withdraw epoch-keyed rel_/relb_/wep_.
        String beaconHashText = Sha256Hash.of("b".getBytes()).toString();
        store.put("withdraw", "rel_" + (epochFloor - 1));
        store.put("withdraw", "rel_" + epochFloor);
        store.put("withdraw", "relb_" + beaconHashText + "_" + (epochFloor - 1));
        store.put("withdraw", "relb_" + beaconHashText + "_" + epochFloor);
        store.put("withdraw", "wep_abcd_" + (epochFloor - 1));
        store.put("withdraw", "wep_abcd_" + epochFloor);
        // leak epoch-keyed + exceptions.
        store.put("leak", "applied_epoch_" + (epochFloor - 1));
        store.put("leak", "applied_epoch_" + epochFloor);
        store.put("leak", "leakb_" + (epochFloor - 1));
        store.put("leak", "leakb_" + epochFloor);
        store.put("leak", "done_" + (epochFloor - 1) + "_pub");
        store.put("leak", "revert_" + (epochFloor - 1) + "_pub");
        store.put("leak", "brevert_" + (epochFloor - 1) + "_pub");
        store.put("leak", "delta_5_pub");
        store.put("leak", "pending_7");
        store.put("leak", "base_7_beacon");
        // block-keyed leak owner_/leakburn_ by referenced header chainlength.
        Sha256Hash oldHeader = Sha256Hash.of("old-header".getBytes());
        Sha256Hash keepHeader = Sha256Hash.of("keep-header".getBytes());
        Sha256Hash missingHeader = Sha256Hash.of("missing-header".getBytes());
        store.headers.put(oldHeader, confirmedFloor - 1);
        store.headers.put(keepHeader, confirmedFloor);
        store.put("leak", "owner_" + oldHeader);
        store.put("leak", "owner_" + keepHeader);
        store.put("leak", "owner_" + missingHeader);
        store.put("leak", "leakburn_" + oldHeader + "_" + Sha256Hash.of("tx".getBytes()) + "_0");
        store.put("leak", "leakburn_" + keepHeader + "_" + Sha256Hash.of("tx".getBytes()) + "_0");
        store.put("leak", "leakburn_" + missingHeader + "_" + Sha256Hash.of("tx".getBytes()) + "_0");

        CasperService casper = mock(CasperService.class);
        when(casper.getLastFinalizedCheckpoint(any()))
                .thenReturn(new CasperService.Checkpoint(checkpointHash, chainEpoch));

        SlotService slotService = new SlotService();
        set(slotService, "casperService", casper);
        set(slotService, "networkParameters", params);
        Method prune = SlotService.class.getDeclaredMethod("prunePosState", BlockStoreInterface.class);
        prune.setAccessible(true);
        prune.invoke(slotService, store.proxy());

        // Old rows deleted, rows at the boundary kept.
        assertNull(store.get("posvalidators", "validators_" + (slotEpochFloor - 1) + "_aa_chain"));
        assertNotNull(store.get("posvalidators", "validators_" + slotEpochFloor + "_bb_chain"));
        assertNull(store.get("slotmap", "beacon_" + (slotFloor - 1)));
        assertNotNull(store.get("slotmap", "beacon_" + slotFloor));
        assertNull(store.get("withdraw", "rel_" + (epochFloor - 1)));
        assertNotNull(store.get("withdraw", "rel_" + epochFloor));
        assertNull(store.get("withdraw", "relb_" + beaconHashText + "_" + (epochFloor - 1)));
        assertNotNull(store.get("withdraw", "relb_" + beaconHashText + "_" + epochFloor));
        assertNull(store.get("withdraw", "wep_abcd_" + (epochFloor - 1)));
        assertNotNull(store.get("withdraw", "wep_abcd_" + epochFloor));
        assertNull(store.get("leak", "applied_epoch_" + (epochFloor - 1)));
        assertNotNull(store.get("leak", "applied_epoch_" + epochFloor));
        assertNull(store.get("leak", "leakb_" + (epochFloor - 1)));
        assertNotNull(store.get("leak", "leakb_" + epochFloor));
        assertNull(store.get("leak", "done_" + (epochFloor - 1) + "_pub"));
        assertNull(store.get("leak", "revert_" + (epochFloor - 1) + "_pub"));
        assertNull(store.get("leak", "brevert_" + (epochFloor - 1) + "_pub"));
        assertNotNull(store.get("leak", "delta_5_pub"), "delta_ is never pruned");
        assertNotNull(store.get("leak", "pending_7"), "pending_ is never pruned");
        assertNotNull(store.get("leak", "base_7_beacon"), "pending basis is retained");
        assertNull(store.get("leak", "owner_" + oldHeader));
        assertNotNull(store.get("leak", "owner_" + keepHeader));
        assertNotNull(store.get("leak", "owner_" + missingHeader), "missing header keeps the row");
        assertNull(store.get("leak",
                "leakburn_" + oldHeader + "_" + Sha256Hash.of("tx".getBytes()) + "_0"));
        assertNotNull(store.get("leak",
                "leakburn_" + keepHeader + "_" + Sha256Hash.of("tx".getBytes()) + "_0"));
        assertNotNull(store.get("leak",
                "leakburn_" + missingHeader + "_" + Sha256Hash.of("tx".getBytes()) + "_0"),
                "missing header keeps leakburn_");
    }

    @Test
    void missingCheckpointSlotKeepsSlotKeyedRows() throws Exception {
        NetworkParameters params = TestParams.get();
        Sha256Hash checkpointHash = Sha256Hash.of("finalized-C-missing-slot".getBytes());
        FakeStore store = new FakeStore(params);
        store.finalizedHash = checkpointHash;
        store.finalizedChainlength = 10_000L;
        store.checkpointSlot = -1L;
        store.put("posvalidators", "validators_1_aa_chain");
        store.put("slotmap", "beacon_1");

        CasperService casper = mock(CasperService.class);
        when(casper.getLastFinalizedCheckpoint(any()))
                .thenReturn(new CasperService.Checkpoint(checkpointHash, 100L));

        SlotService slotService = new SlotService();
        set(slotService, "casperService", casper);
        set(slotService, "networkParameters", params);
        Method prune = SlotService.class.getDeclaredMethod("prunePosState", BlockStoreInterface.class);
        prune.setAccessible(true);
        prune.invoke(slotService, store.proxy());

        assertNotNull(store.get("posvalidators", "validators_1_aa_chain"));
        assertNotNull(store.get("slotmap", "beacon_1"));
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static final class FakeStore implements java.lang.reflect.InvocationHandler {
        final NetworkParameters params;
        final Map<String, byte[]> pos = new HashMap<>();
        final Map<Sha256Hash, Long> headers = new HashMap<>();
        Sha256Hash finalizedHash;
        long finalizedChainlength = -1L;
        long checkpointSlot = -1L;

        FakeStore(NetworkParameters params) {
            this.params = params;
        }

        void put(String service, String key) {
            pos.put(service + "/" + key, new byte[] { 1 });
        }

        byte[] get(String service, String key) {
            return pos.get(service + "/" + key);
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "getRewardChainLength":
                    return finalizedHash != null && finalizedHash.equals(args[0])
                            ? finalizedChainlength : -1L;
                case "getBlockSlot":
                    return finalizedHash != null && finalizedHash.equals(args[0])
                            ? checkpointSlot : -1L;
                case "getBlockEvaluationsByhashs": {
                    Long cl = headers.get(args[0]);
                    if (cl == null) {
                        return null;
                    }
                    return BlockEvaluation.build((Sha256Hash) args[0], 0, cl, 0, 0, 2, true);
                }
                case "getPosState":
                    return pos.get(args[0] + "/" + args[1]);
                case "savePosState":
                    pos.put(args[0] + "/" + args[1], (byte[]) args[2]);
                    return null;
                case "deletePosState":
                    pos.remove(args[0] + "/" + args[1]);
                    return null;
                case "deletePosStateByServiceKeyRange": {
                    String svc = args[0] + "/";
                    String from = svc + args[1];
                    String before = svc + args[2];
                    List<String> remove = new ArrayList<>();
                    for (String k : pos.keySet()) {
                        if (k.compareTo(from) >= 0 && k.compareTo(before) < 0) {
                            remove.add(k);
                        }
                    }
                    for (String k : remove) {
                        pos.remove(k);
                    }
                    return null;
                }
                case "getPosStateKeysByServicePrefix": {
                    String svc = args[0] + "/";
                    String prefix = (String) args[1];
                    Set<String> out = new HashSet<>();
                    for (String k : pos.keySet()) {
                        if (k.startsWith(svc) && k.substring(svc.length()).startsWith(prefix)) {
                            out.add(k.substring(svc.length()));
                        }
                    }
                    return out;
                }
                case "getPosStateByServicePrefix": {
                    String svc = args[0] + "/";
                    String prefix = (String) args[1];
                    Map<String, byte[]> out = new HashMap<>();
                    for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                        if (e.getKey().startsWith(svc)
                                && e.getKey().substring(svc.length()).startsWith(prefix)) {
                            out.put(e.getKey().substring(svc.length()), e.getValue());
                        }
                    }
                    return out;
                }
                case "getParams":
                    return params;
                case "toString":
                    return "phase3a-prune-store";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == args[0];
                default:
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == long.class) {
                        return -1L;
                    }
                    if (method.getReturnType() == int.class) {
                        return 0;
                    }
                    if (method.getReturnType() == List.class) {
                        return new ArrayList<>();
                    }
                    if (method.getReturnType() == Set.class) {
                        return new HashSet<>();
                    }
                    if (method.getReturnType() == Map.class) {
                        return new HashMap<>();
                    }
                    return null;
            }
        }
    }
}
