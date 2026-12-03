package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.store.BlockStoreInterface;

/**
 * C-1 (2026-12-04 review): the inactivity-leak prune deleted {@code delta_}
 * rows once their epoch fell below the finalized epoch. Chain-derived finality
 * reconstructs an anchor's stake by subtracting every leak delta at or before
 * the anchor epoch, so a delta below finality is still part of the sum for
 * every reachable anchor above it. Deleting it made the penalty invisible to
 * finality computed from the chain.
 */
class LeakPruneReachabilityTest {

    @Test
    void penaltyDeltasSurviveTheFinalityFloor() throws Exception {
        FakeStore store = new FakeStore();
        store.put("leak", "delta_5_aa", new byte[] { 1 });
        store.put("leak", "applied_epoch_5", new byte[] { 1 });
        store.put("leak", "pending_7", new byte[] { 2 });
        store.put("leak", "base_7_beacon", new byte[] { 3 });
        store.put("leak", "base_3_beacon", new byte[] { 4 });

        SlotService slotService = new SlotService();
        Method prune = SlotService.class.getDeclaredMethod("pruneLeakKeys",
                BlockStoreInterface.class, long.class);
        prune.setAccessible(true);
        prune.invoke(slotService, store.proxy(), 10L);

        assertNotNull(store.get("leak", "delta_5_aa"),
                "a penalty delta is still read by every anchor at/after its epoch");
        assertNotNull(store.get("leak", "pending_7"), "an owed leak is never pruned");
        assertNotNull(store.get("leak", "base_7_beacon"),
                "a pending epoch's basis must survive");
        assertNull(store.get("leak", "applied_epoch_5"), "old applied markers are prunable");
        assertNull(store.get("leak", "base_3_beacon"), "an unowed old basis is prunable");
        assertFalse(store.get("leak", "delta_5_aa") == null);
    }

    private static final class FakeStore implements InvocationHandler {
        final Map<String, byte[]> pos = new HashMap<>();

        void put(String service, String key, byte[] value) {
            pos.put(service + "/" + key, value);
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
                case "getPosState":
                    return pos.get(args[0] + "/" + args[1]);
                case "savePosState":
                    pos.put(args[0] + "/" + args[1], (byte[]) args[2]);
                    return null;
                case "deletePosState":
                    pos.remove(args[0] + "/" + args[1]);
                    return null;
                case "getPosStateKeysByServicePrefix": {
                    String svc = args[0] + "/";
                    String prefix = (String) args[1];
                    Set<String> out = new HashSet<>();
                    for (String key : pos.keySet()) {
                        if (key.startsWith(svc) && key.substring(svc.length()).startsWith(prefix)) {
                            out.add(key.substring(svc.length()));
                        }
                    }
                    return out;
                }
                default:
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == long.class) {
                        return 0L;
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
