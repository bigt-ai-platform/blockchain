package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeBond;
import net.bigtai.core.Utils;
import net.bigtai.store.BlockStoreInterface;

/**
 * C-9 / F7 (2026-12-04 review): an inactivity leak BURNED the original bond
 * rows, so an anchor before the burn could no longer weigh them and fell back
 * to this node's aggregate. The burn now leaves a durable ledger entry at the
 * burn position, and the historical weight adds the originals back for anchors
 * before that position.
 */
class LeakBondHistoricalWeightTest {

    private static final byte[] PUBKEY = new byte[] { 4, 2 };

    @Test
    void anAnchorBeforeTheBurnWeighsTheOriginalBond() throws Exception {
        FakeStore store = new FakeStore();
        // Original bond: 100, confirmed at 5, burned by the leak at 20.
        StakeBond original = bond("original", 100, 20);
        original.setBurnedAt(20);
        store.bonds.add(original);
        store.confirm(original, 5);
        // Live replacement: 60, confirmed at 20.
        StakeBond replacement = bond("mint", 60, 20);
        store.bonds.add(replacement);
        store.confirm(replacement, 20);

        assertEquals(0, StakeService.historicalBondWeight(PUBKEY, 10, store.proxy())
                .compareTo(BigInteger.valueOf(100)),
                "before the burn the original bond is the validator's weight");
        assertEquals(0, StakeService.historicalBondWeight(PUBKEY, 25, store.proxy())
                .compareTo(BigInteger.valueOf(60)),
                "after the burn only the reduced replacement counts");
    }

    @Test
    void aBondConfirmedAfterTheAnchorDoesNotCount() throws Exception {
        FakeStore store = new FakeStore();
        StakeBond late = bond("late", 100, 30);
        store.bonds.add(late);
        store.confirm(late, 30);
        assertEquals(BigInteger.ZERO, StakeService.historicalBondWeight(PUBKEY, 20, store.proxy()));
        assertEquals(0, StakeService.historicalBondWeight(PUBKEY, 40, store.proxy())
                .compareTo(BigInteger.valueOf(100)));
    }

    private static StakeBond bond(String seed, long amount, long confirmedAt) {
        StakeBond b = new StakeBond(Sha256Hash.of((seed + "-block").getBytes()),
                Sha256Hash.of((seed + "-tx").getBytes()), 0, PUBKEY, BigInteger.valueOf(amount), 0);
        return b;
    }

    private static final class FakeStore implements InvocationHandler {
        final List<StakeBond> bonds = new ArrayList<>();
        final Map<String, byte[]> pos = new HashMap<>();

        void confirm(StakeBond bond, long position) {
            pos.put(StakeService.STAKE_CONFIRMATION_SERVICE + "/" + bond.getBlockHash() + ":beacon",
                    Long.toString(position).getBytes(StandardCharsets.UTF_8));
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            switch (method.getName()) {
                case "getStakeBonds":
                case "getStakeBondsIncludingBurned": {
                    byte[] pubkey = (byte[]) args[0];
                    List<StakeBond> out = new ArrayList<>();
                    boolean includeBurned = "getStakeBondsIncludingBurned".equals(method.getName());
                    for (StakeBond bond : bonds) {
                        if (java.util.Arrays.equals(bond.getPubkey(), pubkey)
                                && (includeBurned || bond.getBurnedAt() < 0)) {
                            out.add(bond);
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
                case "getPosState":
                    return pos.get(args[0] + "/" + args[1]);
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
