package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotFloorVerifier;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;

/** A.10 floor completion bundle assembly tests. */
public class SnapshotFloorAssemblerTest {

    private static final long SLOTS = 8L;
    private static final long CL = 20_000L;
    private static final long EPOCH = CL / SLOTS;
    private static final long SLOT = CL * SLOTS;

    private static byte[] h(int fill) {
        byte[] b = new byte[32];
        Arrays.fill(b, (byte) fill);
        return b;
    }

    private static StateTree.Leaf leaf(String domain, int i) {
        return new StateTree.Leaf(
                StateTree.keyMaterial(domain, new StateCodec.Writer().u64(i).toBytes()),
                ("value-" + i).getBytes(StandardCharsets.UTF_8));
    }

    private static CoverageManifest manifest() {
        return CoverageManifest.baseline(Map.of("core", 1, "lookback", 1, "orders", 1));
    }

    private static StateSnapshotBuilder builder() {
        return new StateSnapshotBuilder("ordermatch", 0L, h(3), h(4), CL, SLOT, EPOCH, h(5), 2,
                manifest());
    }

    private static Map<String, List<StateTree.Leaf>> moduleLeaves() {
        Map<String, List<StateTree.Leaf>> modules = new LinkedHashMap<>();
        List<StateTree.Leaf> core = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            core.add(leaf("outputs", i));
        }
        modules.put("core", core);
        List<StateTree.Leaf> lookback = new ArrayList<>();
        // Authenticated finality singleton and the checkpoint-epoch ckpt entry
        // that binds the floor checkpoint (h(4), CL) to its logical epoch.
        lookback.add(new LookbackCodec.FinalityEntry(EPOCH - 1, h(7), true).toLeaf());
        lookback.add(new LookbackCodec.HdrchainEntry(
                SnapshotConstants.expectedHeaderAnchorChainlength(CL, SLOTS), h(6)).toLeaf());
        lookback.add(new LookbackCodec.CkptEntry(EPOCH, h(4), CL, true, false).toLeaf());
        lookback.add(new LookbackCodec.CkptEntry(EPOCH - 1, h(7), CL - SLOTS, true, true).toLeaf());
        lookback.add(new LookbackCodec.JustEntry(EPOCH, EPOCH - 1, h(7), EPOCH, h(4), true)
                .toLeaf());
        lookback.add(new LookbackCodec.JustEntry(EPOCH - 1, EPOCH - 2, h(8), EPOCH - 1, h(7),
                true).toLeaf());
        lookback.add(new LookbackCodec.FloorTermEntry(
                List.of(new SnapshotRecords.FloorTerminator.BeaconRow(h(4), CL, EPOCH, true)),
                List.of(new SnapshotRecords.FloorTerminator.ConfirmedRow(h(9), CL, h(4))),
                List.of()).toLeaf());
        modules.put("lookback", lookback);
        modules.put("orders", List.of(leaf("orders", 1)));
        return modules;
    }

    private static StateSnapshotBuilder.Result build(Map<String, List<StateTree.Leaf>> modules) {
        StateSnapshotBuilder b = builder();
        for (Map.Entry<String, List<StateTree.Leaf>> e : modules.entrySet()) {
            b.addModule(e.getKey(), 1, e.getValue());
        }
        return b.build();
    }

    private static SnapshotFloorAssembler.Inputs inputs(int floorSource,
            Map<String, List<StateTree.Leaf>> modules, StateSnapshotBuilder.Result built) {
        return new SnapshotFloorAssembler.Inputs(CoverageManifest.SCHEMA_VERSION, 2, h(5), 0L,
                "ordermatch", h(3), h(4), CL, SLOT, EPOCH, SLOTS, floorSource, h(6), modules,
                built, EPOCH - 1, true,
                List.of(new SnapshotRecords.FloorTerminator.BeaconRow(h(4), CL, EPOCH, true)),
                List.of(new SnapshotRecords.FloorTerminator.ConfirmedRow(h(9), CL, h(4))),
                List.of());
    }

    @Test
    void snapshotFloorBundleVerifiesWithLeafOnlyMemberImages() throws Exception {
        Map<String, List<StateTree.Leaf>> modules = moduleLeaves();
        StateSnapshotBuilder.Result built = build(modules);
        SnapshotFloorAssembler.Bundle bundle = SnapshotFloorAssembler.assemble(
                inputs(SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, modules, built));

        assertEquals(SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, bundle.floor().floorSource);
        assertArrayEquals(built.body().snapshotId(), bundle.floor().snapshotId);
        assertArrayEquals(built.body().snapshotCommitment(), bundle.floor().snapshotCommitment);
        assertArrayEquals(built.body().stateRoot(), bundle.floor().stateRoot);
        assertEquals(SnapshotRecords.SnapshotFloor.FLAG_VERIFIED, bundle.floor().flags);
        assertEquals(SnapshotRecords.FloorTerminator.floorKey(h(4)), bundle.terminator().floorKey());

        // Every module has a membership image whose size matches the header and
        // takes part in the verified floor membership.
        assertEquals(3, bundle.membership().modules.size());
        assertEquals(3, bundle.membershipImages().size());
        for (SnapshotRecords.FloorMembership.MembershipModule module : bundle.membership().modules) {
            SnapshotRecords.FloorMembershipImage image = bundle.membershipImages().get(module.moduleName);
            assertNotNull(image);
            assertEquals(module.leafCount, image.leafCount);
            assertEquals(module.imageBytes,
                    SnapshotRecords.FloorMembershipImage.encodedSize(image.leaves));
        }
        // Snapshot floor keeps non-zero chunk manifest references.
        for (SnapshotRecords.SnapshotFloor.ModuleEntry module : bundle.floor().modules) {
            assertFalse(allZero(module.chunkManifestRoot));
            assertTrue(module.chunkCount >= 1);
        }
        // Bundle verifies again and is accepted by the coordinator completion shape.
        SnapshotFloorVerifier.verify(bundle.floor(), bundle.membership(), bundle.membershipImages(),
                bundle.anchor(), bundle.terminator(), bundle.identity(), EPOCH - 1, true,
                bundle.lookbackEvidence());
        assertNotNull(bundle.completion());
        assertEquals(bundle.floor(), bundle.completion().floor());
    }

    @Test
    void localFloorUsesZeroSnapshotIdentityAndZeroChunkManifests() throws Exception {
        Map<String, List<StateTree.Leaf>> modules = moduleLeaves();
        StateSnapshotBuilder.Result built = build(modules);
        SnapshotFloorAssembler.Bundle bundle = SnapshotFloorAssembler.assemble(
                inputs(SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_LOCAL, modules, built));
        assertArrayEquals(new byte[32], bundle.floor().snapshotId);
        assertArrayEquals(new byte[32], bundle.floor().snapshotCommitment);
        for (SnapshotRecords.SnapshotFloor.ModuleEntry module : bundle.floor().modules) {
            assertArrayEquals(new byte[32], module.chunkManifestRoot);
            assertEquals(0L, module.chunkCount);
        }
        // Local floor still carries full leaf membership images.
        assertEquals(3, bundle.membershipImages().size());
    }

    @Test
    void snapshotFloorAssemblyAcceptsCanonicalZeroLeafModule() throws Exception {
        Map<String, List<StateTree.Leaf>> modules = moduleLeaves();
        modules.put("orders", List.of());
        StateSnapshotBuilder.Result built = build(modules);
        SnapshotFloorAssembler.Bundle bundle = SnapshotFloorAssembler.assemble(
                inputs(SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, modules, built));
        SnapshotRecords.SnapshotFloor.ModuleEntry empty = null;
        for (SnapshotRecords.SnapshotFloor.ModuleEntry module : bundle.floor().modules) {
            if (module.name.equals("orders")) {
                empty = module;
            }
        }
        assertNotNull(empty);
        assertEquals(0L, empty.leafCount);
        assertEquals(0L, empty.chunkCount);
        assertArrayEquals(StateTree.EMPTY_ROOT, empty.root);
        assertArrayEquals(StateTree.chunkManifestRoot("orders", List.of()),
                empty.chunkManifestRoot);
        assertEquals(0, bundle.membershipImages().get("orders").leaves.size());
        SnapshotFloorVerifier.verify(bundle.floor(), bundle.membership(), bundle.membershipImages(),
                bundle.anchor(), bundle.terminator(), bundle.identity(), EPOCH - 1, true,
                bundle.lookbackEvidence());
    }

    @Test
    void leafRootMismatchOrMissingModuleFailsClosed() throws Exception {
        Map<String, List<StateTree.Leaf>> modules = moduleLeaves();
        StateSnapshotBuilder.Result built = build(modules);
        Map<String, List<StateTree.Leaf>> tampered = new LinkedHashMap<>(modules);
        List<StateTree.Leaf> changed = new ArrayList<>(modules.get("core"));
        changed.set(0, new StateTree.Leaf(changed.get(0).keyMaterial(),
                "tampered".getBytes(StandardCharsets.UTF_8)));
        tampered.put("core", changed);
        assertThrows(BlockStoreException.class, () -> SnapshotFloorAssembler.assemble(
                inputs(SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, tampered, built)));
        Map<String, List<StateTree.Leaf>> missing = new LinkedHashMap<>(modules);
        missing.remove("orders");
        assertThrows(BlockStoreException.class, () -> SnapshotFloorAssembler.assemble(
                inputs(SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, missing, built)));
    }

    @Test
    void floorAssemblyRequiresAndMatchesTheAuthenticatedFloorTerminatorLeaf() throws Exception {
        Map<String, List<StateTree.Leaf>> modules = moduleLeaves();
        StateSnapshotBuilder.Result built = build(modules);
        // Supplied rows that disagree with the authenticated leaf are refused.
        SnapshotFloorAssembler.Inputs mismatched = new SnapshotFloorAssembler.Inputs(
                CoverageManifest.SCHEMA_VERSION, 2, h(5), 0L, "ordermatch", h(3), h(4), CL, SLOT,
                EPOCH, SLOTS, SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, h(6), modules,
                built, EPOCH - 1, true, List.of(), List.of(), List.of());
        assertThrows(BlockStoreException.class,
                () -> SnapshotFloorAssembler.assemble(mismatched));

        // Removing the lookback:floorterm leaf altogether fails closed even
        // when the supplied rows are otherwise well formed.
        Map<String, List<StateTree.Leaf>> withoutFloorTerm = new LinkedHashMap<>(modules);
        List<StateTree.Leaf> lookback = new ArrayList<>(modules.get("lookback"));
        lookback.removeIf(l -> new String(l.keyMaterial(), StandardCharsets.UTF_8)
                .contains(LookbackCodec.DOMAIN_FLOORTERM));
        withoutFloorTerm.put("lookback", lookback);
        StateSnapshotBuilder.Result rebuilt = build(withoutFloorTerm);
        assertThrows(BlockStoreException.class, () -> SnapshotFloorAssembler.assemble(
                inputs(SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, withoutFloorTerm,
                        rebuilt)));
    }

    @Test
    void floorAssemblyRequiresCompleteJustificationAndFinalizedEvidence() throws Exception {
        Map<String, List<StateTree.Leaf>> modules = moduleLeaves();
        StateSnapshotBuilder.Result built = build(modules);

        // A lookback module without the checkpoint-epoch lookback:just leaf is
        // refused even when the other leaves are intact.
        Map<String, List<StateTree.Leaf>> withoutJust = new LinkedHashMap<>(modules);
        List<StateTree.Leaf> noJustLeaves = new ArrayList<>(modules.get("lookback"));
        noJustLeaves.removeIf(l -> l.keyMaterial().length > 0
                && containsDomain(l, LookbackCodec.DOMAIN_JUST)
                && containsEpoch(l, EPOCH));
        withoutJust.put("lookback", noJustLeaves);
        StateSnapshotBuilder.Result rebuiltWithoutJust = build(withoutJust);
        assertThrows(BlockStoreException.class, () -> SnapshotFloorAssembler.assemble(
                inputs(SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, withoutJust,
                        rebuiltWithoutJust)));

        // A lookback module without the highest-finalized epoch ckpt leaf is
        // refused: finality.highestFinalizedCheckpointHash must bind a leaf.
        Map<String, List<StateTree.Leaf>> withoutFinalized = new LinkedHashMap<>(modules);
        List<StateTree.Leaf> noFinalizedLeaves = new ArrayList<>(modules.get("lookback"));
        noFinalizedLeaves.removeIf(l -> containsDomain(l, LookbackCodec.DOMAIN_CKPT)
                && containsEpoch(l, EPOCH - 1));
        withoutFinalized.put("lookback", noFinalizedLeaves);
        StateSnapshotBuilder.Result rebuiltWithoutFinalized = build(withoutFinalized);
        assertThrows(BlockStoreException.class, () -> SnapshotFloorAssembler.assemble(
                inputs(SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, withoutFinalized,
                        rebuiltWithoutFinalized)));

        // A finalized epoch whose ckpt is not justified is semantically
        // impossible and refused by the verifier during assembly.
        Map<String, List<StateTree.Leaf>> unjustified = new LinkedHashMap<>(modules);
        List<StateTree.Leaf> unjustifiedLeaves = new ArrayList<>();
        for (StateTree.Leaf l : modules.get("lookback")) {
            if (containsDomain(l, LookbackCodec.DOMAIN_CKPT) && containsEpoch(l, EPOCH - 1)) {
                unjustifiedLeaves.add(new LookbackCodec.CkptEntry(EPOCH - 1, h(7), CL - SLOTS,
                        false, true).toLeaf());
            } else if (containsDomain(l, LookbackCodec.DOMAIN_JUST)
                    && containsEpoch(l, EPOCH - 1)) {
                unjustifiedLeaves.add(new LookbackCodec.JustEntry(EPOCH - 1, EPOCH - 2, h(8),
                        EPOCH - 1, h(7), false).toLeaf());
            } else {
                unjustifiedLeaves.add(l);
            }
        }
        unjustified.put("lookback", unjustifiedLeaves);
        StateSnapshotBuilder.Result rebuiltUnjustified = build(unjustified);
        assertThrows(BlockStoreException.class, () -> SnapshotFloorAssembler.assemble(
                inputs(SnapshotRecords.SnapshotFloor.FLOOR_SOURCE_SNAPSHOT, unjustified,
                        rebuiltUnjustified)));
    }

    private static boolean containsDomain(StateTree.Leaf leaf, String domain) {
        return new String(leaf.keyMaterial(), StandardCharsets.UTF_8).contains(domain);
    }

    private static boolean containsEpoch(StateTree.Leaf leaf, long epoch) {
        byte[] key = new StateCodec.Writer().u64(epoch).toBytes();
        byte[] material = leaf.keyMaterial();
        if (material.length < key.length) {
            return false;
        }
        for (int i = 0; i + key.length <= material.length; i++) {
            boolean same = true;
            for (int j = 0; j < key.length; j++) {
                if (material[i + j] != key[j]) {
                    same = false;
                    break;
                }
            }
            if (same) {
                return true;
            }
        }
        return false;
    }

    private static boolean allZero(byte[] b) {
        for (byte x : b) {
            if (x != 0) {
                return false;
            }
        }
        return true;
    }
}
