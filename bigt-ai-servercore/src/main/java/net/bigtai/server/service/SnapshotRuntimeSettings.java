package net.bigtai.server.service;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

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

    /** Enable the startup bootstrap that attaches the snapshot coordinator. */
    private boolean enabled = false;

    /**
     * Run import-journal recovery and floor refresh during startup once the
     * bootstrap is enabled. Kept separate so a node can wire serving without
     * touching the store on boot if desired.
     */
    private boolean recoverOnStartup = true;

    /** Enable the opt-in local-floor advancement hook at epoch boundaries. */
    private boolean localFloorAdvanceEnabled = false;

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

    @Override
    public String toString() {
        return "SnapshotRuntimeSettings [enabled=" + enabled + ", recoverOnStartup="
                + recoverOnStartup + ", localFloorAdvanceEnabled=" + localFloorAdvanceEnabled + "]";
    }
}
