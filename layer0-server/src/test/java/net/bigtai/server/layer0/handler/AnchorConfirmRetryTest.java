package net.bigtai.server.layer0.handler;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import net.bigtai.utils.OkHttp3Util;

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
 * closed) until the anchor service succeeds. N4 (2026-12-25 review):
 * confirmation only records the anchor; the peg-out is settled later by the
 * retry service, never inside consensus confirmation.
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
        BlockStoreInterface store = mock(BlockStoreInterface.class);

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

        verify(anchorService, times(7)).confirmAnchor(any(), anyBoolean(), any());
        verify(bridgeService, never()).processPegOut(any(), any());
        verify(store, never()).getAnchorByBlockHash(any());
    }

    @Test
    void confirmationNeverCallsFailingOperatorEndpointsNorBuildsAReleaseBlock() throws Exception {
        AtomicInteger operatorRequests = new AtomicInteger();
        HttpServer operator = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        operator.createContext("/signVaultReleaseRequest", exchange -> {
            operatorRequests.incrementAndGet();
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(500, 0);
            exchange.close();
        });
        operator.start();
        try {
            AnchorService anchorService = mock(AnchorService.class);
            BridgeService bridgeService = mock(BridgeService.class);
            doAnswer(invocation -> {
                // Simulate the real C4 operator call path: if confirmation
                // still invoked processPegOut, this would hit the failing
                // operator endpoint above.
                OkHttp3Util.postString(
                        "http://127.0.0.1:" + operator.getAddress().getPort()
                                + "/signVaultReleaseRequest", "{}");
                return null;
            }).when(bridgeService).processPegOut(any(), any());

            BlockStoreInterface store = mock(BlockStoreInterface.class);
            AnchorRecord confirmedAnchor = mock(AnchorRecord.class);
            doReturn(true).when(confirmedAnchor).isConfirmed();
            doReturn(confirmedAnchor).when(store).getAnchorByBlockHash(any());

            L0AnchorHandler handler = new L0AnchorHandler(anchorService, bridgeService);
            Block block = Block.setBlock7(new TestParams(), Sha256Hash.ZERO_HASH,
                    Sha256Hash.ZERO_HASH,
                    net.bigtai.core.BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
            Sha256Hash hash = Sha256Hash.of(("anchor-n4-" + System.nanoTime()).getBytes());
            SolidityContext ctx = SolidityContext.builder().block(block).store(store)
                    .blockHash(hash).confirmation(true).chainlength(1L).build();

            handler.confirm(ctx);

            org.junit.jupiter.api.Assertions.assertEquals(0, operatorRequests.get(),
                    "consensus confirmation must not call operator endpoints");
            verify(bridgeService, never()).processPegOut(any(), any());
            verify(store, never()).getAnchorByBlockHash(any());
            verify(anchorService).confirmAnchor(block, true, store);
        } finally {
            operator.stop(0);
        }
    }
}
