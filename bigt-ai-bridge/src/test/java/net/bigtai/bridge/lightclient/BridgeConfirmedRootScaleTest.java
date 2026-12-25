package net.bigtai.bridge.lightclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.BridgeLightClientCommitments;
import net.bigtai.store.BlockStoreInterface;

/**
 * F4: confirmed-block roots stay exact while the delta-chain walk is bounded by
 * periodic cumulative snapshots, independent of chain length.
 */
class BridgeConfirmedRootScaleTest {

    private static final class CountingStore {
        final Map<String, byte[]> pos = new HashMap<>();
        final TestParams params;
        final TXReward genesis;
        int reads;

        CountingStore(TestParams params, TXReward genesis) {
            this.params = params;
            this.genesis = genesis;
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "getPosState":
                                reads++;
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
                            case "getParams":
                                return params;
                            case "getRewardConfirmedAtHeight":
                                return ((Long) args[0]) == 0L ? genesis : null;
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
    }

    private static Block beacon(TestParams params, Sha256Hash genesisHash, Sha256Hash prev,
            long chainlength, List<Sha256Hash> refs, String tag) {
        Block block = Block.setBlock7(params,
                Sha256Hash.of((tag + "-prev").getBytes()),
                Sha256Hash.of((tag + "-branch").getBytes()),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setDataClassName("RewardInfo");
        tx.setData(new RewardInfo(prev, new HashSet<>(refs), chainlength).toByteArray());
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    @Test
    void confirmedRootMatchesOldValuesWithBoundedReads() throws Exception {
        TestParams params = new TestParams();
        Sha256Hash genesisHash = Sha256Hash.of("root-scale-genesis".getBytes());
        TXReward genesis = new TXReward(genesisHash, true, false, Sha256Hash.ZERO_HASH,
                Sha256Hash.ZERO_HASH, 0L);
        int[] lengths = { 300, 1200, 5000 };
        for (int n : lengths) {
            CountingStore store = new CountingStore(params, genesis);
            BlockStoreInterface proxy = store.proxy();
            TreeSet<Sha256Hash> allRefs = new TreeSet<>();
            Sha256Hash prev = genesisHash;
            Sha256Hash lastBeacon = null;
            for (int i = 1; i <= n; i++) {
                Sha256Hash ref = Sha256Hash.of(("scale-ref-" + n + "-" + i).getBytes());
                Block b = beacon(params, genesisHash, prev, i, List.of(ref), "root-" + n + "-" + i);
                BridgeLightClientCommitments.recordConfirmedReferences(b, List.of(ref), params,
                        proxy);
                allRefs.add(ref);
                prev = b.getHash();
                lastBeacon = b.getHash();
            }
            int before = store.reads;
            Sha256Hash root = BridgeLightClientCommitments.confirmedRootForBoundary(proxy,
                    lastBeacon, n);
            int readsForRoot = store.reads - before;
            TreeSet<Sha256Hash> expectedLeaves = new TreeSet<>(allRefs);
            expectedLeaves.add(lastBeacon);
            Sha256Hash expectedRoot = MerkleProof.computeRoot(new ArrayList<>(expectedLeaves));
            assertEquals(expectedRoot, root,
                    "root must match the old derivation at chain length " + n);
            // Each delta step probes for a cumulative snapshot and then reads
            // the delta, so the bounded cost is about twice the 256-beacon
            // cumulative-snapshot interval plus the terminal snapshot read.
            assertTrue(readsForRoot <= 520,
                    "root derivation reads must stay bounded (reads=" + readsForRoot
                            + " at chain length " + n + ")");
        }
    }
}
