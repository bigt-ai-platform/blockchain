package net.bigtai.bridge.lightclient;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * C3 (2026-12-26 review), Phase 0 reproduction: changing a bridge bootstrap on
 * a store that already holds light-client state creates conflicting epoch-0
 * checkpoints (old anchors on the running node, only the new bootstrap on a
 * freshly synced node). Startup must refuse that configuration with a clear
 * error instead of running a forked verdict.
 */
class BridgeBootstrapStartupTest {

    private static BlockStoreInterface posStore(Map<String, byte[]> pos) {
        return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                BridgeBootstrapStartupTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    String name = method.getName();
                    switch (name) {
                        case "getPosState":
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
                        case "getPosStateByServicePrefix": {
                            String service = (String) args[0];
                            String prefix = (String) args[1];
                            Map<String, byte[]> out = new HashMap<>();
                            for (Map.Entry<String, byte[]> entry : pos.entrySet()) {
                                String key = entry.getKey();
                                int sep = key.indexOf('\u0000');
                                if (sep <= 0) {
                                    continue;
                                }
                                String svc = key.substring(0, sep);
                                String k = key.substring(sep + 1);
                                if (svc.equals(service) && k.startsWith(prefix)) {
                                    out.put(k, entry.getValue());
                                }
                            }
                            return out;
                        }
                        case "getPosStateKeysByServicePrefix": {
                            String service = (String) args[0];
                            String prefix = (String) args[1];
                            java.util.Set<String> out = new java.util.HashSet<>();
                            for (String key : pos.keySet()) {
                                int sep = key.indexOf('\u0000');
                                if (sep <= 0) {
                                    continue;
                                }
                                if (key.substring(0, sep).equals(service)
                                        && key.substring(sep + 1).startsWith(prefix)) {
                                    out.add(key.substring(sep + 1));
                                }
                            }
                            return out;
                        }
                        case "get":
                            return null;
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

    private static ValidatorSetSnapshot validatorSet() {
        return ValidatorSetSnapshot.of(List.of(new ValidatorSetSnapshot.Validator(
                net.bigtai.core.PQKey.createNew().getPubKey(), java.math.BigInteger.TEN)));
    }

    private static TestParams params(String checkpointHex, ValidatorSetSnapshot set) {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        params.setBridgeBootstrapStates(Map.of("L0",
                "0:" + checkpointHex + ":" + Utils.HEX.encode(set.toByteArray())));
        return params;
    }

    private static void seedFullSnapshot(BlockStoreInterface store, TestParams params,
            String checkpointHex, ValidatorSetSnapshot set) throws Exception {
        BridgeLightClientState boot = new BridgeLightClientState("L0", 0,
                Sha256Hash.wrap(checkpointHex), Sha256Hash.ZERO_HASH, set);
        BridgeLightClientState later = new BridgeLightClientState("L0", 1,
                Sha256Hash.of(("later-" + checkpointHex).getBytes()),
                Sha256Hash.of("later-root".getBytes()), set);
        Sha256Hash anchor = Sha256Hash.of("c3-branch-anchor".getBytes());
        Method save = BridgeLightClientStore.class.getDeclaredMethod("saveSnapshot",
                boolean.class, String.class, Sha256Hash.class, List.class,
                BlockStoreInterface.class);
        save.setAccessible(true);
        save.invoke(null, true, "L0", anchor, List.of(boot, later), store);
    }

    @Test
    void changedBootstrapOnAStoreWithOldSnapshotsIsRefused() throws Exception {
        ValidatorSetSnapshot set = validatorSet();
        String oldCheckpoint = Sha256Hash.of("c3-old-bootstrap".getBytes()).toString();
        String newCheckpoint = Sha256Hash.of("c3-new-bootstrap".getBytes()).toString();
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        seedFullSnapshot(store, params(oldCheckpoint, set), oldCheckpoint, set);

        BlockStoreException error = assertThrows(BlockStoreException.class,
                () -> BridgeLightClientStore.assertStoredBootstrapMatches(store,
                        params(newCheckpoint, set)),
                "C3: changing the bootstrap on a populated store must stop startup");
        assertTrue(error.getMessage().contains("bridge bootstrap preflight FAILED"),
                "the startup error must name the bridge bootstrap preflight: "
                        + error.getMessage());
        assertTrue(error.getMessage().contains(oldCheckpoint)
                        && error.getMessage().contains(newCheckpoint),
                "the startup error must show both the stored and configured bootstrap");
    }

    @Test
    void sameBootstrapOnAPopulatedStorePassesAndIsPinned() throws Exception {
        ValidatorSetSnapshot set = validatorSet();
        String checkpoint = Sha256Hash.of("c3-same-bootstrap".getBytes()).toString();
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        seedFullSnapshot(store, params(checkpoint, set), checkpoint, set);

        assertDoesNotThrow(() -> BridgeLightClientStore.assertStoredBootstrapMatches(store,
                params(checkpoint, set)));

        // Once pinned, even a change after the old snapshot is gone (pruned
        // node) is refused by the persisted marker.
        String changed = Sha256Hash.of("c3-changed-later".getBytes()).toString();
        assertThrows(BlockStoreException.class,
                () -> BridgeLightClientStore.assertStoredBootstrapMatches(store,
                        params(changed, set)),
                "C3: a pruned store must still remember the bootstrap it was built from");
    }

    @Test
    void freshStoreAcceptsItsConfiguredBootstrap() {
        ValidatorSetSnapshot set = validatorSet();
        String checkpoint = Sha256Hash.of("c3-fresh-bootstrap".getBytes()).toString();
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        assertDoesNotThrow(() -> BridgeLightClientStore.assertStoredBootstrapMatches(store,
                params(checkpoint, set)));

        // A fresh store has no old state, but changing bootstrap after it has
        // been pinned is still the same fork and must be refused.
        String changed = Sha256Hash.of("c3-fresh-changed".getBytes()).toString();
        assertThrows(BlockStoreException.class,
                () -> BridgeLightClientStore.assertStoredBootstrapMatches(store,
                        params(changed, set)));
    }

    @Test
    void storedCurrentStateAtBootstrapEpochAlsoTriggersTheRefusal() throws Exception {
        ValidatorSetSnapshot set = validatorSet();
        String oldCheckpoint = Sha256Hash.of("c3-old-current".getBytes()).toString();
        String newCheckpoint = Sha256Hash.of("c3-new-current".getBytes()).toString();
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        seedFullSnapshot(store, params(oldCheckpoint, set), oldCheckpoint, set);
        // Simulate a store where the snapshot cache is gone but the current
        // row remains at the bootstrap epoch.
        pos.keySet().removeIf(key -> key.contains("\u0000branch_"));
        BridgeLightClientState old = new BridgeLightClientState("L0", 0,
                Sha256Hash.wrap(oldCheckpoint), Sha256Hash.ZERO_HASH, set);
        net.bigtai.bridge.lightclient.BridgeLightClientStore.assertStoredBootstrapMatches(
                store, params(oldCheckpoint, set));
        pos.keySet().removeIf(key -> key.contains("\u0000bootstrap:"));
        // The pin was written on the previous startup; clear it and seed the
        // stored current state directly through the store's apply path.
        BridgeLightClientStore.apply("L0", old, Sha256Hash.of("c3-anchor".getBytes()), store);
        assertThrows(BlockStoreException.class,
                () -> BridgeLightClientStore.assertStoredBootstrapMatches(store,
                        params(newCheckpoint, set)));
    }

    @Test
    void missingBootstrapForStoredSnapshotIsRefused() throws Exception {
        ValidatorSetSnapshot set = validatorSet();
        String checkpoint = Sha256Hash.of("c3-missing-store".getBytes()).toString();
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        seedFullSnapshot(store, params(checkpoint, set), checkpoint, set);

        TestParams empty = new TestParams();
        empty.setBridgeLightClientEnabled(true);
        empty.setBridgeBootstrapStates(Map.of());
        BlockStoreException error = assertThrows(BlockStoreException.class,
                () -> BridgeLightClientStore.assertStoredBootstrapMatches(store, empty),
                "C3: stored light-client state with no configured bootstrap must stop startup");
        assertTrue(error.getMessage().contains("bridge bootstrap preflight FAILED"),
                error.getMessage());
        assertTrue(error.getMessage().contains("L0"), error.getMessage());
    }

    @Test
    void partlyMissingBootstrapForStoredMarkerIsRefused() throws Exception {
        ValidatorSetSnapshot set = validatorSet();
        String checkpoint = Sha256Hash.of("c3-partial-store".getBytes()).toString();
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        seedFullSnapshot(store, params(checkpoint, set), checkpoint, set);
        BridgeLightClientState orderBoot = new BridgeLightClientState("ordermatch", 0,
                Sha256Hash.wrap(checkpoint), Sha256Hash.ZERO_HASH, set);
        pos.put(BridgeLightClientStore.SERVICE + "\u0000bootstrap:ordermatch",
                BridgeLightClientStore.encode(orderBoot));

        BlockStoreException error = assertThrows(BlockStoreException.class,
                () -> BridgeLightClientStore.assertStoredBootstrapMatches(store,
                        params(checkpoint, set)),
                "C3: a stored source chain dropped from the config must stop startup");
        assertTrue(error.getMessage().contains("bridge bootstrap preflight FAILED"),
                error.getMessage());
        assertTrue(error.getMessage().contains("ordermatch"), error.getMessage());
    }

    @Test
    void freshStoreWithoutBootstrapPasses() {
        TestParams empty = new TestParams();
        empty.setBridgeLightClientEnabled(true);
        empty.setBridgeBootstrapStates(Map.of());
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        assertDoesNotThrow(() -> BridgeLightClientStore.assertStoredBootstrapMatches(store, empty),
                "a fresh empty store must start without L1 bootstrap specs (coordinated cut)");
    }

    @Test
    void missingBootstrapDefersBranchReplayInsteadOfPermanentlyFailing() {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        params.setBridgeBootstrapStates(Map.of());
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);

        assertThrows(VerificationException.MissingDependencyException.class,
                () -> BridgeLightClientStore.branchIssuanceStates("L0",
                        Sha256Hash.of("c3-anchor".getBytes()), params, store),
                "a missing bootstrap at validation time must defer, not reject");
    }
}
