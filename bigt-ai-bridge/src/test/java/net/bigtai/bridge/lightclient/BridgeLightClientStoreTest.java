package net.bigtai.bridge.lightclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

public class BridgeLightClientStoreTest {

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

        // The currently active journal can then roll back to state1.
        BridgeLightClientStore.rollback("L0", anchor2, store);
        assertEquals(state1, BridgeLightClientStore.current("L0", params, store));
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
}
