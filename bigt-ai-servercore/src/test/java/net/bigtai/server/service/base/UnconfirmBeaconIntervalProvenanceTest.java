package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * The same-height supersession gate may only unconfirm blocks whose durable
 * confirmation provenance names the superseded marker beacon. A height-only
 * interval sweep could revert state confirmed by a different beacon.
 */
class UnconfirmBeaconIntervalProvenanceTest {

    private static final class CapturingVerifier extends ServiceVerifyReward {
        final List<Sha256Hash> unconfirmed = new ArrayList<>();

        CapturingVerifier(NetworkParameters params) {
            super(new ServerConfiguration(), params, null, Json.jsonmapper());
        }

        @Override
        public BlockWrap getBlockWrap(Sha256Hash hash, BlockStoreInterface store) throws BlockStoreException {
            Block b = store.get(hash);
            return b == null ? null : new BlockWrap(b, net.bigtai.core.BlockEvaluation.buildInitial(b),
                    store.getParams());
        }

        @Override
        public void unconfirmBlocksSorted(BlockStoreInterface store, Set<BlockWrap> blocks,
                HashSet<Sha256Hash> traversedConfirms, boolean checksum) {
            for (BlockWrap bw : blocks) {
                unconfirmed.add(bw.getBlockHash());
            }
        }
    }

    @Test
    void sameHeightSupersessionUnconfirmsOnlyMarkerProvenance() throws Exception {
        NetworkParameters params = new TestParams();
        long height = 7L;
        Block marker = beacon(params, "marker", height, 1_000L);
        Block ownedReference = beacon(params, "owned", height, 2_000L);
        Block foreignReference = beacon(params, "foreign", height, 3_000L);
        Sha256Hash otherConfirmer = Sha256Hash.of("other-confirmer".getBytes());

        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(marker.getHash(), marker);
        blocks.put(ownedReference.getHash(), ownedReference);
        blocks.put(foreignReference.getHash(), foreignReference);
        Map<Sha256Hash, Sha256Hash> confirming = new HashMap<>();
        confirming.put(ownedReference.getHash(), marker.getHash());
        confirming.put(foreignReference.getHash(), otherConfirmer);

        BlockStoreInterface store = fakeStore(params, blocks, confirming, List.of(
                marker.getHash(), ownedReference.getHash(), foreignReference.getHash()), height);

        CapturingVerifier verifier = new CapturingVerifier(params);
        Method unconfirm = ServiceVerifyReward.class.getDeclaredMethod(
                "unconfirmBeaconAndInterval", BlockStoreInterface.class, Sha256Hash.class);
        unconfirm.setAccessible(true);
        unconfirm.invoke(verifier, store, marker.getHash());

        assertEquals(2, verifier.unconfirmed.size(),
                "only the marker and the block it confirmed belong to this supersession: "
                        + verifier.unconfirmed);
        assertTrue(verifier.unconfirmed.contains(marker.getHash()));
        assertTrue(verifier.unconfirmed.contains(ownedReference.getHash()));
        assertFalse(verifier.unconfirmed.contains(foreignReference.getHash()),
                "a block confirmed by another beacon at the same height must not be unconfirmed");
    }

    private static Block beacon(NetworkParameters params, String tag, long chainlength, long time) {
        Block b = Block.setBlock7(params, Sha256Hash.of((tag + "-p").getBytes()),
                Sha256Hash.of((tag + "-b").getBytes()), BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        b.setTime(time);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(Sha256Hash.of((tag + "-prev").getBytes()), new HashSet<>(), chainlength)
                .toByteArray());
        b.addTransaction(tx);
        b.invalidateTransactionHashes();
        return b;
    }

    private static BlockStoreInterface fakeStore(NetworkParameters params, Map<Sha256Hash, Block> blocks,
            Map<Sha256Hash, Sha256Hash> confirming, List<Sha256Hash> interval, long chainlength) {
        return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                UnconfirmBeaconIntervalProvenanceTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "get":
                            return blocks.get(args[0]);
                        case "getRewardChainLength":
                            return chainlength;
                        case "getConfirmingBeacon":
                            return confirming.get(args[0]);
                        case "getBlocksInChainlengthInterval":
                            return new ArrayList<>(interval);
                        case "isBlockPruned":
                            return false;
                        case "getParams":
                            return params;
                        case "getPosStateKeysByServicePrefix":
                            return new HashSet<String>();
                        case "upsertTransactionStatuses":
                            return null;
                        case "toString":
                            return "provenanceStore";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            Class<?> rt = method.getReturnType();
                            if (!rt.isPrimitive()) {
                                return null;
                            }
                            if (rt == boolean.class) {
                                return false;
                            }
                            if (rt == long.class) {
                                return 0L;
                            }
                            if (rt == int.class) {
                                return 0;
                            }
                            return 0;
                    }
                });
    }
}
