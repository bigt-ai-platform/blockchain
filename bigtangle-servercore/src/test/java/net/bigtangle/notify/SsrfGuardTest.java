package net.bigtangle.notify;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;

import org.junit.jupiter.api.Test;

public class SsrfGuardTest {

    @Test
    public void blocksPrivateAndSpecialIpv4() throws Exception {
        assertFalse(SsrfGuard.isPublic(InetAddress.getByName("0.0.0.0")));
        assertFalse(SsrfGuard.isPublic(InetAddress.getByName("127.0.0.1")));
        assertFalse(SsrfGuard.isPublic(InetAddress.getByName("10.1.2.3")));
        assertFalse(SsrfGuard.isPublic(InetAddress.getByName("172.16.0.1")));
        assertFalse(SsrfGuard.isPublic(InetAddress.getByName("192.168.1.1")));
        assertFalse(SsrfGuard.isPublic(InetAddress.getByName("169.254.169.254")));
        assertFalse(SsrfGuard.isPublic(InetAddress.getByName("100.64.0.1")));
        assertFalse(SsrfGuard.isPublic(InetAddress.getByName("192.0.2.1")));
        assertFalse(SsrfGuard.isPublic(InetAddress.getByName("198.18.0.1")));
        assertFalse(SsrfGuard.isPublic(InetAddress.getByName("224.0.0.1")));
        assertFalse(SsrfGuard.isPublic(InetAddress.getByName("255.255.255.255")));
        assertTrue(SsrfGuard.isPublic(InetAddress.getByName("8.8.8.8")));
        assertTrue(SsrfGuard.isPublic(InetAddress.getByName("1.1.1.1")));
    }

    @Test
    public void blocksPrivateAndSpecialIpv6() throws Exception {
        assertFalse(SsrfGuard.isPublic(InetAddress.getByName("::1")));
        assertFalse(SsrfGuard.isPublic(InetAddress.getByName("fe80::1")));
        assertFalse(SsrfGuard.isPublic(InetAddress.getByName("fc00::1")));
        assertFalse(SsrfGuard.isPublic(InetAddress.getByName("fd12:3456::1")));
        assertFalse(SsrfGuard.isPublic(InetAddress.getByName("2001:db8::1")));
        assertTrue(SsrfGuard.isPublic(InetAddress.getByName("2001:4860:4860::8888")));
    }

    @Test
    public void urlPolicyRejectsUnsafeDestinations() {
        SsrfGuard guard = new SsrfGuard(false, false);
        assertThrows(InvalidCallbackUrlException.class, () -> guard.validate("http://8.8.8.8/hook"));
        assertThrows(InvalidCallbackUrlException.class, () -> guard.validate("https://127.0.0.1/hook"));
        assertThrows(InvalidCallbackUrlException.class, () -> guard.validate("https://10.0.0.5/hook"));
        assertThrows(InvalidCallbackUrlException.class,
                () -> guard.validate("https://169.254.169.254/latest/meta-data"));
        assertThrows(InvalidCallbackUrlException.class, () -> guard.validate("https://localhost/hook"));
        assertThrows(InvalidCallbackUrlException.class, () -> guard.validate("https://[::1]/hook"));
        assertThrows(InvalidCallbackUrlException.class,
                () -> guard.validate("https://metadata.google.internal/hook"));
        assertThrows(InvalidCallbackUrlException.class,
                () -> guard.validate("https://user:pass@8.8.8.8/hook"));
        assertThrows(InvalidCallbackUrlException.class, () -> guard.validate("not a url"));
        assertDoesNotThrow(() -> guard.validate("https://8.8.8.8/hook"));
        assertDoesNotThrow(() -> guard.validate("https://[2001:4860:4860::8888]/hook"));
    }

    @Test
    public void testModeAllowsHttpAndPrivateOnlyWhenExplicit() {
        SsrfGuard dev = new SsrfGuard(true, true);
        assertDoesNotThrow(() -> dev.validate("http://127.0.0.1:8099/hook"));
    }
}
