package net.bigtangle.health;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;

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

    @Test
    public void attestationTopicIsRequired() {
        KafkaConfiguration cfg = new KafkaConfiguration();
        KafkaTopicsHealthIndicator indicator = new KafkaTopicsHealthIndicator(cfg);

        Set<String> foundWithoutAttestations = new HashSet<>();
        foundWithoutAttestations.add(cfg.getBlockTopic());
        foundWithoutAttestations.add(cfg.getTransactionTopic());

        assertEquals(Set.of(cfg.getAttestationTopic()),
                indicator.missingTopics(foundWithoutAttestations),
                "a node without the attestations topic cannot finalize and must not report healthy");
        assertTrue(indicator.requiredTopics().contains(cfg.getAttestationTopic()));
        assertTrue(indicator.missingTopics(indicator.requiredTopics()).isEmpty());
    }
}
