package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Utils;
import net.bigtai.store.BlockStoreInterface;

/**
 * C5 (2026-12-15 review): upgraded slash/exit ledger rows carry
 * {@code position:generation}. The readers must strip the generation instead of
 * calling {@code Long.parseLong} on the whole value.
 */
class LegacyLedgerPositionParseTest {

    @Test
    void aGenerationSuffixedSlashRowIsReadAsItsPosition() throws Exception {
        byte[] pubkey = new byte[] { 1, 2, 3 };
        String key = Utils.HEX.encode(pubkey);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(eq(StakeService.SLASH_LEDGER_SERVICE), eq(key)))
                .thenReturn("10:3".getBytes(StandardCharsets.UTF_8));

        assertEquals(10L, StakeService.slashChainlengthOf(pubkey, store));
        assertTrue(StakeService.isSlashedAsOf(pubkey, 10, store));
        assertFalse(StakeService.isSlashedAsOf(pubkey, 9, store));
    }

    @Test
    void aGenerationSuffixedExitRowIsReadAsItsPosition() throws Exception {
        byte[] pubkey = new byte[] { 4, 5, 6 };
        String key = Utils.HEX.encode(pubkey);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(eq(StakeService.EXIT_LEDGER_SERVICE), eq(key)))
                .thenReturn("12:4".getBytes(StandardCharsets.UTF_8));

        assertTrue(StakeService.isExitedAsOf(pubkey, 12, store));
        assertFalse(StakeService.isExitedAsOf(pubkey, 11, store));
    }
}
