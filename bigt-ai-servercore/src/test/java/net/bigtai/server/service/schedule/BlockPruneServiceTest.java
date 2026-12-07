package net.bigtai.server.service.schedule;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * FC-N15/LK-N8 (2026-12-13 review): a failed pending-leak read used to be
 * treated as "nothing pending", pruning bytes the leak walk still needs, and
 * pruning stopped AT the boundary instead of keeping the FINALITY_WALK_STEPS
 * ancestry below it.
 */
class BlockPruneServiceTest {

    @Test
    void aPendingLeakReadFailureSkipsThePass() {
        PruneStore store = new PruneStore();
        store.failPendingRead = true;
        assertThrows(TransientCheckException.class,
                () -> BlockPruneService.oldestPendingLeakChainlength(store.proxy()));
    }

    @Test
    void pruningKeepsTheFinalityWalkBelowThePendingBoundary() throws Exception {
        PruneStore store = new PruneStore();
        store.pendingBoundary = 10_000L;
        store.prunedBelow = 5_890L;

        long to = BlockPruneService.pruneStep(store.proxy(), 50_000L, 100L);

        // target = min(50_000 - 100, 10_000 - FINALITY_WALK_STEPS) = 5_904
        assertEquals(10_000L - BlockPruneService.FINALITY_WALK_STEPS, to,
                "pruning must not enter the ancestry window the leak walk descends");
        assertEquals(5_890L, store.prunedFrom);
        assertEquals(to, store.prunedTo);
    }

    private static final class PruneStore implements InvocationHandler {
        private boolean failPendingRead;
        private long pendingBoundary = -1L;
        private long prunedBelow = 1L;
        private long prunedFrom = -1L;
        private long prunedTo = -1L;

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            switch (method.getName()) {
                case "getPosStateByServicePrefix": {
                    if (failPendingRead) {
                        throw new BlockStoreException("injected pending-leak read failure");
                    }
                    Map<String, byte[]> rows = new HashMap<>();
                    if (pendingBoundary >= 0) {
                        rows.put("pending_1", Sha256Hash.of("boundary".getBytes()).getBytes());
                    }
                    return rows;
                }
                case "getRewardChainLength":
                    return pendingBoundary;
                case "getPosState":
                    if (args != null && "prune".equals(args[0]) && "blocks".equals(args[1])) {
                        return ByteBuffer.allocate(8).putLong(prunedBelow).array();
                    }
                    return null;
                case "pruneBlockBytes":
                    prunedFrom = (Long) args[0];
                    prunedTo = (Long) args[1];
                    return 0;
                case "savePosState":
                    return null;
                case "toString":
                    return "prune-store";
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
                    return null;
            }
        }
    }
}
