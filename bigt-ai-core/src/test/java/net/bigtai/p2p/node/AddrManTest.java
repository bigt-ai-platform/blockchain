package net.bigtai.p2p.node;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import net.bigtai.p2p.wire.NetAddress;

class AddrManTest {

    private static NetAddress address(int lastOctet, int port) {
        return NetAddress.fromHost("10.1.0." + lastOctet, port);
    }

    @Test
    void addIsIdempotentAndEntriesAreReadable() {
        AddrMan addrMan = new AddrMan(8, 4, 8);
        NetAddress a = address(1, 30318);
        assertTrue(addrMan.add(a));
        assertFalse(addrMan.add(a));
        assertEquals(1, addrMan.size());
        assertTrue(addrMan.contains(a));
        assertEquals(1, addrMan.entries(10).size());
        assertEquals(a, addrMan.entries(10).get(0));
    }

    @Test
    void correspondingSourceBucketsAreDistinct() {
        AddrMan addrMan = new AddrMan(64, 8, 8);
        NetAddress a = address(2, 30318);
        assertTrue(addrMan.add(a, "10.1"));
        assertFalse(addrMan.add(a, "10.2"));
        assertEquals(1, addrMan.size());
    }

    @Test
    void markTriedMovesTheAddressToTheTriedTable() {
        AddrMan addrMan = new AddrMan(8, 4, 8);
        NetAddress a = address(3, 30318);
        addrMan.add(a);
        addrMan.markTried(a);
        assertEquals(1, addrMan.size());
        assertTrue(addrMan.contains(a));
        // Adding the same address again stays a no-op after promotion.
        assertFalse(addrMan.add(a));
        assertEquals(1, addrMan.size());
    }

    @Test
    void bucketOverflowEvictsWithinTheBucket() {
        AddrMan addrMan = new AddrMan(1, 1, 2);
        NetAddress first = address(4, 30318);
        NetAddress second = address(5, 30318);
        NetAddress third = address(6, 30318);
        addrMan.add(first);
        addrMan.add(second);
        addrMan.add(third);
        assertEquals(2, addrMan.size());
        assertFalse(addrMan.contains(first));
        assertTrue(addrMan.contains(second));
        assertTrue(addrMan.contains(third));
    }

    @Test
    void entriesRespectTheLimitAndTriedFirst() {
        AddrMan addrMan = new AddrMan(8, 4, 8);
        NetAddress tried = address(7, 30318);
        NetAddress fresh = address(8, 30318);
        addrMan.add(tried);
        addrMan.markTried(tried);
        addrMan.add(fresh);
        assertEquals(1, addrMan.entries(1).size());
        assertEquals(tried, addrMan.entries(1).get(0));
    }

    @Test
    void ipv4GroupIsSlash16() {
        assertEquals("10.1", AddrMan.group(address(9, 1)));
        assertEquals("127.0", AddrMan.group(NetAddress.fromHost("127.0.0.1", 1)));
    }

    @Test
    void linesRoundTripThroughPersistence() {
        AddrMan addrMan = new AddrMan(8, 4, 8);
        NetAddress a = address(10, 31318);
        NetAddress b = address(11, 31318);
        addrMan.add(a);
        addrMan.markTried(b);
        java.util.List<String> lines = addrMan.toLines();
        assertEquals(2, lines.size());

        AddrMan restored = new AddrMan(8, 4, 8);
        assertEquals(2, restored.addLines(lines));
        assertTrue(restored.contains(a));
        assertTrue(restored.contains(b));
        assertEquals(0, restored.addLines(lines));
        assertEquals(0, restored.addLines(java.util.List.of("# comment", "bad", "1.2.3.4:notaport")));
    }

    @Test
    void unspecifiedPortAddressesAreRejected() {
        AddrMan addrMan = new AddrMan(8, 4, 8);
        assertFalse(addrMan.add(NetAddress.unspecified()));
        assertEquals(0, addrMan.size());
    }
    @Test
    void nonRoutableAddressesAreRejectedByAddAndMarkTried() {
        AddrMan addrMan = new AddrMan(8, 4, 8);
        String[] bad = {
                "0.0.0.0", "127.0.0.1", "169.254.1.1", "224.0.0.1", "239.1.2.3",
                "192.0.0.8", "198.18.0.1", "::", "::1", "ff02::1", "fe80::1"
        };
        for (String host : bad) {
            NetAddress a = NetAddress.fromHost(host, 30318);
            assertFalse(AddrMan.isRoutable(a), host + " must not be routable");
            assertFalse(addrMan.add(a), host + " must not enter the new table");
            addrMan.markTried(a);
            assertFalse(addrMan.contains(a), host + " must not enter the tried table");
        }
        assertEquals(0, addrMan.size());
        // Private RFC1918 space stays allowed: production meshes use private networks.
        assertTrue(AddrMan.isRoutable(NetAddress.fromHost("10.1.2.3", 30318)));
        assertTrue(AddrMan.isRoutable(NetAddress.fromHost("192.168.1.2", 30318)));
        assertTrue(AddrMan.isRoutable(NetAddress.fromHost("fd00::1", 30318)));
    }
}
