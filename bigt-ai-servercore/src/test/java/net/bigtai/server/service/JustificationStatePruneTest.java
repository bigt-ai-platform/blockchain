package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.store.BlockStoreInterface;

/**
 * FIN-N3 (2026-12-11 review): the {@code jstate_} ledger grew with chain age and
 * was fully re-read on every cache miss. Pruning below the frozen floor keeps
 * both the row count and the next read bounded.
 */
class JustificationStatePruneTest {

    @Test
    void pruningDropsOnlyRowsBelowTheFrozenFloor() throws Exception {
        Set<String> keys = new HashSet<>();
        for (long epoch = 1; epoch <= 200; epoch++) {
            keys.add("jstate_" + epoch + "_" + freezeHex(epoch));
        }
        List<String> deleted = new ArrayList<>();
        BlockStoreInterface store = store(keys, deleted);

        prune(100L, store);

        assertEquals(99, deleted.size(), "exactly the rows below the floor are removed");
        assertTrue(deleted.stream().allMatch(k -> {
            long epoch = Long.parseLong(k.substring("jstate_".length(), k.indexOf('_', 7)));
            return epoch < 100L;
        }), "no row at or above the floor may be pruned");
    }

    @Test
    void aNonPositiveFloorPrunesNothing() throws Exception {
        Set<String> keys = new HashSet<>();
        keys.add("jstate_1_" + freezeHex(1));
        List<String> deleted = new ArrayList<>();
        BlockStoreInterface store = store(keys, deleted);

        prune(0L, store);

        assertTrue(deleted.isEmpty(), "there is no frozen floor to prune against");
    }

    private static void prune(long floor, BlockStoreInterface store) throws Exception {
        Method m = CasperService.class.getDeclaredMethod("pruneJustificationStatesBelow",
                long.class, BlockStoreInterface.class);
        m.setAccessible(true);
        m.invoke(null, floor, store);
    }

    private static String freezeHex(long epoch) {
        StringBuilder sb = new StringBuilder();
        String seed = Long.toHexString(epoch);
        while (sb.length() < 64) {
            sb.append(seed);
        }
        return sb.substring(0, 64);
    }

    private static BlockStoreInterface store(Set<String> keys, List<String> deleted) {
        return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                JustificationStatePruneTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getPosStateKeysByServicePrefix":
                            return new HashSet<>(keys);
                        case "deletePosState":
                            deleted.add((String) args[1]);
                            return null;
                        case "toString":
                            return "justification-prune-store";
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
                            return null;
                    }
                });
    }
}
