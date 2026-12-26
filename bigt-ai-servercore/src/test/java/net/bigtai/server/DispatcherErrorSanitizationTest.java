package net.bigtai.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import com.google.common.base.Stopwatch;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import net.bigtai.params.ReqCmd;
import net.bigtai.params.TestParams;
import net.bigtai.response.AbstractResponse;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.StoreService;
import net.bigtai.store.BlockStoreInterface;

/**
 * Anonymous JSON-RPC errors must not return Java stack traces (package names,
 * file names and line numbers). The dispatcher logs the exception server-side
 * and answers with a generic message.
 */
public class DispatcherErrorSanitizationTest {

    @Test
    public void malformedRequestErrorsDoNotExposeStackTrace() throws Exception {
        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setPermissioned(false);
        configuration.setServiceReady(true);
        StoreService storeService = mock(StoreService.class);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(storeService.getStore()).thenReturn(store);

        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getHeader("X-Api-Key")).thenReturn(null);
        when(request.getHeader("X-FORWARDED-FOR")).thenReturn(null);
        when(request.getRemoteAddr()).thenReturn("203.0.113.9");
        HttpServletResponse servletResponse = mock(HttpServletResponse.class);

        final AbstractResponse[] captured = new AbstractResponse[1];
        BaseDispatcherController controller = new BaseDispatcherController() {
            @Override
            protected String getChainName() {
                return "test";
            }

            @Override
            protected boolean handleLayerSpecific(ReqCmd reqCmd, byte[] bodyByte, HttpServletResponse response,
                    Stopwatch watch, BlockStoreInterface blockStore, String reqCmdName) {
                return false;
            }

            @Override
            public void outPrintJSONString(HttpServletResponse response, AbstractResponse body, Stopwatch watch,
                    String reqCmd) {
                captured[0] = body;
            }
        };
        controller.networkParameters = TestParams.get();
        controller.serverConfiguration = configuration;
        controller.storeService = storeService;

        // A one-byte transaction batch fails with IllegalArgumentException; the
        // old code returned its full stack trace as the error message.
        controller.processDo(ReqCmd.submitTransactions.name(), new byte[] { 1 }, servletResponse, request);

        assertNotNull(captured[0], "a response is written for the malformed request");
        assertEquals(100, captured[0].getErrorcode());
        String message = captured[0].getMessage();
        assertNotNull(message);
        assertEquals("internal server error", message);
        assertFalse(message.contains("java."), "no Java package/class names");
        assertFalse(message.contains(".java:"), "no source file or line numbers");
        assertFalse(message.contains("net.bigtai"), "no internal package names");
    }

    @Test
    public void unknownRequestCommandIsANotFoundNotAnInternalError() throws Exception {
        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setPermissioned(false);
        configuration.setServiceReady(true);
        StoreService storeService = mock(StoreService.class);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(storeService.getStore()).thenReturn(store);

        HttpServletRequest request = mock(HttpServletRequest.class);
        HttpServletResponse servletResponse = mock(HttpServletResponse.class);

        final AbstractResponse[] captured = new AbstractResponse[1];
        BaseDispatcherController controller = new BaseDispatcherController() {
            @Override
            protected String getChainName() {
                return "test";
            }

            @Override
            protected boolean handleLayerSpecific(ReqCmd reqCmd, byte[] bodyByte, HttpServletResponse response,
                    Stopwatch watch, BlockStoreInterface blockStore, String reqCmdName) {
                return true;
            }

            @Override
            public void outPrintJSONString(HttpServletResponse response, AbstractResponse body, Stopwatch watch,
                    String reqCmd) {
                captured[0] = body;
            }
        };
        controller.networkParameters = TestParams.get();
        controller.serverConfiguration = configuration;
        controller.storeService = storeService;

        // An older node receiving a command introduced by a newer image (the
        // 2026-12-26 L0 0.6.125 / ORDER 0.6.126 getBridgeUpdate skew) must not
        // log an ERROR stack trace on every request; it answers a plain 404.
        controller.processDo("someFutureCommand", new byte[0], servletResponse, request);

        assertNotNull(captured[0], "a response is written for the unknown command");
        assertEquals(404, captured[0].getErrorcode());
        assertEquals("unknown command", captured[0].getMessage());
    }
}
