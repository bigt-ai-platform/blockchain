package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

import net.bigtai.exception.BlockInvalidException;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;

/**
 * FC-N13 (2026-12-13 review): a plain runtime failure during connect used to be
 * archived and deleted from the queue, permanently losing a stored beacon that
 * had no reward row. Only a genuine verification verdict may be archived.
 */
class ConnectFailureDispositionTest {

    @Test
    void aPlainRuntimeFailureDefersInsteadOfArchiving() {
        assertEquals(BlockStoreService.ConnectFailureDisposition.DEFER,
                BlockStoreService.connectFailureDisposition(
                        new IllegalStateException("transient read failure")));
    }

    @Test
    void aWrappedRuntimeFailureDefers() {
        assertEquals(BlockStoreService.ConnectFailureDisposition.DEFER,
                BlockStoreService.connectFailureDisposition(
                        new RuntimeException(new IllegalStateException("nested"))));
    }

    @Test
    void aVerificationVerdictIsStillArchived() {
        assertEquals(BlockStoreService.ConnectFailureDisposition.ARCHIVE,
                BlockStoreService.connectFailureDisposition(
                        new VerificationException("invalid beacon")));
    }

    @Test
    void forkChoiceLossAndGenericVerificationWrapperStayQueued() {
        org.junit.jupiter.api.Assertions.assertEquals(
                BlockStoreService.ConnectFailureDisposition.DEFER,
                BlockStoreService.connectFailureDisposition(
                        new VerificationException.ForkChoiceLossException(
                                "beacon loses slot to confirmed marker")));
        org.junit.jupiter.api.Assertions.assertEquals(
                BlockStoreService.ConnectFailureDisposition.DEFER,
                BlockStoreService.connectFailureDisposition(
                        new VerificationException(new IllegalStateException("wrapped"))),
                "a generic VerificationException(cause) wrapper is not a permanent verdict");
    }

    @Test
    void checkedRetryableFailuresDeferInsteadOfArchiving() {
        for (Exception checked : java.util.List.of(
                new BlockStoreException("store I/O failure"),
                new BlockStoreException(new java.io.IOException("socket reset")),
                new java.io.IOException("read failed"),
                new java.util.concurrent.TimeoutException("timed out"),
                new InterruptedException("interrupted"))) {
            assertEquals(BlockStoreService.ConnectFailureDisposition.DEFER,
                    BlockStoreService.connectFailureDisposition(checked),
                    "checked retryable failure must stay queued: " + checked);
        }
    }

    @Test
    void anExplicitBlockInvalidVerdictIsArchivedEvenWhenChecked() {
        assertEquals(BlockStoreService.ConnectFailureDisposition.ARCHIVE,
                BlockStoreService.connectFailureDisposition(
                        new BlockInvalidException("STAKE proof of possession does not verify")));
        assertEquals(BlockStoreService.ConnectFailureDisposition.ARCHIVE,
                BlockStoreService.connectFailureDisposition(
                        new BlockStoreException("wrapped", new BlockInvalidException("invalid block"))));
    }

    @Test
    void wrappedLockLossAbortsThePass() {
        assertEquals(BlockStoreService.ConnectFailureDisposition.ABORT_PASS,
                BlockStoreService.connectFailureDisposition(
                        new RuntimeException(new BlockStoreService.ChainLockLostException("reaped"))));
        assertEquals(BlockStoreService.ConnectFailureDisposition.ABORT_PASS,
                BlockStoreService.connectFailureDisposition(
                        new BlockStoreException(new BlockStoreService.ChainLockLostException("reaped"))));
    }

    @Test
    void missingRequiredHandlerIsALocalConfigurationFailureNotEndlessDefer() {
        assertEquals(BlockStoreService.ConnectFailureDisposition.CONFIGURATION_ERROR,
                BlockStoreService.connectFailureDisposition(
                        new net.bigtai.server.service.base.ConnectConfigurationException(
                                "no handler for ORDER_OPEN")));
        assertEquals(BlockStoreService.ConnectFailureDisposition.CONFIGURATION_ERROR,
                BlockStoreService.connectFailureDisposition(
                        new BlockStoreException("wrapped",
                                new net.bigtai.server.service.base.ConnectConfigurationException(
                                        "no handler for ORDER_OPEN"))));
    }
}
