package net.bigtai.bridge.lightclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.bridge.LayerAnchor;
import net.bigtai.bridge.TestBridgeStore;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.BridgeLightClientCommitments;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.store.BlockStoreInterface;

public class BridgeLightClientStoreTest {

    @AfterEach
    void clearSnapshotCacheAfterTest() throws Exception {
        clearSnapshotCache();
    }

    private static void clearSnapshotCache() throws Exception {
        Field cache = BridgeLightClientStore.class.getDeclaredField("SNAPSHOT_CACHE");
        cache.setAccessible(true);
        ((Map<?, ?>) cache.get(null)).clear();
    }

    private static ValidatorSetSnapshot.Validator entry(PQKey key, long weight) {
        return new ValidatorSetSnapshot.Validator(key.getPubKey(), BigInteger.valueOf(weight));
    }

    private static BridgeCheckpointCertificate cert(String chainId, long prevEpoch,
            Sha256Hash prevCheckpoint, long epoch, Sha256Hash checkpoint, Sha256Hash root,
            ValidatorSetSnapshot nextSet, List<PQKey> signers) {
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(chainId, prevEpoch,
                prevCheckpoint, epoch, checkpoint, nextSet.getHash(), root);
        List<BridgeCheckpointCertificate.Signature> sigs = new ArrayList<>();
        for (PQKey signer : signers) {
            sigs.add(new BridgeCheckpointCertificate.Signature(signer.getPubKey(),
                    signer.sign(digest).serialize()));
        }
        return new BridgeCheckpointCertificate(chainId, prevEpoch, prevCheckpoint, epoch,
                checkpoint, nextSet.getHash(), root, nextSet, sigs);
    }

    private static BlockStoreInterface posStore(Map<String, byte[]> pos) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                BridgeLightClientStoreTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    String name = method.getName();
                    switch (name) {
                        case "getPosState":
                            return pos.get(args[0] + "\u0000" + args[1]);
                        case "savePosState": {
                            byte[] value = (byte[]) args[2];
                            pos.put(args[0] + "\u0000" + args[1],
                                    value == null ? null : java.util.Arrays.copyOf(value, value.length));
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

    @Test
    public void applyRollbackAndHistoricalVerificationPreserveTrustedStates() throws Exception {
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        PQKey c = PQKey.createNew();
        Sha256Hash checkpoint0 = Sha256Hash.of("checkpoint-0".getBytes());
        Sha256Hash checkpoint1 = Sha256Hash.of("checkpoint-1".getBytes());
        Sha256Hash checkpoint2 = Sha256Hash.of("checkpoint-2".getBytes());
        Sha256Hash root1 = Sha256Hash.of("root-1".getBytes());
        Sha256Hash root2 = Sha256Hash.of("root-2".getBytes());
        ValidatorSetSnapshot set0 = ValidatorSetSnapshot.of(List.of(
                entry(a, 10), entry(b, 10), entry(c, 10)));
        ValidatorSetSnapshot set1 = ValidatorSetSnapshot.of(List.of(
                entry(b, 10), entry(c, 10)));
        TestParams params = new TestParams();
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + checkpoint0 + ":"
                + Utils.HEX.encode(set0.toByteArray())));
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        BridgeLightClientState state1 = new BridgeLightClientState("L0", 1, checkpoint1,
                root1, set1);
        BridgeLightClientState state2 = new BridgeLightClientState("L0", 2, checkpoint2,
                root2, set1);
        Sha256Hash anchor1 = Sha256Hash.of("anchor-1".getBytes());
        Sha256Hash anchor2 = Sha256Hash.of("anchor-2".getBytes());

        assertTrue(BridgeLightClientStore.current("L0", params, store).getEpoch() == 0);
        BridgeLightClientStore.apply("L0", state1, anchor1, store);
        assertEquals(state1, BridgeLightClientStore.current("L0", params, store));
        BridgeLightClientStore.apply("L0", state2, anchor2, store);
        assertEquals(state2, BridgeLightClientStore.current("L0", params, store));

        // A no-certificate proof for an older trusted checkpoint remains valid
        // through the persisted history when the receiver has advanced.
        BridgeLightClientState historical = BridgeLightClientStore.verifyChainTo("L0",
                List.of(), 1, checkpoint1, root1, params, store);
        assertEquals(state1, historical);
        assertEquals(state2, BridgeLightClientStore.verifyChainTo("L0", List.of(), 2,
                checkpoint2, root2, params, store));
        assertThrows(BridgeLightClientException.class, () -> BridgeLightClientStore
                .verifyChainTo("L0", List.of(), 1, checkpoint2, root1, params, store));

        // A certificate chain can also advance from genesis history even when
        // the current state is newer, and reaches the same expected checkpoint.
        BridgeCheckpointCertificate c1 = cert("L0", 0, checkpoint0, 1, checkpoint1, root1,
                set1, List.of(a, b, c));
        assertEquals(state1, BridgeLightClientStore.verifyChainTo("L0", List.of(c1), 1,
                checkpoint1, root1, params, store));

        BridgeLightClientStore.rollback("L0", anchor2, store);
        assertEquals(state1, BridgeLightClientStore.current("L0", params, store));
        BridgeLightClientStore.rollback("L0", anchor1, store);
        assertNotNull(BridgeLightClientStore.current("L0", params, store));
        assertEquals(0, BridgeLightClientStore.current("L0", params, store).getEpoch());
        assertThrows(BridgeLightClientException.class, () -> BridgeLightClientStore
                .verifyChainTo("L0", List.of(), 1, checkpoint1, root1, params, store));
    }

    @Test
    public void emptyChainVerificationStillBindsTheExpectedConfirmedRoot() throws Exception {
        PQKey a = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(entry(a, 10)));
        Sha256Hash checkpoint0 = Sha256Hash.of("c3-root-cp0".getBytes());
        TestParams params = new TestParams();
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + checkpoint0 + ":"
                + Utils.HEX.encode(set.toByteArray())));
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        Sha256Hash cp1 = Sha256Hash.of("c3-root-cp1".getBytes());
        Sha256Hash cp2 = Sha256Hash.of("c3-root-cp2".getBytes());
        Sha256Hash root1 = Sha256Hash.of("c3-root-r1".getBytes());
        Sha256Hash root2 = Sha256Hash.of("c3-root-r2".getBytes());
        Sha256Hash wrongRoot = Sha256Hash.of("c3-root-wrong".getBytes());
        BridgeLightClientState state1 = new BridgeLightClientState("L0", 1, cp1, root1, set);
        BridgeLightClientState state2 = new BridgeLightClientState("L0", 2, cp2, root2, set);
        BridgeLightClientStore.apply("L0", state1, Sha256Hash.of("c3-a1".getBytes()), store);
        BridgeLightClientStore.apply("L0", state2, Sha256Hash.of("c3-a2".getBytes()), store);

        // The matched state is the persisted history row: the expected root
        // must still bind it, while ZERO_HASH keeps the "not supplied" meaning.
        assertThrows(BridgeLightClientException.class, () -> BridgeLightClientStore
                .verifyChainTo("L0", List.of(), 1, cp1, wrongRoot, params, store),
                "an empty chain must reject a mismatched expected confirmed-block root");
        assertEquals(state1, BridgeLightClientStore.verifyChainTo("L0", List.of(), 1, cp1,
                root1, params, store));
        assertEquals(state1, BridgeLightClientStore.verifyChainTo("L0", List.of(), 1, cp1,
                Sha256Hash.ZERO_HASH, params, store));

        // The current-state path is bound the same way.
        assertThrows(BridgeLightClientException.class, () -> BridgeLightClientStore
                .verifyChainTo("L0", List.of(), 2, cp2, wrongRoot, params, store));
        assertEquals(state2, BridgeLightClientStore.verifyChainTo("L0", List.of(), 2, cp2,
                root2, params, store));

        // A bootstrap (epoch 0, zero confirmed root) refuses a non-zero root.
        assertThrows(BridgeLightClientException.class, () -> BridgeLightClientStore
                .verifyChainTo("L0", List.of(), 0, checkpoint0, wrongRoot, params, store));
        assertEquals(0, BridgeLightClientStore.verifyChainTo("L0", List.of(), 0, checkpoint0,
                Sha256Hash.ZERO_HASH, params, store).getEpoch());
    }

    @Test
    public void applyRejectsBackwardsAndSameEpochCheckpointSwitch() throws Exception {
        PQKey a = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(entry(a, 10)));
        Sha256Hash checkpoint0 = Sha256Hash.of("checkpoint-0".getBytes());
        TestParams params = new TestParams();
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + checkpoint0 + ":"
                + Utils.HEX.encode(set.toByteArray())));
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        Sha256Hash checkpoint1 = Sha256Hash.of("checkpoint-1".getBytes());
        Sha256Hash root1 = Sha256Hash.of("root-1".getBytes());
        BridgeLightClientState state1 = new BridgeLightClientState("L0", 1, checkpoint1,
                root1, set);
        BridgeLightClientStore.apply("L0", state1, Sha256Hash.of("anchor-1".getBytes()), store);

        BridgeLightClientState old = new BridgeLightClientState("L0", 0, checkpoint0,
                Sha256Hash.ZERO_HASH, set);
        assertThrows(BridgeLightClientException.class, () -> BridgeLightClientStore
                .apply("L0", old, Sha256Hash.of("anchor-old".getBytes()), store));
        BridgeLightClientState fork = new BridgeLightClientState("L0", 1,
                Sha256Hash.of("checkpoint-fork".getBytes()), root1, set);
        assertThrows(BridgeLightClientException.class, () -> BridgeLightClientStore
                .apply("L0", fork, Sha256Hash.of("anchor-fork".getBytes()), store));
    }

    @Test
    public void rollbackIsNoOpWhenLaterAnchorAdvancedCurrentState() throws Exception {
        PQKey a = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(entry(a, 10)));
        Sha256Hash checkpoint0 = Sha256Hash.of("checkpoint-0".getBytes());
        Sha256Hash checkpoint1 = Sha256Hash.of("checkpoint-1".getBytes());
        Sha256Hash checkpoint2 = Sha256Hash.of("checkpoint-2".getBytes());
        Sha256Hash root1 = Sha256Hash.of("root-1".getBytes());
        Sha256Hash root2 = Sha256Hash.of("root-2".getBytes());
        TestParams params = new TestParams();
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + checkpoint0 + ":"
                + Utils.HEX.encode(set.toByteArray())));
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        BridgeLightClientState state1 = new BridgeLightClientState("L0", 1, checkpoint1,
                root1, set);
        BridgeLightClientState state2 = new BridgeLightClientState("L0", 2, checkpoint2,
                root2, set);
        Sha256Hash anchor1 = Sha256Hash.of("anchor-1".getBytes());
        Sha256Hash anchor2 = Sha256Hash.of("anchor-2".getBytes());

        BridgeLightClientStore.apply("L0", state1, anchor1, store);
        BridgeLightClientStore.apply("L0", state2, anchor2, store);
        assertEquals(state2, BridgeLightClientStore.current("L0", params, store));

        // Out-of-order rollback of the older anchor must not overwrite state2
        // or delete the newer history entry.
        BridgeLightClientStore.rollback("L0", anchor1, store);
        assertEquals(state2, BridgeLightClientStore.current("L0", params, store));
        assertEquals(state2, BridgeLightClientStore.history("L0", 2, checkpoint2, store));
        assertEquals(state1, BridgeLightClientStore.history("L0", 1, checkpoint1, store));

        // The currently active journal can then roll back, but anchor 1 was
        // already rolled back, so nothing applied remains: the state returns
        // to the genesis bootstrap and both history rows are dropped.
        BridgeLightClientStore.rollback("L0", anchor2, store);
        BridgeLightClientState afterBoth = BridgeLightClientStore.current("L0", params, store);
        assertEquals(0, afterBoth.getEpoch());
        assertEquals(checkpoint0, afterBoth.getCheckpointHash());
        assertEquals(null, BridgeLightClientStore.storedOrNull("L0", store));
        assertEquals(null, BridgeLightClientStore.history("L0", 1, checkpoint1, store));
        assertEquals(null, BridgeLightClientStore.history("L0", 2, checkpoint2, store));
    }

    @Test
    public void rollbackRevertsEveryTransitionAppliedByOneAnchorBlock() throws Exception {
        PQKey a = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(entry(a, 10)));
        Sha256Hash checkpoint0 = Sha256Hash.of("checkpoint-0".getBytes());
        Sha256Hash checkpoint1 = Sha256Hash.of("checkpoint-1".getBytes());
        Sha256Hash checkpoint2 = Sha256Hash.of("checkpoint-2".getBytes());
        Sha256Hash root1 = Sha256Hash.of("root-1".getBytes());
        Sha256Hash root2 = Sha256Hash.of("root-2".getBytes());
        TestParams params = new TestParams();
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + checkpoint0 + ":"
                + Utils.HEX.encode(set.toByteArray())));
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        BridgeLightClientState state1 = new BridgeLightClientState("L0", 1, checkpoint1,
                root1, set);
        BridgeLightClientState state2 = new BridgeLightClientState("L0", 2, checkpoint2,
                root2, set);
        Sha256Hash anchor = Sha256Hash.of("anchor-multi".getBytes());

        BridgeLightClientStore.apply("L0", state1, anchor, store);
        BridgeLightClientStore.apply("L0", state2, anchor, store);
        assertEquals(state2, BridgeLightClientStore.current("L0", params, store));
        assertNotNull(BridgeLightClientStore.history("L0", 1, checkpoint1, store));

        BridgeLightClientStore.rollback("L0", anchor, store);
        assertEquals(0, BridgeLightClientStore.current("L0", params, store).getEpoch());
        assertEquals(checkpoint0,
                BridgeLightClientStore.current("L0", params, store).getCheckpointHash());
        assertEquals(null, BridgeLightClientStore.storedOrNull("L0", store));
    }

    @Test
    public void finalityRequiresSupermajorityLinkOutOfCheckpoint() throws Exception {
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        PQKey c = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                entry(a, 10), entry(b, 10), entry(c, 10)));
        Sha256Hash checkpoint0 = Sha256Hash.of("fcp-0".getBytes());
        Sha256Hash checkpoint1 = Sha256Hash.of("fcp-1".getBytes());
        Sha256Hash checkpoint2 = Sha256Hash.of("fcp-2".getBytes());
        Sha256Hash root1 = Sha256Hash.of("fr-1".getBytes());
        Sha256Hash root2 = Sha256Hash.of("fr-2".getBytes());
        TestParams params = new TestParams();
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + checkpoint0 + ":"
                + Utils.HEX.encode(set.toByteArray())));
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        BridgeCheckpointCertificate justify = cert("L0", 0, checkpoint0, 1, checkpoint1,
                root1, set, List.of(a, b, c));

        // C1: a chain stopping at epoch 1 only justifies it.
        assertThrows(BridgeLightClientException.class,
                () -> BridgeLightClientStore.verifyFinalizedChain("L0", List.of(justify),
                        1, checkpoint1, root1, params, store));

        BridgeCheckpointCertificate finalLink = cert("L0", 1, checkpoint1, 2, checkpoint2,
                root2, set, List.of(a, b, c));
        BridgeLightClientState latest = BridgeLightClientStore.verifyFinalizedChain("L0",
                List.of(justify, finalLink), 1, checkpoint1, root1, params, store);
        assertEquals(2, latest.getEpoch());
        assertEquals(checkpoint2, latest.getCheckpointHash());

        // The finalized root must match the checkpoint's committed root.
        assertThrows(BridgeLightClientException.class,
                () -> BridgeLightClientStore.verifyFinalizedChain("L0",
                        List.of(justify, finalLink), 1, checkpoint1,
                        Sha256Hash.of("wrong-root".getBytes()), params, store));
    }

    @Test
    public void skippedLinkCertificatesAdvanceAcrossQuietEpochs() throws Exception {
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        PQKey c = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                entry(a, 10), entry(b, 10), entry(c, 10)));
        Sha256Hash checkpoint0 = Sha256Hash.of("skip-0".getBytes());
        Sha256Hash checkpoint5 = Sha256Hash.of("skip-5".getBytes());
        Sha256Hash checkpoint6 = Sha256Hash.of("skip-6".getBytes());
        Sha256Hash root5 = Sha256Hash.of("skip-r5".getBytes());
        Sha256Hash root6 = Sha256Hash.of("skip-r6".getBytes());
        TestParams params = new TestParams();
        // 16-slot epochs keep the one-withdrawal-delay window (512 epochs)
        // wider than the 305-epoch skipped link below.
        params.setSlotsPerEpoch(16);
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + checkpoint0 + ":"
                + Utils.HEX.encode(set.toByteArray())));
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        // C2: one link may skip 300 idle epochs, and finality is a link out of 5.
        BridgeCheckpointCertificate skip = cert("L0", 0, checkpoint0, 305, checkpoint5,
                root5, set, List.of(a, b, c));
        BridgeCheckpointCertificate finalLink = cert("L0", 305, checkpoint5, 306, checkpoint6,
                root6, set, List.of(a, b, c));
        BridgeLightClientState latest = BridgeLightClientStore.verifyFinalizedChain("L0",
                List.of(skip, finalLink), 305, checkpoint5, root5, params, store);
        assertEquals(306, latest.getEpoch());
    }

    @Test
    public void skippedLinkIsNotAProofOfFinality() throws Exception {
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        PQKey c = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                entry(a, 10), entry(b, 10), entry(c, 10)));
        Sha256Hash checkpoint0 = Sha256Hash.of("skipfin-0".getBytes());
        Sha256Hash checkpoint5 = Sha256Hash.of("skipfin-5".getBytes());
        Sha256Hash checkpoint10 = Sha256Hash.of("skipfin-10".getBytes());
        Sha256Hash root5 = Sha256Hash.of("skipfin-r5".getBytes());
        Sha256Hash root10 = Sha256Hash.of("skipfin-r10".getBytes());
        TestParams params = new TestParams();
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + checkpoint0 + ":"
                + Utils.HEX.encode(set.toByteArray())));
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        // Both links skip: 0 -> 5 justifies 5 and 5 -> 10 justifies 10, but
        // neither is a consecutive link out of 5, so 5 is NOT final.
        BridgeCheckpointCertificate toFive = cert("L0", 0, checkpoint0, 5, checkpoint5,
                root5, set, List.of(a, b, c));
        BridgeCheckpointCertificate toTen = cert("L0", 5, checkpoint5, 10, checkpoint10,
                root10, set, List.of(a, b, c));
        assertThrows(BridgeLightClientException.class,
                () -> BridgeLightClientStore.verifyFinalizedChain("L0",
                        List.of(toFive, toTen), 5, checkpoint5, root5, params, store),
                "a skipped link E -> E + k must not finalize E");
    }

    @Test
    public void threeConsecutiveAnchorsReplayInEpochOrder() throws Exception {
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        PQKey c = PQKey.createNew();
        List<PQKey> signers = List.of(a, b, c);
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                entry(a, 10), entry(b, 10), entry(c, 10)));
        Sha256Hash cp0 = Sha256Hash.of("anchors-cp0".getBytes());
        Sha256Hash cp1 = Sha256Hash.of("anchors-cp1".getBytes());
        Sha256Hash cp2 = Sha256Hash.of("anchors-cp2".getBytes());
        Sha256Hash cp3 = Sha256Hash.of("anchors-cp3".getBytes());
        Sha256Hash cp4 = Sha256Hash.of("anchors-cp4".getBytes());
        Sha256Hash r1 = Sha256Hash.of("anchors-r1".getBytes());
        Sha256Hash r2 = Sha256Hash.of("anchors-r2".getBytes());
        Sha256Hash r3 = Sha256Hash.of("anchors-r3".getBytes());
        Sha256Hash r4 = Sha256Hash.of("anchors-r4".getBytes());
        BridgeLightClientState boot = new BridgeLightClientState("L0", 0, cp0,
                Sha256Hash.ZERO_HASH, set);
        BridgeCheckpointCertificate c01 = cert("L0", 0, cp0, 1, cp1, r1, set, signers);
        BridgeCheckpointCertificate c12 = cert("L0", 1, cp1, 2, cp2, r2, set, signers);
        BridgeCheckpointCertificate c23 = cert("L0", 2, cp2, 3, cp3, r3, set, signers);
        BridgeCheckpointCertificate c34 = cert("L0", 3, cp3, 4, cp4, r4, set, signers);
        // Anchor 1 finalizes epoch 1 (advances to 2), anchor 2 finalizes epoch
        // 2 (advances to 3) and anchor 3 finalizes epoch 3 (advances to 4).
        // Anchor 2's checkpoint epoch equals the state anchor 1 produced, so
        // the old `checkpointEpoch <= latest` filter dropped it.
        List<BridgeLightClientStore.AnchorUpdate> updates = List.of(
                new BridgeLightClientStore.AnchorUpdate(1, cp1, r1, List.of(c01, c12)),
                new BridgeLightClientStore.AnchorUpdate(2, cp2, r2, List.of(c23)),
                new BridgeLightClientStore.AnchorUpdate(3, cp3, r3, List.of(c34)));
        List<BridgeLightClientState> states = BridgeLightClientStore.replayFinalizedStates(
                boot, updates, "L0");
        assertEquals(List.of(0L, 2L, 3L, 4L),
                states.stream().map(BridgeLightClientState::getEpoch).toList());
        assertEquals(cp4, states.get(states.size() - 1).getCheckpointHash());
    }

    @Test
    public void replayFinalizedStatesUsesChainSlotsForRecentStartWindow() {
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        PQKey c = PQKey.createNew();
        List<PQKey> signers = List.of(a, b, c);
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                entry(a, 10), entry(b, 10), entry(c, 10)));
        Sha256Hash cp0 = Sha256Hash.of("window-cp0".getBytes());
        Sha256Hash cp1 = Sha256Hash.of("window-cp1".getBytes());
        Sha256Hash cp2 = Sha256Hash.of("window-cp2".getBytes());
        Sha256Hash cp3 = Sha256Hash.of("window-cp3".getBytes());
        Sha256Hash cp4 = Sha256Hash.of("window-cp4".getBytes());
        Sha256Hash r1 = Sha256Hash.of("window-r1".getBytes());
        Sha256Hash r2 = Sha256Hash.of("window-r2".getBytes());
        Sha256Hash r3 = Sha256Hash.of("window-r3".getBytes());
        Sha256Hash r4 = Sha256Hash.of("window-r4".getBytes());
        BridgeLightClientState boot = new BridgeLightClientState("L0", 0, cp0,
                Sha256Hash.ZERO_HASH, set);
        List<BridgeLightClientStore.AnchorUpdate> updates = List.of(
                new BridgeLightClientStore.AnchorUpdate(3, cp3, r3, List.of(
                        cert("L0", 0, cp0, 1, cp1, r1, set, signers),
                        cert("L0", 1, cp1, 2, cp2, r2, set, signers),
                        cert("L0", 2, cp2, 3, cp3, r3, set, signers),
                        cert("L0", 3, cp3, 4, cp4, r4, set, signers))));
        // 8192 slots per epoch means a 1-epoch recent-start window, so the
        // proof starting at epoch 0 and targeting epoch 3 must be rejected
        // instead of using the 32-slot default window.
        TestParams params = new TestParams();
        params.setSlotsPerEpoch(8192);
        List<BridgeLightClientState> rejected = BridgeLightClientStore.replayFinalizedStates(
                boot, updates, "L0", params);
        assertEquals(List.of(0L),
                rejected.stream().map(BridgeLightClientState::getEpoch).toList());
        List<BridgeLightClientState> accepted = BridgeLightClientStore.replayFinalizedStates(
                boot, updates, "L0");
        assertEquals(List.of(0L, 4L),
                accepted.stream().map(BridgeLightClientState::getEpoch).toList());
    }

    @Test
    public void threeConsecutiveMintProofsReplayRegardlessOfProofOrder() throws Exception {
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        PQKey c = PQKey.createNew();
        List<PQKey> signers = List.of(a, b, c);
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                entry(a, 10), entry(b, 10), entry(c, 10)));
        Sha256Hash cp0 = Sha256Hash.of("mints-cp0".getBytes());
        Sha256Hash cp1 = Sha256Hash.of("mints-cp1".getBytes());
        Sha256Hash cp2 = Sha256Hash.of("mints-cp2".getBytes());
        Sha256Hash cp3 = Sha256Hash.of("mints-cp3".getBytes());
        Sha256Hash cp4 = Sha256Hash.of("mints-cp4".getBytes());
        Sha256Hash r1 = Sha256Hash.of("mints-r1".getBytes());
        Sha256Hash r2 = Sha256Hash.of("mints-r2".getBytes());
        Sha256Hash r3 = Sha256Hash.of("mints-r3".getBytes());
        Sha256Hash r4 = Sha256Hash.of("mints-r4".getBytes());
        BridgeLightClientState boot = new BridgeLightClientState("L0", 0, cp0,
                Sha256Hash.ZERO_HASH, set);
        BridgeCheckpointCertificate c01 = cert("L0", 0, cp0, 1, cp1, r1, set, signers);
        BridgeCheckpointCertificate c12 = cert("L0", 1, cp1, 2, cp2, r2, set, signers);
        BridgeCheckpointCertificate c23 = cert("L0", 2, cp2, 3, cp3, r3, set, signers);
        BridgeCheckpointCertificate c34 = cert("L0", 3, cp3, 4, cp4, r4, set, signers);
        BridgeLightClientStore.AnchorUpdate mint1 =
                new BridgeLightClientStore.AnchorUpdate(1, cp1, r1, List.of(c01, c12));
        BridgeLightClientStore.AnchorUpdate mint2 =
                new BridgeLightClientStore.AnchorUpdate(2, cp2, r2, List.of(c23));
        BridgeLightClientStore.AnchorUpdate mint3 =
                new BridgeLightClientStore.AnchorUpdate(3, cp3, r3, List.of(c34));
        // The store scan visits confirmed blocks by block hash, so proofs may
        // arrive in any order; replay must sort them by checkpoint epoch.
        List<BridgeLightClientState> states = BridgeLightClientStore.replayFinalizedStates(
                boot, List.of(mint3, mint1, mint2), "L0");
        assertEquals(List.of(0L, 2L, 3L, 4L),
                states.stream().map(BridgeLightClientState::getEpoch).toList());
    }
    @Test
    public void branchStateSnapshotAvoidsWalkingOrReadingBranchBlock() throws Exception {
        PQKey a = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(entry(a, 10)));
        Sha256Hash cp0 = Sha256Hash.of("snap-cp0".getBytes());
        Sha256Hash cp1 = Sha256Hash.of("snap-cp1".getBytes());
        Sha256Hash root1 = Sha256Hash.of("snap-r1".getBytes());
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + cp0 + ":"
                + Utils.HEX.encode(set.toByteArray())));
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        BridgeLightClientState boot = new BridgeLightClientState("L0", 0, cp0,
                Sha256Hash.ZERO_HASH, set);
        BridgeLightClientState state1 = new BridgeLightClientState("L0", 1, cp1, root1, set);
        Sha256Hash branchAnchor = Sha256Hash.of("snapshot-beacon".getBytes());
        List<BridgeLightClientState> expected = List.of(boot, state1);
        Method save = BridgeLightClientStore.class.getDeclaredMethod("saveSnapshot",
                boolean.class, String.class, Sha256Hash.class, List.class,
                BlockStoreInterface.class);
        save.setAccessible(true);
        save.invoke(null, true, "L0", branchAnchor, expected, store);

        // The fake store has no block at branchAnchor: returning the states
        // proves H4 uses the per-beacon snapshot instead of walking ancestry.
        List<BridgeLightClientState> states = BridgeLightClientStore.branchStates(
                "L0", branchAnchor, params, store);
        assertEquals(expected, states);
    }


    private static LayerAnchor anchorUpdate(String chainId, long epoch, Sha256Hash head,
            Sha256Hash root, List<BridgeCheckpointCertificate> certs) throws Exception {
        LayerAnchor anchor = new LayerAnchor(chainId, chainId + ":" + (epoch * 32), head,
                epoch * 32, root, null, MerkleProof.buildProofFor(List.of(head), head), null);
        anchor.setCheckpointEpoch(epoch);
        anchor.setCertificates(certs);
        return anchor;
    }

    private static Block crosstangleAnchorBlock(TestParams params, LayerAnchor anchor)
            throws Exception {
        Block block = Block.setBlock7(params,
                Sha256Hash.of(("anchor-parent-" + anchor.getCheckpointEpoch()).getBytes()),
                Sha256Hash.of(("anchor-branch-" + anchor.getCheckpointEpoch()).getBytes()),
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("LayerAnchor");
        tx.setData(anchor.toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private static void seedReferenceSummary(TestBridgeStore fake, Sha256Hash beacon,
            Sha256Hash accepted) {
        fake.posState.put("refout\u0000sum|" + Utils.HEX.encode(beacon.getBytes()),
                ReferenceVerdicts.frameSummary("B|1\nA|" + accepted + "\n"));
    }

    @Test
    public void fullBranchReplayMatchesIncrementalSnapshotReplay() throws Exception {
        PQKey a = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(entry(a, 10)));
        TestParams params = new TestParams();
        Sha256Hash cp0 = Sha256Hash.of("parity-cp0".getBytes());
        Sha256Hash cp1 = Sha256Hash.of("parity-cp1".getBytes());
        Sha256Hash cp2 = Sha256Hash.of("parity-cp2".getBytes());
        Sha256Hash cp3 = Sha256Hash.of("parity-cp3".getBytes());
        Sha256Hash r1 = Sha256Hash.of("parity-r1".getBytes());
        Sha256Hash r2 = Sha256Hash.of("parity-r2".getBytes());
        Sha256Hash r3 = Sha256Hash.of("parity-r3".getBytes());
        params.setBridgeLightClientEnabled(true);
        params.setBridgeBootstrapStates(Map.of("L0",
                "0:" + cp0 + ":" + Utils.HEX.encode(set.toByteArray())));
        List<PQKey> signers = List.of(a);
        BridgeCheckpointCertificate c01 = cert("L0", 0, cp0, 1, cp1, r1, set, signers);
        BridgeCheckpointCertificate c12 = cert("L0", 1, cp1, 2, cp2, r2, set, signers);
        BridgeCheckpointCertificate c23 = cert("L0", 2, cp2, 3, cp3, r3, set, signers);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block anchor1 = crosstangleAnchorBlock(params,
                anchorUpdate("L0", 1, cp1, r1, List.of(c01, c12)));
        Block anchor2 = crosstangleAnchorBlock(params,
                anchorUpdate("L0", 2, cp2, r2, List.of(c23)));
        Block beacon1 = rewardBeacon(params, genesis.getHash(), 1,
                List.of(anchor1.getHash()));
        Block beacon2 = rewardBeacon(params, beacon1.getHash(), 2,
                List.of(anchor2.getHash()));

        TestBridgeStore full = new TestBridgeStore();
        full.params = params;
        TestBridgeStore incremental = new TestBridgeStore();
        incremental.params = params;
        for (TestBridgeStore fake : List.of(full, incremental)) {
            fake.blocks.put(genesis.getHash(), genesis);
            fake.blocks.put(anchor1.getHash(), anchor1);
            fake.blocks.put(anchor2.getHash(), anchor2);
            fake.blocks.put(beacon1.getHash(), beacon1);
            fake.blocks.put(beacon2.getHash(), beacon2);
            seedReferenceSummary(fake, beacon1.getHash(), anchor1.getHash());
            seedReferenceSummary(fake, beacon2.getHash(), anchor2.getHash());
        }

        // No per-beacon snapshot exists: branchStates must replay the whole
        // ancestry beacon by beacon.
        clearSnapshotCache();
        List<BridgeLightClientState> fullStates = BridgeLightClientStore.branchStates(
                "L0", beacon2.getHash(), params, full.proxy());

        // Build beacon1's snapshot, then read beacon2 through the incremental
        // parent-snapshot path.
        clearSnapshotCache();
        BridgeLightClientStore.branchStates("L0", beacon1.getHash(), params,
                incremental.proxy());
        clearSnapshotCache();
        List<BridgeLightClientState> incrementalStates = BridgeLightClientStore.branchStates(
                "L0", beacon2.getHash(), params, incremental.proxy());

        assertEquals(3L, fullStates.get(fullStates.size() - 1).getEpoch(),
                "both anchors must be applied in reward-chain order");
        assertEquals(fullStates, incrementalStates,
                "F1: full-history replay and incremental snapshot replay must agree");
    }

    private static Block rewardBeacon(TestParams params, Sha256Hash prevReward,
            long chainlength, List<Sha256Hash> refs) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block beacon = Block.createBlock(params, genesis, genesis);
        beacon.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("RewardInfo");
        tx.setData(new RewardInfo(prevReward, new HashSet<>(refs), chainlength).toByteArray());
        beacon.addTransaction(tx);
        beacon.invalidateTransactionHashes();
        return beacon;
    }

    @Test
    public void confirmedBlocksAtFoldsPerBeaconDeltasWithoutOldBodies() throws Exception {
        TestParams params = new TestParams();
        TestBridgeStore fake = new TestBridgeStore();
        BlockStoreInterface store = fake.proxy();
        Sha256Hash ref1 = Sha256Hash.of("delta-ref-1".getBytes());
        Sha256Hash ref2 = Sha256Hash.of("delta-ref-2".getBytes());
        Sha256Hash genesisHash = UtilGeneseBlock.createGenesis(params).getHash();
        Block beacon1 = rewardBeacon(params, genesisHash, 1, List.of(ref1));
        Block beacon2 = rewardBeacon(params, beacon1.getHash(), 2, List.of(ref2));
        fake.blocks.put(beacon1.getHash(), beacon1);
        fake.blocks.put(beacon2.getHash(), beacon2);
        BridgeLightClientCommitments.recordConfirmedReferences(beacon1,
                List.of(ref1), params, store);
        BridgeLightClientCommitments.recordConfirmedReferences(beacon2,
                List.of(ref2), params, store);

        // A fullpruned node has neither old beacon body.
        fake.blocks.clear();
        List<Sha256Hash> confirmed = BridgeLightClientCommitments.confirmedBlocksAt(
                store, beacon2.getHash(), 2);
        assertTrue(confirmed.contains(ref1),
                "the incremental delta must retain earlier confirmed references");
        assertTrue(confirmed.contains(ref2));
        assertTrue(confirmed.contains(beacon2.getHash()));
        assertTrue(!confirmed.contains(beacon1.getHash()),
                "a beacon is not a settlement reference");
    }

    @Test
    public void perBeaconSnapshotStoresOnlyNewStatesAndReconstructsParentChain()
            throws Exception {
        PQKey a = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(entry(a, 10)));
        Sha256Hash cp0 = Sha256Hash.of("perbeacon-cp0".getBytes());
        Sha256Hash cp1 = Sha256Hash.of("perbeacon-cp1".getBytes());
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + cp0 + ":"
                + Utils.HEX.encode(set.toByteArray())));
        TestBridgeStore fake = new TestBridgeStore();
        fake.params = params;
        BlockStoreInterface store = fake.proxy();
        BridgeLightClientState boot = new BridgeLightClientState("L0", 0, cp0,
                Sha256Hash.ZERO_HASH, set);
        BridgeLightClientState state1 = new BridgeLightClientState("L0", 1, cp1,
                Sha256Hash.of("perbeacon-root-1".getBytes()), set);
        Sha256Hash parentBeacon = Sha256Hash.of("perbeacon-parent".getBytes());
        Method save = BridgeLightClientStore.class.getDeclaredMethod("saveSnapshot",
                boolean.class, String.class, Sha256Hash.class, List.class,
                BlockStoreInterface.class);
        save.setAccessible(true);
        save.invoke(null, true, "L0", parentBeacon, List.of(boot, state1), store);

        Block child = rewardBeacon(params, parentBeacon, 2, List.of());
        fake.blocks.put(child.getHash(), child);
        BridgeLightClientStore.snapshotBeacon(child, true, store);

        byte[] childRaw = fake.posState.get(BridgeLightClientStore.SERVICE + "\u0000"
                + "branch_a:L0:" + child.getHash());
        assertNotNull(childRaw, "the confirming beacon must persist its own snapshot");
        assertTrue(childRaw.length < 256,
                "a beacon snapshot stores only its introduced states, not full history");
        List<BridgeLightClientState> states = BridgeLightClientStore.branchStates(
                "L0", child.getHash(), params, store);
        assertEquals(List.of(boot, state1), states);
    }

    @Test
    public void oversizedSnapshotSplitsAcrossLinkedChunksWithoutDroppingHistory() throws Exception {
        PQKey a = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(entry(a, 10)));
        Sha256Hash cp0 = Sha256Hash.of("oversize-cp0".getBytes());
        TestParams params = new TestParams();
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + cp0 + ":"
                + Utils.HEX.encode(set.toByteArray())));
        TestBridgeStore fake = new TestBridgeStore();
        fake.params = params;
        BlockStoreInterface store = fake.proxy();
        List<BridgeLightClientState> many = new ArrayList<>();
        many.add(new BridgeLightClientState("L0", 0, cp0, Sha256Hash.ZERO_HASH, set));
        for (int i = 1; i <= 65536; i++) {
            many.add(new BridgeLightClientState("L0", i,
                    Sha256Hash.of(("oversize-cp-" + i).getBytes()),
                    Sha256Hash.of(("oversize-root-" + i).getBytes()), set));
        }
        Sha256Hash anchor = Sha256Hash.of("oversize-anchor".getBytes());
        Method save = BridgeLightClientStore.class.getDeclaredMethod("saveSnapshot",
                boolean.class, String.class, Sha256Hash.class, List.class,
                BlockStoreInterface.class);
        save.setAccessible(true);
        save.invoke(null, true, "L0", anchor, many, store);
        byte[] raw = fake.posState.get(BridgeLightClientStore.SERVICE + "\u0000"
                + "branch_a:L0:" + anchor);
        assertNotNull(raw,
                "an oversized state list must be written as linked chunks, not silently dropped");
        List<BridgeLightClientState> stored = BridgeLightClientStore.branchStates(
                "L0", anchor, params, store);
        assertEquals(many.size(), stored.size(),
                "R4: splitting must not truncate any historical state");
        assertEquals(0L, stored.get(0).getEpoch(),
                "R4: the oldest state (needed by an old burn release) must remain");
        assertEquals(65536L, stored.get(stored.size() - 1).getEpoch());
    }

    @Test
    public void historicalStartOutsideTheWithdrawalWindowIsRejected() throws Exception {
        PQKey a = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(entry(a, 10)));
        Sha256Hash cp0 = Sha256Hash.of("window-cp0".getBytes());
        Sha256Hash cp300 = Sha256Hash.of("window-cp300".getBytes());
        Sha256Hash cp301 = Sha256Hash.of("window-cp301".getBytes());
        Sha256Hash root300 = Sha256Hash.of("window-root300".getBytes());
        Sha256Hash root301 = Sha256Hash.of("window-root301".getBytes());
        TestParams params = new TestParams();
        BridgeLightClientState boot = new BridgeLightClientState("L0", 0, cp0,
                Sha256Hash.ZERO_HASH, set);
        BridgeCheckpointCertificate jump = cert("L0", 0, cp0, 300, cp300, root300,
                set, List.of(a));
        BridgeCheckpointCertificate finality = cert("L0", 300, cp300, 301, cp301, root301,
                set, List.of(a));
        BridgeLightClientException rejected = assertThrows(BridgeLightClientException.class,
                () -> BridgeLightClientStore.verifyFinalizedFromStates("L0", List.of(boot),
                        List.of(jump, finality), 300, cp300, root300, params));
        assertTrue(rejected.getMessage().contains("recent-start window"),
                "a checkpoint older than the validator withdrawal delay cannot start a proof: "
                        + rejected.getMessage());
    }

    @Test
    public void recentTrustedStatesExposeOlderTrustedCheckpointsNewestFirst() throws Exception {
        PQKey a = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(entry(a, 10)));
        Sha256Hash cp0 = Sha256Hash.of("recent-cp0".getBytes());
        Sha256Hash cp1 = Sha256Hash.of("recent-cp1".getBytes());
        Sha256Hash cp2 = Sha256Hash.of("recent-cp2".getBytes());
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + cp0 + ":"
                + Utils.HEX.encode(set.toByteArray())));
        TestBridgeStore fake = new TestBridgeStore();
        fake.params = params;
        BlockStoreInterface store = fake.proxy();
        BridgeLightClientState s1 = new BridgeLightClientState("L0", 1, cp1,
                Sha256Hash.of("recent-root-1".getBytes()), set);
        BridgeLightClientState s2 = new BridgeLightClientState("L0", 2, cp2,
                Sha256Hash.of("recent-root-2".getBytes()), set);
        BridgeLightClientStore.apply("L0", s1, Sha256Hash.of("recent-anchor-1".getBytes()), store);
        BridgeLightClientStore.apply("L0", s2, Sha256Hash.of("recent-anchor-2".getBytes()), store);

        List<BridgeLightClientState> recent = BridgeLightClientStore.recentTrustedStates(
                "L0", params, store, 8);
        assertEquals(List.of(2L, 1L, 0L),
                recent.stream().map(BridgeLightClientState::getEpoch).toList(),
                "R3: current, verified history and bootstrap must be offered newest first");
        assertEquals(2, BridgeLightClientStore.recentTrustedStates("L0", params, store, 2).size(),
                "R3: the fallback list must stay bounded");
        assertEquals(cp1, recent.get(1).getCheckpointHash(),
                "R3: an earlier trusted state remains available after an orphaned latest state");
    }

    @Test
    public void orphanedEpochFallsBackToCertifiedEpochsInEitherStateOrder() throws Exception {
        PQKey a = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(entry(a, 10)));
        Sha256Hash cp0 = Sha256Hash.of("orphan-cp0".getBytes());
        Sha256Hash cp1 = Sha256Hash.of("orphan-cp1".getBytes());
        Sha256Hash cp2 = Sha256Hash.of("orphan-cp2".getBytes());
        Sha256Hash cp3 = Sha256Hash.of("orphan-cp3".getBytes());
        Sha256Hash orphanRoot = Sha256Hash.of("orphan-root-1".getBytes());
        Sha256Hash root2 = Sha256Hash.of("orphan-root-2".getBytes());
        Sha256Hash root3 = Sha256Hash.of("orphan-root-3".getBytes());
        TestParams params = new TestParams();
        BridgeLightClientState boot = new BridgeLightClientState("L0", 0, cp0,
                Sha256Hash.ZERO_HASH, set);
        BridgeLightClientState orphan = new BridgeLightClientState("L0", 1, cp1,
                orphanRoot, set);
        BridgeCheckpointCertificate c02 = cert("L0", 0, cp0, 2, cp2, root2, set,
                List.of(a));
        BridgeCheckpointCertificate c23 = cert("L0", 2, cp2, 3, cp3, root3, set,
                List.of(a));
        BridgeLightClientState expected = new BridgeLightClientState("L0", 3, cp3, root3, set);

        for (List<BridgeLightClientState> branchStates : List.of(
                List.of(boot, orphan), List.of(orphan, boot))) {
            BridgeLightClientState verified = BridgeLightClientStore.verifyFinalizedFromStates(
                    "L0", branchStates, List.of(c02, c23), 2, cp2, root2, params);
            assertEquals(expected, verified,
                    "R3: a certified E+3 chain must resume from the trusted E=0 state even "
                            + "when an orphaned E+1 checkpoint is in the branch snapshot");
        }
    }

    private static ValidatorSetSnapshot uniqueSet(int seed) {
        byte[] pubkey = new byte[8];
        pubkey[4] = (byte) (seed >>> 24);
        pubkey[5] = (byte) (seed >>> 16);
        pubkey[6] = (byte) (seed >>> 8);
        pubkey[7] = (byte) seed;
        return ValidatorSetSnapshot.of(List.of(new ValidatorSetSnapshot.Validator(
                pubkey, BigInteger.ONE)));
    }

    private static ValidatorSetSnapshot hugeSet(int seed, int keyLength) {
        List<ValidatorSetSnapshot.Validator> entries = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            byte[] pubkey = new byte[keyLength];
            pubkey[0] = (byte) (seed >>> 8);
            pubkey[1] = (byte) seed;
            pubkey[2] = (byte) (i >>> 8);
            pubkey[3] = (byte) i;
            entries.add(new ValidatorSetSnapshot.Validator(pubkey, BigInteger.ONE));
        }
        return ValidatorSetSnapshot.of(entries);
    }

    @Test
    public void snapshotWithMoreValidatorSetsThanOneChunkRetainsEveryState() throws Exception {
        Sha256Hash cp0 = Sha256Hash.of("sets-cp0".getBytes());
        ValidatorSetSnapshot set0 = uniqueSet(0);
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + cp0 + ":"
                + Utils.HEX.encode(set0.toByteArray())));
        TestBridgeStore fake = new TestBridgeStore();
        fake.params = params;
        BlockStoreInterface store = fake.proxy();
        List<BridgeLightClientState> many = new ArrayList<>();
        many.add(new BridgeLightClientState("L0", 0, cp0, Sha256Hash.ZERO_HASH, set0));
        for (int i = 1; i <= 4097; i++) {
            many.add(new BridgeLightClientState("L0", i,
                    Sha256Hash.of(("sets-cp-" + i).getBytes()),
                    Sha256Hash.of(("sets-root-" + i).getBytes()), uniqueSet(i)));
        }
        Sha256Hash anchor = Sha256Hash.of("sets-anchor".getBytes());
        Method save = BridgeLightClientStore.class.getDeclaredMethod("saveSnapshot",
                boolean.class, String.class, Sha256Hash.class, List.class,
                BlockStoreInterface.class);
        save.setAccessible(true);
        save.invoke(null, true, "L0", anchor, many, store);
        long chunkRows = fake.posState.keySet().stream()
                .filter(key -> key.equals(BridgeLightClientStore.SERVICE + "\u0000"
                        + "branch_a:L0:" + anchor)
                        || key.startsWith(BridgeLightClientStore.SERVICE + "\u0000"
                                + "branch_a:L0:"))
                .count();
        assertTrue(chunkRows >= 2,
                "R4: 4098 distinct validator sets exceed one chunk and must be linked");
        List<BridgeLightClientState> loaded = BridgeLightClientStore.branchStates(
                "L0", anchor, params, store);
        assertEquals(many, loaded,
                "R4: every state and its validator set must round-trip across chunk boundaries");
        clearSnapshotCache();
        assertEquals(many, BridgeLightClientStore.branchStates("L0", anchor, params, store),
                "R4: a restarted node (cache cleared) must load the same states");
    }

    @Test
    public void snapshotAboveByteLimitSplitsAndRoundTripsWithoutDroppingStates() throws Exception {
        int keyLength = 15 * 1024;
        Sha256Hash cp0 = Sha256Hash.of("bytes-cp0".getBytes());
        ValidatorSetSnapshot set0 = hugeSet(0, keyLength);
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + cp0 + ":"
                + Utils.HEX.encode(set0.toByteArray())));
        TestBridgeStore fake = new TestBridgeStore();
        fake.params = params;
        BlockStoreInterface store = fake.proxy();
        List<BridgeLightClientState> many = new ArrayList<>();
        many.add(new BridgeLightClientState("L0", 0, cp0, Sha256Hash.ZERO_HASH, set0));
        // 70 validator sets of just under 1 MiB each exceed the 64 MiB row cap.
        for (int i = 1; i <= 70; i++) {
            many.add(new BridgeLightClientState("L0", i,
                    Sha256Hash.of(("bytes-cp-" + i).getBytes()),
                    Sha256Hash.of(("bytes-root-" + i).getBytes()),
                    hugeSet(i, keyLength)));
        }
        Sha256Hash anchor = Sha256Hash.of("bytes-anchor".getBytes());
        Method save = BridgeLightClientStore.class.getDeclaredMethod("saveSnapshot",
                boolean.class, String.class, Sha256Hash.class, List.class,
                BlockStoreInterface.class);
        save.setAccessible(true);
        save.invoke(null, true, "L0", anchor, many, store);
        byte[] head = fake.posState.get(BridgeLightClientStore.SERVICE + "\u0000"
                + "branch_a:L0:" + anchor);
        assertNotNull(head);
        assertTrue(head.length < 64 * 1024 * 1024,
                "R4: the head row must itself stay under the row byte cap");
        assertEquals(71, BridgeLightClientStore.branchStates("L0", anchor, params, store).size(),
                "R4: byte-limit splitting must not drop old states");
        clearSnapshotCache();
        assertEquals(many, BridgeLightClientStore.branchStates("L0", anchor, params, store),
                "R4: byte-split chunk chain must reconstruct identically after restart");
    }

    @Test
    public void certificateChainConflictingWithABranchCheckpointIsRejected() throws Exception {
        PQKey a = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(entry(a, 10)));
        Sha256Hash cp0 = Sha256Hash.of("conflict-cp0".getBytes());
        Sha256Hash cp1 = Sha256Hash.of("conflict-cp1".getBytes());
        Sha256Hash cp2 = Sha256Hash.of("conflict-cp2".getBytes());
        Sha256Hash cp1Alt = Sha256Hash.of("conflict-cp1-alt".getBytes());
        Sha256Hash cp2Alt = Sha256Hash.of("conflict-cp2-alt".getBytes());
        Sha256Hash root1 = Sha256Hash.of("conflict-root1".getBytes());
        Sha256Hash root2 = Sha256Hash.of("conflict-root2".getBytes());
        Sha256Hash root1Alt = Sha256Hash.of("conflict-root1-alt".getBytes());
        Sha256Hash root2Alt = Sha256Hash.of("conflict-root2-alt".getBytes());
        TestParams params = new TestParams();
        BridgeLightClientState boot = new BridgeLightClientState("L0", 0, cp0,
                Sha256Hash.ZERO_HASH, set);
        BridgeLightClientState state1 = new BridgeLightClientState("L0", 1, cp1, root1, set);
        BridgeLightClientState state2 = new BridgeLightClientState("L0", 2, cp2, root2, set);
        BridgeCheckpointCertificate c01 = cert("L0", 0, cp0, 1, cp1Alt, root1Alt,
                set, List.of(a));
        BridgeCheckpointCertificate c12 = cert("L0", 1, cp1Alt, 2, cp2Alt, root2Alt,
                set, List.of(a));
        BridgeLightClientException rejected = assertThrows(BridgeLightClientException.class,
                () -> BridgeLightClientStore.verifyFinalizedFromStates("L0",
                        List.of(boot, state1, state2), List.of(c01, c12), 1, cp1Alt,
                        root1Alt, params));
        assertTrue(rejected.getMessage().contains("conflicts with the branch checkpoint"),
                "a proof cannot overwrite a proven branch checkpoint: "
                        + rejected.getMessage());
    }

    @Test
    public void oldProofIsRejectedWhenTheBranchHasAdvancedFarBeyondIt() throws Exception {
        PQKey a = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(entry(a, 10)));
        Sha256Hash cp0 = Sha256Hash.of("old-cp0".getBytes());
        Sha256Hash cp3 = Sha256Hash.of("old-cp3".getBytes());
        Sha256Hash cp4 = Sha256Hash.of("old-cp4".getBytes());
        Sha256Hash cp5000 = Sha256Hash.of("old-cp5000".getBytes());
        Sha256Hash r3 = Sha256Hash.of("old-r3".getBytes());
        Sha256Hash r4 = Sha256Hash.of("old-r4".getBytes());
        TestParams params = new TestParams();
        BridgeLightClientState boot = new BridgeLightClientState("L0", 0, cp0,
                Sha256Hash.ZERO_HASH, set);
        BridgeLightClientState far = new BridgeLightClientState("L0", 5000, cp5000,
                Sha256Hash.of("old-r5000".getBytes()), set);
        BridgeCheckpointCertificate c03 = cert("L0", 0, cp0, 3, cp3, r3, set, List.of(a));
        BridgeCheckpointCertificate c34 = cert("L0", 3, cp3, 4, cp4, r4, set, List.of(a));
        BridgeLightClientException rejected = assertThrows(BridgeLightClientException.class,
                () -> BridgeLightClientStore.verifyFinalizedFromStates("L0",
                        List.of(boot, far), List.of(c03, c34), 3, cp3, r3, params),
                "F1: a 0 -> 3 -> 4 proof must be rejected when the branch is at epoch 5000");
        assertTrue(rejected.getMessage().contains("branch latest epoch 5000"),
                "the rejection must name the branch latest state: " + rejected.getMessage());

        // F1 vault-release rule: the same already-confirmed anchor is still
        // valid without re-applying the recent-start window.
        BridgeLightClientState confirmed = BridgeLightClientStore.verifyConfirmedFromStates(
                "L0", List.of(boot, far), List.of(c03, c34), 3, cp3, r3, params);
        assertEquals(4L, confirmed.getEpoch());
    }

    @Test
    public void inFlightProofStartingInsideWindowStillPassesAfterBranchAdvances() throws Exception {
        PQKey a = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(entry(a, 10)));
        TestParams params = new TestParams();
        Sha256Hash cp0 = Sha256Hash.of("inflight-cp0".getBytes());
        Sha256Hash cp100 = Sha256Hash.of("inflight-cp100".getBytes());
        Sha256Hash cp120 = Sha256Hash.of("inflight-cp120".getBytes());
        Sha256Hash cp121 = Sha256Hash.of("inflight-cp121".getBytes());
        Sha256Hash cp300 = Sha256Hash.of("inflight-cp300".getBytes());
        Sha256Hash cp340 = Sha256Hash.of("inflight-cp340".getBytes());
        Sha256Hash cp357 = Sha256Hash.of("inflight-cp357".getBytes());
        Sha256Hash r100 = Sha256Hash.of("inflight-r100".getBytes());
        Sha256Hash r120 = Sha256Hash.of("inflight-r120".getBytes());
        Sha256Hash r121 = Sha256Hash.of("inflight-r121".getBytes());
        BridgeLightClientState boot = new BridgeLightClientState("L0", 0, cp0,
                Sha256Hash.ZERO_HASH, set);
        BridgeLightClientState start = new BridgeLightClientState("L0", 100, cp100, r100, set);
        BridgeLightClientState at300 = new BridgeLightClientState("L0", 300, cp300,
                Sha256Hash.of("inflight-r300".getBytes()), set);
        BridgeLightClientState at340 = new BridgeLightClientState("L0", 340, cp340,
                Sha256Hash.of("inflight-r340".getBytes()), set);
        BridgeLightClientState at357 = new BridgeLightClientState("L0", 357, cp357,
                Sha256Hash.of("inflight-r357".getBytes()), set);
        List<BridgeCheckpointCertificate> certs = List.of(
                cert("L0", 100, cp100, 120, cp120, r120, set, List.of(a)),
                cert("L0", 120, cp120, 121, cp121, r121, set, List.of(a)));

        assertEquals(121L, BridgeLightClientStore.verifyFinalizedFromStates("L0",
                List.of(boot, start, at300), certs, 120, cp120, r120, params).getEpoch());
        assertEquals(121L, BridgeLightClientStore.verifyFinalizedFromStates("L0",
                List.of(boot, start, at340), certs, 120, cp120, r120, params).getEpoch(),
                "the start at epoch 100 is still 240 epochs behind the branch (window 256)");
        assertThrows(BridgeLightClientException.class,
                () -> BridgeLightClientStore.verifyFinalizedFromStates("L0",
                        List.of(boot, start, at357), certs, 120, cp120, r120, params),
                "once the branch advances past the window the in-flight proof is rejected");
    }

    @Test
    public void localProofFetchRejectsAnOldCertificateChain() throws Exception {
        PQKey a = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(entry(a, 10)));
        Sha256Hash cp0 = Sha256Hash.of("fetch-cp0".getBytes());
        Sha256Hash cp3 = Sha256Hash.of("fetch-cp3".getBytes());
        Sha256Hash cp4 = Sha256Hash.of("fetch-cp4".getBytes());
        Sha256Hash cp5000 = Sha256Hash.of("fetch-cp5000".getBytes());
        Sha256Hash r3 = Sha256Hash.of("fetch-r3".getBytes());
        Sha256Hash r4 = Sha256Hash.of("fetch-r4".getBytes());
        TestParams params = new TestParams();
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + cp0 + ":"
                + Utils.HEX.encode(set.toByteArray())));
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = posStore(pos);
        BridgeLightClientStore.apply("L0", new BridgeLightClientState("L0", 5000,
                cp5000, Sha256Hash.of("fetch-r5000".getBytes()), set),
                Sha256Hash.of("fetch-anchor".getBytes()), store);
        List<BridgeCheckpointCertificate> certs = List.of(
                cert("L0", 0, cp0, 3, cp3, r3, set, List.of(a)),
                cert("L0", 3, cp3, 4, cp4, r4, set, List.of(a)));
        BridgeLightClientException rejected = assertThrows(BridgeLightClientException.class,
                () -> BridgeLightClientStore.verifyFinalizedChain("L0", certs, 3, cp3, r3,
                        params, store),
                "F1: the local proof-fetch path must enforce the recent-start window too");
        assertTrue(rejected.getMessage().contains("recent-start window"),
                rejected.getMessage());
    }

}
