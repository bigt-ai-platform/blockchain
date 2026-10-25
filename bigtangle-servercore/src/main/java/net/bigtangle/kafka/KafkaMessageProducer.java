package net.bigtangle.kafka;

import java.util.Properties;

import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.StringSerializer;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

import net.bigtangle.server.config.ServerConfiguration;

@Component
public class KafkaMessageProducer implements DisposableBean {

    private static final Logger log = LoggerFactory.getLogger(KafkaMessageProducer.class);

    /** Max kafka message (32 MB): a full batch block of PQ-signed transactions
     * must fit, or peers reject it and the mesh forks (see MAX_REQUEST_SIZE). */
    public static final int KAFKA_MAX_MESSAGE_BYTES = 32 * 1024 * 1024;

    @Autowired
    private KafkaConfiguration kafkaConfiguration;

    @Autowired
    private net.bigtangle.params.NetworkParameters networkParameters;

    @Autowired
    private KafkaSeedDiscovery seedDiscovery;

    @Autowired(required = false)
    private ServerConfiguration serverConfiguration;

    private KafkaProducer<String, byte[]> producer;
    private boolean enabled;

    /**
     * True when this node is explicitly P2P-only. {@code server.runKafkaStream}
     * is the chain's Kafka switch (RUN_KAFKA in the deploy scripts): with it
     * off, neither the streams nor the producer may start — otherwise a peer's
     * gossip advert of the broker list (KafkaSeedDiscovery.addDiscovered)
     * silently re-enables publishing on a chain that was meant to run without
     * Kafka.
     */
    private boolean disabled() {
        return serverConfiguration != null && !serverConfiguration.getRunKafkaStream();
    }

    @PostConstruct
    public void init() {
        if (disabled()) {
            enabled = false;
            log.info("Kafka disabled (server.runKafkaStream=false) — producer not started");
            return;
        }
        // Bootstrap from whatever is known now (config, DNS seeds). If nothing
        // is discovered yet, send() retries lazily — the seed refresher and
        // gossip adverts may find brokers later.
        ensureProducer();
    }

    private synchronized boolean ensureProducer() {
        if (disabled()) {
            enabled = false;
            return false;
        }
        if (producer != null) {
            return true;
        }
        String bs = kafkaConfiguration.getBootstrapServers();
        if (bs == null || bs.isBlank()) {
            bs = seedDiscovery.bootstrapServers();
        }
        if (bs == null || bs.isEmpty()) {
            enabled = false;
            return false;
        }
        Properties props = new Properties();
        props.setProperty(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bs);
        props.setProperty(ProducerConfig.ACKS_CONFIG, "all");
        props.setProperty(ProducerConfig.RETRIES_CONFIG, "3");
        props.setProperty(ProducerConfig.LINGER_MS_CONFIG, "5");
        props.setProperty(ProducerConfig.BATCH_SIZE_CONFIG, "65536");
        props.setProperty(ProducerConfig.COMPRESSION_TYPE_CONFIG, "lz4");
        // Kafka is an OPTIONAL accelerator: P2P already relays every block, tx
        // and vote. A broker hiccup must therefore never block the consensus /
        // save thread. send() is non-blocking, but it can still wait for
        // metadata up to max.block.ms — keep that far below a 12s slot.
        props.setProperty(ProducerConfig.MAX_BLOCK_MS_CONFIG, "250");
        props.setProperty(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, "5000");
        props.setProperty(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, "10000");
        // A batch block carries up to batch.txPerBlock PQ-signed transactions
        // (~6 KB each) — tens of MB. The 1 MB default silently fails the
        // publish, so peers NEVER receive the block: its transactions confirm
        // only on the creating node and the mesh forks permanently (measured:
        // 'Message larger than MAX_BLOCK_SIZE' on every peer while the builder
        // confirms its own chain). 32 MB covers a full batch block.
        props.setProperty(ProducerConfig.MAX_REQUEST_SIZE_CONFIG,
                String.valueOf(KAFKA_MAX_MESSAGE_BYTES));
        props.setProperty(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class.getName());
        props.setProperty(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class.getName());
        producer = new KafkaProducer<>(props);
        enabled = true;
        log.info("Kafka producer initialized, servers={}", bs);
        return true;
    }

    public boolean sendBlock(String blockHash, byte[] data) {
        return send(kafkaConfiguration.getBlockTopic(), blockHash, data);
    }

    public boolean sendTransaction(String txHash, byte[] data) {
        return send(kafkaConfiguration.getTransactionTopic(), txHash, data);
    }

    /** Attestations flow through Kafka so votes are never dropped under load. */
    public boolean sendAttestation(String validatorKeyHex, byte[] data) {
        return send(kafkaConfiguration.getAttestationTopic(), validatorKeyHex, data);
    }

    /**
     * Publish without waiting for the broker. P2P is the primary transport, so
     * a slow broker must not delay block relay or a vote by seconds (the old
     * blocking {@code send().get(5s)} could delay a slot). Delivery failures
     * are reported from the callback, rate-limited because a broker outage
     * would otherwise log once per block/tx/vote.
     */
    private boolean send(String topic, String key, byte[] data) {
        if (producer == null && !ensureProducer()) {
            return false; // still no brokers discovered
        }
        try {
            // Belt-and-braces chain stamp: the key prefix names the PRODUCING
            // chain so a consumer sharing the broker can drop foreign records
            // even if topics were misconfigured to overlap.
            String cid = networkParameters != null ? networkParameters.getChainId() : null;
            String stampedKey = (cid == null || cid.isBlank()) ? key : cid + ":" + key;
            ProducerRecord<String, byte[]> record = new ProducerRecord<>(topic, stampedKey, data);
            producer.send(record, (metadata, error) -> {
                if (error != null) {
                    logSendFailure(topic, key, error);
                }
            });
            return true;
        } catch (Exception e) {
            logSendFailure(topic, key, e);
            return false;
        }
    }

    private final java.util.concurrent.atomic.AtomicLong lastFailureLogMs =
            new java.util.concurrent.atomic.AtomicLong();

    private void logSendFailure(String topic, String key, Throwable error) {
        long now = System.currentTimeMillis();
        long last = lastFailureLogMs.get();
        if (now - last > 60_000 && lastFailureLogMs.compareAndSet(last, now)) {
            log.warn("Kafka send failed topic={} key={}: {} (further failures suppressed for 60s)",
                    topic, key, String.valueOf(error));
        } else {
            log.debug("Kafka send failed topic={} key={}: {}", topic, key,
                    String.valueOf(error));
        }
    }

    @Override
    public void destroy() {
        if (producer != null) {
            producer.close();
            log.info("Kafka producer closed");
        }
    }
}
