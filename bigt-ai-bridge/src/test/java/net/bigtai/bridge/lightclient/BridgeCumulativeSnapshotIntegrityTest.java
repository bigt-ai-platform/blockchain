package net.bigtai.bridge.lightclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.BridgeLightClientCommitments;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.store.BlockStoreInterface;

/**
 * C3 (2026-12-25 review): a missing per-beacon delta must never produce a
 * partial cumulative confirmed-reference snapshot. An incomplete snapshot
 * changes the boundary root on the upgraded node while freshly synced nodes
 * compute the full-walk root. Legacy (unversioned) cumulative rows are ignored.
 */
class BridgeCumulativeSnapshotIntegrityTest {

    private static final int BEACONS = 300;
    private static final int SNAPSHOT_BOUNDARY = 256;
    private static final int UPGRADE_FROM = 200;
    private static final String CONFIRM_SERVICE = "bridge_confirm";
    private static final String CUMULATIVE_PREFIX = "cs2|";
    private static final String LEGACY_CUMULATIVE_PREFIX = "cs|";
    private static final AtomicInteger TAGS = new AtomicInteger();

    private static final class Chain {
        final int tag = TAGS.incrementAndGet();
        final TestParams params = new TestParams();
        final Map<String, byte[]> pos = new LinkedHashMap<>();
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final List<Block> beacons = new ArrayList<>();
        final List<Sha256Hash> refs = new ArrayList<>();
        final Sha256Hash genesisHash;
        final Block genesis;

        Chain(boolean outcomeSummaries) throws Exception {
            genesis = Block.setBlock7(params,
                    Sha256Hash.of(("c3-" + tag + "-genesis-parent").getBytes()),
                    Sha256Hash.of(("c3-" + tag + "-branch").getBytes()),
                    BlockType.BLOCKTYPE_INITIAL.name(), 0, 0);
            genesisHash = genesis.getHash();
            blocks.put(genesisHash, genesis);
            Sha256Hash prev = genesisHash;
            for (int i = 1; i <= BEACONS; i++) {
                Sha256Hash ref = Sha256Hash.of(("c3-" + tag + "-ref-" + i).getBytes());
                Block beacon = beacon(i, prev, List.of(ref));
                Sha256Hash hash = beacon.getHash();
                blocks.put(hash, beacon);
                beacons.add(beacon);
                refs.add(ref);
                if (outcomeSummaries) {
                    pos.put("refout\u0000sum|" + Utils.HEX.encode(hash.getBytes()),
                            ReferenceVerdicts.frameSummary("B|1\nA|" + ref + "\n"));
                }
                prev = hash;
            }
        }

        Block beaconAt(int chainlength) {
            return beacons.get(chainlength - 1);
        }

        Sha256Hash hashAt(int chainlength) {
            return beaconAt(chainlength).getHash();
        }

        Sha256Hash refAt(int chainlength) {
            return refs.get(chainlength - 1);
        }

        private Block beacon(long chainlength, Sha256Hash prev, List<Sha256Hash> confirmed) {
            Block block = Block.setBlock7(params,
                    Sha256Hash.of(("c3-" + tag + "-parent-" + chainlength).getBytes()),
                    Sha256Hash.of(("c3-" + tag + "-branch-" + chainlength).getBytes()),
                    BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
            Transaction tx = new Transaction(params);
            tx.setDataClassName("RewardInfo");
            tx.setData(new RewardInfo(prev, new HashSet<>(confirmed), chainlength).toByteArray());
            block.addTransaction(tx);
            block.invalidateTransactionHashes();
            return block;
        }

        BlockStoreInterface store() {
            return (BlockStoreInterface) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "get":
                                return blocks.get(args[0]);
                            case "getParams":
                                return params;
                            case "getRewardConfirmedAtHeight":
                                return ((Long) args[0]) == 0L
                                        ? new TXReward(genesisHash, true, false,
                                                Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, 0L)
                                        : null;
                            case "getPosState": {
                                byte[] value = pos.get(args[0] + "\u0000" + args[1]);
                                return value == null ? null
                                        : java.util.Arrays.copyOf(value, value.length);
                            }
                            case "savePosState": {
                                byte[] value = (byte[]) args[2];
                                pos.put(args[0] + "\u0000" + args[1], value == null ? null
                                        : java.util.Arrays.copyOf(value, value.length));
                                return null;
                            }
                            case "deletePosState":
                                pos.remove(args[0] + "\u0000" + args[1]);
                                return null;
                            case "getPosStateByServicePrefix": {
                                String prefix = args[0] + "\u0000" + args[1];
                                Map<String, byte[]> out = new LinkedHashMap<>();
                                for (Map.Entry<String, byte[]> entry : pos.entrySet()) {
                                    if (entry.getKey().startsWith(prefix)) {
                                        out.put(entry.getKey().substring(prefix.length()),
                                                entry.getValue());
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
    }

    private static void plantDurableSummaries(Chain chain) {
        StringBuilder cumulative = new StringBuilder("B|1\n");
        for (int i = 1; i <= BEACONS; i++) {
            cumulative.append("A|").append(chain.refAt(i)).append('\n');
            // one durable summary per beacon (cumulative through that beacon)
            chain.pos.put("refout\u0000sum|"
                            + Utils.HEX.encode(chain.hashAt(i).getBytes()),
                    net.bigtai.server.service.base.ReferenceVerdicts
                            .frameSummary(cumulative.toString()));
        }
    }

    private static void clearRootCache() throws Exception {
        java.lang.reflect.Field cache = BridgeLightClientCommitments.class
                .getDeclaredField("ROOT_CACHE");
        cache.setAccessible(true);
        ((Map<?, ?>) cache.get(null)).clear();
    }

    private static void recordDeltas(Chain chain, BlockStoreInterface store, int from, int to)
            throws Exception {
        for (int i = from; i <= to; i++) {
            BridgeLightClientCommitments.recordConfirmedReferences(chain.beaconAt(i),
                    List.of(chain.refAt(i)), chain.params, store);
        }
    }

    private static Sha256Hash expectedRoot(Chain chain) {
        TreeSet<Sha256Hash> leaves = new TreeSet<>(chain.refs);
        leaves.add(chain.hashAt(BEACONS));
        return MerkleProof.computeRoot(new ArrayList<>(leaves));
    }

    private static String snapshotKey(String prefix, Sha256Hash beacon) {
        return CONFIRM_SERVICE + "\u0000" + prefix + Utils.HEX.encode(beacon.getBytes());
    }

    private static byte[] encodeSnapshot(List<Sha256Hash> hashes) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeInt(1);
        out.writeInt(hashes.size());
        for (Sha256Hash hash : hashes) {
            out.write(hash.getBytes());
        }
        out.flush();
        return baos.toByteArray();
    }

    @Test
    void missingDeltaBeforeSnapshotBoundaryFallsBackToFullWalk() throws Exception {
        Chain chain = new Chain(true);
        BlockStoreInterface store = chain.store();
        // Simulate an in-place upgrade: beacons before UPGRADE_FROM have no
        // per-beacon delta row. At chainlength 256 the snapshot builder must
        // not save only the rows it happens to see.
        recordDeltas(chain, store, UPGRADE_FROM, BEACONS);

        byte[] snapshot = chain.pos.get(snapshotKey(CUMULATIVE_PREFIX,
                chain.hashAt(SNAPSHOT_BOUNDARY)));
        assertNotNull(snapshot, "a complete snapshot must exist once the full walk succeeds");
        // The snapshot must cover every earlier reference, not just the deltas
        // that happened to be recorded after the upgrade.
        List<Sha256Hash> snapshotted = decodeSnapshot(snapshot);
        assertEquals(SNAPSHOT_BOUNDARY, snapshotted.size());
        assertTrue(snapshotted.containsAll(
                chain.refs.subList(0, SNAPSHOT_BOUNDARY)));
        assertEquals(expectedRoot(chain),
                BridgeLightClientCommitments.confirmedRootForBoundary(store,
                        chain.hashAt(BEACONS), BEACONS));
    }

    @Test
    void incompleteDeltaWithoutFullWalkSavesNoPartialSnapshotAndDefers() throws Exception {
        Chain chain = new Chain(false);
        BlockStoreInterface store = chain.store();
        recordDeltas(chain, store, UPGRADE_FROM, BEACONS);

        assertFalse(chain.pos.containsKey(snapshotKey(CUMULATIVE_PREFIX,
                chain.hashAt(SNAPSHOT_BOUNDARY))),
                "C3: an incomplete delta walk must never persist a partial snapshot");
        assertFalse(chain.pos.containsKey(snapshotKey(LEGACY_CUMULATIVE_PREFIX,
                chain.hashAt(SNAPSHOT_BOUNDARY))),
                "C3: the versioned key must not fall back to the legacy prefix");
        assertThrows(BlockStoreException.class,
                () -> BridgeLightClientCommitments.confirmedRootForBoundary(store,
                        chain.hashAt(BEACONS), BEACONS),
                "C3: without a full-walk fallback the root derivation must defer, not guess");
    }

    @Test
    void legacyPartialCumulativeSnapshotIsIgnored() throws Exception {
        Chain chain = new Chain(true);
        BlockStoreInterface store = chain.store();
        recordDeltas(chain, store, 1, BEACONS);
        Sha256Hash boundaryBeacon = chain.hashAt(SNAPSHOT_BOUNDARY);
        // Drop the new-key snapshot and plant a partial snapshot under the
        // unversioned key an older build wrote.
        chain.pos.remove(snapshotKey(CUMULATIVE_PREFIX, boundaryBeacon));
        chain.pos.put(snapshotKey(LEGACY_CUMULATIVE_PREFIX, boundaryBeacon),
                encodeSnapshot(List.of(chain.refAt(SNAPSHOT_BOUNDARY))));

        assertEquals(expectedRoot(chain),
                BridgeLightClientCommitments.confirmedRootForBoundary(store,
                        chain.hashAt(BEACONS), BEACONS),
                "C3: a legacy partial snapshot must be ignored and the exact deltas used");
    }

    @Test
    void prunedStoreRebuildsMissingDeltaFromDurableOutcomeSummary() throws Exception {
        // F6 (2026-12-26 review): a pruned node has no beacon bodies and no
        // delta rows, but the durable per-beacon reference outcome summaries
        // (pos_state) remain. It must derive the same confirmed root as an
        // archive node walking the bodies.
        Chain chain = new Chain(true);
        plantDurableSummaries(chain);
        BlockStoreInterface store = chain.store();
        clearRootCache();
        Sha256Hash archiveRoot = BridgeLightClientCommitments.confirmedRootForBoundary(
                store, chain.hashAt(BEACONS), BEACONS);
        assertEquals(expectedRoot(chain), archiveRoot, "archive body walk root");

        // Drop every beacon body: only durable rows (txreward, summaries) remain.
        chain.blocks.keySet().removeIf(h -> !h.equals(chain.genesisHash));
        clearRootCache();
        Sha256Hash prunedRoot = BridgeLightClientCommitments.confirmedRootForBoundary(
                store, chain.hashAt(BEACONS), BEACONS);
        assertEquals(archiveRoot, prunedRoot,
                "a pruned node with durable rows derives the same confirmed root");
    }

    private static List<Sha256Hash> decodeSnapshot(byte[] raw) throws Exception {
        java.io.DataInputStream in =
                new java.io.DataInputStream(new java.io.ByteArrayInputStream(raw));
        assertEquals(1, in.readInt());
        int count = in.readInt();
        List<Sha256Hash> out = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            byte[] hash = new byte[Sha256Hash.LENGTH];
            in.readFully(hash);
            out.add(Sha256Hash.wrap(hash));
        }
        return out;
    }
}
