package net.bigtai.bridge.lightclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * F4: branch-state snapshot loading reads a fixed number of rows regardless of
 * chain length, while reconstructing exactly the same state list.
 */
class BridgeSnapshotScaleTest {

    private static final class CountingStore {
        final Map<String, byte[]> pos = new HashMap<>();
        final TestParams params;
        int reads;

        CountingStore(TestParams params) {
            this.params = params;
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "getPosState":
                                reads++;
                                return pos.get(args[0] + "\u0000" + args[1]);
                            case "savePosState": {
                                byte[] value = (byte[]) args[2];
                                pos.put(args[0] + "\u0000" + args[1],
                                        value == null ? null
                                                : java.util.Arrays.copyOf(value, value.length));
                                return null;
                            }
                            case "deletePosState":
                                pos.remove(args[0] + "\u0000" + args[1]);
                                return null;
                            case "getParams":
                                return params;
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
                                return null;
                        }
                    });
        }
    }

    private static void clearCache() throws Exception {
        java.lang.reflect.Field cache = BridgeLightClientStore.class
                .getDeclaredField("SNAPSHOT_CACHE");
        cache.setAccessible(true);
        ((Map<?, ?>) cache.get(null)).clear();
    }

    private static void saveRecord(boolean anchorKind, String chainId, Sha256Hash beacon,
            Sha256Hash parent, List<BridgeLightClientState> fullStates,
            List<BridgeLightClientState> introduced, BlockStoreInterface store)
            throws Exception {
        Method save = BridgeLightClientStore.class.getDeclaredMethod("saveSnapshotRecord",
                boolean.class, String.class, Sha256Hash.class, Sha256Hash.class, List.class,
                List.class, BlockStoreInterface.class);
        save.setAccessible(true);
        save.invoke(null, anchorKind, chainId, beacon, parent, fullStates, introduced, store);
    }

    @Test
    void branchSnapshotReadsStayBoundedAtEveryChainLength() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        byte[] pubkey = new byte[32];
        pubkey[0] = 7;
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(pubkey, BigInteger.ONE)));
        Sha256Hash cp0 = Sha256Hash.of("scale-genesis".getBytes());
        params.setBridgeBootstrapStates(Map.of("L0",
                "0:" + cp0 + ":" + Utils.HEX.encode(set.toByteArray())));

        int[] lengths = { 1000, 10_000, 100_000 };
        int previousBound = 0;
        for (int n : lengths) {
            String chainId = "L0";
            CountingStore store = new CountingStore(params);
            BlockStoreInterface proxy = store.proxy();
            BridgeLightClientState boot = new BridgeLightClientState(chainId, 0, cp0,
                    Sha256Hash.ZERO_HASH, set);
            List<BridgeLightClientState> full = new ArrayList<>();
            full.add(boot);
            Sha256Hash prev = null;
            Sha256Hash last = null;
            for (int i = 0; i < n; i++) {
                Sha256Hash beacon = Sha256Hash.of(("scale-beacon-" + i).getBytes());
                List<BridgeLightClientState> introduced = new ArrayList<>();
                if (i > 0 && i % 100 == 0) {
                    BridgeLightClientState next = new BridgeLightClientState(chainId,
                            full.size(), Sha256Hash.of(("scale-cp-" + i).getBytes()),
                            Sha256Hash.of(("scale-root-" + i).getBytes()), set);
                    full.add(next);
                    introduced.add(next);
                }
                saveRecord(true, chainId, beacon, prev, full, introduced, proxy);
                prev = beacon;
                last = beacon;
            }
            clearCache();
            int before = store.reads;
            List<BridgeLightClientState> loaded =
                    BridgeLightClientStore.branchStates(chainId, last, params, proxy);
            int readsForLoad = store.reads - before;
            assertEquals(full, loaded,
                    "reconstructed states must match exactly at chain length " + n);
            assertTrue(readsForLoad <= 70,
                    "snapshot reads must stay bounded (reads=" + readsForLoad
                            + " at chain length " + n + ")");
        }
    }
}
