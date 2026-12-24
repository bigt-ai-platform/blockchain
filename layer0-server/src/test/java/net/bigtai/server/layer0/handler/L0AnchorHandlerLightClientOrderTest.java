package net.bigtai.server.layer0.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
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
import net.bigtai.core.PQKey;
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
        return (BlockStoreInterface) Proxy.newProxyInstance(
                L0AnchorHandlerLightClientOrderTest.class.getClassLoader(),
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
}
