package net.bigtai.server;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import com.google.common.base.Stopwatch;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Item 2 (2026-12-26 review): bridge proof/update requests run
 * single-flight with a minimum interval and return 429 on excess calls.
 */
class BridgeProofThrottleTest {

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

    private static boolean throttled(DispatcherController controller, AtomicBoolean running,
            AtomicLong lastRunMs, HttpServletResponse response) throws Exception {
        Method method = DispatcherController.class.getDeclaredMethod("bridgeReadThrottled",
                AtomicBoolean.class, AtomicLong.class, HttpServletResponse.class,
                Stopwatch.class, String.class);
        method.setAccessible(true);
        return (Boolean) method.invoke(controller, running, lastRunMs, response,
                Stopwatch.createStarted(), "getBridgeProof");
    }

    @Test
    void anInFlightRequestRejectsConcurrentCallersWith429() throws Exception {
        DispatcherController controller = new DispatcherController();
        StringBuilder body = new StringBuilder();
        assertTrue(throttled(controller, new AtomicBoolean(true), new AtomicLong(0L),
                responseCapturingBody(body)));
        assertTrue(body.toString().contains("429"),
                "an in-flight bridge proof request must answer 429: " + body);
    }

    @Test
    void aCallInsideTheMinimumIntervalIsRejectedWith429() throws Exception {
        DispatcherController controller = new DispatcherController();
        StringBuilder body = new StringBuilder();
        AtomicLong last = new AtomicLong(System.currentTimeMillis());
        assertTrue(throttled(controller, new AtomicBoolean(false), last,
                responseCapturingBody(body)));
        assertTrue(body.toString().contains("429"));
    }

    @Test
    void aFreshRequestIsAdmitted() throws Exception {
        DispatcherController controller = new DispatcherController();
        StringBuilder body = new StringBuilder();
        assertFalse(throttled(controller, new AtomicBoolean(false), new AtomicLong(0L),
                responseCapturingBody(body)));
        assertTrue(body.length() == 0);
    }
}
