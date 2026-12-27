package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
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
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * F9 (2026-12-04 review): there was no bound on how many validators could join
 * or leave per epoch. A cap alone cannot be enforced by rejecting a block (a
 * STAKE/EXIT epoch is fixed by its position), so the transition is queued for a
 * LATER epoch and the activation delay runs from that later apply epoch.
 *
 * <p>The cap and the per-epoch usage are pure functions of the branch's active
 * set and the APPLIED transition markers, so every node defers the same block.
 * H5 (2026-12-09 review): counting confirmation-ledger positions let stakes in
 * one batch count each other, double-counted exits, and missed a block deferred
 * into a later apply epoch.
 */
class ActivationChurnLimitTest {

    @Test
    void theCapScalesWithTheActiveSet() {
        assertEquals(4L, PosTransitionService.churnCap(0));
        assertEquals(4L, PosTransitionService.churnCap(31));
        assertEquals(4L, PosTransitionService.churnCap(32));
        assertEquals(4L, PosTransitionService.churnCap(64));
        assertEquals(4L, PosTransitionService.churnCap(1000));
        assertEquals(5L, PosTransitionService.churnCap(5L * StakeService.CHURN_LIMIT_QUOTIENT));
    }

    @Test
    void anEpochDefersOnceItsSlotsAreUsed() {
        assertFalse(PosTransitionService.churnDefers(0, 1));
        assertTrue(PosTransitionService.churnDefers(1, 1));
        assertFalse(PosTransitionService.churnDefers(1, 2));
        assertTrue(PosTransitionService.churnDefers(2, 2));
    }

    @Test
    void usageCountsAppliedTransitionsForTheApplyEpochOnly() throws Exception {
        NetworkParameters params = TestParams.get();
        long spe = params.getSlotsPerEpoch();
        Block current = Block.setBlock7(params, Sha256Hash.of("p".getBytes()),
                Sha256Hash.of("p".getBytes()), BlockType.BLOCKTYPE_STAKE.name(), 0, 0);
        String stake = BlockType.BLOCKTYPE_STAKE.name();

        FakeStore store = new FakeStore();
        store.putApplied("h1", stake, 2L);
        store.putApplied("h2", stake, 2L);
        store.putApplied("h3", stake, 3L); // another apply epoch
        store.putApplied(current.getHash().toString(), stake, 2L); // self
        // A confirmation-ledger row is not an applied transition (H5).
        store.put(StakeService.STAKE_CONFIRMATION_SERVICE, "h9:beacon", 2 * spe);

        assertEquals(2L, PosTransitionService.churnUsedByOthers(current, 2L, spe, store.proxy()),
                "only the epoch's OTHER APPLIED transitions count");
    }

    private static final class FakeStore implements InvocationHandler {
        final Map<String, byte[]> pos = new HashMap<>();

        void put(String service, String key, long position) {
            pos.put(service + "/" + key, Long.toString(position).getBytes(StandardCharsets.UTF_8));
        }

        void putApplied(String hash, String type, long applyEpoch) {
            pos.put(PosTransitionService.SERVICE + "/x_" + hash,
                    (type + "|" + applyEpoch).getBytes(StandardCharsets.UTF_8));
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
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
