package net.bigtai.server.service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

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

    /** Explicit operator-approved downgrade for stores with pruned block bodies. */
    public static final String PRUNE_DOWNGRADE_PROPERTY = "bigtai.preflight.pruneDowngrade";
    /** Path to an archive preflight report covering the blocks below the prune floor. */
    public static final String ARCHIVE_REPORT_PROPERTY = "bigtai.preflight.archiveReport";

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
        return ConsensusHistoryPreflightPolicy.pruneDowngradeCount();
    }

    /** Number of startup runs accepted by a canonical archive preflight report. */
    public static long archiveReportAcceptedCount() {
        return ConsensusHistoryPreflightPolicy.archiveReportAcceptedCount();
    }

    /** Number of startup runs accepted by an operator-approved downgrade artifact. */
    public static long downgradeArtifactAcceptedCount() {
        return ConsensusHistoryPreflightPolicy.downgradeArtifactAcceptedCount();
    }

    /** Number of startup runs refused because pruned history had no artifact/downgrade. */
    public static long prunedStartupRefusedCount() {
        return ConsensusHistoryPreflightPolicy.prunedStartupRefusedCount();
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
            offending.addAll(auditBlockBytes(hash, raw, params));
        }
        offending.sort(Comparator.comparing(o -> o.hash().toString()));
        return new AuditReport(offending, skippedBodies);
    }

    /**
     * Applies the current parser, fee/size rule and sigop ceiling to one
     * retained block body. Shared with the archive preflight report generator
     * so both audit the same bytes under the same rules.
     */
    static List<OffendingBlock> auditBlockBytes(Sha256Hash hash, byte[] raw,
            NetworkParameters params) {
        List<OffendingBlock> offending = new ArrayList<>();
        Block parsed;
        try {
            parsed = params.getDefaultSerializer().makeBlock(raw);
        } catch (Exception e) {
            offending.add(new OffendingBlock(hash,
                    "current block parser rejects stored bytes: " + e.getMessage()));
            return offending;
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
        return offending;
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
        ConsensusHistoryPreflightPolicy.evaluate(report.skippedBodies(), store);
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
