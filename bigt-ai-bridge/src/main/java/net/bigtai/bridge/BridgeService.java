package net.bigtai.bridge;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.MemoInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.ReqCmd;
import net.bigtai.response.GetBalancesResponse;
import net.bigtai.response.GetBlockEvaluationsResponse;
import net.bigtai.response.GetTXRewardResponse;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.data.VaultRecord;
import net.bigtai.server.service.BlockSaveService;
import net.bigtai.server.service.CacheBlockPrototypeService;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.CasperService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;
import net.bigtai.utils.OkHttp3Util;
import net.bigtai.wallet.FreeStandingTransactionOutput;

/**
 * Bridge service for bidirectional peg between L0 and L1.
 *
 * <p>Peg-in locks an L0 UTXO to the vault address and records a
 * {@link VaultRecord} keyed on the original UTXO outpoint (replay-safe). A
 * peg-out is ONLY honoured when a signature- and SPV-verified anchor embeds a
 * {@link LayerAnchor.AnchorBurn} referencing that exact vault, recipient and
 * amount; the release block spends the locked value and the vault is marked
 * spent. Wrapped L1 issuance is backed by observed, not-yet-issued vault locks.
 */
@Service
public class BridgeService {

    /**
     * C3 (2026-12-23 connect review): a created release block is recorded as
     * pending until that block is CONFIRMED. The vault row stays unspent until
     * confirmation while the pending marker prevents a retry or a second burn
     * from creating a competing release for the same vault.
     */
    public static final String PENDING_RELEASE_SERVICE = "bridge_pending_release";

    private static final Logger logger = LoggerFactory.getLogger(BridgeService.class);

    /**
     * F6: per-vault release locks. The pending-marker check and the marker
     * write must be atomic per vault so repeated/concurrent release
     * submissions create at most one live release block.
     */
    private final java.util.concurrent.ConcurrentHashMap<String, Object> vaultReleaseLocks =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * R6: operator partial-signature requests run off the vault lock on a
     * bounded daemon pool. A hanging operator must neither hold the lock nor
     * stop M other operators from completing the release.
     */
    private final java.util.concurrent.ExecutorService vaultOperatorPool =
            java.util.concurrent.Executors.newCachedThreadPool(runnable -> {
                Thread thread = new Thread(runnable, "bridge-vault-operator");
                thread.setDaemon(true);
                return thread;
            });

    /** Per-request operator signature budget; overridable for tests. */
    static final long OPERATOR_SIGNATURE_TIMEOUT_MS = Long.getLong(
            "bigtangle.bridgeOperatorTimeoutMs", 5000L);

    /**
     * R6: cap lock candidates accepted from one L0 balance reply so a hostile
     * endpoint cannot grow memory or work without bound.
     */
    static final int MAX_BALANCE_OUTPUTS_PER_ENDPOINT = 1000;
    /** Review fix: one server page; the per-poll output budget resumes next poll. */
    static final int BALANCE_PAGE_LIMIT = 200;
    /** Review fix: page cap even when every page is empty or repeats its cursor. */
    static final int MAX_BALANCE_PAGES_PER_ENDPOINT =
            (MAX_BALANCE_OUTPUTS_PER_ENDPOINT + BALANCE_PAGE_LIMIT - 1) / BALANCE_PAGE_LIMIT + 1;
    /** Bounded HTTP time for bridge side requests (one endpoint attempt). */
    static final long L0_REQUEST_TIMEOUT_MS =
            Long.getLong("bridge.l0RequestTimeoutMs", 3_000L);
    /** Overall wall-clock budget for one balance poll across endpoints. */
    static final long BALANCE_POLL_BUDGET_MS =
            Long.getLong("bridge.balancePollBudgetMs", 8_000L);
    /** One deadline for an entire L1 bridge poll (balance, block and proof calls). */
    static final long BRIDGE_POLL_BUDGET_MS =
            Long.getLong("bridge.pollBudgetMs", 10_000L);
    static final String BALANCE_CURSOR_SERVICE = "bridge_balance_cursor";
    /**
     * C1 (latest review): rotate the round-robin candidate order first so no
     * single configured endpoint is always processed first on every poll.
     */
    private final java.util.concurrent.atomic.AtomicInteger balanceEndpointRotation =
            new java.util.concurrent.atomic.AtomicInteger();

    @Autowired
    private BridgeConfiguration bridgeConfiguration;

    @Autowired
    private AnchorConfiguration anchorConfiguration;

    @Autowired
    private NetworkParameters networkParameters;

    @Autowired
    private BlockSaveService blockSaveService;

    @Autowired
    private CacheBlockService cacheBlockService;

    @Autowired
    private CacheBlockPrototypeService cacheBlockPrototypeService;

    @Autowired
    private CasperService casperService;

    @Autowired
    private ObjectMapper jsonmapper;

    /**
     * Outpoints whose wrapped mint is already represented in the chain's
     * genesis carry-over (see {@code bridge.pegInSkipOutpointsFile}). Loaded
     * lazily and reloaded when the file changes.
     */
    private volatile Set<String> pegInSkipOutpoints = Set.of();
    private volatile String pegInSkipFileLoaded;
    private volatile long pegInSkipFileModified = Long.MIN_VALUE;
    private volatile boolean pegInSkipLoadFailed;
    private volatile String pegInSkipFailureLogged;
    /** Throttle for standalone L1 light-client updates (avoid duplicate blocks). */
    private volatile long lastUpdateBaseEpoch = -1L;
    private volatile String lastUpdateBaseHash = "";
    private volatile long lastUpdateAttemptMs;
    /**
     * C2 (2026-12-26 review): a producer asks the endpoint for at most this
     * many distinct branch-state starts per poll, newest first.
     */
    private static final int MAX_LIGHT_CLIENT_START_ATTEMPTS =
            net.bigtai.bridge.lightclient.BridgeLightClientStore.MAX_RECENT_TRUSTED_STATES;

    /** C4: verified partial signatures collected for deterministic releases. */
    private final VaultReleaseSignatureStore vaultReleaseSignatureStore =
            new VaultReleaseSignatureStore();

    /**
     * Startup guard: a single-key vault is the weakest custody (one key held in
     * this node's config controls all locked collateral). Warn loudly, or refuse
     * to start when {@code bridge.requireMultisigVault=true}.
     */
    @jakarta.annotation.PostConstruct
    public void validateVaultConfiguration() {
        // 2026-12-20 review item 26: the genesis commits the bridge vault SCRIPT;
        // the bridge acts on a key/list from node config. A mismatch means the
        // node would sign releases for one script while L0 grants the fee
        // exemption (and the peg-out lookup) to another. Fail closed.
        validateVaultMatchesGenesis();
        if (!bridgeConfiguration.isActive()) {
            return;
        }
        validateIssuanceMatchesChain();
        boolean sawSingleKey = false;
        boolean sawAnyScript = false;
        for (String chainId : configuredVaultChains()) {
            VaultSettings settings = vaultSettingsForChain(chainId);
            if (!settings.scriptConfigured()) {
                continue;
            }
            sawAnyScript = true;
            if (!settings.multisig()) {
                sawSingleKey = true;
            }
        }
        validateColocatedVaultKeys();
        if (!sawAnyScript) {
            sawSingleKey = true; // no vault configured at all still warns like before
        }
        if (!sawSingleKey) {
            return;
        }
        String msg = "bridge.active=true with a SINGLE-KEY vault (bridge.vaultPubKeyHex only): "
                + "one key controls ALL locked collateral. Configure bridge.vaultPubKeyHexList "
                + "and bridge.vaultM (M-of-N multisig) for production custody.";
        if (bridgeConfiguration.isRequireMultisigVault()) {
            throw new IllegalStateException(msg);
        }
        // Configuration warning, not an operational failure: the node is
        // healthy and the bridge still works. M-of-N custody is the hardening
        // step; keep the alert at WARN so infra error-level checks do not page.
        logger.warn(msg);
    }

    /**
     * C4 (2026-12-25 review): production M-of-N custody must not keep M vault
     * keys on one bridge host. Count the private keys configured on this node
     * that actually match the active redeem script; refuse startup when that
     * count reaches the threshold unless the explicit dev/test opt-out is set.
     */
    private void validateColocatedVaultKeys() {
        if (bridgeConfiguration == null || !bridgeConfiguration.isActive()
                || bridgeConfiguration.isAllowColocatedVaultKeys()) {
            return;
        }
        for (String chainId : configuredVaultChains()) {
            VaultSettings settings = vaultSettingsForChain(chainId);
            if (!settings.multisig()) {
                continue;
            }
            int required = settings.m();
            if (required <= 0) {
                continue;
            }
            List<PQKey> localKeys;
            try {
                localKeys = localVaultSignerKeys(settings);
            } catch (Exception invalid) {
                throw new IllegalStateException(
                        "invalid vault private key configuration; refusing to start", invalid);
            }
            if (localKeys.size() >= required) {
                throw new IllegalStateException(
                        "this node holds " + localKeys.size() + " of " + required
                                + " required vault keys matching the active redeem script"
                                + (chainId == null ? "" : " for chain " + chainId)
                                + "; a single host must not be able to release alone. Split the "
                                + "vault keys across independent operators (one key each) and "
                                + "configure bridge.vaultOperatorUrls; set "
                                + "bridge.allowColocatedVaultKeys=true only for a single-node "
                                + "dev/test drill");
            }
        }
    }

    /**
     * C2 (2026-12-23 review): every L1 node derives its issuance verification
     * rule from the chain's genesis-fixed issuance parameters (or the legacy
     * shipped single key). The producer must never sign with a threshold or
     * key set that peers would reject, because every peer would reject the
     * mint while the L0 collateral stays locked. Refuse to start an active
     * bridge whose issuance mode/key set/threshold does not match that rule.
     */
    private void validateIssuanceMatchesChain() {
        if (bridgeConfiguration == null || networkParameters == null) {
            return;
        }
        List<String> pubList = bridgeConfiguration.getIssuancePubKeyHexList();
        List<String> priList = bridgeConfiguration.getIssuancePriKeyHexList();
        boolean listMode = (pubList != null && !pubList.isEmpty())
                || (priList != null && !priList.isEmpty());
        String configuredPub = bridgeConfiguration.getIssuancePubKeyHex();
        String configuredPri = bridgeConfiguration.getIssuancePriKeyHex();
        boolean singleConfigured = (configuredPub != null && !configuredPub.isBlank())
                || (configuredPri != null && !configuredPri.isBlank());
        if (!listMode && !singleConfigured) {
            return; // this node only holds vault/peg-out keys
        }
        ChainIssuanceKey.Rule rule;
        if (listMode) {
            try {
                rule = ChainIssuanceKey.resolveRule(networkParameters, configuredPub);
            } catch (Exception e) {
                throw new IllegalStateException(
                        "cannot resolve the chain issuance rule for " + networkParameters.getChainId()
                                + "; refusing to start an active bridge", e);
            }
            if (!rule.genesisFixed()) {
                throw new IllegalStateException(
                        "bridge.active=true with M-of-N issuance keys is not supported by the chain "
                                + "issuance rule: the chain has no genesis-fixed M-of-N issuance rule "
                                + "and verifies a single key, so peers would reject every mint; refusing to start");
            }
            java.util.Set<String> expected = new java.util.HashSet<>();
            for (String key : rule.pubKeyHexList()) {
                expected.add(key.trim().toLowerCase(java.util.Locale.ROOT));
            }
            if (pubList == null || pubList.isEmpty()) {
                throw new IllegalStateException(
                        "bridge.issuancePubKeyHexList is required for the chain's M-of-N issuance rule; refusing to start");
            }
            java.util.Set<String> configuredPubSet = new java.util.HashSet<>();
            for (String key : pubList) {
                if (key == null || key.isBlank()) {
                    throw new IllegalStateException(
                            "bridge.issuancePubKeyHexList contains an empty key; refusing to start");
                }
                configuredPubSet.add(key.trim().toLowerCase(java.util.Locale.ROOT));
            }
            if (!configuredPubSet.equals(expected)
                    || bridgeConfiguration.getIssuanceM() != rule.required()) {
                throw new IllegalStateException(
                        "bridge.issuancePubKeyHexList / bridge.issuanceM (" + bridgeConfiguration.getIssuanceM()
                                + ") does not match the chain's genesis-fixed issuance rule ("
                                + rule.required() + "-of-" + expected.size() + ") for "
                                + networkParameters.getChainId() + "; every peer would reject its mints, refusing to start");
            }
            if (priList != null && !priList.isEmpty()) {
                int signers = 0;
                for (String pri : priList) {
                    if (pri == null || pri.isBlank()) {
                        continue;
                    }
                    String derivedPub;
                    try {
                        derivedPub = Utils.HEX.encode(
                                PQKey.fromPrivateKeyHex(pri.trim()).getPublicKeyBytes())
                                .toLowerCase(java.util.Locale.ROOT);
                    } catch (Exception e) {
                        throw new IllegalStateException(
                                "bridge.issuancePriKeyHexList contains an invalid private key; refusing to start", e);
                    }
                    if (!expected.contains(derivedPub)) {
                        throw new IllegalStateException(
                                "bridge.issuancePriKeyHexList contains a key not authorized by the chain's "
                                        + "issuance rule for " + networkParameters.getChainId()
                                        + "; every peer would reject its mints, refusing to start");
                    }
                    signers++;
                }
                if (signers < rule.required()) {
                    throw new IllegalStateException(
                            "bridge.issuancePriKeyHexList holds only " + signers
                                    + " authorized signers but the chain requires " + rule.required()
                                    + "; refusing to start");
                }
            }
            return;
        }
        String chainPubKeyHex;
        try {
            rule = ChainIssuanceKey.resolveRule(networkParameters, configuredPub);
            if (rule.pubKeyHexList().size() != 1 || rule.required() != 1) {
                throw new IllegalStateException(
                        "bridge.issuancePubKeyHex configures a single issuance key but the chain's "
                                + "genesis-fixed issuance rule is " + rule.required() + "-of-"
                                + rule.pubKeyHexList().size() + "; configure the matching key list; refusing to start");
            }
            chainPubKeyHex = rule.pubKeyHexList().get(0);
        } catch (Exception e) {
            if (e instanceof IllegalStateException) {
                throw (IllegalStateException) e;
            }
            throw new IllegalStateException(
                    "cannot resolve the chain issuance key for " + networkParameters.getChainId()
                            + "; refusing to start an active bridge", e);
        }
        if (configuredPub != null && !configuredPub.isBlank()
                && !configuredPub.trim().equalsIgnoreCase(chainPubKeyHex)) {
            throw new IllegalStateException(
                    "bridge.issuancePubKeyHex does not match the chain's issuance key for "
                            + networkParameters.getChainId()
                            + "; every peer would reject its mints, refusing to start");
        }
        if (configuredPri != null && !configuredPri.isBlank()) {
            String derivedPub;
            try {
                derivedPub = Utils.HEX.encode(
                        PQKey.fromPrivateKeyHex(configuredPri.trim()).getPublicKeyBytes());
            } catch (Exception e) {
                throw new IllegalStateException(
                        "bridge.issuancePriKeyHex is not a valid private key; refusing to start", e);
            }
            if (!derivedPub.equalsIgnoreCase(chainPubKeyHex)) {
                throw new IllegalStateException(
                        "bridge.issuancePriKeyHex does not correspond to the chain's issuance key for "
                                + networkParameters.getChainId()
                                + "; every peer would reject its mints, refusing to start");
            }
        }
    }

    /**
     * 2026-12-20 review item 26: the configured vault must be the genesis-fixed
     * vault script for this chain. Checked for the single-key and multisig
     * forms; skipped when no vault is configured or the chain publishes none.
     */
    private void validateVaultMatchesGenesis() {
        if (networkParameters == null || bridgeConfiguration == null) {
            return;
        }
        java.util.Map<String, String> genesisVaults = networkParameters.getBridgeVaultScripts();
        if (genesisVaults == null || genesisVaults.isEmpty()) {
            return; // chain does not commit a vault (bridge off)
        }
        // H3: the genesis map is a per-chain vault registry. A duplicate script
        // would make a vault output ambiguous (which chain's chainId does a
        // release belong to?), and a malformed script could never pay a valid
        // vault output. Reject both at startup instead of discovering it when
        // the first peg-in or release arrives.
        java.util.Map<String, String> scriptOwner = new java.util.HashMap<>();
        for (java.util.Map.Entry<String, String> e : genesisVaults.entrySet()) {
            String chainId = e.getKey();
            String script = e.getValue() == null ? null : e.getValue().trim();
            if (chainId == null || chainId.isEmpty() || script == null || script.isEmpty()) {
                throw new IllegalStateException(
                        "genesis-fixed bridge vault map contains an empty chain id or script: "
                                + genesisVaults + "; refusing to start");
            }
            String normalized = script.toLowerCase(java.util.Locale.ROOT);
            try {
                new Script(Utils.HEX.decode(normalized));
            } catch (Exception invalid) {
                throw new IllegalStateException(
                        "genesis-fixed bridge vault script for " + chainId
                                + " is not a valid script; refusing to start", invalid);
            }
            String previousOwner = scriptOwner.putIfAbsent(normalized, chainId);
            if (previousOwner != null) {
                throw new IllegalStateException(
                        "genesis-fixed bridge vault script is shared by chains " + previousOwner
                                + " and " + chainId
                                + "; each chain needs a distinct vault script, refusing to start");
            }
        }
        // Item 7: each configured vault (the per-chain entries plus the legacy
        // global default) must match a genesis-fixed bridge vault script. An
        // explicit per-chain entry must match THAT chain's script; the global
        // default is checked against this node's own chain script (all scripts
        // only when the chain itself commits no vault).
        for (String chainId : configuredVaultChains()) {
            VaultSettings settings = vaultSettingsForChain(chainId);
            if (!settings.scriptConfigured()) {
                continue;
            }
            String actual = Utils.HEX.encode(configuredVaultScript(settings).getProgram())
                    .toLowerCase(java.util.Locale.ROOT);
            boolean matches = false;
            if (chainId != null) {
                String expected = genesisVaults.get(chainId);
                matches = expected != null
                        && actual.equals(expected.trim().toLowerCase(java.util.Locale.ROOT));
            } else {
                String ownChainScript = genesisVaults.get(networkParameters.getChainId());
                java.util.Collection<String> candidates = ownChainScript != null
                        ? java.util.List.of(ownChainScript) : genesisVaults.values();
                for (String configuredScript : candidates) {
                    if (configuredScript != null && actual.equals(
                            configuredScript.trim().toLowerCase(java.util.Locale.ROOT))) {
                        matches = true;
                        break;
                    }
                }
            }
            if (!matches) {
                throw new IllegalStateException("bridge vault script " + actual
                        + (chainId == null ? "" : " for chain " + chainId)
                        + " does not match any genesis-fixed bridge vault script "
                        + genesisVaults + "; refusing to start with a mismatched vault");
            }
        }
    }

    public boolean isActive() {
        return bridgeConfiguration != null && bridgeConfiguration.isActive();
    }

    /**
     * Item 7: one node may serve vaults for several bridge chains. Every
     * custody decision resolves the settings for the burn/anchor's chain id
     * first, falling back field-by-field to the legacy global configuration.
     */
    private record VaultSettings(String pubKeyHex, String priKeyHex,
            List<String> pubKeyHexList, List<String> priKeyHexList, int m,
            List<String> operatorUrls) {
        boolean multisig() {
            return pubKeyHexList != null && !pubKeyHexList.isEmpty();
        }

        boolean configured() {
            return (pubKeyHex != null && !pubKeyHex.isEmpty())
                    || (priKeyHex != null && !priKeyHex.isEmpty())
                    || multisig()
                    || (priKeyHexList != null && !priKeyHexList.isEmpty());
        }

        boolean scriptConfigured() {
            return multisig() || (pubKeyHex != null && !pubKeyHex.isEmpty());
        }

        boolean hasOperatorUrls() {
            return operatorUrls != null && !operatorUrls.isEmpty();
        }
    }

    private static String nonEmpty(String preferred, String fallback) {
        return preferred != null && !preferred.isEmpty() ? preferred : fallback;
    }

    private static List<String> nonEmptyList(List<String> preferred, List<String> fallback) {
        return preferred != null && !preferred.isEmpty() ? preferred
                : (fallback == null ? List.of() : fallback);
    }

    private VaultSettings vaultSettingsForChain(String chainId) {
        if (bridgeConfiguration == null) {
            return new VaultSettings(null, null, List.of(), List.of(), 0, List.of());
        }
        VaultSettings global = new VaultSettings(
                bridgeConfiguration.getVaultPubKeyHex(),
                bridgeConfiguration.getVaultPriKeyHex(),
                bridgeConfiguration.getVaultPubKeyHexList(),
                bridgeConfiguration.getVaultPriKeyHexList(),
                bridgeConfiguration.getVaultM(),
                bridgeConfiguration.getVaultOperatorUrls());
        if (chainId == null || bridgeConfiguration.getVaults() == null) {
            return global;
        }
        BridgeConfiguration.ChainVault chain = findChainVault(bridgeConfiguration, chainId);
        if (chain == null || !chain.isConfigured()) {
            return global;
        }
        boolean chainSinglePub = hasText(chain.getVaultPubKeyHex());
        boolean chainListPub = chain.getVaultPubKeyHexList() != null
                && !chain.getVaultPubKeyHexList().isEmpty();
        boolean chainSinglePri = hasText(chain.getVaultPriKeyHex());
        boolean chainListPri = chain.getVaultPriKeyHexList() != null
                && !chain.getVaultPriKeyHexList().isEmpty();
        return new VaultSettings(
                // A chain that declares its own public or private key mode
                // keeps that mode instead of inheriting the opposite mode from
                // the global single-key/multisig legacy configuration.
                chainSinglePub || chainListPub ? chain.getVaultPubKeyHex() : global.pubKeyHex(),
                chainSinglePri || chainListPri ? chain.getVaultPriKeyHex() : global.priKeyHex(),
                chainListPub ? chain.getVaultPubKeyHexList()
                        : (chainSinglePub ? List.of() : global.pubKeyHexList()),
                chainListPri ? chain.getVaultPriKeyHexList()
                        : (chainSinglePri ? List.of() : global.priKeyHexList()),
                chain.getVaultM() > 0 ? chain.getVaultM() : global.m(),
                nonEmptyList(chain.getVaultOperatorUrls(), global.operatorUrls()));
    }

    private static boolean hasText(String value) {
        return value != null && !value.isEmpty();
    }

    /**
     * Environment-bound map keys are lowercased by Spring Boot, while chain
     * ids include uppercase names such as {@code SOCIAL}. Resolve the exact
     * key first and then fall back to a case-insensitive match.
     */
    private static BridgeConfiguration.ChainVault findChainVault(
            BridgeConfiguration configuration, String chainId) {
        if (configuration == null || configuration.getVaults() == null || chainId == null) {
            return null;
        }
        BridgeConfiguration.ChainVault exact = configuration.getVaults().get(chainId);
        if (exact != null) {
            return exact;
        }
        for (Map.Entry<String, BridgeConfiguration.ChainVault> entry
                : configuration.getVaults().entrySet()) {
            if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(chainId)) {
                return entry.getValue();
            }
        }
        return null;
    }

    /** Legacy/default settings (global, else the first configured per-chain entry). */
    private VaultSettings defaultVaultSettings() {
        if (bridgeConfiguration == null) {
            return new VaultSettings(null, null, List.of(), List.of(), 0, List.of());
        }
        VaultSettings global = vaultSettingsForChain(null);
        if (global.configured()) {
            return global;
        }
        if (bridgeConfiguration.getVaults() != null) {
            java.util.List<String> chains = new ArrayList<>(bridgeConfiguration.getVaults().keySet());
            java.util.Collections.sort(chains);
            for (String chainId : chains) {
                BridgeConfiguration.ChainVault entry = bridgeConfiguration.getVaults().get(chainId);
                if (entry != null && entry.isConfigured()) {
                    return vaultSettingsForChain(chainId);
                }
            }
        }
        return global;
    }

    /** All configured vault chain ids plus the default pseudo-chain. */
    private java.util.Set<String> configuredVaultChains() {
        java.util.Set<String> chains = new java.util.LinkedHashSet<>();
        if (bridgeConfiguration != null && bridgeConfiguration.getVaults() != null) {
            for (Map.Entry<String, BridgeConfiguration.ChainVault> entry
                    : bridgeConfiguration.getVaults().entrySet()) {
                if (entry.getValue() != null && entry.getValue().isConfigured()) {
                    chains.add(entry.getKey());
                }
            }
        }
        if (defaultVaultSettings().configured()) {
            chains.add(null);
        }
        return chains;
    }

    public Address vaultAddress() {
        return configuredVaultAddress(defaultVaultSettings());
    }

    public Address vaultAddress(String chainId) {
        return configuredVaultAddress(vaultSettingsForChain(chainId));
    }

    private Address configuredVaultAddress(VaultSettings settings) {
        if (settings.multisig()) {
            return Address.fromP2SHScript(networkParameters, configuredVaultScript(settings));
        }
        if (settings.pubKeyHex() == null || settings.pubKeyHex().isEmpty()) {
            throw new IllegalStateException("no bridge vault public key configured");
        }
        PQKey vaultKey = PQKey.fromPublicOnly(Utils.HEX.decode(settings.pubKeyHex()));
        return Address.fromHash160(networkParameters, Utils.sha256hash160(vaultKey.getPubKey()));
    }

    /**
     * True when the vault is configured as an M-of-N multisig
     * ({@code bridge.vaultPubKeyHexList} non-empty). Falls back to the legacy
     * single-key vault otherwise.
     */
    private boolean isMultisigVault() {
        return defaultVaultSettings().multisig();
    }

    private boolean isMultisigVault(String chainId) {
        return vaultSettingsForChain(chainId).multisig();
    }

    /** The sorted M-of-N redeem script ({@code M <pk...> N OP_CHECKMULTISIG}). */
    private Script vaultRedeemScript(VaultSettings settings) {
        List<PQKey> pubkeys = new ArrayList<>();
        for (String hex : settings.pubKeyHexList()) {
            pubkeys.add(PQKey.fromPublicOnly(Utils.HEX.decode(hex)));
        }
        return ScriptBuilder.createRedeemScript(settings.m(), pubkeys);
    }

    /**
     * The script that locks vault funds: P2SH over the M-of-N redeem script
     * (multisig mode) or a P2PKH to the single vault key (legacy mode). Every
     * peg-in must pay this script and the peg-out release spends it, so the
     * script is the single source of truth for what "the vault" is.
     */
    public Script vaultScript() {
        return configuredVaultScript(defaultVaultSettings());
    }

    public Script vaultScript(String chainId) {
        return configuredVaultScript(vaultSettingsForChain(chainId));
    }

    private Script configuredVaultScript(VaultSettings settings) {
        if (settings.multisig()) {
            return ScriptBuilder.createP2SHOutputScript(vaultRedeemScript(settings));
        }
        return ScriptBuilder.createOutputScript(configuredVaultAddress(settings));
    }

    /** The node-configured vault script, or null when this node holds no vault configuration. */
    private Script localVaultScriptOrNull(String chainId) {
        if (bridgeConfiguration == null) {
            return null;
        }
        VaultSettings settings = vaultSettingsForChain(chainId);
        if (!settings.configured()) {
            return null;
        }
        return configuredVaultScript(settings);
    }

    /**
     * H3: the genesis-fixed vault script for a destination chain. L0 records
     * locks for every bridge chain, not only the chain this node happens to
     * hold a key for, so the script must be resolved from the genesis map by
     * the transaction's declared chainId. An empty genesis map keeps the legacy
     * single-vault behaviour (tests / pre-map fixtures) and falls back to the
     * node-local vault script. Returns null when the map exists but has no
     * vault for that chain: such a lock/release must be rejected.
     */
    public Script vaultScriptForChain(String chainId) {
        java.util.Map<String, String> genesisVaults = networkParameters == null ? null
                : networkParameters.getBridgeVaultScripts();
        if (genesisVaults == null || genesisVaults.isEmpty()) {
            return vaultScript();
        }
        String scriptHex = chainId == null ? null : genesisVaults.get(chainId);
        if (scriptHex == null || scriptHex.trim().isEmpty()) {
            return null;
        }
        try {
            return new Script(Utils.HEX.decode(scriptHex.trim()));
        } catch (Exception invalid) {
            return null;
        }
    }

    /** The address corresponding to a vault script (P2SH or P2PKH). */
    private Address vaultAddressForScript(Script script) {
        if (script == null) {
            return null;
        }
        if (script.isPayToScriptHash()) {
            return Address.fromP2SHScript(networkParameters, script);
        }
        byte[] pubKeyHash = script.getPubKeyHash();
        if (pubKeyHash != null) {
            return Address.fromHash160(networkParameters, pubKeyHash);
        }
        return null;
    }

    /**
     * C-4: one signing-capacity predicate shared by the peg-out builder and the
     * retry scheduler. A single-key vault needs {@code vaultPriKeyHex}; an
     * M-of-N vault needs at least {@code vaultM} private keys whose public keys
     * actually match the sorted redeem script. The retry loop must not disable
     * itself just because the legacy single key is empty.
     */
    public boolean canSignVaultRelease() {
        return canSignVaultRelease(null);
    }

    public boolean canSignVaultRelease(String chainId) {
        if (bridgeConfiguration == null) {
            return false;
        }
        try {
            VaultSettings settings = vaultSettingsForChain(chainId);
            if (settings.multisig()) {
                int required = settings.m();
                if (required <= 0) {
                    return false;
                }
                return localVaultSignerKeys(settings).size() >= required;
            }
            String single = settings.priKeyHex();
            if (single == null || single.isEmpty()) {
                return false;
            }
            PQKey.fromPrivateKeyHex(single);
            return true;
        } catch (Exception e) {
            logger.warn("Invalid vault signing configuration: {}", e.getMessage());
            return false;
        }
    }

    /**
     * C4: whether this node should attempt to advance a confirmed burn. A node
     * holding the full local threshold signs locally; an independent operator
     * holding one key signs a partial; a coordinator holding only the public
     * vault configuration can collect partials from configured operator URLs.
     */
    public boolean canAttemptVaultRelease() {
        if (canSignVaultRelease()) {
            return true;
        }
        if (!isActive()) {
            return false;
        }
        for (String chainId : configuredVaultChains()) {
            if (canSignVaultRelease(chainId)) {
                return true;
            }
            VaultSettings settings = vaultSettingsForChain(chainId);
            if (!settings.multisig()) {
                continue;
            }
            try {
                if (!localVaultSignerKeys(settings).isEmpty()) {
                    return true;
                }
            } catch (Exception invalid) {
                return false;
            }
            if (settings.hasOperatorUrls()) {
                return true;
            }
        }
        return vaultReleaseSignatureStore.size() > 0;
    }

    /**
     * The private keys configured on this node whose public keys are in the
     * active sorted redeem script, in redeem-script order (deterministic).
     */
    private List<PQKey> localVaultSignerKeys() {
        return localVaultSignerKeys(defaultVaultSettings());
    }

    private List<PQKey> localVaultSignerKeys(VaultSettings settings) {
        List<PQKey> matched = new ArrayList<>();
        if (bridgeConfiguration == null || settings == null || !settings.multisig()) {
            return matched;
        }
        Map<String, PQKey> signerByPub = new HashMap<>();
        List<String> keys = settings.priKeyHexList();
        if (keys != null) {
            for (String hex : keys) {
                if (hex == null || hex.isEmpty()) {
                    continue;
                }
                PQKey key = PQKey.fromPrivateKeyHex(hex);
                signerByPub.put(Utils.HEX.encode(key.getPublicKeyBytes())
                        .toLowerCase(Locale.ROOT), key);
            }
        }
        for (PQKey pub : redeemPubKeysSorted(settings)) {
            PQKey signer = signerByPub.get(Utils.HEX.encode(pub.getPublicKeyBytes())
                    .toLowerCase(Locale.ROOT));
            if (signer != null) {
                matched.add(signer);
            }
        }
        return matched;
    }

    /**
     * Signs the first input of {@code tx} so it spends the vault script.
     * Returns false (and logs) when the configured keys cannot satisfy the
     * vault script, so {@code processPegOut} can skip the release instead of
     * emitting an invalid CROSSTANGLE block.
     * <ul>
     * <li>Legacy (single-key) mode: a P2PKH scriptSig signed by
     *     {@code bridge.vaultPriKeyHex}.</li>
     * <li>M-of-N mode: a P2SH scriptSig with {@code vaultM} signatures over the
     *     redeem script, ordered by the signer's pubkey position in the sorted
     *     redeem script (OP_CHECKMULTISIG is order-sensitive). Requires the
     *     {@code vaultM} private keys in {@code bridge.vaultPriKeyHexList}.</li>
     * </ul>
     */
    private boolean signVaultRelease(Transaction tx, String chainId) throws Exception {
        if (!canSignVaultRelease(chainId)) {
            logger.warn("Peg-out vault release cannot be signed with the configured keys; skipping");
            return false;
        }
        VaultSettings settings = vaultSettingsForChain(chainId);
        if (settings.multisig()) {
            Script redeem = vaultRedeemScript(settings);
            List<PQKey> sortedPubkeys = redeemPubKeysSorted(settings);
            Map<String, PQKey> signerByPub = new HashMap<>();
            for (String hex : settings.priKeyHexList()) {
                PQKey key = PQKey.fromPrivateKeyHex(hex);
                signerByPub.put(Utils.HEX.encode(key.getPublicKeyBytes()), key);
            }
            List<byte[]> signatures = new ArrayList<>();
            int required = settings.m();
            for (PQKey pub : sortedPubkeys) {
                if (signatures.size() >= required) {
                    break;
                }
                PQKey signer = signerByPub.get(Utils.HEX.encode(pub.getPublicKeyBytes()));
                if (signer == null) {
                    continue;
                }
                Sha256Hash sighash = tx.hashForSignature(0, redeem.getProgram(), Transaction.SigHash.ALL, false);
                signatures.add(signer.sign(sighash).serialize());
            }
            if (signatures.size() < required) {
                logger.warn("Peg-out M-of-N release requires {} signatures but only {} vault private keys "
                        + "matched the redeem script; skipping", required, signatures.size());
                return false;
            }
            tx.getInput(0).setScriptSig(
                    ScriptBuilder.createMultiSigInputScriptBytes(signatures, redeem.getProgram()));
            return true;
        }

        String vaultPriKeyHex = settings.priKeyHex();
        if (vaultPriKeyHex == null || vaultPriKeyHex.isEmpty()) {
            logger.warn("Peg-out requires bridge.vaultPriKeyHex to sign the release; skipping");
            return false;
        }
        PQKey vaultKey = PQKey.fromPrivateKeyHex(vaultPriKeyHex);
        Sha256Hash sighash = tx.hashForSignature(0,
                configuredVaultScript(settings).getProgram(), Transaction.SigHash.ALL, false);
        tx.getInput(0).setScriptSig(ScriptBuilder.createInputScriptForPQ(vaultKey.sign(sighash), vaultKey));
        return true;
    }

    /** The vault redeem-script pubkeys in their sorted (script) order. */
    private List<PQKey> redeemPubKeysSorted(VaultSettings settings) {
        List<PQKey> pubkeys = new ArrayList<>();
        for (String hex : settings.pubKeyHexList()) {
            pubkeys.add(PQKey.fromPublicOnly(Utils.HEX.decode(hex)));
        }
        pubkeys.sort(PQKey.PUBKEY_COMPARATOR);
        return pubkeys;
    }

    /** Everything derived deterministically from chain facts for one release. */
    private record ReleaseContext(VaultRecord vault, Sha256Hash pegInBlockHash,
            Sha256Hash vaultTxHash, Script vaultScript, Script redeemScript,
            Address recipient, VaultReleaseInfo releaseInfo, Transaction unsignedTx,
            VaultReleaseRequest request, List<PQKey> redeemPubKeys, int threshold) {
    }

    /**
     * C4 slice 1: deterministic release fields and request digest, validated
     * against the anchor burn, the locked vault and the genesis vault script.
     */
    private ReleaseContext resolveReleaseContext(AnchorRecord anchor,
            LayerAnchor.AnchorBurn burn, BlockStoreInterface store,
            boolean requireUnspentOutput) throws Exception {
        if (anchor == null || burn == null) {
            throw new VaultReleaseException("missing anchor or burn");
        }
        if (anchorConfiguration != null
                && anchorConfiguration.isChainDisabled(anchor.getChainId())) {
            throw new VaultReleaseException(
                    "chain " + anchor.getChainId() + " is disabled on L0");
        }
        if (!anchor.isConfirmed()) {
            throw new VaultReleaseException(
                    "anchor is not confirmed for chain " + anchor.getChainId());
        }
        if (bridgeConfiguration.isRequireFinality() && !isAnchorFinalized(anchor, store)) {
            throw new VaultReleaseException(
                    "anchor is confirmed but not finalized for chain " + anchor.getChainId());
        }
        if (anchor.getBurnJson() == null || anchor.getBurnJson().isEmpty()) {
            throw new VaultReleaseException("anchor has no embedded burn");
        }
        LayerAnchor.AnchorBurn matchingBurn = findMatchingBurn(anchor, burn.getVaultRef(),
                burn.getRecipient(), burn.getAmount(), burn.getTokenIdHex());
        if (matchingBurn == null) {
            throw new VaultReleaseException("burn is not embedded in the anchor");
        }
        VaultRecord vault = findVault(anchor.getChainId(), burn.getVaultRef(), store);
        if (vault == null) {
            vault = backfillVaultFromPegInBlock(anchor.getChainId(), burn.getVaultRef(), store);
        }
        if (vault == null) {
            throw new VaultReleaseException("no L0 VaultRecord for " + burn.getVaultRef());
        }
        if (vault.isSpent()) {
            vaultReleaseSignatureStore.clearForVault(anchor.getChainId(), burn.getVaultRef());
            throw new VaultReleaseException("vault already released");
        }
        if (burn.getAmount() != vault.getAmount()) {
            throw new VaultReleaseException("burn amount " + burn.getAmount()
                    + " does not match vault amount " + vault.getAmount());
        }
        if (!java.util.Objects.equals(burn.getTokenIdHex(), vault.getTokenIdHex())) {
            throw new VaultReleaseException("burn token does not match vault token");
        }
        BigInteger stillLocked = sumUnspentVaultValue(anchor.getChainId(),
                burn.getTokenIdHex(), store);
        if (BigInteger.valueOf(burn.getAmount()).compareTo(stillLocked) > 0) {
            throw new VaultReleaseException("release amount exceeds still-locked value");
        }
        Sha256Hash pegInBlockHash = vault.getPegInBlockHash() != null
                ? vault.getPegInBlockHash() : vault.getUtxoBlockHash();
        if (pegInBlockHash == null) {
            throw new VaultReleaseException("vault has no peg-in block hash");
        }
        String canonicalVaultRef = VaultReleaseInfo.canonicalVaultRef(pegInBlockHash, 0L);
        Block pegInBlock = store.get(pegInBlockHash);
        Sha256Hash vaultTxHash = null;
        if (pegInBlock != null && pegInBlock.getTransactions() != null
                && !pegInBlock.getTransactions().isEmpty()) {
            vaultTxHash = pegInBlock.getTransactions().get(0).getHash();
        }
        if (vaultTxHash == null) {
            if (requireUnspentOutput) {
                throw new VaultReleaseException(
                        "peg-in block has no vault transaction for " + pegInBlockHash);
            }
            vaultTxHash = Sha256Hash.ZERO_HASH;
        }
        Script chainVaultScript = vaultScriptForChain(anchor.getChainId());
        if (chainVaultScript == null) {
            throw new VaultReleaseException("chain " + anchor.getChainId()
                    + " has no genesis-fixed vault script");
        }
        VaultSettings settings = vaultSettingsForChain(anchor.getChainId());
        Script localVault = localVaultScriptOrNull(anchor.getChainId());
        if (localVault == null
                || !java.util.Arrays.equals(localVault.getProgram(),
                        chainVaultScript.getProgram())) {
            throw new VaultReleaseException("configured vault script does not match chain "
                    + anchor.getChainId());
        }
        Address recipient = Address.fromBase58(networkParameters, burn.getRecipient());
        Coin amount = Coin.valueOf(burn.getAmount(), Utils.HEX.decode(burn.getTokenIdHex()));
        String anchorHash = anchor.getBlockHash() == null ? null : anchor.getBlockHash().toString();
        if (anchorHash == null) {
            throw new VaultReleaseException("anchor block hash is missing");
        }
        VaultReleaseInfo releaseInfo = new VaultReleaseInfo(anchor.getChainId(), anchorHash,
                canonicalVaultRef, burn.getRecipient(), burn.getAmount(), burn.getTokenIdHex());
        Script redeemScript = settings.multisig() ? vaultRedeemScript(settings) : null;
        List<PQKey> redeemPubkeys = settings.multisig() ? redeemPubKeysSorted(settings) : List.of();
        int threshold = settings.multisig() ? settings.m() : 1;
        if (settings.multisig() && (threshold <= 0 || redeemPubkeys.size() < threshold)) {
            throw new VaultReleaseException("invalid M-of-N vault threshold configuration");
        }
        Transaction unsignedTx = VaultReleaseTransactionBuilder.build(networkParameters,
                chainVaultScript, pegInBlockHash, vaultTxHash, burn.getAmount(),
                burn.getTokenIdHex(), recipient, releaseInfo);
        String digestHex = VaultReleaseTransactionBuilder.releaseDigestHex(
                unsignedTx, chainVaultScript, redeemScript);
        if (requireUnspentOutput) {
            UTXO vaultOutput;
            try {
                vaultOutput = store.getTransactionOutput(pegInBlockHash, vaultTxHash, 0L);
            } catch (Exception readFailure) {
                throw new VaultReleaseException("cannot read the named vault output",
                        readFailure);
            }
            if (vaultOutput == null) {
                throw new VaultReleaseException("named vault output is unavailable");
            }
            if (vaultOutput.isSpent()) {
                vaultReleaseSignatureStore.clearForVault(anchor.getChainId(), burn.getVaultRef());
                throw new VaultReleaseException("named vault output is already spent");
            }
            if (vaultOutput.getScript() != null && !java.util.Arrays.equals(
                    vaultOutput.getScript().getProgram(), chainVaultScript.getProgram())) {
                throw new VaultReleaseException(
                        "named vault output does not pay the chain vault script");
            }
        }
        VaultReleaseRequest request = new VaultReleaseRequest(releaseInfo, digestHex);
        return new ReleaseContext(vault, pegInBlockHash, vaultTxHash, chainVaultScript,
                redeemScript, recipient, releaseInfo, unsignedTx, request, redeemPubkeys,
                threshold);
    }

    private LayerAnchor.AnchorBurn findMatchingBurn(AnchorRecord anchor, String vaultRef,
            String recipient, long amount, String tokenIdHex) throws Exception {
        List<LayerAnchor.AnchorBurn> burns = AnchorBurnList.parse(anchor.getBurnJson());
        for (LayerAnchor.AnchorBurn burn : burns) {
            if (burn != null
                    && java.util.Objects.equals(burn.getVaultRef(), vaultRef)
                    && java.util.Objects.equals(burn.getRecipient(), recipient)
                    && burn.getAmount() == amount
                    && java.util.Objects.equals(burn.getTokenIdHex(), tokenIdHex)) {
                return burn;
            }
        }
        return null;
    }

    /**
     * C4 coordinator API: build the deterministic release request for a
     * confirmed, finalized anchor burn. The vault output must still be unspent
     * and pay this chain's genesis vault script.
     */
    public VaultReleaseRequest buildVaultReleaseRequest(AnchorRecord anchor,
            LayerAnchor.AnchorBurn burn, BlockStoreInterface store) throws Exception {
        return resolveReleaseContext(anchor, burn, store, true).request();
    }

    /**
     * C4 slice 2: validate an operator request against current chain state and
     * reconstruct its exact deterministic transaction/digest. This is the gate
     * both before signing and before accepting a partial signature.
     */
    private ReleaseContext validateVaultReleaseRequest(VaultReleaseRequest request,
            BlockStoreInterface store) throws Exception {
        if (request == null || !request.structurallyValid()) {
            throw new VaultReleaseException("malformed vault release request");
        }
        AnchorRecord anchor;
        try {
            anchor = store.getAnchorByBlockHash(
                    Sha256Hash.wrap(request.getAnchorBlockHash().toLowerCase(Locale.ROOT)));
        } catch (Exception readFailure) {
            throw new VaultReleaseException("cannot read release anchor", readFailure);
        }
        if (anchor == null) {
            throw new VaultReleaseException("release anchor block is unknown");
        }
        if (!request.getChainId().equals(anchor.getChainId())) {
            throw new VaultReleaseException("request chain does not match anchor chain");
        }
        LayerAnchor.AnchorBurn burn = findMatchingBurn(anchor, request.getVaultRef(),
                request.getRecipient(), request.getAmount(), request.getTokenIdHex());
        if (burn == null) {
            throw new VaultReleaseException("request burn is not embedded in the anchor");
        }
        ReleaseContext ctx = resolveReleaseContext(anchor, burn, store, true);
        if (!ctx.request.getTxDigest().equalsIgnoreCase(request.getTxDigest())) {
            throw new VaultReleaseException(
                    "request txDigest does not match the deterministic release transaction");
        }
        return ctx;
    }

    /** C4 operator endpoint: validate a request and return this node's one partial signature. */
    public VaultReleasePartialSignature signVaultReleaseRequest(VaultReleaseRequest request,
            BlockStoreInterface store) throws Exception {
        ReleaseContext ctx = validateVaultReleaseRequest(request, store);
        if (!isMultisigVault(request.getChainId())) {
            throw new VaultReleaseException(
                    "single-key vault does not use operator partial signatures");
        }
        return signLocalPartial(ctx);
    }

    private VaultReleasePartialSignature signLocalPartial(ReleaseContext ctx) throws Exception {
        List<PQKey> localKeys = localVaultSignerKeys(
                vaultSettingsForChain(ctx.releaseInfo().getChainId()));
        if (localKeys.isEmpty()) {
            throw new VaultReleaseException("this node holds no operator vault key");
        }
        // One operator configures one key; sign once so one node cannot add
        // multiple operator identities with a single request.
        PQKey signer = localKeys.get(0);
        Sha256Hash digest = VaultReleaseTransactionBuilder.releaseSighash(
                ctx.unsignedTx, ctx.vaultScript, ctx.redeemScript);
        byte[] signature = signer.sign(digest).serialize();
        return new VaultReleasePartialSignature(
                Utils.HEX.encode(signer.getPublicKeyBytes()), Utils.HEX.encode(signature));
    }

    /** C4 partial-signature acceptance: validate the request, verify and retain one partial. */
    public int acceptVaultReleasePartial(VaultReleaseRequest request,
            VaultReleasePartialSignature partial, BlockStoreInterface store) throws Exception {
        ReleaseContext ctx = validateVaultReleaseRequest(request, store);
        if (!isMultisigVault(request.getChainId())) {
            throw new VaultReleaseException("single-key vault does not use partial signatures");
        }
        return vaultReleaseSignatureStore.add(request, partial, ctx.redeemPubKeys);
    }

    /** C4 combiner: assemble the deterministic release transaction from partials. */
    public Transaction combineVaultRelease(VaultReleaseRequest request,
            List<VaultReleasePartialSignature> partials, BlockStoreInterface store)
            throws Exception {
        ReleaseContext ctx = validateVaultReleaseRequest(request, store);
        if (!isMultisigVault(request.getChainId())) {
            throw new VaultReleaseException("single-key vault does not use partial signatures");
        }
        return VaultReleaseCombiner.combine(request, ctx.unsignedTx, ctx.vaultScript,
                ctx.redeemScript, ctx.threshold, ctx.redeemPubKeys, partials);
    }

    /**
     * C4 coordinator endpoint: retain one partial and, once the threshold is
     * met, submit the combined release block. Returns the release block hash
     * or null while more signatures are needed.
     */
    public Sha256Hash submitVaultReleasePartial(VaultReleaseRequest request,
            VaultReleasePartialSignature partial, BlockStoreInterface store) throws Exception {
        ReleaseContext ctx = validateVaultReleaseRequest(request, store);
        if (!isMultisigVault(request.getChainId())) {
            throw new VaultReleaseException("single-key vault does not use partial signatures");
        }
        int count = vaultReleaseSignatureStore.add(request, partial, ctx.redeemPubKeys);
        if (count < ctx.threshold) {
            return null;
        }
        String pendingKey = pendingReleaseKey(ctx.vault());
        synchronized (releaseLock(pendingKey)) {
            // F6: a repeated partial submission after the threshold is already
            // met must reuse the live pending release instead of building and
            // overwriting it with another fee-free block.
            Sha256Hash handled = handlePendingRelease(ctx.vault(), request.getVaultRef(),
                    pendingKey, store);
            if (handled != null) {
                return handled;
            }
            Transaction signed = VaultReleaseCombiner.combine(request, ctx.unsignedTx,
                    ctx.vaultScript, ctx.redeemScript, ctx.threshold, ctx.redeemPubKeys,
                    vaultReleaseSignatureStore.signaturesFor(request));
            return submitVaultReleaseBlock(ctx, signed, store);
        }
    }

    /** F6: one lock object per vault pending-release key. */
    private Object releaseLock(String pendingKey) {
        return vaultReleaseLocks.computeIfAbsent(pendingKey, k -> new Object());
    }

    /**
     * Collects this node's partial (if any) and configured operator responses,
     * then combines once the threshold is met. Returns null while waiting.
     */
    private Transaction tryCombineVaultRelease(ReleaseContext ctx, BlockStoreInterface store)
            throws Exception {
        collectVaultReleasePartials(ctx, store);
        return combineStoredVaultRelease(ctx);
    }

    /** Combines already-stored partials when the threshold is met, else null. */
    private Transaction combineStoredVaultRelease(ReleaseContext ctx) throws Exception {
        if (!isMultisigVault(ctx.releaseInfo().getChainId())) {
            return null;
        }
        if (vaultReleaseSignatureStore.count(ctx.request) < ctx.threshold) {
            return null;
        }
        return VaultReleaseCombiner.combine(ctx.request, ctx.unsignedTx, ctx.vaultScript,
                ctx.redeemScript, ctx.threshold, ctx.redeemPubKeys,
                vaultReleaseSignatureStore.signaturesFor(ctx.request));
    }

    /**
     * R6: local + configured operator partial collection. Requests run in
     * parallel with a short overall deadline; as soon as the threshold is met
     * the method returns without waiting for a slow or hanging operator.
     */
    private void collectVaultReleasePartials(ReleaseContext ctx, BlockStoreInterface store) {
        VaultSettings settings = vaultSettingsForChain(ctx.releaseInfo().getChainId());
        if (!settings.multisig()) {
            return;
        }
        if (!localVaultSignerKeys(settings).isEmpty()) {
            try {
                VaultReleasePartialSignature local = signLocalPartial(ctx);
                vaultReleaseSignatureStore.add(ctx.request, local, ctx.redeemPubKeys);
            } catch (Exception localFailure) {
                logger.warn("Local vault partial signing failed for {}: {}",
                        ctx.request.getVaultRef(), localFailure.getMessage());
            }
        }
        if (vaultReleaseSignatureStore.count(ctx.request) >= ctx.threshold) {
            return;
        }
        List<String> operatorUrls = settings.operatorUrls();
        if (operatorUrls == null || operatorUrls.isEmpty()) {
            return;
        }
        List<String> targets = new ArrayList<>();
        for (String base : operatorUrls) {
            String normalized = base == null ? null : base.trim().replaceAll("/+$", "");
            if (normalized != null && !normalized.isEmpty() && !targets.contains(normalized)) {
                targets.add(normalized);
            }
        }
        if (targets.isEmpty()) {
            return;
        }
        final String body;
        try {
            body = Json.jsonmapper().writeValueAsString(ctx.request);
        } catch (Exception serializeFailure) {
            logger.warn("Cannot serialize vault release request {}: {}",
                    ctx.request.getVaultRef(), serializeFailure.getMessage());
            return;
        }
        java.util.concurrent.CompletionService<VaultReleasePartialSignature> completions =
                new java.util.concurrent.ExecutorCompletionService<>(vaultOperatorPool);
        int submitted = 0;
        for (String target : targets) {
            final String operatorBase = target;
            completions.submit(() -> {
                byte[] raw = OkHttp3Util.postGossip(
                        operatorBase + "/" + ReqCmd.signVaultReleaseRequest.name(),
                        body.getBytes(StandardCharsets.UTF_8));
                return VaultReleasePartialSignature.fromBytes(raw);
            });
            submitted++;
        }
        long deadline = System.nanoTime()
                + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(OPERATOR_SIGNATURE_TIMEOUT_MS);
        int completed = 0;
        while (completed < submitted) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                logger.debug("Vault operator signature deadline reached for {} ({}/{} replies)",
                        ctx.request.getVaultRef(), completed, submitted);
                break;
            }
            try {
                java.util.concurrent.Future<VaultReleasePartialSignature> future =
                        completions.poll(remaining, java.util.concurrent.TimeUnit.NANOSECONDS);
                if (future == null) {
                    break;
                }
                completed++;
                VaultReleasePartialSignature partial = future.get();
                if (partial != null) {
                    vaultReleaseSignatureStore.add(ctx.request, partial, ctx.redeemPubKeys);
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception remoteFailure) {
                logger.debug("Vault operator did not return a partial for {}: {}",
                        ctx.request.getVaultRef(), remoteFailure.getMessage());
            }
            if (vaultReleaseSignatureStore.count(ctx.request) >= ctx.threshold) {
                return;
            }
        }
    }

    private Sha256Hash submitVaultReleaseBlock(ReleaseContext ctx, Transaction signedTx,
            BlockStoreInterface store) throws Exception {
        Block releaseBlock = cacheBlockPrototypeService.getBlockPrototype(store);
        releaseBlock.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        releaseBlock.addTransaction(signedTx);
        releaseBlock.invalidateTransactionHashes();
        String pendingKey = pendingReleaseKey(ctx.vault());
        store.savePosState(PENDING_RELEASE_SERVICE, pendingKey,
                releaseBlock.getHash().toString().getBytes(StandardCharsets.UTF_8));
        try {
            blockSaveService.saveBlockPermissive(releaseBlock, store);
        } catch (Exception e) {
            store.deletePosState(PENDING_RELEASE_SERVICE, pendingKey);
            throw e;
        }
        return releaseBlock.getHash();
    }

    /**
     * Peg-in: locks an L0 UTXO to the vault address. The caller submits a
     * SIGNED transaction that spends the UTXO and pays the vault; the input
     * scriptSig is verified against the UTXO's scriptPubKey (only the UTXO's
     * owner can produce it) before anything is locked. The L1 beneficiary is
     * carried in the signed tx's toAddressInSubtangle, so it is covered by the
     * input signature and cannot be changed after signing. The CROSSTANGLE
     * block wraps this transaction; the vault is keyed on the original
     * outpoint, so locking the same UTXO twice is rejected.
     */
    public void processPegIn(Transaction tx, BlockStoreInterface store) throws Exception {
        if (!bridgeConfiguration.isActive()) {
            return;
        }
        PegInLock lock = validatePegIn(tx, store);

        // Replay guard: a source UTXO can only be locked once. 2026-12-20
        // review item 23: query the L1 DESTINATION id, the same key the record
        // is saved under. Querying networkParameters.getChainId() (L0's own id)
        // never found it, so a re-submitted peg-in saved a second competing
        // fee-free block before the vault insert failed.
        VaultRecord existing = findVaultRecordBySourceOutpoint(store, lock.chainId(),
                lock.sourceBlockHash(), lock.sourceIndex());
        if (existing != null && vaultRecordLive(existing, store)) {
            logger.warn("Peg-in UTXO {}:{} already locked, skipping",
                    lock.sourceBlockHash(), lock.sourceIndex());
            return;
        }
        if (existing != null) {
            // H-2/F5: a row left by a block that never confirmed (or was
            // reorged out) is stale. Replace it so the still-spendable source
            // UTXO can be locked again instead of colliding on the vault
            // primary key.
            store.deleteVaultUTXO(lock.chainId(), lock.sourceBlockHash(), lock.sourceIndex());
        }

        Block b = cacheBlockPrototypeService.getBlockPrototype(store);
        b.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        b.addTransaction(tx);

        blockSaveService.saveBlockPermissive(b, store);

        VaultRecord vaultRecord = new VaultRecord(lock.chainId(),
                lock.sourceBlockHash(), lock.sourceIndex(), b.getHash(),
                lock.amount(), lock.tokenIdHex(), lock.beneficiaryAddress(), false);
        store.saveVaultUTXO(vaultRecord);

        logger.info("Peg-in: locked {} of token {} (outpoint {}:{}) to vault on L1 chain {} for beneficiary {}",
                lock.amount(), lock.tokenIdHex(), lock.sourceBlockHash(), lock.sourceIndex(),
                lock.chainId(), lock.beneficiaryAddress());
    }

    /** Parsed, validated peg-in lock shared by save and reconfirm paths. */
    private record PegInLock(String chainId, Sha256Hash sourceBlockHash, long sourceIndex,
            long amount, String tokenIdHex, String beneficiaryAddress) {
    }

    /**
     * Validates a peg-in transaction (ownership proof, vault payment, 1:1
     * value conservation, beneficiary and destination chain) and extracts the
     * lock it creates. Throws IllegalArgumentException for a non-peg-in tx.
     */
    private PegInLock validatePegIn(Transaction tx, BlockStoreInterface store) throws Exception {
        if (tx == null || tx.getInputs() == null || tx.getInputs().isEmpty()
                || tx.getOutputs() == null || tx.getOutputs().isEmpty()) {
            throw new IllegalArgumentException("peg-in transaction must have inputs and outputs");
        }
        if (tx.getInputs().size() != 1 || tx.getOutputs().size() != 1) {
            throw new IllegalArgumentException("peg-in transaction must have exactly one input and one output");
        }
        TransactionInput in = tx.getInput(0);
        UTXO utxo = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
                in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
        if (utxo == null) {
            throw new IllegalArgumentException("peg-in input UTXO is not found on this chain");
        }
        if (utxo.getScript() == null || in.getScriptSig() == null) {
            throw new IllegalArgumentException("peg-in input UTXO/scriptSig missing; cannot prove ownership");
        }
        // OWNERSHIP PROOF: the input scriptSig must correctly spend the UTXO's
        // scriptPubKey — only the UTXO's owner can produce it, so an attacker
        // cannot lock a UTXO it does not own.
        in.getScriptSig().correctlySpends(tx, 0, utxo.getScript(), Script.ALL_VERIFY_FLAGS);

        // 1:1 lock: the vault output must be worth EXACTLY the input it spends
        // (same amount AND same token). L0 consensus already enforces per-token
        // conservation, but recording the vault on the output rather than the
        // input closes the edge case where a malformed peg-in would create a
        // VaultRecord that diverges from the actual locked UTXO — on peg-out the
        // release is all-or-nothing (R5), so a record inflated above the real
        // output would permanently strand the collateral, and a record deflated
        // below it would let the release under-deliver.
        if (!tx.getOutput(0).getValue().equals(utxo.getValue())) {
            throw new IllegalArgumentException(
                    "peg-in output value must equal the input value (1:1 lock, same amount and token)");
        }

        // The L1 beneficiary travels in the signed tx and is covered by the
        // input signature, so it cannot be altered after signing.
        byte[] beneficiaryHash = tx.getToAddressInSubtangle();
        if (beneficiaryHash == null || beneficiaryHash.length == 0) {
            throw new IllegalArgumentException(
                    "peg-in transaction must declare the L1 beneficiary (toAddressInSubtangle)");
        }
        String l1BeneficiaryAddress = Address.fromHash160(networkParameters, beneficiaryHash).toBase58();

        // The L1 DESTINATION chain id keys the vault (the chain the wrapped
        // tokens live on). It must be declared in the signed transaction data,
        // so it is covered by the input signature and consistent with the
        // peg-out lookup (which uses the anchor's L1 chain id).
        String l1ChainId = pegInChainId(tx);
        if (l1ChainId == null || l1ChainId.isEmpty()) {
            throw new IllegalArgumentException(
                    "peg-in transaction must declare the L1 destination chain id (PegInInfo data)");
        }
        // H3: resolve THIS destination chain's genesis vault script. L0 stores
        // vaults for every chain in the genesis map, even when this node holds
        // a key for only one of them.
        Script expectedVault = vaultScriptForChain(l1ChainId);
        if (expectedVault == null) {
            throw new IllegalArgumentException(
                    "peg-in names chain " + l1ChainId + " with no genesis-fixed bridge vault");
        }
        if (!java.util.Arrays.equals(tx.getOutput(0).getScriptPubKey().getProgram(),
                expectedVault.getProgram())) {
            throw new IllegalArgumentException(
                    "peg-in output must pay the vault address for chain " + l1ChainId);
        }
        return new PegInLock(l1ChainId, utxo.getBlockHash(), utxo.getIndex(),
                tx.getOutput(0).getValue().getValue().longValue(),
                Utils.HEX.encode(tx.getOutput(0).getValue().getTokenid()), l1BeneficiaryAddress);
    }

    /** The L1 destination chain id declared in the peg-in transaction's PegInInfo data, or null. */
    private String pegInChainId(Transaction tx) {
        try {
            if (tx.getData() == null) {
                return null;
            }
            String dataClassName = tx.getDataClassName();
            if (dataClassName != null && !dataClassName.isEmpty()
                    && !"PegInInfo".equals(dataClassName)) {
                return null;
            }
            java.util.Map<String, Object> info = Json.jsonmapper().readValue(tx.getData(), java.util.Map.class);
            Object chainId = info.get("chainId");
            return chainId != null ? chainId.toString() : null;
        } catch (Exception e) {
            return null;
        }
    }

    boolean vaultExists(BlockStoreInterface store, String l1ChainId, Sha256Hash blockHash, long index)
            throws Exception {
        List<VaultRecord> vaults = store.getVaultUTXOsByChainId(l1ChainId, false);
        for (VaultRecord v : vaults) {
            if (v.getUtxoBlockHash().equals(blockHash) && v.getUtxoIndex() == index
                    && vaultRecordLive(v, store)) {
                return true;
            }
        }
        return false;
    }

    /**
     * H-2/F5: a vault row is live only while the block that created it is
     * CONFIRMED. A saved-but-never-confirmed or reorged-out peg-in/issuance
     * block must not leave a stale row blocking a legitimate re-lock or being
     * returned by a later peg-out lookup. Legacy rows without a containing
     * block (test / pre-pegInBlockHash fixtures) stay live.
     */
    private boolean vaultRecordLive(VaultRecord v, BlockStoreInterface store) {
        if (v == null || v.getPegInBlockHash() == null || store == null) {
            return true;
        }
        try {
            return store.isBlockConfirmed(v.getPegInBlockHash());
        } catch (Exception e) {
            // A store read failure is not proof the row is stale; keep it.
            return true;
        }
    }

    /** The vault row for a source outpoint in either spent state, or null. */
    private VaultRecord findVaultRecordBySourceOutpoint(BlockStoreInterface store, String chainId,
            Sha256Hash blockHash, long index) throws Exception {
        if (store == null || chainId == null || blockHash == null) {
            return null;
        }
        for (boolean spent : new boolean[] { false, true }) {
            List<VaultRecord> vaults = store.getVaultUTXOsByChainId(chainId, spent);
            if (vaults == null) {
                continue;
            }
            for (VaultRecord v : vaults) {
                if (v != null && blockHash.equals(v.getUtxoBlockHash()) && v.getUtxoIndex() == index) {
                    return v;
                }
            }
        }
        return null;
    }

    /** Resolves a vault reference (canonical peg-in output or legacy source outpoint) in either spent state. */
    private VaultRecord findVaultRecordByRef(BlockStoreInterface store, String chainId, String vaultRef)
            throws Exception {
        if (store == null || chainId == null || vaultRef == null) {
            return null;
        }
        String[] parts = vaultRef.split(":");
        if (parts.length != 2) {
            return null;
        }
        Sha256Hash blockHash = Sha256Hash.wrap(parts[0]);
        long index = Long.parseLong(parts[1]);
        for (boolean spent : new boolean[] { false, true }) {
            List<VaultRecord> vaults = store.getVaultUTXOsByChainId(chainId, spent);
            if (vaults == null) {
                continue;
            }
            for (VaultRecord v : vaults) {
                if (v == null) {
                    continue;
                }
                if (v.getPegInBlockHash() != null && v.getPegInBlockHash().equals(blockHash) && index == 0) {
                    return v;
                }
                if (v.getUtxoBlockHash().equals(blockHash) && v.getUtxoIndex() == index) {
                    return v;
                }
            }
        }
        return null;
    }

    /**
     * Replay guard used by the L1 issuance poll: a vault outpoint counts as
     * already handled if it appears in EITHER the unspent (peg-in locked) or
     * the spent (already-issued) vault set, so a lock observed twice never
     * mints wrapped tokens twice.
     */
    boolean vaultOutpointRecorded(BlockStoreInterface store, Sha256Hash blockHash, long index) throws Exception {
        String issuedKey = L1CrosstangleHandler.issuedLockKey(networkParameters.getChainId(), blockHash, index);
        if (issuedKey != null) {
            byte[] confirmed = store.getPosState(L1CrosstangleHandler.ISSUED_LOCK_SERVICE,
                    L1CrosstangleHandler.ISSUED_LOCK_PREFIX + issuedKey);
            if (confirmed != null) {
                return true;
            }
        }
        for (boolean spent : new boolean[] { false, true }) {
            List<VaultRecord> vaults = store.getVaultUTXOsByChainId(networkParameters.getChainId(), spent);
            for (VaultRecord v : vaults) {
                if (v.getUtxoBlockHash().equals(blockHash) && v.getUtxoIndex() == index
                        && vaultRecordLive(v, store)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Peg-out: releases exactly the vault referenced by the anchor's embedded,
     * signature-covered burn. The anchor must be confirmed and carry a valid
     * SPV proof (validated before the record exists). The release block spends
     * the locked value and pays it to the burn recipient; the vault is then
     * marked spent so the burn cannot be replayed.
     */
    public void processPegOut(AnchorRecord anchor, BlockStoreInterface store) throws Exception {
        if (!bridgeConfiguration.isActive()) {
            return;
        }
        if (anchor == null) {
            return;
        }
        // L0-side freeze: a disabled chain is frozen even for burns that were
        // confirmed BEFORE the freeze (the retry loop keeps re-attempting them).
        // While disabled, no collateral leaves L0 for that chain, so the vault
        // can later be recovered to the original depositors.
        if (anchorConfiguration.isChainDisabled(anchor.getChainId())) {
            logger.warn("Chain {} is disabled on L0; ignoring peg-out burn {} height {}",
                    anchor.getChainId(), anchor.getBurnJson(), anchor.getL1Height());
            return;
        }
        if (!anchor.isConfirmed()) {
            logger.warn("Peg-out requires confirmed anchor, chain {} height {}",
                    anchor.getChainId(), anchor.getL1Height());
            return;
        }
        // FINALITY GATE: a peg-out is honoured only after the anchor's L0 block
        // is FINALIZED (Casper FFG), not merely confirmed. Confirmation is
        // optimistic and reversible; releasing on confirmation would let a reorg
        // unconfirm the anchor after the vault was already released and marked
        // spent. A block at or below the finalized checkpoint's chainlength is on
        // the immutable branch, so the release can never be rolled back. The
        // PegOutRetryService re-attempts confirmed anchors until this passes.
        if (bridgeConfiguration.isRequireFinality() && !isAnchorFinalized(anchor, store)) {
            logger.info("Peg-out for chain {} height {} is confirmed but not yet finalized; deferring",
                    anchor.getChainId(), anchor.getL1Height());
            return;
        }
        if (anchor.getBurnJson() == null || anchor.getBurnJson().isEmpty()) {
            logger.warn("Peg-out requires an embedded burn in the anchor, chain {} height {}",
                    anchor.getChainId(), anchor.getL1Height());
            return;
        }

        List<LayerAnchor.AnchorBurn> burns = AnchorBurnList.parse(anchor.getBurnJson());
        if (burns.isEmpty()) {
            logger.warn("Peg-out anchor has an empty burn list, chain {} height {}",
                    anchor.getChainId(), anchor.getL1Height());
            return;
        }
        Exception firstFailure = null;
        for (LayerAnchor.AnchorBurn burn : burns) {
            try {
                processPegOutBurn(anchor, burn, store);
            } catch (Exception e) {
                logger.warn("Peg-out burn {} on chain {} height {} failed: {}",
                        burn != null ? burn.getVaultRef() : null, anchor.getChainId(),
                        anchor.getL1Height(), e.getMessage());
                if (firstFailure == null) {
                    firstFailure = e;
                }
            }
        }
        if (firstFailure != null) {
            throw firstFailure;
        }
    }

    /**
     * Settles one embedded burn. Called once per burn in the anchor's burn
     * list (H3): a failure on one burn is isolated so the remaining burns in
     * the same anchor can still settle.
     */
    private void processPegOutBurn(AnchorRecord anchor, LayerAnchor.AnchorBurn burn,
            BlockStoreInterface store) throws Exception {
        if (burn == null) {
            return;
        }
        // The vault is keyed by the L1 DESTINATION chain id (the chain the
        // wrapped tokens live on) — the peg-in saved it under that id, so the
        // lookup here uses the anchor's L1 chain id, not the node's own.
        VaultRecord vault = findVault(anchor.getChainId(), burn.getVaultRef(), store);
        if (vault == null) {
            // H3 idempotent backfill: a node that recorded locks only for its own
            // configured vault (before per-chain resolution) may be missing the
            // row for a confirmed peg-in that pays another chain's genesis
            // vault. Reconstruct it from the confirmed peg-in block named in
            // the burn's canonical vaultRef; validatePegIn re-checks the lock
            // against the declared chain's vault script, so a forged anchor
            // cannot fabricate a vault.
            vault = backfillVaultFromPegInBlock(anchor.getChainId(), burn.getVaultRef(), store);
        }
        if (vault == null) {
            // A later anchor may repeat a burn that is already settled: the
            // vault record is kept, marked spent, so say that instead of
            // claiming the token was never issued (the 2026-12-24 drill saw
            // this WARN on every anchor after a release).
            VaultRecord settled = findVaultRecordByRef(store, anchor.getChainId(), burn.getVaultRef());
            if (settled != null && settled.isSpent()) {
                logger.info("Peg-out burn {} on chain {} already released",
                        burn.getVaultRef(), anchor.getChainId());
                return;
            }
            logger.warn("Peg-out burn {} on chain {} has no L0 VaultRecord — the token was not "
                    + "issued via an L0 peg-in (L1-native tokens are not redeemable on L0)",
                    burn.getVaultRef(), anchor.getChainId());
            return;
        }
        if (vault.isSpent()) {
            vaultReleaseSignatureStore.clearForVault(anchor.getChainId(), burn.getVaultRef());
            logger.warn("Peg-out vault {} already released", burn.getVaultRef());
            return;
        }
        String pendingKey = pendingReleaseKey(vault);
        ReleaseContext pendingMultisig = null;
        synchronized (releaseLock(pendingKey)) {
            if (handlePendingRelease(vault, burn.getVaultRef(), pendingKey, store) != null) {
                return;
            }
            // R6: all state checks and the pending-marker write stay under the
            // per-vault lock; remote operator collection happens below, outside
            // the lock, so one hanging operator cannot stall every other
            // release or retry.
            ReleaseContext ctx = prepareVaultRelease(anchor, burn, vault, store);
            if (ctx == null) {
                return;
            }
            if (canSignVaultRelease(anchor.getChainId())) {
                // Dev/legacy path: this node holds the full local threshold and
                // signs all required signatures itself. Production C4 refuses
                // this configuration at startup (validateColocatedVaultKeys).
                if (!signVaultRelease(ctx.unsignedTx(), anchor.getChainId())) {
                    logger.warn("Peg-out: vault release not signed (vault {}), skipping",
                            burn.getVaultRef());
                    return;
                }
                Sha256Hash releaseHash = submitVaultReleaseBlock(ctx, ctx.unsignedTx(), store);
                logScheduledRelease(anchor, burn, ctx, releaseHash);
                return;
            }
            if (isMultisigVault(anchor.getChainId())) {
                // C4: independent operators provide partial signatures. The
                // request is strictly re-validated (confirmed finalized anchor,
                // matching burn, unspent vault output) before collection.
                try {
                    ReleaseContext strict = validateVaultReleaseRequest(ctx.request(), store);
                    Transaction already = combineStoredVaultRelease(strict);
                    if (already != null) {
                        Sha256Hash releaseHash =
                                submitVaultReleaseBlock(strict, already, store);
                        logScheduledRelease(anchor, burn, strict, releaseHash);
                        return;
                    }
                    pendingMultisig = strict;
                } catch (Exception invalid) {
                    logger.info("Peg-out vault {} cannot request operator signatures: {}",
                            burn.getVaultRef(), invalid.getMessage());
                    return;
                }
            } else {
                logger.warn("Peg-out: vault release not signed (vault {}), skipping",
                        burn.getVaultRef());
                return;
            }
        }
        // R6: collect partial signatures outside the vault lock. A hanging
        // operator is bounded by the short deadline and cannot prevent the M
        // responding operators from completing the release.
        if (pendingMultisig != null) {
            collectVaultReleasePartials(pendingMultisig, store);
            synchronized (releaseLock(pendingKey)) {
                // Re-check pending state under the lock: a concurrent retry or
                // another coordinator may have already written the release.
                if (handlePendingRelease(vault, burn.getVaultRef(), pendingKey, store) != null) {
                    return;
                }
                ReleaseContext fresh;
                try {
                    fresh = validateVaultReleaseRequest(pendingMultisig.request(), store);
                } catch (Exception invalid) {
                    logger.info("Peg-out vault {} release request no longer valid: {}",
                            burn.getVaultRef(), invalid.getMessage());
                    return;
                }
                Transaction signedTx = combineStoredVaultRelease(fresh);
                if (signedTx == null) {
                    logger.info("Peg-out vault {} waiting for {}/{} operator signatures; skipping",
                            burn.getVaultRef(),
                            vaultReleaseSignatureStore.count(fresh.request()),
                            fresh.threshold());
                    return;
                }
                Sha256Hash releaseHash = submitVaultReleaseBlock(fresh, signedTx, store);
                logScheduledRelease(anchor, burn, fresh, releaseHash);
            }
        }
    }

    /**
     * F6/R6: the release decision and pending-marker write run under the
     * vault's per-vault lock. All non-network validation and deterministic
     * transaction construction happen here; operator collection does not.
     */
    private ReleaseContext prepareVaultRelease(AnchorRecord anchor,
            LayerAnchor.AnchorBurn burn, VaultRecord vault, BlockStoreInterface store)
            throws Exception {
        // R5: peg-out is ALL-OR-NOTHING per vault. A partial burn is rejected:
        // returning the remainder as a change output would strand it (the vault
        // record is marked spent, so the change UTXO would have no unspent
        // VaultRecord and could never be released).
        if (burn.getAmount() != vault.getAmount()) {
            logger.warn("Peg-out burn amount {} does not match vault amount {} for {} (partial burns rejected)",
                    burn.getAmount(), vault.getAmount(), burn.getVaultRef());
            return null;
        }
        if (!burn.getTokenIdHex().equals(vault.getTokenIdHex())) {
            logger.warn("Peg-out burn token {} does not match vault token {}",
                    burn.getTokenIdHex(), vault.getTokenIdHex());
            return null;
        }

        // FLOW INVARIANT (per token, per L1 chain): cumulative L1->L0 (released)
        // must NEVER exceed cumulative L0->L1 (locked). A release may only draw
        // from the value still locked on L0 for this (chain, token) — the sum of
        // UNSPENT vaults. The per-vault all-or-nothing rule already makes each
        // release equal to one lock, so this is an explicit hard backstop: it
        // keeps the "peg-out <= peg-in" invariant enforced in the code, not just
        // by convention, and stays effective if a future change introduces
        // partial or fungible releases.
        BigInteger stillLocked = sumUnspentVaultValue(anchor.getChainId(), burn.getTokenIdHex(), store);
        if (BigInteger.valueOf(burn.getAmount()).compareTo(stillLocked) > 0) {
            logger.warn("Peg-out {} amount {} exceeds the still-locked {} of token {} on chain {}; "
                    + "L1->L0 would exceed L0->L1, rejecting", burn.getVaultRef(), burn.getAmount(),
                    stillLocked, burn.getTokenIdHex(), anchor.getChainId());
            return null;
        }

        try {
            // Legacy local release keeps the historical permissive output
            // check (existing test fixtures omit the peg-in transaction);
            // coordinated C4 releases re-validate the unspent output before
            // any operator signs or any block is built.
            return resolveReleaseContext(anchor, burn, store, false);
        } catch (VaultReleaseException invalid) {
            logger.warn("Peg-out burn {} on chain {} skipped: {}",
                    burn.getVaultRef(), anchor.getChainId(), invalid.getMessage());
            return null;
        }
    }

    private void logScheduledRelease(AnchorRecord anchor, LayerAnchor.AnchorBurn burn,
            ReleaseContext ctx, Sha256Hash releaseHash) throws Exception {
        logger.info("Peg-out: scheduled {} to {} for vault {} in release block {} (burn from anchor {}:{})",
                ctx.releaseInfo().getAmount(), burn.getRecipient(), burn.getVaultRef(), releaseHash,
                anchor.getChainId(), anchor.getL1Height());
    }

    /**
     * F6: inspect the vault's pending release marker while holding the vault
     * release lock. Returns the live (or just-confirmed) release block hash when
     * this call handled the release (rebroadcast or settled), or null after
     * clearing a corrupt/stale/obsolete marker so the caller may build a new
     * release. Shared by processPegOutBurn and submitVaultReleasePartial so
     * both submission paths obey the same rule.
     */
    private Sha256Hash handlePendingRelease(VaultRecord vault, String vaultRef,
            String pendingKey, BlockStoreInterface store) throws Exception {
        byte[] pendingRaw = store.getPosState(PENDING_RELEASE_SERVICE, pendingKey);
        if (pendingRaw == null || pendingRaw.length == 0) {
            return null;
        }
        String pendingHashHex = new String(pendingRaw, java.nio.charset.StandardCharsets.UTF_8).trim();
        Sha256Hash pendingHash = null;
        try {
            pendingHash = Sha256Hash.wrap(pendingHashHex);
        } catch (RuntimeException malformed) {
            // Corrupt marker: clear it and rebuild below.
        }
        if (pendingHash != null) {
            Block pendingBlock = store.get(pendingHash);
            if (pendingBlock != null) {
                if (store.isBlockConfirmed(pendingHash)) {
                    // Confirmation should already have applied this; heal
                    // a partially applied confirm without releasing twice.
                    store.markVaultUTXOSpent(vault.getChainId(), vault.getUtxoBlockHash(),
                            vault.getUtxoIndex());
                    store.deletePosState(PENDING_RELEASE_SERVICE, pendingKey);
                    vaultReleaseSignatureStore.clearForVault(vault.getChainId(), vaultRef);
                    logger.info("Peg-out vault {} pending release {} was already confirmed; marked spent",
                            vaultRef, pendingHash);
                    return pendingHash;
                }
                // F6: a pending block stored locally can still be permanently
                // unusable — its height may have fallen below the reward
                // reference cutoff (no future beacon may reference it), or it
                // may have been terminally rejected. Rebroadcasting it forever
                // stranded the vault. Rebuild a fresh release instead; both
                // blocks spend the same vault outpoint, so at most one can
                // confirm.
                String obsolete = pendingReleaseObsoleteReason(pendingBlock, pendingHash, store);
                if (obsolete != null) {
                    logger.warn("Peg-out vault {} pending release {} is {}; rebuilding a fresh release",
                            vaultRef, pendingHash, obsolete);
                } else {
                    // Resubmit the SAME pending release instead of building a
                    // competing block that would conflict with it.
                    blockSaveService.broadcastBlock(pendingBlock);
                    logger.info("Peg-out vault {} release block {} still pending; resubmitted",
                            vaultRef, pendingHash);
                    return pendingHash;
                }
            }
        }
        // The recorded release block is gone (mandatory save rolled back or
        // pruned). Drop the stale marker so a fresh release can be built.
        store.deletePosState(PENDING_RELEASE_SERVICE, pendingKey);
        return null;
    }

    /** Stable pending-release key for one vault row (chain, output block, index). */
    private static String pendingReleaseKey(VaultRecord vault) {
        return vault.getChainId() + "|" + vault.getUtxoBlockHash() + "|" + vault.getUtxoIndex();
    }

    /**
     * Returns why a pending release block can never confirm, or null when it
     * is still resubmittable. Checks, in order: a negative block-evaluation
     * solid (conflict), a DROPPED release transaction, and a block height below
     * the current reward reference cutoff. Read failures leave the block
     * resubmittable (the old safe behaviour) rather than discarding it.
     */
    private String pendingReleaseObsoleteReason(Block pendingBlock, Sha256Hash pendingHash,
            BlockStoreInterface store) {
        try {
            net.bigtai.core.BlockEvaluation eval = store.getBlockEvaluationsByhashs(pendingHash);
            if (eval != null && eval.getSolid() < 0) {
                return "terminally rejected (solid < 0)";
            }
            if (pendingBlock.getTransactions() != null) {
                for (Transaction tx : pendingBlock.getTransactions()) {
                    if (tx == null || tx.isCoinBase()) {
                        continue;
                    }
                    net.bigtai.server.data.TransactionStatusRecord status =
                            store.getTransactionStatus(tx.getHash());
                    if (status != null && status.getStatus()
                            == net.bigtai.server.data.TransactionStatus.DROPPED) {
                        return "terminally rejected (transaction DROPPED)";
                    }
                }
            }
            long height = eval != null ? eval.getHeight() : pendingBlock.getHeight();
            if (height < 0) {
                return null;
            }
            TXReward tip = store.getMaxConfirmedReward();
            if (tip == null || tip.getBlockHash() == null) {
                return null;
            }
            long cutoff = net.bigtai.server.service.RewardCutoff.height(tip.getBlockHash(),
                    store, networkParameters);
            if (cutoff >= 0 && height < cutoff) {
                return "past the reference cutoff (height " + height + " < " + cutoff + ")";
            }
        } catch (Exception e) {
            logger.debug("Cannot determine whether pending release {} is obsolete: {}",
                    pendingHash, e.getMessage());
        }
        return null;
    }

    /**
     * Sum of the UNSPENT vault value for (chainId, tokenId) — the collateral
     * still locked on L0 (the "L0 -> L1" inflow that has not yet been withdrawn).
     * Peg-outs (the "L1 -> L0" outflow) may never exceed this per token.
     */
    private BigInteger sumUnspentVaultValue(String chainId, String tokenIdHex, BlockStoreInterface store)
            throws Exception {
        BigInteger sum = BigInteger.ZERO;
        for (VaultRecord v : store.getVaultUTXOsByChainId(chainId, false)) {
            if (tokenIdHex.equals(v.getTokenIdHex()) && vaultRecordLive(v, store)) {
                sum = sum.add(BigInteger.valueOf(v.getAmount()));
            }
        }
        return sum;
    }

    /**
     * True when the anchor's L0 block has reached Casper FFG finality — its
     * confirmed chainlength is at or below the last finalized checkpoint's
     * chainlength. Confirmation alone is optimistic and reversible (a reorg can
     * unconfirm it); finality is the only state under which a released vault
     * cannot later be rolled back. Fails closed on any error or when no
     * finalized checkpoint exists yet.
     */
    private boolean isAnchorFinalized(AnchorRecord anchor, BlockStoreInterface store) {
        try {
            if (anchor.getBlockHash() == null) {
                return false;
            }
            CasperService.Checkpoint finalized = casperService.getLastFinalizedCheckpoint(store);
            if (finalized == null || finalized.getBlockHash() == null) {
                return false;
            }
            long finalizedLength = store.getRewardChainLength(finalized.getBlockHash());
            if (finalizedLength <= 0) {
                return false;
            }
            net.bigtai.core.BlockEvaluation eval = store.getBlockEvaluationsByhashs(anchor.getBlockHash());
            long anchorLength = eval != null ? eval.getChainlength() : -1L;
            return anchorLength > 0 && anchorLength <= finalizedLength;
        } catch (Exception e) {
            logger.warn("Anchor finality check failed for chain {} height {}: {}",
                    anchor.getChainId(), anchor.getL1Height(), e.getMessage());
            return false;
        }
    }

    VaultRecord findVault(String chainId, String vaultRef, BlockStoreInterface store) throws Exception {
        if (chainId == null || vaultRef == null || store == null) {
            return null;
        }
        List<VaultRecord> vaults = store.getVaultUTXOsByChainId(chainId, false);
        for (VaultRecord v : vaults) {
            if (v == null || !vaultRecordLive(v, store)) {
                continue;
            }
            // M1 (2026-12-23 review): L0 consensus requires the burn's vaultRef
            // and VaultReleaseInfo.vaultRef to be the EXACT canonical peg-in
            // OUTPUT outpoint (<pegInBlockHash>:0, or <utxoBlockHash>:0 for
            // legacy rows without a containing block). Accepting a legacy source
            // outpoint or a non-canonical spelling here only built a release
            // block that L0 deterministically rejects.
            Sha256Hash canonicalBlock = v.getPegInBlockHash() != null
                    ? v.getPegInBlockHash() : v.getUtxoBlockHash();
            if (canonicalBlock == null) {
                continue;
            }
            if (v.getPegInBlockHash() == null && v.getUtxoIndex() != 0) {
                continue;
            }
            String canonicalRef = VaultReleaseInfo.canonicalVaultRef(canonicalBlock, 0L);
            if (canonicalRef.equals(vaultRef)) {
                return v;
            }
        }
        return null;
    }

    /**
     * H3: idempotently reconstruct a missing VaultRecord from the confirmed
     * CROSSTANGLE peg-in block named by the burn's canonical vaultRef. Before
     * per-chain vault resolution, a node could skip a lock that paid another
     * chain's genesis vault script; this recovers those rows without trusting
     * the anchor: {@link #validatePegIn} re-validates the ownership proof, the
     * declared destination chain and that chain's genesis vault payment.
     */
    VaultRecord backfillVaultFromPegInBlock(String chainId, String vaultRef,
            BlockStoreInterface store) throws Exception {
        if (chainId == null || vaultRef == null || store == null) {
            return null;
        }
        String[] parts = vaultRef.split(":");
        if (parts.length != 2) {
            return null;
        }
        long index;
        try {
            index = Long.parseLong(parts[1]);
        } catch (NumberFormatException invalid) {
            return null;
        }
        if (index != 0L) {
            return null;
        }
        Sha256Hash pegInBlockHash;
        try {
            pegInBlockHash = Sha256Hash.wrap(parts[0]);
        } catch (RuntimeException invalid) {
            return null;
        }
        Block pegInBlock = store.get(pegInBlockHash);
        if (pegInBlock == null || pegInBlock.getBlockType() != BlockType.BLOCKTYPE_CROSSTANGLE
                || pegInBlock.getTransactions() == null
                || pegInBlock.getTransactions().isEmpty()) {
            return null;
        }
        try {
            if (!store.isBlockConfirmed(pegInBlockHash)) {
                return null;
            }
        } catch (Exception unreadable) {
            return null;
        }
        VaultRecord existing = findVaultRecordByRef(store, chainId, vaultRef);
        if (existing != null) {
            return existing;
        }
        for (Transaction tx : pegInBlock.getTransactions()) {
            if (tx == null) {
                continue;
            }
            try {
                PegInLock lock = validatePegIn(tx, store);
                if (!chainId.equals(lock.chainId())) {
                    continue;
                }
                VaultRecord recovered = new VaultRecord(chainId, lock.sourceBlockHash(),
                        lock.sourceIndex(), pegInBlockHash, lock.amount(), lock.tokenIdHex(),
                        lock.beneficiaryAddress(), false);
                store.saveVaultUTXO(recovered);
                logger.info("Backfilled missing vault record for chain {} from confirmed peg-in block {}",
                        chainId, pegInBlockHash);
                return recovered;
            } catch (Exception notThisPegIn) {
                // try the next transaction / leave absent if none is a valid peg-in
            }
        }
        return null;
    }

    /**
     * H-2: remove vault rows written by a CROSSTANGLE block that L0 has now
     * unconfirmed (reorged out). Idempotent; a no-op when the block created no
     * vault rows. Called from the unconfirm path of the L0 CROSSTANGLE handler.
     */
    public void rollbackVaultsForBlock(Block block, BlockStoreInterface store) throws Exception {
        if (block == null || store == null || block.getBlockType() != BlockType.BLOCKTYPE_CROSSTANGLE) {
            return;
        }
        store.deleteVaultUTXOsByPegInBlockHash(block.getHash());
        // H-2/F3: a reorged-out RELEASE block must not leave the vault marked
        // spent (findVault only returns unspent rows, so the retry service
        // would never release the still-valid burn). Clear the spend marker so
        // the release can be retried on the canonical branch.
        if (block.getTransactions() != null) {
            for (Transaction tx : block.getTransactions()) {
                if (tx == null || !VaultReleaseInfo.DATA_CLASS.equals(tx.getDataClassName())) {
                    continue;
                }
                VaultReleaseInfo info;
                try {
                    info = VaultReleaseInfo.fromBytes(tx.getData());
                } catch (Exception malformed) {
                    continue;
                }
                if (info == null || info.getVaultRef() == null) {
                    continue;
                }
                VaultRecord vault = findVaultRecordByRef(store, info.getChainId(), info.getVaultRef());
                if (vault == null) {
                    // H3: a release can reference a lock this node skipped before
                    // per-chain vault resolution; reconstruct it idempotently
                    // from the confirmed peg-in block before marking it spent.
                    try {
                        vault = backfillVaultFromPegInBlock(info.getChainId(),
                                info.getVaultRef(), store);
                    } catch (Exception backfillFailed) {
                        logger.debug("Vault backfill for release {} failed: {}",
                                info.getVaultRef(), backfillFailed.getMessage());
                    }
                }
                if (vault != null) {
                    if (vault.isSpent()) {
                        store.setVaultUTXOSpent(vault.getChainId(), vault.getUtxoBlockHash(),
                                vault.getUtxoIndex(), false);
                        logger.info("Cleared spent marker for vault {} rolled back by block {}",
                                info.getVaultRef(), block.getHashAsString());
                    }
                    clearPendingReleaseIfBlock(store, vault, block.getHash());
                }
            }
        }
        logger.info("Rolled back vault rows created by reorged CROSSTANGLE block {}",
                block.getHashAsString());
    }

    /**
     * H-2/F2/F3: restores the bridge effects of a CROSSTANGLE block that has
     * just been CONFIRMED. A peg-in row deleted by an earlier unconfirm (same
     * block re-confirmed after a reorg back) is recreated from the confirmed
     * transaction, and a vault-release block re-marks its vault spent.
     * Idempotent; a no-op for non-bridge transactions.
     */
    public void restoreVaultsForBlock(Block block, BlockStoreInterface store) throws Exception {
        if (block == null || store == null || block.getBlockType() != BlockType.BLOCKTYPE_CROSSTANGLE
                || block.getTransactions() == null || !isActive()) {
            return;
        }
        for (Transaction tx : block.getTransactions()) {
            if (tx == null) {
                continue;
            }
            if (VaultReleaseInfo.DATA_CLASS.equals(tx.getDataClassName())) {
                VaultReleaseInfo info;
                try {
                    info = VaultReleaseInfo.fromBytes(tx.getData());
                } catch (Exception malformed) {
                    continue;
                }
                if (info == null || info.getVaultRef() == null) {
                    continue;
                }
                VaultRecord vault = findVaultRecordByRef(store, info.getChainId(), info.getVaultRef());
                if (vault != null) {
                    if (!vault.isSpent()) {
                        store.markVaultUTXOSpent(vault.getChainId(), vault.getUtxoBlockHash(),
                                vault.getUtxoIndex());
                    }
                    vaultReleaseSignatureStore.clearForVault(vault.getChainId(),
                            info.getVaultRef());
                    clearPendingRelease(store, vault);
                }
                continue;
            }
            try {
                PegInLock lock = validatePegIn(tx, store);
                VaultRecord existing = findVaultRecordBySourceOutpoint(store, lock.chainId(),
                        lock.sourceBlockHash(), lock.sourceIndex());
                if (existing != null && block.getHash().equals(existing.getPegInBlockHash())) {
                    continue; // already recorded by this block
                }
                if (existing != null) {
                    if (vaultRecordLive(existing, store)) {
                        continue; // a confirmed block already owns this source outpoint
                    }
                    store.deleteVaultUTXO(lock.chainId(), lock.sourceBlockHash(), lock.sourceIndex());
                }
                store.saveVaultUTXO(new VaultRecord(lock.chainId(), lock.sourceBlockHash(),
                        lock.sourceIndex(), block.getHash(), lock.amount(), lock.tokenIdHex(),
                        lock.beneficiaryAddress(), false));
            } catch (Exception notPegIn) {
                logger.debug("CROSSTANGLE tx in block {} is not a peg-in: {}",
                        block.getHashAsString(), notPegIn.getMessage());
            }
        }
    }

    private static void clearPendingRelease(BlockStoreInterface store, VaultRecord vault) throws Exception {
        store.deletePosState(PENDING_RELEASE_SERVICE, pendingReleaseKey(vault));
    }

    private static void clearPendingReleaseIfBlock(BlockStoreInterface store, VaultRecord vault,
            Sha256Hash blockHash) throws Exception {
        String key = pendingReleaseKey(vault);
        byte[] raw = store.getPosState(PENDING_RELEASE_SERVICE, key);
        if (raw == null) {
            return;
        }
        String recorded = new String(raw, java.nio.charset.StandardCharsets.UTF_8).trim();
        if (blockHash != null && blockHash.toString().equals(recorded)) {
            store.deletePosState(PENDING_RELEASE_SERVICE, key);
        }
    }

    /**
     * Called on L1: observes L0 vault locks for this chain and issues wrapped
     * tokens to the beneficiaries, skipping locks that were already issued
     * (replay protection). Queries L0 with the CONFIGURED vault address, not a
     * fresh random key.
     *
     * <p>Issuance is authenticated (N1), destination-chain-scoped (N2) and
     * bound to a hash-verified, confirmed L0 vault lock (N3):
     * <ul>
     * <li>the locking block returned by L0 is hash-verified against the
     *     requested hash, and the vault UTXO must be created by that block's
     *     transaction,</li>
     * <li>the lock transaction must actually pay the configured vault address
     *     for the same value,</li>
     * <li>the lock must declare THIS chain as its L1 destination
     *     (PegInInfo.chainId) — otherwise one L0 deposit would mint wrapped
     *     tokens on every watching L1 chain,</li>
     * <li>the wrapped mint itself is a signed, chain-scoped issuance that every
     *     L1 node re-validates via {@link L1CrosstangleHandler}.</li>
     * </ul>
     *
     * <p>Residual (N3-residual): the L0 "confirmed" flag on a vault UTXO is
     * ENDPOINT-CLAIMED (L0's reward-chain confirmation, not Casper finality). The
     * fabrication vectors above are closed (hash commitment, vault-payment
     * binding, declared chain id); binding the mint to an L0-FINALIZED anchor
     * or a confirmation-depth threshold is left open as a known limitation.
     */
    public void processPegInFromL0(BlockStoreInterface store) throws Exception {
        if (!bridgeConfiguration.isActive()) {
            return;
        }
        java.util.List<String> l0Urls = anchorConfiguration.getEffectiveL0Urls();
        if (l0Urls.isEmpty()) {
            return;
        }
        // H-1 fail-closed guard: L1 cannot independently verify L0 lock
        // existence/finality until an on-chain L0 inclusion proof exists, so
        // the configured L0 endpoint must be explicitly trusted before any
        // mint. This closes the default requireFinality=true path too: an
        // operator must opt in, not merely leave defaults alone.
        boolean lightClientMode = networkParameters != null
                && networkParameters.isBridgeLightClientEnabled();
        if (!lightClientMode && !bridgeConfiguration.isTrustedL0Source()) {
            logger.error("Refusing to mint wrapped tokens: bridge.trustedL0Source=true is required "
                    + "because L1 cannot verify L0 lock existence/finality independently");
            return;
        }
        if (!lightClientMode && !bridgeConfiguration.isRequireFinality()
                && !bridgeConfiguration.isAllowUnfinalizedIssuance()) {
            logger.error("Refusing to mint wrapped tokens: bridge.requireFinality=false without "
                    + "bridge.allowUnfinalizedIssuance=true (untrusted L0 finality claims)");
            return;
        }
        if (!vaultSettingsForChain(networkParameters == null ? null
                : networkParameters.getChainId()).scriptConfigured()) {
            logger.warn("bridge vault is not configured; cannot observe L0 vault locks");
            return;
        }
        // C2 (2026-12-26 review): every mint proof must be built from the
        // CONFIRMED branch's light-client states, the exact set L1 consensus
        // validation re-derives (L1CrosstangleHandler.validateLightClientProof).
        // A node whose local current row is orphaned or ahead would otherwise
        // emit a consensus-invalid mint and consume the poll budget.
        java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> l0BranchStates = null;
        java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> l0TrustedStarts = null;
        if (lightClientMode) {
            try {
                l0BranchStates = bridgeBranchStates(store);
                l0TrustedStarts = net.bigtai.bridge.lightclient.BridgeLightClientStore
                        .trustedBootstraps("L0", networkParameters, store);
            } catch (Exception unavailable) {
                logger.debug("L0 branch light-client state is unavailable; deferring peg-in: {}",
                        unavailable.getMessage());
                return;
            }
        }

        long pollDeadlineNanos = System.nanoTime() + BRIDGE_POLL_BUDGET_MS * 1_000_000L;
        // C1 (latest review): getRemoteBalances returns a round-robin
        // interleave of every endpoint's candidates, and each candidate is
        // charged to its source endpoint's fair work share below, so a lying
        // first endpoint's fabricated outputs cannot consume the poll budget
        // before the honest endpoint's lock is processed.
        List<BalanceCandidate> candidates = getRemoteBalances(l0Urls, store, pollDeadlineNanos);
        java.util.Set<String> sourceEndpoints = new java.util.HashSet<>();
        for (BalanceCandidate candidate : candidates) {
            if (candidate != null && candidate.endpoint != null) {
                sourceEndpoints.add(candidate.endpoint);
            }
        }
        long processingBudgetNanos = Math.max(1L,
                pollDeadlineNanos - System.nanoTime());
        long perEndpointShareNanos = Math.max(L0_REQUEST_TIMEOUT_MS * 1_000_000L,
                processingBudgetNanos / Math.max(1, sourceEndpoints.size()));
        java.util.Map<String, Long> endpointWorkNanos = new java.util.HashMap<>();
        java.util.Set<String> issuedOutpoints = new java.util.HashSet<>();
        for (BalanceCandidate balanceCandidate : candidates) {
            UTXO output = balanceCandidate == null ? null : balanceCandidate.utxo;
            if (output == null) {
                continue;
            }
            long candidateStartNanos = System.nanoTime();
            if (candidateStartNanos >= pollDeadlineNanos) {
                logger.debug("Peg-in poll deadline reached; remaining locks deferred to next poll");
                break;
            }
            String sourceEndpoint = balanceCandidate.endpoint;
            long endpointUsedNanos = endpointWorkNanos.getOrDefault(sourceEndpoint, 0L);
            if (endpointUsedNanos >= perEndpointShareNanos) {
                logger.debug("Deferring remaining L0 lock candidates from {} after its fair "
                        + "work share ({} ms) to the next poll", sourceEndpoint,
                        endpointUsedNanos / 1_000_000L);
                continue;
            }
            long candidateDeadlineNanos = Math.min(pollDeadlineNanos,
                    candidateStartNanos + Math.max(1L,
                            perEndpointShareNanos - endpointUsedNanos));
            try {
                String outpointKey = output.getBlockHashHex() + ":" + output.getIndex();
                if (issuedOutpoints.contains(outpointKey)) {
                    continue;
                }
                // A ledger-preserving reset replays the old BIG ledger in
                // genesis instead of re-minting each lock. Skip exactly those
                // outpoints, or the same collateral would be minted twice.
                if (pegInOutpointSkipped(output.getBlockHash(), output.getIndex())) {
                    logger.debug("Vault lock {}:{} is covered by the genesis carry-over, skipping",
                            output.getBlockHash(), output.getIndex());
                    continue;
                }
                if (vaultOutpointRecorded(store, output.getBlockHash(), output.getIndex())) {
                    logger.debug("Vault lock {}:{} already issued, skipping", output.getBlockHash(), output.getIndex());
                    continue;
                }
                // C1 (2026-12-26 review): in light-client mode the endpoint's
                // "confirmed" flag is informational. A valid finalized proof
                // (checked below) is the only gate, so a stale or lying
                // availability endpoint cannot suppress a legitimate mint.
                if (!lightClientMode && !output.isConfirmed()) {
                    logger.debug("Vault lock {}:{} not yet confirmed on L0, skipping",
                            output.getBlockHash(), output.getIndex());
                    continue;
                }
                // FINALITY GATE (issuance): mirror the peg-out gate — only mint
                // wrapped tokens against a lock that is L0-FINALIZED, not merely
                // confirmed. L0 confirmation is endpoint-claimed and reversible;
                // a reorg after minting would leave wrapped supply unbacked.
                if (!lightClientMode && bridgeConfiguration.isRequireFinality()
                        && !isLockFinalizedOnL0(l0Urls, output.getBlockHashHex(),
                                candidateDeadlineNanos)) {
                    logger.debug("Vault lock {}:{} not yet finalized on L0, deferring mint",
                            output.getBlockHash(), output.getIndex());
                    continue;
                }

                // N3: fetch the locking block and verify its hash matches the
                // requested one — the block hash is a commitment to its content,
                // so a MITM/compromised L0 cannot return a fabricated block.
                Block remoteBlock = getRemoteBlock(l0Urls, output.getBlockHashHex(),
                        candidateDeadlineNanos);
                if (remoteBlock.getTransactions() == null || remoteBlock.getTransactions().isEmpty()) {
                    continue;
                }
                int lockTxIndex = -1;
                Transaction lockTx = null;
                for (int i = 0; i < remoteBlock.getTransactions().size(); i++) {
                    Transaction candidate = remoteBlock.getTransactions().get(i);
                    if (candidate != null && candidate.getHash() != null
                            && candidate.getHash().equals(output.getTxHash())) {
                        lockTxIndex = i;
                        lockTx = candidate;
                        break;
                    }
                }
                if (lockTx == null || lockTxIndex < 0) {
                    logger.warn("Vault UTXO {}:{} tx {} is not in block {}; skipping",
                            output.getBlockHash(), output.getIndex(), output.getTxHash(),
                            output.getBlockHash());
                    continue;
                }
                // Bind the UTXO to the fetched block: the vault output must come
                // from THIS block's transaction.
                if (lockTx.getHash() == null || !lockTx.getHash().equals(output.getTxHash())) {
                    logger.warn("Vault UTXO {}:{} does not match the locking block's transaction, skipping",
                            output.getBlockHash(), output.getIndex());
                    continue;
                }
                // N2: the peg-in must declare THIS chain as its L1 destination;
                // otherwise one L0 deposit would mint wrapped tokens on every
                // watching L1 chain (1:N collateral multiplication). This is
                // also how a change output back to the vault is told apart from
                // a lock: only a PegInInfo transaction is a candidate, so a
                // change output is skipped quietly instead of being retried and
                // warned about on every poll.
                String declaredChain = pegInChainId(lockTx);
                if (declaredChain == null || !declaredChain.equals(networkParameters.getChainId())) {
                    logger.debug("Vault lock {}:{} declares chain {} (this chain is {}), skipping",
                            output.getBlockHash(), output.getIndex(), declaredChain,
                            networkParameters.getChainId());
                    continue;
                }

                // The lock tx must ACTUALLY pay the configured vault address for
                // the same value — a fabricated balance listing cannot name an
                // arbitrary L0 block as a vault lock. Check the exact output the
                // UTXO refers to: one transaction may pay the vault twice (lock
                // plus change), and comparing against "the first vault output"
                // misattributes both.
                Coin vaultValue = vaultPaymentValue(lockTx, output.getIndex());
                if (vaultValue == null || !vaultValue.equals(output.getValue())) {
                    logger.warn("Locking block {}:{} does not pay the vault (or value mismatch), skipping",
                            output.getBlockHash(), output.getIndex());
                    continue;
                }

                byte[] toAddressInSubtangle = lockTx.getToAddressInSubtangle();
                if (toAddressInSubtangle == null) {
                    continue;
                }

                byte[] bridgeProof = null;
                if (lightClientMode) {
                    bridgeProof = fetchVerifiedL0Proof(l0Urls, output.getBlockHash(),
                            lockTxIndex, output.getTxHash(), l0BranchStates, l0TrustedStarts,
                            candidateDeadlineNanos);
                    if (bridgeProof == null) {
                        logger.debug("Vault lock {}:{} has no finalized L0 light-client proof yet, "
                                + "deferring mint", output.getBlockHash(), output.getIndex());
                        continue;
                    }
                }

                // Mint wrapped tokens EXACTLY ONCE, to the locked beneficiary.
                // The value is backed 1:1 by the observed L0 vault lock — never
                // minted twice (a second mint to the vault key would over-issue
                // 2x collateral).
                Address address = Address.fromHash160(networkParameters, toAddressInSubtangle);
                if (!issueWrappedTokens(address, output.getValue(),
                        output.getBlockHash(), output.getIndex(), store, bridgeProof)) {
                    continue;
                }
                issuedOutpoints.add(outpointKey);
                // C-2: do NOT write the issued marker before confirmation. The
                // L1CrosstangleHandler writes it at confirm and removes it on
                // unconfirm, keyed by the issuance block hash, so a reorged or
                // rejected issuance is retried on the next poll.

                logger.info("Peg-in from L0: issued wrapped {} to {}",
                        output.getValue().toString(), address);
            } catch (Exception e) {
                logger.warn("Failed to process peg-in from L0", e);
            } finally {
                endpointWorkNanos.merge(sourceEndpoint,
                        System.nanoTime() - candidateStartNanos, Long::sum);
            }
        }
    }

    /**
     * True when the L0 lock outpoint is listed in
     * {@code bridge.pegInSkipOutpointsFile}, i.e. its wrapped mint is already
     * part of the chain's genesis carry-over. With the property unset nothing is
     * skipped. With it set but unreadable, EVERY outpoint is skipped (fail
     * closed) so a broken file can never double-mint collateral.
     */
    boolean pegInOutpointSkipped(Sha256Hash blockHash, long index) {
        // C1: a lock listed in the genesis-committed carry-over lock list is
        // never minted by consensus; skip it in the producer as well so the
        // poll does not resubmit a doomed issuance.
        if (networkParameters != null
                && networkParameters.getBridgeGenesisLock(blockHash, index) != null) {
            return true;
        }
        String file = bridgeConfiguration.getPegInSkipOutpointsFile();
        if (file == null || file.isBlank()) {
            return false;
        }
        loadPegInSkipOutpoints(file);
        if (pegInSkipLoadFailed) {
            return true;
        }
        return pegInSkipOutpoints.contains(blockHash.toString() + ":" + index);
    }

    private synchronized void loadPegInSkipOutpoints(String file) {
        Path path;
        try {
            path = Paths.get(file);
        } catch (RuntimeException e) {
            failPegInSkipLoad(file, e);
            return;
        }
        if (!Files.isRegularFile(path)) {
            failPegInSkipLoad(file, new java.io.FileNotFoundException(file));
            return;
        }
        long modified;
        try {
            modified = Files.getLastModifiedTime(path).toMillis();
        } catch (Exception e) {
            failPegInSkipLoad(file, e);
            return;
        }
        if (!pegInSkipLoadFailed && file.equals(pegInSkipFileLoaded)
                && modified == pegInSkipFileModified) {
            return;
        }
        try {
            Set<String> parsed = new HashSet<>();
            for (String raw : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                String line = raw.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                if (!line.matches("[0-9a-fA-F]{64}:\\d+")) {
                    throw new IllegalArgumentException(
                            "invalid outpoint '" + line + "' (expected <64-hex-blockhash>:<index>)");
                }
                parsed.add(line.toLowerCase(Locale.ROOT));
            }
            pegInSkipOutpoints = Set.copyOf(parsed);
            pegInSkipFileLoaded = file;
            pegInSkipFileModified = modified;
            pegInSkipLoadFailed = false;
            pegInSkipFailureLogged = null;
            logger.info("Peg-in skip list: {} already-carried-over outpoint(s) from {}", parsed.size(), file);
        } catch (Exception e) {
            failPegInSkipLoad(file, e);
        }
    }

    private void failPegInSkipLoad(String file, Exception e) {
        pegInSkipLoadFailed = true;
        pegInSkipOutpoints = Set.of();
        String key = file + "|" + e.getClass().getName() + "|" + e.getMessage();
        if (!key.equals(pegInSkipFailureLogged)) {
            pegInSkipFailureLogged = key;
            logger.error("Cannot read bridge.pegInSkipOutpointsFile {} ({}); refusing all peg-ins "
                    + "until it is readable", file, e.getMessage());
        }
    }

    /**
     * The value the output at {@code index} pays to the configured vault
     * address, or null when that output does not pay the vault at all. The
     * index matters: a lock transaction normally also returns its change to the
     * same vault address, and that change output must never be mistaken for a
     * second lock.
     */
    private Coin vaultPaymentValue(Transaction lockTx, long index) {
        Script ownVault = networkParameters == null ? null
                : vaultScriptForChain(networkParameters.getChainId());
        if (ownVault == null) {
            ownVault = vaultScript(networkParameters == null ? null
                    : networkParameters.getChainId());
        }
        byte[] vaultProgram = ownVault.getProgram();
        java.util.List<TransactionOutput> outputs = lockTx.getOutputs();
        if (index < 0 || index >= outputs.size()) {
            return null;
        }
        TransactionOutput out = outputs.get((int) index);
        if (java.util.Arrays.equals(out.getScriptPubKey().getProgram(), vaultProgram)) {
            return out.getValue();
        }
        return null;
    }

    /**
     * Issues the wrapped tokens as an AUTHENTICATED bridge issuance: a
     * zero-input CROSSTANGLE mint declaring this chain and the L0 lock
     * reference, signed by the chain's DEDICATED issuance key (R4 — the vault
     * key stays on L0 and is never used to sign issuance). Every L1 node
     * verifies the signature (and chain id) via {@link L1CrosstangleHandler}
     * before the block is accepted, and the lock is replay-guarded at
     * confirmation (R3).
     */
    private boolean issueWrappedTokens(Address address, Coin amount, Sha256Hash lockBlockHash, long lockIndex,
            BlockStoreInterface store, byte[] bridgeProof) throws Exception {
        boolean lightClientMode = networkParameters != null
                && networkParameters.isBridgeLightClientEnabled();
        boolean multisig = bridgeConfiguration.getIssuancePubKeyHexList() != null
                && !bridgeConfiguration.getIssuancePubKeyHexList().isEmpty();
        java.util.List<PQKey> signers = new ArrayList<>();
        if (!lightClientMode) {
            if (multisig) {
                for (String hex : bridgeConfiguration.getIssuancePriKeyHexList()) {
                    if (hex != null && !hex.isEmpty()) {
                        signers.add(PQKey.fromPrivateKeyHex(hex));
                    }
                }
                if (signers.size() < bridgeConfiguration.getIssuanceM()) {
                    logger.warn("bridge.issuancePriKeyHexList holds {} signers but issuanceM requires {}; skipping",
                            signers.size(), bridgeConfiguration.getIssuanceM());
                    return false;
                }
            } else {
                String issuancePriKeyHex = bridgeConfiguration.getIssuancePriKeyHex();
                if (issuancePriKeyHex == null || issuancePriKeyHex.isEmpty()) {
                    logger.warn("bridge.issuancePriKeyHex not configured; cannot sign wrapped issuance; skipping");
                    return false;
                }
                signers.add(PQKey.fromPrivateKeyHex(issuancePriKeyHex));
            }
        } else if (bridgeProof == null || bridgeProof.length == 0) {
            logger.warn("Light-client issuance requires a verified bridgeProof; skipping");
            return false;
        }
        Block b = cacheBlockPrototypeService.getBlockPrototype(store);
        b.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);

        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(L1CrosstangleHandler.ISSUE_WRAPPED_TOKEN_DATA_CLASS);
        // The issuance declares the EXACT L0 lock it backs (chain id, outpoint,
        // amount, token, beneficiary) — the L1 consensus rule
        // (L1CrosstangleHandler.validateIssuance) requires the single mint output
        // to match this declaration 1:1, so an unbacked or oversized wrapped
        // mint can never reach the chain.
        Map<String, Object> issuanceData = new HashMap<>();
        issuanceData.put("chainId", networkParameters.getChainId());
        issuanceData.put("lockBlockHash", lockBlockHash.toString());
        issuanceData.put("lockIndex", lockIndex);
        issuanceData.put(L1CrosstangleHandler.LOCK_AMOUNT_KEY, amount.getValue().longValue());
        issuanceData.put(L1CrosstangleHandler.LOCK_TOKEN_ID_KEY, Utils.HEX.encode(amount.getTokenid()));
        issuanceData.put(L1CrosstangleHandler.LOCK_BENEFICIARY_KEY, address.toBase58());
        if (lightClientMode) {
            issuanceData.put(L1CrosstangleHandler.BRIDGE_PROOF_KEY, Utils.HEX.encode(bridgeProof));
        }
        tx.setData(Json.jsonmapper().writeValueAsBytes(issuanceData));
        tx.addOutput(amount, address);
        // The signature covers the outputs (amount + recipient), the declared
        // chain id and the L0 lock reference — tx.getHash() excludes the
        // dataSignature field, so it can be set after signing. Single-key stores
        // one SignatureBundle; M-of-N stores a length-prefixed quorum container.
        if (lightClientMode) {
            // The proof authenticates the mint; no fixed issuance key is used.
        } else if (multisig) {
            java.util.List<byte[]> sigs = new ArrayList<>();
            for (PQKey k : signers) {
                sigs.add(k.sign(tx.getHash()).serialize());
            }
            tx.setDataSignature(L1CrosstangleHandler.encodeSignatureList(sigs));
        } else {
            tx.setDataSignature(signers.get(0).sign(tx.getHash()).serialize());
        }
        // C3 (latest review): the proof bundle is hex-encoded in the tx data, so
        // check the FULL serialized transaction against the consensus cap before
        // saving. An over-size mint would be rejected by every node forever.
        if (tx.bitcoinSerialize().length > NetworkParameters.MAX_TX_BYTES) {
            logger.warn("Bridge issuance transaction is {} bytes, over the {} byte cap; deferring",
                    tx.bitcoinSerialize().length, NetworkParameters.MAX_TX_BYTES);
            return false;
        }
        b.addTransaction(tx);
        blockSaveService.saveBlockPermissive(b, store);
        return true;
    }

    /**
     * Fetches and locally verifies a self-contained L0 lock proof. The L0
     * endpoint is untrusted: the returned bundle must finalize against the
     * current L1 branch's light-client states (the exact rule L1 consensus
     * validation applies) and prove this exact lock block before it is
     * embedded in an issuance. Returns null when unavailable/invalid.
     */
    private byte[] fetchVerifiedL0Proof(java.util.List<String> l0Urls,
            Sha256Hash lockBlockHash, int txIndex, Sha256Hash expectedTxHash,
            java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> branchStates,
            java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> trustedStarts,
            long pollDeadlineNanos) {
        // C2 (2026-12-26 review): candidate starts come from the CONFIRMED
        // branch state, not node-local current/history. Validation of the mint
        // uses branchIssuanceStates, so a proof built on an orphaned local row
        // could only produce a block every node rejects.
        java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> starts =
                candidateLightClientStarts(branchStates, trustedStarts);
        if (starts.isEmpty()) {
            return null;
        }
        for (net.bigtai.bridge.lightclient.BridgeLightClientState trusted : starts) {
            if (trusted == null || trusted.getCheckpointHash() == null) {
                continue;
            }
            if (System.nanoTime() >= pollDeadlineNanos) {
                logger.debug("L0 proof poll deadline reached for {}", lockBlockHash);
                break;
            }
            try {
                Map<String, Object> request = new HashMap<>();
                request.put("fromEpoch", trusted.getEpoch());
                request.put("fromCheckpoint", trusted.getCheckpointHash().toString());
                request.put("targetEpoch", "latest");
                request.put("lockBlockHash", lockBlockHash.toString());
                request.put("txIndex", txIndex);
                // getBridgeProof answers with the dataHex binary envelope; the
                // shared client verifies each endpoint reply (the bundle must
                // finalize and prove this exact lock block) before accepting it and
                // fails over to the next endpoint otherwise.
                byte[] raw = BridgeHttp.postBinaryPerEndpoint(l0Urls,
                        ReqCmd.getBridgeProof.name(), request,
                        candidate -> {
                            try {
                                net.bigtai.bridge.lightclient.BridgeProofBundle proof =
                                        net.bigtai.bridge.lightclient.BridgeProofBundle.parse(candidate);
                                if (!"L0".equals(proof.getSourceChainId())
                                        || proof.getCheckpointEpoch() <= 0) {
                                    return false;
                                }
                                net.bigtai.bridge.lightclient.BridgeLightClientStore
                                        .verifyFinalizedFromStates(proof.getSourceChainId(),
                                                branchStates, trustedStarts,
                                                proof.getCertificates(),
                                                proof.getCheckpointEpoch(),
                                                proof.getCheckpointHash(), proof.getConfirmedRoot(),
                                                networkParameters);
                                net.bigtai.bridge.lightclient.BridgeProofBundle.VerifiedLock verified =
                                        proof.verifyBlock(networkParameters);
                                return verified != null
                                        && lockBlockHash.equals(verified.getBlockHash())
                                        && verified.getTransaction() != null
                                        && expectedTxHash.equals(verified.getTransaction().getHash());
                            } catch (Exception invalid) {
                                return false;
                            }
                        }, L0_REQUEST_TIMEOUT_MS, pollDeadlineNanos);
                if (raw != null && raw.length > 0) {
                    return raw;
                }
            } catch (Exception e) {
                logger.debug("No verified L0 bridge proof from trusted epoch {} for {}: {}",
                        trusted.getEpoch(), lockBlockHash, e.getMessage());
            }
        }
        return null;
    }

    /**
     * C2 (latest review): advances the L1 light-client state of L0 without a
     * mint. A long idle gap can otherwise grow beyond the certificate-chain
     * budget so no peg-in proof can ever be built. The L0 endpoint is untrusted:
     * the returned update is verified against the confirmed branch's trusted
     * states before a data-only CROSSTANGLE update block is saved.
     */
    public boolean postLightClientUpdate(BlockStoreInterface store) {
        if (networkParameters == null || !networkParameters.isBridgeLightClientEnabled()
                || store == null || anchorConfiguration == null) {
            return false;
        }
        java.util.List<String> l0Urls = anchorConfiguration.getEffectiveL0Urls();
        if (l0Urls == null || l0Urls.isEmpty()) {
            return false;
        }
        try {
            // C2 (2026-12-26 review): derive the trusted states from the
            // confirmed branch, never from node-local current/history. Consensus
            // validation (validateLightClientUpdate) uses branchIssuanceStates,
            // so an update built from an orphaned local state is rejected by
            // every node and would stall the very gap it is meant to close.
            java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> branchStates =
                    bridgeBranchStates(store);
            if (branchStates == null || branchStates.isEmpty()) {
                return false;
            }
            net.bigtai.bridge.lightclient.BridgeLightClientState branchLatest =
                    branchStates.get(branchStates.size() - 1);
            java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> trustedStarts =
                    net.bigtai.bridge.lightclient.BridgeLightClientStore
                            .trustedBootstraps("L0", networkParameters, store);
            long now = System.currentTimeMillis();
            if (branchLatest.getEpoch() == lastUpdateBaseEpoch
                    && branchLatest.getCheckpointHash().toString().equals(lastUpdateBaseHash)
                    && now - lastUpdateAttemptMs < 30_000L) {
                return false;
            }
            lastUpdateBaseEpoch = branchLatest.getEpoch();
            lastUpdateBaseHash = branchLatest.getCheckpointHash().toString();
            lastUpdateAttemptMs = now;
            // Candidate starts are bounded newest-first branch states inside the
            // recent-start window; an out-of-window start can never pass the
            // shared verifier, so it is not even requested.
            java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> starts =
                    candidateLightClientStarts(branchStates, trustedStarts);
            Object[] verifiedUpdate = new Object[1];
            net.bigtai.bridge.lightclient.BridgeLightClientState[] verifiedTarget =
                    new net.bigtai.bridge.lightclient.BridgeLightClientState[1];
            long pollDeadlineNanos = System.nanoTime() + BRIDGE_POLL_BUDGET_MS * 1_000_000L;
            byte[] raw = null;
            for (net.bigtai.bridge.lightclient.BridgeLightClientState start : starts) {
                if (start == null || start.getCheckpointHash() == null) {
                    continue;
                }
                if (System.nanoTime() >= pollDeadlineNanos) {
                    logger.debug("L1 light-client update poll deadline reached");
                    break;
                }
                Map<String, Object> request = new HashMap<>();
                request.put("fromEpoch", start.getEpoch());
                request.put("fromCheckpoint", start.getCheckpointHash().toString());
                request.put("targetEpoch", "latest");
                try {
                    // getBridgeUpdate answers with the dataHex binary envelope;
                    // the shared client verifies each endpoint reply advances
                    // our trusted state before accepting it and fails over
                    // otherwise.
                    raw = BridgeHttp.postBinaryPerEndpoint(l0Urls,
                            ReqCmd.getBridgeUpdate.name(), request,
                            candidate -> {
                                try {
                                    net.bigtai.bridge.lightclient.BridgeLightClientUpdate update =
                                            net.bigtai.bridge.lightclient.BridgeLightClientUpdate
                                                    .parse(candidate);
                                    if (!"L0".equals(update.getSourceChainId())) {
                                        return false;
                                    }
                                    net.bigtai.bridge.lightclient.BridgeLightClientState target =
                                            net.bigtai.bridge.lightclient.BridgeLightClientStore
                                                    .verifyFinalizedFromStates(
                                                            update.getSourceChainId(),
                                                            branchStates, trustedStarts,
                                                            update.getCertificates(),
                                                            update.getCheckpointEpoch(),
                                                            update.getCheckpointHash(),
                                                            update.getConfirmedRoot(),
                                                            networkParameters);
                                    if (target.getEpoch() <= branchLatest.getEpoch()) {
                                        return false;
                                    }
                                    verifiedUpdate[0] = update;
                                    verifiedTarget[0] = target;
                                    return true;
                                } catch (Exception invalid) {
                                    return false;
                                }
                            }, L0_REQUEST_TIMEOUT_MS, pollDeadlineNanos);
                    if (raw != null && raw.length > 0 && verifiedUpdate[0] != null) {
                        break;
                    }
                } catch (Exception unavailable) {
                    logger.debug("No L1 light-client update from trusted epoch {}: {}",
                            start.getEpoch(), unavailable.getMessage());
                }
            }
            if (raw == null || raw.length == 0 || verifiedUpdate[0] == null) {
                return false;
            }
            net.bigtai.bridge.lightclient.BridgeLightClientUpdate update =
                    (net.bigtai.bridge.lightclient.BridgeLightClientUpdate) verifiedUpdate[0];
            net.bigtai.bridge.lightclient.BridgeLightClientState target = verifiedTarget[0];
            Block b = cacheBlockPrototypeService.getBlockPrototype(store);
            b.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
            Transaction tx = new Transaction(networkParameters);
            tx.setDataClassName(L1CrosstangleHandler.BRIDGE_UPDATE_DATA_CLASS);
            tx.setData(update.toByteArray());
            b.addTransaction(tx);
            blockSaveService.saveBlockPermissive(b, store);
            logger.info("Saved L1 light-client update block {} for L0 epoch {} (state -> {})",
                    b.getHashAsString(), update.getCheckpointEpoch(), target.getEpoch());
            return true;
        } catch (Exception e) {
            logger.debug("No L1 light-client update available: {}", e.getMessage());
            return false;
        }
    }

    /**
     * C2 (2026-12-26 review): the confirmed branch's light-client states as L1
     * consensus validation derives them (branch issuance/mint proofs replayed
     * at the current confirmed beacon). Missing branch data defers.
     */
    private java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState>
            bridgeBranchStates(BlockStoreInterface store) throws Exception {
        Sha256Hash anchor = null;
        TXReward tip = store.getMaxConfirmedReward();
        if (tip != null) {
            anchor = tip.getBlockHash();
        }
        if (anchor == null) {
            throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                    "no confirmed branch anchor for bridge light-client states");
        }
        java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> states =
                net.bigtai.bridge.lightclient.BridgeLightClientStore.branchIssuanceStates(
                        "L0", anchor, networkParameters, store);
        if (states == null || states.isEmpty()) {
            throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                    "no bridge light-client branch states at " + anchor);
        }
        return states;
    }

    /**
     * C2: bounded newest-first candidate trusted starts drawn from the branch
     * states. Starts outside the shared recent-start window can never verify,
     * so they are skipped before requesting anything from the endpoint.
     */
    private java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState>
            candidateLightClientStarts(
                    java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> branchStates,
                    java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> trustedStarts) {
        java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> starts =
                new java.util.ArrayList<>();
        if ((branchStates == null || branchStates.isEmpty())
                && (trustedStarts == null || trustedStarts.isEmpty())) {
            return starts;
        }
        net.bigtai.bridge.lightclient.BridgeLightClientState latest =
                branchStates != null && !branchStates.isEmpty()
                        ? branchStates.get(branchStates.size() - 1) : null;
        long maxLag = net.bigtai.bridge.lightclient.BridgeLightClientStore
                .maxStartLagEpochs(networkParameters);
        java.util.List<net.bigtai.bridge.lightclient.BridgeLightClientState> combined =
                new java.util.ArrayList<>();
        if (trustedStarts != null) {
            combined.addAll(trustedStarts);
        }
        if (branchStates != null) {
            combined.addAll(branchStates);
        }
        combined.sort(java.util.Comparator
                .comparingLong(
                        (net.bigtai.bridge.lightclient.BridgeLightClientState s) -> s.getEpoch())
                .reversed()
                .thenComparing(s -> s.getCheckpointHash() == null ? ""
                        : s.getCheckpointHash().toString(),
                        java.util.Comparator.reverseOrder()));
        if (latest == null && !combined.isEmpty()) {
            latest = combined.get(0);
        }
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (net.bigtai.bridge.lightclient.BridgeLightClientState state : combined) {
            if (starts.size() >= MAX_LIGHT_CLIENT_START_ATTEMPTS) {
                break;
            }
            if (state == null || state.getCheckpointHash() == null) {
                continue;
            }
            // Trusted recovery bootstraps ahead of the branch's proven latest
            // stay eligible (negative difference); stale historical starts
            // outside the window are skipped.
            if (latest != null && latest.getEpoch() - state.getEpoch() > maxLag) {
                continue;
            }
            String key = state.getEpoch() + "|" + state.getCheckpointHash();
            if (seen.add(key)) {
                starts.add(state);
            }
        }
        return starts;
    }

    /**
     * The hash160 key the L0 {@code getBalances} lookup must use for the vault.
     * Multisig vaults pay a P2SH script, so the key is the hash of that script —
     * querying a member key's hash would find nothing.
     */
    byte[] vaultBalanceKeyHash160() {
        return vaultAddress(networkParameters == null ? null
                : networkParameters.getChainId()).getHash160();
    }

    private static final class BalanceCandidate {
        final UTXO utxo;
        final String endpoint;

        BalanceCandidate(UTXO utxo, String endpoint) {
            this.utxo = utxo;
            this.endpoint = endpoint;
        }
    }

    /**
     * C1 (latest review): returns a round-robin interleave of every endpoint's
     * candidates (rotating which endpoint leads each poll) rather than
     * appending a lying first endpoint's whole reply ahead of an honest
     * endpoint's lock.
     */
    private List<BalanceCandidate> interleaveBalanceCandidates(
            java.util.List<java.util.List<BalanceCandidate>> perEndpoint) {
        if (perEndpoint == null || perEndpoint.isEmpty()) {
            return new ArrayList<>();
        }
        int endpointCount = perEndpoint.size();
        int offset = Math.floorMod(balanceEndpointRotation.getAndIncrement(), endpointCount);
        int maxRows = 0;
        for (java.util.List<BalanceCandidate> rows : perEndpoint) {
            if (rows != null) {
                maxRows = Math.max(maxRows, rows.size());
            }
        }
        List<BalanceCandidate> interleaved = new ArrayList<>();
        for (int row = 0; row < maxRows; row++) {
            for (int i = 0; i < endpointCount; i++) {
                java.util.List<BalanceCandidate> rows = perEndpoint.get((offset + i) % endpointCount);
                if (rows != null && row < rows.size()) {
                    interleaved.add(rows.get(row));
                }
            }
        }
        return interleaved;
    }

    private List<BalanceCandidate> getRemoteBalances(java.util.List<String> l0Urls,
            BlockStoreInterface store, long pollDeadlineNanos) throws Exception {
        // Balance lookup is keyed on the output address' hash160, which for an
        // M-of-N vault is the P2SH hash of the redeem script — NOT the hash160 of
        // any single vault key. Using the single-key hash here silently skipped
        // every peg-in once the vault moved to multisig (no lock was ever
        // observed, so nothing was minted).
        List<String> keyStrHex = new ArrayList<>();
        keyStrHex.add(Utils.HEX.encode(vaultBalanceKeyHash160()));
        // N3: L0 endpoints are untrusted availability relays. Query every
        // endpoint and retain ALL lock candidates, including conflicting
        // reports for the same outpoint (e.g. a lying first reply with
        // confirmed=false or a wrong value). De-duplicating by outpoint with
        // putIfAbsent let a lying first endpoint shadow the honest report.
        // Each candidate still goes through the per-lock block/value/proof
        // checks below; funds cannot be forged by adding an output here, and
        // processPegInFromL0 stops after the first issued candidate per
        // outpoint.
        java.util.List<String> bases = new java.util.ArrayList<>();
        for (String base : l0Urls) {
            if (base != null && !base.isBlank() && !bases.contains(base)) {
                bases.add(base);
            }
        }
        java.util.List<java.util.List<BalanceCandidate>> endpointCandidates =
                new java.util.ArrayList<>();
        boolean anySuccess = false;
        Exception lastFailure = null;
        for (int endpointIndex = 0; endpointIndex < bases.size(); endpointIndex++) {
            String base = bases.get(endpointIndex);
            java.util.List<BalanceCandidate> endpointRows = new java.util.ArrayList<>();
            long now = System.nanoTime();
            if (now >= pollDeadlineNanos) {
                lastFailure = new IllegalStateException("balance poll deadline exceeded");
                break;
            }
            // Give each endpoint its own slice of the poll budget so a hanging
            // first endpoint cannot consume the honest endpoint's time.
            int endpointsLeft = bases.size() - endpointIndex;
            long endpointDeadlineNanos = now
                    + Math.max(1_000_000L,
                            (pollDeadlineNanos - now) / Math.max(1, endpointsLeft));
            String endpointKey = balanceCursorKey(base);
            String cursor = loadBalanceCursor(store, endpointKey);
            try {
                int processed = 0;
                int pages = 0;
                boolean endpointHadSuccess = false;
                boolean legacyRequest = false;
                byte[] legacyRequestBody = Json.jsonmapper().writeValueAsBytes(keyStrHex);
                while (processed < MAX_BALANCE_OUTPUTS_PER_ENDPOINT
                        && pages < MAX_BALANCE_PAGES_PER_ENDPOINT) {
                    if (System.nanoTime() >= endpointDeadlineNanos) {
                        break;
                    }
                    pages++;
                    java.util.Map<String, Object> pageRequest = new java.util.LinkedHashMap<>();
                    pageRequest.put("keys", keyStrHex);
                    pageRequest.put("limit", BALANCE_PAGE_LIMIT);
                    if (cursor != null && !cursor.isBlank()) {
                        String[] parts = cursor.split(":", 2);
                        if (parts.length == 2) {
                            pageRequest.put("afterTxHash", parts[0]);
                            try {
                                pageRequest.put("afterIndex", Long.parseLong(parts[1]));
                            } catch (NumberFormatException malformed) {
                                pageRequest.put("afterIndex", 0L);
                            }
                        }
                    }
                    long remainingMs = Math.max(1L,
                            (endpointDeadlineNanos - System.nanoTime()) / 1_000_000L);
                    long requestTimeoutMs = Math.min(L0_REQUEST_TIMEOUT_MS, remainingMs);
                    String balanceUrl = AnchorConfiguration.paths(java.util.List.of(base),
                            ReqCmd.getBalances.name())[0];
                    byte[] response;
                    if (legacyRequest) {
                        response = OkHttp3Util.post(balanceUrl, legacyRequestBody, requestTimeoutMs);
                    } else {
                        try {
                            response = OkHttp3Util.post(balanceUrl,
                                    Json.jsonmapper().writeValueAsBytes(pageRequest),
                                    requestTimeoutMs);
                        } catch (RuntimeException pageError) {
                            // A pre-paging L0 (0.6.125) deserializes getBalances
                            // as a JSON array and answers the new map body with
                            // errorcode 100. Fall back once to the legacy array
                            // request; its response has no hasMore metadata and
                            // is handled by the legacy branch below.
                            if (pages != 1 || !isUnsupportedPagedBalanceError(pageError)) {
                                throw pageError;
                            }
                            legacyRequest = true;
                            response = OkHttp3Util.post(balanceUrl, legacyRequestBody,
                                    requestTimeoutMs);
                        }
                    }
                    GetBalancesResponse r = jsonmapper.readValue(response,
                            GetBalancesResponse.class);
                    endpointHadSuccess = true;
                    anySuccess = true;
                    if (r == null || r.getOutputs() == null) {
                        clearBalanceCursor(store, endpointKey);
                        break;
                    }
                    java.util.List<UTXO> page = new java.util.ArrayList<>(r.getOutputs());
                    if (r.getHasMore() == null) {
                        // Legacy endpoint: it returned the full list and no
                        // cursor metadata. Sort deterministically and resume
                        // from our own cursor within the bounded work window.
                        page.sort(java.util.Comparator
                                .comparing((UTXO u) -> u.getTxHash() == null ? ""
                                        : u.getTxHash().toString())
                                .thenComparingLong(UTXO::getIndex));
                        String cursorHash = null;
                        long cursorIndex = -1L;
                        if (cursor != null) {
                            int sep = cursor.lastIndexOf(':');
                            if (sep > 0) {
                                cursorHash = cursor.substring(0, sep);
                                try {
                                    cursorIndex = Long.parseLong(cursor.substring(sep + 1));
                                } catch (NumberFormatException malformed) {
                                    cursorHash = null;
                                }
                            }
                        }
                        boolean reachedEnd = true;
                        String lastKey = cursor;
                        for (UTXO utxo : page) {
                            if (utxo == null || utxo.getTxHash() == null) {
                                continue;
                            }
                            if (cursorHash != null) {
                                int cmp = utxo.getTxHash().toString().compareTo(cursorHash);
                                if (cmp < 0 || (cmp == 0 && utxo.getIndex() <= cursorIndex)) {
                                    continue;
                                }
                            }
                            String rowKey = utxo.getTxHash() + ":" + utxo.getIndex();
                            if (processed >= MAX_BALANCE_OUTPUTS_PER_ENDPOINT) {
                                reachedEnd = false;
                                break;
                            }
                            processed++;
                            lastKey = rowKey;
                            if (utxo.getValue() != null
                                    && utxo.getValue().getValue().signum() > 0) {
                                endpointRows.add(new BalanceCandidate(utxo, base));
                            }
                        }
                        if (reachedEnd) {
                            clearBalanceCursor(store, endpointKey);
                        } else if (lastKey != null) {
                            saveBalanceCursor(store, endpointKey, lastKey);
                            cursor = lastKey;
                        }
                        break;
                    }
                    if (page.isEmpty()) {
                        // An empty page cannot make progress even if the endpoint
                        // claims hasMore with a cursor. Stop before the page cap
                        // could spin on repeated/backward cursors.
                        clearBalanceCursor(store, endpointKey);
                        break;
                    }
                    for (UTXO utxo : page) {
                        processed++;
                        if (utxo == null || utxo.getValue() == null
                                || utxo.getValue().getValue().signum() <= 0) {
                            continue;
                        }
                        endpointRows.add(new BalanceCandidate(utxo, base));
                    }
                    String nextCursor = r.getNextTxHash() != null && r.getNextIndex() != null
                            ? r.getNextTxHash() + ":" + r.getNextIndex()
                            : null;
                    if (Boolean.TRUE.equals(r.getHasMore()) && nextCursor != null
                            && cursorStrictlyAdvances(cursor, nextCursor)) {
                        cursor = nextCursor;
                        saveBalanceCursor(store, endpointKey, cursor);
                        if (processed >= MAX_BALANCE_OUTPUTS_PER_ENDPOINT) {
                            logger.debug("L0 balance scan from {} paused at {} outputs; resumes next poll",
                                    base, processed);
                            break;
                        }
                    } else {
                        if (Boolean.TRUE.equals(r.getHasMore())) {
                            logger.debug("L0 balance scan from {} returned a non-advancing cursor "
                                    + "({}); stopping this poll", base, nextCursor);
                        }
                        clearBalanceCursor(store, endpointKey);
                        cursor = null;
                        break;
                    }
                }
                if (!endpointHadSuccess) {
                    lastFailure = new IllegalStateException(
                            "no balance page read from " + base);
                }
            } catch (Exception e) {
                lastFailure = e;
                logger.debug("L0 balance fetch failed from {}: {}", base, e.getMessage());
            }
            endpointCandidates.add(endpointRows);
        }
        if (!anySuccess && lastFailure != null) {
            throw lastFailure;
        }
        return interleaveBalanceCandidates(endpointCandidates);
    }

    /** A legacy L0 rejects the paged getBalances object before its handler runs. */
    private static boolean isUnsupportedPagedBalanceError(Throwable error) {
        if (error instanceof net.bigtai.exception.ServerErrorException server) {
            int code = server.getCode();
            return code == 100 || code == 400 || code == 404 || code == 405 || code == 415;
        }
        return false;
    }

    /** True only when {@code next} is a well-formed cursor strictly after {@code current}. */
    private static boolean cursorStrictlyAdvances(String current, String next) {
        if (next == null || next.isBlank()) {
            return false;
        }
        if (current == null || current.isBlank()) {
            return true;
        }
        String[] cur = current.split(":", 2);
        String[] nxt = next.split(":", 2);
        if (cur.length != 2 || nxt.length != 2) {
            return !next.equals(current);
        }
        long curIndex;
        long nextIndex;
        try {
            curIndex = Long.parseLong(cur[1]);
            nextIndex = Long.parseLong(nxt[1]);
        } catch (NumberFormatException malformed) {
            return !next.equals(current);
        }
        int cmp = nxt[0].compareTo(cur[0]);
        return cmp > 0 || (cmp == 0 && nextIndex > curIndex);
    }

    private String balanceCursorKey(String base) {
        String chainId = networkParameters == null ? "" : networkParameters.getChainId();
        return chainId + "|" + Sha256Hash.of(base.trim().replaceAll("/+$", "")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    private static String loadBalanceCursor(BlockStoreInterface store, String key) {
        if (store == null || key == null || key.isEmpty()) {
            return null;
        }
        try {
            byte[] raw = store.getPosState(BALANCE_CURSOR_SERVICE, key);
            if (raw == null || raw.length == 0) {
                return null;
            }
            String value = new String(raw, java.nio.charset.StandardCharsets.UTF_8).trim();
            return value.isEmpty() ? null : value;
        } catch (Exception unreadable) {
            return null;
        }
    }

    private static void saveBalanceCursor(BlockStoreInterface store, String key, String value) {
        if (store == null || key == null || key.isEmpty() || value == null) {
            return;
        }
        try {
            store.savePosState(BALANCE_CURSOR_SERVICE, key,
                    value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception unwritable) {
            // A lost cursor only means the next poll rescans from the start;
            // the bounded work window still protects the node.
        }
    }

    private static void clearBalanceCursor(BlockStoreInterface store, String key) {
        if (store == null || key == null || key.isEmpty()) {
            return;
        }
        try {
            store.deletePosState(BALANCE_CURSOR_SERVICE, key);
        } catch (Exception ignore) {
            // best effort
        }
    }

    /**
     * Fetches a block by hash and verifies that the returned block actually
     * hashes to the requested value — the block hash is a commitment to its
     * content, so a MITM/compromised L0 endpoint cannot substitute a different
     * block for the requested one.
     */
    private Block getRemoteBlock(java.util.List<String> l0Urls, String blockHashHex,
            long pollDeadlineNanos) throws Exception {
        java.util.HashMap<String, Object> params = new java.util.HashMap<>();
        params.put("hashHex", blockHashHex);
        String requestBody = Json.jsonmapper().writeValueAsString(params);
        Exception lastFailure = null;
        // N3: verify each endpoint's block independently. Asking the shared
        // failover helper for one reply stopped at the first syntactically
        // valid response even when it was a wrong block or missing dataHex,
        // aborting the lock on that poll instead of asking the honest endpoint.
        for (String base : l0Urls) {
            if (base == null || base.isBlank()) {
                continue;
            }
            long remainingMs = (pollDeadlineNanos - System.nanoTime()) / 1_000_000L;
            if (remainingMs <= 0) {
                lastFailure = new BlockStoreException(
                        "L0 block poll deadline exceeded for " + blockHashHex);
                break;
            }
            try {
                String url = AnchorConfiguration.paths(java.util.List.of(base),
                        ReqCmd.getBlockByHash.name())[0];
                byte[] data = OkHttp3Util.postAndGetBlock(url, requestBody,
                        Math.min(L0_REQUEST_TIMEOUT_MS, remainingMs));
                if (data == null || data.length == 0) {
                    throw new BlockStoreException(
                            "L0 endpoint " + base + " returned no block data for " + blockHashHex);
                }
                Block block = networkParameters.getDefaultSerializer().makeBlock(data);
                if (block == null || block.getHash() == null
                        || !block.getHashAsString().equalsIgnoreCase(blockHashHex)) {
                    throw new BlockStoreException(
                            "L0 endpoint " + base + " returned a block whose hash does not match "
                                    + blockHashHex);
                }
                return block;
            } catch (Exception e) {
                lastFailure = e;
                logger.debug("L0 block fetch failed from {} for {}: {}",
                        base, blockHashHex, e.getMessage());
            }
        }
        if (lastFailure != null) {
            throw lastFailure;
        }
        throw new BlockStoreException("Cannot fetch L0 block " + blockHashHex + ": no endpoints");
    }

    /**
     * L0's Casper-finalized chain length as advertised by {@code getChainNumber},
     * or -1 when unavailable. This is the same peer-trusted signal the L1 uses
     * for cold-start finality adoption, so the issuance gate below is consistent
     * with the rest of the L1's view of L0.
     */
    private long getRemoteFinalizedChainLength(java.util.List<String> l0Urls,
            long pollDeadlineNanos) throws Exception {
        byte[] response = postBoundedStringPerEndpoint(l0Urls, ReqCmd.getChainNumber.name(),
                Json.jsonmapper().writeValueAsString(new java.util.HashMap<String, String>()),
                L0_REQUEST_TIMEOUT_MS, pollDeadlineNanos);
        GetTXRewardResponse r = jsonmapper.readValue(response, GetTXRewardResponse.class);
        return r != null && r.getFinalizedChainLength() != null ? r.getFinalizedChainLength() : -1L;
    }

    /** One bounded request per L0 endpoint; first successful reply wins. */
    private static byte[] postBoundedStringPerEndpoint(java.util.List<String> l0Urls, String req,
            String body, long timeoutMs, long pollDeadlineNanos) throws Exception {
        Exception lastFailure = null;
        for (String base : l0Urls) {
            if (base == null || base.isBlank()) {
                continue;
            }
            long remainingMs = (pollDeadlineNanos - System.nanoTime()) / 1_000_000L;
            if (remainingMs <= 0) {
                throw new BlockStoreException("L0 poll deadline exceeded for " + req);
            }
            try {
                String normalized = base.trim().replaceAll("/+$", "");
                String url = AnchorConfiguration.paths(java.util.List.of(normalized), req)[0];
                return OkHttp3Util.postString(url, body,
                        Math.min(timeoutMs, remainingMs));
            } catch (Exception e) {
                lastFailure = e;
            }
        }
        if (lastFailure != null) {
            throw lastFailure;
        }
        throw new BlockStoreException("no L0 endpoint available for " + req);
    }

    /** The L0 confirmed chainlength of the given block hash, or -1 when unknown. */
    private long getRemoteBlockChainLength(java.util.List<String> l0Urls, String blockHashHex,
            long pollDeadlineNanos) throws Exception {
        java.util.HashMap<String, Object> params = new java.util.HashMap<>();
        params.put("blockhashs", java.util.List.of(blockHashHex));
        byte[] response = postBoundedStringPerEndpoint(l0Urls,
                ReqCmd.searchBlockByBlockHashs.name(),
                Json.jsonmapper().writeValueAsString(params), L0_REQUEST_TIMEOUT_MS,
                pollDeadlineNanos);
        GetBlockEvaluationsResponse r = jsonmapper.readValue(response, GetBlockEvaluationsResponse.class);
        if (r != null && r.getEvaluations() != null) {
            for (net.bigtai.core.BlockEvaluationDisplay e : r.getEvaluations()) {
                if (e != null && blockHashHex.equalsIgnoreCase(
                        e.getBlockHash() != null ? e.getBlockHash().toString() : "")) {
                    return e.getChainlength();
                }
            }
        }
        return -1L;
    }

    /**
     * True when the L0 lock block is at/below L0's finalized checkpoint (Casper
     * FFG). Fails closed: any error or missing finality returns false, so a mint
     * is deferred until finality is actually observable.
     */
    private boolean isLockFinalizedOnL0(java.util.List<String> l0Urls, String blockHashHex,
            long pollDeadlineNanos) {
        try {
            long finalizedLength = getRemoteFinalizedChainLength(l0Urls, pollDeadlineNanos);
            if (finalizedLength <= 0) {
                return false;
            }
            long lockLength = getRemoteBlockChainLength(l0Urls, blockHashHex,
                    pollDeadlineNanos);
            return lockLength > 0 && lockLength <= finalizedLength;
        } catch (Exception e) {
            logger.warn("L0 finality check for lock {} failed: {}", blockHashHex, e.getMessage());
            return false;
        }
    }
}
