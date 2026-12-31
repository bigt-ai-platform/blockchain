package net.bigtai.server.service;

import java.util.Arrays;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.PostgreSQLFullBlockStore;
import net.bigtai.store.PostgreSQLSnapshotStateRowSource;
import net.bigtai.store.SnapshotComputation;
import net.bigtai.store.SnapshotStateRowSource;
import net.bigtai.store.VerifiedFloorBaseline;

/**
 * Rebuilds a {@link SnapshotServingSource} from a persisted, verified
 * {@link SnapshotFloor} using the real store and state row source
 * (Phase 3c, R26/A.11, plan §5.1).
 *
 * <p>Servercore is chain-agnostic and cannot reconstruct a body from a floor
 * record alone, so the source is recomputed at the checkpoint recorded in the
 * floor through {@link SnapshotComputation} and the persisted floor's
 * {@code floorSource} (local {@code 0} or snapshot {@code 1}). The recomputed
 * floor bundle must reproduce the persisted floor record byte-for-byte before
 * a source is returned; any deferral, missing state or mismatch fails closed
 * with no store writes. Callers bind the returned source through
 * {@link SnapshotRuntimeService#onFloorIndexed}, which performs the final
 * persisted-floor/journal validation.</p>
 *
 * <p>Every dependency is optional/injectable so the component never prevents
 * startup: a missing {@link NetworkParameters} or unsupported store yields a
 * failure that the bootstrap logs and treats as serving unavailable. The
 * {@link RowSourceFactory} and {@link Computation} seams exist for focused
 * tests without PostgreSQL.</p>
 */
@Component
public class SnapshotServingSourceRebuilder {

    private static final Logger log = LoggerFactory.getLogger(SnapshotServingSourceRebuilder.class);

    /** Opens the live state row source for one store. */
    @FunctionalInterface
    public interface RowSourceFactory {
        SnapshotStateRowSource open(BlockStoreInterface store) throws Exception;
    }

    /** Computation seam (defaults to {@link SnapshotComputation#compute}). */
    @FunctionalInterface
    public interface Computation {
        SnapshotComputation.Result compute(BlockStoreInterface store,
                SnapshotStateRowSource rowSource, NetworkParameters params,
                Sha256Hash checkpoint, long eraId, byte[] genesisHash, int floorSource)
                throws Exception;
    }

    @Autowired(required = false)
    private NetworkParameters networkParameters;

    @Autowired(required = false)
    private SnapshotServingCredentials servingCredentials;

    private volatile RowSourceFactory rowSourceFactory;
    private volatile Computation computation;

    /** Explicit wiring for tests/modules; null entries restore defaults. */
    public void configure(NetworkParameters networkParameters,
            RowSourceFactory rowSourceFactory, Computation computation) {
        configure(networkParameters, rowSourceFactory, computation, null);
    }

    /** Explicit wiring including the operator-signed serving credentials seam. */
    public void configure(NetworkParameters networkParameters,
            RowSourceFactory rowSourceFactory, Computation computation,
            SnapshotServingCredentials servingCredentials) {
        this.networkParameters = networkParameters;
        this.rowSourceFactory = rowSourceFactory;
        this.computation = computation;
        this.servingCredentials = servingCredentials;
    }

    /**
     * Rebuilds the serving source for a persisted verified floor, or returns
     * {@code null} when no floor is supplied or the floor is not verified.
     *
     * @throws Exception when the floor cannot be reproduced from state; no
     *         store writes are performed on any path
     */
    public SnapshotServingSource rebuild(BlockStoreInterface store, SnapshotFloor floor)
            throws Exception {
        return rebuild(store, floor, 0L);
    }

    /**
     * Rebuilds the serving source for a persisted verified floor, validating
     * the floor baseline against the locally expected chain identity, genesis,
     * configured era and the current state before recomputing. A tampered,
     * stale or off-ancestry floor fails closed with no store writes.
     */
    public SnapshotServingSource rebuild(BlockStoreInterface store, SnapshotFloor floor,
            long expectedEraId) throws Exception {
        if (store == null || floor == null) {
            return null;
        }
        if ((floor.flags & SnapshotFloor.FLAG_VERIFIED) == 0) {
            log.debug("snapshot serving source rebuild skipped: floor is not verified");
            return null;
        }
        if (floor.floorSource != SnapshotFloor.FLOOR_SOURCE_LOCAL
                && floor.floorSource != SnapshotFloor.FLOOR_SOURCE_SNAPSHOT) {
            throw new BlockStoreException(
                    "snapshot serving source rebuild refused: unknown floorSource "
                            + floor.floorSource);
        }
        NetworkParameters params = this.networkParameters;
        if (params == null) {
            throw new BlockStoreException(
                    "snapshot serving source rebuild unavailable: NetworkParameters missing");
        }
        long slots = params.getSlotsPerEpoch();
        if (slots <= 0) {
            throw new BlockStoreException(
                    "snapshot serving source rebuild refused: slotsPerEpoch must be positive");
        }
        // The persisted floor is only trusted through the centralized
        // fail-closed baseline (chain identity, genesis, parameters, schema,
        // rule, configured era, membership images, anchor, terminator,
        // authenticated lookback evidence and completion evidence).
        VerifiedFloorBaseline baseline = VerifiedFloorBaseline.load(store, params,
                Sha256Hash.wrap(floor.checkpointHash), floor.checkpointChainlength,
                net.bigtai.state.SnapshotSelector.confirmedWindowStart(
                        floor.checkpointChainlength, slots),
                expectedEraId);
        if (baseline == null) {
            throw new BlockStoreException(
                    "snapshot serving source rebuild refused: persisted floor is missing");
        }
        SnapshotFloor verifiedFloor = baseline.floor;
        Sha256Hash checkpoint = Sha256Hash.wrap(verifiedFloor.checkpointHash);
        byte[] localGenesisHash = VerifiedFloorBaseline.resolveGenesisHash(store, params);
        if (localGenesisHash == null || localGenesisHash.length != 32) {
            throw new BlockStoreException(
                    "snapshot serving source rebuild refused: local genesis hash unavailable");
        }
        RowSourceFactory rowSourceFactory = this.rowSourceFactory;
        SnapshotStateRowSource rowSource = rowSourceFactory != null
                ? rowSourceFactory.open(store)
                : defaultRowSource(store);
        if (rowSource == null) {
            throw new BlockStoreException(
                    "snapshot serving source rebuild unavailable: no state row source for "
                            + store.getClass().getName());
        }
        SnapshotComputation.Result result;
        try {
            Computation compute = this.computation;
            if (compute == null) {
                compute = SnapshotComputation::compute;
            }
            result = compute.compute(store, rowSource, params, checkpoint, expectedEraId,
                    localGenesisHash.clone(), verifiedFloor.floorSource);
        } finally {
            try {
                rowSource.close();
            } catch (Exception ignore) {
                // best effort
            }
        }
        if (result == null || result.floorBundle() == null
                || result.floorBundle().floor() == null) {
            throw new BlockStoreException(
                    "snapshot serving source rebuild produced no floor bundle");
        }
        byte[] persisted = verifiedFloor.encode();
        byte[] recomputed = result.floorBundle().floor().encode();
        if (!Arrays.equals(persisted, recomputed)) {
            throw new BlockStoreException(
                    "snapshot serving source rebuild refused: recomputed floor does not match"
                            + " the persisted verified floor");
        }
        log.info("snapshot serving source rebuilt from persisted floor at checkpoint {} (cl {},"
                        + " floorSource={})", checkpoint, verifiedFloor.checkpointChainlength,
                verifiedFloor.floorSource);
        byte[] manifestBytes = null;
        byte[] qcBytes = null;
        SnapshotServingCredentials credentials = this.servingCredentials;
        if (credentials != null) {
            SnapshotServingCredentials.Resolution resolution = credentials.resolve(result);
            switch (resolution.status()) {
                case ABSENT -> log.info("snapshot serving credentials not configured; rebuilt"
                        + " source will carry no manifest/QC: {}", resolution.reason());
                case VALID -> {
                    manifestBytes = resolution.manifestBytes();
                    qcBytes = resolution.qcBytes();
                }
                case REFUSED -> throw new BlockStoreException(
                        "snapshot serving source rebuild refused: serving credentials rejected ("
                                + resolution.reason() + ")");
                default -> throw new BlockStoreException(
                        "snapshot serving source rebuild refused: unexpected credential status");
            }
        }
        return SnapshotServingSource.fromComputation(result, manifestBytes, qcBytes);
    }

    private static SnapshotStateRowSource defaultRowSource(BlockStoreInterface store) {
        if (store instanceof PostgreSQLFullBlockStore pg) {
            return new PostgreSQLSnapshotStateRowSource(pg);
        }
        return null;
    }
}
