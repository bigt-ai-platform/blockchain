package net.bigtai.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

/**
 * 2026-12-22 item 24: gossip Kafka adverts cannot eclipse a configured broker
 * set, and accepted endpoints are validated and bounded.
 */
class KafkaSeedDiscoveryHardeningTest {

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }

    @Test
    void configuredBrokersIgnoreGossipAdverts() throws Exception {
        KafkaSeedDiscovery discovery = new KafkaSeedDiscovery();
        discovery.addDiscovered("broker-a:9092");
        set(discovery, "operatorOrDnsTrusted", true);
        discovery.addGossipAdvertised("evil:9092");
        assertEquals("broker-a:9092", discovery.bootstrapServers());
    }

    @Test
    void emptyConfigAcceptsOnlyValidBoundedAdverts() throws Exception {
        KafkaSeedDiscovery discovery = new KafkaSeedDiscovery();
        discovery.addGossipAdvertised("good:9092", "http://evil:9092",
                "bad port", "bad:99999", "also-good", "bad:abc", "bad:12:9092");
        String servers = discovery.bootstrapServers();
        assertTrue(servers.contains("good:9092"));
        assertTrue(servers.contains("also-good"));
        assertFalse(servers.contains("evil"));
        assertFalse(servers.contains("bad"));
        assertEquals(2, servers.split(",").length);

        String[] many = new String[200];
        Arrays.setAll(many, i -> "broker-" + i + ":9092");
        discovery.addGossipAdvertised(many);
        assertTrue(discovery.bootstrapServers().split(",").length <= 64,
                "discovered broker set must stay bounded");
    }
}
