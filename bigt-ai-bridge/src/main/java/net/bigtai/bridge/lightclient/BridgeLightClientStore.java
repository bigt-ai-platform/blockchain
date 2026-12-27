package net.bigtai.bridge.lightclient;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.BridgeLightClientCommitments;
import net.bigtai.store.BlockStoreInterface;

/**
 * Durable bridge light-client state stored in the chain's own {@code pos_state}
 * table. Verification is deterministic from this state plus self-contained
 * certificates; applying an anchor and rolling it back on reorg are atomic
 * with the block confirmation record.
 *
 * <p>C1 (2026-12-25 review): one shared verifier for mint, update, anchor and
 * confirmation ({@link #verifyFinalizedFromStates}). Every certificate chain
 * must start from a branch-state checkpoint within the validator withdrawal
 * window of the target and must never produce a checkpoint conflicting with one
 * already proven on the branch.</p>
 */
public final class BridgeLightClientStore {

    public static final String SERVICE = "bridge_light_client";
    private static final int FORMAT_VERSION = 1;
    private static final int JOURNAL_FORMAT_VERSION = 2;
    private static final int SNAPSHOT_FORMAT_VERSION = 1;
    private static final int SNAPSHOT_RECORD_VERSION = 3;
    /**
     * F4: a state-changing snapshot chain is collapsed into a full snapshot
     * after this many links, so loading a branch reads a fixed number of rows
     * regardless of chain length. Snapshots also link directly to the last
     * state-changing beacon, skipping empty beacons.
     */
    private static final int SNAPSHOT_FULL_INTERVAL = 64;
    private static final int SNAPSHOT_CACHE_MAX = 512;
    private static final int MAX_STATE_BYTES = 1 << 20;
    private static final int MAX_SNAPSHOT_STATES = 65536;
    private static final int MAX_SNAPSHOT_SETS = 4096;
    private static final int MAX_SNAPSHOT_BYTES = 64 * 1024 * 1024;
    /** R3: bounded recent-trusted-state fallback exposed to proof builders. */
    public static final int MAX_RECENT_TRUSTED_STATES = 8;

    /** Bounded cache keyed by source chain, kind and block hash. */
    private static final Map<String, List<BridgeLightClientState>> SNAPSHOT_CACHE =
            java.util.Collections.synchronizedMap(
                    new java.util.LinkedHashMap<String, List<BridgeLightClientState>>(
                            128, 0.75f, true) {
                        @Override
                        protected boolean removeEldestEntry(
                                Map.Entry<String, List<BridgeLightClientState>> eldest) {
                            return size() > SNAPSHOT_CACHE_MAX;
                        }
                    });

    static {
        // Register the beacon snapshot hook when the light-client store is
        // used directly (tests, shells) as well as through Spring startup.
        net.bigtai.server.service.base.handler.BridgeBeaconSnapshotHookRegistry.register(
                new net.bigtai.bridge.BridgeBeaconSnapshotRecorder());
        net.bigtai.server.service.BridgeRetainedBootstrapProviderRegistry.register(
                new net.bigtai.bridge.BridgeBootstrapListProvider());
    }

    private BridgeLightClientStore() {
        throw new AssertionError("no instances");
    }

    public static String currentKey(String chainId) {
        return "current:" + chainId;
    }

    public static String historyKey(String chainId, long epoch, Sha256Hash checkpointHash) {
        return "history:" + chainId + ":" + epoch + ":"
                + (checkpointHash == null ? "" : checkpointHash.toString());
    }

    public static String appliedKey(String sourceChainId, Sha256Hash anchorBlockHash) {
        return "applied:" + sourceChainId + ":"
                + (anchorBlockHash == null ? "" : anchorBlockHash.toString());
    }

    private static final String BOOTSTRAP_HISTORY_PREFIX = "bootstrap_history:";

    /**
     * Decode the active bootstrap state for a source chain (the highest-epoch
     * configured segment after a recovery advance), or null. Use
     * {@link #genesisBootstrap} where the epoch-0 genesis set is specifically
     * required.
     */
    public static BridgeLightClientState bootstrap(NetworkParameters params, String sourceChainId)
            throws BridgeLightClientException {
        List<BridgeLightClientState> configured = configuredBootstraps(params, sourceChainId);
        return configured.isEmpty() ? null : configured.get(configured.size() - 1);
    }

    /**
     * The configured epoch-0 genesis bootstrap for a source chain, or null.
     * Unlike {@link #bootstrap} this always selects the genesis segment, never
     * a later recovery checkpoint.
     */
    public static BridgeLightClientState genesisBootstrap(NetworkParameters params,
            String sourceChainId) throws BridgeLightClientException {
        for (BridgeLightClientState state : configuredBootstraps(params, sourceChainId)) {
            if (state.getEpoch() == 0L) {
                return state;
            }
        }
        return null;
    }

    /**
     * Decode every configured bootstrap for a source chain, ascending by epoch.
     * A single {@code epoch:hash:set} specification is the legacy format; a
     * recovery advance may also list the retained historical bootstrap(s)
     * alongside the new checkpoint separated by {@code |} (for example
     * {@code 0:<genesis>:<oldsets>|5:<checkpoint>:<newset>}). Every node must
     * carry the identical value because it is part of the consensus digest.
     */
    public static List<BridgeLightClientState> configuredBootstraps(NetworkParameters params,
            String sourceChainId) throws BridgeLightClientException {
        List<BridgeLightClientState> states = new ArrayList<>();
        if (params == null || sourceChainId == null) {
            return states;
        }
        String spec = params.getBridgeBootstrapState(sourceChainId);
        if (spec == null || spec.trim().isEmpty()) {
            return states;
        }
        for (String segment : spec.trim().split("\\|")) {
            String trimmed = segment.trim();
            if (trimmed.isEmpty()) {
                throw new BridgeLightClientException(
                        "malformed bridge bootstrap state for " + sourceChainId);
            }
            states.add(parseBootstrapState(trimmed, sourceChainId));
        }
        return normalizeBootstraps(states, sourceChainId);
    }

    private static BridgeLightClientState parseBootstrapState(String spec, String sourceChainId)
            throws BridgeLightClientException {
        String[] fields = spec.split(":", 3);
        if (fields.length != 3) {
            throw new BridgeLightClientException(
                    "malformed bridge bootstrap state for " + sourceChainId);
        }
        try {
            long epoch = Long.parseLong(fields[0].trim());
            byte[] hashBytes = Utils.HEX.decode(fields[1].trim());
            byte[] setBytes = Utils.HEX.decode(fields[2].trim());
            if (epoch < 0 || hashBytes.length != Sha256Hash.LENGTH) {
                throw new IllegalArgumentException("invalid bootstrap epoch/hash");
            }
            ValidatorSetSnapshot set = ValidatorSetSnapshot.parse(setBytes);
            return new BridgeLightClientState(sourceChainId, epoch,
                    Sha256Hash.wrap(hashBytes), Sha256Hash.ZERO_HASH, set);
        } catch (Exception e) {
            throw new BridgeLightClientException(
                    "cannot decode bridge bootstrap state for " + sourceChainId, e);
        }
    }

    /**
     * All trusted bootstrap checkpoints for a source chain: every configured
     * bootstrap plus the persisted marker and any superseded bootstrap kept
     * when a recovery advance replaced it. Ascending by epoch. Retaining the
     * pre-recovery bootstrap is what lets an existing store keep replaying
     * historical anchors/issuances after its active trust anchor advanced.
     */
    public static List<BridgeLightClientState> trustedBootstraps(String sourceChainId,
            NetworkParameters params, BlockStoreInterface store)
            throws BridgeLightClientException {
        List<BridgeLightClientState> all = new ArrayList<>(
                configuredBootstraps(params, sourceChainId));
        if (store != null) {
            try {
                byte[] marker = store.getPosState(SERVICE, bootstrapKey(sourceChainId));
                if (marker != null && marker.length > 0) {
                    try {
                        addStoredBootstrap(all, decode(marker), sourceChainId);
                    } catch (Exception ignoredMalformedMarker) {
                        // startup preflight rejects malformed markers
                    }
                }
                byte[] historyRaw = store.getPosState(SERVICE,
                        bootstrapHistoryKey(sourceChainId));
                if (historyRaw != null && historyRaw.length > 0) {
                    try {
                        for (BridgeLightClientState state : decodeStateList(historyRaw)) {
                            addStoredBootstrap(all, state, sourceChainId);
                        }
                    } catch (Exception ignoredMalformedHistory) {
                        // malformed history is a cache defect, not a verdict
                    }
                }
            } catch (BlockStoreException e) {
                throw new BridgeLightClientException(
                        "cannot read bridge bootstrap history for " + sourceChainId, e);
            }
        }
        return normalizeBootstraps(all, sourceChainId);
    }

    private static void addStoredBootstrap(List<BridgeLightClientState> all,
            BridgeLightClientState state, String sourceChainId) {
        if (state != null && sourceChainId.equals(state.getChainId())) {
            all.add(state);
        }
    }

    private static List<BridgeLightClientState> normalizeBootstraps(
            List<BridgeLightClientState> states, String sourceChainId)
            throws BridgeLightClientException {
        List<BridgeLightClientState> sorted = new ArrayList<>();
        if (states != null) {
            for (BridgeLightClientState state : states) {
                if (state != null && sourceChainId.equals(state.getChainId())) {
                    sorted.add(state);
                }
            }
        }
        sorted.sort(java.util.Comparator
                .comparingLong(BridgeLightClientState::getEpoch)
                .thenComparing(s -> s.getCheckpointHash() == null ? ""
                        : s.getCheckpointHash().toString()));
        List<BridgeLightClientState> out = new ArrayList<>();
        for (BridgeLightClientState state : sorted) {
            BridgeLightClientState previous = null;
            for (BridgeLightClientState existing : out) {
                if (existing.getEpoch() == state.getEpoch()) {
                    previous = existing;
                    break;
                }
            }
            if (previous != null) {
                if (!sameBootstrap(previous, state)) {
                    throw new BridgeLightClientException(
                            "conflicting bridge bootstrap checkpoints at epoch "
                                    + state.getEpoch() + " for " + sourceChainId);
                }
                continue;
            }
            out.add(state);
        }
        return out;
    }

    /**
     * Latest review finding 2: operator-facing pipe-separated bootstrap spec of
     * every checkpoint this node retains for a source chain (configured
     * segments, the pinned active marker and superseded recovery history),
     * oldest first. A fresh node configured with this exact value reproduces
     * the same trusted-start list as an existing node.
     */
    public static String bootstrapSpecList(String sourceChainId, NetworkParameters params,
            BlockStoreInterface store) throws BridgeLightClientException {
        if (sourceChainId == null || sourceChainId.trim().isEmpty()) {
            throw new BridgeLightClientException(
                    "source chain id is required for the retained bridge bootstrap list");
        }
        List<BridgeLightClientState> trusted = trustedBootstraps(sourceChainId, params, store);
        if (trusted.isEmpty()) {
            throw new BridgeLightClientException(
                    "no retained bridge bootstrap state for " + sourceChainId);
        }
        StringBuilder out = new StringBuilder();
        for (BridgeLightClientState state : trusted) {
            if (state.getValidatorSet() == null) {
                throw new BridgeLightClientException(
                        "retained bridge bootstrap has no validator set at epoch "
                                + state.getEpoch() + " for " + sourceChainId);
            }
            if (out.length() > 0) {
                out.append('|');
            }
            out.append(state.getEpoch()).append(':')
                    .append(state.getCheckpointHash()).append(':')
                    .append(Utils.HEX.encode(state.getValidatorSet().toByteArray()));
        }
        return out.toString();
    }

    /** Reads the stored state, falling back to the genesis bootstrap state. */
    public static BridgeLightClientState current(String sourceChainId, NetworkParameters params,
            BlockStoreInterface store) throws BridgeLightClientException {
        if (sourceChainId == null || store == null) {
            throw new BridgeLightClientException("missing bridge light-client store context");
        }
        try {
            byte[] raw = store.getPosState(SERVICE, currentKey(sourceChainId));
            if (raw != null) {
                return decode(raw);
            }
        } catch (BlockStoreException e) {
            throw new BridgeLightClientException("cannot read bridge light-client state", e);
        }
        BridgeLightClientState boot = bootstrap(params, sourceChainId);
        if (boot == null) {
            throw new BridgeLightClientException(
                    "no trusted bridge light-client state or bootstrap for " + sourceChainId);
        }
        return boot;
    }

    public static BridgeLightClientState storedOrNull(String sourceChainId, BlockStoreInterface store)
            throws BridgeLightClientException {
        try {
            byte[] raw = store.getPosState(SERVICE, currentKey(sourceChainId));
            return raw == null ? null : decode(raw);
        } catch (BlockStoreException e) {
            throw new BridgeLightClientException("cannot read bridge light-client state", e);
        }
    }

    public static BridgeLightClientState history(String sourceChainId, long epoch,
            Sha256Hash checkpointHash, BlockStoreInterface store) throws BridgeLightClientException {
        try {
            byte[] raw = store.getPosState(SERVICE,
                    historyKey(sourceChainId, epoch, checkpointHash));
            return raw == null ? null : decode(raw);
        } catch (BlockStoreException e) {
            throw new BridgeLightClientException("cannot read bridge light-client history", e);
        }
    }

    /**
     * R3 (2026-12-25 review): the stored state can be an orphaned justified
     * target (E+1) that no certificate extends after the branch finalizes
     * through E to E+2. Return the recent trusted states (current, verified
     * history and bootstrap), newest first and bounded, so proof builders can
     * fall back to an earlier trusted checkpoint without a fresh bootstrap.
     */
    public static List<BridgeLightClientState> recentTrustedStates(String sourceChainId,
            NetworkParameters params, BlockStoreInterface store, int limit) {
        List<BridgeLightClientState> candidates = new ArrayList<>();
        if (sourceChainId == null || store == null) {
            return candidates;
        }
        try {
            BridgeLightClientState cur = storedOrNull(sourceChainId, store);
            if (cur != null) {
                candidates.add(cur);
            }
        } catch (Exception ignoredCurrent) {
            // history/bootstrap may still be readable
        }
        int historyFetchCap = Math.max(1, Math.min(limit <= 0 ? MAX_RECENT_TRUSTED_STATES : limit,
                MAX_RECENT_TRUSTED_STATES));
        String historyPrefix = "history:" + sourceChainId + ":";
        try {
            // Review fix: query only the newest history rows. The keys-only
            // read avoids materializing and decoding every historical state
            // value on every getBridgeStates / proof fetch.
            java.util.Set<String> keys = store.getPosStateKeysByServicePrefix(SERVICE,
                    historyPrefix);
            if (keys != null) {
                java.util.List<String> ordered = new ArrayList<>(keys);
                ordered.sort((left, right) -> {
                    int cmp = Long.compare(historyEpochOf(right, historyPrefix),
                            historyEpochOf(left, historyPrefix));
                    return cmp != 0 ? cmp : right.compareTo(left);
                });
                int fetched = 0;
                for (String key : ordered) {
                    if (fetched >= historyFetchCap) {
                        break;
                    }
                    byte[] raw = store.getPosState(SERVICE, key);
                    if (raw == null || raw.length == 0) {
                        continue;
                    }
                    fetched++;
                    try {
                        BridgeLightClientState state = decode(raw);
                        if (state != null && sourceChainId.equals(state.getChainId())) {
                            candidates.add(state);
                        }
                    } catch (Exception ignoredRow) {
                        // a malformed history row is not a trusted checkpoint
                    }
                }
            } else {
                Map<String, byte[]> rows = store.getPosStateByServicePrefix(SERVICE,
                        historyPrefix);
                if (rows != null) {
                    for (byte[] raw : rows.values()) {
                        if (raw == null || raw.length == 0) {
                            continue;
                        }
                        try {
                            BridgeLightClientState state = decode(raw);
                            if (state != null && sourceChainId.equals(state.getChainId())) {
                                candidates.add(state);
                            }
                        } catch (Exception ignoredRow) {
                            // a malformed history row is not a trusted checkpoint
                        }
                    }
                }
            }
        } catch (Exception ignoredHistory) {
            // current/bootstrap remain available
        }
        try {
            // Latest review finding 2: expose every retained bootstrap
            // checkpoint (configured segments, pinned marker and recovery
            // history), not only the active/highest segment, so a fresh node
            // configured with a multi-spec recovery list can fall back to the
            // same trusted starts as an existing node.
            candidates.addAll(trustedBootstraps(sourceChainId, params, store));
        } catch (Exception ignoredBootstrap) {
            // no readable bootstrap configured
        }
        candidates.sort(java.util.Comparator
                .comparingLong(BridgeLightClientState::getEpoch).reversed()
                .thenComparing(s -> s.getCheckpointHash() == null ? ""
                        : s.getCheckpointHash().toString())
                .thenComparing(s -> s.getConfirmedBlocksRoot() == null ? ""
                        : s.getConfirmedBlocksRoot().toString()));
        List<BridgeLightClientState> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        int cap = Math.max(1, Math.min(limit <= 0 ? MAX_RECENT_TRUSTED_STATES : limit,
                MAX_RECENT_TRUSTED_STATES));
        for (BridgeLightClientState state : candidates) {
            if (state == null) {
                continue;
            }
            String key = state.getEpoch() + "|" + state.getCheckpointHash() + "|"
                    + state.getConfirmedBlocksRoot() + "|"
                    + (state.getValidatorSet() == null ? "" : state.getValidatorSet().getHash());
            if (seen.add(key)) {
                out.add(state);
                if (out.size() >= cap) {
                    break;
                }
            }
        }
        return out;
    }

    private static long historyEpochOf(String key, String historyPrefix) {
        if (key == null || !key.startsWith(historyPrefix)) {
            return Long.MIN_VALUE;
        }
        int start = historyPrefix.length();
        int end = key.indexOf(':', start);
        if (end <= start) {
            return Long.MIN_VALUE;
        }
        try {
            return Long.parseLong(key.substring(start, end));
        } catch (NumberFormatException malformed) {
            return Long.MIN_VALUE;
        }
    }

    /** R3: binary encoding for the bounded recent-trusted-state endpoint. */
    public static byte[] encodeStateList(List<BridgeLightClientState> states) {
        return encodeStates(states);
    }

    /** R3: decode a bounded recent-trusted-state list. */
    public static List<BridgeLightClientState> decodeStateList(byte[] raw)
            throws BridgeLightClientException {
        return decodeStates(raw);
    }

    /**
     * Verifies a certificate chain starting from the currently trusted state
     * and returns the resulting state without mutating storage. A stale chain
     * (starting before the stored checkpoint or not extending it) is rejected.
     */
    public static BridgeLightClientState verifyChain(String sourceChainId,
            List<BridgeCheckpointCertificate> certificates, NetworkParameters params,
            BlockStoreInterface store) throws BridgeLightClientException {
        BridgeLightClientState current = current(sourceChainId, params, store);
        if (certificates == null || certificates.isEmpty()) {
            return current;
        }
        BridgeCheckpointCertificate first = certificates.get(0);
        if (first == null) {
            throw new BridgeLightClientException("null bridge checkpoint certificate");
        }
        if (!sourceChainId.equals(first.getChainId())) {
            throw new BridgeLightClientException(
                    "certificate source chain " + first.getChainId()
                            + " does not match " + sourceChainId);
        }
        BridgeLightClientState start = null;
        if (first.getPreviousEpoch() == current.getEpoch()
                && first.getPreviousCheckpointHash().equals(current.getCheckpointHash())) {
            start = current;
        } else {
            start = history(sourceChainId, first.getPreviousEpoch(),
                    first.getPreviousCheckpointHash(), store);
            if (start == null) {
                for (BridgeLightClientState boot
                        : trustedBootstraps(sourceChainId, params, store)) {
                    if (boot.getEpoch() == first.getPreviousEpoch()
                            && boot.getCheckpointHash().equals(
                                    first.getPreviousCheckpointHash())) {
                        start = boot;
                        break;
                    }
                }
            }
            if (start == null) {
                throw new BridgeLightClientException(
                        "certificate chain does not start from a trusted checkpoint "
                                + first.getPreviousEpoch() + ":" + first.getPreviousCheckpointHash());
            }
        }
        BridgeLightClientState cursor = start;
        for (BridgeCheckpointCertificate cert : certificates) {
            cursor = BridgeCheckpointVerifier.advance(cursor, cert);
        }
        return cursor;
    }

    /**
     * Verifies that the proof reaches the exact expected checkpoint. An empty
     * certificate chain is valid only when the expected checkpoint is already
     * a trusted state (current, genesis bootstrap, or verified history), so a
     * stale proof remains valid on a node whose state has since advanced.
     */
    public static BridgeLightClientState verifyChainTo(String sourceChainId,
            List<BridgeCheckpointCertificate> certificates, long expectedEpoch,
            Sha256Hash expectedCheckpoint, Sha256Hash expectedRoot, NetworkParameters params,
            BlockStoreInterface store) throws BridgeLightClientException {
        if (expectedEpoch < 0 || expectedCheckpoint == null) {
            throw new BridgeLightClientException("invalid expected bridge checkpoint");
        }
        if (certificates == null || certificates.isEmpty()) {
            BridgeLightClientState matched = null;
            BridgeLightClientState current = current(sourceChainId, params, store);
            if (current.getEpoch() == expectedEpoch
                    && current.getCheckpointHash().equals(expectedCheckpoint)) {
                matched = current;
            }
            if (matched == null) {
                matched = history(sourceChainId, expectedEpoch, expectedCheckpoint, store);
            }
            if (matched == null) {
                for (BridgeLightClientState boot
                        : trustedBootstraps(sourceChainId, params, store)) {
                    if (boot.getEpoch() == expectedEpoch
                            && boot.getCheckpointHash().equals(expectedCheckpoint)) {
                        matched = boot;
                        break;
                    }
                }
            }
            if (matched == null) {
                throw new BridgeLightClientException(
                        "empty certificate chain does not match any trusted checkpoint");
            }
            // C3 (2026-12-26 review): an empty certificate chain is an assertion
            // about an already-trusted state, so it must still bind the expected
            // confirmed-block root when the caller supplied one. Otherwise a
            // root-substituting caller could accept a proof for a different
            // confirmed set.
            requireExpectedRoot(matched, expectedRoot, "empty certificate chain target");
            return matched;
        }
        BridgeLightClientState target = verifyChain(sourceChainId, certificates, params, store);
        if (target.getEpoch() != expectedEpoch
                || !target.getCheckpointHash().equals(expectedCheckpoint)) {
            throw new BridgeLightClientException(
                    "certificate chain target does not match the expected checkpoint");
        }
        requireExpectedRoot(target, expectedRoot, "certificate chain target");
        return target;
    }

    /**
     * C3: every verifier that receives an expected confirmed-block root must
     * enforce it, including paths where no certificate is replayed. A zero or
     * absent expected root keeps the legacy "root not supplied" meaning.
     */
    private static void requireExpectedRoot(BridgeLightClientState state,
            Sha256Hash expectedRoot, String what) throws BridgeLightClientException {
        if (expectedRoot == null || Sha256Hash.ZERO_HASH.equals(expectedRoot)) {
            return;
        }
        if (state == null || state.getConfirmedBlocksRoot() == null
                || !expectedRoot.equals(state.getConfirmedBlocksRoot())) {
            throw new BridgeLightClientException(what
                    + " does not match the confirmed-block root");
        }
    }

    /**
     * Pure finality verification from an explicit trusted state. Used by the
     * branch replay below and by the local-state path once a start state has
     * been located.
     */
    public static BridgeLightClientState verifyFinalizedFrom(BridgeLightClientState start,
            List<BridgeCheckpointCertificate> certificates, long finalizedEpoch,
            Sha256Hash finalizedCheckpoint, Sha256Hash finalizedRoot, String sourceChainId)
            throws BridgeLightClientException {
        return verifyFinalizedFromInternal(start, certificates, finalizedEpoch,
                finalizedCheckpoint, finalizedRoot, sourceChainId, null, Long.MAX_VALUE);
    }

    /**
     * C1: the shared branch-state verifier used by mint, update, anchor and
     * confirmation. Locates the branch checkpoint named by the first
     * certificate, enforces the recent-start window (the trusted checkpoint
     * must be no older than the validator withdrawal delay behind the target),
     * rejects any produced checkpoint that conflicts with one already proven on
     * this branch, and requires the target to be final through a consecutive
     * link.
     */
    public static BridgeLightClientState verifyFinalizedFromStates(String sourceChainId,
            List<BridgeLightClientState> branchStates,
            List<BridgeCheckpointCertificate> certificates, long finalizedEpoch,
            Sha256Hash finalizedCheckpoint, Sha256Hash finalizedRoot,
            NetworkParameters params) throws BridgeLightClientException {
        return verifyFromStates(sourceChainId, branchStates, null, certificates,
                finalizedEpoch, finalizedCheckpoint, finalizedRoot, params,
                maxStartLagEpochs(params));
    }

    /**
     * C5 (latest review): the shared verifier with explicit trusted bootstrap
     * starts. Pre-recovery ancestry states stay in {@code branchStates} (they
     * define the branch's latest proven epoch and conflict set), while trusted
     * bootstraps retained from configuration/store may be used as proof starts
     * without inflating the branch's proven progress.
     */
    public static BridgeLightClientState verifyFinalizedFromStates(String sourceChainId,
            List<BridgeLightClientState> branchStates,
            List<BridgeLightClientState> trustedStarts,
            List<BridgeCheckpointCertificate> certificates, long finalizedEpoch,
            Sha256Hash finalizedCheckpoint, Sha256Hash finalizedRoot,
            NetworkParameters params) throws BridgeLightClientException {
        return verifyFromStates(sourceChainId, branchStates, trustedStarts, certificates,
                finalizedEpoch, finalizedCheckpoint, finalizedRoot, params,
                maxStartLagEpochs(params));
    }

    /**
     * F1: verify an ALREADY CONFIRMED anchor against the branch light-client
     * states without re-applying the recent-start window. A vault release may
     * confirm long after its burn anchor, and re-checking the window against
     * the now-later branch would strand the release permanently. Conflict
     * rejection and finality linkage are still enforced.
     */
    public static BridgeLightClientState verifyConfirmedFromStates(String sourceChainId,
            List<BridgeLightClientState> branchStates,
            List<BridgeCheckpointCertificate> certificates, long finalizedEpoch,
            Sha256Hash finalizedCheckpoint, Sha256Hash finalizedRoot,
            NetworkParameters params) throws BridgeLightClientException {
        return verifyFromStates(sourceChainId, branchStates, null, certificates,
                finalizedEpoch, finalizedCheckpoint, finalizedRoot, params,
                Long.MAX_VALUE);
    }

    public static BridgeLightClientState verifyConfirmedFromStates(String sourceChainId,
            List<BridgeLightClientState> branchStates,
            List<BridgeLightClientState> trustedStarts,
            List<BridgeCheckpointCertificate> certificates, long finalizedEpoch,
            Sha256Hash finalizedCheckpoint, Sha256Hash finalizedRoot,
            NetworkParameters params) throws BridgeLightClientException {
        return verifyFromStates(sourceChainId, branchStates, trustedStarts, certificates,
                finalizedEpoch, finalizedCheckpoint, finalizedRoot, params,
                Long.MAX_VALUE);
    }

    private static BridgeLightClientState verifyFromStates(String sourceChainId,
            List<BridgeLightClientState> branchStates,
            List<BridgeLightClientState> trustedStarts,
            List<BridgeCheckpointCertificate> certificates, long finalizedEpoch,
            Sha256Hash finalizedCheckpoint, Sha256Hash finalizedRoot,
            NetworkParameters params, long maxStartLag)
            throws BridgeLightClientException {
        if (branchStates == null || branchStates.isEmpty()) {
            throw new BridgeLightClientException("missing branch bridge light-client states");
        }
        if (certificates == null || certificates.isEmpty() || certificates.get(0) == null) {
            throw new BridgeLightClientException(
                    "bridge proof has no finality link for checkpoint epoch " + finalizedEpoch);
        }
        BridgeCheckpointCertificate first = certificates.get(0);
        BridgeLightClientState start = findMatchingState(branchStates, first);
        if (start == null) {
            start = findMatchingState(trustedStarts, first);
        }
        if (start == null && params != null && sourceChainId != null) {
            try {
                start = findMatchingState(configuredBootstraps(params, sourceChainId), first);
            } catch (BridgeLightClientException ignoredMalformed) {
                // malformed config is reported by startup preflight
            }
        }
        if (start == null) {
            throw new BridgeLightClientException(
                    "certificate chain does not extend any branch checkpoint");
        }
        // F1: the trusted start must be within one validator withdrawal delay
        // of the BRANCH's latest proven state, not merely of the proof's own
        // target. Otherwise a supermajority of long-withdrawn keys could sign
        // an old 0 -> 3 -> 4 chain and mint on a branch already at epoch 5000.
        // Trusted bootstrap starts are excluded from branchLatestEpoch: a
        // recovery checkpoint is a trust anchor, not proof the branch advanced
        // there, and must not reject historical anchors replayed during sync.
        long branchLatestEpoch = start.getEpoch();
        for (BridgeLightClientState state : branchStates) {
            if (state != null && state.getEpoch() > branchLatestEpoch) {
                branchLatestEpoch = state.getEpoch();
            }
        }
        long lag = Math.max(finalizedEpoch, branchLatestEpoch) - start.getEpoch();
        if (lag < 0 || lag > maxStartLag) {
            throw new BridgeLightClientException(
                    "certificate chain starts at epoch " + start.getEpoch()
                            + ", too far behind target epoch " + finalizedEpoch
                            + (branchLatestEpoch > finalizedEpoch
                                    ? " (branch latest epoch " + branchLatestEpoch + ")" : "")
                            + " (recent-start window " + maxStartLag + " epochs)");
        }
        java.util.Map<Long, BridgeLightClientState> branchByEpoch = new java.util.HashMap<>();
        for (BridgeLightClientState state : branchStates) {
            if (state == null) {
                continue;
            }
            BridgeLightClientState existing = branchByEpoch.putIfAbsent(state.getEpoch(), state);
            if (existing != null && !sameCheckpointState(existing, state)) {
                throw new BridgeLightClientException(
                        "branch has conflicting light-client checkpoints at epoch "
                                + state.getEpoch());
            }
        }
        if (trustedStarts != null) {
            for (BridgeLightClientState state : trustedStarts) {
                if (state == null) {
                    continue;
                }
                BridgeLightClientState existing =
                        branchByEpoch.putIfAbsent(state.getEpoch(), state);
                if (existing != null && !sameCheckpointState(existing, state)) {
                    throw new BridgeLightClientException(
                            "trusted bootstrap conflicts with the branch checkpoint at epoch "
                                    + state.getEpoch());
                }
            }
        }
        return verifyFinalizedFromInternal(start, certificates, finalizedEpoch,
                finalizedCheckpoint, finalizedRoot, sourceChainId, branchByEpoch, maxStartLag);
    }

    private static BridgeLightClientState findMatchingState(
            List<BridgeLightClientState> states, BridgeCheckpointCertificate first) {
        if (states == null) {
            return null;
        }
        for (int i = states.size() - 1; i >= 0; i--) {
            BridgeLightClientState candidate = states.get(i);
            if (candidate != null && candidate.getEpoch() == first.getPreviousEpoch()
                    && first.getPreviousCheckpointHash() != null
                    && first.getPreviousCheckpointHash().equals(candidate.getCheckpointHash())) {
                return candidate;
            }
        }
        return null;
    }

    /** Recent-start window: one validator withdrawal delay (a safe weak-subjectivity bound). */
    public static long maxStartLagEpochs(NetworkParameters params) {
        long slots = params != null ? params.getSlotsPerEpoch() : 0L;
        if (slots <= 0L) {
            slots = 32L; // canonical default used by tests and pre-parameter callers
        }
        return net.bigtai.server.service.StakeService.withdrawalDelayEpochs(slots);
    }

    private static boolean sameCheckpointState(BridgeLightClientState left,
            BridgeLightClientState right) {
        if (left == null || right == null || left.getEpoch() != right.getEpoch()) {
            return false;
        }
        if (!java.util.Objects.equals(left.getCheckpointHash(), right.getCheckpointHash())) {
            return false;
        }
        if (left.getValidatorSet() == null || right.getValidatorSet() == null
                || !left.getValidatorSet().getHash().equals(right.getValidatorSet().getHash())) {
            return false;
        }
        Sha256Hash leftRoot = left.getConfirmedBlocksRoot();
        Sha256Hash rightRoot = right.getConfirmedBlocksRoot();
        if (leftRoot == null || rightRoot == null) {
            return false;
        }
        // A bootstrap carries ZERO_HASH as the "not committed here" root
        // placeholder, so it is compatible with a proven state at the same
        // epoch/checkpoint/validator-set that carries the real root.
        if (Sha256Hash.ZERO_HASH.equals(leftRoot) || Sha256Hash.ZERO_HASH.equals(rightRoot)) {
            return true;
        }
        return leftRoot.equals(rightRoot);
    }

    private static BridgeLightClientState verifyFinalizedFromInternal(
            BridgeLightClientState start, List<BridgeCheckpointCertificate> certificates,
            long finalizedEpoch, Sha256Hash finalizedCheckpoint, Sha256Hash finalizedRoot,
            String sourceChainId, java.util.Map<Long, BridgeLightClientState> branchByEpoch,
            long maxStartLag) throws BridgeLightClientException {
        if (start == null) {
            throw new BridgeLightClientException("missing trusted bridge light-client state");
        }
        // C5 (latest review): a recovery bootstrap carries ZERO_HASH only as
        // the "not committed here" placeholder. A finality link must commit to
        // a real confirmed-block root; accepting ZERO_HASH let an update claim
        // finalization of the bootstrap epoch itself.
        if (finalizedRoot == null || Sha256Hash.ZERO_HASH.equals(finalizedRoot)) {
            throw new BridgeLightClientException(
                    "finalized checkpoint is missing its confirmed-block root");
        }
        if (certificates == null || certificates.isEmpty() || certificates.get(0) == null) {
            throw new BridgeLightClientException(
                    "bridge proof has no finality link for checkpoint epoch " + finalizedEpoch);
        }
        BridgeCheckpointCertificate first = certificates.get(0);
        if (!sourceChainId.equals(first.getChainId())
                || !sourceChainId.equals(start.getChainId())) {
            throw new BridgeLightClientException("certificate chain does not match source chain");
        }
        if (first.getPreviousEpoch() != start.getEpoch()
                || !first.getPreviousCheckpointHash().equals(start.getCheckpointHash())) {
            throw new BridgeLightClientException(
                    "certificate chain does not extend the trusted checkpoint");
        }
        BridgeLightClientState cursor = start;
        boolean finalized = false;
        for (BridgeCheckpointCertificate cert : certificates) {
            if (cert == null) {
                throw new BridgeLightClientException("null bridge checkpoint certificate");
            }
            if (!sourceChainId.equals(cert.getChainId())) {
                throw new BridgeLightClientException(
                        "certificate source chain does not match " + sourceChainId);
            }
            if (cert.getPreviousEpoch() == finalizedEpoch
                    // C1: the chain's finality rule (CasperService.isEpochFinalized)
                    // finalizes E only through a consecutive link E -> E + 1.
                    // A skipped link E -> E + k justifies but finalizes nothing.
                    && cert.getEpoch() == finalizedEpoch + 1
                    && finalizedCheckpoint.equals(cert.getPreviousCheckpointHash())
                    && cursor.getEpoch() == finalizedEpoch
                    && cursor.getCheckpointHash().equals(finalizedCheckpoint)) {
                if (!cursor.getConfirmedBlocksRoot().equals(finalizedRoot)) {
                    throw new BridgeLightClientException(
                            "finalized checkpoint confirmed-block root does not match");
                }
                finalized = true;
            }
            cursor = BridgeCheckpointVerifier.advance(cursor, cert);
            if (branchByEpoch != null) {
                BridgeLightClientState known = branchByEpoch.get(cursor.getEpoch());
                if (known != null && !sameCheckpointState(known, cursor)) {
                    throw new BridgeLightClientException(
                            "certificate chain conflicts with the branch checkpoint at epoch "
                                    + cursor.getEpoch());
                }
            }
        }
        if (!finalized) {
            throw new BridgeLightClientException(
                    "checkpoint epoch " + finalizedEpoch
                            + " is justified but has no finality link in the certificate chain");
        }
        return cursor;
    }

    /**
     * Deterministic light-client states as of a branch anchor: bootstrap plus
     * every verified anchor confirmed on the branch (beacon ancestry), replayed
     * without reading this node's mutable current/history rows. C5: two nodes
     * with different local bridge state derive the same branch states.
     *
     * <p>H4 (latest review): the derived state list is snapshotted per branch
     * beacon in {@code pos_state}, so validation reads one row instead of
     * walking the whole reward chain to genesis, and a fullpruned node does not
     * need the old beacon bodies. Missing chain data throws (callers defer).</p>
     */
    public static List<BridgeLightClientState> branchStates(String sourceChainId,
            Sha256Hash branchAnchor, NetworkParameters params, BlockStoreInterface store)
            throws Exception {
        return branchStatesInternal(true, sourceChainId, branchAnchor, params, store);
    }

    /**
     * C5 for L1 mint validation: deterministic light-client states as of a
     * branch anchor, replayed from the bridge proofs carried by confirmed
     * issuance transactions on that branch. Never reads local current rows.
     */
    public static List<BridgeLightClientState> branchIssuanceStates(String sourceChainId,
            Sha256Hash branchAnchor, NetworkParameters params, BlockStoreInterface store)
            throws Exception {
        return branchStatesInternal(false, sourceChainId, branchAnchor, params, store);
    }

    private static List<BridgeLightClientState> branchStatesInternal(boolean anchorKind,
            String sourceChainId, Sha256Hash branchAnchor, NetworkParameters params,
            BlockStoreInterface store) throws Exception {
        if (sourceChainId == null || params == null || store == null) {
            throw new BridgeLightClientException("missing branch bridge-state context");
        }
        BridgeLightClientState boot = bootstrap(params, sourceChainId);
        if (boot == null) {
            // A missing bootstrap is unreadable configuration/state on this node,
            // not a verdict on the block: callers must defer (startup refuses
            // this configuration via assertStoredBootstrapMatches).
            throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                    "no bridge bootstrap state for " + sourceChainId);
        }
        List<BridgeLightClientState> trustedStarts =
                trustedBootstraps(sourceChainId, params, store);
        BridgeLightClientState baseBoot = trustedStarts.get(0);
        if (branchAnchor == null) {
            throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                    "bridge branch anchor is unavailable for " + sourceChainId);
        }
        List<BridgeLightClientState> cached = loadSnapshotStates(anchorKind, sourceChainId,
                branchAnchor, params, store);
        if (cached != null && !cached.isEmpty()) {
            return cached;
        }

        Block branchBlock = store.get(branchAnchor);
        if (branchBlock == null) {
            throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                    "bridge branch block unavailable " + branchAnchor);
        }
        List<BridgeLightClientState> states;
        Sha256Hash parentBeacon = null;
        List<BridgeLightClientState> parentStatesForSave = null;
        if (branchBlock.getBlockType() == net.bigtai.core.BlockType.BLOCKTYPE_INITIAL) {
            states = new ArrayList<>();
            states.add(baseBoot);
        } else {
            net.bigtai.core.RewardInfo reward;
            try {
                reward = new net.bigtai.core.RewardInfo().parseChecked(
                        branchBlock.getTransactions().get(0).getData());
            } catch (Exception e) {
                throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                        "bridge branch beacon header is unreadable: " + branchAnchor + ": "
                                + e.getMessage());
            }
            if (reward == null) {
                throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                        "bridge branch beacon header is unreadable: " + branchAnchor);
            }
            Sha256Hash prev = reward.getPrevRewardHash();
            Sha256Hash genesis = BridgeLightClientCommitments.genesisCheckpointHash(store, params);
            boolean prevIsGenesis = prev == null || prev.equals(genesis);
            List<BridgeLightClientState> parentStates = null;
            if (prevIsGenesis) {
                parentStates = new ArrayList<>();
                parentStates.add(baseBoot);
            } else {
                try {
                    parentStates = loadSnapshotStates(anchorKind, sourceChainId, prev,
                            params, store);
                    if (parentStates == null) {
                        Block prevBlock = store.get(prev);
                        if (prevBlock != null && prevBlock.getBlockType()
                                == net.bigtai.core.BlockType.BLOCKTYPE_INITIAL) {
                            parentStates = new ArrayList<>();
                            parentStates.add(baseBoot);
                        }
                    }
                } catch (Exception ignoredParent) {
                    // fall through to the full ancestry walk
                }
            }
            if (parentStates != null) {
                java.util.Set<Sha256Hash> newConfirmed =
                        net.bigtai.server.service.base.SettlementReferences
                                .confirmedBlocksOnAncestry(branchAnchor, store, 1);
                List<Sha256Hash> newHashes = sortedHashes(newConfirmed);
                List<AnchorUpdate> updates = updatesFromHashes(anchorKind, sourceChainId,
                        newHashes, store);
                states = replayFromStates(parentStates, updates, sourceChainId, params,
                        trustedStarts);
                parentStatesForSave = parentStates;
                parentBeacon = prevIsGenesis ? null : prev;
            } else {
                // F1: replay the full ancestry beacon by beacon in reward-chain
                // order, exactly like the incremental snapshot path (parent
                // snapshot + this beacon's own newly confirmed references). A
                // single global epoch sort could apply a delayed anchor before
                // an earlier beacon and diverge from the incremental state.
                states = replayBranchBeaconByBeacon(anchorKind, sourceChainId, branchAnchor,
                        branchBlock, baseBoot, trustedStarts, params, store);
            }
        }
        List<BridgeLightClientState> introduced;
        if (parentStatesForSave != null && states.size() > parentStatesForSave.size()) {
            introduced = new ArrayList<>(
                    states.subList(parentStatesForSave.size(), states.size()));
        } else if (parentStatesForSave != null) {
            introduced = new ArrayList<>();
        } else {
            introduced = states;
            parentBeacon = null;
        }
        saveSnapshotRecord(anchorKind, sourceChainId, branchAnchor, parentBeacon,
                states, introduced, store);
        return states;
    }

    /**
     * F1: deterministic full-history replay in reward-chain order. Each beacon's
     * own confirmed references are applied on top of the states produced by its
     * reward parent, matching {@link #snapshotBeacon} and the incremental
     * snapshot path exactly.
     */
    private static List<BridgeLightClientState> replayBranchBeaconByBeacon(
            boolean anchorKind, String sourceChainId, Sha256Hash branchAnchor,
            Block branchBlock, BridgeLightClientState baseBoot,
            List<BridgeLightClientState> trustedStarts, NetworkParameters params,
            BlockStoreInterface store) throws Exception {
        List<Sha256Hash> beacons = new ArrayList<>();
        Sha256Hash cursorHash = branchAnchor;
        Block cursor = branchBlock;
        java.util.Set<Sha256Hash> visited = new java.util.HashSet<>();
        Sha256Hash genesis = BridgeLightClientCommitments.genesisCheckpointHash(store, params);
        while (cursorHash != null && visited.add(cursorHash)) {
            if (cursor == null) {
                throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                        "bridge branch block unavailable " + cursorHash);
            }
            if (cursor.getBlockType() == net.bigtai.core.BlockType.BLOCKTYPE_INITIAL) {
                break;
            }
            net.bigtai.core.RewardInfo reward;
            try {
                reward = new net.bigtai.core.RewardInfo().parseChecked(
                        cursor.getTransactions().get(0).getData());
            } catch (Exception e) {
                throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                        "bridge branch beacon header is unreadable: " + cursorHash + ": "
                                + e.getMessage());
            }
            if (reward == null) {
                throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                        "bridge branch beacon header is unreadable: " + cursorHash);
            }
            beacons.add(cursorHash);
            Sha256Hash prev = reward.getPrevRewardHash();
            if (prev == null || Sha256Hash.ZERO_HASH.equals(prev) || prev.equals(genesis)) {
                break;
            }
            cursorHash = prev;
            cursor = store.get(prev);
        }
        java.util.Collections.reverse(beacons);
        List<BridgeLightClientState> states = new ArrayList<>();
        states.add(baseBoot);
        for (Sha256Hash beaconHash : beacons) {
            java.util.Set<Sha256Hash> confirmed =
                    net.bigtai.server.service.base.SettlementReferences
                            .confirmedBlocksOnAncestry(beaconHash, store, 1);
            List<Sha256Hash> hashes = sortedHashes(confirmed);
            List<AnchorUpdate> updates = updatesFromHashes(anchorKind, sourceChainId,
                    hashes, store);
            states = replayFromStates(states, updates, sourceChainId, params, trustedStarts);
        }
        return states;
    }

    private static List<Sha256Hash> sortedHashes(java.util.Set<Sha256Hash> hashes) {
        List<Sha256Hash> out = new ArrayList<>();
        if (hashes != null) {
            for (Sha256Hash hash : hashes) {
                if (hash != null) {
                    out.add(hash);
                }
            }
        }
        out.sort(java.util.Comparator.comparing(Sha256Hash::toString));
        return out;
    }

    private static List<AnchorUpdate> updatesFromHashes(boolean anchorKind,
            String sourceChainId, List<Sha256Hash> hashes, BlockStoreInterface store)
            throws Exception {
        List<AnchorUpdate> updates = new ArrayList<>();
        for (Sha256Hash hash : hashes) {
            net.bigtai.core.Block block = store.get(hash);
            if (block == null) {
                throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                        "bridge branch block unavailable " + hash);
            }
            if (block.getBlockType() != net.bigtai.core.BlockType.BLOCKTYPE_CROSSTANGLE
                    || block.getTransactions() == null) {
                continue;
            }
            if (anchorKind) {
                for (net.bigtai.core.Transaction tx : block.getTransactions()) {
                    if (tx == null || !"LayerAnchor".equals(tx.getDataClassName())
                            || tx.getData() == null) {
                        continue;
                    }
                    try {
                        net.bigtai.bridge.LayerAnchor anchor =
                                net.bigtai.bridge.LayerAnchor.parseCanonical(tx.getData());
                        if (anchor != null && sourceChainId.equals(anchor.getChainId())
                                && anchor.getCheckpointEpoch() >= 0
                                && anchor.getL1RewardHeadHash() != null
                                && anchor.getConfirmedRoot() != null) {
                            updates.add(new AnchorUpdate(anchor.getCheckpointEpoch(),
                                    anchor.getL1RewardHeadHash(), anchor.getConfirmedRoot(),
                                    anchor.getCertificates()));
                        }
                    } catch (Exception ignored) {
                        // malformed anchor payload is handled by block validation
                    }
                }
            } else {
                for (net.bigtai.core.Transaction tx : block.getTransactions()) {
                    if (tx == null || tx.getData() == null) {
                        continue;
                    }
                    if (net.bigtai.bridge.L1CrosstangleHandler
                            .ISSUE_WRAPPED_TOKEN_DATA_CLASS.equals(tx.getDataClassName())) {
                        try {
                            @SuppressWarnings("unchecked")
                            java.util.Map<String, Object> data =
                                    net.bigtai.utils.Json.jsonmapper().readValue(tx.getData(),
                                            java.util.Map.class);
                            Object raw = data == null ? null
                                    : data.get(net.bigtai.bridge.L1CrosstangleHandler.BRIDGE_PROOF_KEY);
                            if (raw == null) {
                                continue;
                            }
                            BridgeProofBundle proof = BridgeProofBundle.parse(
                                    Utils.HEX.decode(raw.toString()));
                            if (proof != null && sourceChainId.equals(proof.getSourceChainId())) {
                                updates.add(new AnchorUpdate(proof.getCheckpointEpoch(),
                                        proof.getCheckpointHash(), proof.getConfirmedRoot(),
                                        proof.getCertificates()));
                            }
                        } catch (Exception ignored) {
                            // malformed issuance proof is handled by block validation
                        }
                    } else if (net.bigtai.bridge.L1CrosstangleHandler
                            .BRIDGE_UPDATE_DATA_CLASS.equals(tx.getDataClassName())) {
                        try {
                            BridgeLightClientUpdate update =
                                    BridgeLightClientUpdate.parse(tx.getData());
                            if (update != null
                                    && sourceChainId.equals(update.getSourceChainId())) {
                                updates.add(new AnchorUpdate(update.getCheckpointEpoch(),
                                        update.getCheckpointHash(), update.getConfirmedRoot(),
                                        update.getCertificates()));
                            }
                        } catch (Exception ignored) {
                            // malformed light-client update is handled by block validation
                        }
                    }
                }
            }
        }
        return updates;
    }

    private static String snapshotKey(boolean anchorKind, String sourceChainId,
            Sha256Hash beaconHash) {
        return (anchorKind ? "branch_a:" : "branch_i:") + sourceChainId + ":"
                + (beaconHash == null ? "" : beaconHash.toString());
    }

    private static byte[] encodeStates(List<BridgeLightClientState> states) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeInt(SNAPSHOT_FORMAT_VERSION);
            out.writeInt(states == null ? 0 : states.size());
            if (states != null) {
                for (BridgeLightClientState state : states) {
                    byte[] raw = encode(state);
                    out.writeInt(raw.length);
                    out.write(raw);
                }
            }
            out.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("cannot encode bridge branch snapshot", e);
        }
    }

    /**
     * H4: a snapshot row holds ONLY the states introduced at this beacon (plus
     * a pointer to the parent reward beacon). Validator sets are deduplicated
     * inside the row. Reconstructing a branch walks the small per-beacon rows,
     * so storage is linear in the number of anchor transitions instead of
     * storing the whole state list (and a full validator set per state) at
     * every beacon.
     *
     * <p>R4 (2026-12-25 review): a single snapshot row used to silently drop
     * historical states when it exceeded a state, validator-set or byte limit,
     * so nodes with different snapshot histories could disagree and an old
     * burn's release could become invalid. Encode one chunk that fits the
     * per-row limits; callers split large state lists across linked chunks.</p>
     */
    private static byte[] encodeSnapshotRecord(boolean full, int depth,
            Sha256Hash parentBeacon, List<BridgeLightClientState> states) throws IOException {
        List<BridgeLightClientState> safeStates = states == null
                ? new ArrayList<>() : new ArrayList<>(states);
        if (safeStates.size() > MAX_SNAPSHOT_STATES) {
            throw new IOException("bridge snapshot chunk exceeds state limit: "
                    + safeStates.size());
        }
        java.util.LinkedHashMap<String, Integer> setIndex = new java.util.LinkedHashMap<>();
        List<byte[]> sets = new ArrayList<>();
        List<Integer> stateSetIdx = new ArrayList<>();
        for (BridgeLightClientState state : safeStates) {
            byte[] setBytes = state.getValidatorSet().toByteArray();
            String key = Utils.HEX.encode(net.bigtai.core.Sha256Hash.of(setBytes).getBytes());
            Integer idx = setIndex.get(key);
            if (idx == null) {
                if (sets.size() >= MAX_SNAPSHOT_SETS) {
                    throw new IOException("bridge snapshot chunk exceeds validator-set limit");
                }
                idx = sets.size();
                setIndex.put(key, idx);
                sets.add(setBytes);
            }
            stateSetIdx.add(idx);
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(baos);
        out.writeInt(SNAPSHOT_RECORD_VERSION);
        out.writeBoolean(full);
        out.writeInt(depth);
        out.write((parentBeacon == null ? Sha256Hash.ZERO_HASH : parentBeacon).getBytes());
        out.writeInt(safeStates.size());
        out.writeInt(sets.size());
        for (byte[] setBytes : sets) {
            out.writeInt(setBytes.length);
            out.write(setBytes);
        }
        for (int i = 0; i < safeStates.size(); i++) {
            BridgeLightClientState state = safeStates.get(i);
            writeString(out, state.getChainId());
            out.writeLong(state.getEpoch());
            out.write(state.getCheckpointHash().getBytes());
            out.write(state.getConfirmedBlocksRoot().getBytes());
            out.writeInt(stateSetIdx.get(i));
        }
        out.flush();
        byte[] encoded = baos.toByteArray();
        if (encoded.length > MAX_SNAPSHOT_BYTES) {
            throw new IOException("bridge snapshot chunk exceeds byte limit: " + encoded.length);
        }
        return encoded;
    }

    /** Synthetic key for a split snapshot chunk of {@code branchAnchor}. */
    private static Sha256Hash snapshotChunkHash(Sha256Hash branchAnchor, int index) {
        return Sha256Hash.of(("bridge-snapshot-chunk|" + branchAnchor + "|" + index)
                .getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Partitions states into row-sized groups that respect the state and
     * validator-set limits. Large groups are then split again until each
     * encoded chunk fits the byte limit. No state is ever dropped.
     */
    private static List<List<BridgeLightClientState>> partitionSnapshotStates(
            List<BridgeLightClientState> states) throws IOException {
        List<BridgeLightClientState> all = states == null
                ? new ArrayList<>() : new ArrayList<>(states);
        if (all.isEmpty()) {
            List<List<BridgeLightClientState>> empty = new ArrayList<>();
            empty.add(new ArrayList<>());
            return empty;
        }
        List<List<BridgeLightClientState>> groups = new ArrayList<>();
        List<BridgeLightClientState> current = new ArrayList<>();
        java.util.Set<String> currentSets = new java.util.HashSet<>();
        for (BridgeLightClientState state : all) {
            if (state == null) {
                continue;
            }
            String setKey = Utils.HEX.encode(net.bigtai.core.Sha256Hash.of(
                    state.getValidatorSet().toByteArray()).getBytes());
            boolean newSet = !currentSets.contains(setKey);
            if (!current.isEmpty() && (current.size() >= MAX_SNAPSHOT_STATES
                    || (newSet && currentSets.size() >= MAX_SNAPSHOT_SETS))) {
                groups.add(current);
                current = new ArrayList<>();
                currentSets = new java.util.HashSet<>();
                newSet = true;
            }
            current.add(state);
            if (newSet) {
                currentSets.add(setKey);
            }
        }
        if (!current.isEmpty()) {
            groups.add(current);
        }
        List<List<BridgeLightClientState>> sizeBounded = new ArrayList<>();
        for (List<BridgeLightClientState> group : groups) {
            splitToByteLimit(group, sizeBounded);
        }
        return sizeBounded;
    }

    private static void splitToByteLimit(List<BridgeLightClientState> group,
            List<List<BridgeLightClientState>> out) throws IOException {
        if (group.isEmpty()) {
            out.add(group);
            return;
        }
        try {
            encodeSnapshotRecord(false, 0, null, group);
            out.add(group);
            return;
        } catch (IOException tooLarge) {
            if (group.size() <= 1) {
                throw tooLarge;
            }
        }
        int mid = group.size() / 2;
        splitToByteLimit(new ArrayList<>(group.subList(0, mid)), out);
        splitToByteLimit(new ArrayList<>(group.subList(mid, group.size())), out);
    }

    private static final class SnapshotRecord {
        final Sha256Hash parentBeacon;
        final List<BridgeLightClientState> states;
        final boolean legacyFull;
        final boolean full;
        final int depth;

        SnapshotRecord(Sha256Hash parentBeacon, List<BridgeLightClientState> states,
                boolean legacyFull) {
            this(parentBeacon, states, legacyFull, legacyFull, 0);
        }

        SnapshotRecord(Sha256Hash parentBeacon, List<BridgeLightClientState> states,
                boolean legacyFull, boolean full, int depth) {
            this.parentBeacon = parentBeacon;
            this.states = states;
            this.legacyFull = legacyFull;
            this.full = full;
            this.depth = depth;
        }
    }

    private static SnapshotRecord decodeSnapshotRecord(byte[] raw)
            throws BridgeLightClientException {
        if (raw == null || raw.length < 4) {
            throw new BridgeLightClientException("invalid bridge branch snapshot");
        }
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw));
            int version = in.readInt();
            if (version == SNAPSHOT_FORMAT_VERSION) {
                return new SnapshotRecord(null, decodeStates(raw), true);
            }
            if ((version != SNAPSHOT_RECORD_VERSION && version != 2)
                    || raw.length > MAX_SNAPSHOT_BYTES) {
                throw new BridgeLightClientException("invalid bridge branch snapshot");
            }
            boolean full = false;
            int depth = 0;
            if (version == SNAPSHOT_RECORD_VERSION) {
                full = in.readBoolean();
                depth = in.readInt();
                if (depth < 0 || depth > 1_000_000) {
                    throw new IOException("invalid bridge snapshot depth " + depth);
                }
            } else if (version != 2) {
                throw new IOException("unsupported bridge snapshot version");
            }
            byte[] parentBytes = new byte[Sha256Hash.LENGTH];
            in.readFully(parentBytes);
            Sha256Hash parent = Sha256Hash.wrap(parentBytes);
            int stateCount = in.readInt();
            int setCount = in.readInt();
            if (stateCount < 0 || stateCount > MAX_SNAPSHOT_STATES
                    || setCount < 0 || setCount > MAX_SNAPSHOT_SETS
                    || (setCount == 0 && stateCount > 0)) {
                throw new IOException("invalid bridge snapshot record counts");
            }
            List<ValidatorSetSnapshot> sets = new ArrayList<>(setCount);
            for (int i = 0; i < setCount; i++) {
                int len = in.readInt();
                if (len <= 0 || len > MAX_STATE_BYTES || len > in.available()) {
                    throw new IOException("invalid bridge snapshot validator set length " + len);
                }
                byte[] setBytes = new byte[len];
                in.readFully(setBytes);
                sets.add(ValidatorSetSnapshot.parse(setBytes));
            }
            List<BridgeLightClientState> states = new ArrayList<>(stateCount);
            for (int i = 0; i < stateCount; i++) {
                String chainId = readString(in);
                long epoch = in.readLong();
                byte[] checkpoint = new byte[Sha256Hash.LENGTH];
                in.readFully(checkpoint);
                byte[] root = new byte[Sha256Hash.LENGTH];
                in.readFully(root);
                int idx = in.readInt();
                if (idx < 0 || idx >= sets.size()) {
                    throw new IOException("invalid bridge snapshot validator set index " + idx);
                }
                states.add(new BridgeLightClientState(chainId, epoch,
                        Sha256Hash.wrap(checkpoint), Sha256Hash.wrap(root), sets.get(idx)));
            }
            if (in.available() != 0) {
                throw new IOException("trailing bytes in bridge snapshot record");
            }
            return new SnapshotRecord(Sha256Hash.ZERO_HASH.equals(parent) ? null : parent,
                    states, false, full, depth);
        } catch (Exception e) {
            if (e instanceof BridgeLightClientException) {
                throw (BridgeLightClientException) e;
            }
            throw new BridgeLightClientException("malformed bridge snapshot record", e);
        }
    }

    /**
     * Reconstructs branch states by walking the per-beacon snapshot chain.
     * Returns null when any row in the chain is missing so callers fall back
     * to deterministic live derivation.
     */
    private static List<BridgeLightClientState> loadSnapshotStates(boolean anchorKind,
            String sourceChainId, Sha256Hash branchAnchor, NetworkParameters params,
            BlockStoreInterface store) {
        String cacheKey = snapshotCacheKey(anchorKind, sourceChainId, branchAnchor);
        List<BridgeLightClientState> cached = SNAPSHOT_CACHE.get(cacheKey);
        if (cached != null) {
            return cached;
        }
        try {
            List<List<BridgeLightClientState>> batches = new ArrayList<>();
            java.util.Set<Sha256Hash> visited = new java.util.HashSet<>();
            Sha256Hash cursor = branchAnchor;
            List<BridgeLightClientState> base = null;
            boolean terminated = false;
            while (cursor != null && !Sha256Hash.ZERO_HASH.equals(cursor)
                    && visited.add(cursor)) {
                byte[] raw = store.getPosState(SERVICE,
                        snapshotKey(anchorKind, sourceChainId, cursor));
                if (raw == null || raw.length == 0) {
                    return null;
                }
                SnapshotRecord record = decodeSnapshotRecord(raw);
                if (record.legacyFull || record.full) {
                    base = new ArrayList<>(record.states);
                    terminated = true;
                    break;
                }
                batches.add(record.states);
                cursor = record.parentBeacon;
                if (cursor == null || Sha256Hash.ZERO_HASH.equals(cursor)) {
                    terminated = true;
                    break;
                }
            }
            if (!terminated) {
                return null;
            }
            List<BridgeLightClientState> out = base != null ? base : new ArrayList<>();
            for (int i = batches.size() - 1; i >= 0; i--) {
                out.addAll(batches.get(i));
            }
            List<BridgeLightClientState> trusted =
                    trustedBootstraps(sourceChainId, params, store);
            if (!trusted.isEmpty()) {
                if (out.isEmpty()) {
                    out.add(trusted.get(0));
                } else {
                    BridgeLightClientState first = out.get(0);
                    BridgeLightClientState matching = null;
                    boolean startsAtOrAfterTrusted = false;
                    for (BridgeLightClientState boot : trusted) {
                        if (boot.getEpoch() == first.getEpoch()) {
                            matching = boot;
                        }
                        if (boot.getEpoch() <= first.getEpoch()) {
                            startsAtOrAfterTrusted = true;
                        }
                    }
                    if (matching != null) {
                        if (!sameBootstrap(first, matching)) {
                            throw new BridgeLightClientException(
                                    "stored branch snapshot bootstrap "
                                            + describeBootstrap(first)
                                            + " conflicts with configured bootstrap "
                                            + describeBootstrap(matching));
                        }
                    } else if (!startsAtOrAfterTrusted) {
                        throw new BridgeLightClientException(
                                "stored branch snapshot starts before every trusted bootstrap: "
                                        + describeBootstrap(first));
                    }
                    // C5 (latest review): keep any earlier trusted bootstrap
                    // (for example the pre-recovery epoch-0 checkpoint) in front
                    // of a snapshot that starts at a later proven state, so
                    // historical replay keeps its ancestry. Trusted bootstraps
                    // ahead of the snapshot's first proven state are NOT added
                    // here: they are trust anchors, not proven branch progress.
                    List<BridgeLightClientState> prefix = new ArrayList<>();
                    java.util.Set<Long> presentEpochs = new java.util.HashSet<>();
                    for (BridgeLightClientState state : out) {
                        presentEpochs.add(state.getEpoch());
                    }
                    for (BridgeLightClientState boot : trusted) {
                        if (boot.getEpoch() < first.getEpoch()
                                && presentEpochs.add(boot.getEpoch())) {
                            prefix.add(boot);
                        }
                    }
                    if (!prefix.isEmpty()) {
                        prefix.addAll(out);
                        out = prefix;
                    }
                }
            }
            List<BridgeLightClientState> result =
                    java.util.Collections.unmodifiableList(new ArrayList<>(out));
            SNAPSHOT_CACHE.put(cacheKey, result);
            return result;
        } catch (Exception ignored) {
            // cache miss / malformed cache: deterministic live derivation
            return null;
        }
    }

    private static String snapshotCacheKey(boolean anchorKind, String sourceChainId,
            Sha256Hash branchAnchor) {
        return (anchorKind ? "a|" : "i|") + sourceChainId + "|"
                + (branchAnchor == null ? "" : branchAnchor.toString());
    }

    private static List<BridgeLightClientState> decodeStates(byte[] raw)
            throws BridgeLightClientException {
        if (raw == null || raw.length == 0 || raw.length > MAX_SNAPSHOT_BYTES) {
            throw new BridgeLightClientException("invalid bridge branch snapshot");
        }
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw));
            int version = in.readInt();
            if (version != SNAPSHOT_FORMAT_VERSION) {
                throw new IOException("unsupported bridge snapshot version " + version);
            }
            int count = in.readInt();
            if (count <= 0 || count > MAX_SNAPSHOT_STATES) {
                throw new IOException("invalid bridge snapshot state count " + count);
            }
            List<BridgeLightClientState> states = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                int len = in.readInt();
                if (len <= 0 || len > MAX_STATE_BYTES || len > in.available()) {
                    throw new IOException("invalid bridge snapshot state length " + len);
                }
                byte[] stateBytes = new byte[len];
                in.readFully(stateBytes);
                states.add(decode(stateBytes));
            }
            if (in.available() != 0) {
                throw new IOException("trailing bytes in bridge branch snapshot");
            }
            return states;
        } catch (Exception e) {
            if (e instanceof BridgeLightClientException) {
                throw (BridgeLightClientException) e;
            }
            throw new BridgeLightClientException("malformed bridge branch snapshot", e);
        }
    }

    private static void saveSnapshot(boolean anchorKind, String sourceChainId,
            Sha256Hash branchAnchor, List<BridgeLightClientState> states,
            BlockStoreInterface store) {
        // Compatibility entry point for callers/tests handing over an
        // already-derived list: persist one self-contained record.
        saveSnapshotRecord(anchorKind, sourceChainId, branchAnchor, null, states, states, store);
    }

    private static void saveSnapshotRecord(boolean anchorKind, String sourceChainId,
            Sha256Hash branchAnchor, Sha256Hash parentBeacon,
            List<BridgeLightClientState> fullStates,
            List<BridgeLightClientState> introduced, BlockStoreInterface store) {
        try {
            BlockStoreInterface writable = net.bigtai.server.service.base.ReferenceVerdicts
                    .writableStore(store);
            if (writable == null) {
                writable = store;
            }
            boolean full = parentBeacon == null;
            Sha256Hash link = null;
            int depth = 0;
            if (!full) {
                byte[] parentRaw = store.getPosState(SERVICE,
                        snapshotKey(anchorKind, sourceChainId, parentBeacon));
                if (parentRaw == null || parentRaw.length == 0) {
                    full = true;
                } else {
                    SnapshotRecord parentRecord = null;
                    try {
                        parentRecord = decodeSnapshotRecord(parentRaw);
                    } catch (Exception ignoreMalformedParent) {
                        full = true;
                    }
                    if (parentRecord != null) {
                        if (parentRecord.legacyFull || parentRecord.full) {
                            link = parentBeacon;
                            depth = 1;
                        } else if (parentRecord.states == null
                                || parentRecord.states.isEmpty()) {
                            // Skip empty beacons: link straight to the last
                            // state-changing beacon.
                            link = parentRecord.parentBeacon;
                            depth = parentRecord.depth;
                        } else {
                            link = parentBeacon;
                            depth = parentRecord.depth + 1;
                        }
                        if (depth >= SNAPSHOT_FULL_INTERVAL) {
                            full = true;
                        }
                    }
                }
            }
            List<BridgeLightClientState> target = full
                    ? (fullStates != null ? fullStates : introduced)
                    : introduced;
            List<List<BridgeLightClientState>> chunks = partitionSnapshotStates(target);
            List<byte[]> encodings = new ArrayList<>(chunks.size());
            for (int i = 0; i < chunks.size(); i++) {
                boolean chunkFull = full && i == 0;
                int chunkDepth = i == 0
                        ? (full ? 0 : depth)
                        : (full ? i : depth + i);
                Sha256Hash chunkParent = i == 0
                        ? (full ? null : link)
                        : snapshotChunkHash(branchAnchor, i - 1);
                encodings.add(encodeSnapshotRecord(chunkFull, chunkDepth,
                        chunkParent, chunks.get(i)));
            }
            // R4: a large state list is spread over linked chunks under
            // synthetic keys; only the newest chunk is stored at the branch
            // anchor so the loader walks head -> ... -> base. Track all chunks
            // so a write failure can be rolled back instead of leaving a
            // partially linked list behind.
            List<Sha256Hash> writtenKeys = new ArrayList<>(encodings.size());
            try {
                for (int i = 0; i < encodings.size(); i++) {
                    boolean head = i == encodings.size() - 1;
                    Sha256Hash key = head ? branchAnchor : snapshotChunkHash(branchAnchor, i);
                    writtenKeys.add(key);
                    writable.savePosState(SERVICE,
                            snapshotKey(anchorKind, sourceChainId, key), encodings.get(i));
                }
            } catch (Exception partial) {
                for (int i = writtenKeys.size() - 1; i >= 0; i--) {
                    try {
                        writable.deletePosState(SERVICE,
                                snapshotKey(anchorKind, sourceChainId, writtenKeys.get(i)));
                    } catch (Exception ignoredRollback) {
                        // cache rows are unreachable without the head row
                    }
                }
                throw partial;
            }
            SNAPSHOT_CACHE.remove(snapshotCacheKey(anchorKind, sourceChainId, branchAnchor));
        } catch (Exception e) {
            // snapshot is a deterministic cache; lazy recomputation covers it
            org.slf4j.LoggerFactory.getLogger(BridgeLightClientStore.class)
                    .warn("Bridge branch snapshot not written for {}: {}",
                            branchAnchor, e.getMessage());
        }
    }

    /** Bootstrap-only branch states for a source chain, or null. */
    public static List<BridgeLightClientState> bootstrapStates(String sourceChainId,
            NetworkParameters params) throws BridgeLightClientException {
        List<BridgeLightClientState> configured = configuredBootstraps(params, sourceChainId);
        if (configured.isEmpty()) {
            return null;
        }
        // The earliest trusted checkpoint is the base all historical replay
        // starts from; recovery checkpoints are additional trusted starts.
        List<BridgeLightClientState> states = new ArrayList<>();
        states.add(configured.get(0));
        return states;
    }

    /** Bootstrap-only branch states including persisted pre-recovery checkpoints, or null. */
    public static List<BridgeLightClientState> bootstrapStates(String sourceChainId,
            NetworkParameters params, BlockStoreInterface store)
            throws BridgeLightClientException {
        List<BridgeLightClientState> trusted = trustedBootstraps(sourceChainId, params, store);
        if (trusted.isEmpty()) {
            return null;
        }
        List<BridgeLightClientState> states = new ArrayList<>();
        states.add(trusted.get(0));
        return states;
    }

    /**
     * C3 (2026-12-26 review): startup refusal for a changed bootstrap on a
     * non-empty store. A branch snapshot or stored current state proves which
     * bootstrap the chain was built from; starting with a different bootstrap
     * on that store creates two conflicting checkpoints at the bootstrap epoch
     * and forks every node that only has the new configuration. Refuse with a
     * clear error instead; changing the bootstrap requires a coordinated
     * L0+L1 reset that starts both stores empty.
     */
    public static void assertStoredBootstrapMatches(BlockStoreInterface store,
            NetworkParameters params) throws BlockStoreException {
        if (store == null || params == null || !params.isBridgeLightClientEnabled()) {
            return;
        }
        java.util.Map<String, String> specs = params.getBridgeBootstrapStates();
        if (specs == null) {
            specs = java.util.Collections.emptyMap();
        }
        // A stored bootstrap marker, current state, history row, journal or
        // branch snapshot proves this store was built for that source chain.
        // Dropping its configured bootstrap on a restart would make every proof
        // and anchor for that chain unreadable, so refuse even when the config
        // is empty or only lists some source chains.
        for (String storedChainId : storedSourceChainIds(store)) {
            if (!specs.containsKey(storedChainId)) {
                throw new BlockStoreException("bridge bootstrap preflight FAILED for "
                        + storedChainId + ": stored light-client state has no configured"
                        + " bootstrap. Add " + storedChainId
                        + "=0:<genesisHash>:<validatorSetHex> to BRIDGE_BOOTSTRAP_STATES"
                        + " (identical on every node), or reset L0 and L1 together.");
            }
        }
        if (specs.isEmpty()) {
            return;
        }
        for (String sourceChainId : new java.util.TreeSet<>(specs.keySet())) {
            BridgeLightClientState boot;
            try {
                boot = bootstrap(params, sourceChainId);
            } catch (BridgeLightClientException e) {
                throw new BlockStoreException("bridge bootstrap preflight FAILED for "
                        + sourceChainId + ": " + e.getMessage(), e);
            }
            if (boot == null) {
                continue;
            }
            String mismatch = storedBootstrapMismatch(sourceChainId, boot, store);
            if (mismatch != null) {
                throw new BlockStoreException("bridge bootstrap preflight FAILED for "
                        + sourceChainId + ": configured bootstrap "
                        + describeBootstrap(boot) + " conflicts with stored " + mismatch
                        + ". Changing the bootstrap of a running chain creates conflicting "
                        + "light-client checkpoints and forks existing nodes. Reset L0 and "
                        + "L1 together with fresh genesis instead.");
            }
            try {
                trustedBootstraps(sourceChainId, params, store);
            } catch (BridgeLightClientException conflict) {
                throw new BlockStoreException("bridge bootstrap preflight FAILED for "
                        + sourceChainId + ": " + conflict.getMessage(), conflict);
            }
            rememberBootstrap(sourceChainId, boot, params, store);
        }
    }

    /** Source chains with any persisted light-client state or bootstrap marker. */
    private static java.util.Set<String> storedSourceChainIds(BlockStoreInterface store)
            throws BlockStoreException {
        java.util.Set<String> keys = store.getPosStateKeysByServicePrefix(SERVICE, "");
        java.util.Set<String> chains = new java.util.TreeSet<>();
        if (keys == null || keys.isEmpty()) {
            return chains;
        }
        for (String key : keys) {
            String chainId = sourceChainIdFromKey(key);
            if (chainId != null && !chainId.isEmpty()) {
                chains.add(chainId);
            }
        }
        return chains;
    }

    private static String sourceChainIdFromKey(String key) {
        if (key == null) {
            return null;
        }
        if (key.startsWith("bootstrap:")) {
            return key.substring("bootstrap:".length());
        }
        if (key.startsWith(BOOTSTRAP_HISTORY_PREFIX)) {
            return key.substring(BOOTSTRAP_HISTORY_PREFIX.length());
        }
        if (key.startsWith("current:")) {
            return key.substring("current:".length());
        }
        for (String prefix : new String[] {
                "history:", "branch_a:", "branch_i:", "applied:" }) {
            if (key.startsWith(prefix)) {
                int end = key.indexOf(':', prefix.length());
                if (end > prefix.length()) {
                    return key.substring(prefix.length(), end);
                }
            }
        }
        return null;
    }

    private static String bootstrapKey(String sourceChainId) {
        return "bootstrap:" + sourceChainId;
    }

    private static String bootstrapHistoryKey(String sourceChainId) {
        return BOOTSTRAP_HISTORY_PREFIX + sourceChainId;
    }

    private static String storedBootstrapMismatch(String sourceChainId,
            BridgeLightClientState configured, BlockStoreInterface store)
            throws BlockStoreException {
        byte[] marker = store.getPosState(SERVICE, bootstrapKey(sourceChainId));
        if (marker != null && marker.length > 0) {
            try {
                BridgeLightClientState stored = decode(marker);
                if (sameBootstrap(stored, configured)) {
                    return null;
                }
                if (stored.getEpoch() >= configured.getEpoch()) {
                    return stored.getEpoch() == configured.getEpoch()
                            ? describeBootstrap(stored)
                            : describeBootstrap(stored)
                                    + " (bootstrap epoch cannot move backwards)";
                }
                // C5 (latest review): configured epoch is strictly newer than
                // the stored bootstrap marker. This is the controlled recovery
                // path for a light client older than the withdrawal delay; the
                // remaining checks below reject any conflict with proven state.
            } catch (Exception malformed) {
                return "<unreadable stored bootstrap marker>";
            }
        }
        StoredBootstrapCheck check = new StoredBootstrapCheck(configured);
        byte[] currentRaw = store.getPosState(SERVICE, currentKey(sourceChainId));
        if (currentRaw != null && currentRaw.length > 0) {
            try {
                BridgeLightClientState current = decode(currentRaw);
                String conflict = check.inspect(current);
                if (conflict != null) {
                    return conflict;
                }
            } catch (Exception ignoredMalformedCurrent) {
                // malformed local state is not a clean preflight pass
                return "<unreadable stored current state>";
            }
        }
        for (BridgeLightClientState state : storedHistoryStates(sourceChainId, store)) {
            String conflict = check.inspect(state);
            if (conflict != null) {
                return conflict;
            }
        }
        for (String prefix : new String[] {
                "branch_a:" + sourceChainId + ":", "branch_i:" + sourceChainId + ":" }) {
            java.util.Map<String, byte[]> rows =
                    store.getPosStateByServicePrefix(SERVICE, prefix);
            if (rows == null || rows.isEmpty()) {
                continue;
            }
            for (byte[] raw : rows.values()) {
                if (raw == null || raw.length == 0) {
                    continue;
                }
                SnapshotRecord record;
                try {
                    record = decodeSnapshotRecord(raw);
                } catch (Exception ignoredMalformedSnapshot) {
                    continue;
                }
                if (!record.full && !record.legacyFull) {
                    continue;
                }
                if (record.states == null || record.states.isEmpty()) {
                    continue;
                }
                for (BridgeLightClientState stored : record.states) {
                    String conflict = check.inspect(stored);
                    if (conflict != null) {
                        return conflict;
                    }
                }
            }
        }
        return check.unresolvedConflict();
    }

    /**
     * C5 (latest review): evaluates persisted proven states against the
     * configured bootstrap. A state at the bootstrap's own epoch must match it
     * (same checkpoint and validator set), which stops a same-epoch fork. A
     * recovery bootstrap (epoch > 0) may only advance strictly beyond every
     * proven state; moving it behind a proven branch state is refused. Genesis
     * epoch-0 keeps its legacy behavior of being older than all later states.
     */
    private static final class StoredBootstrapCheck {
        final BridgeLightClientState configured;
        boolean matchingAtConfiguredEpoch;
        BridgeLightClientState aheadState;

        StoredBootstrapCheck(BridgeLightClientState configured) {
            this.configured = configured;
        }

        String inspect(BridgeLightClientState state) {
            if (state == null) {
                return null;
            }
            if (state.getEpoch() == configured.getEpoch()) {
                if (!sameBootstrap(state, configured)) {
                    return describeBootstrap(state);
                }
                matchingAtConfiguredEpoch = true;
            } else if (state.getEpoch() > configured.getEpoch()) {
                if (aheadState == null || state.getEpoch() > aheadState.getEpoch()) {
                    aheadState = state;
                }
            }
            return null;
        }

        String unresolvedConflict() {
            // C5 (latest review): a recovery bootstrap (epoch > 0) may never be
            // behind ANY proven state, even when the history also contains a
            // checkpoint that matches the configured epoch. matchingAtConfiguredEpoch
            // only proves the configured checkpoint itself is compatible; an
            // aheadState at a later epoch means the bootstrap is behind the
            // branch. Genesis epoch 0 keeps its legacy "older than all later states"
            // behavior.
            if (configured.getEpoch() <= 0 || aheadState == null) {
                return null;
            }
            return "proven light-client state at epoch " + aheadState.getEpoch()
                    + " (" + describeBootstrap(aheadState) + ") which is ahead of the "
                    + "configured recovery bootstrap";
        }
    }

    /** Persisted trusted history states for one source chain (malformed rows skipped). */
    private static List<BridgeLightClientState> storedHistoryStates(String sourceChainId,
            BlockStoreInterface store) {
        List<BridgeLightClientState> states = new ArrayList<>();
        String prefix = "history:" + sourceChainId + ":";
        try {
            java.util.Set<String> keys = store.getPosStateKeysByServicePrefix(SERVICE, prefix);
            if (keys != null && !keys.isEmpty()) {
                for (String key : keys) {
                    byte[] raw = store.getPosState(SERVICE, key);
                    if (raw == null || raw.length == 0) {
                        continue;
                    }
                    try {
                        BridgeLightClientState state = decode(raw);
                        if (state != null && sourceChainId.equals(state.getChainId())) {
                            states.add(state);
                        }
                    } catch (Exception ignoredMalformedHistory) {
                        // malformed history row is not a proven checkpoint
                    }
                }
            } else {
                java.util.Map<String, byte[]> rows =
                        store.getPosStateByServicePrefix(SERVICE, prefix);
                if (rows != null) {
                    for (byte[] raw : rows.values()) {
                        if (raw == null || raw.length == 0) {
                            continue;
                        }
                        try {
                            BridgeLightClientState state = decode(raw);
                            if (state != null && sourceChainId.equals(state.getChainId())) {
                                states.add(state);
                            }
                        } catch (Exception ignoredMalformedHistory) {
                            // malformed history row is not a proven checkpoint
                        }
                    }
                }
            }
        } catch (Exception ignoredHistory) {
            // missing history does not hide current/snapshot conflicts
        }
        return states;
    }

    private static void rememberBootstrap(String sourceChainId,
            BridgeLightClientState boot, NetworkParameters params,
            BlockStoreInterface store) {
        try {
            BlockStoreInterface writable =
                    net.bigtai.server.service.base.ReferenceVerdicts.writableStore(store);
            if (writable == null) {
                writable = store;
            }
            // Preserve every bootstrap this store has ever trusted so an
            // existing store keeps its pre-recovery checkpoint (and ancestry)
            // available for historical anchor/issuance replay after the active
            // trust anchor advances.
            List<BridgeLightClientState> history = new ArrayList<>();
            byte[] historyRaw = store.getPosState(SERVICE,
                    bootstrapHistoryKey(sourceChainId));
            if (historyRaw != null && historyRaw.length > 0) {
                try {
                    history.addAll(decodeStateList(historyRaw));
                } catch (Exception ignoredMalformedHistory) {
                    // replace a malformed cache with the current trusted set
                }
            }
            boolean changed = false;
            byte[] previousRaw = store.getPosState(SERVICE, bootstrapKey(sourceChainId));
            if (previousRaw != null && previousRaw.length > 0) {
                try {
                    BridgeLightClientState previous = decode(previousRaw);
                    if (previous != null && !sameBootstrap(previous, boot)) {
                        changed |= addBootstrapHistory(history, previous);
                    }
                } catch (Exception ignoredMalformedPrevious) {
                    // startup preflight rejects malformed markers
                }
            }
            try {
                for (BridgeLightClientState configured
                        : configuredBootstraps(params, sourceChainId)) {
                    if (!sameBootstrap(configured, boot)) {
                        changed |= addBootstrapHistory(history, configured);
                    }
                }
            } catch (BridgeLightClientException ignoredConfigured) {
                // already parsed by the startup preflight
            }
            if (changed) {
                writable.savePosState(SERVICE, bootstrapHistoryKey(sourceChainId),
                        encodeStateList(history));
            }
            writable.savePosState(SERVICE, bootstrapKey(sourceChainId), encode(boot));
            // A changed bootstrap invalidates cached branch state lists that
            // were derived under the previous trust anchor.
            SNAPSHOT_CACHE.keySet().removeIf(key -> key.contains("|" + sourceChainId + "|"));
        } catch (Exception ignoredWrite) {
            // The marker is a speed-up and a future mismatch proof; the
            // startup scan above already enforced the stored/bootstrap match.
        }
    }

    private static boolean addBootstrapHistory(List<BridgeLightClientState> history,
            BridgeLightClientState state) {
        for (BridgeLightClientState existing : history) {
            if (sameBootstrap(existing, state)) {
                return false;
            }
        }
        history.add(state);
        return true;
    }

    private static boolean sameBootstrap(BridgeLightClientState stored,
            BridgeLightClientState configured) {
        if (stored == null || configured == null) {
            return false;
        }
        return stored.getEpoch() == configured.getEpoch()
                && java.util.Objects.equals(stored.getCheckpointHash(),
                        configured.getCheckpointHash())
                && stored.getValidatorSet() != null
                && configured.getValidatorSet() != null
                && stored.getValidatorSet().getHash()
                        .equals(configured.getValidatorSet().getHash());
    }

    private static String describeBootstrap(BridgeLightClientState state) {
        if (state == null) {
            return "<null>";
        }
        return "epoch " + state.getEpoch() + " checkpoint "
                + state.getCheckpointHash() + " validator-set "
                + (state.getValidatorSet() == null ? "<null>"
                        : state.getValidatorSet().getHash());
    }

    /**
     * The reward checkpoint preceding a confirming beacon. Used by confirmation
     * to derive the same branch state that validation used.
     */
    public static Sha256Hash previousRewardBeacon(Sha256Hash beaconHash,
            BlockStoreInterface store) throws Exception {
        if (beaconHash == null || store == null) {
            return null;
        }
        Block beacon = store.get(beaconHash);
        if (beacon != null) {
            if (beacon.getBlockType() == net.bigtai.core.BlockType.BLOCKTYPE_INITIAL) {
                return null;
            }
            if (beacon.getTransactions() != null && !beacon.getTransactions().isEmpty()) {
                try {
                    net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                            .parseChecked(beacon.getTransactions().get(0).getData());
                    if (ri != null) {
                        return ri.getPrevRewardHash();
                    }
                } catch (Exception ignoredReward) {
                    // fall through to the durable row
                }
            }
        }
        try {
            return store.getRewardPrevBlockHash(beaconHash);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * C4/H4: persists the branch snapshots for one confirmed beacon from its
     * reward parent's snapshot plus the beacon's own newly confirmed blocks.
     * Invoked on every beacon confirmation/unconfirmation by the core hook.
     */
    public static void snapshotBeacon(Block beacon, boolean confirmed,
            BlockStoreInterface store) throws Exception {
        if (store == null || beacon == null
                || beacon.getBlockType() != net.bigtai.core.BlockType.BLOCKTYPE_BEACON) {
            return;
        }
        NetworkParameters params = null;
        try {
            params = store.getParams();
        } catch (Exception ignored) {
        }
        if (params == null || !params.isBridgeLightClientEnabled()) {
            return;
        }
        java.util.Map<String, String> bootstrapSpecs = params.getBridgeBootstrapStates();
        if (bootstrapSpecs == null || bootstrapSpecs.isEmpty()) {
            return;
        }
        Sha256Hash beaconHash = beacon.getHash();
        if (!confirmed) {
            for (String sourceChainId : bootstrapSpecs.keySet()) {
                try {
                    BlockStoreInterface writable =
                            net.bigtai.server.service.base.ReferenceVerdicts.writableStore(store);
                    if (writable == null) {
                        writable = store;
                    }
                    writable.deletePosState(SERVICE, snapshotKey(true, sourceChainId, beaconHash));
                    writable.deletePosState(SERVICE, snapshotKey(false, sourceChainId, beaconHash));
                    SNAPSHOT_CACHE.remove(snapshotCacheKey(true, sourceChainId, beaconHash));
                    SNAPSHOT_CACHE.remove(snapshotCacheKey(false, sourceChainId, beaconHash));
                } catch (Exception ignored) {
                }
            }
            return;
        }
        net.bigtai.core.RewardInfo reward;
        try {
            reward = new net.bigtai.core.RewardInfo().parseChecked(
                    beacon.getTransactions().get(0).getData());
        } catch (Exception e) {
            return;
        }
        if (reward == null) {
            return;
        }
        Sha256Hash prev = reward.getPrevRewardHash();
        java.util.Set<Sha256Hash> newConfirmed =
                net.bigtai.server.service.base.SettlementReferences.confirmedBlocksOnAncestry(
                        beaconHash, store, 1);
        List<Sha256Hash> newHashes = sortedHashes(newConfirmed);
        for (String sourceChainId : bootstrapSpecs.keySet()) {
            List<BridgeLightClientState> trustedStarts;
            try {
                trustedStarts = trustedBootstraps(sourceChainId, params, store);
            } catch (BridgeLightClientException conflict) {
                continue;
            }
            if (trustedStarts.isEmpty()) {
                continue;
            }
            BridgeLightClientState baseBoot = trustedStarts.get(0);
            for (boolean anchorKind : new boolean[] { true, false }) {
                List<BridgeLightClientState> parentStates = null;
                boolean prevIsGenesis = prev == null || prev.equals(
                        BridgeLightClientCommitments.genesisCheckpointHash(store, params));
                if (prevIsGenesis) {
                    parentStates = new ArrayList<>();
                    parentStates.add(baseBoot);
                } else {
                    try {
                        parentStates = loadSnapshotStates(anchorKind, sourceChainId, prev,
                                params, store);
                        if (parentStates == null) {
                            Block prevBlock = store.get(prev);
                            if (prevBlock != null && prevBlock.getBlockType()
                                    == net.bigtai.core.BlockType.BLOCKTYPE_INITIAL) {
                                parentStates = new ArrayList<>();
                                parentStates.add(baseBoot);
                            }
                        }
                    } catch (Exception ignoredParent) {
                    }
                }
                if (parentStates == null) {
                    continue;
                }
                try {
                    List<AnchorUpdate> updates = updatesFromHashes(anchorKind, sourceChainId,
                            newHashes, store);
                    List<BridgeLightClientState> states =
                            replayFromStates(parentStates, updates, sourceChainId, params,
                                    trustedStarts);
                    List<BridgeLightClientState> introduced = states.size() > parentStates.size()
                            ? new ArrayList<>(states.subList(parentStates.size(), states.size()))
                            : new ArrayList<>();
                    saveSnapshotRecord(anchorKind, sourceChainId, beaconHash,
                            prevIsGenesis ? null : prev, states, introduced, store);
                } catch (Exception ignored) {
                    // a lazy validation will derive and store this snapshot
                }
            }
        }
    }

    /** One candidate state transition proven by a certificate chain. */
    static final class AnchorUpdate {
        final long checkpointEpoch;
        final Sha256Hash checkpointHash;
        final Sha256Hash confirmedRoot;
        final List<BridgeCheckpointCertificate> certificates;

        AnchorUpdate(long checkpointEpoch, Sha256Hash checkpointHash,
                Sha256Hash confirmedRoot, List<BridgeCheckpointCertificate> certificates) {
            this.checkpointEpoch = checkpointEpoch;
            this.checkpointHash = checkpointHash;
            this.confirmedRoot = confirmedRoot;
            this.certificates = certificates;
        }
    }

    /**
     * Replays verified state transitions deterministically from {@code boot}.
     *
     * <p>C5 (latest review): a transition is ordered by its finalized
     * checkpoint epoch, NOT skipped when that checkpoint epoch equals the
     * latest state epoch. The previous transition's finality link target is
     * often the next transition's checkpoint epoch (anchor E advances to E+1,
     * anchor E+1 advances to E+2), so the target epoch must be compared after
     * verification rather than the input checkpoint epoch before it.</p>
     */
    static List<BridgeLightClientState> replayFinalizedStates(BridgeLightClientState boot,
            List<AnchorUpdate> updates, String sourceChainId) {
        return replayFinalizedStates(boot, updates, sourceChainId, null);
    }

    static List<BridgeLightClientState> replayFinalizedStates(BridgeLightClientState boot,
            List<AnchorUpdate> updates, String sourceChainId, NetworkParameters params) {
        List<BridgeLightClientState> initial = new ArrayList<>();
        initial.add(boot);
        return replayFromStates(initial, updates, sourceChainId, params);
    }

    static List<BridgeLightClientState> replayFromStates(
            List<BridgeLightClientState> initialStates, List<AnchorUpdate> updates,
            String sourceChainId) {
        return replayFromStates(initialStates, updates, sourceChainId, null);
    }

    static List<BridgeLightClientState> replayFromStates(
            List<BridgeLightClientState> initialStates, List<AnchorUpdate> updates,
            String sourceChainId, NetworkParameters params) {
        return replayFromStates(initialStates, updates, sourceChainId, params, null);
    }

    static List<BridgeLightClientState> replayFromStates(
            List<BridgeLightClientState> initialStates, List<AnchorUpdate> updates,
            String sourceChainId, NetworkParameters params,
            List<BridgeLightClientState> trustedStarts) {
        List<AnchorUpdate> ordered = new ArrayList<>();
        if (updates != null) {
            for (AnchorUpdate update : updates) {
                if (update != null && update.certificates != null
                        && !update.certificates.isEmpty()) {
                    ordered.add(update);
                }
            }
        }
        ordered.sort(java.util.Comparator
                .comparingLong((AnchorUpdate u) -> u.checkpointEpoch)
                .thenComparing(u -> u.checkpointHash == null ? "" : u.checkpointHash.toString())
                .thenComparing(u -> u.confirmedRoot == null ? "" : u.confirmedRoot.toString()));
        List<BridgeLightClientState> states = new ArrayList<>();
        if (initialStates != null && !initialStates.isEmpty()) {
            states.addAll(initialStates);
        }
        if (states.isEmpty()) {
            return states;
        }
        BridgeLightClientState latest = states.get(states.size() - 1);
        for (AnchorUpdate update : ordered) {
            BridgeCheckpointCertificate first = update.certificates.get(0);
            if (first == null) {
                continue;
            }
            try {
                // C1: ONE shared verifier for replay as well (recent-start
                // window + branch conflict rejection). Retained trusted
                // bootstraps may seed historical or post-recovery proofs
                // without counting as branch-proven progress.
                BridgeLightClientState next = verifyFinalizedFromStates(sourceChainId,
                        new ArrayList<>(states), trustedStarts, update.certificates,
                        update.checkpointEpoch, update.checkpointHash, update.confirmedRoot,
                        params);
                if (next.getEpoch() > latest.getEpoch()) {
                    latest = next;
                    states.add(next);
                }
            } catch (BridgeLightClientException invalidUpdate) {
                // deterministic: a proof that cannot be verified contributes nothing
            }
        }
        return states;
    }

    /**
     * C1 (latest review): verifies a certificate chain that both justifies the
     * event checkpoint E and proves it FINAL with a further supermajority link
     * E -> F. A chain that merely reaches E only justifies it; it must contain
     * a link whose source is exactly E. Returns the latest verified state (the
     * target of the finality link), which callers persist as the light-client
     * state.
     */
    public static BridgeLightClientState verifyFinalizedChain(String sourceChainId,
            List<BridgeCheckpointCertificate> certificates, long finalizedEpoch,
            Sha256Hash finalizedCheckpoint, Sha256Hash finalizedRoot,
            NetworkParameters params, BlockStoreInterface store)
            throws BridgeLightClientException {
        if (sourceChainId == null || finalizedEpoch < 0 || finalizedCheckpoint == null
                || finalizedRoot == null) {
            throw new BridgeLightClientException("invalid expected finalized checkpoint");
        }
        if (certificates == null || certificates.isEmpty()) {
            throw new BridgeLightClientException(
                    "bridge proof has no finality link for checkpoint epoch " + finalizedEpoch);
        }
        BridgeCheckpointCertificate first = certificates.get(0);
        if (first == null) {
            throw new BridgeLightClientException("null bridge checkpoint certificate");
        }
        if (!sourceChainId.equals(first.getChainId())) {
            throw new BridgeLightClientException(
                    "certificate source chain " + first.getChainId()
                            + " does not match " + sourceChainId);
        }
        BridgeLightClientState current = current(sourceChainId, params, store);
        BridgeLightClientState start = null;
        if (first.getPreviousEpoch() == current.getEpoch()
                && first.getPreviousCheckpointHash().equals(current.getCheckpointHash())) {
            start = current;
        } else {
            start = history(sourceChainId, first.getPreviousEpoch(),
                    first.getPreviousCheckpointHash(), store);
            if (start == null) {
                for (BridgeLightClientState boot
                        : trustedBootstraps(sourceChainId, params, store)) {
                    if (boot.getEpoch() == first.getPreviousEpoch()
                            && boot.getCheckpointHash().equals(
                                    first.getPreviousCheckpointHash())) {
                        start = boot;
                        break;
                    }
                }
            }
        }
        if (start == null) {
            throw new BridgeLightClientException(
                    "certificate chain does not start from a trusted checkpoint "
                            + first.getPreviousEpoch() + ":" + first.getPreviousCheckpointHash());
        }
        // F1: the local light-client state is the branch's latest trusted
        // checkpoint. A proof must start within one validator withdrawal delay
        // of it (or of its own target if the proof is ahead of the branch).
        long maxStartLag = maxStartLagEpochs(params);
        long branchLatest = Math.max(finalizedEpoch, current.getEpoch());
        long lag = branchLatest - start.getEpoch();
        if (lag < 0 || lag > maxStartLag) {
            throw new BridgeLightClientException(
                    "certificate chain starts at epoch " + start.getEpoch()
                            + ", too far behind branch epoch " + branchLatest
                            + " (recent-start window " + maxStartLag + " epochs)");
        }
        return verifyFinalizedFrom(start, certificates, finalizedEpoch,
                finalizedCheckpoint, finalizedRoot, sourceChainId);
    }

    /**
     * Applies a verified target state on anchor confirmation. The previous
     * state and target state are journaled keyed by the confirming anchor
     * block so a reorg restores exactly the prior state.
     */
    public static void apply(String sourceChainId, BridgeLightClientState target,
            Sha256Hash anchorBlockHash, BlockStoreInterface store) throws BridgeLightClientException {
        if (sourceChainId == null || target == null || anchorBlockHash == null || store == null) {
            throw new BridgeLightClientException("missing bridge light-client apply context");
        }
        if (!sourceChainId.equals(target.getChainId())) {
            throw new BridgeLightClientException("target chain does not match source chain");
        }
        try {
            byte[] previousRaw = store.getPosState(SERVICE, currentKey(sourceChainId));
            BridgeLightClientState previous = previousRaw == null ? null : decode(previousRaw);
            if (previous != null) {
                if (target.getEpoch() < previous.getEpoch()) {
                    throw new BridgeLightClientException(
                            "refusing to roll bridge light-client state backwards");
                }
                if (target.getEpoch() == previous.getEpoch()
                        && !target.getCheckpointHash().equals(previous.getCheckpointHash())) {
                    throw new BridgeLightClientException(
                            "refusing to switch bridge checkpoint at the same epoch");
                }
                if (target.getEpoch() == previous.getEpoch()
                        && target.getCheckpointHash().equals(previous.getCheckpointHash())
                        && target.getConfirmedBlocksRoot().equals(previous.getConfirmedBlocksRoot())) {
                    // Re-confirmation of the state already active: keep any
                    // existing rollback journal intact and do not add a no-op
                    // transition that rollback would have to undo.
                    return;
                }
            }
            byte[] targetRaw = encode(target);
            String journalKey = appliedKey(sourceChainId, anchorBlockHash);
            byte[] existingMarker = store.getPosState(SERVICE, journalKey);
            Journal journal;
            if (existingMarker == null) {
                journal = new Journal(sourceChainId,
                        new ArrayList<>(List.of(new Transition(previousRaw, targetRaw))), true);
            } else {
                journal = decodeJournal(existingMarker);
                if (!sourceChainId.equals(journal.sourceChainId)) {
                    throw new BridgeLightClientException(
                            "bridge light-client journal chain mismatch");
                }
                journal.transitions.add(new Transition(previousRaw, targetRaw));
                // A re-confirmation after an out-of-order rollback reactivates
                // the same journal row.
                journal.active = true;
            }
            store.savePosState(SERVICE, journalKey, encodeJournal(journal));
            store.savePosState(SERVICE, currentKey(sourceChainId), targetRaw);
            store.savePosState(SERVICE,
                    historyKey(sourceChainId, target.getEpoch(), target.getCheckpointHash()),
                    targetRaw);
        } catch (BlockStoreException e) {
            throw new BridgeLightClientException("cannot persist bridge light-client state", e);
        }
    }

    /**
     * Restores the state produced by the journals still active after this
     * anchor block is unconfirmed. Rebuilds from the remaining applied
     * journals rather than only reverting the latest transition, so an
     * out-of-order rollback (anchor 1 then anchor 2) ends at the state before
     * either anchor (M1, latest review).
     */
    public static void rollback(String sourceChainId, Sha256Hash anchorBlockHash,
            BlockStoreInterface store)
            throws BridgeLightClientException {
        if (sourceChainId == null || anchorBlockHash == null || store == null) {
            return;
        }
        try {
            String appliedKey = appliedKey(sourceChainId, anchorBlockHash);
            byte[] marker = store.getPosState(SERVICE, appliedKey);
            if (marker == null) {
                return;
            }
            Journal journal = decodeJournal(marker);
            if (!sourceChainId.equals(journal.sourceChainId)) {
                throw new BridgeLightClientException(
                        "bridge light-client journal chain mismatch");
            }
            if (!journal.active) {
                return;
            }
            journal.active = false;
            store.savePosState(SERVICE, appliedKey, encodeJournal(journal));
            List<JournalRow> rows = allJournals(sourceChainId, store);
            recomputeCurrentState(sourceChainId, rows, store);
        } catch (BlockStoreException e) {
            throw new BridgeLightClientException("cannot roll back bridge light-client state", e);
        }
    }

    private static final class JournalRow {
        final String key;
        final Journal journal;

        JournalRow(String key, Journal journal) {
            this.key = key;
            this.journal = journal;
        }
    }

    private static List<JournalRow> allJournals(String sourceChainId, BlockStoreInterface store)
            throws BlockStoreException, BridgeLightClientException {
        Map<String, byte[]> rows = store.getPosStateByServicePrefix(SERVICE,
                "applied:" + sourceChainId + ":");
        List<JournalRow> out = new ArrayList<>();
        if (rows == null || rows.isEmpty()) {
            return out;
        }
        List<String> keys = new ArrayList<>(rows.keySet());
        java.util.Collections.sort(keys);
        for (String key : keys) {
            Journal journal = decodeJournal(rows.get(key));
            if (sourceChainId.equals(journal.sourceChainId)) {
                out.add(new JournalRow(key, journal));
            }
        }
        return out;
    }

    private static String rawKey(byte[] raw) {
        return raw == null ? "<null>" : java.util.Base64.getEncoder().encodeToString(raw);
    }

    /**
     * Rebuilds the current state and the trusted-history rows from the
     * journals whose anchor blocks are still applied.
     */
    private static void recomputeCurrentState(String sourceChainId, List<JournalRow> rows,
            BlockStoreInterface store)
            throws BlockStoreException, BridgeLightClientException {
        List<Transition> active = new ArrayList<>();
        for (JournalRow row : rows) {
            if (row.journal.active) {
                active.addAll(row.journal.transitions);
            }
        }
        // History keeps every state reachable from an active transition:
        // targets (reached states) and the previous state it extends.
        java.util.Set<String> keep = new java.util.HashSet<>();
        for (Transition transition : active) {
            keep.add(rawKey(transition.targetRaw));
            if (transition.previousRaw != null) {
                keep.add(rawKey(transition.previousRaw));
            }
        }
        for (JournalRow row : rows) {
            for (Transition transition : row.journal.transitions) {
                if (keep.contains(rawKey(transition.targetRaw))) {
                    continue;
                }
                BridgeLightClientState target = decode(transition.targetRaw);
                store.deletePosState(SERVICE, historyKey(sourceChainId,
                        target.getEpoch(), target.getCheckpointHash()));
            }
        }
        byte[] head = null;
        BridgeLightClientState headState = null;
        if (!active.isEmpty()) {
            java.util.Set<String> previousKeys = new java.util.HashSet<>();
            for (Transition transition : active) {
                if (transition.previousRaw != null) {
                    previousKeys.add(rawKey(transition.previousRaw));
                }
            }
            for (Transition transition : active) {
                if (previousKeys.contains(rawKey(transition.targetRaw))) {
                    continue;
                }
                BridgeLightClientState state = decode(transition.targetRaw);
                if (headState == null || state.getEpoch() > headState.getEpoch()
                        || (state.getEpoch() == headState.getEpoch()
                                && state.getCheckpointHash().toString()
                                        .compareTo(headState.getCheckpointHash().toString()) > 0)) {
                    headState = state;
                    head = transition.targetRaw;
                }
            }
        }
        if (head != null) {
            store.savePosState(SERVICE, currentKey(sourceChainId), head);
            return;
        }
        // No active transition remains: restore the state before the journaled
        // chain began (usually bootstrap, i.e. no stored current row).
        java.util.Set<String> allTargets = new java.util.HashSet<>();
        for (JournalRow row : rows) {
            for (Transition transition : row.journal.transitions) {
                allTargets.add(rawKey(transition.targetRaw));
            }
        }
        byte[] base = null;
        boolean baseFound = false;
        for (JournalRow row : rows) {
            for (Transition transition : row.journal.transitions) {
                if (transition.previousRaw == null) {
                    base = null;
                    baseFound = true;
                } else if (!allTargets.contains(rawKey(transition.previousRaw))) {
                    base = transition.previousRaw;
                    baseFound = true;
                }
            }
        }
        if (base != null) {
            store.savePosState(SERVICE, currentKey(sourceChainId), base);
        } else {
            store.deletePosState(SERVICE, currentKey(sourceChainId));
        }
    }

    public static byte[] encode(BridgeLightClientState state) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeInt(FORMAT_VERSION);
            writeString(out, state.getChainId());
            out.writeLong(state.getEpoch());
            out.write(state.getCheckpointHash().getBytes());
            out.write(state.getConfirmedBlocksRoot().getBytes());
            byte[] setBytes = state.getValidatorSet().toByteArray();
            out.writeInt(setBytes.length);
            out.write(setBytes);
            out.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("cannot encode bridge light-client state", e);
        }
    }

    public static BridgeLightClientState decode(byte[] raw) throws BridgeLightClientException {
        if (raw == null || raw.length == 0 || raw.length > MAX_STATE_BYTES) {
            throw new BridgeLightClientException("invalid bridge light-client state payload");
        }
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw));
            int version = in.readInt();
            if (version != FORMAT_VERSION) {
                throw new IOException("unsupported bridge state version " + version);
            }
            String chainId = readString(in);
            long epoch = in.readLong();
            byte[] checkpoint = new byte[Sha256Hash.LENGTH];
            in.readFully(checkpoint);
            byte[] root = new byte[Sha256Hash.LENGTH];
            in.readFully(root);
            int setLen = in.readInt();
            if (setLen <= 0 || setLen > MAX_STATE_BYTES || setLen > in.available()) {
                throw new IOException("invalid validator set length " + setLen);
            }
            byte[] setBytes = new byte[setLen];
            in.readFully(setBytes);
            if (in.available() != 0) {
                throw new IOException("trailing bytes in bridge state");
            }
            ValidatorSetSnapshot set = ValidatorSetSnapshot.parse(setBytes);
            return new BridgeLightClientState(chainId, epoch,
                    Sha256Hash.wrap(checkpoint), Sha256Hash.wrap(root), set);
        } catch (Exception e) {
            if (e instanceof BridgeLightClientException) {
                throw (BridgeLightClientException) e;
            }
            throw new BridgeLightClientException("malformed bridge light-client state", e);
        }
    }

    private static byte[] encodeJournal(Journal journal) {
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeInt(JOURNAL_FORMAT_VERSION);
            writeString(out, journal.sourceChainId);
            out.writeBoolean(journal.active);
            out.writeInt(journal.transitions.size());
            for (Transition transition : journal.transitions) {
                writeNullable(out, transition.previousRaw);
                writeNullable(out, transition.targetRaw);
            }
            out.flush();
            return baos.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("cannot encode bridge journal", e);
        }
    }

    private static Journal decodeJournal(byte[] marker) throws BridgeLightClientException {
        try {
            DataInputStream in = new DataInputStream(new ByteArrayInputStream(marker));
            int version = in.readInt();
            if (version != FORMAT_VERSION && version != JOURNAL_FORMAT_VERSION) {
                throw new IOException("unsupported bridge journal version " + version);
            }
            String chainId = readString(in);
            boolean active = version < JOURNAL_FORMAT_VERSION || in.readBoolean();
            int count = in.readInt();
            if (count <= 0 || count > 1024) {
                throw new IOException("invalid bridge journal transition count " + count);
            }
            List<Transition> transitions = new ArrayList<>(count);
            for (int i = 0; i < count; i++) {
                byte[] previous = readNullable(in);
                byte[] target = readNullable(in);
                if (target == null) {
                    throw new IOException("missing bridge journal target state");
                }
                transitions.add(new Transition(previous, target));
            }
            if (in.available() != 0) {
                throw new IOException("trailing bytes in bridge journal");
            }
            return new Journal(chainId, transitions, active);
        } catch (Exception e) {
            if (e instanceof BridgeLightClientException) {
                throw (BridgeLightClientException) e;
            }
            throw new BridgeLightClientException("malformed bridge light-client journal", e);
        }
    }

    private static void writeString(DataOutputStream out, String value) throws IOException {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.writeInt(bytes.length);
        out.write(bytes);
    }

    private static String readString(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len <= 0 || len > 512) {
            throw new IOException("invalid string length");
        }
        byte[] bytes = new byte[len];
        in.readFully(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static void writeNullable(DataOutputStream out, byte[] value) throws IOException {
        if (value == null) {
            out.writeInt(-1);
            return;
        }
        out.writeInt(value.length);
        out.write(value);
    }

    private static byte[] readNullable(DataInputStream in) throws IOException {
        int len = in.readInt();
        if (len < 0) {
            if (len != -1) {
                throw new IOException("invalid nullable payload length " + len);
            }
            return null;
        }
        if (len == 0 || len > MAX_STATE_BYTES || len > in.available()) {
            throw new IOException("invalid bridge journal state length " + len);
        }
        byte[] value = new byte[len];
        in.readFully(value);
        return value;
    }

    private static final class Transition {
        final byte[] previousRaw;
        final byte[] targetRaw;

        Transition(byte[] previousRaw, byte[] targetRaw) {
            this.previousRaw = previousRaw;
            this.targetRaw = targetRaw;
        }
    }

    private static final class Journal {
        final String sourceChainId;
        final List<Transition> transitions;
        boolean active;

        Journal(String sourceChainId, List<Transition> transitions, boolean active) {
            this.sourceChainId = sourceChainId;
            this.transitions = transitions;
            this.active = active;
        }
    }
}
