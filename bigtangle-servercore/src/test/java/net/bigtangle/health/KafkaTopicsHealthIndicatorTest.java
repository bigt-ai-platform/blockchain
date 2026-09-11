package net.bigtangle.health;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

import net.bigtangle.kafka.KafkaConfiguration;

/**
 * With kafka disabled (no bootstrap servers) the topics indicator must report
 * UP instead of throwing on the absent AdminClient — this is what backs
 * /actuator/health on kafka-less nodes.
 */
public class KafkaTopicsHealthIndicatorTest {

    @Test
    public void kafkaOffReportsUp() {
        KafkaConfiguration cfg = new KafkaConfiguration();
        cfg.setBootstrapServers("");
        assertEquals(Status.UP, new KafkaTopicsHealthIndicator(cfg).health().getStatus());
    }

    @Test
    public void kafkaUnsetReportsUp() {
        assertEquals(Status.UP, new KafkaTopicsHealthIndicator(new KafkaConfiguration()).health().getStatus());
    }
}
