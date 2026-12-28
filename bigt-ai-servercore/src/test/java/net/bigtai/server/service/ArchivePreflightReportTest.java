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
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.ArchivePreflightReport;
import net.bigtai.server.service.ConsensusHistoryPreflight.OffendingBlock;
import net.bigtai.store.BlockStoreInterface;

/**
 * R10 archive preflight artifact: deterministic generation, floor binding,
 * validation on pruned nodes, and operator downgrade artifacts.
 */
class ArchivePreflightReportTest {

    private final NetworkParameters params = TestParams.get();
    private final Sha256Hash h1 = Sha256Hash.of("archive-block-1".getBytes());
    private final Sha256Hash h2 = Sha256Hash.of("archive-block-2".getBytes());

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
    void reportIsDeterministicAndRoundTrips(@TempDir Path tempDir) throws Exception {
        BlockStoreInterface archive = store(100L, List.of(h2, h1), false);
        ArchivePreflightReport first = ArchivePreflightReport.generate(archive, params, 100L);
        ArchivePreflightReport second = ArchivePreflightReport.generate(archive, params, 100L);

        assertEquals(2L, first.coveredBlockCount());
        assertEquals(0L, first.unreadableBodyCount());
        assertTrue(first.offendingBlocks().isEmpty());
        assertEquals(first.encode(), second.encode());
        assertEquals(first.coveredBlockDigest(),
                ArchivePreflightReport.decode(first.encode()).coveredBlockDigest());
        assertEquals(ArchivePreflightReport.KIND_ARCHIVE, first.kind());

        Path file = tempDir.resolve("archive-preflight.txt");
        first.write(file);
        ArchivePreflightReport read = ArchivePreflightReport.read(file);
        assertEquals(first.encode(), read.encode());
    }

    @Test
    void archiveReportVerifiesOnPrunedNodeAndRejectsMismatch() throws Exception {
        BlockStoreInterface archive = store(100L, List.of(h1, h2), false);
        ArchivePreflightReport report = ArchivePreflightReport.generate(archive, params, 100L);

        BlockStoreInterface pruned = store(100L, List.of(h1, h2), true);
        report.verifyForStartup(pruned);

        ArchivePreflightReport wrongFloor = new ArchivePreflightReport(
                ArchivePreflightReport.KIND_ARCHIVE, report.chainId(), 101L, report.floorHash(),
                report.coveredBlockCount(), report.coveredBlockDigest(), 0L, List.of(), "");
        BlockStoreException floorMismatch = assertThrows(BlockStoreException.class,
                () -> wrongFloor.verifyForStartup(pruned));
        assertTrue(floorMismatch.getMessage().contains("does not match node floor"),
                floorMismatch.getMessage());

        ArchivePreflightReport wrongDigest = new ArchivePreflightReport(
                ArchivePreflightReport.KIND_ARCHIVE, report.chainId(), 100L, report.floorHash(),
                report.coveredBlockCount(), "0".repeat(64), 0L, List.of(), "");
        BlockStoreException digestMismatch = assertThrows(BlockStoreException.class,
                () -> wrongDigest.verifyForStartup(pruned));
        assertTrue(digestMismatch.getMessage().contains("does not cover this node's"),
                digestMismatch.getMessage());
    }

    @Test
    void generationOnPrunedStoreFailsClosed() throws Exception {
        BlockStoreInterface pruned = store(100L, List.of(h1, h2), true);
        BlockStoreException e = assertThrows(BlockStoreException.class,
                () -> ArchivePreflightReport.generate(pruned, params, 100L));
        assertTrue(e.getMessage().contains("archive/full node"), e.getMessage());
        assertTrue(e.getMessage().contains("pruned/blanked"), e.getMessage());
    }

    @Test
    void downgradeArtifactRequiresApprovalAndRecordsUnreadableBodies() throws Exception {
        BlockStoreInterface pruned = store(100L, List.of(h1, h2), true);
        assertThrows(IllegalArgumentException.class,
                () -> ArchivePreflightReport.generateDowngrade(pruned, params, " "));

        ArchivePreflightReport downgrade = ArchivePreflightReport
                .generateDowngrade(pruned, params, "op-approval-2026-12-28");
        assertEquals(ArchivePreflightReport.KIND_OPERATOR_DOWNGRADE, downgrade.kind());
        assertEquals(2L, downgrade.unreadableBodyCount());
        assertEquals("op-approval-2026-12-28", downgrade.approvalReference());
        downgrade.verifyForStartup(pruned);

        ArchivePreflightReport decoded = ArchivePreflightReport.decode(downgrade.encode());
        assertEquals(downgrade.encode(), decoded.encode());
    }

    @Test
    void reportWithKnownOffendingBlockIsRejected() throws Exception {
        BlockStoreInterface pruned = store(100L, List.of(h1, h2), true);
        ArchivePreflightReport archive = ArchivePreflightReport.generate(
                store(100L, List.of(h1, h2), false), params, 100L);
        ArchivePreflightReport offending = new ArchivePreflightReport(
                ArchivePreflightReport.KIND_ARCHIVE, archive.chainId(), 100L,
                archive.floorHash(), archive.coveredBlockCount(), archive.coveredBlockDigest(),
                0L, List.of(new OffendingBlock(h1, "bad block")), "");
        BlockStoreException e = assertThrows(BlockStoreException.class,
                () -> offending.verifyForStartup(pruned));
        assertTrue(e.getMessage().contains("offending"), e.getMessage());
    }

    @Test
    void malformedArtifactsAreRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> ArchivePreflightReport.decode("not a canonical report"));
        String missingDigest = ArchivePreflightReport.MAGIC + "\nkind=ARCHIVE\n";
        assertThrows(IllegalArgumentException.class,
                () -> ArchivePreflightReport.decode(missingDigest));
    }

    @Test
    void commandPathReadsTheWrittenArtifact(@TempDir Path tempDir) throws Exception {
        BlockStoreInterface archive = store(100L, List.of(h1, h2), false);
        Path file = tempDir.resolve("archive-preflight.txt");
        ConsensusHistoryPreflightPolicy.writeArchiveReport(archive, params, 100L, file);
        assertEquals(0, ArchivePreflightCommand.run(new String[] {"read", file.toString()}));
        assertEquals(2, ArchivePreflightCommand.run(new String[] {}));
    }
}
