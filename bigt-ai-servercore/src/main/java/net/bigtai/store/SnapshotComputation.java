package net.bigtai.store;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.AncestryFold;
import net.bigtai.server.service.BranchFacts;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.LookbackStateBuilder;
import net.bigtai.server.service.ValidatorModuleBuilder;
import net.bigtai.state.CoverageEntries;
import net.bigtai.state.CoverageEntry;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotFloorVerifier;
import net.bigtai.state.SnapshotRecords;
import net.bigtai.state.SnapshotRecords.FloorTerminator;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;

/**
 * Full state-at-C snapshot computation: runs the state collector, the A.9
 * lookback builder and the A.5 validator-module builder, assembles the FSS
 * body through {@link StateSnapshotBuilder} and derives the verified A.10
 * floor bundle through {@link SnapshotFloorAssembler}.
 *
 * <p>All sources are chain-derived; missing/unreadable state or a non-empty
 * collector deferral list raises {@link TransientCheckException} (R5 defer),
 * never a partial root.</p>
 */
public final class SnapshotComputation {

    private SnapshotComputation() {
    }

    /** Everything computed for one finalized checkpoint C. */
    public record Result(SnapshotStateCollector.Result collected,
            LookbackStateBuilder.Result lookback,
            ValidatorModuleBuilder.Result validator,
            Map<String, List<StateTree.Leaf>> moduleLeaves,
            StateSnapshotBuilder.Result body,
            CoverageManifest coverage,
            SnapshotFloorAssembler.Bundle floorBundle,
            byte[] headerChainDigest,
            long highestFinalizedEpoch,
            boolean finalityComplete) {
        public Result {
            moduleLeaves = Map.copyOf(new TreeMap<>(moduleLeaves));
            headerChainDigest = headerChainDigest.clone();
        }
    }

    /** Deferral exception alias so callers can distinguish snapshot defer. */
    public static final class SnapshotDeferredException extends TransientCheckException {
        public SnapshotDeferredException(String message) {
            super(message);
        }

        public SnapshotDeferredException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /**
     * Body/chunk builder seam. The default is
     * {@link SnapshotStateCollector#buildBody(SnapshotStateCollector.Result,
     * CoverageManifest, String, long, byte[], byte[], int)}; a cache may
     * supply an equivalent builder that reuses deterministic per-module SMT
     * roots and chunks for unchanged module leaf sets.
     */
    @FunctionalInterface
    public interface BodyBuilder {
        StateSnapshotBuilder.Result build(SnapshotStateCollector collector,
                SnapshotStateCollector.Result mergedResult, CoverageManifest coverage,
                String chainId, long eraId, byte[] genesisHash, byte[] parametersDigest,
                int ruleVersion);
    }

    /** Canonical coverage manifest with every A.8 module at version 1. */
    public static CoverageManifest defaultCoverage() {
        TreeMap<String, Integer> modules = new TreeMap<>();
        for (CoverageEntry e : CoverageEntries.allEntries()) {
            String module = e.module();
            if (module != null && !module.isEmpty() && !module.equals("core")
                    && e.kind() != CoverageEntry.KIND_PREFIX) {
                modules.put(module, 1);
            }
        }
        // The built-in modules always exist in a body (possibly empty roots
        // are not all materialised, but their version must be stable).
        for (String builtIn : List.of("core", "bridge", "token", "stake", "lookback", "validator")) {
            modules.putIfAbsent(builtIn, 1);
        }
        return CoverageManifest.baseline(modules);
    }

    /** Collects, builds the body and the verified floor bundle at C. */
    public static Result compute(BlockStoreInterface store, SnapshotStateRowSource rowSource,
            NetworkParameters params, Sha256Hash checkpoint, long eraId, byte[] genesisHash,
            int floorSource) throws BlockStoreException {
        return compute(store, rowSource, params, checkpoint, eraId, genesisHash, floorSource,
                -1L,
                (collector, merged, coverage, chainId, eId, gen, pd, rv) -> collector.buildBody(
                        merged, coverage, chainId, eId, gen, pd, rv));
    }

    /**
     * Same computation with an explicit canonical checkpoint epoch selected
     * from the finalized anchor. Negative values derive the historical
     * {@code chainlength / slotsPerEpoch} epoch.
     */
    public static Result compute(BlockStoreInterface store, SnapshotStateRowSource rowSource,
            NetworkParameters params, Sha256Hash checkpoint, long eraId, byte[] genesisHash,
            int floorSource, long logicalCheckpointEpoch) throws BlockStoreException {
        return compute(store, rowSource, params, checkpoint, eraId, genesisHash, floorSource,
                logicalCheckpointEpoch,
                (collector, merged, coverage, chainId, eId, gen, pd, rv) -> collector.buildBody(
                        merged, coverage, chainId, eId, gen, pd, rv));
    }

    /**
     * Same computation with a caller-supplied body builder. Only the
     * deterministic body/chunk assembly is delegated: collection, lookback,
     * validator modules, finality checks, floor assembly and all deferral
     * rules are identical to the default path.
     */
    public static Result compute(BlockStoreInterface store, SnapshotStateRowSource rowSource,
            NetworkParameters params, Sha256Hash checkpoint, long eraId, byte[] genesisHash,
            int floorSource, BodyBuilder bodyBuilder) throws BlockStoreException {
        return compute(store, rowSource, params, checkpoint, eraId, genesisHash, floorSource,
                -1L, bodyBuilder);
    }

    /**
     * Body-builder overload with an explicit canonical checkpoint epoch.
     */
    public static Result compute(BlockStoreInterface store, SnapshotStateRowSource rowSource,
            NetworkParameters params, Sha256Hash checkpoint, long eraId, byte[] genesisHash,
            int floorSource, long logicalCheckpointEpoch, BodyBuilder bodyBuilder)
            throws BlockStoreException {
        return compute(store, rowSource, params, checkpoint, eraId, genesisHash, floorSource,
                logicalCheckpointEpoch, null, bodyBuilder);
    }

    /**
     * Full computation overload carrying the reward-ancestry {@code witness}
     * that proves a missed-slot logical checkpoint epoch boundary. The witness
     * is verified by the collector, by the lookback builder's checkpoint-epoch
     * boundary and threaded through every consumer of the logical epoch.
     */
    public static Result compute(BlockStoreInterface store, SnapshotStateRowSource rowSource,
            NetworkParameters params, Sha256Hash checkpoint, long eraId, byte[] genesisHash,
            int floorSource, long logicalCheckpointEpoch,
            net.bigtai.state.SnapshotSelector.Witness witness, BodyBuilder bodyBuilder)
            throws BlockStoreException {
        if (store == null || rowSource == null || params == null || checkpoint == null
                || genesisHash == null || bodyBuilder == null) {
            throw new IllegalArgumentException("store, row source, params, checkpoint and genesis"
                    + " and body builder are required");
        }
        CoverageManifest coverage = defaultCoverage();
        // A.8 module selection follows the store's provisioned schema and domain: L0
        // and the L1 chains install different module table subsets, and collecting
        // with every manifest module selected would fail closed on a table the chain
        // never carries (see SnapshotStateCollector.provisionedModules).
        SnapshotStateCollector collector = new SnapshotStateCollector(store, rowSource, params,
                SnapshotStateCollector.provisionedModules(rowSource, store.getStoreDomain()),
                eraId);
        SnapshotStateCollector.Result collected = collector.collect(checkpoint,
                logicalCheckpointEpoch, witness);
        if (collected.hasDeferred()) {
            throw new SnapshotDeferredException("snapshot state collection deferred: "
                    + String.join("; ", collected.deferred()));
        }
        SnapshotStateCollector.CheckpointContext cp = collected.checkpoint();

        LookbackStateBuilder.Result lookback = LookbackStateBuilder.build(store, params, checkpoint,
                cp.chainlength(), cp.slot(), cp.epoch(), witness, eraId);
        ValidatorModuleBuilder.Result validator = ValidatorModuleBuilder.build(store, params,
                checkpoint, cp.chainlength(), cp.epoch(), witness);

        Map<String, List<StateTree.Leaf>> merged = new TreeMap<>();
        for (Map.Entry<String, List<StateTree.Leaf>> e : collected.moduleLeaves().entrySet()) {
            merged.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        merged.computeIfAbsent(LookbackStateBuilder.MODULE_NAME, k -> new ArrayList<>())
                .addAll(lookback.lookbackLeaves());
        List<StateTree.Leaf> validatorBucket = merged.computeIfAbsent(
                ValidatorModuleBuilder.MODULE_NAME, k -> new ArrayList<>());
        validatorBucket.addAll(validator.validatorLeaves());

        byte[] headerChainDigest = null;
        for (LookbackCodec.Entry entry : lookback.entries()) {
            if (entry instanceof LookbackCodec.HdrchainEntry hdr) {
                headerChainDigest = hdr.headerChainDigest.clone();
                break;
            }
        }
        if (headerChainDigest == null) {
            throw new SnapshotDeferredException("lookback module has no hdrchain entry at "
                    + checkpoint);
        }

        CasperService.AncestryFinality finality = CasperService.finalityOnAncestry(checkpoint,
                cp.chainlength(), store, cp.slotsPerEpoch(), cp.epoch(), eraId);
        if (!finality.complete || finality.highestFinalizedEpoch < 0) {
            throw new SnapshotDeferredException("finality is not a complete chain fact at "
                    + checkpoint);
        }
        AncestryFold fold = AncestryFold.walkFromVerifiedFloor(checkpoint, -1L, store, params, eraId);
        if (!fold.isComplete()) {
            throw new SnapshotDeferredException("ancestry fold is incomplete at " + checkpoint);
        }
        // R17/§5.2: the floor terminator carries exactly the R15-windowed
        // B|/C|/E| rows derived from canonical ancestry/brfact state, in a
        // deterministic order (never a tip guess and never HashMap order).
        long windowStart = Math.max(0L,
                cp.chainlength() - SnapshotConstants.wConfirmed(cp.slotsPerEpoch()));
        List<FloorTerminator.BeaconRow> beacons = new ArrayList<>();
        for (AncestryFold.Beacon b : fold.beacons()) {
            beacons.add(new FloorTerminator.BeaconRow(b.hash().getBytes(), b.chainlength(),
                    b.epoch(), b.epochStart()));
        }
        beacons = windowFloorBeacons(beacons, windowStart, cp.chainlength());
        Map<Sha256Hash, Sha256Hash> confirming = fold.confirmingBeacons();
        List<FloorTerminator.ConfirmedRow> confirmed = new ArrayList<>();
        for (Map.Entry<Sha256Hash, Long> e : fold.confirmedBlocks().entrySet()) {
            Sha256Hash cb = confirming.get(e.getKey());
            if (cb == null) {
                throw new SnapshotDeferredException("confirmed block " + e.getKey()
                        + " has no confirming beacon at " + checkpoint);
            }
            confirmed.add(new FloorTerminator.ConfirmedRow(e.getKey().getBytes(), e.getValue(),
                    cb.getBytes()));
        }
        confirmed = windowFloorConfirmed(confirmed, windowStart, cp.chainlength());
        List<FloorTerminator.EventRow> events = new ArrayList<>();
        for (BranchFacts.LifecycleFact f : fold.factEventsOrEmpty()) {
            events.add(new FloorTerminator.EventRow(f.position(), f.blockHash().getBytes(),
                    f.kind(), f.pubkey(), f.amount(), f.withdrawalCredentials(),
                    f.txHash() == null ? null : f.txHash().getBytes(), f.activation(),
                    f.evaluationEpoch(),
                    f.confirmingBeacon() == null ? null : f.confirmingBeacon().getBytes(),
                    f.bondOutputIndex(), f.applied()));
        }
        events = windowFloorEvents(events, windowStart, cp.chainlength());

        // The canonical R17 windowed terminator rows are carried in the
        // authenticated lookback module so a snapshot-imported node rebuilds
        // the same pre-floor fold prefix as a full node. The body/root is
        // built after adding this leaf.
        LookbackCodec.FloorTermEntry floorEntry =
                new LookbackCodec.FloorTermEntry(beacons, confirmed, events);
        merged.computeIfAbsent(LookbackStateBuilder.MODULE_NAME, k -> new ArrayList<>())
                .add(floorEntry.toLeaf());

        SnapshotStateCollector.Result mergedResult = new SnapshotStateCollector.Result(cp,
                merged, collected.rowCounts(), collected.deferred(), collected.missing());
        byte[] parametersDigest = params.consensusDigest();
        StateSnapshotBuilder.Result body = bodyBuilder.build(collector, mergedResult, coverage,
                params.getChainId(), eraId, genesisHash, parametersDigest,
                params.getSnapshotRuleVersion());

        SnapshotFloorAssembler.Inputs inputs = new SnapshotFloorAssembler.Inputs(
                coverage.schemaVersion(), params.getSnapshotRuleVersion(), parametersDigest,
                eraId, params.getChainId(), genesisHash, checkpoint.getBytes(), cp.chainlength(),
                cp.slot(), cp.epoch(), cp.slotsPerEpoch(), floorSource, headerChainDigest, merged,
                body, finality.highestFinalizedEpoch, finality.complete, beacons, confirmed,
                events, witness == null ? null : SnapshotFloorVerifier.BoundaryProof.witness(witness));
        SnapshotFloorAssembler.Bundle floorBundle = SnapshotFloorAssembler.assemble(inputs);
        return new Result(collected, lookback, validator, merged, body, coverage, floorBundle,
                headerChainDigest, finality.highestFinalizedEpoch, finality.complete);
    }

    /** Convenience: compute against the PostgreSQL core store connection. */
    public static Result compute(PostgreSQLFullBlockStore store, NetworkParameters params,
            Sha256Hash checkpoint, long eraId, byte[] genesisHash, int floorSource)
            throws BlockStoreException {
        return compute(store, new PostgreSQLSnapshotStateRowSource(store), params, checkpoint,
                eraId, genesisHash, floorSource);
    }

    /** Convenience with an explicit canonical checkpoint epoch. */
    public static Result compute(PostgreSQLFullBlockStore store, NetworkParameters params,
            Sha256Hash checkpoint, long eraId, byte[] genesisHash, int floorSource,
            long logicalCheckpointEpoch) throws BlockStoreException {
        return compute(store, new PostgreSQLSnapshotStateRowSource(store), params, checkpoint,
                eraId, genesisHash, floorSource, logicalCheckpointEpoch, null,
                (collector, merged, coverage, chainId, eId, gen, pd, rv) -> collector.buildBody(
                        merged, coverage, chainId, eId, gen, pd, rv));
    }

    /** Convenience with an explicit canonical checkpoint epoch and witness. */
    public static Result compute(PostgreSQLFullBlockStore store, NetworkParameters params,
            Sha256Hash checkpoint, long eraId, byte[] genesisHash, int floorSource,
            long logicalCheckpointEpoch, net.bigtai.state.SnapshotSelector.Witness witness)
            throws BlockStoreException {
        return compute(store, new PostgreSQLSnapshotStateRowSource(store), params, checkpoint,
                eraId, genesisHash, floorSource, logicalCheckpointEpoch, witness,
                (collector, merged, coverage, chainId, eId, gen, pd, rv) -> collector.buildBody(
                        merged, coverage, chainId, eId, gen, pd, rv));
    }

    /** Convenience with an explicit body/chunk builder seam. */
    public static Result compute(PostgreSQLFullBlockStore store, NetworkParameters params,
            Sha256Hash checkpoint, long eraId, byte[] genesisHash, int floorSource,
            BodyBuilder bodyBuilder) throws BlockStoreException {
        return compute(store, new PostgreSQLSnapshotStateRowSource(store), params, checkpoint,
                eraId, genesisHash, floorSource, bodyBuilder);
    }

    /** Convenience with an explicit body/chunk builder and canonical epoch. */
    public static Result compute(PostgreSQLFullBlockStore store, NetworkParameters params,
            Sha256Hash checkpoint, long eraId, byte[] genesisHash, int floorSource,
            long logicalCheckpointEpoch, BodyBuilder bodyBuilder) throws BlockStoreException {
        return compute(store, new PostgreSQLSnapshotStateRowSource(store), params, checkpoint,
                eraId, genesisHash, floorSource, logicalCheckpointEpoch, null, bodyBuilder);
    }

    /** Convenience with an explicit body/chunk builder, canonical epoch and witness. */
    public static Result compute(PostgreSQLFullBlockStore store, NetworkParameters params,
            Sha256Hash checkpoint, long eraId, byte[] genesisHash, int floorSource,
            long logicalCheckpointEpoch, net.bigtai.state.SnapshotSelector.Witness witness,
            BodyBuilder bodyBuilder) throws BlockStoreException {
        return compute(store, new PostgreSQLSnapshotStateRowSource(store), params, checkpoint,
                eraId, genesisHash, floorSource, logicalCheckpointEpoch, witness, bodyBuilder);
    }

    /** Builds a snapshot source floor (floorSource=1) or local floor (0). */
    public static int floorSource(boolean snapshot) {
        return snapshot ? SnapshotFloor.FLOOR_SOURCE_SNAPSHOT : SnapshotFloor.FLOOR_SOURCE_LOCAL;
    }

    /**
     * R17 window + deterministic order for {@code B|} terminator rows:
     * {@code windowStart <= chainlength <= checkpointChainlength}.
     */
    static List<FloorTerminator.BeaconRow> windowFloorBeacons(
            List<FloorTerminator.BeaconRow> rows, long windowStart, long checkpointChainlength) {
        List<FloorTerminator.BeaconRow> out = new ArrayList<>();
        if (rows != null) {
            for (FloorTerminator.BeaconRow row : rows) {
                if (row != null && row.chainlength >= windowStart
                        && row.chainlength <= checkpointChainlength) {
                    out.add(row);
                }
            }
        }
        out.sort(FloorTerminator.BEACON_ORDER);
        return out;
    }

    /**
     * R17 window + deterministic order for {@code C|} terminator rows:
     * {@code windowStart <= confirmingChainlength <= checkpointChainlength}.
     */
    static List<FloorTerminator.ConfirmedRow> windowFloorConfirmed(
            List<FloorTerminator.ConfirmedRow> rows, long windowStart,
            long checkpointChainlength) {
        List<FloorTerminator.ConfirmedRow> out = new ArrayList<>();
        if (rows != null) {
            for (FloorTerminator.ConfirmedRow row : rows) {
                if (row != null && row.confirmingChainlength >= windowStart
                        && row.confirmingChainlength <= checkpointChainlength) {
                    out.add(row);
                }
            }
        }
        out.sort(FloorTerminator.CONFIRMED_ORDER);
        return out;
    }

    /**
     * R17 window + deterministic order for {@code E|} terminator rows:
     * {@code windowStart <= position <= checkpointChainlength}.
     */
    static List<FloorTerminator.EventRow> windowFloorEvents(
            List<FloorTerminator.EventRow> rows, long windowStart, long checkpointChainlength) {
        List<FloorTerminator.EventRow> out = new ArrayList<>();
        if (rows != null) {
            for (FloorTerminator.EventRow row : rows) {
                if (row != null && row.position >= windowStart
                        && row.position <= checkpointChainlength) {
                    out.add(row);
                }
            }
        }
        out.sort(FloorTerminator.EVENT_ORDER);
        return out;
    }
}
