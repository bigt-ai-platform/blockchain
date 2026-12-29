package net.bigtai.kafka;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import net.bigtai.params.NetworkParameters;

@Component
@ConfigurationProperties(prefix = "kafka")
public class KafkaConfiguration {

    public static final String DEFAULT_BLOCK_TOPIC = "bigtangle-blocks";
    public static final String DEFAULT_TRANSACTION_TOPIC = "bigtangle-transactions";
    public static final String DEFAULT_ATTESTATION_TOPIC = "bigtangle-attestations";

    private String bootstrapServers;
    private String consumerIdSuffix;
    // Explicit overrides (kafka.blockTopic=…). When unset the topic defaults to
    // "<base>-<chainId>" so co-hosted layer chains sharing one broker never
    // consume each other's blocks/txs/attestations.
    private String blockTopic;
    private String transactionTopic;
    private String attestationTopic;

    /**
     * R9 floor-aligned consumer-group offset bootstrap mode at stream start.
     * Defaults to {@link FloorOffsetBootstrapMode#DISABLED}, so no AdminClient
     * is created and the existing {@code auto.offset.reset=earliest} plus
     * deterministic replay guards remain the safe fallback unless an operator
     * explicitly enables the bootstrap.
     */
    private FloorOffsetBootstrapMode floorOffsetBootstrapMode =
            FloorOffsetBootstrapMode.DISABLED;

    /** Policy applied when the bootstrap is in {@code ENFORCE} mode. */
    private KafkaFloorOffsetBootstrap.Policy floorOffsetBootstrapPolicy =
            KafkaFloorOffsetBootstrap.Policy.RESET_TO_FLOOR;

    public enum FloorOffsetBootstrapMode {
        /** Do not touch consumer-group offsets; no admin client is created. */
        DISABLED,
        /** Read committed offsets and log would-be resets without writing. */
        DRY_RUN,
        /** Align committed offsets to the floor and refuse on failure. */
        ENFORCE
    }

    // Optional: absent only in bare unit tests; the resolved topics then fall
    // back to the unsuffixed base name. Package-private for same-package tests.
    @Autowired(required = false)
    NetworkParameters networkParameters;

    private String chainTopic(String configured, String base) {
        if (configured != null && !configured.isBlank()) return configured;
        String chainId = networkParameters != null ? networkParameters.getChainId() : null;
        return (chainId == null || chainId.isBlank()) ? base : base + "-" + chainId;
    }

    public String getBootstrapServers() {
        return bootstrapServers;
    }

    public void setBootstrapServers(String bootstrapServers) {
        this.bootstrapServers = bootstrapServers;
    }

    public String getConsumerIdSuffix() {
        return consumerIdSuffix;
    }

    public void setConsumerIdSuffix(String consumerIdSuffix) {
        this.consumerIdSuffix = consumerIdSuffix;
    }

    public String getBlockTopic() {
        return chainTopic(blockTopic, DEFAULT_BLOCK_TOPIC);
    }

    public void setBlockTopic(String blockTopic) {
        this.blockTopic = blockTopic;
    }

    public String getTransactionTopic() {
        return chainTopic(transactionTopic, DEFAULT_TRANSACTION_TOPIC);
    }

    public void setTransactionTopic(String transactionTopic) {
        this.transactionTopic = transactionTopic;
    }

    public String getAttestationTopic() {
        return chainTopic(attestationTopic, DEFAULT_ATTESTATION_TOPIC);
    }

    public void setAttestationTopic(String attestationTopic) {
        this.attestationTopic = attestationTopic;
    }

    public FloorOffsetBootstrapMode getFloorOffsetBootstrapMode() {
        return floorOffsetBootstrapMode;
    }

    public void setFloorOffsetBootstrapMode(FloorOffsetBootstrapMode floorOffsetBootstrapMode) {
        this.floorOffsetBootstrapMode = floorOffsetBootstrapMode == null
                ? FloorOffsetBootstrapMode.DISABLED : floorOffsetBootstrapMode;
    }

    /**
     * Convenience string setter accepting {@code disabled}, {@code dry-run}
     * and {@code enforce} (hyphen/underscore/case insensitive).
     */
    public void setFloorOffsetBootstrap(String mode) {
        if (mode == null || mode.isBlank()) {
            this.floorOffsetBootstrapMode = FloorOffsetBootstrapMode.DISABLED;
            return;
        }
        String normalized = mode.trim().toLowerCase().replace('-', '_');
        this.floorOffsetBootstrapMode = switch (normalized) {
            case "dry_run", "dryrun", "dry" -> FloorOffsetBootstrapMode.DRY_RUN;
            case "enforce", "enabled", "on", "true" -> FloorOffsetBootstrapMode.ENFORCE;
            default -> FloorOffsetBootstrapMode.DISABLED;
        };
    }

    public String getFloorOffsetBootstrap() {
        return floorOffsetBootstrapMode.name().toLowerCase().replace('_', '-');
    }

    public KafkaFloorOffsetBootstrap.Policy getFloorOffsetBootstrapPolicy() {
        return floorOffsetBootstrapPolicy;
    }

    public void setFloorOffsetBootstrapPolicy(
            KafkaFloorOffsetBootstrap.Policy floorOffsetBootstrapPolicy) {
        this.floorOffsetBootstrapPolicy = floorOffsetBootstrapPolicy == null
                ? KafkaFloorOffsetBootstrap.Policy.RESET_TO_FLOOR : floorOffsetBootstrapPolicy;
    }

    /** String-friendly policy setter ({@code reset}, {@code refuse}, {@code fallback}). */
    public void setFloorOffsetBootstrapPolicyName(String policy) {
        if (policy == null || policy.isBlank()) {
            this.floorOffsetBootstrapPolicy = KafkaFloorOffsetBootstrap.Policy.RESET_TO_FLOOR;
            return;
        }
        String normalized = policy.trim().toLowerCase().replace('-', '_');
        this.floorOffsetBootstrapPolicy = switch (normalized) {
            case "refuse", "refuse_if_below_floor" ->
                    KafkaFloorOffsetBootstrap.Policy.REFUSE_IF_BELOW_FLOOR;
            case "fallback", "unbound_fallback" ->
                    KafkaFloorOffsetBootstrap.Policy.UNBOUND_FALLBACK;
            default -> KafkaFloorOffsetBootstrap.Policy.RESET_TO_FLOOR;
        };
    }

    @Override
    public String toString() {
        return "KafkaConfiguration [bootstrapServers=" + bootstrapServers
                + ", consumerIdSuffix=" + consumerIdSuffix
                + ", blockTopic=" + getBlockTopic()
                + ", transactionTopic=" + getTransactionTopic()
                + ", attestationTopic=" + getAttestationTopic()
                + ", floorOffsetBootstrapMode=" + floorOffsetBootstrapMode
                + ", floorOffsetBootstrapPolicy=" + floorOffsetBootstrapPolicy + "]";
    }
}
