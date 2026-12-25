package net.bigtai.server.layer0.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.bridge.LayerAnchor;
import net.bigtai.bridge.lightclient.BridgeCheckpointCertificate;
import net.bigtai.bridge.lightclient.BridgeLightClientState;
import net.bigtai.bridge.lightclient.BridgeLightClientStore;
import net.bigtai.bridge.lightclient.ValidatorSetSnapshot;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.Address;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * Two valid anchors can be confirmed in either order within one beacon. A
 * later anchor may already have advanced the light-client state past the
 * target of the older one; the older confirmation must be a no-op, not a
 * retryable failure.
 */
class L0AnchorHandlerLightClientOrderTest {

    private static BlockStoreInterface posStore(Map<String, byte[]> pos) {
        return posStore(pos, new HashMap<>());
    }

    private static BlockStoreInterface posStore(Map<String, byte[]> pos,
            Map<Sha256Hash, Block> blocks) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                L0AnchorHandlerLightClientOrderTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    String name = method.getName();
                    switch (name) {
                        case "get":
                            return blocks.get(args[0]);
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

    private static Block anchorBlock(TestParams params, LayerAnchor anchor) throws Exception {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("LayerAnchor");
        tx.setData(anchor.toByteArray());
        block.addTransaction(tx);
        return block;
    }

    private static LayerAnchor anchor(long epoch, Sha256Hash checkpoint, Sha256Hash root,
            List<BridgeCheckpointCertificate> certs) {
        LayerAnchor anchor = new LayerAnchor("L0", "L0:32", checkpoint, 32, root, null, null,
                null);
        anchor.setCheckpointEpoch(epoch);
        anchor.setCertificates(certs);
        return anchor;
    }

    private static void apply(Block block, BlockStoreInterface store, NetworkParameters params)
            throws Exception {
        Method m = L0AnchorHandler.class.getDeclaredMethod("applyLightClientState", Block.class,
                BlockStoreInterface.class, NetworkParameters.class);
        m.setAccessible(true);
        m.invoke(new L0AnchorHandler(null, null), block, store, params);
    }

    private static void apply(Block block, BlockStoreInterface store, NetworkParameters params,
            Sha256Hash confirmingBeacon) throws Exception {
        Method m = L0AnchorHandler.class.getDeclaredMethod("applyLightClientState", Block.class,
                BlockStoreInterface.class, NetworkParameters.class, Sha256Hash.class);
        m.setAccessible(true);
        m.invoke(new L0AnchorHandler(null, null), block, store, params, confirmingBeacon);
    }

    private static Block beacon(TestParams params, Sha256Hash prevReward, long chainlength) {
        Block beacon = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), chainlength, 0);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setDataClassName("RewardInfo");
        rewardTx.setData(new RewardInfo(prevReward, new HashSet<>(), chainlength).toByteArray());
        beacon.addTransaction(rewardTx);
        return beacon;
    }

    private static void seedSnapshot(boolean anchorKind, String sourceChainId,
            Sha256Hash beaconHash, List<BridgeLightClientState> states,
            BlockStoreInterface store) throws Exception {
        Method m = BridgeLightClientStore.class.getDeclaredMethod("saveSnapshot",
                boolean.class, String.class, Sha256Hash.class, List.class,
                BlockStoreInterface.class);
        m.setAccessible(true);
        m.invoke(null, anchorKind, sourceChainId, beaconHash, states, store);
    }

    @Test
    void olderAnchorAfterNewerIsANoOpAndEitherOrderEndsAtTheHigherState() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash cp0 = Sha256Hash.of("order-cp0".getBytes());
        Sha256Hash cp3 = Sha256Hash.of("order-cp3".getBytes());
        Sha256Hash cp4 = Sha256Hash.of("order-cp4".getBytes());
        Sha256Hash cp5 = Sha256Hash.of("order-cp5".getBytes());
        Sha256Hash cp6 = Sha256Hash.of("order-cp6".getBytes());
        Sha256Hash r3 = Sha256Hash.of("order-r3".getBytes());
        Sha256Hash r4 = Sha256Hash.of("order-r4".getBytes());
        Sha256Hash r5 = Sha256Hash.of("order-r5".getBytes());
        Sha256Hash r6 = Sha256Hash.of("order-r6".getBytes());
        params.setBridgeBootstrapStates(Map.of("L0", "0:" + cp0 + ":"
                + Utils.HEX.encode(set.toByteArray())));

        BridgeCheckpointCertificate c03 = cert("L0", 0, cp0, 3, cp3, r3, set, validator);
        BridgeCheckpointCertificate c34 = cert("L0", 3, cp3, 4, cp4, r4, set, validator);
        BridgeCheckpointCertificate c05 = cert("L0", 0, cp0, 5, cp5, r5, set, validator);
        BridgeCheckpointCertificate c56 = cert("L0", 5, cp5, 6, cp6, r6, set, validator);
        Block older = anchorBlock(params,
                anchor(3, cp3, r3, new ArrayList<>(List.of(c03, c34))));
        Block newer = anchorBlock(params,
                anchor(5, cp5, r5, new ArrayList<>(List.of(c05, c56))));

        // Newer confirms first, then the older anchor: must not throw and must
        // leave the newer state active.
        Map<String, byte[]> pos1 = new HashMap<>();
        BlockStoreInterface store1 = posStore(pos1);
        apply(newer, store1, params);
        BridgeLightClientState afterNewer = BridgeLightClientStore.current("L0", params, store1);
        assertEquals(6, afterNewer.getEpoch());
        assertDoesNotThrow(() -> apply(older, store1, params));
        assertEquals(6, BridgeLightClientStore.current("L0", params, store1).getEpoch());
        assertEquals(cp6, BridgeLightClientStore.current("L0", params, store1).getCheckpointHash());

        // Older confirms first, then the newer anchor: same final state.
        Map<String, byte[]> pos2 = new HashMap<>();
        BlockStoreInterface store2 = posStore(pos2);
        apply(older, store2, params);
        assertEquals(4, BridgeLightClientStore.current("L0", params, store2).getEpoch());
        apply(newer, store2, params);
        assertEquals(6, BridgeLightClientStore.current("L0", params, store2).getEpoch());
        assertEquals(cp6, BridgeLightClientStore.current("L0", params, store2).getCheckpointHash());
    }

    @Test
    void confirmationVerifiesAgainstBranchStateInEitherOrderAndRollsBack() throws Exception {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        PQKey validator = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(
                new ValidatorSetSnapshot.Validator(validator.getPubKey(), BigInteger.TEN)));
        Sha256Hash cp0 = Sha256Hash.of("branch-c4-cp0".getBytes());
        Sha256Hash cp1 = Sha256Hash.of("branch-c4-cp1".getBytes());
        Sha256Hash cp2 = Sha256Hash.of("branch-c4-cp2".getBytes());
        Sha256Hash cp3 = Sha256Hash.of("branch-c4-cp3".getBytes());
        Sha256Hash cp4 = Sha256Hash.of("branch-c4-cp4".getBytes());
        Sha256Hash cp5 = Sha256Hash.of("branch-c4-cp5".getBytes());
        Sha256Hash cp6 = Sha256Hash.of("branch-c4-cp6".getBytes());
        Sha256Hash r1 = Sha256Hash.of("branch-c4-r1".getBytes());
        Sha256Hash r2 = Sha256Hash.of("branch-c4-r2".getBytes());
        Sha256Hash r3 = Sha256Hash.of("branch-c4-r3".getBytes());
        Sha256Hash r4 = Sha256Hash.of("branch-c4-r4".getBytes());
        Sha256Hash r5 = Sha256Hash.of("branch-c4-r5".getBytes());
        Sha256Hash r6 = Sha256Hash.of("branch-c4-r6".getBytes());
        params.setBridgeBootstrapStates(Map.of("L1", "0:" + cp0 + ":"
                + Utils.HEX.encode(set.toByteArray())));

        BridgeCheckpointCertificate c01 = cert("L1", 0, cp0, 1, cp1, r1, set, validator);
        BridgeCheckpointCertificate c12 = cert("L1", 1, cp1, 2, cp2, r2, set, validator);
        BridgeCheckpointCertificate c23 = cert("L1", 2, cp2, 3, cp3, r3, set, validator);
        BridgeCheckpointCertificate c34 = cert("L1", 3, cp3, 4, cp4, r4, set, validator);
        BridgeCheckpointCertificate c45 = cert("L1", 4, cp4, 5, cp5, r5, set, validator);
        BridgeCheckpointCertificate c56 = cert("L1", 5, cp5, 6, cp6, r6, set, validator);
        LayerAnchor anchor2 = new LayerAnchor("L1", "L1:32", cp1, 32, r1, null, null, null);
        anchor2.setCheckpointEpoch(1);
        anchor2.setCertificates(new ArrayList<>(List.of(c01, c12)));
        LayerAnchor anchor4 = new LayerAnchor("L1", "L1:96", cp3, 96, r3, null, null, null);
        anchor4.setCheckpointEpoch(3);
        anchor4.setCertificates(new ArrayList<>(List.of(c01, c12, c23, c34)));
        LayerAnchor anchor6 = new LayerAnchor("L1", "L1:160", cp5, 160, r5, null, null, null);
        anchor6.setCheckpointEpoch(5);
        anchor6.setCertificates(new ArrayList<>(List.of(c45, c56)));
        Block b2 = anchorBlock(params, anchor2);
        Block b4 = anchorBlock(params, anchor4);
        Block b6 = anchorBlock(params, anchor6);

        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block beacon1 = beacon(params, genesis.getHash(), 1);
        Block beacon2 = beacon(params, beacon1.getHash(), 2);

        Map<String, byte[]> pos1 = new HashMap<>();
        Map<Sha256Hash, Block> blocks1 = new HashMap<>();
        blocks1.put(genesis.getHash(), genesis);
        blocks1.put(beacon1.getHash(), beacon1);
        blocks1.put(beacon2.getHash(), beacon2);
        BlockStoreInterface store1 = posStore(pos1, blocks1);
        apply(b2, store1, params, beacon1.getHash());
        apply(b4, store1, params, beacon1.getHash());

        Map<String, byte[]> pos2 = new HashMap<>();
        Map<Sha256Hash, Block> blocks2 = new HashMap<>();
        blocks2.put(genesis.getHash(), genesis);
        blocks2.put(beacon1.getHash(), beacon1);
        blocks2.put(beacon2.getHash(), beacon2);
        BlockStoreInterface store2 = posStore(pos2, blocks2);
        apply(b4, store2, params, beacon1.getHash());
        apply(b2, store2, params, beacon1.getHash());

        BridgeLightClientState boot = new BridgeLightClientState("L1", 0, cp0,
                Sha256Hash.ZERO_HASH, set);
        BridgeLightClientState state4 = BridgeLightClientStore.current("L1", params, store1);
        assertEquals(4, state4.getEpoch());
        assertEquals(cp4, state4.getCheckpointHash());
        assertEquals(state4, BridgeLightClientStore.current("L1", params, store2),
                "C4: anchor confirmation order must not change the resulting branch state");

        // Third anchor: its trusted state is the branch state produced by the
        // first beacon (snapshotted from both anchors), not node-local history.
        List<BridgeLightClientState> branchStates = List.of(
                boot, new BridgeLightClientState("L1", 2, cp2, r2, set), state4);
        seedSnapshot(true, "L1", beacon1.getHash(), branchStates, store1);
        seedSnapshot(true, "L1", beacon1.getHash(), branchStates, store2);
        apply(b6, store1, params, beacon2.getHash());
        apply(b6, store2, params, beacon2.getHash());
        BridgeLightClientState state6 = BridgeLightClientStore.current("L1", params, store1);
        assertEquals(6, state6.getEpoch());
        assertEquals(cp6, state6.getCheckpointHash());
        assertEquals(state6, BridgeLightClientStore.current("L1", params, store2));

        BridgeLightClientStore.rollback("L1", b6.getHash(), store1);
        BridgeLightClientStore.rollback("L1", b6.getHash(), store2);
        assertEquals(4, BridgeLightClientStore.current("L1", params, store1).getEpoch());
        assertEquals(state4, BridgeLightClientStore.current("L1", params, store2),
                "C4: reorg restores the earlier branch state identically");
    }

    @Test
    void emptyAnchorConflictKeyDoesNotBlockBurnAnchorAtSameHeight() throws Exception {
        TestParams params = new TestParams();
        Sha256Hash cp1 = Sha256Hash.of("conflict-cp1".getBytes());
        Sha256Hash root1 = Sha256Hash.of("conflict-r1".getBytes());
        LayerAnchor empty = anchor(1, cp1, root1, List.of());
        LayerAnchor withBurn = new LayerAnchor("L0", "L0:32", cp1, 32, root1, null, null, null);
        withBurn.setCheckpointEpoch(1);
        String recipient = Address.fromHash160(params, PQKey.createNew().getPubKeyHash()).toBase58();
        withBurn.setBurns(List.of(new LayerAnchor.AnchorBurn(
                "1111111111111111111111111111111111111111111111111111111111111111:0",
                recipient, 1000, "bc")));
        L0AnchorHandler handler = new L0AnchorHandler(null, null);
        List<String> emptyKeys = handler.referenceConflictKeys(anchorBlock(params, empty));
        List<String> burnKeys = handler.referenceConflictKeys(anchorBlock(params, withBurn));
        assertFalse(emptyKeys.isEmpty());
        assertFalse(burnKeys.isEmpty());
        assertTrue(Collections.disjoint(emptyKeys, burnKeys),
                "C3: an empty anchor must not conflict with a burn-carrying anchor at the same height");
    }

}
