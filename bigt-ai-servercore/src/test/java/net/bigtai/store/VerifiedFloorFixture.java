package net.bigtai.store;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotFloorVerifier;
import net.bigtai.state.SnapshotRecords.FloorMembership;
import net.bigtai.state.SnapshotRecords.FloorMembershipImage;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.HeaderChainAnchor;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateRows;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;

/**
 * Test fixture building a complete, coherent verified floor bundle (floor,
 * membership, leaf-only module images, durable header-chain anchor, R17
 * terminator, authenticated lookback leaves and the persisted completion
 * evidence) and exposing a map-backed mock store that lets
 * {@link VerifiedFloorBaseline} and every persisted-floor consumer verify it.
 *
 * <p>Node-local write tracking is exposed through {@link #writes} so refusal
 * paths can assert zero live-store writes.</p>
 */
public final class VerifiedFloorFixture {

    public final NetworkParameters params;
    public final Map<String, byte[]> pos = new LinkedHashMap<>();
    public final Map<Long, TXReward> rewards = new LinkedHashMap<>();
    public final Map<Sha256Hash, Sha256Hash> rewardPrev = new LinkedHashMap<>();
    public final Map<Sha256Hash, Long> rewardChainlength = new LinkedHashMap<>();
    /** Canonical {@code tokens} manifest rows keyed by the issuer block hash. */
    public final Map<Sha256Hash, List<Object>> tokenRows = new LinkedHashMap<>();

    public static final List<StateRows.Column> TOKEN_KEY_COLUMNS = List.of(
            new StateRows.Column("blockhash", StateRows.Kind.BYTES, false));

    /** The A.1 manifest included columns of the {@code tokens} table. */
    public static final List<StateRows.Column> TOKEN_INCLUDED_COLUMNS = List.of(
            new StateRows.Column("tokenid", StateRows.Kind.TEXT, false),
            new StateRows.Column("tokenindex", StateRows.Kind.I64, false),
            new StateRows.Column("amount", StateRows.Kind.BYTES, true),
            new StateRows.Column("tokenname", StateRows.Kind.TEXT, true),
            new StateRows.Column("description", StateRows.Kind.TEXT, true),
            new StateRows.Column("domainname", StateRows.Kind.TEXT, true),
            new StateRows.Column("signnumber", StateRows.Kind.I64, false),
            new StateRows.Column("tokentype", StateRows.Kind.I32, true),
            new StateRows.Column("tokenstop", StateRows.Kind.BOOL, true),
            new StateRows.Column("prevblockhash", StateRows.Kind.BYTES, true),
            new StateRows.Column("spent", StateRows.Kind.BOOL, false),
            new StateRows.Column("spenderblockhash", StateRows.Kind.BYTES, true),
            new StateRows.Column("tokenkeyvalues", StateRows.Kind.BYTES, true),
            new StateRows.Column("revoked", StateRows.Kind.BOOL, true),
            new StateRows.Column("language", StateRows.Kind.TEXT, true),
            new StateRows.Column("classification", StateRows.Kind.TEXT, true),
            new StateRows.Column("domainpredblockhash", StateRows.Kind.TEXT, false),
            new StateRows.Column("decimals", StateRows.Kind.I32, true));

    public void putTokenRow(Sha256Hash issuer, List<Object> includedValues) {
        if (issuer == null || includedValues == null
                || includedValues.size() != TOKEN_INCLUDED_COLUMNS.size()) {
            throw new IllegalArgumentException("token row shape mismatch");
        }
        tokenRows.put(issuer, new ArrayList<>(includedValues));
    }

    public final long slots;
    public final long cl;
    public final long epoch;
    public final long slot;
    public final long eraId;
    public final Sha256Hash checkpoint;
    public final int floorSource;

    public SnapshotFloor floor;
    public FloorMembership membership;
    public Map<String, FloorMembershipImage> images = new LinkedHashMap<>();
    public HeaderChainAnchor anchor;
    public FloorTerminator terminator;
    public SnapshotFloorVerifier.LookbackEvidence evidence;
    public SnapshotImportCoordinator.Completion completion;
    public byte[] headerChainDigest;
    /** Store-scoped configured snapshot era exposed by {@link #store()}; null = none. */
    public Long snapshotExpectedEraId;

    public int writes;
    private BlockStoreInterface store;

    public VerifiedFloorFixture(NetworkParameters params, long cl, long epoch, long slot,
            long eraId, Sha256Hash checkpoint, int floorSource) {
        this(params, cl, epoch, slot, eraId, checkpoint, floorSource, List.of(), List.of(),
                List.of(), Map.of());
    }

    public VerifiedFloorFixture(NetworkParameters params, long cl, long epoch, long slot,
            long eraId, Sha256Hash checkpoint, int floorSource,
            List<FloorTerminator.BeaconRow> beacons,
            List<FloorTerminator.ConfirmedRow> confirmed,
            List<FloorTerminator.EventRow> events) {
        this(params, cl, epoch, slot, eraId, checkpoint, floorSource, beacons, confirmed,
                events, Map.of());
    }

    public VerifiedFloorFixture(NetworkParameters params, long cl, long epoch, long slot,
            long eraId, Sha256Hash checkpoint, int floorSource,
            List<FloorTerminator.BeaconRow> beacons,
            List<FloorTerminator.ConfirmedRow> confirmed,
            List<FloorTerminator.EventRow> events,
            Map<String, List<StateTree.Leaf>> extraModules) {
        if (params == null) {
            params = new TestParams();
        }
        this.params = params;
        if (this.params.getSlotsPerEpoch() <= 0) {
            this.params.setSlotsPerEpoch(8L);
        }
        this.slots = this.params.getSlotsPerEpoch();
        this.cl = cl;
        this.epoch = epoch;
        this.slot = slot;
        this.eraId = eraId;
        this.checkpoint = checkpoint;
        this.floorSource = floorSource;
        build(beacons, confirmed, events, extraModules);
    }

    public static VerifiedFloorFixture local(NetworkParameters params, Sha256Hash checkpoint,
            long cl, long epoch, long slot) {
        return new VerifiedFloorFixture(params, cl, epoch, slot, 0L, checkpoint,
                SnapshotFloor.FLOOR_SOURCE_LOCAL);
    }

    public static VerifiedFloorFixture snapshot(NetworkParameters params, Sha256Hash checkpoint,
            long cl, long epoch, long slot) {
        return new VerifiedFloorFixture(params, cl, epoch, slot, 0L, checkpoint,
                SnapshotFloor.FLOOR_SOURCE_SNAPSHOT);
    }

    /** Locally sourced floor fixture that also authenticates extra module leaves. */
    public static VerifiedFloorFixture localWithModules(NetworkParameters params,
            Sha256Hash checkpoint, long cl, long epoch, long slot,
            Map<String, List<StateTree.Leaf>> extraModules) {
        return new VerifiedFloorFixture(params, cl, epoch, slot, 0L, checkpoint,
                SnapshotFloor.FLOOR_SOURCE_LOCAL, List.of(), List.of(), List.of(),
                extraModules);
    }

    private void build(List<FloorTerminator.BeaconRow> beacons,
            List<FloorTerminator.ConfirmedRow> confirmed,
            List<FloorTerminator.EventRow> events,
            Map<String, List<StateTree.Leaf>> extraModules) {
        boolean snapshotSource = floorSource == SnapshotFloor.FLOOR_SOURCE_SNAPSHOT;
        byte[] snapshotId = snapshotSource ? hash(70) : new byte[32];
        byte[] snapshotCommitment = snapshotSource ? hash(71) : new byte[32];
        byte[] coverageDigest = hash(13);
        headerChainDigest = hash(14);
        long anchorCl = SnapshotConstants.expectedHeaderAnchorChainlength(cl, slots);
        long highestFinalized = epoch > 0L ? epoch - 1L : -1L;
        byte[] finalizedHash = highestFinalized >= 0L ? hash(15) : new byte[32];

        Map<String, List<StateTree.Leaf>> moduleLeaves = new LinkedHashMap<>();
        moduleLeaves.put("core", List.of(new StateTree.Leaf(
                StateTree.keyMaterial("outputs", new StateCodec.Writer().u64(1).toBytes()),
                ("core-" + cl).getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        List<StateTree.Leaf> lookbackLeaves = new ArrayList<>();
        LookbackCodec.FinalityEntry finalityEntry = new LookbackCodec.FinalityEntry(
                highestFinalized, finalizedHash, true);
        lookbackLeaves.add(finalityEntry.toLeaf());
        LookbackCodec.HdrchainEntry hdrchainEntry = new LookbackCodec.HdrchainEntry(anchorCl,
                headerChainDigest);
        lookbackLeaves.add(hdrchainEntry.toLeaf());
        long checkpointBoundaryCl = Math.min(cl, epoch * slots);
        byte[] checkpointBoundaryHash = checkpointBoundaryCl == cl
                ? checkpoint.getBytes() : hash(16);
        boolean checkpointFinalized = epoch == 0L
                || (highestFinalized >= 0L && epoch <= highestFinalized);
        LookbackCodec.CkptEntry checkpointCkpt = new LookbackCodec.CkptEntry(epoch,
                checkpointBoundaryHash, checkpointBoundaryCl, true, checkpointFinalized);
        lookbackLeaves.add(checkpointCkpt.toLeaf());
        long checkpointSourceEpoch = highestFinalized >= 0L && highestFinalized < epoch
                ? highestFinalized : -1L;
        byte[] checkpointSourceHash = checkpointSourceEpoch >= 0L
                ? finalizedHash : new byte[32];
        LookbackCodec.JustEntry checkpointJust = new LookbackCodec.JustEntry(epoch,
                checkpointSourceEpoch, checkpointSourceHash, epoch, checkpointBoundaryHash, true);
        lookbackLeaves.add(checkpointJust.toLeaf());
        LookbackCodec.CkptEntry finalizedCkpt = null;
        LookbackCodec.JustEntry finalizedJust = null;
        if (highestFinalized >= 0L) {
            long finalizedBoundaryCl = Math.min(cl, highestFinalized * slots);
            finalizedCkpt = new LookbackCodec.CkptEntry(highestFinalized, finalizedHash,
                    finalizedBoundaryCl, true, true);
            lookbackLeaves.add(finalizedCkpt.toLeaf());
            long finalizedSourceEpoch = highestFinalized > 0L ? highestFinalized - 1L : -1L;
            byte[] finalizedSourceHash = finalizedSourceEpoch >= 0L
                    ? hash(17) : new byte[32];
            finalizedJust = new LookbackCodec.JustEntry(highestFinalized, finalizedSourceEpoch,
                    finalizedSourceHash, highestFinalized, finalizedHash, true);
            lookbackLeaves.add(finalizedJust.toLeaf());
        }
        LookbackCodec.FloorTermEntry floorTerm = new LookbackCodec.FloorTermEntry(beacons,
                confirmed, events);
        lookbackLeaves.add(floorTerm.toLeaf());
        moduleLeaves.put("lookback", lookbackLeaves);
        if (extraModules != null) {
            for (Map.Entry<String, List<StateTree.Leaf>> e : extraModules.entrySet()) {
                if (moduleLeaves.containsKey(e.getKey())) {
                    throw new IllegalArgumentException(
                            "duplicate verified floor fixture module " + e.getKey());
                }
                moduleLeaves.put(e.getKey(), e.getValue() == null ? List.of() : e.getValue());
            }
        }

        List<SnapshotFloor.ModuleEntry> floorModules = new ArrayList<>();
        List<FloorMembership.MembershipModule> membershipModules = new ArrayList<>();
        images = new LinkedHashMap<>();
        for (Map.Entry<String, List<StateTree.Leaf>> e : moduleLeaves.entrySet()) {
            String moduleName = e.getKey();
            String namespace = StateSnapshotBuilder.namespaceForModule(moduleName);
            List<StateTree.Leaf> sorted = new ArrayList<>(e.getValue());
            sorted.sort((a, b) -> StateCodec.compareUnsigned(
                    StateTree.keyHash(namespace, a.keyMaterial()),
                    StateTree.keyHash(namespace, b.keyMaterial())));
            byte[] moduleRoot = StateTree.root(namespace, sorted);
            List<FloorMembershipImage.ImageLeaf> imageLeaves = new ArrayList<>();
            List<byte[]> keyHashes = new ArrayList<>();
            for (StateTree.Leaf leaf : sorted) {
                imageLeaves.add(new FloorMembershipImage.ImageLeaf(leaf.keyMaterial(),
                        StateTree.valueHash(leaf.valueBytes())));
                keyHashes.add(StateTree.keyHash(namespace, leaf.keyMaterial()));
            }
            FloorMembershipImage image = new FloorMembershipImage(moduleRoot, imageLeaves);
            byte[] keySetDigest = net.bigtai.state.SnapshotRecords.keySetDigest(moduleName,
                    imageLeaves.size(), keyHashes);
            byte[] manifestRoot = snapshotSource ? hash(90) : new byte[32];
            floorModules.add(new SnapshotFloor.ModuleEntry(moduleName, 1L, moduleRoot,
                    manifestRoot, imageLeaves.size(), snapshotSource ? 1L : 0L));
            membershipModules.add(new FloorMembership.MembershipModule(moduleName, moduleRoot,
                    imageLeaves.size(), FloorMembershipImage.encodedSize(image.leaves),
                    keySetDigest));
            images.put(moduleName, image);
        }
        byte[] stateRoot = net.bigtai.state.SnapshotRecords.stateRoot(floorModules);
        floor = new SnapshotFloor(CoverageManifest.SCHEMA_VERSION,
                params.getSnapshotRuleVersion(), params.consensusDigest(), eraId,
                params.getChainId(), resolveGenesisHash(), checkpoint.getBytes(), cl, slot,
                epoch, stateRoot, snapshotId, snapshotCommitment, coverageDigest, floorModules,
                anchorCl, headerChainDigest, floorSource, SnapshotFloor.FLAG_VERIFIED);
        membership = new FloorMembership(stateRoot, coverageDigest, cl, membershipModules);
        anchor = new HeaderChainAnchor(cl, checkpoint.getBytes(), anchorCl, headerChainDigest);
        terminator = new FloorTerminator(
                new FloorTerminator.Header(checkpoint.getBytes(), cl, epoch, slot,
                        highestFinalized, true),
                beacons, confirmed, events,
                new FloorTerminator.DigestRow(stateRoot, snapshotId, snapshotCommitment,
                        coverageDigest));
        evidence = new SnapshotFloorVerifier.LookbackEvidence(finalityEntry, floorTerm,
                checkpointCkpt, checkpointJust, finalizedCkpt, finalizedJust, hdrchainEntry);
    }

    private byte[] resolveGenesisHash() {
        try {
            return net.bigtai.core.UtilGeneseBlock.createGenesis(params).getHash().getBytes();
        } catch (Exception e) {
            return hash(99);
        }
    }

    public static byte[] hash(int seed) {
        byte[] out = new byte[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = (byte) (seed * 31 + i + 1);
        }
        return out;
    }

    /** Seeds the node-local floor, terminator and evidence records into {@link #pos}. */
    public VerifiedFloorFixture seed() {
        byte[] genesis = floor.genesisHash.clone();
        rewards.putIfAbsent(0L, new TXReward(Sha256Hash.wrap(genesis), true, false, null, null,
                0L));
        pos.put(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_KEY, floor.encode());
        pos.put(SnapfloorState.SERVICE + "/" + SnapfloorState.MEMBERSHIP_KEY,
                membership.encode());
        for (Map.Entry<String, FloorMembershipImage> e : images.entrySet()) {
            pos.put(SnapfloorState.SERVICE + "/" + SnapfloorState.membershipImageKey(e.getKey()),
                    e.getValue().encode());
        }
        pos.put(SnapfloorState.SERVICE + "/"
                + HeaderChainAnchor.stateKey(anchor.anchorChainlength), anchor.encode());
        pos.put(SnapfloorCoreJournal.ANCCKPT_SERVICE + "/" + terminator.floorKey(),
                terminator.toBytes());
        completion = new SnapshotImportCoordinator.Completion(floor, membership, images, anchor,
                terminator, terminator.header.highestFinalizedEpoch, true, null, evidence, null);
        try {
            pos.put(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_EVIDENCE_KEY,
                    SnapshotCompletionRecord.encode(completion));
        } catch (Exception e) {
            throw new IllegalStateException("fixture evidence encoding failed", e);
        }
        return this;
    }

    /**
     * Builds the node-local {@code pos_state} records for an arbitrary
     * assembled verified floor bundle, so tests with their own bundle fixture
     * can present it to {@link VerifiedFloorBaseline} without duplicating the
     * record layout.
     */
    public static Map<String, byte[]> posRecordsFor(SnapshotFloorAssembler.Bundle bundle)
            throws Exception {
        if (bundle == null || bundle.floor() == null) {
            throw new IllegalArgumentException("assembled floor bundle is required");
        }
        Map<String, byte[]> pos = new LinkedHashMap<>();
        pos.put(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_KEY,
                bundle.floor().encode());
        pos.put(SnapfloorState.SERVICE + "/" + SnapfloorState.MEMBERSHIP_KEY,
                bundle.membership().encode());
        for (Map.Entry<String, FloorMembershipImage> e : bundle.membershipImages().entrySet()) {
            pos.put(SnapfloorState.SERVICE + "/"
                    + SnapfloorState.membershipImageKey(e.getKey()), e.getValue().encode());
        }
        pos.put(SnapfloorState.SERVICE + "/"
                        + HeaderChainAnchor.stateKey(bundle.anchor().anchorChainlength),
                bundle.anchor().encode());
        pos.put(SnapfloorCoreJournal.ANCCKPT_SERVICE + "/"
                + bundle.terminator().floorKey(), bundle.terminator().toBytes());
        pos.put(SnapfloorState.SERVICE + "/" + SnapfloorState.FLOOR_EVIDENCE_KEY,
                SnapshotCompletionRecord.encode(bundle.completion()));
        return pos;
    }

    /** Map-backed mock store over the seeded records and rewards. */
    public BlockStoreInterface store() {
        if (store != null) {
            return store;
        }
        BlockStoreInterface mock = mock(BlockStoreInterface.class,
                org.mockito.Mockito.withSettings()
                        .extraInterfaces(SnapshotStateRowSource.class));
        try {
        when(mock.getParams()).thenReturn(params);
        when(mock.getPosState(anyString(), anyString())).thenAnswer(inv ->
                copy(pos.get(inv.getArgument(0) + "/" + inv.getArgument(1))));
        when(mock.getPosStateByServicePrefix(anyString(), anyString())).thenAnswer(inv ->
                byPrefix((String) inv.getArgument(0), (String) inv.getArgument(1)));
        when(mock.getPosStateKeysByServicePrefix(anyString(), anyString())).thenAnswer(inv ->
                byPrefix((String) inv.getArgument(0), (String) inv.getArgument(1)).keySet());
        when(mock.getRewardConfirmedAtHeight(any(Long.class))).thenAnswer(inv ->
                rewards.get((Long) inv.getArgument(0)));
        when(mock.getMaxConfirmedReward()).thenAnswer(inv -> {
            TXReward best = null;
            for (TXReward r : rewards.values()) {
                if (best == null || r.getChainLength() > best.getChainLength()) {
                    best = r;
                }
            }
            return best;
        });
        when(mock.getRewardPrevBlockHash(any(Sha256Hash.class))).thenAnswer(inv ->
                rewardPrev.get((Sha256Hash) inv.getArgument(0)));
        when(mock.getRewardChainLength(any(Sha256Hash.class))).thenAnswer(inv ->
                rewardChainlength.getOrDefault((Sha256Hash) inv.getArgument(0), -1L));
        when(mock.snapshotExpectedEraId()).thenAnswer(inv -> snapshotExpectedEraId);
        when(((SnapshotStateRowSource) mock).readTable(anyString(),
                any(SnapshotStateRowSource.RowFilter.class))).thenAnswer(inv -> {
                    String table = inv.getArgument(0);
                    SnapshotStateRowSource.RowFilter filter = inv.getArgument(1);
                    return tokenTable(table, filter);
                });
        org.mockito.Mockito.doAnswer(inv -> {
            writes++;
            return null;
        }).when(mock).savePosState(anyString(), anyString(), any(byte[].class));
        org.mockito.Mockito.doAnswer(inv -> {
            writes++;
            return null;
        }).when(mock).deletePosState(anyString(), anyString());
        } catch (Exception e) {
            throw new IllegalStateException("fixture store wiring failed", e);
        }
        store = mock;
        return store;
    }

    private SnapshotStateRowSource.TableSnapshot tokenTable(String table,
            SnapshotStateRowSource.RowFilter filter) {
        if (!"tokens".equals(table)) {
            return SnapshotStateRowSource.TableSnapshot.absent(table);
        }
        List<SnapshotStateRowSource.Row> rows = new ArrayList<>();
        java.util.Set<Sha256Hash> wanted = filter == null ? null : filter.ownerHashes;
        for (Map.Entry<Sha256Hash, List<Object>> e : tokenRows.entrySet()) {
            if (wanted != null && !wanted.contains(e.getKey())) {
                continue;
            }
            rows.add(new SnapshotStateRowSource.Row(List.of((Object) e.getKey().getBytes()),
                    e.getValue()));
        }
        return new SnapshotStateRowSource.TableSnapshot(table, true, TOKEN_KEY_COLUMNS,
                TOKEN_INCLUDED_COLUMNS, rows);
    }

    /** Seeds reward-chain ancestry records used by the missed-slot witness proof. */
    public VerifiedFloorFixture seedRewardChain(Sha256Hash tip, long tipChainlength,
            Sha256Hash floorPrev) {
        rewards.put(tipChainlength, new TXReward(tip, true, false, null, null, tipChainlength));
        rewardChainlength.put(tip, tipChainlength);
        if (floorPrev != null) {
            rewardPrev.put(tip, floorPrev);
        }
        rewardChainlength.put(checkpoint, cl);
        return this;
    }

    public Map<String, byte[]> byPrefix(String service, String prefix) {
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

    /** Array equality helper for tests. */
    public static boolean sameBytes(byte[] a, byte[] b) {
        return Arrays.equals(a, b);
    }
}
