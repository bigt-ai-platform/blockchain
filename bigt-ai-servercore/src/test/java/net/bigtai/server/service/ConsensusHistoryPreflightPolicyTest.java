package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.nio.file.Files;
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
import net.bigtai.store.BlockStoreInterface;

/**
 * R10: skipped pruned bodies must never be silent. Startup either accepts an
 * operator-approved downgrade or verifies an archive preflight report, and
 * otherwise fails closed.
 */
class ConsensusHistoryPreflightPolicyTest {

    @Test
    void skippedPrunedBodiesAreCountedAndFailClosedByDefault() throws Exception {
        Fixture fixture = new Fixture();
        ConsensusHistoryPreflight.AuditReport report = ConsensusHistoryPreflight
                .auditReport(fixture.store, fixture.params);
        assertTrue(report.offending().isEmpty());
        assertEquals(1, report.skippedBodies());

        BlockStoreException rejected = assertThrows(BlockStoreException.class,
                () -> ConsensusHistoryPreflight.assertReplayCompatible(fixture.store, fixture.params));
        assertTrue(rejected.getMessage().contains("INCOMPLETE"), rejected.getMessage());
        assertTrue(rejected.getMessage().contains("1 stored block"), rejected.getMessage());
        assertTrue(rejected.getMessage().contains(ConsensusHistoryPreflight.PRUNE_DOWNGRADE_PROPERTY),
                rejected.getMessage());
        assertTrue(rejected.getMessage().contains(ConsensusHistoryPreflight.ARCHIVE_REPORT_PROPERTY),
                rejected.getMessage());
    }

    @Test
    void explicitOperatorDowngradeIsAcceptedAndCounted() throws Exception {
        Fixture fixture = new Fixture();
        String previous = System.getProperty(ConsensusHistoryPreflight.PRUNE_DOWNGRADE_PROPERTY);
        System.setProperty(ConsensusHistoryPreflight.PRUNE_DOWNGRADE_PROPERTY, "true");
        try {
            long before = ConsensusHistoryPreflight.pruneDowngradeCount();
            ConsensusHistoryPreflight.assertReplayCompatible(fixture.store, fixture.params);
            assertEquals(before + 1, ConsensusHistoryPreflight.pruneDowngradeCount(),
                    "the accepted downgrade must be visible as a counter");
        } finally {
            restore(ConsensusHistoryPreflight.PRUNE_DOWNGRADE_PROPERTY, previous);
        }
    }

    @Test
    void archivePreflightReportIsAcceptedWhenPresent(@TempDir Path tempDir) throws Exception {
        Fixture fixture = new Fixture();
        Path report = tempDir.resolve("archive-preflight.txt");
        Files.writeString(report, "archive preflight covers blocks below the floor\n");
        String previous = System.getProperty(ConsensusHistoryPreflight.ARCHIVE_REPORT_PROPERTY);
        System.setProperty(ConsensusHistoryPreflight.ARCHIVE_REPORT_PROPERTY, report.toString());
        try {
            ConsensusHistoryPreflight.assertReplayCompatible(fixture.store, fixture.params);
        } finally {
            restore(ConsensusHistoryPreflight.ARCHIVE_REPORT_PROPERTY, previous);
        }
    }

    @Test
    void missingArchivePreflightReportFailsClosed(@TempDir Path tempDir) throws Exception {
        Fixture fixture = new Fixture();
        Path missing = tempDir.resolve("absent-report.txt");
        String previous = System.getProperty(ConsensusHistoryPreflight.ARCHIVE_REPORT_PROPERTY);
        System.setProperty(ConsensusHistoryPreflight.ARCHIVE_REPORT_PROPERTY, missing.toString());
        try {
            BlockStoreException rejected = assertThrows(BlockStoreException.class,
                    () -> ConsensusHistoryPreflight.assertReplayCompatible(fixture.store,
                            fixture.params));
            assertTrue(rejected.getMessage().contains("archive report"), rejected.getMessage());
        } finally {
            restore(ConsensusHistoryPreflight.ARCHIVE_REPORT_PROPERTY, previous);
        }
    }

    private static void restore(String key, String previous) {
        if (previous == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, previous);
        }
    }

    private static final class Fixture {
        private final NetworkParameters params = TestParams.get();
        private final Sha256Hash validHash = Sha256Hash.of("preflight-valid".getBytes());
        private final Sha256Hash prunedHash = Sha256Hash.of("preflight-pruned".getBytes());
        private final BlockStoreInterface store;

        Fixture() throws Exception {
            Block genesis = UtilGeneseBlock.createGenesis(params);
            byte[] raw = genesis.unsafeBitcoinSerialize();
            this.store = (BlockStoreInterface) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "getBlocksInChainlengthInterval":
                                return List.of(validHash, prunedHash);
                            case "getByte":
                                return validHash.equals(args[0]) ? raw : new byte[0];
                            case "toString":
                                return "preflight-store";
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return proxy == args[0];
                            default:
                                if (method.getReturnType() == boolean.class) {
                                    return false;
                                }
                                if (method.getReturnType() == long.class) {
                                    return -1L;
                                }
                                return null;
                        }
                    });
        }
    }
}
