package net.bigtai.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import com.google.common.base.Stopwatch;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import net.bigtai.params.TestParams;
import net.bigtai.response.AbstractResponse;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.UserDataService;
import net.bigtai.store.BlockStoreInterface;

/**
 * C7: HTTP request body and executor queue bounds must reject an oversized body
 * and a saturated queue instead of growing without bound or running the
 * handler.
 */
class DispatcherBoundsTest {

    private static final class Harness {
        final ServerConfiguration configuration = new ServerConfiguration();
        AbstractResponse response;
        boolean handlerInvoked;

        Harness() throws Exception {
            configuration.setIpcheck(false);
            configuration.setServiceReady(true);
        }

        BaseDispatcherController controller() {
            BaseDispatcherController controller = new BaseDispatcherController() {
                @Override
                protected String getChainName() {
                    return "test";
                }

                @Override
                protected boolean handleLayerSpecific(net.bigtai.params.ReqCmd reqCmd, byte[] bodyByte,
                        HttpServletResponse response, Stopwatch watch, BlockStoreInterface blockStore,
                        String reqCmdName) {
                    handlerInvoked = true;
                    return true;
                }

                @Override
                public void writeJsonResponse(HttpServletResponse httpServletResponse,
                        AbstractResponse body, String reqCmd) {
                    Harness.this.response = body;
                }

                @Override
                public void outPrintJSONString(HttpServletResponse httpServletResponse,
                        AbstractResponse body, Stopwatch watch, String reqCmd) {
                    Harness.this.response = body;
                }
            };
            controller.networkParameters = TestParams.get();
            controller.serverConfiguration = configuration;
            UserDataService uds = mock(UserDataService.class);
            when(uds.ipCheck(anyString(), any(), any())).thenReturn(true);
            controller.userDataService = uds;
            return controller;
        }

        HttpServletRequest request() {
            HttpServletRequest request = mock(HttpServletRequest.class);
            when(request.getHeader("X-FORWARDED-FOR")).thenReturn(null);
            when(request.getRemoteAddr()).thenReturn("203.0.113.7");
            return request;
        }
    }

    @Test
    void anOversizedBodyIsRejectedBeforeTheHandlerRuns() throws Exception {
        Field maxField = BaseDispatcherController.class.getDeclaredField("MAX_REQUEST_BODY_BYTES");
        maxField.setAccessible(true);
        int max = maxField.getInt(null);
        Harness harness = new Harness();
        BaseDispatcherController controller = harness.controller();

        controller.process("getTip", new byte[max + 1], mock(HttpServletResponse.class),
                harness.request());

        assertFalse(harness.handlerInvoked, "an oversized body must never reach the handler");
        assertNotNull(harness.response, "the caller receives an explicit error");
        assertTrue(harness.response.getMessage().contains("too large"),
                "the rejection names the body bound: " + harness.response.getMessage());
    }

    @Test
    void aSaturatedRequestQueueIsRejectedWithoutBlocking() throws Exception {
        Harness harness = new Harness();
        BaseDispatcherController controller = harness.controller();
        ThreadPoolExecutor executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(1), new ThreadPoolExecutor.AbortPolicy());
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            executor.submit(() -> {
                running.countDown();
                release.await();
                return null;
            });
            assertTrue(running.await(5, TimeUnit.SECONDS));
            executor.submit(() -> {
                release.await();
                return null;
            });
            Field executorField = BaseDispatcherController.class.getDeclaredField("requestExecutor");
            executorField.setAccessible(true);
            executorField.set(controller, executor);

            controller.process("getTip", new byte[0], mock(HttpServletResponse.class),
                    harness.request());

            assertFalse(harness.handlerInvoked, "a queued rejection must not run the handler");
            assertNotNull(harness.response, "the caller receives an explicit queue-full error");
            assertEquals("request queue is full", harness.response.getMessage());
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }
}
