package net.bigtai.server.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.store.BlockStoreInterface;

/**
 * R10 startup policy for nodes that retain pruned/blanked or snapshot-imported
 * history.
 *
 * <p>{@link ConsensusHistoryPreflight} audits retained bodies only. A node
 * with a persisted history floor (or retained blanked bodies) must either
 * verify a canonical {@link ArchivePreflightReport} covering blocks below the
 * floor or record an explicit operator-approved downgrade. Both paths emit a
 * startup warning/metric; silence is never accepted. Missing artifacts are
 * explicit failures.</p>
 */
public final class ConsensusHistoryPreflightPolicy {

    private static final Logger log =
            LoggerFactory.getLogger(ConsensusHistoryPreflightPolicy.class);

    /** Existing property names; kept compatible with operator scripts/tests. */
    public static final String PRUNE_DOWNGRADE_PROPERTY =
            ConsensusHistoryPreflight.PRUNE_DOWNGRADE_PROPERTY;
    public static final String ARCHIVE_REPORT_PROPERTY =
            ConsensusHistoryPreflight.ARCHIVE_REPORT_PROPERTY;

    private static final AtomicLong PRUNE_DOWNGRADE_COUNT = new AtomicLong();
    private static final AtomicLong DOWNGRADE_ARTIFACT_COUNT = new AtomicLong();
    private static final AtomicLong ARCHIVE_REPORT_COUNT = new AtomicLong();
    private static final AtomicLong ARCHIVE_REJECTED_COUNT = new AtomicLong();
    private static final AtomicLong PRUNED_STARTUP_REFUSED_COUNT = new AtomicLong();

    private ConsensusHistoryPreflightPolicy() {
    }

    public enum Action {
        CLEAN,
        ARCHIVE_REPORT,
        OPERATOR_DOWNGRADE,
        REFUSE
    }

    public record Decision(Action action, String message, int skippedBodies,
            long floorChainlength) {
    }

    public static long pruneDowngradeCount() {
        return PRUNE_DOWNGRADE_COUNT.get();
    }

    public static long downgradeArtifactAcceptedCount() {
        return DOWNGRADE_ARTIFACT_COUNT.get();
    }

    public static long archiveReportAcceptedCount() {
        return ARCHIVE_REPORT_COUNT.get();
    }

    public static long archiveReportRejectedCount() {
        return ARCHIVE_REJECTED_COUNT.get();
    }

    public static long prunedStartupRefusedCount() {
        return PRUNED_STARTUP_REFUSED_COUNT.get();
    }

    /**
     * Applies the R10 decision. Called after the retained-body audit found no
     * offending block. A pruned/floor-limited node without a valid artifact or
     * explicit downgrade fails closed.
     */
    public static Decision evaluate(int skippedBodies, BlockStoreInterface store)
            throws BlockStoreException {
        int skipped = Math.max(0, skippedBodies);
        long floor = store == null ? PrunedHistoryContract.NO_FLOOR
                : PrunedHistoryContract.floorChainlength(store);
        if (skipped == 0 && floor <= PrunedHistoryContract.NO_FLOOR) {
            return new Decision(Action.CLEAN, "", skipped, floor);
        }

        String downgrade = System.getProperty(PRUNE_DOWNGRADE_PROPERTY, "").trim();
        if ("true".equalsIgnoreCase(downgrade)) {
            long count = PRUNE_DOWNGRADE_COUNT.incrementAndGet();
            String message = "CONSENSUS REPLAY PREFLIGHT PRUNED-BODY DOWNGRADE: "
                    + skipped + " stored block body(ies) are pruned/blanked and were NOT "
                    + "audited; history floor=" + floor + ". Startup is accepted only "
                    + "because operator-approved downgrade -D" + PRUNE_DOWNGRADE_PROPERTY
                    + "=true is set; downgradeCount=" + count
                    + ". Set -D" + ARCHIVE_REPORT_PROPERTY
                    + "=<path> with an archive preflight report to replace this downgrade.";
            log.warn(message);
            return new Decision(Action.OPERATOR_DOWNGRADE, message, skipped, floor);
        }

        String archiveReport = System.getProperty(ARCHIVE_REPORT_PROPERTY, "").trim();
        if (!archiveReport.isEmpty()) {
            return verifyArchiveArtifact(Path.of(archiveReport), skipped, floor, store);
        }

        long refused = PRUNED_STARTUP_REFUSED_COUNT.incrementAndGet();
        String message = skipped > 0
                ? "consensus replay preflight INCOMPLETE: " + skipped
                        + " stored block body(ies) are pruned/blanked and could not be audited. "
                        + "Refusing to start silently: provide an archive report "
                        + "(archive preflight report) with -D"
                        + ARCHIVE_REPORT_PROPERTY
                        + "=<path> covering blocks below the prune floor, "
                        + "or explicitly accept the reduced audit with -D"
                        + PRUNE_DOWNGRADE_PROPERTY + "=true after operator approval."
                : "consensus replay preflight INCOMPLETE: node history floor is " + floor
                        + " but no retained blanked bodies were available to audit. "
                        + "Refusing to start silently: provide an archive report "
                        + "(archive preflight report) with -D"
                        + ARCHIVE_REPORT_PROPERTY
                        + "=<path> covering blocks below the floor, "
                        + "or explicitly accept the reduced audit with -D"
                        + PRUNE_DOWNGRADE_PROPERTY + "=true after operator approval.";
        log.warn("{} (refusedCount={})", message, refused);
        throw new BlockStoreException(message);
    }

    private static Decision verifyArchiveArtifact(Path path, int skipped, long floor,
            BlockStoreInterface store) throws BlockStoreException {
        String text;
        try {
            if (!Files.isRegularFile(path) || Files.size(path) == 0) {
                ARCHIVE_REJECTED_COUNT.incrementAndGet();
                throw new BlockStoreException("consensus replay preflight archive report "
                        + path + " is missing, not a regular file or empty; " + skipped
                        + " pruned block body(ies) and floor " + floor
                        + " cannot be accepted");
            }
            text = Files.readString(path, StandardCharsets.UTF_8);
        } catch (BlockStoreException e) {
            throw e;
        } catch (IOException e) {
            ARCHIVE_REJECTED_COUNT.incrementAndGet();
            throw new BlockStoreException("consensus replay preflight cannot read archive "
                    + "report " + path + " for " + skipped
                    + " pruned block body(ies)", e);
        }

        if (!text.startsWith(ArchivePreflightReport.MAGIC)) {
            // Legacy operator text report accepted for compatibility; it is
            // explicitly flagged because it cannot be hash-bound to the floor.
            long count = ARCHIVE_REPORT_COUNT.incrementAndGet();
            log.warn("CONSENSUS REPLAY PREFLIGHT LEGACY ARCHIVE REPORT: {} is not a "
                    + "canonical {}-format artifact and cannot be hash-bound to floor {}; "
                    + "startup accepted with skippedBodies={} archiveCount={}. Regenerate "
                    + "the artifact with the archive preflight command.",
                    path, ArchivePreflightReport.MAGIC, floor, skipped, count);
            return new Decision(Action.ARCHIVE_REPORT,
                    "legacy archive report accepted", skipped, floor);
        }

        ArchivePreflightReport report;
        try {
            report = ArchivePreflightReport.decode(text);
            report.verifyForStartup(store);
        } catch (BlockStoreException | RuntimeException e) {
            ARCHIVE_REJECTED_COUNT.incrementAndGet();
            throw new BlockStoreException("consensus replay preflight archive report "
                    + path + " rejected: " + e.getMessage(), e);
        }

        if (ArchivePreflightReport.KIND_OPERATOR_DOWNGRADE.equals(report.kind())) {
            long count = DOWNGRADE_ARTIFACT_COUNT.incrementAndGet();
            String message = "CONSENSUS REPLAY PREFLIGHT OPERATOR DOWNGRADE ARTIFACT: "
                    + "{} covers {} below-floor block(s) at floor {} with {} unreadable "
                    + "body(ies); approvalReference={}; downgradeArtifactCount={}.";
            log.warn(message, path, report.coveredBlockCount(),
                    report.floorChainlength(), report.unreadableBodyCount(),
                    report.approvalReference(), count);
            return new Decision(Action.OPERATOR_DOWNGRADE,
                    "operator downgrade artifact accepted", skipped, floor);
        }

        long count = ARCHIVE_REPORT_COUNT.incrementAndGet();
        log.info("consensus replay preflight skipped {} pruned block body(ies); accepting "
                + "archive preflight report {} (covered={} floor={} archiveCount={})",
                skipped, path, report.coveredBlockCount(), report.floorChainlength(), count);
        return new Decision(Action.ARCHIVE_REPORT,
                "archive preflight report accepted", skipped, floor);
    }

    // ------------------------------------------------------------------
    // policy / command paths for writing and reading the artifact
    // ------------------------------------------------------------------

    /** Generate and write a canonical archive report from a full/archive store. */
    public static ArchivePreflightReport writeArchiveReport(BlockStoreInterface store,
            NetworkParameters params, Path destination) throws BlockStoreException {
        ArchivePreflightReport report = ArchivePreflightReport.generate(store, params);
        report.write(destination);
        return report;
    }

    /** Generate and write a canonical archive report for an explicit floor. */
    public static ArchivePreflightReport writeArchiveReport(BlockStoreInterface store,
            NetworkParameters params, long floorChainlength, Path destination)
            throws BlockStoreException {
        ArchivePreflightReport report =
                ArchivePreflightReport.generate(store, params, floorChainlength);
        report.write(destination);
        return report;
    }

    /** Write an explicit operator-approved downgrade artifact for a pruned node. */
    public static ArchivePreflightReport writeDowngradeArtifact(BlockStoreInterface store,
            NetworkParameters params, String approvalReference, Path destination)
            throws BlockStoreException {
        ArchivePreflightReport report =
                ArchivePreflightReport.generateDowngrade(store, params, approvalReference);
        report.write(destination);
        return report;
    }

    /** Read a canonical artifact (without applying startup policy). */
    public static ArchivePreflightReport readArchiveReport(Path path)
            throws BlockStoreException {
        return ArchivePreflightReport.read(path);
    }

    /** Read and verify an artifact against a store's current floor. */
    public static ArchivePreflightReport readAndVerifyArchiveReport(Path path,
            BlockStoreInterface store) throws BlockStoreException {
        ArchivePreflightReport report = ArchivePreflightReport.read(path);
        report.verifyForStartup(store);
        return report;
    }
}
