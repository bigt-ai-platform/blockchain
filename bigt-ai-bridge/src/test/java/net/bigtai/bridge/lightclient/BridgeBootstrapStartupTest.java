package net.bigtai.bridge.lightclient;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.BridgeBootstrapSupport;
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
        seedFullSnapshotStates(store, Sha256Hash.of("c3-branch-anchor".getBytes()),
                List.of(boot, later));
    }

    private static void seedFullSnapshotStates(BlockStoreInterface store, Sha256Hash anchor,
            List<BridgeLightClientState> states) throws Exception {
        Method save = BridgeLightClientStore.class.getDeclaredMethod("saveSnapshot",
                boolean.class, String.class, Sha256Hash.class, List.class,
                BlockStoreInterface.class);
        save.setAccessible(true);
        save.invoke(null, true, "L0", anchor, states, store);
    }

    private static BridgeCheckpointCertificate cert(String chainId, long prevEpoch,
            Sha256Hash prevCheckpoint, long epoch, Sha256Hash checkpoint, Sha256Hash root,
            ValidatorSetSnapshot set, PQKey signer) {
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(chainId, prevEpoch,
                prevCheckpoint, epoch, checkpoint, set.getHash(), root);
        return new BridgeCheckpointCertificate(chainId, prevEpoch, prevCheckpoint, epoch,
                checkpoint, set.getHash(), root, set,
                List.of(new BridgeCheckpointCertificate.Signature(signer.getPubKey(),
                        signer.sign(digest).serialize())));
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

    @Test
    void staleStoreStartsWithNewerRecoveryBootstrapAndVerifiesAProofFromIt() throws Exception {
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash oldCheckpoint = Sha256Hash.of("c5-stale-old-bootstrap".getBytes());
        TestParams oldParams = params(oldCheckpoint.toString(), set);
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        assertDoesNotThrow(() -> BridgeLightClientStore.assertStoredBootstrapMatches(store,
                oldParams));

        BridgeLightClientState stale = new BridgeLightClientState("L0", 3,
                Sha256Hash.of("c5-stale-current".getBytes()),
                Sha256Hash.of("c5-stale-root".getBytes()), set);
        store.savePosState(BridgeLightClientStore.SERVICE,
                BridgeLightClientStore.currentKey("L0"), BridgeLightClientStore.encode(stale));
        store.savePosState(BridgeLightClientStore.SERVICE,
                BridgeLightClientStore.historyKey("L0", stale.getEpoch(),
                        stale.getCheckpointHash()), BridgeLightClientStore.encode(stale));
        seedFullSnapshotStates(store, Sha256Hash.of("c5-old-branch-anchor".getBytes()),
                List.of(new BridgeLightClientState("L0", 0, oldCheckpoint,
                        Sha256Hash.ZERO_HASH, set), stale));

        long recoveryEpoch = 5L;
        Sha256Hash cp5 = Sha256Hash.of("c5-recovery-checkpoint-5".getBytes());
        TestParams recovery = new TestParams();
        recovery.setBridgeLightClientEnabled(true);
        recovery.setBridgeBootstrapStates(Map.of("L0", recoveryEpoch + ":" + cp5 + ":"
                + Utils.HEX.encode(set.toByteArray())));

        assertDoesNotThrow(() -> BridgeLightClientStore.assertStoredBootstrapMatches(store,
                recovery),
                "an existing stale store must accept a strictly newer recovery bootstrap");

        Sha256Hash cp6 = Sha256Hash.of("c5-recovery-checkpoint-6".getBytes());
        Sha256Hash cp7 = Sha256Hash.of("c5-recovery-checkpoint-7".getBytes());
        Sha256Hash root6 = Sha256Hash.of("c5-recovery-root-6".getBytes());
        Sha256Hash root7 = Sha256Hash.of("c5-recovery-root-7".getBytes());
        BridgeCheckpointCertificate c56 = cert("L0", recoveryEpoch, cp5, 6, cp6, root6,
                set, validator);
        BridgeCheckpointCertificate c67 = cert("L0", 6, cp6, 7, cp7, root7, set, validator);

        BridgeLightClientState target = BridgeLightClientStore.verifyFinalizedChain("L0",
                List.of(c56, c67), 6, cp6, root6, recovery, store);
        assertEquals(7, target.getEpoch());
        assertEquals(cp7, target.getCheckpointHash(),
                "the stale local current row must not block a proof starting at the recovery "
                        + "bootstrap checkpoint");

        Sha256Hash forkCp5 = Sha256Hash.of("c5-recovery-fork-5".getBytes());
        TestParams forked = new TestParams();
        forked.setBridgeLightClientEnabled(true);
        forked.setBridgeBootstrapStates(Map.of("L0", recoveryEpoch + ":" + forkCp5 + ":"
                + Utils.HEX.encode(set.toByteArray())));
        BlockStoreException sameEpochFork = assertThrows(BlockStoreException.class,
                () -> BridgeLightClientStore.assertStoredBootstrapMatches(store, forked),
                "a conflicting recovery bootstrap at the pinned epoch must still be refused");
        assertTrue(sameEpochFork.getMessage().contains("bridge bootstrap preflight FAILED"),
                sameEpochFork.getMessage());
        assertTrue(sameEpochFork.getMessage().contains(cp5.toString()),
                sameEpochFork.getMessage());

        BlockStoreException backwards = assertThrows(BlockStoreException.class,
                () -> BridgeLightClientStore.assertStoredBootstrapMatches(store, oldParams),
                "moving the bootstrap epoch backwards after a recovery advance must be refused");
        assertTrue(backwards.getMessage().contains("cannot move backwards"),
                backwards.getMessage());
    }

    @Test
    void recoveryBootstrapConflictingWithStoredBranchStateIsRefused() throws Exception {
        ValidatorSetSnapshot set = validatorSet();
        Sha256Hash oldCheckpoint = Sha256Hash.of("c5-conflict-old-bootstrap".getBytes());
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        BridgeLightClientStore.assertStoredBootstrapMatches(store,
                params(oldCheckpoint.toString(), set));
        Sha256Hash storedCp5 = Sha256Hash.of("c5-conflict-stored-5".getBytes());
        BridgeLightClientState proven5 = new BridgeLightClientState("L0", 5, storedCp5,
                Sha256Hash.of("c5-conflict-stored-root".getBytes()), set);
        seedFullSnapshotStates(store, Sha256Hash.of("c5-conflict-branch-anchor".getBytes()),
                List.of(new BridgeLightClientState("L0", 0, oldCheckpoint,
                        Sha256Hash.ZERO_HASH, set), proven5));

        Sha256Hash forkCp5 = Sha256Hash.of("c5-conflict-fork-5".getBytes());
        TestParams forked = new TestParams();
        forked.setBridgeLightClientEnabled(true);
        forked.setBridgeBootstrapStates(Map.of("L0", "5:" + forkCp5 + ":"
                + Utils.HEX.encode(set.toByteArray())));
        BlockStoreException error = assertThrows(BlockStoreException.class,
                () -> BridgeLightClientStore.assertStoredBootstrapMatches(store, forked),
                "a recovery bootstrap forking a checkpoint already proven on the branch is refused");
        assertTrue(error.getMessage().contains("bridge bootstrap preflight FAILED"),
                error.getMessage());
        assertTrue(error.getMessage().contains(forkCp5.toString())
                        && error.getMessage().contains(storedCp5.toString()),
                error.getMessage());
    }

    @Test
    void recoveryBootstrapBehindStoredProvenStateIsRefused() throws Exception {
        ValidatorSetSnapshot set = validatorSet();
        Sha256Hash oldCheckpoint = Sha256Hash.of("c5-behind-old-bootstrap".getBytes());
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        BridgeLightClientStore.assertStoredBootstrapMatches(store,
                params(oldCheckpoint.toString(), set));
        BridgeLightClientState proven6 = new BridgeLightClientState("L0", 6,
                Sha256Hash.of("c5-behind-proven-6".getBytes()),
                Sha256Hash.of("c5-behind-proven-root".getBytes()), set);
        store.savePosState(BridgeLightClientStore.SERVICE,
                BridgeLightClientStore.currentKey("L0"), BridgeLightClientStore.encode(proven6));

        Sha256Hash cp5 = Sha256Hash.of("c5-behind-recovery-5".getBytes());
        TestParams recovery = new TestParams();
        recovery.setBridgeLightClientEnabled(true);
        recovery.setBridgeBootstrapStates(Map.of("L0", "5:" + cp5 + ":"
                + Utils.HEX.encode(set.toByteArray())));
        BlockStoreException error = assertThrows(BlockStoreException.class,
                () -> BridgeLightClientStore.assertStoredBootstrapMatches(store, recovery),
                "a recovery bootstrap behind a locally proven state must be refused");
        assertTrue(error.getMessage().contains("bridge bootstrap preflight FAILED"),
                error.getMessage());
        assertTrue(error.getMessage().contains("ahead of the configured recovery bootstrap"),
                error.getMessage());
    }

    @Test
    void recoveryBootstrapBehindProvenStateWithMatchingHistoryIsRefused() throws Exception {
        ValidatorSetSnapshot set = validatorSet();
        Sha256Hash oldCheckpoint = Sha256Hash.of("c5-match-history-old".getBytes());
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        BridgeLightClientStore.assertStoredBootstrapMatches(store,
                params(oldCheckpoint.toString(), set));
        Sha256Hash cp5 = Sha256Hash.of("c5-match-history-recovery-5".getBytes());
        BridgeLightClientState matching5 = new BridgeLightClientState("L0", 5, cp5,
                Sha256Hash.of("c5-match-history-root-5".getBytes()), set);
        BridgeLightClientState proven6 = new BridgeLightClientState("L0", 6,
                Sha256Hash.of("c5-match-history-proven-6".getBytes()),
                Sha256Hash.of("c5-match-history-root-6".getBytes()), set);
        store.savePosState(BridgeLightClientStore.SERVICE,
                BridgeLightClientStore.historyKey("L0", 5, cp5),
                BridgeLightClientStore.encode(matching5));
        store.savePosState(BridgeLightClientStore.SERVICE,
                BridgeLightClientStore.currentKey("L0"),
                BridgeLightClientStore.encode(proven6));

        TestParams recovery = new TestParams();
        recovery.setBridgeLightClientEnabled(true);
        recovery.setBridgeBootstrapStates(Map.of("L0", "5:" + cp5 + ":"
                + Utils.HEX.encode(set.toByteArray())));
        BlockStoreException error = assertThrows(BlockStoreException.class,
                () -> BridgeLightClientStore.assertStoredBootstrapMatches(store, recovery),
                "a historical checkpoint matching the recovery epoch must not hide a proven "
                        + "state ahead of it");
        assertTrue(error.getMessage().contains("ahead of the configured recovery bootstrap"),
                error.getMessage());
    }

    @Test
    void repeatedRecoveryAdvancesRetainEveryCheckpointAndFreshNodeVerifiesIntermediateProof()
            throws Exception {
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash cp0 = Sha256Hash.of("multi-advance-cp0".getBytes());
        Sha256Hash cp5 = Sha256Hash.of("multi-advance-cp5".getBytes());
        Sha256Hash cp10 = Sha256Hash.of("multi-advance-cp10".getBytes());
        String setHex = Utils.HEX.encode(set.toByteArray());
        TestParams p0 = recoveryParams("0:" + cp0 + ":" + setHex);
        TestParams p5 = recoveryParams("5:" + cp5 + ":" + setHex);
        TestParams p10 = recoveryParams("10:" + cp10 + ":" + setHex);

        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        assertDoesNotThrow(() -> BridgeLightClientStore.assertStoredBootstrapMatches(store, p0));
        assertDoesNotThrow(() -> BridgeLightClientStore.assertStoredBootstrapMatches(store, p5));
        assertDoesNotThrow(() -> BridgeLightClientStore.assertStoredBootstrapMatches(store, p10));

        String retained = BridgeLightClientStore.bootstrapSpecList("L0", p10, store);
        String[] segments = retained.split("\\|", -1);
        assertEquals(3, segments.length,
                "two recovery advances must retain genesis plus both recovery checkpoints");
        assertTrue(segments[0].startsWith("0:" + cp0 + ":"), segments[0]);
        assertTrue(segments[1].startsWith("5:" + cp5 + ":"), segments[1]);
        assertTrue(segments[2].startsWith("10:" + cp10 + ":"), segments[2]);
        assertEquals(retained, BridgeBootstrapSupport.specForRequest(p10, store,
                        ("{\"sourceChainId\":\"L0\",\"retained\":true}")
                                .getBytes(StandardCharsets.UTF_8)),
                "the operator endpoint must expose the complete retained list");

        // A fresh node configured with that exact output carries every trusted
        // start, including epoch 5 from the first recovery advance.
        TestParams freshParams = recoveryParams(retained);
        Map<String, byte[]> freshPos = new HashMap<>();
        BlockStoreInterface fresh = posStore(freshPos);
        assertDoesNotThrow(
                () -> BridgeLightClientStore.assertStoredBootstrapMatches(fresh, freshParams));
        assertEquals(3,
                BridgeLightClientStore.trustedBootstraps("L0", freshParams, fresh).size(),
                "the fresh node must rebuild the same three-checkpoint trusted list");
        List<BridgeLightClientState> freshBranchStates =
                BridgeLightClientStore.bootstrapStates("L0", freshParams, fresh);
        assertEquals(0L, freshBranchStates.get(0).getEpoch());
        assertEquals(List.of(10L, 5L, 0L),
                BridgeLightClientStore.recentTrustedStates("L0", freshParams, fresh,
                                BridgeLightClientStore.MAX_RECENT_TRUSTED_STATES)
                        .stream().map(BridgeLightClientState::getEpoch).toList(),
                "the fresh node's recent trusted states must expose every retained checkpoint");

        Sha256Hash cp6 = Sha256Hash.of("multi-advance-cp6".getBytes());
        Sha256Hash cp7 = Sha256Hash.of("multi-advance-cp7".getBytes());
        Sha256Hash root6 = Sha256Hash.of("multi-advance-root6".getBytes());
        Sha256Hash root7 = Sha256Hash.of("multi-advance-root7".getBytes());
        BridgeCheckpointCertificate c56 = cert("L0", 5, cp5, 6, cp6, root6, set, validator);
        BridgeCheckpointCertificate c67 = cert("L0", 6, cp6, 7, cp7, root7, set, validator);
        BridgeLightClientState verified = BridgeLightClientStore.verifyFinalizedFromStates(
                "L0", freshBranchStates, List.of(c56, c67), 6, cp6, root6, freshParams);
        assertEquals(7L, verified.getEpoch(),
                "a proof starting at the first recovery checkpoint must validate on the "
                        + "fresh node configured with the retained list");

        // Dropping the intermediate epoch-5 segment (the old 0|10 configuration)
        // loses that trusted start and fails the same proof.
        TestParams incomplete = recoveryParams(
                "0:" + cp0 + ":" + setHex + "|10:" + cp10 + ":" + setHex);
        Map<String, byte[]> incompletePos = new HashMap<>();
        BlockStoreInterface incompleteStore = posStore(incompletePos);
        assertDoesNotThrow(() -> BridgeLightClientStore.assertStoredBootstrapMatches(
                incompleteStore, incomplete));
        List<BridgeLightClientState> incompleteBranchStates =
                BridgeLightClientStore.bootstrapStates("L0", incomplete, incompleteStore);
        assertThrows(BridgeLightClientException.class,
                () -> BridgeLightClientStore.verifyFinalizedFromStates("L0",
                        incompleteBranchStates, List.of(c56, c67), 6, cp6, root6, incomplete),
                "a fresh node missing the intermediate trusted checkpoint must fail the "
                        + "intermediate proof");
    }

    private static TestParams recoveryParams(String spec) {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        params.setBridgeBootstrapStates(Map.of("L0", spec));
        return params;
    }

    @Test
    void recoveryAdvancePreservesPreRecoveryBootstrapForHistoricalReplay() throws Exception {
        ValidatorSetSnapshot set = validatorSet();
        Sha256Hash oldCheckpoint = Sha256Hash.of("c5-history-old-bootstrap".getBytes());
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        BridgeLightClientStore.assertStoredBootstrapMatches(store,
                params(oldCheckpoint.toString(), set));

        Sha256Hash cp5 = Sha256Hash.of("c5-history-recovery-5".getBytes());
        TestParams recovery = new TestParams();
        recovery.setBridgeLightClientEnabled(true);
        recovery.setBridgeBootstrapStates(Map.of("L0", "5:" + cp5 + ":"
                + Utils.HEX.encode(set.toByteArray())));
        assertDoesNotThrow(() -> BridgeLightClientStore.assertStoredBootstrapMatches(store,
                recovery));

        List<BridgeLightClientState> trusted =
                BridgeLightClientStore.trustedBootstraps("L0", recovery, store);
        assertEquals(2, trusted.size(),
                "the pre-recovery bootstrap must be retained beside the recovery checkpoint");
        assertEquals(0L, trusted.get(0).getEpoch());
        assertEquals(5L, trusted.get(1).getEpoch());
        assertEquals(oldCheckpoint, trusted.get(0).getCheckpointHash(),
                "the retained pre-recovery checkpoint must be the original epoch-0 bootstrap");
        assertEquals(cp5, trusted.get(1).getCheckpointHash());
    }
}
