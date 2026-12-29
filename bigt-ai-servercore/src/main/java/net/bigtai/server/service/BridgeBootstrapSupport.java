package net.bigtai.server.service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import net.bigtai.core.Block;
import net.bigtai.core.BridgeValidatorSetCommitment;
import net.bigtai.core.GenesisValidators;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.StakeWeights;
import net.bigtai.core.TXReward;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * Produces the bridge bootstrap specification for this chain in the wire format
 * {@code epoch:checkpointHashHex:validatorSetHex}. Deployment tooling can
 * collect it from each chain and configure every destination node with the
 * source chain's value via {@code BRIDGE_BOOTSTRAP_STATES}.
 *
 * <p>C4 (2026-12-26 review): the validator set is derived from the SAME
 * store-backed genesis active set consensus uses (merge by pubkey, drop
 * zero-weight entries, cap at {@link BridgeValidatorSetCommitment#MAX_VALIDATORS})
 * whenever a store is available. The configuration-only overload is kept for
 * offline tools and applies the same cap to its records.</p>
 *
 * <p>C5 (2026-12-26 review): a long-idle light client (or a freshly cut L1)
 * can no longer start from epoch 0 once the validator withdrawal delay has
 * passed. {@link #checkpointSpec} derives a recovery bootstrap at an existing
 * checkpoint in the same format; receivers interpret the bootstrap's
 * confirmed-block root as {@link Sha256Hash#ZERO_HASH} and a proof starting at
 * that checkpoint must finalize a LATER epoch, never the bootstrap epoch.</p>
 */
public final class BridgeBootstrapSupport {

    private BridgeBootstrapSupport() {
    }

    /** Genesis-fixed bootstrap derived from the process configuration only. */
    public static String currentChainSpec(NetworkParameters params) {
        return currentChainSpec(params, null);
    }

    /**
     * Genesis-fixed bootstrap ({@code 0:<genesisHash>:<validatorSetHex>}).
     *
     * @param store when non-null, the genesis validator set is read from the
     *              chain's own ancestry exactly as consensus derives it; when
     *              the store has no genesis active set yet the configured seed
     *              list is used (the same records a fresh store is seeded with)
     */
    public static String currentChainSpec(NetworkParameters params, BlockStoreInterface store) {
        if (params == null) {
            throw new IllegalArgumentException("network parameters are required");
        }
        Sha256Hash genesis = genesisCheckpoint(params, store);
        List<BridgeValidatorSetCommitment.Entry> entries = null;
        if (store != null) {
            try {
                entries = storeGenesisEntries(store, genesis);
            } catch (Exception e) {
                throw new IllegalStateException(
                        "cannot derive bridge bootstrap active set from the store", e);
            }
        }
        if (entries == null || entries.isEmpty()) {
            entries = configuredGenesisEntries();
        }
        if (entries == null || entries.isEmpty()) {
            throw new IllegalStateException(
                    "GENESIS_VALIDATORS has no positive-weight validator");
        }
        return "0:" + genesis.toString() + ":"
                + Utils.HEX.encode(BridgeValidatorSetCommitment.encode(entries));
    }

    /**
     * C5: recovery bootstrap at an existing checkpoint ({@code epoch > 0}),
     * encoded in the existing {@code epoch:checkpointHash:validatorSetHex}
     * format. Epoch 0 delegates to {@link #currentChainSpec} so the genesis
     * output is byte-identical.
     */
    public static String checkpointSpec(NetworkParameters params, BlockStoreInterface store,
            long epoch) throws Exception {
        if (params == null) {
            throw new IllegalArgumentException("network parameters are required");
        }
        if (epoch < 0) {
            throw new IllegalArgumentException("checkpoint epoch must be >= 0");
        }
        if (epoch == 0) {
            return currentChainSpec(params, store);
        }
        if (store == null) {
            throw new IllegalStateException(
                    "a chain store is required to derive a checkpoint bridge bootstrap");
        }
        PrunedHistoryContract.requireEpochReadable(store, "bridge", epoch,
                params.getSlotsPerEpoch());
        // C5 (latest review): an operator-supplied epoch must be FINALIZED on the
        // confirmed ancestry, never merely confirmed. Otherwise a recovery
        // bootstrap could pin an unfinalized, reorgable checkpoint as an L1
        // trust anchor.
        long latestFinalized = latestFinalizedEpoch(params, store);
        if (latestFinalized < 0 || epoch > latestFinalized) {
            throw new IllegalStateException(
                    "bridge checkpoint epoch " + epoch + " is not finalized (latest finalized "
                            + "epoch " + latestFinalized + ")");
        }
        long slotsPerEpoch = params.getSlotsPerEpoch();
        long chainlength = BridgeLightClientCommitments.checkpointChainlength(epoch,
                slotsPerEpoch);
        if (chainlength <= 0) {
            throw new IllegalStateException("invalid bridge checkpoint epoch " + epoch);
        }
        TXReward reward = store.getRewardConfirmedAtHeight(chainlength);
        Sha256Hash checkpoint = reward == null ? null : reward.getBlockHash();
        if (checkpoint == null) {
            throw new IllegalStateException(
                    "bridge checkpoint is unavailable at epoch " + epoch);
        }
        Block boundary = store.get(checkpoint);
        if (boundary == null || boundary.getTransactions() == null
                || boundary.getTransactions().isEmpty()
                || boundary.getTransactions().get(0) == null
                || boundary.getTransactions().get(0).getData() == null) {
            throw new IllegalStateException(
                    "bridge checkpoint boundary is unavailable at epoch " + epoch);
        }
        RewardInfo rewardInfo = new RewardInfo()
                .parseChecked(boundary.getTransactions().get(0).getData());
        if (rewardInfo == null || rewardInfo.getPrevRewardHash() == null
                || rewardInfo.getChainlength() != chainlength) {
            throw new IllegalStateException(
                    "bridge checkpoint header is unreadable at epoch " + epoch);
        }
        List<StakeRecord> active = BridgeLightClientCommitments.activeValidatorsForBoundary(
                store, epoch, rewardInfo.getPrevRewardHash(), chainlength);
        if (active == null || active.isEmpty()) {
            throw new IllegalStateException(
                    "bridge checkpoint validator set is unavailable at epoch " + epoch);
        }
        List<BridgeValidatorSetCommitment.Entry> entries =
                BridgeValidatorSetCommitment.fromStakeRecords(active);
        if (entries.isEmpty()) {
            throw new IllegalStateException(
                    "bridge checkpoint validator set is empty at epoch " + epoch);
        }
        // Same commitment check BridgeProofService.validatorSetAtCheckpoint
        // applies: a checkpoint whose committed validator-set hash disagrees
        // with its ancestry-derived set is not a usable trust anchor.
        if (rewardInfo.getValidatorSetHash() != null
                && !BridgeValidatorSetCommitment.hash(entries)
                        .equals(rewardInfo.getValidatorSetHash())) {
            throw new IllegalStateException(
                    "bridge checkpoint validator set does not match its committed hash at epoch "
                            + epoch);
        }
        return epoch + ":" + checkpoint.toString() + ":"
                + Utils.HEX.encode(BridgeValidatorSetCommitment.encode(entries));
    }

    /**
     * C5: highest epoch finalized on the current confirmed ancestry, or
     * {@code -1} when this chain has not finalized an epoch yet.
     */
    public static long latestFinalizedEpoch(NetworkParameters params,
            BlockStoreInterface store) throws Exception {
        if (params == null || store == null) {
            return -1L;
        }
        TXReward tip = store.getMaxConfirmedReward();
        if (tip == null || tip.getBlockHash() == null || tip.getChainLength() < 0) {
            return -1L;
        }
        CasperService.ChainFinalityAnchor anchor = CasperService.finalizedAnchorOnAncestry(
                tip.getBlockHash(), tip.getChainLength(), store, params.getSlotsPerEpoch());
        return anchor == null ? -1L : anchor.epoch();
    }

    /**
     * C5: request handling for the {@code getBridgeBootstrapState} endpoint.
     *
     * <ul>
     *   <li>empty body or {@code {}} &rarr; epoch-0 genesis bootstrap (unchanged)</li>
     *   <li>{@code {"epoch":N}} &rarr; bootstrap at checkpoint epoch N</li>
     *   <li>{@code {"latestFinalized":true}} &rarr; bootstrap at the highest
     *       finalized checkpoint epoch</li>
     *   <li>{@code {"sourceChainId":"<id>","retained":true}} &rarr; every
     *       bootstrap checkpoint this node retains for that source chain,
     *       pipe-separated oldest first</li>
     * </ul>
     */
    public static String specForRequest(NetworkParameters params, BlockStoreInterface store,
            byte[] body) throws Exception {
        Map<String, Object> request = parseRequest(body);
        Long epoch = null;
        if (request != null && request.get("epoch") != null) {
            Object raw = request.get("epoch");
            if (raw instanceof Number number) {
                epoch = number.longValue();
            } else {
                try {
                    epoch = Long.parseLong(raw.toString().trim());
                } catch (NumberFormatException invalid) {
                    throw new IllegalArgumentException(
                            "invalid bridge bootstrap epoch: " + raw, invalid);
                }
            }
        }
        boolean latestFinalized = request != null && truthy(request.get("latestFinalized"));
        boolean retained = request != null && truthy(request.get("retained"));
        if (epoch != null && latestFinalized) {
            throw new IllegalArgumentException(
                    "specify either epoch or latestFinalized for getBridgeBootstrapState, not both");
        }
        if (retained) {
            if (epoch != null || latestFinalized) {
                throw new IllegalArgumentException(
                        "retained bootstrap listing cannot be combined with epoch or latestFinalized");
            }
            String sourceChainId = request == null || request.get("sourceChainId") == null
                    ? null : request.get("sourceChainId").toString().trim();
            if (sourceChainId == null || sourceChainId.isEmpty()) {
                throw new IllegalArgumentException(
                        "sourceChainId is required for a retained bridge bootstrap listing");
            }
            if (store == null) {
                throw new IllegalStateException(
                        "a chain store is required to list retained bridge bootstraps");
            }
            return BridgeRetainedBootstrapProviderRegistry.retainedSpecs(params, store,
                    sourceChainId);
        }
        if (latestFinalized) {
            long latest = latestFinalizedEpoch(params, store);
            if (latest <= 0) {
                throw new IllegalStateException(
                        "no finalized checkpoint epoch is available for a bridge recovery bootstrap");
            }
            return checkpointSpec(params, store, latest);
        }
        if (epoch != null) {
            return checkpointSpec(params, store, epoch);
        }
        return currentChainSpec(params, store);
    }

    /**
     * C4: genesis active set from the chain store, derived by the same helper
     * consensus and {@code BridgeProofService.buildBootstrapSpec} use. Returns
     * null when the store has no genesis active set yet.
     */
    private static List<BridgeValidatorSetCommitment.Entry> storeGenesisEntries(
            BlockStoreInterface store, Sha256Hash genesis) throws Exception {
        List<StakeRecord> active = store.getActiveStakeDepositsOnAncestryAtPosition(0,
                genesis, 0L);
        if (active == null || active.isEmpty()) {
            active = store.getActiveStakeDepositsOnAncestryAtPosition(0, genesis, -1L);
        }
        if (active == null || active.isEmpty()) {
            return null;
        }
        return BridgeValidatorSetCommitment.fromStakeRecords(active);
    }

    /**
     * C4: configuration-only fallback for tools. Builds the same seed records a
     * fresh chain writes ({@code activatedEpoch = 0}) and applies the shared
     * {@link StakeWeights#capActiveValidators} cap before committing, so more
     * than 64 configured genesis validators produce the same capped snapshot as
     * the running consensus.
     */
    private static List<BridgeValidatorSetCommitment.Entry> configuredGenesisEntries() {
        List<GenesisValidators.Entry> configured = GenesisValidators.configured();
        if (configured == null || configured.isEmpty()) {
            throw new IllegalStateException(
                    "GENESIS_VALIDATORS is not configured; cannot derive bridge bootstrap");
        }
        List<StakeRecord> seeds = new ArrayList<>();
        for (GenesisValidators.Entry entry : configured) {
            if (entry == null || entry.pubkey == null || entry.pubkey.length == 0
                    || entry.amount == null || entry.amount.signum() <= 0) {
                continue;
            }
            StakeRecord seed = new StakeRecord(entry.pubkey, entry.amount, new byte[0]);
            seed.setActivatedEpoch(0L);
            seeds.add(seed);
        }
        List<StakeRecord> capped = StakeWeights.capActiveValidators(seeds);
        return BridgeValidatorSetCommitment.fromStakeRecords(capped);
    }

    private static Sha256Hash genesisCheckpoint(NetworkParameters params,
            BlockStoreInterface store) {
        if (store != null) {
            try {
                Sha256Hash genesis = BridgeLightClientCommitments.genesisCheckpointHash(store,
                        params);
                if (genesis != null) {
                    return genesis;
                }
            } catch (Exception e) {
                throw new IllegalStateException(
                        "cannot derive bridge genesis checkpoint from the store", e);
            }
        }
        return UtilGeneseBlock.createGenesis(params).getHash();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseRequest(byte[] body) throws Exception {
        if (body == null || body.length == 0) {
            return null;
        }
        String raw = new String(body, StandardCharsets.UTF_8).trim();
        if (raw.isEmpty()) {
            return null;
        }
        Object parsed = Json.jsonmapper().readValue(raw, Object.class);
        if (parsed == null) {
            return null;
        }
        if (!(parsed instanceof Map<?, ?>)) {
            throw new IllegalArgumentException(
                    "getBridgeBootstrapState request must be a JSON object");
        }
        return (Map<String, Object>) parsed;
    }

    private static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean bool) {
            return bool;
        }
        String text = value.toString().trim();
        return "1".equals(text) || Boolean.parseBoolean(text);
    }
}
