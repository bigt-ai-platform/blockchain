package net.bigtai.server.service;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import net.bigtai.params.NetworkParameters;
import net.bigtai.state.CoverageManifest;

/**
 * Opt-in settings for the chain-agnostic snapshot runtime wiring.
 *
 * <p>Defaults are deliberately conservative: startup snapshot recovery and
 * local floor advancement do nothing unless an operator/config enables them.
 * Existing Spring contexts and chains that never configure snapshot sync keep
 * their previous behaviour.</p>
 */
@Component
@ConfigurationProperties(prefix = "snapshot")
public class SnapshotRuntimeSettings {

    /**
     * Enable the snapshot runtime: startup bootstrap/recovery, serving source
     * rebuild from a persisted floor, and registration of a computed serving
     * source after an opt-in local floor advance. Default false; nothing in
     * this runtime advertises or serves a snapshot unless enabled.
     */
    private boolean enabled = false;

    /**
     * Run import-journal recovery, floor refresh and the persisted-floor
     * serving source rebuild during startup once the bootstrap is enabled.
     * Kept separate so a node can wire serving without touching the store on
     * boot if desired; when false the startup rebuild is also skipped.
     */
    private boolean recoverOnStartup = true;

    /**
     * Enable the opt-in local-floor advancement hook at epoch boundaries. This
     * only commits the local floor; publishing/registering the computed serving
     * source additionally requires {@link #isEnabled()} (default false).
     */
    private boolean localFloorAdvanceEnabled = false;

    /**
     * Configured snapshot chain metadata. Defaults reproduce the protocol
     * baseline (era 0, the compiled coverage schema and the chain-parameter
     * snapshot rule version); a non-default chain sets the same values its
     * snapshot sync configuration uses so bootstrap/recovery expectations and
     * local floors agree on one identity.
     */
    private long eraId = 0L;
    /**
     * {@code < 0} uses the compiled {@code defaultCoverage().schemaVersion()};
     * any explicit value must equal it (unsupported overrides fail fast).
     */
    private int schemaVersion = -1;
    /**
     * {@code < 0} uses {@code NetworkParameters.getSnapshotRuleVersion()};
     * any explicit value must equal it (unsupported overrides fail fast).
     */
    private int ruleVersion = -1;

    /**
     * Operator-supplied serving credentials: a signed {@code
     * ModuleSelectionManifest} and a snapshot QC signed by the validated
     * checkpoint validators. Provided out of band as files (or inline base64
     * for explicit wiring). The module-set authority private key never lives
     * in node configuration; only the operator produces these artifacts.
     * Defaults are empty, i.e. credentials are absent and local-floor serving
     * keeps its previous opt-in behaviour (source published without a
     * manifest/QC).
     */
    private Serving serving = new Serving();

    public Serving getServing() {
        return serving;
    }

    public void setServing(Serving serving) {
        this.serving = serving == null ? new Serving() : serving;
    }

    /** Operator-provided serving credential paths/sources (no private keys). */
    public static class Serving {
        /** Path to the signed canonical {@code ModuleSelectionManifest} bytes. */
        private String manifestPath;
        /** Path to the canonical snapshot QC bytes. */
        private String qcPath;
        /**
         * Optional path to a canonical persisted {@code TrustAnchorCodec.TrustAnchor}
         * bytes file. When set, QC verification uses the anchor's pinned validator
         * set (and requires {@code C == A} with the computed snapshot body) instead
         * of the validator set computed for the snapshot. Trust-anchor files contain
         * public data only; private keys never belong in node configuration.
         */
        private String trustAnchorPath;
        /** Optional inline base64 canonical trust anchor bytes (explicit wiring). */
        private String trustAnchorBase64;
        /** Optional inline base64 signed manifest bytes (explicit wiring). */
        private String manifestBase64;
        /** Optional inline base64 snapshot QC bytes (explicit wiring). */
        private String qcBase64;

        public String getManifestPath() {
            return manifestPath;
        }

        public void setManifestPath(String manifestPath) {
            this.manifestPath = manifestPath;
        }

        public String getQcPath() {
            return qcPath;
        }

        public void setQcPath(String qcPath) {
            this.qcPath = qcPath;
        }

        public String getTrustAnchorPath() {
            return trustAnchorPath;
        }

        public void setTrustAnchorPath(String trustAnchorPath) {
            this.trustAnchorPath = trustAnchorPath;
        }

        public String getTrustAnchorBase64() {
            return trustAnchorBase64;
        }

        public void setTrustAnchorBase64(String trustAnchorBase64) {
            this.trustAnchorBase64 = trustAnchorBase64;
        }

        public String getManifestBase64() {
            return manifestBase64;
        }

        public void setManifestBase64(String manifestBase64) {
            this.manifestBase64 = manifestBase64;
        }

        public String getQcBase64() {
            return qcBase64;
        }

        public void setQcBase64(String qcBase64) {
            this.qcBase64 = qcBase64;
        }

        /** True when any credential source has been configured. */
        public boolean isConfigured() {
            return hasText(manifestPath) || hasText(qcPath)
                    || hasText(manifestBase64) || hasText(qcBase64)
                    || hasText(trustAnchorPath) || hasText(trustAnchorBase64);
        }

        @Override
        public String toString() {
            return "Serving [manifestPath=" + manifestPath + ", qcPath=" + qcPath
                    + ", trustAnchorPath=" + trustAnchorPath
                    + ", manifestInline=" + hasText(manifestBase64)
                    + ", qcInline=" + hasText(qcBase64)
                    + ", trustAnchorInline=" + hasText(trustAnchorBase64) + "]";
        }

        private static boolean hasText(String value) {
            return value != null && !value.isBlank();
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isRecoverOnStartup() {
        return recoverOnStartup;
    }

    public void setRecoverOnStartup(boolean recoverOnStartup) {
        this.recoverOnStartup = recoverOnStartup;
    }

    public boolean isLocalFloorAdvanceEnabled() {
        return localFloorAdvanceEnabled;
    }

    public void setLocalFloorAdvanceEnabled(boolean localFloorAdvanceEnabled) {
        this.localFloorAdvanceEnabled = localFloorAdvanceEnabled;
    }

    public long getEraId() {
        return eraId;
    }

    public void setEraId(long eraId) {
        if (eraId < 0L) {
            throw new IllegalArgumentException("eraId must be >= 0");
        }
        this.eraId = eraId;
    }

    public int getSchemaVersion() {
        return schemaVersion;
    }

    public void setSchemaVersion(int schemaVersion) {
        this.schemaVersion = schemaVersion;
    }

    public int getRuleVersion() {
        return ruleVersion;
    }

    public void setRuleVersion(int ruleVersion) {
        this.ruleVersion = ruleVersion;
    }

    /**
     * Rejects an explicit protocol-version override that this runtime cannot
     * produce or verify. The coverage schema version is fixed by the compiled
     * {@link CoverageManifest}, and the snapshot rule version is committed in
     * {@link NetworkParameters#consensusDigest()}; a configured value that
     * disagrees with either cannot match a floor, a snapshot body or the
     * snapshot serving credentials. Defaults ({@code < 0}) and values equal to
     * the compiled/parameter value are accepted.
     */
    public void validateSupportedProtocolVersions(NetworkParameters params) {
        if (schemaVersion >= 0 && schemaVersion != CoverageManifest.SCHEMA_VERSION) {
            throw new IllegalArgumentException("snapshot.schemaVersion " + schemaVersion
                    + " is not supported; the compiled coverage schemaVersion is "
                    + CoverageManifest.SCHEMA_VERSION);
        }
        if (ruleVersion >= 0) {
            if (params == null) {
                throw new IllegalArgumentException(
                        "snapshot.ruleVersion requires readable NetworkParameters");
            }
            if (ruleVersion != params.getSnapshotRuleVersion()) {
                throw new IllegalArgumentException("snapshot.ruleVersion " + ruleVersion
                        + " disagrees with NetworkParameters.snapshotRuleVersion "
                        + params.getSnapshotRuleVersion());
            }
        }
    }

    @Override
    public String toString() {
        return "SnapshotRuntimeSettings [enabled=" + enabled + ", recoverOnStartup="
                + recoverOnStartup + ", localFloorAdvanceEnabled=" + localFloorAdvanceEnabled
                + ", eraId=" + eraId + ", schemaVersion=" + schemaVersion
                + ", ruleVersion=" + ruleVersion
                + ", serving=" + serving + "]";
    }
}
