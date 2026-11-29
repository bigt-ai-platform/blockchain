package net.bigtai.notify;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Configuration for the payment notification (webhook) service.
 *
 * <p>Disabled by default: every notifier bean is guarded by
 * {@code notify.enabled=true} so the chain servers never open outbound HTTP
 * unless an operator explicitly turns this on. The standalone worker sets it in
 * its own {@code application.yml}.
 *
 * <p>See {@code docs/payment-notifications.md} for the security model.
 */
@ConfigurationProperties(prefix = "notify")
public class NotifyProperties {

    /** Master switch. Off in every chain server unless explicitly enabled. */
    private boolean enabled = false;

    /** {@code worker} (standalone) or {@code embedded} (inside a chain server). */
    private String mode = "worker";

    /** Chain label reported in the callback payload (L0, PAYMENT, ...). */
    private String chain = "L0";

    /** {@code Mainnet} or {@code Test}; selects address encoding parameters. */
    private String net = "Mainnet";

    /**
     * Master key used to derive each subscription's webhook secret:
     * {@code secret = HMAC-SHA256(masterKey, subscriptionId)}. Required when
     * {@link #requireSignature} is true; ignored otherwise.
     */
    private String hmacMasterKey = "";

    /**
     * Require HMAC-SHA256 callback signatures. Default false: the receiver is
     * expected to verify the payment against the chain itself. When true,
     * {@link #hmacMasterKey} is required and every node of the chain must use
     * the same value.
     */
    private boolean requireSignature = false;

    /** Allow plain-HTTP callback URLs. Off by default: callbacks carry payment data. */
    private boolean allowHttpCallbacks = false;

    /**
     * Allow callbacks to private/loopback/link-local addresses. Off by default;
     * only for local development. Never enable on a validator or a host that can
     * reach the node's own admin/metrics endpoints.
     */
    private boolean allowPrivateNetworks = false;

    /** Create the notification_* tables on startup. */
    private boolean createTables = true;

    /** Scanner + dispatcher tick. */
    private int pollIntervalMs = 2000;

    /** Active subscriptions processed per tick. */
    private int scanBatchSize = 200;

    /** Global cap on transactions examined per scan tick (backpressure). */
    private int scanTxBudget = 2000;

    /** Deliveries claimed per tick. */
    private int deliveryBatchSize = 50;

    /** Outbound HTTP worker threads. Kept off the scanner thread. */
    private int deliveryThreads = 8;

    /** Max in-flight deliveries to one callback host. */
    private int perHostConcurrency = 4;

    /** Give up after this many attempts (terminal FAILED). */
    private int maxAttempts = 12;

    private int connectTimeoutMs = 5000;
    private int readTimeoutMs = 10000;

    /** Max response body bytes we are willing to read; the body is never trusted. */
    private int maxResponseBytes = 8192;

    private int maxSubscriptionsPerAddress = 10;
    private int maxSubscriptionsPerPubkey = 50;

    /** Registration rate limit per source IP. */
    private int registrationPerMinutePerIp = 30;

    /** Accepted clock skew for the signed registration timestamp. */
    private long registrationProofMaxSkewSeconds = 300;

    /** New address subscriptions start at the current finalized height by default. */
    private boolean includeHistoryDefault = false;

    /** Cache the persisted Casper finalized checkpoint for this long. */
    private long finalityCacheMs = 5000;

    /** Deactivate a subscription after this many consecutive failed deliveries. */
    private int deactivateAfterFailures = 20;

    private String userAgent = "bigtangle-notifier/1.0";

    /** Retry schedule in seconds; the last value repeats. */
    private int[] retryBackoffSeconds = { 60, 300, 1800, 7200, 21600, 86400 };

    /** A DELIVERING row older than this is assumed crashed and requeued. */
    private long staleDeliveryMs = 120000;

    /** Hard cap on a callback payload. */
    private int maxEventBytes = 65536;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getMode() {
        return mode;
    }

    public void setMode(String mode) {
        this.mode = mode;
    }

    public String getChain() {
        return chain;
    }

    public void setChain(String chain) {
        this.chain = chain;
    }

    public String getNet() {
        return net;
    }

    public void setNet(String net) {
        this.net = net;
    }

    public String getHmacMasterKey() {
        return hmacMasterKey;
    }

    public void setHmacMasterKey(String hmacMasterKey) {
        this.hmacMasterKey = hmacMasterKey;
    }

    public boolean isRequireSignature() {
        return requireSignature;
    }

    public void setRequireSignature(boolean requireSignature) {
        this.requireSignature = requireSignature;
    }

    public boolean isAllowHttpCallbacks() {
        return allowHttpCallbacks;
    }

    public void setAllowHttpCallbacks(boolean allowHttpCallbacks) {
        this.allowHttpCallbacks = allowHttpCallbacks;
    }

    public boolean isAllowPrivateNetworks() {
        return allowPrivateNetworks;
    }

    public void setAllowPrivateNetworks(boolean allowPrivateNetworks) {
        this.allowPrivateNetworks = allowPrivateNetworks;
    }

    public boolean isCreateTables() {
        return createTables;
    }

    public void setCreateTables(boolean createTables) {
        this.createTables = createTables;
    }

    public int getPollIntervalMs() {
        return pollIntervalMs;
    }

    public void setPollIntervalMs(int pollIntervalMs) {
        this.pollIntervalMs = pollIntervalMs;
    }

    public int getScanBatchSize() {
        return scanBatchSize;
    }

    public void setScanBatchSize(int scanBatchSize) {
        this.scanBatchSize = scanBatchSize;
    }

    public int getScanTxBudget() {
        return scanTxBudget;
    }

    public void setScanTxBudget(int scanTxBudget) {
        this.scanTxBudget = scanTxBudget;
    }

    public int getDeliveryBatchSize() {
        return deliveryBatchSize;
    }

    public void setDeliveryBatchSize(int deliveryBatchSize) {
        this.deliveryBatchSize = deliveryBatchSize;
    }

    public int getDeliveryThreads() {
        return deliveryThreads;
    }

    public void setDeliveryThreads(int deliveryThreads) {
        this.deliveryThreads = deliveryThreads;
    }

    public int getPerHostConcurrency() {
        return perHostConcurrency;
    }

    public void setPerHostConcurrency(int perHostConcurrency) {
        this.perHostConcurrency = perHostConcurrency;
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }

    public void setMaxAttempts(int maxAttempts) {
        this.maxAttempts = maxAttempts;
    }

    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public void setConnectTimeoutMs(int connectTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
    }

    public int getReadTimeoutMs() {
        return readTimeoutMs;
    }

    public void setReadTimeoutMs(int readTimeoutMs) {
        this.readTimeoutMs = readTimeoutMs;
    }

    public int getMaxResponseBytes() {
        return maxResponseBytes;
    }

    public void setMaxResponseBytes(int maxResponseBytes) {
        this.maxResponseBytes = maxResponseBytes;
    }

    public int getMaxSubscriptionsPerAddress() {
        return maxSubscriptionsPerAddress;
    }

    public void setMaxSubscriptionsPerAddress(int maxSubscriptionsPerAddress) {
        this.maxSubscriptionsPerAddress = maxSubscriptionsPerAddress;
    }

    public int getMaxSubscriptionsPerPubkey() {
        return maxSubscriptionsPerPubkey;
    }

    public void setMaxSubscriptionsPerPubkey(int maxSubscriptionsPerPubkey) {
        this.maxSubscriptionsPerPubkey = maxSubscriptionsPerPubkey;
    }

    public int getRegistrationPerMinutePerIp() {
        return registrationPerMinutePerIp;
    }

    public void setRegistrationPerMinutePerIp(int registrationPerMinutePerIp) {
        this.registrationPerMinutePerIp = registrationPerMinutePerIp;
    }

    public long getRegistrationProofMaxSkewSeconds() {
        return registrationProofMaxSkewSeconds;
    }

    public void setRegistrationProofMaxSkewSeconds(long registrationProofMaxSkewSeconds) {
        this.registrationProofMaxSkewSeconds = registrationProofMaxSkewSeconds;
    }

    public boolean isIncludeHistoryDefault() {
        return includeHistoryDefault;
    }

    public void setIncludeHistoryDefault(boolean includeHistoryDefault) {
        this.includeHistoryDefault = includeHistoryDefault;
    }

    public long getFinalityCacheMs() {
        return finalityCacheMs;
    }

    public void setFinalityCacheMs(long finalityCacheMs) {
        this.finalityCacheMs = finalityCacheMs;
    }

    public int getDeactivateAfterFailures() {
        return deactivateAfterFailures;
    }

    public void setDeactivateAfterFailures(int deactivateAfterFailures) {
        this.deactivateAfterFailures = deactivateAfterFailures;
    }

    public String getUserAgent() {
        return userAgent;
    }

    public void setUserAgent(String userAgent) {
        this.userAgent = userAgent;
    }

    public int[] getRetryBackoffSeconds() {
        return retryBackoffSeconds;
    }

    public void setRetryBackoffSeconds(int[] retryBackoffSeconds) {
        this.retryBackoffSeconds = retryBackoffSeconds;
    }

    public long getStaleDeliveryMs() {
        return staleDeliveryMs;
    }

    public void setStaleDeliveryMs(long staleDeliveryMs) {
        this.staleDeliveryMs = staleDeliveryMs;
    }

    public int getMaxEventBytes() {
        return maxEventBytes;
    }

    public void setMaxEventBytes(int maxEventBytes) {
        this.maxEventBytes = maxEventBytes;
    }
}
