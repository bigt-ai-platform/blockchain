package net.bigtai.server.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.BlockStoreInterface;

/**
 * C4 (2026-12-22 consensus review): the replay preflight for the current
 * consensus rules.
 *
 * <p>
 * The canonical block parser and the consensus transaction-size ceiling are
 * applied from genesis. A chain that survived the L0/ORDER re-cut (for example
 * payment, contract/EVM or social) may still contain a historical block that
 * the new parser rejects (non-minimal VarInt, trailing framing) or a
 * transaction above {@link NetworkParameters#MAX_TX_BYTES}. Such a block is
 * valid under the old rules and Invalid under the new ones, so a new node
 * cannot sync and old/new nodes fork.
 *
 * <p>
 * This preflight re-parses every stored block body with the SAME
 * {@code makeBlock} path used on the wire and applies the SAME transaction size
 * rule. It is read-only and deterministic. A node whose stored history contains
 * an offending block refuses to start instead of silently rejecting its own
 * validated history. The only sound remediations are an explicitly approved
 * chain-scoped rule (with one coordinated image) or a fresh genesis.
 */
public final class ConsensusHistoryPreflight {

    private static final Logger log = LoggerFactory.getLogger(ConsensusHistoryPreflight.class);

    /** Explicit operator-approved downgrade for stores with pruned block bodies. */
    public static final String PRUNE_DOWNGRADE_PROPERTY = "bigtai.preflight.pruneDowngrade";
    /** Path to an archive preflight report covering the blocks below the prune floor. */
    public static final String ARCHIVE_REPORT_PROPERTY = "bigtai.preflight.archiveReport";
    private static final AtomicLong PRUNE_DOWNGRADE_COUNT = new AtomicLong();

    private ConsensusHistoryPreflight() {
    }

    /** One stored block that the current consensus rules reject on replay. */
    public record OffendingBlock(Sha256Hash hash, String reason) {
        @Override
        public String toString() {
            return hash + " (" + reason + ")";
        }
    }

    /** Result of an audit including how many pruned/blanked bodies were skipped. */
    public record AuditReport(List<OffendingBlock> offending, int skippedBodies) {
        public AuditReport {
            offending = offending == null ? List.of() : List.copyOf(offending);
        }
    }

    /** Number of startup runs accepted via the explicit prune downgrade. */
    public static long pruneDowngradeCount() {
        return PRUNE_DOWNGRADE_COUNT.get();
    }

    /**
     * Audits every stored block body in {@code store} against the current
     * parser and transaction size rule. Pruned block bodies are absent and
     * cannot be re-parsed; they are skipped because no bytes remain to replay.
     */
    public static List<OffendingBlock> audit(BlockStoreInterface store, NetworkParameters params)
            throws BlockStoreException {
        return auditReport(store, params).offending();
    }

    /**
     * Audits every stored block body and records pruned/blanked bodies that
     * could not be re-parsed. The caller must decide the R10 policy (archive
     * report or explicit downgrade); silence is not a clean audit.
     */
    public static AuditReport auditReport(BlockStoreInterface store, NetworkParameters params)
            throws BlockStoreException {
        if (store == null || params == null) {
            throw new BlockStoreException("replay preflight requires a store and network parameters");
        }
        List<Sha256Hash> hashes = store.getBlocksInChainlengthInterval(0L, Long.MAX_VALUE);
        List<OffendingBlock> offending = new ArrayList<>();
        if (hashes == null) {
            return new AuditReport(offending, 0);
        }
        int skippedBodies = 0;
        for (Sha256Hash hash : hashes) {
            if (hash == null) {
                continue;
            }
            byte[] raw;
            try {
                raw = store.getByte(hash);
            } catch (Exception e) {
                // An unreadable body is missing chain state, not a clean audit.
                throw new BlockStoreException("replay preflight cannot read block " + hash, e);
            }
            if (raw == null || raw.length == 0) {
                skippedBodies++;
                continue; // pruned body: no historical bytes remain to replay
            }
            Block parsed;
            try {
                parsed = params.getDefaultSerializer().makeBlock(raw);
            } catch (Exception e) {
                offending.add(new OffendingBlock(hash,
                        "current block parser rejects stored bytes: " + e.getMessage()));
                continue;
            }
            boolean feeScheduleFailure = false;
            if (params.isFeeScheduleActive()) {
                net.bigtai.core.FeeSchedule schedule = params.getFeeSchedule();
                if (raw.length > schedule.getMaxBlockBytes()) {
                    offending.add(new OffendingBlock(hash,
                            "block exceeds fee schedule maxBlockBytes: " + raw.length));
                    feeScheduleFailure = true;
                }
                long totalWeight = 0L;
                long totalPersistent = 0L;
                for (Transaction tx : parsed.getTransactions()) {
                    try {
                        net.bigtai.core.TransactionFeePolicy.Breakdown b =
                                net.bigtai.core.TransactionFeePolicy.analyze(tx, schedule);
                        totalWeight += b.weight();
                        totalPersistent += b.persistentPayloadBytes();
                    } catch (net.bigtai.core.TransactionFeePolicy.InvalidFeeTransaction e) {
                        offending.add(new OffendingBlock(hash, "fee policy rejects transaction: "
                                + e.getMessage()));
                        feeScheduleFailure = true;
                        break;
                    }
                }
                if (!feeScheduleFailure && totalPersistent > schedule.getMaxBlockPersistentBytes()) {
                    offending.add(new OffendingBlock(hash,
                            "block exceeds fee schedule maxBlockPersistentBytes: " + totalPersistent));
                    feeScheduleFailure = true;
                }
                if (!feeScheduleFailure && totalWeight > schedule.getMaxBlockWeight()) {
                    offending.add(new OffendingBlock(hash,
                            "block exceeds fee schedule maxBlockWeight: " + totalWeight));
                    feeScheduleFailure = true;
                }
            } else {
                for (Transaction tx : parsed.getTransactions()) {
                    if (ServiceBaseCheck.transactionTooLarge(tx)) {
                        offending.add(new OffendingBlock(hash,
                                "transaction exceeds MAX_TX_BYTES: " + tx.getMessageSize()));
                        break;
                    }
                }
            }
            long sigOps = 0;
            try {
                for (Transaction tx : parsed.getTransactions()) {
                    sigOps += tx.getSigOpCount();
                    if (sigOps > NetworkParameters.MAX_BLOCK_SIGOPS) {
                        offending.add(new OffendingBlock(hash,
                                "block exceeds MAX_BLOCK_SIGOPS: " + sigOps));
                        break;
                    }
                }
            } catch (Exception e) {
                // A malformed script cannot produce a sigop count; the consensus
                // validator rejects that block too, so report it as offending.
                offending.add(new OffendingBlock(hash,
                        "block sigop count is not derivable: " + e.getMessage()));
            }
            if (parsed.getBlockType() != null
                    && parsed.getOptimalEncodingMessageSize() > parsed.getBlockType().getMaxBlockSize()) {
                offending.add(new OffendingBlock(hash,
                        "block exceeds its type size ceiling: " + parsed.getOptimalEncodingMessageSize()));
            }
        }
        offending.sort(Comparator.comparing(o -> o.hash().toString()));
        return new AuditReport(offending, skippedBodies);
    }

    /**
     * Refuses startup when the stored history contains a block that replay
     * under the current consensus rules rejects.
     */
    public static void assertReplayCompatible(BlockStoreInterface store, NetworkParameters params)
            throws BlockStoreException {
        AuditReport report = auditReport(store, params);
        List<OffendingBlock> offending = report.offending();
        if (!offending.isEmpty()) {
            throw new BlockStoreException(offendingMessage(offending));
        }
        int skipped = report.skippedBodies();
        if (skipped == 0) {
            return;
        }
        String downgrade = System.getProperty(PRUNE_DOWNGRADE_PROPERTY, "").trim();
        if ("true".equalsIgnoreCase(downgrade)) {
            long count = PRUNE_DOWNGRADE_COUNT.incrementAndGet();
            log.warn("CONSENSUS REPLAY PREFLIGHT PRUNED-BODY DOWNGRADE: {} stored block "
                    + "body(ies) are pruned/blanked and were NOT audited. Startup is "
                    + "accepted only because operator-approved downgrade -D{}=true is set; "
                    + "downgradeCount={}. Set -D{}=<path> with an archive preflight report "
                    + "to replace this downgrade.", skipped, PRUNE_DOWNGRADE_PROPERTY,
                    count, ARCHIVE_REPORT_PROPERTY);
            return;
        }
        String archiveReport = System.getProperty(ARCHIVE_REPORT_PROPERTY, "").trim();
        if (!archiveReport.isEmpty()) {
            verifyArchiveReport(Path.of(archiveReport), skipped);
            return;
        }
        throw new BlockStoreException("consensus replay preflight INCOMPLETE: " + skipped
                + " stored block body(ies) are pruned/blanked and could not be audited. "
                + "Refusing to start silently: provide an archive preflight report with -D"
                + ARCHIVE_REPORT_PROPERTY + "=<path> covering blocks below the prune floor, "
                + "or explicitly accept the reduced audit with -D"
                + PRUNE_DOWNGRADE_PROPERTY + "=true after operator approval.");
    }

    private static void verifyArchiveReport(Path report, int skipped) throws BlockStoreException {
        try {
            if (!Files.isRegularFile(report) || Files.size(report) == 0) {
                throw new BlockStoreException("consensus replay preflight archive report "
                        + report + " is missing, not a regular file or empty; " + skipped
                        + " pruned block body(ies) cannot be audited");
            }
        } catch (IOException e) {
            throw new BlockStoreException("consensus replay preflight cannot read archive "
                    + "report " + report + " for " + skipped + " pruned block body(ies)", e);
        }
        log.info("consensus replay preflight skipped {} pruned block body(ies); accepting "
                + "archive preflight report {}", skipped, report);
    }

    private static String offendingMessage(List<OffendingBlock> offending) {
        StringBuilder sb = new StringBuilder("consensus replay preflight FAILED: ")
                .append(offending.size())
                .append(" stored block(s) are rejected by the current parser/size rule. ")
                .append("Do not start this node on this store: replay would fork from the existing chain. ");
        int shown = 0;
        for (OffendingBlock block : offending) {
            if (shown++ > 0) {
                sb.append("; ");
            }
            if (shown > 20) {
                sb.append("+").append(offending.size() - 20).append(" more");
                break;
            }
            sb.append(block.hash()).append(": ").append(block.reason());
        }
        return sb.toString();
    }
}
