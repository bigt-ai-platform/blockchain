package net.bigtai.server.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import net.bigtai.crypto.pq.BcPQSignatureProvider;
import net.bigtai.crypto.pq.PQSignatureProvider;
import net.bigtai.params.NetworkParameters;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.ModuleSelectionManifest;
import net.bigtai.state.SnapshotBody;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotVoteCodec;
import net.bigtai.state.ValidatorModule;
import net.bigtai.store.SnapshotComputation;

/**
 * Loads and validates operator-supplied (out-of-band) serving credentials: a
 * signed {@code ModuleSelectionManifest} and a snapshot QC for a locally
 * computed snapshot.
 *
 * <p>R22/A.13: the module-set authority private key is held out of band by the
 * operator and never appears in node configuration. A node only receives the
 * signed manifest bytes and the validator-signed QC bytes (from files or
 * explicit inline base64) and verifies them against the genesis-pinned
 * {@link NetworkParameters#getModuleSetAuthorityPubkey()} and the validator
 * set computed for the snapshot (or an explicitly configured anchor validator
 * set).</p>
 *
 * <p>Fail-closed: any missing/unreadable/corrupt/mismatched credential yields
 * {@link Status#REFUSED} and callers must not publish or advertise a serving
 * source. When nothing is configured, {@link Status#ABSENT} preserves the
 * existing opt-in behaviour (source without manifest/QC).</p>
 */
@Component
public class SnapshotServingCredentials {

    private static final Logger log = LoggerFactory.getLogger(SnapshotServingCredentials.class);

    public enum Status {
        /** No credential source is configured (preserve existing behaviour). */
        ABSENT,
        /** Credentials were loaded and fully validated for the computed result. */
        VALID,
        /** Credentials were configured but refused; never attach these bytes. */
        REFUSED
    }

    /** Immutable validation outcome; byte arrays are cloned on access. */
    public record Resolution(Status status, byte[] manifestBytes, byte[] qcBytes, String reason) {
        public Resolution {
            manifestBytes = manifestBytes == null ? null : manifestBytes.clone();
            qcBytes = qcBytes == null ? null : qcBytes.clone();
        }

        public static Resolution absent(String reason) {
            return new Resolution(Status.ABSENT, null, null, reason);
        }

        public static Resolution valid(byte[] manifestBytes, byte[] qcBytes, String reason) {
            return new Resolution(Status.VALID, manifestBytes, qcBytes, reason);
        }

        public static Resolution refused(String reason) {
            return new Resolution(Status.REFUSED, null, null, reason);
        }

        public boolean valid() {
            return status == Status.VALID;
        }

        public boolean configured() {
            return status != Status.ABSENT;
        }

        public byte[] manifestBytes() {
            return manifestBytes == null ? null : manifestBytes.clone();
        }

        public byte[] qcBytes() {
            return qcBytes == null ? null : qcBytes.clone();
        }
    }

    @Autowired(required = false)
    private SnapshotRuntimeSettings settings;

    @Autowired(required = false)
    private NetworkParameters networkParameters;

    private volatile PQSignatureProvider provider = new BcPQSignatureProvider();
    private volatile List<ValidatorModule.Entry> validatorSetOverride;

    /** Explicit wiring seam for tests and non-Spring callers. */
    public void configure(SnapshotRuntimeSettings settings, NetworkParameters networkParameters) {
        configure(settings, networkParameters, new BcPQSignatureProvider());
    }

    /** Explicit wiring seam with an explicit PQ provider. */
    public void configure(SnapshotRuntimeSettings settings, NetworkParameters networkParameters,
            PQSignatureProvider provider) {
        this.settings = settings;
        this.networkParameters = networkParameters;
        this.provider = provider == null ? new BcPQSignatureProvider() : provider;
    }

    /**
     * Optional explicit anchor validator set seam. When unset the validator
     * set computed for the snapshot ({@link SnapshotComputation.Result#validator()})
     * is used; either way it must be sorted and match the body validator module.
     */
    public void configureValidatorSet(List<ValidatorModule.Entry> sortedValidatorSet) {
        this.validatorSetOverride = sortedValidatorSet == null
                ? null : List.copyOf(sortedValidatorSet);
    }

    /** True when any operator credential source is configured. */
    public boolean isConfigured() {
        SnapshotRuntimeSettings current = settings;
        return current != null && current.getServing() != null
                && current.getServing().isConfigured();
    }

    /**
     * Loads and validates the configured credentials for the computed result.
     * Never throws for credential/file problems; returns {@link Status#REFUSED}
     * with a clear reason so callers fail closed.
     */
    public Resolution resolve(SnapshotComputation.Result result) {
        SnapshotRuntimeSettings current = settings;
        if (current == null || current.getServing() == null
                || !current.getServing().isConfigured()) {
            return Resolution.absent("snapshot serving credentials not configured");
        }
        try {
            NetworkParameters params = networkParameters;
            if (params == null) {
                throw new Refusal("NetworkParameters unavailable for credential validation");
            }
            if (!params.isModuleSetAuthorityPubkeyConfigured()) {
                throw new Refusal("moduleSetAuthorityPubkey is not genesis-pinned");
            }
            if (result == null || result.body() == null || result.body().body() == null) {
                throw new Refusal("computed snapshot result unavailable for credential validation");
            }
            SnapshotBody.Body body = result.body().body();
            SnapshotRuntimeSettings.Serving serving = current.getServing();
            byte[] manifestBytes = loadBytes(serving.getManifestBase64(),
                    serving.getManifestPath(), SnapshotConstants.MAX_MODULE_SELECTION_BYTES,
                    "signed module selection manifest");
            byte[] qcBytes = loadBytes(serving.getQcBase64(), serving.getQcPath(),
                    SnapshotConstants.MAX_QC_BYTES, "snapshot QC");
            validateManifest(result, params, body, manifestBytes);
            validateQc(result, body, qcBytes);
            log.info("snapshot serving credentials validated for checkpoint {} (cl {}, manifest"
                            + " {} bytes, QC {} bytes)", body.checkpointHash(),
                    body.checkpointChainlength(), manifestBytes.length, qcBytes.length);
            return Resolution.valid(manifestBytes, qcBytes,
                    "operator-signed serving credentials validated");
        } catch (Refusal e) {
            log.warn("snapshot serving credentials refused: {}", e.getMessage());
            return Resolution.refused(e.getMessage());
        } catch (RuntimeException e) {
            log.warn("snapshot serving credentials refused: {}", e.toString());
            return Resolution.refused("credential validation failed: " + e.getMessage());
        }
    }

    private byte[] loadBytes(String inlineBase64, String path, long cap, String what) {
        boolean hasInline = inlineBase64 != null && !inlineBase64.isBlank();
        boolean hasPath = path != null && !path.isBlank();
        if (!hasInline && !hasPath) {
            throw new Refusal(what + " is not configured");
        }
        if (hasInline && hasPath) {
            throw new Refusal(what + " has both inline base64 and a file path configured");
        }
        byte[] bytes;
        if (hasInline) {
            String compact = inlineBase64.replaceAll("\\s", "");
            long maxEncoded = ((cap + 2L) / 3L) * 4L + 4L;
            if (compact.length() > maxEncoded) {
                throw new Refusal(what + " exceeds cap " + cap + " bytes");
            }
            try {
                bytes = Base64.getDecoder().decode(compact);
            } catch (IllegalArgumentException e) {
                throw new Refusal(what + " inline base64 is malformed");
            }
        } else {
            Path file;
            try {
                file = Path.of(path);
            } catch (InvalidPathException e) {
                throw new Refusal(what + " path is invalid: " + path);
            }
            try {
                if (!Files.isRegularFile(file)) {
                    throw new Refusal(what + " file is missing or not a regular file: " + path);
                }
                long size = Files.size(file);
                if (size <= 0) {
                    throw new Refusal(what + " file is empty: " + path);
                }
                if (size > cap) {
                    throw new Refusal(what + " file exceeds cap " + cap + " bytes: " + path);
                }
                bytes = Files.readAllBytes(file);
            } catch (IOException | SecurityException e) {
                throw new Refusal(what + " file is unreadable: " + path + ": " + e.getMessage());
            }
        }
        if (bytes.length == 0) {
            throw new Refusal(what + " is empty");
        }
        if (bytes.length > cap) {
            throw new Refusal(what + " exceeds cap " + cap + " bytes");
        }
        return bytes;
    }

    private void validateManifest(SnapshotComputation.Result result, NetworkParameters params,
            SnapshotBody.Body body, byte[] manifestBytes) {
        ModuleSelectionManifest.Manifest manifest;
        try {
            manifest = ModuleSelectionManifest.Manifest.decode(manifestBytes);
        } catch (RuntimeException e) {
            throw new Refusal("malformed module selection manifest: " + e.getMessage());
        }
        if (!Arrays.equals(manifest.encode(), manifestBytes)) {
            throw new Refusal("module selection manifest bytes are not canonical");
        }
        if (!body.chainId().equals(params.getChainId())) {
            throw new Refusal("computed snapshot chainId disagrees with NetworkParameters");
        }
        if (body.ruleVersion() != params.getSnapshotRuleVersion()) {
            throw new Refusal("computed snapshot ruleVersion disagrees with NetworkParameters");
        }
        if (!Arrays.equals(body.parametersDigest(), params.consensusDigest())) {
            throw new Refusal("computed snapshot parametersDigest disagrees with NetworkParameters");
        }
        if (result.floorBundle() != null && result.floorBundle().floor() != null
                && result.floorBundle().floor().ruleVersion != body.ruleVersion()) {
            throw new Refusal("computed snapshot ruleVersion disagrees with the floor bundle");
        }
        try {
            ModuleSelectionManifest.verify(provider, manifest,
                    params.getModuleSetAuthorityPubkey(), body.chainId(), body.eraId(),
                    body.genesisHash(), body.parametersDigest());
        } catch (RuntimeException e) {
            throw new Refusal("signed module selection manifest refused: " + e.getMessage());
        }
        int expectedSchemaVersion =
                ModuleSelectionManifest.schemaVersion(manifest.moduleSetVersion());
        if (body.schemaVersion() != expectedSchemaVersion) {
            throw new Refusal("module selection manifest schemaVersion disagrees with the"
                    + " computed snapshot body");
        }
        Map<String, Integer> bodyModules = new TreeMap<>();
        for (Map.Entry<String, SnapshotBody.Module> e : body.modules().entrySet()) {
            bodyModules.put(e.getKey(), e.getValue().version());
        }
        if (!bodyModules.equals(manifest.moduleVersions())) {
            throw new Refusal("module selection manifest does not match the computed body"
                    + " modules/versions");
        }
        CoverageManifest coverage = result.coverage();
        if (coverage == null) {
            throw new Refusal("installed coverage manifest unavailable for the computed snapshot");
        }
        if (coverage.schemaVersion() != expectedSchemaVersion
                || coverage.moduleSetVersion() != manifest.moduleSetVersion()) {
            throw new Refusal("module selection manifest schemaVersion/moduleSetVersion disagrees"
                    + " with the installed coverage manifest");
        }
        if (!coverage.moduleVersions().equals(manifest.moduleVersions())) {
            throw new Refusal("module selection manifest does not match the installed module"
                    + " versions");
        }
    }

    private void validateQc(SnapshotComputation.Result result, SnapshotBody.Body body,
            byte[] qcBytes) {
        SnapshotVoteCodec.Qc qc;
        try {
            qc = SnapshotVoteCodec.Qc.decode(qcBytes);
        } catch (RuntimeException e) {
            throw new Refusal("malformed snapshot QC: " + e.getMessage());
        }
        if (!Arrays.equals(qc.encode(), qcBytes)) {
            throw new Refusal("snapshot QC bytes are not canonical");
        }
        List<ValidatorModule.Entry> validatorSet = resolveValidatorSet(result, body);
        byte[] bodyCommitment = body.snapshotCommitment();
        if (!Arrays.equals(qc.snapshotCommitment(), bodyCommitment)) {
            throw new Refusal("snapshot QC commitment disagrees with the computed body");
        }
        if (!Arrays.equals(qc.checkpointHash(), body.checkpointHash())
                || qc.checkpointChainlength() != body.checkpointChainlength()
                || qc.checkpointEpoch() != body.checkpointEpoch()) {
            throw new Refusal("snapshot QC checkpoint binding disagrees with the computed body");
        }
        boolean ok = SnapshotVoteCodec.verify(provider, qc, body.snapshotBodyHash(),
                validatorSet, body.checkpointHash(), body.checkpointChainlength(),
                body.checkpointEpoch());
        if (!ok) {
            throw new Refusal("snapshot QC failed verification against the computed validator set"
                    + " (validator-set root, signer bitmap, ML-DSA-87 signatures or strict"
                    + " supermajority)");
        }
    }

    private List<ValidatorModule.Entry> resolveValidatorSet(SnapshotComputation.Result result,
            SnapshotBody.Body body) {
        List<ValidatorModule.Entry> entries = validatorSetOverride;
        if (entries == null) {
            ValidatorModuleBuilder.Result validator = result.validator();
            if (validator == null || validator.entries().isEmpty()) {
                throw new Refusal("computed validator set unavailable for QC verification");
            }
            entries = validator.entries();
            try {
                ValidatorModule.requireSorted(entries);
            } catch (RuntimeException e) {
                throw new Refusal("computed validator set is not a valid sorted set: "
                        + e.getMessage());
            }
            if (!Arrays.equals(ValidatorModule.root(entries), validator.validatorRoot())) {
                throw new Refusal("computed validator set root does not match the computed result");
            }
        } else {
            try {
                ValidatorModule.requireSorted(entries);
            } catch (RuntimeException e) {
                throw new Refusal("configured anchor validator set is invalid: " + e.getMessage());
            }
        }
        SnapshotBody.Module validatorModule =
                body.modules().get(ValidatorModuleBuilder.MODULE_NAME);
        if (validatorModule != null
                && !Arrays.equals(validatorModule.root(), ValidatorModule.root(entries))) {
            throw new Refusal("validator set disagrees with the snapshot body's validator module"
                    + " root");
        }
        return entries;
    }

    private static final class Refusal extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Refusal(String message) {
            super(message);
        }
    }
}
