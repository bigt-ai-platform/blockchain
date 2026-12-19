package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import org.junit.jupiter.api.Test;

/**
 * C7: the unauthenticated gossip listener must bound connections per source IP
 * and in total, releasing a slot when a connection closes.
 */
class GossipConnectionCapsTest {

    private static boolean acquire(GossipProtocol gossip, String ip) throws Exception {
        Method m = GossipProtocol.class.getDeclaredMethod("tryAcquireConnection", String.class);
        m.setAccessible(true);
        return (boolean) m.invoke(gossip, ip);
    }

    private static void release(GossipProtocol gossip, String ip) throws Exception {
        Method m = GossipProtocol.class.getDeclaredMethod("releaseConnection", String.class);
        m.setAccessible(true);
        m.invoke(gossip, ip);
    }

    private static int staticInt(String name) throws Exception {
        Field f = GossipProtocol.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.getInt(null);
    }

    @Test
    void perIpConnectionCapRejectsAdditionalSocketsAndReleaseRestoresCapacity() throws Exception {
        GossipProtocol gossip = new GossipProtocol();
        int perIp = staticInt("GOSSIP_MAX_CONNECTIONS_PER_IP");
        String ip = "198.51.100.10";
        for (int i = 0; i < perIp; i++) {
            assertTrue(acquire(gossip, ip), "connection " + i + " must be admitted");
        }
        assertFalse(acquire(gossip, ip), "a socket above the per-IP cap must be rejected");
        release(gossip, ip);
        assertTrue(acquire(gossip, ip), "closing a connection frees its per-IP slot");
    }

    @Test
    void totalConnectionCapRejectsAdditionalSocketsAcrossAddresses() throws Exception {
        GossipProtocol gossip = new GossipProtocol();
        int total = staticInt("GOSSIP_MAX_CONNECTIONS");
        for (int i = 0; i < total; i++) {
            String ip = "198.51.100." + (i / 16) + "." + (i % 16);
            assertTrue(acquire(gossip, ip), "connection " + i + " must be admitted");
        }
        assertFalse(acquire(gossip, "203.0.113.250"),
                "a socket above the total cap must be rejected even from a fresh IP");
    }
}
