package net.bigtai.bridge.lightclient;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockMerkleProof;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.BridgeValidatorSetCommitment;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.BridgeLightClientCommitments;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * Builds bridge checkpoint link certificates and lock inclusion proof bundles
 * from local chain data. The output is self-contained; the receiver verifies
 * it against its own light-client state without consulting this node.
 *
 * <p>C1: a certificate carries the REAL source-to-target supermajority link and
 * finality of a checkpoint E is only proven by a further link E -> F. C2:
 * links may skip epochs, so a quiet epoch or a finality catch-up still advances
 * the light client. C3: signers are encoded by validator-set index, an
 * unchanged next validator set is omitted, and the chain size is capped; long
 * gaps are split across updates (anchors). Built links are persisted before the
 * vote log is pruned.</p>
 */
public final class BridgeProofService {

    public static final int MAX_CERTIFICATES = 256;
    /**
     * C3: binary certificate-chain budget. Mints and anchors embed the bundle
     * hex-encoded in a transaction whose consensus cap is 1 MiB (2x hex plus
     * JSON overhead), so the chain itself must stay well below that.
     */
    public static final int MAX_CERTIFICATE_CHAIN_BYTES = 380 * 1024;
    /**
     * H2 (latest review): consensus cap on a bridge source-message transaction
     * (a lock or a burn) that must later be embedded in a proof. The source
     * block bytes plus the certificate budget have to fit inside a 1 MiB
     * outer transaction (hex doubles the bytes), so a message larger than this
     * could never be proven and would strand its vault.
     */
    public static final int MAX_SOURCE_MESSAGE_BYTES = 104 * 1024;

    /**
     * F5b: documented maximum validator set a light-client chain supports.
     * At 64 equal-weight validators a rotating certificate (the full next set
     * plus the minimal 43 ML-DSA-87 signatures) is about 366 KiB, inside
     * {@link #MAX_CERTIFICATE_CHAIN_BYTES}. Larger sets fail with a clear
     * error instead of silently producing an over-budget certificate.
     */
    public static final int MAX_SUPPORTED_VALIDATORS = BridgeValidatorSetCommitment.MAX_VALIDATORS;

    public static final String CERTIFICATE_SERVICE = "bridge_certificate";
    private static final String CERTIFICATE_PREFIX = "link_";
    /** Item 2: a request inspects a bounded page per source state and a bounded total. */
    static final int CERTIFICATE_PAGE_SIZE = 4;
    static final int MAX_CERTIFICATE_ROWS_PER_REQUEST = 256;
    /** Retention never keeps more than this many certs when no trusted state is available. */
    static final int MAX_RETAINED_CERTIFICATES = 512;

    private BridgeProofService() {
    }

    public static List<StakeRecord> genesisActiveValidators(BlockStoreInterface store,
            NetworkParameters params) throws Exception {
        if (store == null || params == null) {
            return List.of();
        }
        Sha256Hash genesis = BridgeLightClientCommitments.genesisCheckpointHash(store, params);
        if (genesis == null) {
            return List.of();
        }
        List<StakeRecord> active = store.getActiveStakeDepositsOnAncestryAtPosition(0,
                genesis, 0L);
        if (active == null || active.isEmpty()) {
            active = store.getActiveStakeDepositsOnAncestryAtPosition(0, genesis, -1L);
        }
        return active == null ? List.of() : active;
    }

    /** Genesis-fixed bootstrap specification for a receiver's trusted state. */
    public static String buildBootstrapSpec(String sourceChainId, NetworkParameters params,
            BlockStoreInterface store) throws Exception {
        Sha256Hash genesis = BridgeLightClientCommitments.genesisCheckpointHash(store, params);
        List<StakeRecord> active = genesisActiveValidators(store, params);
        if (genesis == null || active == null || active.isEmpty()) {
            throw new BridgeLightClientException(
                    "cannot derive genesis validator set for bridge bootstrap");
        }
        ValidatorSetSnapshot snapshot = ValidatorSetSnapshot.fromStakeRecords(active);
        return "0:" + genesis.toString() + ":" + Utils.HEX.encode(snapshot.toByteArray());
    }

    /** Canonical validator snapshot active at an existing checkpoint. */
    static ValidatorSetSnapshot validatorSetAtCheckpoint(BlockStoreInterface store,
            NetworkParameters params, long epoch, Sha256Hash checkpointHash) throws Exception {
        if (epoch < 0 || checkpointHash == null || store == null || params == null) {
            throw new BridgeLightClientException("missing checkpoint validator-set context");
        }
        if (epoch == 0) {
            List<StakeRecord> active = genesisActiveValidators(store, params);
            if (active.isEmpty()) {
                throw new BridgeLightClientException("no genesis validator set available");
            }
            return ValidatorSetSnapshot.fromStakeRecords(active);
        }
        Block boundary = store.get(checkpointHash);
        if (boundary == null || boundary.getTransactions() == null
                || boundary.getTransactions().isEmpty()) {
            throw new BridgeLightClientException(
                    "checkpoint boundary is unavailable at epoch " + epoch);
        }
        RewardInfo ri = new RewardInfo().parseChecked(
                boundary.getTransactions().get(0).getData());
        if (ri == null || ri.getPrevRewardHash() == null) {
            throw new BridgeLightClientException(
                    "checkpoint boundary header is unreadable at epoch " + epoch);
        }
        long chainlength = BridgeLightClientCommitments.checkpointChainlength(
                epoch, params.getSlotsPerEpoch());
        if (chainlength <= 0) {
            throw new BridgeLightClientException("invalid checkpoint epoch " + epoch);
        }
        List<StakeRecord> active = BridgeLightClientCommitments.activeValidatorsForBoundary(
                store, epoch, ri.getPrevRewardHash(), chainlength);
        if (active == null || active.isEmpty()) {
            throw new BridgeLightClientException(
                    "checkpoint validator set is unavailable at epoch " + epoch);
        }
        ValidatorSetSnapshot snapshot = ValidatorSetSnapshot.fromStakeRecords(active);
        if (ri.getValidatorSetHash() != null
                && !snapshot.getHash().equals(ri.getValidatorSetHash())) {
            throw new BridgeLightClientException(
                    "checkpoint validator set does not match its committed hash at epoch " + epoch);
        }
        return snapshot;
    }

    public static Sha256Hash checkpointHashAtEpoch(BlockStoreInterface store, NetworkParameters params,
            long epoch) throws Exception {
        if (epoch == 0) {
            return BridgeLightClientCommitments.genesisCheckpointHash(store, params);
        }
        long chainlength = BridgeLightClientCommitments.checkpointChainlength(
                epoch, params.getSlotsPerEpoch());
        if (chainlength <= 0) {
            return null;
        }
        TXReward reward = store.getRewardConfirmedAtHeight(chainlength);
        return reward == null ? null : reward.getBlockHash();
    }

    private static Map<String, byte[]> persistedAttestations(BlockStoreInterface store)
            throws BridgeLightClientException {
        try {
            Map<String, byte[]> persisted = store.getPosStateByServicePrefix("attestation", "att_");
            return persisted == null ? Map.of() : persisted;
        } catch (Exception e) {
            throw new BridgeLightClientException("cannot read persisted attestations", e);
        }
    }

    private static List<AttestationData> parseAttestations(Map<String, byte[]> persisted) {
        List<AttestationData> out = new ArrayList<>();
        if (persisted == null) {
            return out;
        }
        for (Map.Entry<String, byte[]> entry : persisted.entrySet()) {
            AttestationData att;
            try {
                att = Json.jsonmapper().readValue(entry.getValue(), AttestationData.class);
            } catch (Exception bad) {
                continue;
            }
            if (att != null && att.getValidatorPubkey() != null
                    && att.getBridgeCheckpointSignature() != null
                    && att.getBridgeCheckpointSignature().length > 0) {
                out.add(att);
            }
        }
        return out;
    }

    private static List<AttestationData> parseAllAttestations(Map<String, byte[]> persisted) {
        List<AttestationData> out = new ArrayList<>();
        if (persisted == null) {
            return out;
        }
        for (Map.Entry<String, byte[]> entry : persisted.entrySet()) {
            try {
                AttestationData att = Json.jsonmapper().readValue(entry.getValue(),
                        AttestationData.class);
                if (att != null && att.getValidatorPubkey() != null) {
                    out.add(att);
                }
            } catch (Exception bad) {
                // ignore malformed row
            }
        }
        return out;
    }

    private static String certificateKey(String chainId, long sourceEpoch,
            Sha256Hash sourceCheckpoint, long targetEpoch, Sha256Hash targetCheckpoint) {
        return CERTIFICATE_PREFIX + chainId + ":" + sourceEpoch + ":"
                + (sourceCheckpoint == null ? "" : sourceCheckpoint.toString()) + ":"
                + targetEpoch + ":" + (targetCheckpoint == null ? "" : targetCheckpoint.toString());
    }

    private static void saveCertificate(String chainId, BridgeCheckpointCertificate cert,
            BlockStoreInterface store) {
        if (cert == null || store == null) {
            return;
        }
        try {
            store.savePosState(CERTIFICATE_SERVICE,
                    certificateKey(chainId, cert.getPreviousEpoch(),
                            cert.getPreviousCheckpointHash(), cert.getEpoch(),
                            cert.getBlockHash()),
                    cert.toByteArray());
        } catch (Exception e) {
            // A cache miss only costs a rebuild from votes / a retry, but keep a
            // visible trace so a persistent persistence failure is diagnosable.
            org.slf4j.LoggerFactory.getLogger(BridgeProofService.class)
                    .debug("Cannot persist bridge link certificate for {}: {}", chainId,
                            e.getMessage());
        }
    }

    /** Exact saved-certificate existence check: one keyed read, no table scan. */
    private static boolean savedCertificateExists(String chainId, long sourceEpoch,
            Sha256Hash sourceCheckpoint, long targetEpoch, Sha256Hash targetCheckpoint,
            BlockStoreInterface store) {
        if (chainId == null || store == null || sourceCheckpoint == null
                || targetCheckpoint == null) {
            return false;
        }
        try {
            return store.getPosState(CERTIFICATE_SERVICE,
                    certificateKey(chainId, sourceEpoch, sourceCheckpoint, targetEpoch,
                            targetCheckpoint)) != null;
        } catch (Exception unreadable) {
            return false;
        }
    }

    /**
     * Builds one real link certificate S -> T from persisted signed
     * attestations whose source and target match. Returns null when the link
     * has no strict supermajority.
     */
    public static BridgeCheckpointCertificate buildLinkCertificate(String sourceChainId,
            long sourceEpoch, Sha256Hash sourceCheckpoint, long targetEpoch,
            Sha256Hash targetCheckpoint, NetworkParameters params, BlockStoreInterface store,
            boolean cache) throws Exception {
        if (sourceChainId == null || sourceChainId.isEmpty() || params == null || store == null
                || sourceEpoch < 0 || targetEpoch <= sourceEpoch
                || sourceCheckpoint == null || targetCheckpoint == null) {
            throw new BridgeLightClientException("missing link certificate context");
        }
        BridgeLightClientCommitments.CheckpointFields fields =
                BridgeLightClientCommitments.fieldsForBoundary(store, params, targetEpoch,
                        targetCheckpoint);
        if (fields == null) {
            throw new BridgeLightClientException(
                    "checkpoint fields unavailable at epoch " + targetEpoch);
        }
        ValidatorSetSnapshot nextSet = ValidatorSetSnapshot.fromStakeRecords(
                fields.getActiveValidators());
        if (!nextSet.getHash().equals(fields.getValidatorSetHash())) {
            throw new BridgeLightClientException(
                    "checkpoint validator set hash mismatch at epoch " + targetEpoch);
        }
        ValidatorSetSnapshot previousSet = validatorSetAtCheckpoint(store, params,
                sourceEpoch, sourceCheckpoint);
        requireSupportedValidatorSet(previousSet, "source epoch " + sourceEpoch);
        requireSupportedValidatorSet(nextSet, "target epoch " + targetEpoch);
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(sourceChainId,
                sourceEpoch, sourceCheckpoint, targetEpoch, targetCheckpoint,
                fields.getValidatorSetHash(), fields.getConfirmedBlocksRoot());
        List<ValidatorSetSnapshot.Validator> ordered = previousSet.getValidators();
        Map<String, Integer> indexByKey = new HashMap<>();
        for (int i = 0; i < ordered.size(); i++) {
            indexByKey.put(ordered.get(i).getPubkeyHex(), i);
        }
        List<BridgeCheckpointCertificate.Signature> candidates = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (AttestationData att : parseAttestations(persistedAttestations(store))) {
            if (att.getSourceEpoch() != sourceEpoch
                    || !sourceCheckpoint.equals(att.getSourceCheckpoint())
                    || att.getTargetEpoch() != targetEpoch
                    || !targetCheckpoint.equals(att.getTargetCheckpoint())) {
                continue;
            }
            byte[] pubkey = att.getValidatorPubkey();
            String pubHex = Utils.HEX.encode(pubkey);
            Integer index = indexByKey.get(pubHex);
            if (index == null || seen.contains(pubHex)) {
                continue;
            }
            byte[] sig = att.getBridgeCheckpointSignature();
            if (sig == null || sig.length == 0) {
                continue;
            }
            try {
                if (!PQScriptUtils.verifyPQ(att.getValidatorPubkey(), sig, digest)) {
                    continue;
                }
            } catch (Exception invalid) {
                continue;
            }
            // H1 (2026-12-25 review): only a VERIFIED row claims this
            // validator, so an earlier missing/invalid row can never hide a
            // valid one from a later slot.
            seen.add(pubHex);
            ValidatorSetSnapshot.Validator validator = ordered.get(index);
            // C3: index-only entry (no repeated 2592-byte pubkey).
            candidates.add(new BridgeCheckpointCertificate.Signature(index, sig));
        }
        // F5a: include only the highest-weight signers needed for a strict
        // supermajority, deterministically (weight descending, index ascending).
        // Every candidate's signature has already been verified and deduplicated.
        List<BridgeCheckpointCertificate.Signature> ranked = new ArrayList<>(candidates);
        ranked.sort((left, right) -> {
            int cmp = ordered.get(right.getValidatorIndex()).getWeight()
                    .compareTo(ordered.get(left.getValidatorIndex()).getWeight());
            return cmp != 0 ? cmp
                    : Integer.compare(left.getValidatorIndex(), right.getValidatorIndex());
        });
        List<BridgeCheckpointCertificate.Signature> signatures = new ArrayList<>();
        BigInteger signed = BigInteger.ZERO;
        for (BridgeCheckpointCertificate.Signature candidate : ranked) {
            signatures.add(candidate);
            signed = signed.add(ordered.get(candidate.getValidatorIndex()).getWeight());
            if (previousSet.hasSupermajority(signed)) {
                break;
            }
        }
        if (signatures.isEmpty() || !previousSet.hasSupermajority(signed)) {
            return null;
        }
        if (signatures.size() > BridgeCheckpointCertificate.MAX_SIGNATURES) {
            throw new BridgeLightClientException(
                    "bridge checkpoint link requires " + signatures.size()
                            + " signatures, exceeding the certificate maximum "
                            + BridgeCheckpointCertificate.MAX_SIGNATURES);
        }
        // C3: omit the next validator snapshot when it did not rotate.
        ValidatorSetSnapshot carry = nextSet.equals(previousSet) ? null : nextSet;
        BridgeCheckpointCertificate cert = new BridgeCheckpointCertificate(sourceChainId,
                sourceEpoch, sourceCheckpoint, targetEpoch, targetCheckpoint,
                fields.getValidatorSetHash(), fields.getConfirmedBlocksRoot(), carry, signatures);
        int encodedSize = cert.toByteArray().length;
        if (encodedSize > MAX_CERTIFICATE_CHAIN_BYTES) {
            throw new BridgeLightClientException(
                    "bridge checkpoint certificate is " + encodedSize
                            + " bytes, exceeding the chain budget "
                            + MAX_CERTIFICATE_CHAIN_BYTES
                            + " (validator set size " + ordered.size() + ")");
        }
        if (cache) {
            saveCertificate(sourceChainId, cert, store);
        }
        return cert;
    }

    private static void requireSupportedValidatorSet(ValidatorSetSnapshot set, String where)
            throws BridgeLightClientException {
        if (set == null || set.getValidators() == null) {
            throw new BridgeLightClientException("missing validator set at " + where);
        }
        int size = set.getValidators().size();
        if (size > MAX_SUPPORTED_VALIDATORS) {
            throw new BridgeLightClientException(
                    "validator set at " + where + " has " + size
                            + " validators, exceeding the supported light-client maximum of "
                            + MAX_SUPPORTED_VALIDATORS
                            + " (certificates cannot fit the proof budget)");
        }
    }

    /** Backward-compatible single-epoch builder: builds the link (epoch-1) -> epoch. */
    public static BridgeCheckpointCertificate buildCertificate(String sourceChainId, long epoch,
            NetworkParameters params, BlockStoreInterface store) throws Exception {
        if (epoch <= 0) {
            throw new BridgeLightClientException("checkpoint epoch must be positive");
        }
        Sha256Hash previousCheckpoint = checkpointHashAtEpoch(store, params, epoch - 1);
        Sha256Hash targetCheckpoint = checkpointHashAtEpoch(store, params, epoch);
        BridgeCheckpointCertificate cert = buildLinkCertificate(sourceChainId, epoch - 1,
                previousCheckpoint, epoch, targetCheckpoint, params, store, true);
        if (cert == null) {
            throw new BridgeLightClientException(
                    "insufficient bridge checkpoint signatures at epoch " + epoch);
        }
        return cert;
    }

    private static List<AttestationData> allAttestations(BlockStoreInterface store)
            throws BridgeLightClientException {
        return parseAttestations(persistedAttestations(store));
    }

    private static final class LinkOption {
        final BridgeCheckpointCertificate saved;
        final long sourceEpoch;
        final Sha256Hash sourceCheckpoint;
        final long targetEpoch;
        final Sha256Hash targetCheckpoint;

        LinkOption(BridgeCheckpointCertificate saved, long sourceEpoch,
                Sha256Hash sourceCheckpoint, long targetEpoch, Sha256Hash targetCheckpoint) {
            this.saved = saved;
            this.sourceEpoch = sourceEpoch;
            this.sourceCheckpoint = sourceCheckpoint;
            this.targetEpoch = targetEpoch;
            this.targetCheckpoint = targetCheckpoint;
        }
    }

    /**
     * Item 2 (2026-12-26 review): certificates are queried lazily by exact
     * source state (one bounded page per state, with a per-request row budget)
     * instead of loading and parsing every {@code bridge_certificate} row.
     * Attestation-derived links are still built from the persisted votes. A
     * path builder therefore never materializes more than a fixed maximum
     * number of stored certificate rows regardless of chain history.
     */
    private static final class LinkProvider {
        private final String sourceChainId;
        private final BlockStoreInterface store;
        private final Map<String, List<LinkOption>> attestationOptions = new HashMap<>();
        private final Map<String, List<LinkOption>> savedByState = new HashMap<>();
        private final Set<String> loadedStates = new HashSet<>();
        private int rowsLoaded;

        LinkProvider(String sourceChainId, BlockStoreInterface store,
                List<AttestationData> attestations) {
            this.sourceChainId = sourceChainId;
            this.store = store;
            Set<String> seenLinks = new HashSet<>();
            if (attestations != null) {
                for (AttestationData att : attestations) {
                    if (att == null || att.getSourceEpoch() < 0
                            || att.getSourceCheckpoint() == null
                            || att.getTargetEpoch() <= att.getSourceEpoch()
                            || att.getTargetCheckpoint() == null) {
                        continue;
                    }
                    String key = att.getSourceEpoch() + ":" + att.getSourceCheckpoint() + "->"
                            + att.getTargetEpoch() + ":" + att.getTargetCheckpoint();
                    if (seenLinks.add(key)) {
                        attestationOptions.computeIfAbsent(att.getSourceEpoch() + ":"
                                + att.getSourceCheckpoint(), k -> new ArrayList<>())
                                .add(new LinkOption(null, att.getSourceEpoch(),
                                        att.getSourceCheckpoint(), att.getTargetEpoch(),
                                        att.getTargetCheckpoint()));
                    }
                }
            }
        }

        List<LinkOption> optionsFor(long sourceEpoch, Sha256Hash sourceCheckpoint) {
            if (sourceCheckpoint == null) {
                return List.of();
            }
            String stateKey = sourceEpoch + ":" + sourceCheckpoint;
            loadSavedState(sourceEpoch, sourceCheckpoint, stateKey);
            List<LinkOption> out = new ArrayList<>();
            List<LinkOption> attested = attestationOptions.get(stateKey);
            if (attested != null) {
                out.addAll(attested);
            }
            List<LinkOption> savedOptions = savedByState.get(stateKey);
            if (savedOptions != null) {
                out.addAll(savedOptions);
            }
            return out;
        }

        private void loadSavedState(long sourceEpoch, Sha256Hash sourceCheckpoint,
                String stateKey) {
            if (!loadedStates.add(stateKey)) {
                return;
            }
            int room = MAX_CERTIFICATE_ROWS_PER_REQUEST - rowsLoaded;
            if (room <= 0) {
                return;
            }
            int pageLimit = Math.min(CERTIFICATE_PAGE_SIZE, room);
            String prefix = CERTIFICATE_PREFIX + sourceChainId + ":" + sourceEpoch + ":"
                    + sourceCheckpoint + ":";
            Map<String, byte[]> rows;
            try {
                rows = store.getPosStateByServicePrefixLimit(CERTIFICATE_SERVICE, prefix,
                        pageLimit);
                if (rows == null) {
                    // Minimal fixture proxies may not implement the bounded
                    // variant; the default interface method or the plain
                    // exact-state prefix keeps this state page bounded.
                    Map<String, byte[]> all = store.getPosStateByServicePrefix(
                            CERTIFICATE_SERVICE, prefix);
                    if (all == null) {
                        return;
                    }
                    List<String> keys = new ArrayList<>(all.keySet());
                    keys.sort(Comparator.nullsFirst(Comparator.naturalOrder()));
                    rows = new LinkedHashMap<>();
                    for (String key : keys) {
                        if (rows.size() >= pageLimit) {
                            break;
                        }
                        rows.put(key, all.get(key));
                    }
                }
            } catch (Exception unreadable) {
                return;
            }
            List<LinkOption> options = new ArrayList<>();
            for (Map.Entry<String, byte[]> row : rows.entrySet()) {
                if (rowsLoaded >= MAX_CERTIFICATE_ROWS_PER_REQUEST) {
                    break;
                }
                rowsLoaded++;
                try {
                    BridgeCheckpointCertificate cert =
                            BridgeCheckpointCertificate.parse(row.getValue());
                    if (cert == null || !sourceChainId.equals(cert.getChainId())
                            || cert.getPreviousEpoch() != sourceEpoch
                            || !sourceCheckpoint.equals(cert.getPreviousCheckpointHash())
                            || cert.getEpoch() <= cert.getPreviousEpoch()
                            || cert.getBlockHash() == null) {
                        continue;
                    }
                    options.add(new LinkOption(cert, cert.getPreviousEpoch(),
                            cert.getPreviousCheckpointHash(), cert.getEpoch(),
                            cert.getBlockHash()));
                } catch (Exception malformed) {
                    // skip malformed cache row
                }
            }
            if (!options.isEmpty()) {
                savedByState.put(stateKey, options);
            }
        }

        int rowsLoaded() {
            return rowsLoaded;
        }
    }

    /**
     * Finds a certificate path from the trusted state to the exact target
     * state, using persisted certificates first and rebuilding links from
     * persisted attestations otherwise. Links may skip epochs.
     */
    private static List<BridgeCheckpointCertificate> findPath(String sourceChainId,
            long fromEpoch, Sha256Hash fromCheckpoint, long toEpoch, Sha256Hash toCheckpoint,
            NetworkParameters params, BlockStoreInterface store,
            LinkProvider provider) throws Exception {
        List<BridgeCheckpointCertificate> path = new ArrayList<>();
        if (fromEpoch == toEpoch && fromCheckpoint.equals(toCheckpoint)) {
            return path;
        }
        if (fromEpoch > toEpoch) {
            return null;
        }
        Set<String> failed = new HashSet<>();
        List<BridgeCheckpointCertificate> found = dfsPath(sourceChainId, fromEpoch,
                fromCheckpoint, toEpoch, toCheckpoint, params, store, provider,
                failed, new HashSet<>());
        return found;
    }

    private static List<BridgeCheckpointCertificate> dfsPath(String sourceChainId,
            long currentEpoch, Sha256Hash currentCheckpoint, long toEpoch,
            Sha256Hash toCheckpoint, NetworkParameters params, BlockStoreInterface store,
            LinkProvider provider,
            Set<String> failed, Set<String> visiting) throws Exception {
        if (currentEpoch == toEpoch && currentCheckpoint.equals(toCheckpoint)) {
            return new ArrayList<>();
        }
        String stateKey = currentEpoch + ":" + currentCheckpoint;
        if (failed.contains(stateKey) || !visiting.add(stateKey)) {
            return null;
        }
        List<LinkOption> options = provider.optionsFor(currentEpoch, currentCheckpoint);
        if (options == null || options.isEmpty()) {
            visiting.remove(stateKey);
            failed.add(stateKey);
            return null;
        }
        List<LinkOption> sorted = new ArrayList<>(options);
        sorted.sort(Comparator.comparingLong((LinkOption o) -> o.targetEpoch).reversed());
        for (LinkOption option : sorted) {
            if (option.targetEpoch > toEpoch) {
                continue;
            }
            if (option.targetEpoch == toEpoch
                    && !toCheckpoint.equals(option.targetCheckpoint)) {
                continue;
            }
            BridgeCheckpointCertificate cert = option.saved;
            if (cert == null) {
                cert = buildLinkCertificate(sourceChainId, option.sourceEpoch,
                        option.sourceCheckpoint, option.targetEpoch, option.targetCheckpoint,
                        params, store, true);
            }
            if (cert == null) {
                continue;
            }
            List<BridgeCheckpointCertificate> rest = dfsPath(sourceChainId,
                    option.targetEpoch, option.targetCheckpoint, toEpoch, toCheckpoint,
                    params, store, provider, failed, visiting);
            if (rest != null) {
                List<BridgeCheckpointCertificate> out = new ArrayList<>();
                out.add(cert);
                out.addAll(rest);
                visiting.remove(stateKey);
                return out;
            }
        }
        visiting.remove(stateKey);
        failed.add(stateKey);
        return null;
    }

    /**
     * Finds the finality link from {@code epoch/checkpoint} to exactly
     * {@code epoch + 1}. C1: the chain's own rule
     * ({@code CasperService.isEpochFinalized}) only finalizes E through a
     * consecutive link E -> E + 1; a skipped link justifies its target but is
     * not a proof of finality for E.
     */
    private static BridgeCheckpointCertificate findFinalityLink(String sourceChainId,
            long epoch, Sha256Hash checkpoint, NetworkParameters params,
            BlockStoreInterface store, LinkProvider provider) throws Exception {
        long targetEpoch = epoch + 1;
        List<LinkOption> options = new ArrayList<>();
        for (LinkOption option : provider.optionsFor(epoch, checkpoint)) {
            if (option != null && option.targetEpoch == targetEpoch) {
                options.add(option);
            }
        }
        options.sort(Comparator.comparingLong((LinkOption o) -> o.targetEpoch));
        for (LinkOption option : options) {
            BridgeCheckpointCertificate cert = option.saved;
            if (cert == null) {
                cert = buildLinkCertificate(sourceChainId, epoch, checkpoint,
                        option.targetEpoch, option.targetCheckpoint, params, store, true);
            }
            if (cert != null) {
                return cert;
            }
        }
        return null;
    }

    /** Result of {@link #buildFurthestCertificateChain}. */
    public static final class FurthestChain {
        private final long finalizedEpoch;
        private final Sha256Hash finalizedCheckpoint;
        private final List<BridgeCheckpointCertificate> certificates;

        FurthestChain(long finalizedEpoch, Sha256Hash finalizedCheckpoint,
                List<BridgeCheckpointCertificate> certificates) {
            this.finalizedEpoch = finalizedEpoch;
            this.finalizedCheckpoint = finalizedCheckpoint;
            this.certificates = certificates;
        }

        public long getFinalizedEpoch() { return finalizedEpoch; }
        public Sha256Hash getFinalizedCheckpoint() { return finalizedCheckpoint; }
        public List<BridgeCheckpointCertificate> getCertificates() { return certificates; }
    }

    /**
     * C2/C3 (latest review): walks links greedily from the trusted state and
     * returns the furthest checkpoint it can finalize within
     * {@code maxCertificateBytes}. Searching from the trusted epoch (rather
     * than only the newest N epochs) lets a long idle gap advance in budget-
     * sized steps instead of stalling forever.
     */
    public static FurthestChain buildFurthestCertificateChain(String sourceChainId,
            long fromEpoch, Sha256Hash fromCheckpoint, long maxTargetEpoch,
            NetworkParameters params, BlockStoreInterface store, int maxCertificateBytes)
            throws Exception {
        if (sourceChainId == null || params == null || store == null) {
            throw new BridgeLightClientException("missing certificate chain context");
        }
        if (fromEpoch < 0 || maxTargetEpoch < fromEpoch) {
            throw new BridgeLightClientException("invalid certificate chain epoch range");
        }
        if (fromEpoch == 0 && fromCheckpoint == null) {
            fromCheckpoint = BridgeLightClientCommitments.genesisCheckpointHash(store, params);
        }
        if (fromCheckpoint == null) {
            throw new BridgeLightClientException("trusted checkpoint is required");
        }
        int budget = Math.max(1, Math.min(maxCertificateBytes, MAX_CERTIFICATE_CHAIN_BYTES));
        List<AttestationData> attestations = allAttestations(store);
        LinkProvider provider = new LinkProvider(sourceChainId, store, attestations);
        long cursorEpoch = fromEpoch;
        Sha256Hash cursorCheckpoint = fromCheckpoint;
        List<BridgeCheckpointCertificate> chain = new ArrayList<>();
        int size = 0;
        FurthestChain best = null;
        while (chain.size() <= MAX_CERTIFICATES) {
            // The cursor itself may already be finalizable by a consecutive
            // link cursor -> cursor + 1 (the normal "checkpoint epoch equals
            // the latest state epoch" case).
            BridgeCheckpointCertificate cursorFinality = consecutiveLink(sourceChainId,
                    cursorEpoch, cursorCheckpoint, provider, params, store);
            if (cursorFinality != null) {
                int finalityBytes = cursorFinality.toByteArray().length + 4;
                if (size + finalityBytes <= budget
                        && chain.size() + 1 <= MAX_CERTIFICATES) {
                    List<BridgeCheckpointCertificate> candidate = new ArrayList<>(chain);
                    candidate.add(cursorFinality);
                    best = new FurthestChain(cursorEpoch, cursorCheckpoint, candidate);
                }
            }
            if (cursorEpoch >= maxTargetEpoch) {
                break;
            }
            List<LinkOption> options = provider.optionsFor(cursorEpoch, cursorCheckpoint);
            if (options == null || options.isEmpty()) {
                break;
            }
            List<LinkOption> sorted = new ArrayList<>(options);
            sorted.sort(Comparator.comparingLong((LinkOption o) -> o.targetEpoch).reversed()
                    .thenComparing(o -> o.targetCheckpoint == null ? ""
                            : o.targetCheckpoint.toString()));
            List<LinkOption> candidates = new ArrayList<>();
            List<BridgeCheckpointCertificate> candidateCerts = new ArrayList<>();
            List<Integer> candidateBytes = new ArrayList<>();
            for (LinkOption option : sorted) {
                if (option.targetEpoch <= cursorEpoch || option.targetEpoch > maxTargetEpoch) {
                    continue;
                }
                BridgeCheckpointCertificate cert = option.saved;
                if (cert == null) {
                    cert = buildLinkCertificate(sourceChainId, option.sourceEpoch,
                            option.sourceCheckpoint, option.targetEpoch, option.targetCheckpoint,
                            params, store, true);
                }
                if (cert == null) {
                    continue;
                }
                int bytes = cert.toByteArray().length + 4;
                if (size + bytes > budget || chain.size() + 1 > MAX_CERTIFICATES) {
                    continue;
                }
                candidates.add(option);
                candidateCerts.add(cert);
                candidateBytes.add(bytes);
            }
            if (candidates.isEmpty()) {
                break;
            }
            // Prefer the furthest hop whose target can itself be finalized
            // within the remaining budget; otherwise follow the furthest hop
            // so a later hop may still reach a finalizable checkpoint.
            int chosenIndex = 0;
            for (int i = 0; i < candidates.size(); i++) {
                LinkOption option = candidates.get(i);
                BridgeCheckpointCertificate nextFinality = consecutiveLink(sourceChainId,
                        option.targetEpoch, option.targetCheckpoint, provider,
                        params, store);
                if (nextFinality == null) {
                    continue;
                }
                int finalityBytes = nextFinality.toByteArray().length + 4;
                if (size + candidateBytes.get(i) + finalityBytes <= budget
                        && chain.size() + 2 <= MAX_CERTIFICATES) {
                    chosenIndex = i;
                    break;
                }
            }
            LinkOption chosen = candidates.get(chosenIndex);
            chain.add(candidateCerts.get(chosenIndex));
            size += candidateBytes.get(chosenIndex);
            cursorEpoch = chosen.targetEpoch;
            cursorCheckpoint = chosen.targetCheckpoint;
        }
        if (best == null) {
            throw new BridgeLightClientException(
                    "no verifiable bridge link chain from epoch " + fromEpoch
                            + " within the proof budget");
        }
        return best;
    }

    private static BridgeCheckpointCertificate consecutiveLink(String sourceChainId,
            long epoch, Sha256Hash checkpoint, LinkProvider provider,
            NetworkParameters params, BlockStoreInterface store) throws Exception {
        List<LinkOption> options = provider.optionsFor(epoch, checkpoint);
        if (options == null) {
            return null;
        }
        for (LinkOption option : options) {
            if (option.targetEpoch != epoch + 1) {
                continue;
            }
            BridgeCheckpointCertificate cert = option.saved;
            if (cert == null) {
                cert = buildLinkCertificate(sourceChainId, epoch, checkpoint,
                        option.targetEpoch, option.targetCheckpoint, params, store, true);
            }
            if (cert != null) {
                return cert;
            }
        }
        return null;
    }

    private static int encodedSize(List<BridgeCheckpointCertificate> chain) {
        int size = 0;
        for (BridgeCheckpointCertificate cert : chain) {
            size += cert.toByteArray().length + 4;
        }
        return size;
    }

    /**
     * Builds the sequential certificate chain that justifies and then FINALIZES
     * {@code targetEpoch}: a path from the receiver's trusted state to the
     * target checkpoint plus a finality link from targetEpoch to a later epoch.
     */
    public static List<BridgeCheckpointCertificate> buildCertificateChain(String sourceChainId,
            long fromEpoch, Sha256Hash fromCheckpoint, long targetEpoch, NetworkParameters params,
            BlockStoreInterface store) throws Exception {
        if (sourceChainId == null || params == null || store == null) {
            throw new BridgeLightClientException("missing certificate chain context");
        }
        if (fromEpoch < 0 || targetEpoch < fromEpoch) {
            throw new BridgeLightClientException("invalid certificate chain epoch range");
        }
        if (targetEpoch - fromEpoch > MAX_CERTIFICATES) {
            throw new BridgeLightClientException(
                    "bridge certificate chain exceeds " + MAX_CERTIFICATES + " epochs");
        }
        if (fromEpoch == 0 && fromCheckpoint == null) {
            fromCheckpoint = BridgeLightClientCommitments.genesisCheckpointHash(store, params);
        }
        if (fromCheckpoint == null) {
            throw new BridgeLightClientException("trusted checkpoint is required");
        }
        Sha256Hash targetCheckpoint = checkpointHashAtEpoch(store, params, targetEpoch);
        if (targetCheckpoint == null) {
            throw new BridgeLightClientException(
                    "target bridge checkpoint unavailable at epoch " + targetEpoch);
        }
        List<AttestationData> attestations = allAttestations(store);
        LinkProvider provider = new LinkProvider(sourceChainId, store, attestations);
        List<BridgeCheckpointCertificate> path = findPath(sourceChainId, fromEpoch,
                fromCheckpoint, targetEpoch, targetCheckpoint, params, store, provider);
        if (path == null) {
            throw new BridgeLightClientException(
                    "no verifiable bridge link chain from epoch " + fromEpoch
                            + " to epoch " + targetEpoch);
        }
        BridgeCheckpointCertificate finality = findFinalityLink(sourceChainId, targetEpoch,
                targetCheckpoint, params, store, provider);
        if (finality == null) {
            throw new BridgeLightClientException(
                    "checkpoint epoch " + targetEpoch
                            + " is justified but has no finality link yet");
        }
        List<BridgeCheckpointCertificate> chain = new ArrayList<>(path);
        chain.add(finality);
        if (chain.size() > MAX_CERTIFICATES + 1) {
            throw new BridgeLightClientException(
                    "bridge certificate chain exceeds " + MAX_CERTIFICATES + " epochs");
        }
        int size = encodedSize(chain);
        if (size > MAX_CERTIFICATE_CHAIN_BYTES) {
            throw new BridgeLightClientException(
                    "bridge certificate chain size " + size + " exceeds the proof budget "
                            + MAX_CERTIFICATE_CHAIN_BYTES + "; split the update");
        }
        return chain;
    }

    /**
     * Persisted-size-bounded link capture (C2): builds and stores every link
     * that currently has a supermajority, so votes can be pruned without
     * losing the certificates needed to advance later.
     */
    public static int captureLinkCertificates(String sourceChainId, NetworkParameters params,
            BlockStoreInterface store) {
        if (sourceChainId == null || params == null || store == null) {
            return 0;
        }
        int saved = 0;
        try {
            Set<String> groups = new HashSet<>();
            for (AttestationData att : allAttestations(store)) {
                if (att.getSourceEpoch() < 0 || att.getSourceCheckpoint() == null
                        || att.getTargetEpoch() <= att.getSourceEpoch()
                        || att.getTargetCheckpoint() == null) {
                    continue;
                }
                String key = att.getSourceEpoch() + ":" + att.getSourceCheckpoint() + "->"
                        + att.getTargetEpoch() + ":" + att.getTargetCheckpoint();
                if (!groups.add(key)) {
                    continue;
                }
                if (savedCertificateExists(sourceChainId, att.getSourceEpoch(),
                        att.getSourceCheckpoint(), att.getTargetEpoch(),
                        att.getTargetCheckpoint(), store)) {
                    continue;
                }
                try {
                    BridgeCheckpointCertificate cert = buildLinkCertificate(sourceChainId,
                            att.getSourceEpoch(), att.getSourceCheckpoint(),
                            att.getTargetEpoch(), att.getTargetCheckpoint(), params, store, true);
                    if (cert != null) {
                        saved++;
                    }
                } catch (Exception e) {
                    // target state or validator set not ready yet; log so a
                    // permanent failure is not silent
                    org.slf4j.LoggerFactory.getLogger(BridgeProofService.class)
                            .warn("Cannot capture bridge link {} -> {}: {}",
                                    att.getSourceEpoch(), att.getTargetEpoch(), e.getMessage());
                }
            }
            pruneSavedCertificates(sourceChainId, params, store);
        } catch (Exception e) {
            // best-effort capture; the anchor/proof path retries
            org.slf4j.LoggerFactory.getLogger(BridgeProofService.class)
                    .warn("Bridge link certificate capture failed: {}", e.getMessage());
        }
        return saved;
    }

    /**
     * F3a: called before persisted attestations are pruned. Captures every
     * supermajority link certificate first and returns the minimum slot of any
     * link that could not be captured but still has a certifiable bridge
     * sidecar supermajority, so the caller retains those votes and logs an
     * alert instead of losing the link permanently.
     *
     * <p>H1 (2026-12-25 review): votes without a valid bridge sidecar still
     * count for consensus finality, but a link that lacks a bridge sidecar
     * supermajority can never become a light-client certificate. Its votes
     * used to be retained forever whenever the voting quorum existed. Such a
     * link is now alerted and its votes are allowed to prune.</p>
     */
    public static long captureLinkCertificatesBeforePrune(String sourceChainId,
            NetworkParameters params, BlockStoreInterface store, long currentSlot,
            long defaultPruneBeforeSlot) {
        if (sourceChainId == null || params == null || store == null
                || !params.isBridgeLightClientEnabled()) {
            return Long.MAX_VALUE;
        }
        long retainFrom = Long.MAX_VALUE;
        try {
            Map<String, List<AttestationData>> groups = new LinkedHashMap<>();
            for (AttestationData att : parseAllAttestations(persistedAttestations(store))) {
                if (att.getSourceEpoch() < 0 || att.getSourceCheckpoint() == null
                        || att.getTargetEpoch() <= att.getSourceEpoch()
                        || att.getTargetCheckpoint() == null) {
                    continue;
                }
                String key = att.getSourceEpoch() + ":" + att.getSourceCheckpoint() + "->"
                        + att.getTargetEpoch() + ":" + att.getTargetCheckpoint();
                groups.computeIfAbsent(key, k -> new ArrayList<>()).add(att);
            }
            for (Map.Entry<String, List<AttestationData>> group : groups.entrySet()) {
                List<AttestationData> votes = group.getValue();
                if (votes.isEmpty()) {
                    continue;
                }
                AttestationData first = votes.get(0);
                if (savedCertificateExists(sourceChainId, first.getSourceEpoch(),
                        first.getSourceCheckpoint(), first.getTargetEpoch(),
                        first.getTargetCheckpoint(), store)) {
                    continue;
                }
                BridgeCheckpointCertificate cert = null;
                String failure = null;
                try {
                    cert = buildLinkCertificate(sourceChainId, first.getSourceEpoch(),
                            first.getSourceCheckpoint(), first.getTargetEpoch(),
                            first.getTargetCheckpoint(), params, store, true);
                } catch (Exception e) {
                    failure = e.getMessage();
                }
                if (cert != null) {
                    continue;
                }
                boolean quorum;
                try {
                    quorum = groupHasSupermajority(first.getSourceEpoch(),
                            first.getSourceCheckpoint(), votes, params, store);
                } catch (Exception unavailableSet) {
                    // Cannot prove the link is not a supermajority: retain.
                    quorum = true;
                }
                if (!quorum) {
                    continue;
                }
                BridgeQuorum bridgeQuorum = bridgeSidecarQuorum(sourceChainId,
                        first.getSourceEpoch(), first.getSourceCheckpoint(),
                        first.getTargetEpoch(), first.getTargetCheckpoint(),
                        votes, params, store);
                if (bridgeQuorum == BridgeQuorum.NO || bridgeQuorum == BridgeQuorum.PERMANENT) {
                    org.slf4j.LoggerFactory.getLogger(BridgeProofService.class).warn(
                            "ALERT: bridge link {} has a voting supermajority but no valid "
                                    + "capturable bridge checkpoint sidecar supermajority{}; "
                                    + "not retaining its votes past the prune floor (current "
                                    + "slot {}, default prune floor {})",
                            group.getKey(),
                            failure == null ? "" : " (" + failure + ")",
                            currentSlot, defaultPruneBeforeSlot);
                    continue;
                }
                long minSlot = Long.MAX_VALUE;
                for (AttestationData vote : votes) {
                    if (vote.getSlot() >= 0 && vote.getSlot() < minSlot) {
                        minSlot = vote.getSlot();
                    }
                }
                if (minSlot != Long.MAX_VALUE) {
                    org.slf4j.LoggerFactory.getLogger(BridgeProofService.class).warn(
                            "ALERT: bridge link {} has a supermajority but no captured "
                                    + "certificate{}; retaining its votes from slot {} "
                                    + "(current slot {}, default prune floor {})",
                            group.getKey(),
                            failure == null ? "" : " (" + failure + ")",
                            minSlot, currentSlot, defaultPruneBeforeSlot);
                    retainFrom = Math.min(retainFrom, minSlot);
                }
            }
            pruneSavedCertificates(sourceChainId, params, store);
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(BridgeProofService.class).warn(
                    "ALERT: capturing bridge link certificates before prune failed; "
                            + "retaining this pass's attestations: {}", e.getMessage());
            return 0L;
        }
        return retainFrom;
    }

    /**
     * Item 2 retention rule (2026-12-26 review): link certificates used to be
     * appended forever with no deletion. Keep the union of a deterministic
     * furthest-advancing saved-link path from every recent trusted state
     * (current, verified history and the genesis bootstrap exposed by
     * {@link BridgeLightClientStore#recentTrustedStates}) so catch-up from the
     * oldest supported state always has a path; delete every other certificate
     * row for this chain. When no trusted state is readable yet, keep only the
     * newest {@value #MAX_RETAINED_CERTIFICATES} rows so storage stays bounded.
     *
     * @return number of certificate rows deleted
     */
    public static int pruneSavedCertificates(String sourceChainId, NetworkParameters params,
            BlockStoreInterface store) {
        if (sourceChainId == null || store == null) {
            return 0;
        }
        String prefix = CERTIFICATE_PREFIX + sourceChainId + ":";
        Set<String> keys = new LinkedHashSet<>();
        try {
            Set<String> keyRows = store.getPosStateKeysByServicePrefix(CERTIFICATE_SERVICE,
                    prefix);
            if (keyRows != null) {
                keys.addAll(keyRows);
            } else {
                Map<String, byte[]> rows = store.getPosStateByServicePrefix(CERTIFICATE_SERVICE,
                        prefix);
                if (rows != null) {
                    keys.addAll(rows.keySet());
                }
            }
        } catch (Exception unreadable) {
            return 0;
        }
        if (keys.isEmpty()) {
            return 0;
        }
        Map<String, SavedLink> links = new LinkedHashMap<>();
        Map<String, List<SavedLink>> bySource = new HashMap<>();
        for (String key : keys) {
            SavedLink link = parseSavedLinkKey(key, prefix);
            if (link == null) {
                continue;
            }
            links.put(key, link);
            bySource.computeIfAbsent(link.sourceStateKey(), k -> new ArrayList<>()).add(link);
        }
        if (links.isEmpty()) {
            return 0;
        }
        for (List<SavedLink> options : bySource.values()) {
            options.sort(Comparator
                    .comparingLong((SavedLink l) -> l.targetEpoch).reversed()
                    .thenComparing(l -> l.targetCheckpoint == null ? ""
                            : l.targetCheckpoint.toString()));
        }
        Set<String> keep = new HashSet<>();
        List<BridgeLightClientState> trusted = new ArrayList<>();
        if (params != null) {
            try {
                trusted.addAll(BridgeLightClientStore.recentTrustedStates(sourceChainId, params,
                        store, BridgeLightClientStore.MAX_RECENT_TRUSTED_STATES));
            } catch (Exception ignoredTrusted) {
                // fall through to the bounded newest-rows fallback
            }
        }
        for (BridgeLightClientState state : trusted) {
            if (state == null || state.getCheckpointHash() == null) {
                continue;
            }
            long epoch = state.getEpoch();
            Sha256Hash checkpoint = state.getCheckpointHash();
            Set<String> visited = new HashSet<>();
            while (visited.add(epoch + ":" + checkpoint)) {
                if (keep.size() >= MAX_RETAINED_CERTIFICATES) {
                    break;
                }
                List<SavedLink> options = bySource.get(epoch + ":" + checkpoint);
                if (options == null || options.isEmpty()) {
                    break;
                }
                // Prefer the furthest hop that can itself advance (or has a
                // consecutive finality link), so the retained path stays
                // usable for catch-up rather than ending on a dead link.
                SavedLink chosen = null;
                for (SavedLink option : options) {
                    if (option.targetEpoch <= epoch) {
                        continue;
                    }
                    if (chosen == null) {
                        // Furthest advancing hop is the fallback when no hop
                        // has a continuation of its own.
                        chosen = option;
                    }
                    boolean targetContinues = bySource.containsKey(option.targetStateKey());
                    boolean targetFinality = hasSavedTarget(bySource.get(option.targetStateKey()),
                            option.targetEpoch + 1);
                    if (targetContinues || targetFinality) {
                        chosen = option;
                        break;
                    }
                }
                if (chosen == null) {
                    break;
                }
                keep.add(chosen.key);
                epoch = chosen.targetEpoch;
                checkpoint = chosen.targetCheckpoint;
            }
        }
        if (keep.isEmpty()) {
            List<SavedLink> newest = new ArrayList<>(links.values());
            newest.sort(Comparator
                    .comparingLong((SavedLink l) -> l.targetEpoch).reversed()
                    .thenComparing(l -> l.key));
            for (SavedLink link : newest) {
                if (keep.size() >= MAX_RETAINED_CERTIFICATES) {
                    break;
                }
                keep.add(link.key);
            }
        }
        int deleted = 0;
        for (String key : links.keySet()) {
            if (keep.contains(key)) {
                continue;
            }
            try {
                store.deletePosState(CERTIFICATE_SERVICE, key);
                deleted++;
            } catch (Exception ignoredDelete) {
                // keep pruning the remaining rows
            }
        }
        return deleted;
    }

    private static boolean hasSavedTarget(List<SavedLink> options, long targetEpoch) {
        if (options == null) {
            return false;
        }
        for (SavedLink option : options) {
            if (option.targetEpoch == targetEpoch) {
                return true;
            }
        }
        return false;
    }

    private static final class SavedLink {
        final String key;
        final long sourceEpoch;
        final Sha256Hash sourceCheckpoint;
        final long targetEpoch;
        final Sha256Hash targetCheckpoint;

        SavedLink(String key, long sourceEpoch, Sha256Hash sourceCheckpoint, long targetEpoch,
                Sha256Hash targetCheckpoint) {
            this.key = key;
            this.sourceEpoch = sourceEpoch;
            this.sourceCheckpoint = sourceCheckpoint;
            this.targetEpoch = targetEpoch;
            this.targetCheckpoint = targetCheckpoint;
        }

        String sourceStateKey() {
            return sourceEpoch + ":" + sourceCheckpoint;
        }

        String targetStateKey() {
            return targetEpoch + ":" + targetCheckpoint;
        }
    }

    private static SavedLink parseSavedLinkKey(String key, String prefix) {
        if (key == null || !key.startsWith(prefix)) {
            return null;
        }
        String[] parts = key.substring(prefix.length()).split(":", 4);
        if (parts.length != 4 || parts[0].isEmpty() || parts[2].isEmpty()
                || parts[1].length() != 64 || parts[3].length() != 64) {
            return null;
        }
        try {
            return new SavedLink(key, Long.parseLong(parts[0]), Sha256Hash.wrap(parts[1]),
                    Long.parseLong(parts[2]), Sha256Hash.wrap(parts[3]));
        } catch (Exception malformed) {
            return null;
        }
    }

    private enum BridgeQuorum { YES, NO, UNKNOWN, PERMANENT }

    /**
     * Whether {@code votes} contain a strict supermajority of VALID bridge
     * checkpoint sidecar signatures over the link digest. {@link
     * BridgeQuorum#UNKNOWN} means the target boundary data needed to verify
     * the sidecars is not readable on this node; callers keep the conservative
     * retention behaviour in that case.
     */
    private static BridgeQuorum bridgeSidecarQuorum(String sourceChainId, long sourceEpoch,
            Sha256Hash sourceCheckpoint, long targetEpoch, Sha256Hash targetCheckpoint,
            List<AttestationData> votes, NetworkParameters params, BlockStoreInterface store) {
        long slots = params.getSlotsPerEpoch();
        // H1 (2026-12-25 review): a checkpoint with a different canonical
        // reward at its height is provably non-canonical (for example orphaned
        // by a reorg). That is permanent: retaining its votes forever would
        // pin the global prune floor and block pruning every later vote.
        long targetHeight = BridgeLightClientCommitments.checkpointChainlength(targetEpoch, slots);
        if (targetHeight <= 0) {
            return BridgeQuorum.PERMANENT;
        }
        try {
            TXReward canonical = store.getRewardConfirmedAtHeight(targetHeight);
            if (canonical != null && canonical.getBlockHash() != null
                    && !targetCheckpoint.equals(canonical.getBlockHash())) {
                return BridgeQuorum.PERMANENT;
            }
            if (sourceEpoch > 0) {
                long sourceHeight = BridgeLightClientCommitments
                        .checkpointChainlength(sourceEpoch, slots);
                if (sourceHeight > 0) {
                    TXReward sourceCanonical =
                            store.getRewardConfirmedAtHeight(sourceHeight);
                    if (sourceCanonical != null && sourceCanonical.getBlockHash() != null
                            && !sourceCheckpoint.equals(sourceCanonical.getBlockHash())) {
                        return BridgeQuorum.PERMANENT;
                    }
                }
            }
        } catch (Exception unavailableTarget) {
            return BridgeQuorum.UNKNOWN;
        }
        BridgeLightClientCommitments.CheckpointFields fields;
        try {
            fields = BridgeLightClientCommitments.fieldsForBoundary(store, params, targetEpoch,
                    targetCheckpoint);
        } catch (Exception unavailable) {
            return BridgeQuorum.UNKNOWN;
        }
        if (fields == null) {
            return classifyMissingBoundary(store, params, targetEpoch, targetCheckpoint,
                    slots, targetHeight);
        }
        try {
            if (fields.getActiveValidators() == null || fields.getActiveValidators().isEmpty()) {
                return BridgeQuorum.UNKNOWN;
            }
            if (fields.getActiveValidators().size() > MAX_SUPPORTED_VALIDATORS) {
                return BridgeQuorum.PERMANENT;
            }
            ValidatorSetSnapshot previousSet = validatorSetAtCheckpoint(store, params,
                    sourceEpoch, sourceCheckpoint);
            if (previousSet == null) {
                return BridgeQuorum.UNKNOWN;
            }
            if (previousSet.getValidators() == null
                    || previousSet.getValidators().size() > MAX_SUPPORTED_VALIDATORS) {
                return BridgeQuorum.PERMANENT;
            }
            Sha256Hash digest = BridgeCheckpointDigest.signingDigest(sourceChainId,
                    sourceEpoch, sourceCheckpoint, targetEpoch, targetCheckpoint,
                    fields.getValidatorSetHash(), fields.getConfirmedBlocksRoot());
            Set<String> seen = new HashSet<>();
            BigInteger signed = BigInteger.ZERO;
            for (AttestationData vote : votes) {
                if (vote == null || vote.getValidatorPubkey() == null) {
                    continue;
                }
                String pubHex = Utils.HEX.encode(vote.getValidatorPubkey());
                if (seen.contains(pubHex)) {
                    continue;
                }
                ValidatorSetSnapshot.Validator validator =
                        previousSet.find(vote.getValidatorPubkey());
                if (validator == null) {
                    continue;
                }
                byte[] sig = vote.getBridgeCheckpointSignature();
                if (sig == null || sig.length == 0) {
                    continue;
                }
                try {
                    if (!PQScriptUtils.verifyPQ(vote.getValidatorPubkey(), sig, digest)) {
                        continue;
                    }
                } catch (Exception invalidSignature) {
                    continue;
                }
                // H1: only a verified signature claims this validator.
                seen.add(pubHex);
                signed = signed.add(validator.getWeight());
            }
            return previousSet.hasSupermajority(signed) ? BridgeQuorum.YES : BridgeQuorum.NO;
        } catch (Exception unavailableSet) {
            return BridgeQuorum.UNKNOWN;
        }
    }

    /**
     * Distinguishes a temporarily unreadable checkpoint boundary from a
     * target accompanied by a persisted, provably non-canonical header or
     * validator commitment. Unsupported validator-set sizes are permanent
     * too: no certificate can ever fit the proof budget.
     */
    private static BridgeQuorum classifyMissingBoundary(BlockStoreInterface store,
            NetworkParameters params, long targetEpoch, Sha256Hash targetCheckpoint,
            long slots, long targetHeight) {
        try {
            Block boundary = store.get(targetCheckpoint);
            if (boundary == null) {
                return BridgeQuorum.UNKNOWN;
            }
            if (boundary.getTransactions() == null || boundary.getTransactions().isEmpty()) {
                return BridgeQuorum.PERMANENT;
            }
            RewardInfo rewardInfo;
            try {
                rewardInfo = new RewardInfo().parseChecked(
                        boundary.getTransactions().get(0).getData());
            } catch (Exception malformed) {
                return BridgeQuorum.PERMANENT;
            }
            if (rewardInfo == null || rewardInfo.getChainlength() != targetHeight) {
                return BridgeQuorum.PERMANENT;
            }
            Sha256Hash prevReward = rewardInfo.getPrevRewardHash();
            List<StakeRecord> active = BridgeLightClientCommitments
                    .activeValidatorsForBoundary(store, targetEpoch, prevReward, targetHeight);
            if (active == null || active.isEmpty()) {
                // Stake rows might simply not be loaded yet: temporary gap.
                return BridgeQuorum.UNKNOWN;
            }
            if (active.size() > MAX_SUPPORTED_VALIDATORS) {
                return BridgeQuorum.PERMANENT;
            }
            Sha256Hash setHash = BridgeValidatorSetCommitment.hashStakeRecords(active);
            if (rewardInfo.getValidatorSetHash() != null
                    && !rewardInfo.getValidatorSetHash().equals(setHash)) {
                return BridgeQuorum.PERMANENT;
            }
            return BridgeQuorum.UNKNOWN;
        } catch (Exception unreadable) {
            return BridgeQuorum.UNKNOWN;
        }
    }

    private static boolean groupHasSupermajority(long sourceEpoch, Sha256Hash sourceCheckpoint,
            List<AttestationData> votes, NetworkParameters params, BlockStoreInterface store)
            throws Exception {
        ValidatorSetSnapshot previousSet = validatorSetAtCheckpoint(store, params,
                sourceEpoch, sourceCheckpoint);
        Set<String> seen = new HashSet<>();
        BigInteger signed = BigInteger.ZERO;
        for (AttestationData vote : votes) {
            if (vote == null || vote.getValidatorPubkey() == null) {
                continue;
            }
            String pubHex = Utils.HEX.encode(vote.getValidatorPubkey());
            if (!seen.add(pubHex)) {
                continue;
            }
            ValidatorSetSnapshot.Validator validator = previousSet.find(vote.getValidatorPubkey());
            if (validator != null) {
                signed = signed.add(validator.getWeight());
            }
        }
        return previousSet.hasSupermajority(signed);
    }

    /**
     * Builds a self-contained proof for one L0 lock block. The block must be
     * included in the confirmed-block root of the finalized checkpoint E, and
     * the certificate chain carries the finality link E -> F proving E final.
     */
    public static BridgeProofBundle buildProofBundle(String sourceChainId, long fromEpoch,
            Sha256Hash fromCheckpoint, long targetEpoch, Sha256Hash lockBlockHash,
            int transactionIndex, NetworkParameters params, BlockStoreInterface store)
            throws Exception {
        if (lockBlockHash == null || transactionIndex < 0) {
            throw new BridgeLightClientException("invalid lock block proof request");
        }
        BridgeLightClientCommitments.CheckpointFields fields =
                BridgeLightClientCommitments.fieldsForBoundary(store, params, targetEpoch, null);
        if (fields == null) {
            throw new BridgeLightClientException(
                    "target bridge checkpoint unavailable at epoch " + targetEpoch);
        }
        List<BridgeCheckpointCertificate> certificates = buildCertificateChain(sourceChainId,
                fromEpoch, fromCheckpoint, targetEpoch, params, store);
        Block block = store.get(lockBlockHash);
        if (block == null || block.getTransactions() == null
                || transactionIndex >= block.getTransactions().size()) {
            throw new BridgeLightClientException(
                    "lock block/transaction unavailable: " + lockBlockHash);
        }
        Sha256Hash blockHash = block.getHash();
        List<Sha256Hash> confirmedHashes = BridgeLightClientCommitments.confirmedBlocksAt(
                store, fields.getCheckpointBlock(), fields.getEpoch() * params.getSlotsPerEpoch());
        if (!fields.getConfirmedBlocksRoot().equals(
                MerkleProof.computeRoot(confirmedHashes))) {
            throw new BridgeLightClientException(
                    "checkpoint confirmed-block list does not match its committed root");
        }
        MerkleProof blockProof;
        try {
            blockProof = MerkleProof.buildProofFor(confirmedHashes, blockHash);
        } catch (Exception missing) {
            throw new BridgeLightClientException(
                    "lock block is not in the checkpoint confirmed-block root: " + blockHash);
        }
        List<Sha256Hash> leaves = new ArrayList<>();
        for (Transaction tx : block.getTransactions()) {
            leaves.add(tx.getWitnessHash());
        }
        BlockMerkleProof txProof = BlockMerkleProof.build(leaves, transactionIndex);
        return new BridgeProofBundle(sourceChainId, targetEpoch,
                fields.getCheckpointBlock(), fields.getConfirmedBlocksRoot(), certificates,
                block.bitcoinSerialize(), transactionIndex, txProof, blockProof);
    }

    /**
     * C2/C3 (latest review): builds a lock proof to the furthest finalized
     * checkpoint that fits both the certificate budget and the full 1 MiB
     * issuance transaction (hex-encoded bundle + JSON + proofs + lock block).
     */
    public static BridgeProofBundle buildProofBundleChoosingTarget(String sourceChainId,
            long fromEpoch, Sha256Hash fromCheckpoint, long maxTargetEpoch,
            Sha256Hash lockBlockHash, int transactionIndex, NetworkParameters params,
            BlockStoreInterface store) throws Exception {
        if (lockBlockHash == null || transactionIndex < 0) {
            throw new BridgeLightClientException("invalid lock block proof request");
        }
        Block block = store.get(lockBlockHash);
        if (block == null || block.getTransactions() == null
                || transactionIndex >= block.getTransactions().size()) {
            throw new BridgeLightClientException(
                    "lock block/transaction unavailable: " + lockBlockHash);
        }
        byte[] blockBytes = block.bitcoinSerialize();
        // The bundle is hex-encoded in the issuance JSON, so the raw bundle may
        // use at most about half the transaction cap after JSON/proof framing.
        long halfCap = (NetworkParameters.MAX_TX_BYTES - 16L * 1024L) / 2L;
        int certBudget = (int) Math.min(MAX_CERTIFICATE_CHAIN_BYTES,
                halfCap - blockBytes.length - 8L * 1024L);
        if (certBudget <= 0) {
            throw new BridgeLightClientException(
                    "lock block is too large for a bridge proof transaction: "
                            + blockBytes.length + " bytes");
        }
        FurthestChain furthest = buildFurthestCertificateChain(sourceChainId, fromEpoch,
                fromCheckpoint, maxTargetEpoch, params, store, certBudget);
        long targetEpoch = furthest.getFinalizedEpoch();
        BridgeLightClientCommitments.CheckpointFields fields =
                BridgeLightClientCommitments.fieldsForBoundary(store, params, targetEpoch,
                        furthest.getFinalizedCheckpoint());
        if (fields == null) {
            throw new BridgeLightClientException(
                    "target bridge checkpoint unavailable at epoch " + targetEpoch);
        }
        Sha256Hash blockHash = block.getHash();
        List<Sha256Hash> confirmedHashes = BridgeLightClientCommitments.confirmedBlocksAt(
                store, fields.getCheckpointBlock(), fields.getEpoch() * params.getSlotsPerEpoch());
        if (!fields.getConfirmedBlocksRoot().equals(
                MerkleProof.computeRoot(confirmedHashes))) {
            throw new BridgeLightClientException(
                    "checkpoint confirmed-block list does not match its committed root");
        }
        MerkleProof blockProof;
        try {
            blockProof = MerkleProof.buildProofFor(confirmedHashes, blockHash);
        } catch (Exception missing) {
            throw new BridgeLightClientException(
                    "lock block is not in the finalized checkpoint confirmed-block root: "
                            + blockHash + "; advance the light-client state first");
        }
        List<Sha256Hash> leaves = new ArrayList<>();
        for (Transaction tx : block.getTransactions()) {
            leaves.add(tx.getWitnessHash());
        }
        BlockMerkleProof txProof = BlockMerkleProof.build(leaves, transactionIndex);
        BridgeProofBundle bundle = new BridgeProofBundle(sourceChainId, targetEpoch,
                fields.getCheckpointBlock(), fields.getConfirmedBlocksRoot(),
                furthest.getCertificates(), blockBytes, transactionIndex, txProof, blockProof);
        long txBound = (long) bundle.toByteArray().length * 2L + 8L * 1024L;
        if (txBound > NetworkParameters.MAX_TX_BYTES) {
            throw new BridgeLightClientException(
                    "bridge proof bundle does not fit the issuance transaction cap");
        }
        return bundle;
    }

    /**
     * C2 (latest review): builds a standalone light-client update to the
     * furthest finalized checkpoint reachable within the certificate budget.
     */
    public static BridgeLightClientUpdate buildLightClientUpdate(String sourceChainId,
            long fromEpoch, Sha256Hash fromCheckpoint, long maxTargetEpoch,
            NetworkParameters params, BlockStoreInterface store) throws Exception {
        FurthestChain furthest = buildFurthestCertificateChain(sourceChainId, fromEpoch,
                fromCheckpoint, maxTargetEpoch, params, store, MAX_CERTIFICATE_CHAIN_BYTES);
        long targetEpoch = furthest.getFinalizedEpoch();
        BridgeLightClientCommitments.CheckpointFields fields =
                BridgeLightClientCommitments.fieldsForBoundary(store, params, targetEpoch,
                        furthest.getFinalizedCheckpoint());
        if (fields == null) {
            throw new BridgeLightClientException(
                    "target bridge checkpoint unavailable at epoch " + targetEpoch);
        }
        return new BridgeLightClientUpdate(sourceChainId, targetEpoch,
                fields.getCheckpointBlock(), fields.getConfirmedBlocksRoot(),
                furthest.getCertificates());
    }
}
