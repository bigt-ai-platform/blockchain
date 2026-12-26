package net.bigtai.server;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;

import org.junit.jupiter.api.Test;

import com.google.common.base.Stopwatch;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;

/**
 * Item 2 (2026-12-26 review): bridge proof/update requests run single-flight
 * per caller with a minimum interval and return 429 on excess calls. One busy
 * caller must not starve an unrelated bridge caller.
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

    private static boolean throttled(DispatcherController controller, String caller,
            HttpServletResponse response) throws Exception {
        Method method = DispatcherController.class.getDeclaredMethod("bridgeReadThrottled",
                String.class, String.class, HttpServletResponse.class, Stopwatch.class);
        method.setAccessible(true);
        return (Boolean) method.invoke(controller, "getBridgeProof", caller, response,
                Stopwatch.createStarted());
    }

    private static void end(DispatcherController controller, String caller) throws Exception {
        Method method = DispatcherController.class.getDeclaredMethod("endBridgeRead",
                String.class, String.class);
        method.setAccessible(true);
        method.invoke(controller, "getBridgeProof", caller);
    }

    @Test
    void anInFlightRequestRejectsConcurrentCallsFromTheSameCallerWith429() throws Exception {
        DispatcherController controller = new DispatcherController();
        StringBuilder body = new StringBuilder();
        assertFalse(throttled(controller, "198.51.100.1", responseCapturingBody(body)),
                "first request is admitted");
        assertTrue(throttled(controller, "198.51.100.1", responseCapturingBody(body)),
                "a second concurrent request from the same caller must be rejected");
        assertTrue(body.toString().contains("429"),
                "an in-flight bridge proof request must answer 429: " + body);
    }

    @Test
    void aCallInsideTheMinimumIntervalIsRejectedWith429() throws Exception {
        DispatcherController controller = new DispatcherController();
        StringBuilder firstBody = new StringBuilder();
        assertFalse(throttled(controller, "198.51.100.2", responseCapturingBody(firstBody)));
        end(controller, "198.51.100.2");
        StringBuilder body = new StringBuilder();
        assertTrue(throttled(controller, "198.51.100.2", responseCapturingBody(body)),
                "a call inside the interval must be rejected");
        assertTrue(body.toString().contains("429"));
    }

    @Test
    void aFreshRequestIsAdmitted() throws Exception {
        DispatcherController controller = new DispatcherController();
        StringBuilder body = new StringBuilder();
        assertFalse(throttled(controller, "198.51.100.3", responseCapturingBody(body)));
        assertTrue(body.length() == 0);
    }

    @Test
    void oneBusyCallerDoesNotStarveAnotherCaller() throws Exception {
        DispatcherController controller = new DispatcherController();
        StringBuilder body = new StringBuilder();
        assertFalse(throttled(controller, "198.51.100.4", responseCapturingBody(body)),
                "busy caller admitted");
        assertTrue(throttled(controller, "198.51.100.4", responseCapturingBody(body)),
                "busy caller is rate limited");
        assertFalse(throttled(controller, "203.0.113.9", responseCapturingBody(body)),
                "a different caller must still be admitted while the first is throttled");
    }
}
