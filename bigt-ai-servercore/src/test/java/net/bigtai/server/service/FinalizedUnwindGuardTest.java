package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * B10/R7: the three branch-rollback unwind paths refuse to delete rows for a
 * beacon at or below the finalized checkpoint C, and still unwind an
 * unfinalized branch beacon above C.
 */
class FinalizedUnwindGuardTest {

    @Test
    void allThreeUnwindPathsRefuseABeaconAtOrBelowFinalizedC() throws Exception {
        NetworkParameters params = TestParams.get();
        FakeStore store = new FakeStore(params);
        Sha256Hash genesis = UtilGeneseBlock.createGenesis(params).getHash();
        store.finalizedHash = genesis;
        store.getRewardChainlength.put(genesis, 0L);
        // A beacon at chainlength 0 is at the finalized genesis floor.
        store.getRewardChainlength.put(store.beaconHash, 0L);
        store.put(StakeService.STAKE_CONFIRMATION_SERVICE, "stake:" + store.beaconHash);
        store.put(StakeService.SLASH_LEDGER_SERVICE, "pub:" + store.beaconHash);
        store.put(StakeService.EXIT_LEDGER_SERVICE, "pub:" + store.beaconHash);

        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> StakeService.clearStakeConfirmationsForBeacon(store.beaconHash, store.proxy()));
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> StakeService.clearBranchLedgersForBeacon(store.beaconHash, store.proxy()));
        assertThrows(net.bigtai.server.data.TransientCheckException.class,
                () -> StakeService.clearBranchEffectFactsForBeacon(store.beaconHash, store.proxy()));

        assertNotNull(store.get(StakeService.STAKE_CONFIRMATION_SERVICE, "stake:" + store.beaconHash),
                "a refused unwind must not delete the confirmation row");
        assertNotNull(store.get(StakeService.SLASH_LEDGER_SERVICE, "pub:" + store.beaconHash),
                "a refused unwind must not delete the slash ledger row");
        assertNotNull(store.get(StakeService.EXIT_LEDGER_SERVICE, "pub:" + store.beaconHash),
                "a refused unwind must not delete the exit ledger row");
    }

    @Test
    void anUnfinalizedBeaconAboveCStillUnwinds() throws Exception {
        NetworkParameters params = TestParams.get();
        FakeStore store = new FakeStore(params);
        Sha256Hash genesis = UtilGeneseBlock.createGenesis(params).getHash();
        store.finalizedHash = genesis;
        store.getRewardChainlength.put(genesis, 0L);
        store.getRewardChainlength.put(store.beaconHash, 1L);
        String key = "pub:" + store.beaconHash;
        store.put(StakeService.EXIT_LEDGER_SERVICE, key);

        StakeService.clearBranchLedgersForBeacon(store.beaconHash, store.proxy());

        assertFalse(store.pos.containsKey(StakeService.EXIT_LEDGER_SERVICE + "/" + key),
                "a beacon above finalized C is unwindable");
    }

    @Test
    void aMissingBeaconRowDoesNotBlockUnwind() throws Exception {
        NetworkParameters params = TestParams.get();
        FakeStore store = new FakeStore(params);
        Sha256Hash genesis = UtilGeneseBlock.createGenesis(params).getHash();
        store.finalizedHash = genesis;
        store.getRewardChainlength.put(genesis, 0L);
        // beaconHash has no reward-chain row (-1): not on the finalized ancestry.
        String key = "pub:" + store.beaconHash;
        store.put(StakeService.EXIT_LEDGER_SERVICE, key);

        StakeService.clearBranchLedgersForBeacon(store.beaconHash, store.proxy());

        assertFalse(store.pos.containsKey(StakeService.EXIT_LEDGER_SERVICE + "/" + key));
    }

    private static final class FakeStore implements java.lang.reflect.InvocationHandler {
        final NetworkParameters params;
        final Map<String, byte[]> pos = new HashMap<>();
        final Map<Sha256Hash, Long> getRewardChainlength = new HashMap<>();
        final Sha256Hash beaconHash = Sha256Hash.of("unwind-beacon".getBytes());
        Sha256Hash finalizedHash;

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
                case "getParams":
                    return params;
                case "getMaxConfirmedReward":
                    return new TXReward(finalizedHash, true, false, finalizedHash,
                            Sha256Hash.ZERO_HASH, 0L);
                case "blocksFromChainLength":
                    return new ArrayList<byte[]>();
                case "getRewardChainLength": {
                    Long cl = getRewardChainlength.get(args[0]);
                    return cl == null ? -1L : cl;
                }
                case "getPosState":
                    return pos.get(args[0] + "/" + args[1]);
                case "deletePosState":
                    pos.remove(args[0] + "/" + args[1]);
                    return null;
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
                case "getPosStateByServicePrefix":
                    return new HashMap<String, byte[]>();
                case "toString":
                    return "phase3a-unwind-store";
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
