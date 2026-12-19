package net.bigtai.server.layer0.handler;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.bridge.AnchorService;
import net.bigtai.bridge.BridgeService;
import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;

/**
 * C2 (2026-12-23 review): a non-store anchor-confirmation failure must never
 * be quarantined into a successful confirmation. The handler retries (fails
 * closed) until the anchor service succeeds, and only then applies the bridge
 * effect.
 */
class AnchorConfirmRetryTest {

    @Test
    void transientFailureIsRetriedAndNeverQuarantinesAConfirmedAnchorWithoutBridgeEffect()
            throws Exception {
        AnchorService anchorService = mock(AnchorService.class);
        AtomicInteger calls = new AtomicInteger();
        org.mockito.Mockito.doAnswer(invocation -> {
            if (calls.incrementAndGet() <= 6) {
                throw new IllegalStateException("transient anchor failure");
            }
            return null;
        }).when(anchorService).confirmAnchor(any(), anyBoolean(), any());

        BridgeService bridgeService = mock(BridgeService.class);
        AnchorRecord record = mock(AnchorRecord.class);
        when(record.isConfirmed()).thenReturn(true);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getAnchorByBlockHash(any())).thenReturn(record);

        L0AnchorHandler handler = new L0AnchorHandler(anchorService, bridgeService);
        Block block = Block.setBlock7(new TestParams(), Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                net.bigtai.core.BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Sha256Hash hash = Sha256Hash.of(("anchor-retry-" + System.nanoTime()).getBytes());
        SolidityContext ctx = SolidityContext.builder().block(block).store(store)
                .blockHash(hash).confirmation(true).chainlength(1L).build();

        for (int i = 0; i < 6; i++) {
            assertThrows(net.bigtai.exception.BlockStoreException.class, () -> handler.confirm(ctx),
                    "a failed anchor confirmation must not be reported as success");
        }
        verify(store, never()).getAnchorByBlockHash(any());
        verify(bridgeService, never()).processPegOut(any(), any());

        handler.confirm(ctx);

        verify(store, times(1)).getAnchorByBlockHash(hash);
        verify(bridgeService, times(1)).processPegOut(record, store);
    }
}
