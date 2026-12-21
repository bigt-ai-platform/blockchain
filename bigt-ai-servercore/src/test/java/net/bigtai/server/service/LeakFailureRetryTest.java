package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Field;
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

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * H2 (2026-12-09 review): a failed application must abort, not be swallowed.
 * Only the deliberate "finality is not a chain fact yet" path records a
 * {@code pending_<epoch>} marker; a store failure aborts the caller's batch,
 * which retries the same confirming beacon.
 */
class LeakFailureRetryTest {

    @Test
    void aFailedApplicationIsRecordedAndRetried() throws Exception {
        NetworkParameters params = TestParams.get();
        FakeStore store = new FakeStore();
        store.failNextActiveRead = true;

        Block boundary = Block.setBlock7(params, Sha256Hash.of("parent".getBytes()),
                Sha256Hash.of("parent".getBytes()), BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        store.blocks.put(boundary.getHash(), boundary);

        // The canonical-boundary lookup is exercised elsewhere; pin it so this
        // test isolates the failure path.
        CasperService casper = new CasperService() {
            @Override
            public Block canonicalLeakBoundary(long leakEpoch, Block reference,
                    BlockStoreInterface s) {
                return reference;
            }
        };
        set(casper, "networkParameters", params);

        long epoch = 7L;
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> casper.applyInactivityLeak(epoch, boundary, store.proxy()),
                "a store failure must abort, not be swallowed");
        assertNull(store.pos.get(CasperService.LEAK_SERVICE + "/pending_" + epoch),
                "a generic failure must not be mistaken for the finality deferral");
        assertEquals(1, store.activeReads);

        // The caller retries the same confirming beacon once the store recovers.
        casper.applyInactivityLeak(epoch, boundary, store.proxy());
        assertEquals(2, store.activeReads,
                "the retry must re-attempt the same boundary");
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static final class FakeStore implements InvocationHandler {
        final Map<String, byte[]> pos = new HashMap<>();
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        boolean failNextActiveRead;
        int activeReads;

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "getActiveStakeDepositsOnAncestry":
                    activeReads++;
                    if (failNextActiveRead) {
                        failNextActiveRead = false;
                        throw new IllegalStateException("injected leak-apply failure");
                    }
                    return new ArrayList<StakeRecord>();
                case "getPosState":
                    return pos.get(args[0] + "/" + args[1]);
                case "savePosState":
                    pos.put(args[0] + "/" + args[1], (byte[]) args[2]);
                    return null;
                case "deletePosState":
                    pos.remove(args[0] + "/" + args[1]);
                    return null;
                case "getPosStateByServicePrefix": {
                    String prefix = args[0] + "/" + args[1];
                    Map<String, byte[]> out = new HashMap<>();
                    for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                        if (e.getKey().startsWith(prefix)) {
                            out.put(e.getKey().substring(((String) args[0]).length() + 1), e.getValue());
                        }
                    }
                    return out;
                }
                case "getPosStateKeysByServicePrefix": {
                    String prefix = args[0] + "/" + args[1];
                    Set<String> out = new HashSet<>();
                    for (String key : pos.keySet()) {
                        if (key.startsWith(prefix)) {
                            out.add(key.substring(((String) args[0]).length() + 1));
                        }
                    }
                    return out;
                }
                case "get":
                    return blocks.get(args[0]);
                case "isBlockPruned":
                    return false;
                case "getRewardConfirmed":
                    return false;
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
