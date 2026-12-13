package net.bigtai.server.layer0.handler;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;

import net.bigtai.bridge.AnchorService;
import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-21 review item 23: a deterministic anchor-confirmation failure was
 * wrapped as retryable forever. It is quarantined after a bounded number of
 * attempts so the confirm loop is not wedged.
 */
class AnchorConfirmQuarantineTest {

    @Test
    void aDeterministicallyFailingAnchorIsQuarantined() throws Exception {
        AnchorService anchorService = mock(AnchorService.class);
        doThrow(new IllegalStateException("permanent")).when(anchorService)
                .confirmAnchor(any(), anyBoolean(), any());

        L0AnchorHandler handler = new L0AnchorHandler(anchorService, null);

        Block block = Block.setBlock7(new TestParams(), Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                net.bigtai.core.BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Sha256Hash hash = Sha256Hash.of(("quarantine-" + System.nanoTime()).getBytes());
        SolidityContext ctx = SolidityContext.builder().block(block).store(mock(BlockStoreInterface.class))
                .blockHash(hash).confirmation(false).chainlength(1L).build();

        for (int i = 0; i < 5; i++) {
            assertThrows(net.bigtai.exception.BlockStoreException.class, () -> handler.confirm(ctx));
        }
        assertDoesNotThrow(() -> handler.confirm(ctx),
                "after the bounded retries the block is recorded without wedging the confirm loop");
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }
}
