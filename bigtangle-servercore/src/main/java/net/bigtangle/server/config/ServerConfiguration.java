/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtangle.server.config;

/**
 * Central configuration class for Bigtangle server settings. Contains properties
 * for:
 * <ul>
 *   <li>Network configuration (port, net type, URLs)</li>
 *   <li>Server mode and version control</li>
 *   <li>Permission and access control settings</li>
 *   <li>Database and storage configuration</li>
 *   <li>Blockchain synchronization parameters</li>
 *   <li>Security and IP filtering</li>
 *   <li>Performance tuning parameters</li>
 * </ul>
 * 
 * <p>Configuration properties are loaded from application.yml using Spring Boot's
 * {@code @ConfigurationProperties} mechanism with prefix "server".</p>
 * 
 * <p>Example configuration in application.yml:
 * <pre>
 * server:
 *   port: 8088
 *   net: test
 *   mineraddress: mxyz...
 *   maxsearchblocks: 5000
 *   checkpoint: 50000
 * </pre>
 * </p>
 */

import java.util.ArrayList;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;

import net.bigtangle.core.Block;
import net.bigtangle.utils.OkHttp3Util;
 
@Component
@ConfigurationProperties(prefix = "server")
public class ServerConfiguration {

    private static final Logger logger = LoggerFactory.getLogger(ServerConfiguration.class);

    /** Well-known development default DB password (must never run on Mainnet). */
    private static final String DEFAULT_DB_PASSWORD = "test1234";
    /** Well-known development default keystore password (must never run on Mainnet). */
    private static final String DEFAULT_KEYSTORE_PASSWORD = "changeit";

    /**
     * API key guarding the sensitive PoS endpoints (stakeDeposit,
     * activateValidator, processWithdrawal, setValidatorKey). When blank the
     * endpoints are open (backwards-compatible test behavior); on Mainnet the
     * key MUST be set — see {@link #warnOnInsecureMainnetDefaults()}.
     */
    private String apiKey;

    @Value("${server.ssl.enabled:false}")
    private boolean sslEnabled;

    @Value("${server.ssl.key-store-password:changeit}")
    private String keystorePassword;

    @Value("${db.password:test1234}")
    private String dbPassword;

    /**
     * Loud startup warnings for insecure settings on Mainnet. Warnings only —
     * a legacy deployment may intentionally run without TLS behind a trusted
     * reverse proxy — but every one of these is a launch blocker for a public
     * node.
     */
    @PostConstruct
    public void warnOnInsecureMainnetDefaults() {
        if (net == null || !net.equalsIgnoreCase("Mainnet")) {
            return;
        }
        if (apiKey == null || apiKey.isBlank()) {
            logger.warn("SECURITY: server.apiKey is not set on Mainnet — stakeDeposit/"
                    + "activateValidator/processWithdrawal/setValidatorKey are reachable "
                    + "without an API key. Set server.apiKey and send it in the X-Api-Key header.");
        }
        if (!sslEnabled) {
            logger.warn("SECURITY: TLS is disabled on Mainnet (server.ssl.enabled=false) — "
                    + "requests including the X-Api-Key travel in cleartext. Enable SSL or front "
                    + "the API with a TLS-terminating proxy.");
        }
        if (DEFAULT_DB_PASSWORD.equals(dbPassword)) {
            logger.warn("SECURITY: the PostgreSQL password is the well-known default '{}' — "
                    + "set db.password to a deployment-specific value.", DEFAULT_DB_PASSWORD);
        }
        if (sslEnabled && DEFAULT_KEYSTORE_PASSWORD.equals(keystorePassword)) {
            logger.warn("SECURITY: the TLS keystore uses the well-known default password '{}' — "
                    + "set server.ssl.key-store-password (KEYSTOREPW).", DEFAULT_KEYSTORE_PASSWORD);
        }
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    /** 
     * Identifier for this server when making requests to other nodes.
     * Used in peer-to-peer communication and seed synchronization.
     */
    private String requester;

    /**
     * bigtangle-seeds discovery registry settings ({@code server.seeds.*}). When
     * {@code server.requester} is blank the node discovers peers per chain from
     * these registries and can self-register here.
     */
    private Seeds seeds = new Seeds();

    /**
     * Network port the server listens on for incoming connections.
     * Default is typically 8088 for testnet, 8080 for mainnet.
     */
    private String port;

    /**
     * Network type - either "main" for mainnet or "test" for testnet.
     * Determines which blockchain network the server connects to.
     */
    private String net;

    /**
     * Chain identifier for this node. Defaults to the network-specific chain
     * (e.g. "L0", "ordermatch"). Can be overridden so an L1 node operates on
     * the shared Layer-0 chain (used by the remote integration tests).
     */
    private String chain;

    /**
     * Single-proposer election for this chain (consensus; see
     * {@link net.bigtangle.params.NetworkParameters#isSingleProposer()}). Set on
     * chains deployed with one proposer (L1-SOCIAL). Must be identical on every
     * node of the chain.
     */
    @Value("${pos.singleProposer:false}")
    private boolean singleProposer;

    public boolean isSingleProposer() {
        return singleProposer;
    }

    /**
     * Chain epoch from which the correlation-penalty slashing schedule (and the
     * refund lock that enforces the forced exit) applies. CONSENSUS PARAMETER:
     * it must be identical on every node of a chain.
     *
     * <p>
     * Default 0 is correct for a chain at genesis. An ALREADY-RUNNING L0 must
     * set this above its current tip before upgrading, otherwise replaying a
     * historical SLASHING block re-scores it under the new schedule and the
     * nodes diverge.
     */
    @Value("${pos.correlationSlashingActivationEpoch:0}")
    private long correlationSlashingActivationEpoch;

    public long getCorrelationSlashingActivationEpoch() {
        return correlationSlashingActivationEpoch;
    }

    public void setCorrelationSlashingActivationEpoch(long epoch) {
        this.correlationSlashingActivationEpoch = epoch;
    }

    /**
     * Prints the consensus parameters that must be IDENTICAL on every node of a
     * chain, so an operator can diff the effective values across nodes instead
     * of inferring them from config files.
     */
    @PostConstruct
    public void logConsensusParameters() {
        logger.info("POS: correlation-slashing activation epoch = {} (0 = active from genesis; an "
                + "already-running L0 must set pos.correlationSlashingActivationEpoch strictly ABOVE "
                + "its current chain epoch, identically on every node, before upgrading)",
                correlationSlashingActivationEpoch);
    }

    /** Base URL for this server's API endpoints */
    private String serverurl;

    /** 
     * Whether the server operates in permissioned mode, requiring
     * explicit access grants for certain operations.
     */
    private Boolean permissioned=false;
    
    /** 
     * Admin account identifier for permissioned operations.
     * Required when permissioned=true.
     */
    private String permissionadmin;
    
    /** 
     * Whether to only process blocks created by this server.
     * Used in private network configurations.
     */
    private Boolean myserverblockOnly = false;
    
    /** 
     * Maximum number of blocks to search when processing requests.
     * Affects performance of historical queries.
     */
    private long maxsearchblocks = 5000;
  
    /** 
     * Service readiness flag. When false, the server will not
     * process requests until initialization is complete.
     */
    private volatile Boolean serviceReady = false;

    /**
     * Highest FINALIZED reward-chain length advertised by any sync peer, or -1
     * when unknown. Refreshed by
     * {@code SyncBlockService.getMaxPeerFinalizedChainLength()} during
     * init/readiness probing.
     *
     * <p>Used by proposer-election bootstrap: while this node's CONFIRMED tip is
     * below the peers' finalized checkpoint the node has not caught up, so its
     * locally finalized selection seed is NOT the mesh's seed (finality has not
     * converged) and strict finalized-seeded election would reject every honest
     * foreign beacon while replaying history. {@code ServiceBaseCheck
     * .finalizedSelectionSeedIsChainFact} keeps the bootstrap window open until
     * the local tip reaches this value.
     */
    private volatile long peerFinalizedChainLength = -1;

    public long getPeerFinalizedChainLength() {
        return peerFinalizedChainLength;
    }

    public void setPeerFinalizedChainLength(long peerFinalizedChainLength) {
        this.peerFinalizedChainLength = peerFinalizedChainLength;
    }

    /** 
     * Whether to create database tables on startup.
     * Set to false in production to prevent accidental schema changes.
     */
    private Boolean createtable = true;
    
    /** 
     * Whether to enable Kafka stream processing for blockchain events.
     * Required for real-time analytics and monitoring.
     */
    private Boolean runKafkaStream = false;

    /**
     * Maximum number of transactions admitted to the mempool.  When the
     * mempool is at capacity, new submissions are rejected with
     * {@code MempoolFullException} instead of being queued: an unbounded
     * backlog makes every beacon-connect cycle slower (validation work scales
     * with the unconfirmed set) and collapses throughput under sustained
     * overload.  Shedding load at the edge keeps the confirm path bounded.
     */
    /**
     * Submission admission bound. Must stay close to what the confirmation
     * pipeline actually drains per couple of slots: a bound far above the
     * confirm rate lets bursts pile up minutes of backlog, starving follower
     * validators into quorum loss (whole-mesh stall). Override for bigger
     * meshes via --server.mempoolMaxTx.
     */
    private int mempoolMaxTx = 4_000;

    /** 
     * Block interval for creating checkpoints.
     * Checkpoints improve synchronization performance and security.
     */
    private Long checkpoint=50000L ;
    
    /** 
     * Number of blocks to synchronize in each batch during initial sync.
     * Affects synchronization speed and resource usage.
     */
    private int syncblocks=500;
  

    /** 
     * Network timeout in minutes for peer-to-peer communication.
     * Prevents stalled connections from consuming resources.
     */
    private  long timeoutMinute = OkHttp3Util.timeoutMinute;
    
    /** 
     * Server operation mode - either "fullnode" (stores all data) or
     * "fullpruned" (periodically cleans up old data).
     */
    private String servermode="fullnode";

    /** In fullpruned mode: chain lengths below the finalized checkpoint whose block bytes are kept. */
    private long pruneKeepChainLength = 2000;
    

    
    /** 
     * List of denied IP addresses for connection filtering.
     * Used when ipcheck is enabled.
     */
    private List<String> deniedIPlist = new ArrayList<>();
    
    /** 
     * Whether to enable IP address filtering for incoming connections.
     * When true, uses allowIPlist and deniedIPlist for access control.
     */
    private Boolean ipcheck = false;
    
    /** 
     * List of always-allowed IP addresses, bypassing other filters.
     * Used when ipcheck is enabled.
     */
    private List<String> allowIPlist = new ArrayList<>();
    
    /**
     * Checks if the server service is ready to handle requests. If not ready,
     * the method will block briefly before returning.
     * 
     * @return true if service is ready, false if still initializing
     * @throws RuntimeException if interrupted while waiting
     */
    public Boolean checkService()  {
        // Deliberately NOT synchronized and NOT sleeping: this is called by
        // every scheduled task on every tick. The previous version held the
        // ServerConfiguration monitor while sleeping 100 ms whenever the
        // service was initializing, serializing the whole scheduler and
        // starving the duty thread (proposals stopped mesh-wide).
        return serviceReady;
    }


    public synchronized void setServiceWait() {

        serviceReady = false;
    }

    /**
     * Checks if the server is running in pruned mode, where older blockchain data
     * is periodically cleaned up to save storage space.
     * 
     * @return true if server is in fullpruned mode, false for fullnode mode
     */
    public boolean isPrunedServermode() {
       return "fullpruned".equalsIgnoreCase(servermode);
    }
    /**
     * Gets the server's requester identifier used in peer-to-peer communication.
     * @return The requester identifier string
     */
    public String getRequester() {
        return requester;
    }

    /**
     * Sets the server's requester identifier.
     * @param requester The new requester identifier to use
     */
    public void setRequester(String requester) {
        this.requester = requester;
    }

    /** Registry base URLs ({@code server.seeds}); blank falls back to params. */
    public Seeds getSeeds() {
        return seeds;
    }

    public void setSeeds(Seeds seeds) {
        this.seeds = seeds;
    }

    /**
     * {@code server.seeds.*} — discovery registry config.
     *
     * <ul>
     * <li>{@code urls} — comma-separated registry bases; blank falls back to
     * {@link net.bigtangle.params.NetworkParameters#registrySeeds()}.</li>
     * <li>{@code register} — self-register this node (heartbeat).</li>
     * <li>{@code interval} — re-register period in seconds.</li>
     * <li>{@code servertype} — label sent as {@code servertype} on register.</li>
     * </ul>
     */
    public static class Seeds {
        private String urls;
        private boolean register = true;
        private long interval = 60L;
        private String servertype = "bigtangle";

        public String getUrls() {
            return urls;
        }

        public void setUrls(String urls) {
            this.urls = urls;
        }

        public boolean isRegister() {
            return register;
        }

        public void setRegister(boolean register) {
            this.register = register;
        }

        public long getInterval() {
            return interval;
        }

        public void setInterval(long interval) {
            this.interval = interval;
        }

        public String getServertype() {
            return servertype;
        }

        public void setServertype(String servertype) {
            this.servertype = servertype;
        }
    }

    /**
     * Gets the network port the server listens on.
     * @return The port number as a string
     */
    public String getPort() {
        return port;
    }

    /**
     * Sets the network port for the server to listen on.
     * @param port The port number to use (as string)
     */
    public void setPort(String port) {
        this.port = port;
    }

    /**
     * Gets the current network type (mainnet/testnet).
     * @return "main" for mainnet or "test" for testnet
     */
    public String getNet() {
        return net;
    }

    /**
     * Sets the network type for the server.
     * @param net Must be either "main" or "test"
     */
    public void setNet(String net) {
        this.net = net;
    }

    /**
     * Gets the chain identifier for this node.
     * @return the configured chain id (may be null to use the network default)
     */
    public String getChain() {
        return chain;
    }

    /**
     * Sets the chain identifier for this node.
     * @param chain the chain id to use, or null for the network default
     */
    public void setChain(String chain) {
        this.chain = chain;
    }

    /**
     * Gets the mining reward address where block rewards are sent.
     * @return The miner's reward address
     */
    /**
     * Checks if the server is running in permissioned mode.
     * @return true if permissioned mode is enabled
     */
    public Boolean getPermissioned() {
        return permissioned;
    }

    /**
     * Enables or disables permissioned mode.
     * @param permissioned true to enable permissioned mode
     */
    public void setPermissioned(Boolean permissioned) {
        this.permissioned = permissioned;
    }

    /**
     * Gets the admin account identifier for permissioned operations.
     * @return The admin account identifier
     */
    public String getPermissionadmin() {
        return permissionadmin;
    }

    /**
     * Sets the admin account identifier for permissioned operations.
     * @param permissionadmin The admin account identifier to use
     */
    public void setPermissionadmin(String permissionadmin) {
        this.permissionadmin = permissionadmin;
    }

    /**
     * Checks if the server only processes blocks created by itself.
     * @return true if only processing self-created blocks
     */
    public Boolean getMyserverblockOnly() {
        return myserverblockOnly;
    }

    /**
     * Sets whether the server should only process self-created blocks.
     * @param myserverblockOnly true to only process self-created blocks
     */
    public void setMyserverblockOnly(Boolean myserverblockOnly) {
        this.myserverblockOnly = myserverblockOnly;
    }

    /**
     * Checks if the server service is ready to handle requests.
     * @return true if service is ready, false if still initializing
     */
    public Boolean getServiceReady() {
        return serviceReady;
    }

    /**
     * Sets the service readiness flag.
     * @param serviceReady true to mark service as ready
     */
    public void setServiceReady(Boolean serviceReady) {
        this.serviceReady = serviceReady;
    }

    /**
     * Checks if database tables should be created on startup.
     * @return true if tables should be created
     */
    public Boolean getCreatetable() {
        return createtable;
    }

    /**
     * Sets whether database tables should be created on startup.
     * @param createtable true to create tables on startup
     */
    public void setCreatetable(Boolean createtable) {
        this.createtable = createtable;
    }


    /**
     * Gets the base URL for this server's API endpoints.
     * @return The server's base URL
     */
    public String getServerurl() {
        return serverurl;
    }

    /**
     * Sets the base URL for this server's API endpoints.
     * @param serverurl The new base URL to use
     */
    public void setServerurl(String serverurl) {
        this.serverurl = serverurl;
    }

    /**
     * Checks if Kafka stream processing is enabled for blockchain events.
     * @return true if Kafka stream processing is enabled
     */
    public Boolean getRunKafkaStream() {
        return runKafkaStream;
    }

    /**
     * Enables or disables Kafka stream processing.
     * @param runKafkaStream true to enable Kafka stream processing
     */
    public void setRunKafkaStream(Boolean runKafkaStream) {
        this.runKafkaStream = runKafkaStream;
    }

    public int getMempoolMaxTx() {
        return mempoolMaxTx;
    }

    public void setMempoolMaxTx(int mempoolMaxTx) {
        this.mempoolMaxTx = mempoolMaxTx;
    }

    /**
     * Gets the block interval for creating checkpoints.
     * @return The checkpoint interval in blocks
     */
    public Long getCheckpoint() {
        return checkpoint;
    }

    /**
     * Sets the block interval for creating checkpoints.
     * @param checkpoint The new checkpoint interval in blocks
     */
    public void setCheckpoint(Long checkpoint) {
        this.checkpoint = checkpoint;
    }

    /**
     * Gets the number of blocks to synchronize in each batch during initial sync.
     * @return The sync batch size in blocks
     */
    public int getSyncblocks() {
        return syncblocks;
    }

    /**
     * Sets the number of blocks to synchronize in each batch.
     * @param syncblocks The new sync batch size in blocks
     */
    public void setSyncblocks(int syncblocks) {
        this.syncblocks = syncblocks;
    } 
 
    public List<String> getAllowIPlist() {
        return allowIPlist;
    }


    public void setAllowIPlist(List<String> allowIPlist) {
        this.allowIPlist = allowIPlist;
    }


    /**
     * Returns a string representation of key server configuration values.
     * Includes network, version, permission and operational settings.
     * 
     * @return string containing formatted configuration values
     */
    @Override
    public String toString() {
        return "ServerConfiguration [requester=" + requester + ", port=" + port + ", net=" + net + ", serverurl=" + serverurl
                + ", permissioned=" + permissioned + ", permissionadmin=" + permissionadmin
                + ", myserverblockOnly=" + myserverblockOnly
                + ", maxsearchblocks=" + maxsearchblocks  
                + ", serviceReady=" + serviceReady + ", createtable=" + createtable
                + ", runKafkaStream=" + runKafkaStream + "]";
    }

    public long getMaxsearchblocks() {
        return maxsearchblocks;
    }

    public void setMaxsearchblocks(long maxsearchblocks) {
        this.maxsearchblocks = maxsearchblocks;
    }

    /**
     * Gets the network timeout duration in minutes for peer-to-peer communication.
     * @return The timeout duration in minutes
     */
    public long getTimeoutMinute() {
        return timeoutMinute;
    }

    /**
     * Sets the network timeout duration in minutes.
     * @param timeoutMinute The new timeout duration in minutes
     */
    public void setTimeoutMinute(long timeoutMinute) {
        this.timeoutMinute = timeoutMinute;
    }

    public String getServermode() {
        return servermode;
    }

    public void setServermode(String servermode) {
        this.servermode = servermode;
    }

    public long getPruneKeepChainLength() {
        return pruneKeepChainLength;
    }

    public void setPruneKeepChainLength(long pruneKeepChainLength) {
        this.pruneKeepChainLength = pruneKeepChainLength;
    }


    public List<String> getDeniedIPlist() {
        return deniedIPlist;
    }


    public void setDeniedIPlist(List<String> deniedIPlist) {
        this.deniedIPlist = deniedIPlist;
    }


    public Boolean getIpcheck() {
        return ipcheck;
    }


    public void setIpcheck(Boolean ipcheck) {
        this.ipcheck = ipcheck;
    }



}
