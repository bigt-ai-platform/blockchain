package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.google.common.base.Stopwatch;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import net.bigtai.params.ReqCmd;
import net.bigtai.server.BaseDispatcherController;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-22 review item 24: X-Forwarded-For was trusted from any remote
 * client, so a non-proxy caller could claim {@code 127.0.0.1} to bypass the
 * ipcheck allowlist or claim a validator's IP to have that validator banned.
 */
class ProxyAddressTrustTest {

    private static ServerConfiguration config(boolean ipcheck, List<String> allow, List<String> deny) {
        ServerConfiguration configuration = new ServerConfiguration();
        configuration.setIpcheck(ipcheck);
        configuration.setAllowIPlist(new ArrayList<>(allow));
        configuration.setDeniedIPlist(new ArrayList<>(deny));
        return configuration;
    }

    private static HttpServletRequest request(String direct, String forwarded) {
        HttpServletRequest request = mock(HttpServletRequest.class);
        when(request.getRemoteAddr()).thenReturn(direct);
        when(request.getHeader("X-FORWARDED-FOR")).thenReturn(forwarded);
        return request;
    }

    private static UserDataService service(ServerConfiguration configuration) throws Exception {
        UserDataService service = new UserDataService();
        java.lang.reflect.Field f = UserDataService.class.getDeclaredField("serverConfiguration");
        f.setAccessible(true);
        f.set(service, configuration);
        return service;
    }

    @Test
    void aRemoteClientCannotSpoofLoopbackToBypassTheDenylist() throws Exception {
        ServerConfiguration configuration = config(true, List.of(), List.of("203.0.113.9"));
        UserDataService service = service(configuration);
        HttpServletRequest spoofed = request("203.0.113.9", "127.0.0.1");

        assertEquals("203.0.113.9", service.remoteAddr(spoofed));
        assertFalse(service.ipCheck("getOutputs", new byte[0], spoofed),
                "a denied remote client must not bypass ipcheck with a forged loopback header");
    }

    @Test
    void aRemoteClientCannotSpoofAValidatorAddressIntoTheDeniedSet() throws Exception {
        ServerConfiguration configuration = config(true, List.of(), List.of());
        UserDataService service = service(configuration);
        HttpServletRequest spoofed = request("198.51.100.7", "203.0.113.5");

        assertEquals("198.51.100.7", service.remoteAddr(spoofed));
        // Initialize the rolling-window timestamps first: the very first
        // calcDenied clears the previous two-hour deny window.
        service.calcDenied();
        for (int i = 0; i < 12; i++) {
            service.addStatistcs("getOutputs", service.remoteAddr(spoofed));
        }
        service.calcDenied();
        assertTrue(service.denieds.contains("198.51.100.7"),
                "the real caller is rate-limited");
        assertFalse(service.denieds.contains("203.0.113.5"),
                "a validator's address must not be banned by a spoofed forwarded header");
    }

    @Test
    void aTrustedProxyStillSuppliesTheClientAddress() throws Exception {
        ServerConfiguration configuration = config(true, List.of("10.0.0.20", "10.0.0.1"), List.of());
        UserDataService service = service(configuration);

        // Connection from the loopback proxy, behind another trusted hop.
        assertEquals("203.0.113.5",
                service.remoteAddr(request("127.0.0.1", "203.0.113.5, 10.0.0.1")));
        // Connection from an operator-allowlisted proxy.
        assertEquals("198.51.100.8",
                service.remoteAddr(request("10.0.0.20", "198.51.100.8")));
        // No header: the direct peer is the client.
        assertEquals("198.51.100.9", service.remoteAddr(request("198.51.100.9", null)));
        // IPv6 loopback proxy.
        assertEquals("203.0.113.6", service.remoteAddr(request("::1", "203.0.113.6")));
    }

    @Test
    void theBaseDispatcherUsesTheSameTrustedProxyRule() throws Exception {
        ServerConfiguration configuration = config(true, List.of(), List.of());
        BaseDispatcherController controller = new BaseDispatcherController() {
            @Override
            protected String getChainName() {
                return "test";
            }

            @Override
            protected boolean handleLayerSpecific(ReqCmd reqCmd, byte[] bodyByte,
                    HttpServletResponse response, Stopwatch watch, BlockStoreInterface blockStore,
                    String reqCmdName) {
                return false;
            }
        };
        java.lang.reflect.Field configField = net.bigtai.server.BaseDispatcherController.class
                .getDeclaredField("serverConfiguration");
        configField.setAccessible(true);
        configField.set(controller, configuration);

        assertEquals("203.0.113.9",
                controller.remoteAddr(request("203.0.113.9", "127.0.0.1")));
        assertEquals("203.0.113.5",
                controller.remoteAddr(request("127.0.0.1", "203.0.113.5")));
    }

    @Test
    void aClientSuppliedLeftmostForwardedEntryIsIgnored() throws Exception {
        ServerConfiguration configuration = config(true, List.of(), List.of("203.0.113.9"));
        UserDataService service = service(configuration);

        // The client sent "X-Forwarded-For: 127.0.0.1"; the trusted proxy
        // appended the real peer address: "127.0.0.1, 203.0.113.9".
        HttpServletRequest spoofed = request("127.0.0.1", "127.0.0.1, 203.0.113.9");
        assertEquals("203.0.113.9", service.remoteAddr(spoofed),
                "only the rightmost untrusted hop may be used");
        assertFalse(service.ipCheck("getOutputs", new byte[0], spoofed),
                "a spoofed leftmost loopback entry must not bypass the denylist");

        // And a spoofed validator address cannot be banned in place of the
        // real client.
        UserDataService clean = service(config(true, List.of(), List.of()));
        HttpServletRequest validatorSpoof = request("127.0.0.1", "203.0.113.5, 198.51.100.7");
        clean.calcDenied();
        for (int i = 0; i < 12; i++) {
            clean.addStatistcs("getOutputs", clean.remoteAddr(validatorSpoof));
        }
        clean.calcDenied();
        assertTrue(clean.denieds.contains("198.51.100.7"),
                "the real client behind the trusted proxy is rate-limited");
        assertFalse(clean.denieds.contains("203.0.113.5"),
                "an attacker-supplied validator address must not be banned");
    }
}
