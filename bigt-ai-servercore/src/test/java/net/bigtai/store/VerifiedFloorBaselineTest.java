package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotSelector;
import net.bigtai.state.StateTree;

/** Fail-closed validation of the persisted verified floor baseline. */
class VerifiedFloorBaselineTest {

    private static final long SLOTS = 8L;
    private static final long FLOOR_CL = 5000L;
    private static final long FLOOR_EPOCH = FLOOR_CL / SLOTS;
    private static final long FLOOR_SLOT = 40_000L;
    private static final long CHECKPOINT_CL = 5016L;

    private static final Sha256Hash FLOOR_HASH = hash(1);
    private static final Sha256Hash CHECKPOINT_HASH = hash(2);
    private static final Sha256Hash GENESIS_HASH = hash(3);
    private static final Sha256Hash OTHER_BLOCK = hash(4);
    private static final Sha256Hash WITNESS_TIP = hash(5);
    private static final Sha256Hash WITNESS_OTHER = hash(6);

    private static final byte[] KEY_MATERIAL = StateTree.keyMaterial("core",
            new byte[] {1, 2, 3});
    private static final byte[] LEAF_VALUE = "floor-leaf-value".getBytes(
            java.nio.charset.StandardCharsets.UTF_8);
    private static final byte[] LEAF_VALUE_HASH = StateTree.valueHash(LEAF_VALUE);

    private static Sha256Hash hash(int fill) {
        byte[] bytes = new byte[32];
        Arrays.fill(bytes, (byte) fill);
        return Sha256Hash.wrap(bytes);
    }

    private static byte[] hashBytes(int fill) {
        return hash(fill).getBytes();
    }

    private static long windowStart(long chainlength) {
        return SnapshotSelector.confirmedWindowStart(chainlength, SLOTS);
    }

    private static final class Fixture {
        final NetworkParameters params;
        final BlockStoreInterface store = mock(BlockStoreInterface.class);
        final Map<String, byte[]> pos = new LinkedHashMap<>();
        final Map<Long, TXReward> rewards = new LinkedHashMap<>();
        final Map<Sha256Hash, Sha256Hash> rewardPrev = new LinkedHashMap<>();
        final Map<Sha256Hash, Long> rewardChainlength = new LinkedHashMap<>();
        int writes;

        SnapshotFloor floor;
        FloorMembership membership;
        FloorMembershipImage image;
        HeaderChainAnchor anchor;
        FloorTerminator terminator;
        String anchorKey;
        String terminatorKey;

        Fixture() throws Exception {
            params = new TestParams();
            params.setSlotsPerEpoch(SLOTS);
            when(store.getParams()).thenReturn(params);
            when(store.getPosState(anyString(), anyString())).thenAnswer(inv ->
                    copy(pos.get(inv.getArgument(0) + "/" + inv.getArgument(1))));
            when(store.getPosStateByServicePrefix(anyString(), anyString())).thenAnswer(inv ->
                    byPrefix((String) inv.getArgument(0), (String) inv.getArgument(1)));
            when(store.getPosStateKeysByServicePrefix(anyString(), anyString())).thenAnswer(inv ->
                    byPrefix((String) inv.getArgument(0), (String) inv.getArgument(1)).keySet());
            when(store.getRewardConfirmedAtHeight(any(Long.class))).thenAnswer(inv ->
                    rewards.get((Long) inv.getArgument(0)));
            when(store.getMaxConfirmedReward()).thenAnswer(inv -> {
                TXReward best = null;
                for (TXReward r : rewards.values()) {
                    if (best == null || r.getChainLength() > best.getChainLength()) {
                        best = r;
                    }
                }
                return best;
            });
            when(store.getRewardPrevBlockHash(any(Sha256Hash.class))).thenAnswer(inv ->
                    rewardPrev.get((Sha256Hash) inv.getArgument(0)));
            when(store.getRewardChainLength(any(Sha256Hash.class))).thenAnswer(inv ->
                    rewardChainlength.getOrDefault((Sha256Hash) inv.getArgument(0), -1L));
            doAnswer(inv -> {
                writes++;
                return null;
            }).when(store).savePosState(anyString(), anyString(), any(byte[].class));
            doAnswer(inv -> {
                writes++;
                return null;
            }).when(store).deletePosState(anyString(), anyString());

            rewards.put(0L, new TXReward(GENESIS_HASH, true, false, null, null, 0L));
            rewards.put(CHECKPOINT_CL,
                    new TXReward(CHECKPOINT_HASH, true, false, null, null, CHECKPOINT_CL));
            rewardChainlength.put(CHECKPOINT_HASH, CHECKPOINT_CL);
            rewardPrev.put(CHECKPOINT_HASH, FLOOR_HASH);
            rewardChainlength.put(FLOOR_HASH, FLOOR_CL);

            buildBundle(FLOOR_CL, FLOOR_EPOCH, FLOOR_SLOT);
        }

        Map<String, byte[]> byPrefix(String service, String prefix) {
            Map<String, byte[]> out = new LinkedHashMap<>();
            String p = service + "/";
            for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                if (e.getKey().startsWith(p)) {
                    String key = e.getKey().substring(p.length());
                    if (key.startsWith(prefix == null ? "" : prefix)) {
                        out.put(key, e.getValue().clone());
                    }
                }
            }
            return out;
        }

        private static byte[] copy(byte[] in) {
            return in == null ? null : in.clone();
        }

        void buildBundle(long cl, long epoch, long slot) {
            StateTree.Leaf leaf = new StateTree.Leaf(KEY_MATERIAL, LEAF_VALUE);
            byte[] moduleRoot = StateTree.root("core", List.of(leaf));
            SnapshotFloor.ModuleEntry module = new SnapshotFloor.ModuleEntry("core", 1L,
                    moduleRoot, new byte[32], 1L, 0L);
            byte[] stateRoot = net.bigtai.state.SnapshotRecords.stateRoot(List.of(module));
            byte[] snapshotId = new byte[32];
            byte[] snapshotCommitment = new byte[32];
            byte[] coverageDigest = hashBytes(13);
            byte[] headerChainDigest = hashBytes(14);
            long anchorCl = SnapshotConstants.expectedHeaderAnchorChainlength(cl, SLOTS);
            boolean verified = true;
            floor = new SnapshotFloor(CoverageManifest.SCHEMA_VERSION,
                    params.getSnapshotRuleVersion(), params.consensusDigest(), 0L,
                    params.getChainId(), GENESIS_HASH.getBytes(), FLOOR_HASH.getBytes(), cl,
                    slot, epoch, stateRoot, snapshotId, snapshotCommitment, coverageDigest,
                    List.of(module), anchorCl, headerChainDigest, SnapshotFloor.FLOOR_SOURCE_LOCAL,
                    SnapshotFloor.FLAG_VERIFIED);
            image = new FloorMembershipImage(moduleRoot,
                    List.of(new FloorMembershipImage.ImageLeaf(KEY_MATERIAL, LEAF_VALUE_HASH)));
            byte[] keySetDigest = net.bigtai.state.SnapshotRecords.keySetDigest("core", 1,
                    List.of(StateTree.keyHash("core", KEY_MATERIAL)));
            FloorMembership.MembershipModule memModule = new FloorMembership.MembershipModule(
                    "core", moduleRoot, 1L, FloorMembershipImage.encodedSize(image.leaves),
                    keySetDigest);
            membership = new FloorMembership(stateRoot, coverageDigest, cl, List.of(memModule));
            anchor = new HeaderChainAnchor(cl, FLOOR_HASH.getBytes(), anchorCl,
                    headerChainDigest);
            long highestFinalized = epoch > 0L ? epoch - 1L : -1L;
            terminator = new FloorTerminator(
                    new FloorTerminator.Header(FLOOR_HASH.getBytes(), cl, epoch, slot,
                            highestFinalized, verified),
                    List.of(), List.of(), List.of(),
                    new FloorTerminator.DigestRow(stateRoot, snapshotId, snapshotCommitment,
                            coverageDigest));
            anchorKey = "snapfloor/" + HeaderChainAnchor.stateKey(anchorCl);
            terminatorKey = SnapfloorCoreJournal.ANCCKPT_SERVICE + "/"
                    + FloorTerminator.floorKey(FLOOR_HASH.getBytes());
        }

        void write() {
            pos.put("snapfloor/floor", floor.encode());
            pos.put("snapfloor/membership", membership.encode());
            pos.put("snapfloor/mtree_core", image.encode());
            pos.put(anchorKey, anchor.encode());
            pos.put(terminatorKey, terminator.toBytes());
        }

        void putFact(Sha256Hash beacon, long chainlength, Sha256Hash prevReward) {
            String text = "C|1\nR|" + chainlength + "|0|"
                    + (prevReward == null ? "-" : prevReward) + "\n";
            pos.put("brfact/b_" + Utils.HEX.encode(beacon.getBytes()),
                    text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }

        VerifiedFloorBaseline load() {
            return load(CHECKPOINT_CL, windowStart(CHECKPOINT_CL));
        }

        VerifiedFloorBaseline load(long checkpointChainlength, long windowStart) {
            return VerifiedFloorBaseline.load(store, params, CHECKPOINT_HASH,
                    checkpointChainlength, windowStart, 0L);
        }
    }

    private static SnapshotFloor withIdentity(Fixture f, long schema, long rule,
            byte[] parametersDigest, long era, String chainId, byte[] genesis) {
        SnapshotFloor b = f.floor;
        return new SnapshotFloor(schema, rule, parametersDigest, era, chainId, genesis,
                b.checkpointHash, b.checkpointChainlength, b.checkpointSlot, b.checkpointEpoch,
                b.stateRoot, b.snapshotId, b.snapshotCommitment, b.stateCoverageDigest,
                b.modules, b.headerAnchorChainlength, b.headerChainDigest, b.floorSource,
                b.flags);
    }

    @Test
    void validPersistedBaselineLoadsAndExposesLeafValues() throws Exception {
        Fixture f = new Fixture();
        f.write();

        VerifiedFloorBaseline baseline = f.load();

        assertNotNull(baseline);
        assertEquals(FLOOR_CL, baseline.floor.checkpointChainlength);
        assertTrue(baseline.hasModule("core"));
        assertFalse(baseline.hasModule("missing"));
        assertArrayEquals(LEAF_VALUE_HASH, baseline.valueHash("core", KEY_MATERIAL));
        assertEquals(null, baseline.valueHash("core", new byte[] {9}));
        assertEquals(0, f.writes, "baseline load must not mutate live store state");
    }

    @Test
    void chainIdentityMismatchesFailClosedWithoutWrites() throws Exception {
        Fixture chain = new Fixture();
        chain.floor = withIdentity(chain, chain.floor.schemaVersion, chain.floor.ruleVersion,
                chain.floor.parametersDigest, chain.floor.eraId, "other-chain",
                chain.floor.genesisHash);
        chain.write();
        assertRejected(chain);

        Fixture schema = new Fixture();
        schema.floor = withIdentity(schema, schema.floor.schemaVersion + 1,
                schema.floor.ruleVersion, schema.floor.parametersDigest, schema.floor.eraId,
                schema.floor.chainId, schema.floor.genesisHash);
        schema.write();
        assertRejected(schema);

        Fixture rule = new Fixture();
        rule.floor = withIdentity(rule, rule.floor.schemaVersion, rule.floor.ruleVersion + 1,
                rule.floor.parametersDigest, rule.floor.eraId, rule.floor.chainId,
                rule.floor.genesisHash);
        rule.write();
        assertRejected(rule);

        Fixture parameters = new Fixture();
        parameters.floor = withIdentity(parameters, parameters.floor.schemaVersion,
                parameters.floor.ruleVersion, hashBytes(80), parameters.floor.eraId,
                parameters.floor.chainId, parameters.floor.genesisHash);
        parameters.write();
        assertRejected(parameters);

        Fixture era = new Fixture();
        era.floor = withIdentity(era, era.floor.schemaVersion, era.floor.ruleVersion,
                era.floor.parametersDigest, 1L, era.floor.chainId, era.floor.genesisHash);
        era.write();
        assertRejected(era);

        Fixture genesis = new Fixture();
        genesis.floor = withIdentity(genesis, genesis.floor.schemaVersion,
                genesis.floor.ruleVersion, genesis.floor.parametersDigest, genesis.floor.eraId,
                genesis.floor.chainId, hashBytes(81));
        genesis.write();
        assertRejected(genesis);
    }

    @Test
    void floorMustLieOnCheckpointAncestryWithinConfirmedWindow() throws Exception {
        Fixture offAncestry = new Fixture();
        offAncestry.rewardPrev.put(CHECKPOINT_HASH, OTHER_BLOCK);
        offAncestry.rewardChainlength.put(OTHER_BLOCK, FLOOR_CL);
        offAncestry.write();
        assertRejected(offAncestry);

        Fixture above = new Fixture();
        above.write();
        assertThrows(TransientCheckException.class,
                () -> above.load(FLOOR_CL - 8L, windowStart(FLOOR_CL - 8L)));
        assertEquals(0, above.writes);

        Fixture older = new Fixture();
        older.write();
        assertThrows(TransientCheckException.class,
                () -> older.load(CHECKPOINT_CL, FLOOR_CL + 1L));
        assertEquals(0, older.writes);
    }

    @Test
    void tamperedMembershipImagesFailClosed() throws Exception {
        Fixture leaf = new Fixture();
        leaf.image = new FloorMembershipImage(leaf.image.moduleRoot,
                List.of(new FloorMembershipImage.ImageLeaf(KEY_MATERIAL, hashBytes(82))));
        leaf.write();
        assertRejected(leaf);

        Fixture root = new Fixture();
        root.image = new FloorMembershipImage(hashBytes(83), root.image.leaves);
        root.write();
        assertRejected(root);

        Fixture keySet = new Fixture();
        FloorMembership.MembershipModule original = keySet.membership.modules.get(0);
        keySet.membership = new FloorMembership(keySet.membership.floorStateRoot,
                keySet.membership.floorCoverageDigest, keySet.membership.floorChainlength,
                List.of(new FloorMembership.MembershipModule(original.moduleName,
                        original.moduleRoot, original.leafCount, original.imageBytes,
                        hashBytes(84))));
        keySet.write();
        assertRejected(keySet);

        Fixture leafCount = new Fixture();
        FloorMembership.MembershipModule counted = leafCount.membership.modules.get(0);
        leafCount.membership = new FloorMembership(leafCount.membership.floorStateRoot,
                leafCount.membership.floorCoverageDigest,
                leafCount.membership.floorChainlength,
                List.of(new FloorMembership.MembershipModule(counted.moduleName,
                        counted.moduleRoot, counted.leafCount + 1L, counted.imageBytes,
                        counted.keySetDigest)));
        leafCount.write();
        assertRejected(leafCount);
    }

    @Test
    void missingMembershipAnchorOrTerminatorFailsClosed() throws Exception {
        Fixture membership = new Fixture();
        membership.write();
        membership.pos.remove("snapfloor/membership");
        assertRejected(membership);

        Fixture anchor = new Fixture();
        anchor.write();
        anchor.pos.remove(anchor.anchorKey);
        assertRejected(anchor);

        Fixture terminator = new Fixture();
        terminator.write();
        terminator.pos.remove(terminator.terminatorKey);
        assertRejected(terminator);
    }

    @Test
    void missedSlotFloorRequiresCanonicalBoundaryWitness() throws Exception {
        // F.cl=5004 derives epoch 625, so epoch 626 is the bounded missed-slot
        // boundary (625*8=5000 < 5004 <= 626*8=5008).
        Fixture valid = new Fixture();
        valid.buildBundle(5004L, 626L, FLOOR_SLOT);
        valid.rewardChainlength.put(FLOOR_HASH, 5004L);
        valid.putFact(CHECKPOINT_HASH, CHECKPOINT_CL, FLOOR_HASH);
        valid.putFact(FLOOR_HASH, 5004L, null);
        valid.write();
        VerifiedFloorBaseline baseline = valid.load();
        assertNotNull(baseline);
        assertEquals(626L, baseline.floor.checkpointEpoch);
        assertEquals(0, valid.writes);

        // Tip at or below the claimed boundary cannot witness it.
        Fixture noWitness = new Fixture();
        noWitness.buildBundle(5004L, 626L, FLOOR_SLOT);
        noWitness.rewardChainlength.put(FLOOR_HASH, 5004L);
        noWitness.rewards.remove(CHECKPOINT_CL);
        noWitness.rewards.put(5008L,
                new TXReward(WITNESS_TIP, true, false, null, null, 5008L));
        noWitness.rewardChainlength.put(WITNESS_TIP, 5008L);
        noWitness.write();
        assertRejected(noWitness);

        // A tip above the boundary whose canonical boundary walk lands on a
        // different block fails closed.
        Fixture wrongBoundary = new Fixture();
        wrongBoundary.buildBundle(5004L, 626L, FLOOR_SLOT);
        wrongBoundary.rewardChainlength.put(FLOOR_HASH, 5004L);
        wrongBoundary.rewards.remove(CHECKPOINT_CL);
        wrongBoundary.rewards.put(CHECKPOINT_CL,
                new TXReward(WITNESS_TIP, true, false, null, null, CHECKPOINT_CL));
        wrongBoundary.rewardPrev.put(WITNESS_TIP, WITNESS_OTHER);
        wrongBoundary.rewardChainlength.put(WITNESS_TIP, CHECKPOINT_CL);
        wrongBoundary.rewardChainlength.put(WITNESS_OTHER, 5004L);
        wrongBoundary.rewardPrev.put(WITNESS_OTHER, GENESIS_HASH);
        wrongBoundary.rewardChainlength.put(GENESIS_HASH, 0L);
        wrongBoundary.putFact(WITNESS_TIP, CHECKPOINT_CL, WITNESS_OTHER);
        wrongBoundary.putFact(WITNESS_OTHER, 5004L, null);
        wrongBoundary.write();
        assertRejected(wrongBoundary);
    }

    private static void assertRejected(Fixture f) {
        assertThrows(TransientCheckException.class, f::load,
                "tampered/inconsistent floor baseline must fail closed");
        assertEquals(0, f.writes,
                "rejected floor baseline must not write live store state");
    }

}
