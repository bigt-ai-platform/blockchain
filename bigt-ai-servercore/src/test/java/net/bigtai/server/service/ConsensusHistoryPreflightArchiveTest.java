package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * R10 startup behavior for pruned/snapshot nodes: canonical archive reports,
 * operator downgrade artifacts and explicit refusal when the artifact is
 * missing (even when no blanked body row remains to be skipped).
 */
class ConsensusHistoryPreflightArchiveTest {

    private final NetworkParameters params = TestParams.get();
    private final Sha256Hash h1 = Sha256Hash.of("preflight-archive-1".getBytes());
    private final Sha256Hash h2 = Sha256Hash.of("preflight-archive-2".getBytes());

    private static byte[] floorBytes(long floor) {
        return ByteBuffer.allocate(8).putLong(floor).array();
    }

    private BlockStoreInterface store(long floor, List<Sha256Hash> hashes, boolean blankBodies)
            throws Exception {
        byte[] raw = UtilGeneseBlock.createGenesis(params).unsafeBitcoinSerialize();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getParams()).thenReturn(params);
        when(store.getPosState(anyString(), anyString())).thenAnswer(inv -> {
            String service = inv.getArgument(0);
            String key = inv.getArgument(1);
            if ("prune".equals(service) && "blocks".equals(key)) {
                return floorBytes(floor);
            }
            return null;
        });
        when(store.getBlocksInChainlengthInterval(anyLong(), anyLong())).thenReturn(hashes);
        when(store.getByte(any())).thenReturn(blankBodies ? new byte[0] : raw);
        when(store.isBlockPruned(any())).thenReturn(blankBodies);
        return store;
    }

    @Test
    void canonicalArchiveReportIsVerifiedAndCounted(@TempDir Path tempDir) throws Exception {
        BlockStoreInterface archive = store(100L, List.of(h1, h2), false);
        BlockStoreInterface pruned = store(100L, List.of(h1, h2), true);
        Path report = tempDir.resolve("archive-preflight.txt");
        ConsensusHistoryPreflightPolicy.writeArchiveReport(archive, params, 100L, report);

        String previous = withArchiveReport(report);
        try {
            long before = ConsensusHistoryPreflight.archiveReportAcceptedCount();
            ConsensusHistoryPreflight.assertReplayCompatible(pruned, params);
            assertEquals(before + 1, ConsensusHistoryPreflight.archiveReportAcceptedCount());
            assertEquals(ArchivePreflightReport.KIND_ARCHIVE,
                    ArchivePreflightReport.read(report).kind());
        } finally {
            restore(ConsensusHistoryPreflight.ARCHIVE_REPORT_PROPERTY, previous);
        }
    }

    @Test
    void tamperedCanonicalArchiveReportIsRejected(@TempDir Path tempDir) throws Exception {
        BlockStoreInterface archive = store(100L, List.of(h1, h2), false);
        BlockStoreInterface pruned = store(100L, List.of(h1, h2), true);
        Path report = tempDir.resolve("archive-preflight.txt");
        ConsensusHistoryPreflightPolicy.writeArchiveReport(archive, params, 100L, report);
        String tampered = Files.readString(report).replace("floorChainlength=100",
                "floorChainlength=99");
        Path tamperedPath = tempDir.resolve("tampered.txt");
        Files.writeString(tamperedPath, tampered);

        String previous = withArchiveReport(tamperedPath);
        try {
            long before = ConsensusHistoryPreflightPolicy.archiveReportRejectedCount();
            BlockStoreException e = assertThrows(BlockStoreException.class,
                    () -> ConsensusHistoryPreflight.assertReplayCompatible(pruned, params));
            assertTrue(e.getMessage().contains("archive report"), e.getMessage());
            assertTrue(e.getMessage().contains("rejected"), e.getMessage());
            assertEquals(before + 1,
                    ConsensusHistoryPreflightPolicy.archiveReportRejectedCount());
        } finally {
            restore(ConsensusHistoryPreflight.ARCHIVE_REPORT_PROPERTY, previous);
        }
    }

    @Test
    void operatorDowngradeArtifactIsAcceptedAndCounted(@TempDir Path tempDir) throws Exception {
        BlockStoreInterface pruned = store(100L, List.of(h1, h2), true);
        Path artifact = tempDir.resolve("downgrade.txt");
        ConsensusHistoryPreflightPolicy.writeDowngradeArtifact(pruned, params,
                "operator-ticket-42", artifact);

        String previous = withArchiveReport(artifact);
        try {
            long before = ConsensusHistoryPreflight.downgradeArtifactAcceptedCount();
            ConsensusHistoryPreflight.assertReplayCompatible(pruned, params);
            assertEquals(before + 1,
                    ConsensusHistoryPreflight.downgradeArtifactAcceptedCount());
            ArchivePreflightReport report = ArchivePreflightReport.read(artifact);
            assertEquals(ArchivePreflightReport.KIND_OPERATOR_DOWNGRADE, report.kind());
            assertEquals("operator-ticket-42", report.approvalReference());
            assertEquals(2L, report.unreadableBodyCount());
        } finally {
            restore(ConsensusHistoryPreflight.ARCHIVE_REPORT_PROPERTY, previous);
        }
    }

    @Test
    void prunedNodeWithoutRetainedBlankedBodiesStillRequiresArtifact() throws Exception {
        BlockStoreInterface pruned = store(100L, List.of(), true);
        ConsensusHistoryPreflight.AuditReport report =
                ConsensusHistoryPreflight.auditReport(pruned, params);
        assertEquals(0, report.skippedBodies());

        clearDowngradeProperty();
        clearArchiveProperty();
        long before = ConsensusHistoryPreflight.prunedStartupRefusedCount();
        BlockStoreException e = assertThrows(BlockStoreException.class,
                () -> ConsensusHistoryPreflight.assertReplayCompatible(pruned, params));
        assertTrue(e.getMessage().contains("INCOMPLETE"), e.getMessage());
        assertTrue(e.getMessage().contains("history floor is 100"), e.getMessage());
        assertTrue(e.getMessage().contains("archive report"), e.getMessage());
        assertTrue(e.getMessage().contains(ConsensusHistoryPreflight.PRUNE_DOWNGRADE_PROPERTY),
                e.getMessage());
        assertEquals(before + 1, ConsensusHistoryPreflight.prunedStartupRefusedCount());
    }

    @Test
    void missingArtifactOnPrunedNodeFailsExplicit(@TempDir Path tempDir) throws Exception {
        BlockStoreInterface pruned = store(100L, List.of(), true);
        Path missing = tempDir.resolve("absent.txt");
        String previous = withArchiveReport(missing);
        try {
            long before = ConsensusHistoryPreflightPolicy.archiveReportRejectedCount();
            BlockStoreException e = assertThrows(BlockStoreException.class,
                    () -> ConsensusHistoryPreflight.assertReplayCompatible(pruned, params));
            assertTrue(e.getMessage().contains("archive report"), e.getMessage());
            assertTrue(e.getMessage().contains("missing"), e.getMessage());
            assertEquals(before + 1,
                    ConsensusHistoryPreflightPolicy.archiveReportRejectedCount());
        } finally {
            restore(ConsensusHistoryPreflight.ARCHIVE_REPORT_PROPERTY, previous);
        }
    }

    @Test
    void unprunedStorePassesWithoutArtifact() throws Exception {
        BlockStoreInterface clean = store(1L, List.of(), false);
        clearDowngradeProperty();
        clearArchiveProperty();
        ConsensusHistoryPreflightPolicy.Decision decision =
                ConsensusHistoryPreflightPolicy.evaluate(0, clean);
        assertEquals(ConsensusHistoryPreflightPolicy.Action.CLEAN, decision.action());
        ConsensusHistoryPreflight.assertReplayCompatible(clean, params);
    }

    private static String withArchiveReport(Path report) {
        clearDowngradeProperty();
        String previous = System.getProperty(ConsensusHistoryPreflight.ARCHIVE_REPORT_PROPERTY);
        System.setProperty(ConsensusHistoryPreflight.ARCHIVE_REPORT_PROPERTY, report.toString());
        return previous;
    }

    private static void clearDowngradeProperty() {
        System.clearProperty(ConsensusHistoryPreflight.PRUNE_DOWNGRADE_PROPERTY);
    }

    private static void clearArchiveProperty() {
        System.clearProperty(ConsensusHistoryPreflight.ARCHIVE_REPORT_PROPERTY);
    }

    private static void restore(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }
}
