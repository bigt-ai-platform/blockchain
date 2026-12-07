package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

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
}
