package net.bigtai.server.service.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.CasperService;
import net.bigtai.store.BlockStoreInterface;

/**
 * FIN-N2 (2026-12-11 review): a {@code fullpruned} node whose keep window is
 * shorter than the finality/leak walk stops the history walk early, never
 * applies the inactivity leak, and drifts from full nodes. The unsafe setting is
 * refused at startup, and pruning is clamped to a pending leak's boundary.
 */
class PruneConfigurationGuardTest {

    @Test
    void anUnsafeKeepWindowIsRefusedAtStartup() throws Exception {
        ServerConfiguration config = new ServerConfiguration();
        config.setServermode("fullpruned");
        config.setPruneKeepChainLength(2_000L);
        BlockPruneService service = service(config);

        assertThrows(IllegalStateException.class, service::validatePruneConfiguration,
                "a keep window below the finality walk must refuse to start");
    }

    @Test
    void theRequiredKeepWindowIsAccepted() throws Exception {
        NetworkParameters params = TestParams.get();
        ServerConfiguration config = new ServerConfiguration();
        config.setServermode("fullpruned");
        config.setPruneKeepChainLength(BlockPruneService.requiredKeepChainLength(params));
        BlockPruneService service = service(config);

        assertDoesNotThrow(service::validatePruneConfiguration);
    }

    @Test
    void pruningKeepsTheFinalityWalkBelowThePendingLeakBoundary() throws Exception {
        Map<String, byte[]> pos = new HashMap<>();
        // Already pruned up to 3850; the boundary is 8000, so the walk window
        // below it starts at 8000 - FINALITY_WALK_STEPS = 3904.
        pos.put("prune/blocks", ByteBuffer.allocate(8).putLong(3850L).array());
        byte[] leakBoundary = Sha256Hash.of("leak-boundary".getBytes()).getBytes();
        pos.put("leak/pending_7", leakBoundary);
        FakeStore store = new FakeStore(pos, 8000L);

        long pruned = BlockPruneService.pruneStep(store.proxy(), 10_000L, 4096L);

        assertEquals(3904L, pruned,
                "pruning must stop FINALITY_WALK_STEPS below the pending leak boundary");
        assertEquals(3904L, store.lastTo, "the prune call must not enter the finality walk window");
    }

    private static BlockPruneService service(ServerConfiguration config) throws Exception {
        BlockPruneService service = new BlockPruneService();
        set(service, "serverConfiguration", config);
        set(service, "networkParameters", TestParams.get());
        return service;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static final class FakeStore implements java.lang.reflect.InvocationHandler {
        private final Map<String, byte[]> pos;
        private final long leakChainlength;
        long lastTo = -1L;

        FakeStore(Map<String, byte[]> pos, long leakChainlength) {
            this.pos = pos;
            this.leakChainlength = leakChainlength;
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    PruneConfigurationGuardTest.class.getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] args) {
            switch (method.getName()) {
                case "getPosState": {
                    byte[] v = pos.get(args[0] + "/" + args[1]);
                    if (v != null) {
                        return v;
                    }
                    if (CasperService.LEAK_SERVICE.equals(args[0])
                            && ((String) args[1]).startsWith("pending_")) {
                        return Sha256Hash.of("leak-boundary".getBytes()).getBytes();
                    }
                    return null;
                }
                case "getPosStateByServicePrefix": {
                    String prefix = args[0] + "/" + (args[1] == null ? "" : args[1]);
                    Map<String, byte[]> out = new HashMap<>();
                    for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                        if (e.getKey().startsWith(prefix)) {
                            out.put(e.getKey().substring(((String) args[0]).length() + 1), e.getValue());
                        }
                    }
                    return out;
                }
                case "getRewardChainLength":
                    return leakChainlength;
                case "pruneBlockBytes":
                    lastTo = (Long) args[1];
                    return 0;
                case "savePosState":
                    pos.put(args[0] + "/" + args[1], (byte[]) args[2]);
                    return null;
                case "toString":
                    return "prune-guard-store";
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
                    if (method.getReturnType() == Map.class) {
                        return new HashMap<>();
                    }
                    return null;
            }
        }
    }
}
