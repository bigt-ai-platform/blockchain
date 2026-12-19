package net.bigtai.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.google.common.base.Stopwatch;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import net.bigtai.params.ReqCmd;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-22 review item 24: the L0 {@code getAnchors} endpoint forwarded an
 * unclamped caller-supplied limit to the store. The production layer-specific
 * handler must bound it (default 100, max 1000) and tolerate a missing limit.
 */
class AnchorQueryLimitTest {

    private static HttpServletResponse responseCapturingBody(StringBuilder out) throws Exception {
        HttpServletResponse response = mock(HttpServletResponse.class);
        ServletOutputStream stream = new ServletOutputStream() {
            @Override
            public boolean isReady() {
                return true;
            }

            @Override
            public void setWriteListener(WriteListener writeListener) {
            }

            @Override
            public void write(int b) {
                out.append((char) (b & 0xff));
            }
        };
        when(response.getOutputStream()).thenReturn(stream);
        return response;
    }

    private static void dispatch(DispatcherController controller, String json, HttpServletResponse response,
            BlockStoreInterface store) throws Exception {
        controller.handleLayerSpecific(ReqCmd.getAnchors, json.getBytes(StandardCharsets.UTF_8), response,
                Stopwatch.createStarted(), store, ReqCmd.getAnchors.name());
    }

    @Test
    void anUnboundedLimitIsClampedBeforeTheStoreQuery() throws Exception {
        DispatcherController controller = new DispatcherController();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getAnchorsByChainId(anyString(), anyLong(), anyInt())).thenReturn(List.of());
        StringBuilder body = new StringBuilder();

        dispatch(controller,
                "{\"chainId\":\"L1\",\"sinceHeight\":0,\"limit\":1000000000}",
                responseCapturingBody(body), store);

        verify(store).getAnchorsByChainId(eq("L1"), eq(0L), eq(DispatcherController.MAX_ANCHOR_QUERY_LIMIT));
        assertEquals("[]", body.toString().replaceAll("\\s+", ""));
    }

    @Test
    void aMissingLimitUsesTheDocumentedDefault() throws Exception {
        DispatcherController controller = new DispatcherController();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getAnchorsByChainId(anyString(), anyLong(), anyInt()))
                .thenReturn(List.of(new AnchorRecord()));
        StringBuilder body = new StringBuilder();

        dispatch(controller, "{\"chainId\":\"L1\",\"sinceHeight\":5}",
                responseCapturingBody(body), store);

        verify(store).getAnchorsByChainId(eq("L1"), eq(5L),
                eq(DispatcherController.DEFAULT_ANCHOR_QUERY_LIMIT));
        assertTrue(body.length() > 2, "the anchor record must still be serialized");
    }

    @Test
    void anOversizedNumericLimitIsClampedNotDefaulted() throws Exception {
        DispatcherController controller = new DispatcherController();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getAnchorsByChainId(anyString(), anyLong(), anyInt())).thenReturn(List.of());
        StringBuilder body = new StringBuilder();

        // Above Long.MAX_VALUE: still a numeric limit and must clamp to the
        // documented maximum rather than falling back to the default.
        dispatch(controller,
                "{\"chainId\":\"L1\",\"sinceHeight\":0,\"limit\":999999999999999999999999999999}",
                responseCapturingBody(body), store);

        verify(store).getAnchorsByChainId(eq("L1"), eq(0L), eq(DispatcherController.MAX_ANCHOR_QUERY_LIMIT));
        assertEquals("[]", body.toString().replaceAll("\\s+", ""));
    }
}
