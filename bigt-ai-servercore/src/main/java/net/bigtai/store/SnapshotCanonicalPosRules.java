package net.bigtai.store;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongFunction;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.AncestryFold;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.InactivityLeakMath;
import net.bigtai.server.service.StakeService;
import net.bigtai.utils.Json;
import net.bigtai.state.SnapshotConstants;

/**
 * Canonical A.7 membership/canonicalization rules for Include {@code pos_state}
 * services and stake lifecycle derivation.
 *
 * <p>Every rule is evaluated from the committed ancestry fold (facts and
 * retained block data), never from node-local mutable rows. Missing ancestry
 * data returns {@link Decision#DEFER}; rows proven off-ancestry or superseded
 * return {@link Decision#EXCLUDE}. Malformed key/value shapes fail closed by
 * throwing {@link SnapshotStateCollector.FailClosedException}.</p>
 */
final class SnapshotCanonicalPosRules {

    enum Decision {
        INCLUDE, EXCLUDE, FLOOR, DEFER
    }

    record Result(Decision decision, String reason) {
        static Result included() {
            return new Result(Decision.INCLUDE, null);
        }

        static Result excluded() {
            return new Result(Decision.EXCLUDE, null);
        }

        /**
         * The referenced pre-floor fact is outside the windowed ancestry fold
         * of a verified floor. The canonical leaf is authenticated against the
         * floor membership image by the caller (R21) instead of being dropped
         * as off-ancestry.
         */
        static Result floorBaseline() {
            return new Result(Decision.FLOOR, null);
        }

        static Result deferred(String reason) {
            return new Result(Decision.DEFER,
                    reason == null || reason.isBlank() ? "canonical-pos-rule-deferred" : reason);
        }

        boolean include() {
            return decision == Decision.INCLUDE;
        }

        boolean exclude() {
            return decision == Decision.EXCLUDE;
        }

        boolean floor() {
            return decision == Decision.FLOOR;
        }

        boolean defer() {
            return decision == Decision.DEFER;
        }
    }

    /** Whether a legacy ledger key is suppressed by an on-ancestry branch row. */
    enum LegacyBranchState {
        NONE, ON_ANCESTRY, DEFER
    }

    /** Availability of an authenticated pre-floor baseline stake row. */
    enum BaselineAvailability {
        AUTHENTICATED, ABSENT, DEFERRED
    }

    /**
     * Result of resolving a validator's pre-floor {@code stake_deposits}
     * baseline against the verified floor membership image. Only
     * {@link BaselineAvailability#AUTHENTICATED} carries a usable
     * {@link StakeRecord}; the other states fail closed.
     */
    record BaselineStake(BaselineAvailability availability, StakeRecord record, String reason) {
        static BaselineStake absent() {
            return new BaselineStake(BaselineAvailability.ABSENT, null, null);
        }

        static BaselineStake authenticated(StakeRecord record) {
            return new BaselineStake(BaselineAvailability.AUTHENTICATED, record, null);
        }

        static BaselineStake deferred(String reason) {
            return new BaselineStake(BaselineAvailability.DEFERRED, null,
                    reason == null || reason.isBlank() ? "floor-baseline-unavailable" : reason);
        }
    }

    /**
     * Resolves a pre-floor stake generation from the verified floor baseline
     * state. Implementations must authenticate the candidate baseline row
     * against the floor membership image and never fabricate a record.
     */
    interface FloorBaselineStakeResolver {
        BaselineStake resolve(String pubkeyHex);
    }

    private record GenerationResolution(Result result, StakeRecord preFloorStake) {
    }

    record ActionFact(char kind, byte[] pubkey, BigInteger amount, byte[] withdrawalCredentials,
            Sha256Hash txHash, long activation, long evaluationEpoch, long bondOutputIndex,
            byte[] randaoCommitment) {
    }

    record RandaoMap(boolean complete, Map<String, byte[]> commitments, String reason) {
    }

    enum LeakBoundaryState {
        CROSSED, NOT_CROSSED, UNAVAILABLE
    }

    record LeakBoundary(LeakBoundaryState state, Sha256Hash hash, String reason) {
        static LeakBoundary crossed(Sha256Hash hash) {
            return new LeakBoundary(LeakBoundaryState.CROSSED, hash, null);
        }

        static LeakBoundary notCrossed() {
            return new LeakBoundary(LeakBoundaryState.NOT_CROSSED, null,
                    "leak-epoch-not-crossed-at-checkpoint");
        }

        static LeakBoundary unavailable(String reason) {
            return new LeakBoundary(LeakBoundaryState.UNAVAILABLE, null,
                    reason == null || reason.isBlank() ? "leak-boundary-unavailable" : reason);
        }
    }

    private final BlockStoreInterface store;
    private final NetworkParameters params;
    private final Sha256Hash checkpoint;
    private final long chainlength;
    private final long slotsPerEpoch;
    private final Function<Sha256Hash, String> headerType;
    private final Function<Sha256Hash, Long> headerChainlength;
    private final Long floorCheckpointChainlength;
    private final FloorBaselineStakeResolver floorStakeResolver;
    private final long expectedEraId;

    private boolean foldResolved;
    private AncestryFold foldC;
    private String foldDeferReason;
    private boolean derivedResolved;
    private AncestryFold.Derived derivedC;
    private String derivedDeferReason;
    private Map<String, Long> cPositions;
    private boolean slashingScanResolved;
    private SlashingScan slashingScan;
    private final Map<Long, LeakBoundary> leakBoundaryCache = new HashMap<>();

    /** Canonical processing outcome for one leak epoch at C (A.7). */
    enum LeakProcessingState {
        APPLIED, ABSENT, DEFER
    }

    record LeakEpochOutcome(LeakProcessingState state, String reason, Sha256Hash boundary,
            CasperService.CanonicalLeakOutcome outcome) {
        static LeakEpochOutcome absentOutcome() {
            return new LeakEpochOutcome(LeakProcessingState.ABSENT, null, null, null);
        }

        static LeakEpochOutcome deferOutcome(String reason) {
            return new LeakEpochOutcome(LeakProcessingState.DEFER,
                    reason == null || reason.isBlank() ? "leak-processing-deferred" : reason,
                    null, null);
        }

        boolean applied() {
            return state == LeakProcessingState.APPLIED;
        }

        boolean absent() {
            return state == LeakProcessingState.ABSENT;
        }

        boolean defer() {
            return state == LeakProcessingState.DEFER;
        }
    }

    private final Map<Long, LeakEpochOutcome> leakOutcomeCache = new HashMap<>();

    SnapshotCanonicalPosRules(BlockStoreInterface store, NetworkParameters params,
            SnapshotStateCollector.CheckpointContext cp, Function<Sha256Hash, String> headerType,
            Function<Sha256Hash, Long> headerChainlength, Long floorCheckpointChainlength,
            FloorBaselineStakeResolver floorStakeResolver) {
        this(store, params, cp, headerType, headerChainlength, floorCheckpointChainlength,
                floorStakeResolver, 0L);
    }

    SnapshotCanonicalPosRules(BlockStoreInterface store, NetworkParameters params,
            SnapshotStateCollector.CheckpointContext cp, Function<Sha256Hash, String> headerType,
            Function<Sha256Hash, Long> headerChainlength, Long floorCheckpointChainlength,
            FloorBaselineStakeResolver floorStakeResolver, long expectedEraId) {
        this.store = store;
        this.params = params;
        this.checkpoint = cp.checkpoint();
        this.chainlength = cp.chainlength();
        this.slotsPerEpoch = cp.slotsPerEpoch();
        this.headerType = headerType == null ? h -> null : headerType;
        this.headerChainlength = headerChainlength == null ? h -> null : headerChainlength;
        this.floorCheckpointChainlength = floorCheckpointChainlength;
        this.floorStakeResolver = floorStakeResolver;
        this.expectedEraId = expectedEraId;
    }

    // ------------------------------------------------------------------
    // ancestry helpers
    // ------------------------------------------------------------------

    synchronized AncestryFold foldC() {
        if (!foldResolved) {
            foldResolved = true;
            try {
                foldC = AncestryFold.walkFromVerifiedFloor(checkpoint, chainlength, store, params, expectedEraId);
            } catch (TransientCheckException e) {
                foldDeferReason = "ancestry-unavailable:" + e.getMessage();
            } catch (BlockStoreException e) {
                foldDeferReason = "ancestry-unavailable:" + e.getMessage();
            } catch (RuntimeException e) {
                foldDeferReason = "ancestry-unavailable:" + e.getMessage();
            }
        }
        return foldC;
    }

    String foldDeferReason() {
        if (!foldResolved) {
            foldC();
        }
        return foldDeferReason;
    }

    synchronized AncestryFold.Derived derivedC() {
        if (!derivedResolved) {
            derivedResolved = true;
            AncestryFold fold = foldC();
            if (fold == null) {
                derivedDeferReason = foldDeferReason();
            } else {
                try {
                    derivedC = fold.derive(store);
                } catch (TransientCheckException e) {
                    derivedDeferReason = "ancestry-derive-unavailable:" + e.getMessage();
                } catch (BlockStoreException e) {
                    derivedDeferReason = "ancestry-derive-unavailable:" + e.getMessage();
                } catch (RuntimeException e) {
                    derivedDeferReason = "ancestry-derive-unavailable:" + e.getMessage();
                }
            }
        }
        return derivedC;
    }

    String derivedDeferReason() {
        if (!derivedResolved) {
            derivedC();
        }
        return derivedDeferReason;
    }

    private synchronized Map<String, Long> cPositions() {
        if (cPositions != null) {
            return cPositions;
        }
        AncestryFold fold = foldC();
        if (fold == null) {
            return null;
        }
        Map<String, Long> out = new HashMap<>();
        for (AncestryFold.Beacon b : fold.beacons()) {
            if (b == null || b.hash() == null || b.chainlength() > chainlength) {
                continue;
            }
            out.merge(hex(b.hash()), b.chainlength(), Math::min);
        }
        for (Map.Entry<Sha256Hash, Long> e : fold.confirmedBlocks().entrySet()) {
            if (e.getKey() == null || e.getValue() == null || e.getValue() > chainlength) {
                continue;
            }
            out.merge(hex(e.getKey()), e.getValue(), Math::min);
        }
        cPositions = out;
        return out;
    }

    /** Conversion for callers. */
    static Decision fromDecision(Result r) {
        return r.decision();
    }

    /** Position of {@code hash} on ancestry(C) at <= C.cl, or null; caller must check fold first. */
    Long positionOnC(Sha256Hash hash) {
        if (hash == null) {
            return null;
        }
        Map<String, Long> map = cPositions();
        if (map == null) {
            return null;
        }
        Long pos = map.get(hex(hash));
        if (pos != null && pos <= chainlength) {
            return pos;
        }
        return null;
    }

    /** On-ancestry decision for a hash at C. */
    Result onAncestry(Sha256Hash hash) {
        if (hash == null) {
            return Result.deferred("missing-ancestry-hash");
        }
        AncestryFold fold = foldC();
        if (fold == null) {
            return Result.deferred(foldDeferReason());
        }
        Long pos = positionOnC(hash);
        if (pos != null) {
            return Result.included();
        }
        // Genesis (INITIAL) is not a beacon/reference in the fold. Treat the
        // chain's reward row at chainlength 0 as on-ancestry when present.
        try {
            if (store.getRewardChainLength(hash) == 0L) {
                return Result.included();
            }
        } catch (Exception ignore) {
            // fall through to not-on-ancestry
        }
        if (floorCheckpointChainlength != null) {
            // The fold starts at the verified floor terminator and only carries
            // the R17 window below it. A block strictly above the floor that is
            // absent from the complete post-floor fold is provably off
            // ancestry; anything older/unretained may be a pre-floor ancestor
            // and is resolved by the floor membership image instead.
            Long headerCl = headerChainlength.apply(hash);
            if (headerCl != null && headerCl > floorCheckpointChainlength) {
                return Result.excluded();
            }
            return Result.floorBaseline();
        }
        return Result.excluded();
    }

    /**
     * True when a fold fact event is confirmed strictly above the verified
     * floor checkpoint, so it is not part of the floor baseline image.
     */
    private boolean confirmedAboveFloor(Sha256Hash blockHash) {
        if (blockHash == null) {
            return false;
        }
        if (floorCheckpointChainlength == null) {
            return true;
        }
        AncestryFold fold = foldC();
        if (fold == null) {
            return false;
        }
        Long confirming = fold.confirmedBlocks().get(blockHash);
        return confirming != null && confirming > floorCheckpointChainlength;
    }

    /** On-ancestry decision for a branch key's confirming beacon. */
    Result branchBeaconOnAncestry(String branchKey) {
        int sep = branchKey.indexOf(':');
        if (sep <= 0 || sep + 1 >= branchKey.length()) {
            throw new SnapshotStateCollector.FailClosedException("malformed branch key " + branchKey);
        }
        Sha256Hash beacon = parseHash(branchKey.substring(sep + 1));
        if (beacon == null) {
            throw new SnapshotStateCollector.FailClosedException("malformed branch beacon in " + branchKey);
        }
        return onAncestry(beacon);
    }

    // ------------------------------------------------------------------
    // action facts / block data
    // ------------------------------------------------------------------

    ActionFact readActionFact(Sha256Hash blockHash) {
        if (blockHash == null) {
            return null;
        }
        try {
            byte[] raw = store.getPosState("brfact", "a_" + hex(blockHash));
            if (raw == null) {
                return null;
            }
            String[] p = new String(raw, StandardCharsets.UTF_8).split("\\|", -1);
            if (p.length < 8 || p[0].isEmpty()) {
                return null;
            }
            return new ActionFact(p[0].charAt(0),
                    "-".equals(p[1]) ? null : decodeHex(p[1]),
                    new BigInteger(p[2]),
                    "-".equals(p[3]) ? null : decodeHex(p[3]),
                    "-".equals(p[4]) ? null : parseHash(p[4]),
                    Long.parseLong(p[5]), Long.parseLong(p[6]), Long.parseLong(p[7]),
                    p.length > 8 && !"-".equals(p[8]) ? decodeHex(p[8]) : null);
        } catch (SnapshotStateCollector.FailClosedException e) {
            throw e;
        } catch (TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            return null;
        }
    }

    private Block readBlock(Sha256Hash hash) {
        try {
            return store.get(hash);
        } catch (TransientCheckException e) {
            throw e;
        } catch (BlockStoreException e) {
            throw new TransientCheckException("block body is unreadable at " + hash, e);
        } catch (RuntimeException e) {
            throw new TransientCheckException("block body is unreadable at " + hash, e);
        }
    }

    private Long readExitNonceFact(Sha256Hash blockHash) {
        try {
            byte[] raw = store.getPosState("brfact", "xn_" + hex(blockHash));
            if (raw == null) {
                return null;
            }
            return Long.parseLong(new String(raw, StandardCharsets.UTF_8).trim());
        } catch (Exception e) {
            return null;
        }
    }

    private record ExitInfo(boolean available, boolean isExit, byte[] pubkey, Long nonce) {
    }

    private ExitInfo readExitBody(Sha256Hash blockHash) {
        Block block;
        try {
            block = readBlock(blockHash);
        } catch (TransientCheckException e) {
            return new ExitInfo(false, false, null, null);
        }
        if (block == null) {
            return new ExitInfo(false, false, null, null);
        }
        if (block.getBlockType() != BlockType.BLOCKTYPE_EXIT) {
            return new ExitInfo(true, false, null, null);
        }
        if (block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return new ExitInfo(true, true, null, null);
        }
        Transaction tx = block.getTransactions().get(0);
        if (!StakeService.EXIT_DATA_CLASS.equals(tx.getDataClassName()) || tx.getData() == null) {
            return new ExitInfo(true, false, null, null);
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> data = Json.jsonmapper().readValue(tx.getData(), Map.class);
            if (data == null) {
                return new ExitInfo(true, false, null, null);
            }
            String pubHex = data.get("pubkey") == null ? null : data.get("pubkey").toString();
            byte[] pub = pubHex == null ? null : decodeHex(pubHex);
            Long nonce = null;
            if (data.get("nonce") != null) {
                nonce = Long.parseLong(data.get("nonce").toString());
            }
            return new ExitInfo(true, true, pub, nonce);
        } catch (Exception e) {
            return new ExitInfo(true, false, null, null);
        }
    }

    // ------------------------------------------------------------------
    // pos_state rules
    // ------------------------------------------------------------------

    Result exitNonce(String key, byte[] value) {
        int sep = key.lastIndexOf(':');
        if (sep <= 0 || sep + 1 >= key.length()) {
            throw new SnapshotStateCollector.FailClosedException("malformed exitnonce key " + key);
        }
        String pubHex = normalizeHex(key.substring(0, sep));
        byte[] pub = decodeHexStrict(pubHex, "exitnonce pubkey");
        long nonce;
        try {
            nonce = Long.parseLong(key.substring(sep + 1));
        } catch (NumberFormatException e) {
            throw new SnapshotStateCollector.FailClosedException("malformed exitnonce nonce in " + key, e);
        }
        if (value == null || value.length != 32) {
            throw new SnapshotStateCollector.FailClosedException("malformed exitnonce value for " + key);
        }
        Sha256Hash blockHash = Sha256Hash.wrap(value);
        Result owner = onAncestry(blockHash);
        if (owner.floor()) {
            return owner;
        }
        if (owner.exclude() || owner.defer()) {
            return owner.defer() ? Result.deferred("exitnonce-block-ancestry:" + owner.reason())
                    : Result.excluded();
        }
        if (pub == null) {
            return Result.excluded();
        }

        ActionFact af = readActionFact(blockHash);
        if (af != null) {
            if (af.kind() != 'X' || af.pubkey() == null
                    || !pubHex.equals(hex(af.pubkey()))) {
                return Result.excluded();
            }
            Long factNonce = readExitNonceFact(blockHash);
            if (factNonce != null) {
                return factNonce == nonce ? Result.included() : Result.excluded();
            }
            ExitInfo info = readExitBody(blockHash);
            if (!info.available()) {
                return Result.deferred("exitnonce-exit-nonce-fact-unavailable");
            }
            if (!info.isExit() || info.nonce() == null || info.pubkey() == null
                    || !pubHex.equals(hex(info.pubkey()))) {
                return Result.excluded();
            }
            return info.nonce() == nonce ? Result.included() : Result.excluded();
        }

        String type = headerType.apply(blockHash);
        if (type != null && !type.toUpperCase(Locale.ROOT).contains("EXIT")) {
            return Result.excluded();
        }
        ExitInfo info = readExitBody(blockHash);
        if (!info.available()) {
            return Result.deferred("exitnonce-action-fact-unavailable");
        }
        if (!info.isExit() || info.nonce() == null || info.pubkey() == null
                || !pubHex.equals(hex(info.pubkey()))) {
            return Result.excluded();
        }
        return info.nonce() == nonce ? Result.included() : Result.excluded();
    }

    Result genseed(String key, byte[] value) {
        if (key.startsWith("p_")) {
            String pubHex = normalizeHex(key.substring(2));
            byte[] pub = decodeHexStrict(pubHex, "genseed pubkey");
            if (value == null) {
                throw new SnapshotStateCollector.FailClosedException("missing genseed value for " + key);
            }
            String text = new String(value, StandardCharsets.UTF_8);
            int bar = text.indexOf('|');
            if (bar <= 0 || bar + 1 >= text.length()) {
                throw new SnapshotStateCollector.FailClosedException("malformed genseed value for " + key);
            }
            BigInteger amount;
            try {
                amount = new BigInteger(text.substring(0, bar).trim());
            } catch (NumberFormatException e) {
                throw new SnapshotStateCollector.FailClosedException("malformed genseed amount for " + key, e);
            }
            Sha256Hash stakeBlock = parseHash(text.substring(bar + 1).trim());
            if (stakeBlock == null) {
                throw new SnapshotStateCollector.FailClosedException("malformed genseed seed block in " + key);
            }
            Result owner = onAncestry(stakeBlock);
            if (owner.floor()) {
                return owner;
            }
            if (owner.exclude() || owner.defer()) {
                return owner.defer() ? Result.deferred("genseed-seed-block-ancestry:" + owner.reason())
                        : Result.excluded();
            }
            AncestryFold.Derived derived = derivedC();
            if (derived == null) {
                return Result.deferred("genseed-derived-unavailable:" + derivedDeferReason());
            }
            List<AncestryFold.BranchGeneration> gens = generationsFor(derived, pubHex);
            GenesisValidatorSeeds.Seed seed = GenesisValidatorSeeds.configuredSeed(pub);
            if (seed == null) {
                if (!gens.isEmpty()) {
                    return Result.excluded(); // a non-seed key has no seed replacement
                }
                return Result.deferred("genseed-seed-identity-unverified");
            }
            if (gens.isEmpty()) {
                return Result.excluded(); // no accepted replacement on ancestry(C)
            }
            Sha256Hash canonicalReplacement = gens.get(0).originStakeBlock();
            if (canonicalReplacement == null) {
                return Result.deferred("genseed-canonical-replacement-unavailable");
            }
            if (!canonicalReplacement.equals(stakeBlock)) {
                return Result.excluded(); // superseded/later replacement
            }
            if (seed.amount != null && amount.compareTo(seed.amount) != 0) {
                return Result.excluded();
            }
            return Result.included();
        }
        Sha256Hash stakeBlock = parseHash(key);
        if (stakeBlock == null) {
            throw new SnapshotStateCollector.FailClosedException("malformed genseed key " + key);
        }
        return onAncestry(stakeBlock);
    }

    Result slashOrExit(String service, String key, byte[] value, LegacyBranchState branchState) {
        boolean exit = "posexit".equals(service);
        char kind = exit ? 'X' : 'L';
        int colon = key.indexOf(':');
        if (colon > 0) {
            String pubHex = normalizeHex(key.substring(0, colon));
            byte[] pub = decodeHexStrict(pubHex, service + " pubkey");
            Sha256Hash beacon = parseHash(key.substring(colon + 1));
            if (beacon == null) {
                throw new SnapshotStateCollector.FailClosedException("malformed " + service + " branch beacon " + key);
            }
            Result beaconResult = onAncestry(beacon);
            if (beaconResult.floor()) {
                return beaconResult;
            }
            if (beaconResult.exclude()) {
                return Result.excluded();
            }
            if (beaconResult.defer()) {
                return Result.deferred(service + "-branch-beacon:" + beaconResult.reason());
            }
            Long beaconCl = positionOnC(beacon);
            if (beaconCl == null) {
                return Result.deferred(service + "-branch-beacon-position_unavailable");
            }
            if (value == null) {
                return Result.excluded();
            }
            String text = new String(value, StandardCharsets.UTF_8).trim();
            int vs = text.indexOf(':');
            if (vs <= 0 || vs + 1 >= text.length()) {
                return Result.excluded(); // branch rows require position:generation
            }
            long position;
            try {
                position = Long.parseLong(text.substring(0, vs));
            } catch (NumberFormatException e) {
                return Result.excluded();
            }
            Sha256Hash generation = parseHash(text.substring(vs + 1));
            if (position < 0 || generation == null) {
                return Result.excluded();
            }
            AncestryFold branchFold;
            try {
                branchFold = AncestryFold.walkFromVerifiedFloor(beacon, beaconCl, store, params, expectedEraId);
            } catch (TransientCheckException e) {
                return Result.deferred(service + "-branch-fold:" + e.getMessage());
            } catch (BlockStoreException e) {
                return Result.deferred(service + "-branch-fold:" + e.getMessage());
            } catch (RuntimeException e) {
                return Result.deferred(service + "-branch-fold:" + e.getMessage());
            }
            AncestryFold.Derived branchDerived;
            try {
                branchDerived = branchFold.derive(store);
            } catch (TransientCheckException e) {
                return Result.deferred(service + "-branch-derive:" + e.getMessage());
            } catch (BlockStoreException e) {
                return Result.deferred(service + "-branch-derive:" + e.getMessage());
            } catch (RuntimeException e) {
                return Result.deferred(service + "-branch-derive:" + e.getMessage());
            }
            // Canonical generation: latest accepted STAKE generation on the
            // confirming beacon's branch, else the authenticated pre-floor
            // baseline generation, else the configured genesis-seed id.
            Sha256Hash expectedGeneration = latestGeneration(branchDerived, pubHex);
            BaselineStake baseline = floorBaselineStake(pubHex);
            if (baseline != null) {
                if (baseline.availability() == BaselineAvailability.DEFERRED) {
                    return Result.deferred(service + "-branch-floor-baseline:"
                            + baseline.reason());
                }
                if (baseline.availability() == BaselineAvailability.AUTHENTICATED
                        && baseline.record() != null
                        && baseline.record().getBlockHash() != null) {
                    Sha256Hash baselineGeneration = baseline.record().getBlockHash();
                    if (expectedGeneration == null
                            || isFloorTopUpContinuation(branchDerived, pubHex,
                                    baselineGeneration, baseline.record())) {
                        expectedGeneration = baselineGeneration;
                    }
                }
            }
            if (expectedGeneration == null) {
                GenesisValidatorSeeds.Seed seed = GenesisValidatorSeeds.configuredSeed(pub);
                if (seed != null) {
                    expectedGeneration = Sha256Hash.of(pub);
                }
            }
            if (expectedGeneration == null) {
                // A verified floor exists but the pre-floor generation could
                // not be authenticated (no retained windowed STAKE event and
                // no authenticated baseline row): fail closed instead of
                // classifying a genuine above-floor branch row off-ancestry.
                return floorCheckpointChainlength != null
                        ? Result.deferred(service + "-branch-generation-unavailable")
                        : Result.excluded();
            }
            if (!expectedGeneration.equals(generation)) {
                return Result.excluded();
            }
            for (AncestryFold.LifecycleEvent ev : branchDerived.lifecycleEvents()) {
                if (ev == null || ev.kind() != kind || ev.pubkey() == null
                        || !pubHex.equals(hex(ev.pubkey()))
                        || ev.effectivePosition() != position) {
                    continue;
                }
                if (branchFold.confirmingBeacons().get(ev.blockHash()) == null
                        || !branchFold.confirmingBeacons().get(ev.blockHash()).equals(beacon)) {
                    continue;
                }
                Result absent = onAncestry(ev.blockHash());
                if (absent.floor()) {
                    return absent;
                }
                if (absent.defer()) {
                    return Result.deferred(service + "-offence-block-ancestry:" + absent.reason());
                }
                if (absent.exclude()) {
                    continue;
                }
                Long offencePos = positionOnC(ev.blockHash());
                if (offencePos != null && offencePos > chainlength) {
                    continue;
                }
                return Result.included();
            }
            return Result.excluded();
        }

        // Legacy per-pubkey row.
        String pubHex = normalizeHex(key);
        byte[] pub = decodeHexStrict(pubHex, service + " pubkey");
        if (branchState == LegacyBranchState.ON_ANCESTRY) {
            return Result.excluded();
        }
        if (branchState == LegacyBranchState.DEFER) {
            return Result.deferred(service + "-legacy-branch-ancestry-unavailable");
        }
        if (value == null) {
            return Result.excluded();
        }
        String text = new String(value, StandardCharsets.UTF_8).trim();
        int vs = text.indexOf(':');
        String posText = vs >= 0 ? text.substring(0, vs) : text;
        long position;
        try {
            position = Long.parseLong(posText.trim());
        } catch (NumberFormatException e) {
            throw new SnapshotStateCollector.FailClosedException("malformed " + service + " legacy value for " + key, e);
        }
        if (position < 0) {
            return Result.excluded();
        }
        AncestryFold.Derived derived = derivedC();
        if (derived == null) {
            return Result.deferred(service + "-legacy-derived:" + derivedDeferReason());
        }
        long earliest = -1L;
        for (AncestryFold.LifecycleEvent ev : derived.lifecycleEvents()) {
            if (ev == null || ev.kind() != kind || ev.pubkey() == null
                    || !pubHex.equals(hex(ev.pubkey())) || ev.effectivePosition() < 0) {
                continue;
            }
            Result absent = onAncestry(ev.blockHash());
            if (absent.floor()) {
                return absent;
            }
            if (absent.defer()) {
                return Result.deferred(service + "-legacy-offence-ancestry:" + absent.reason());
            }
            if (absent.exclude()) {
                continue;
            }
            if (earliest < 0 || ev.effectivePosition() < earliest) {
                earliest = ev.effectivePosition();
            }
        }
        if (earliest < 0 || earliest != position) {
            if (floorCheckpointChainlength != null) {
                return Result.floorBaseline();
            }
            return Result.excluded();
        }
        if (floorCheckpointChainlength != null && !earliestAboveFloor(derived, kind, pubHex,
                earliest)) {
            // A window-matched legacy row may still have an older pre-floor
            // lifecycle event outside the terminator window; floor membership
            // decides the exact leaf instead of trusting the partial view.
            return Result.floorBaseline();
        }
        if (pub == null) {
            return Result.excluded();
        }
        return Result.included();
    }

    private boolean earliestAboveFloor(AncestryFold.Derived derived, char kind, String pubHex,
            long earliest) {
        if (derived == null || derived.lifecycleEvents() == null) {
            return false;
        }
        for (AncestryFold.LifecycleEvent ev : derived.lifecycleEvents()) {
            if (ev == null || ev.kind() != kind || ev.pubkey() == null
                    || !pubHex.equals(hex(ev.pubkey()))
                    || ev.effectivePosition() != earliest) {
                continue;
            }
            if (confirmedAboveFloor(ev.blockHash())) {
                return true;
            }
        }
        return false;
    }

    /**
     * True when the latest windowed STAKE generation on a branch fold is an
     * above-floor top-up on an active pre-floor baseline rather than a new
     * generation. A pre-window origin is no longer present as an S event in
     * the floor fold, so the floor fold represents its above-floor top-up as a
     * fresh generation; the branch row's expected generation must still be the
     * authenticated origin baseline identity.
     */
    private boolean isFloorTopUpContinuation(AncestryFold.Derived branchDerived,
            String pubHex, Sha256Hash baselineGeneration, StakeRecord baselineRecord) {
        if (baselineRecord == null || baselineRecord.getBlockHash() == null
                || baselineRecord.isSlashed() || baselineRecord.isExiting()) {
            return false;
        }
        byte[] pub = decodeHex(pubHex);
        if (pub == null) {
            return false;
        }
        AncestryFold.BranchGeneration latest = latestGeneration(branchDerived, pub);
        if (latest == null || latest.originStakeBlock() == null
                || latest.originStakeBlock().equals(baselineGeneration)) {
            return false;
        }
        if (floorCheckpointChainlength == null) {
            return false;
        }
        for (AncestryFold.LifecycleEvent ev : branchDerived.lifecycleEvents()) {
            if (ev == null || ev.pubkey() == null || !pubHex.equals(hex(ev.pubkey()))) {
                continue;
            }
            if (ev.kind() != 'X' && ev.kind() != 'L') {
                continue;
            }
            if (ev.effectivePosition() >= 0
                    && ev.effectivePosition() < latest.startPosition()) {
                return false;
            }
        }
        return true;
    }

    Result posSlashEv(String key, byte[] value) {
        if (!(key.startsWith("a_") || key.startsWith("c_") || key.startsWith("v_"))) {
            throw new SnapshotStateCollector.FailClosedException("unknown posslash_ev key " + key);
        }
        if (value == null || value.length != 32) {
            throw new SnapshotStateCollector.FailClosedException("malformed posslash_ev value for " + key);
        }
        Sha256Hash container = Sha256Hash.wrap(value);
        Result containerAncestry = onAncestry(container);
        if (containerAncestry.floor()) {
            return containerAncestry;
        }
        if (containerAncestry.exclude()) {
            return Result.excluded();
        }
        if (containerAncestry.defer()) {
            return Result.deferred("posslash_ev-container-ancestry:" + containerAncestry.reason());
        }

        String kind;
        String target; // evidence hex for a_/c_, pubkey hex for v_
        Sha256Hash beacon = null;
        Sha256Hash keyContainer = null;
        if (key.startsWith("a_b_")) {
            kind = "a";
            String rest = key.substring(4);
            int sep = rest.indexOf('_');
            if (sep <= 0 || sep + 1 >= rest.length()) {
                throw new SnapshotStateCollector.FailClosedException("malformed posslash_ev key " + key);
            }
            beacon = parseHash(rest.substring(0, sep));
            target = normalizeHex(rest.substring(sep + 1));
            if (beacon == null) {
                throw new SnapshotStateCollector.FailClosedException("malformed posslash_ev beacon " + key);
            }
            if (decodeHexStrict(target, "posslash_ev evidence") == null) {
                throw new SnapshotStateCollector.FailClosedException("malformed posslash_ev evidence " + key);
            }
            Result br = onAncestry(beacon);
            if (br.floor()) {
                return br;
            }
            if (br.exclude()) {
                return Result.excluded();
            }
            if (br.defer()) {
                return Result.deferred("posslash_ev-beacon-ancestry:" + br.reason());
            }
        } else if (key.startsWith("a_")) {
            kind = "a";
            target = normalizeHex(key.substring(2));
            if (decodeHexStrict(target, "posslash_ev evidence") == null) {
                throw new SnapshotStateCollector.FailClosedException("malformed posslash_ev evidence " + key);
            }
        } else if (key.startsWith("c_")) {
            kind = "c";
            String rest = key.substring(2);
            int sep = rest.lastIndexOf('_');
            if (sep <= 0 || sep + 1 >= rest.length()) {
                throw new SnapshotStateCollector.FailClosedException("malformed posslash_ev key " + key);
            }
            target = normalizeHex(rest.substring(0, sep));
            keyContainer = parseHash(rest.substring(sep + 1));
            if (keyContainer == null || decodeHexStrict(target, "posslash_ev evidence") == null) {
                throw new SnapshotStateCollector.FailClosedException("malformed posslash_ev key " + key);
            }
            if (!keyContainer.equals(container)) {
                return Result.excluded();
            }
            Result kc = onAncestry(keyContainer);
            if (kc.floor()) {
                return kc;
            }
            if (kc.exclude()) {
                return Result.excluded();
            }
            if (kc.defer()) {
                return Result.deferred("posslash_ev-key-container-ancestry:" + kc.reason());
            }
        } else { // v_
            kind = "v";
            String rest = key.substring(2);
            int sep = rest.lastIndexOf('_');
            if (sep <= 0 || sep + 1 >= rest.length()) {
                throw new SnapshotStateCollector.FailClosedException("malformed posslash_ev key " + key);
            }
            target = normalizeHex(rest.substring(0, sep));
            keyContainer = parseHash(rest.substring(sep + 1));
            if (keyContainer == null || decodeHexStrict(target, "posslash_ev pubkey") == null) {
                throw new SnapshotStateCollector.FailClosedException("malformed posslash_ev key " + key);
            }
            if (!keyContainer.equals(container)) {
                return Result.excluded();
            }
            Result kc = onAncestry(keyContainer);
            if (kc.floor()) {
                return kc;
            }
            if (kc.exclude()) {
                return Result.excluded();
            }
            if (kc.defer()) {
                return Result.deferred("posslash_ev-key-container-ancestry:" + kc.reason());
            }
        }

        SlashingScan scan = slashingScan();
        if ("v".equals(kind)) {
            if (scan.validatorsIncomplete()) {
                return Result.deferred("posslash_ev-canonical-validator-container-unavailable");
            }
            Sha256Hash best = scan.bestByValidator().get(target);
            return best != null && best.equals(container) ? Result.included() : Result.excluded();
        }
        if (scan.evidenceIncomplete()) {
            return Result.deferred("posslash_ev-canonical-evidence-container-unavailable");
        }
        Sha256Hash best = scan.bestByEvidence().get(target);
        return best != null && best.equals(container) ? Result.included() : Result.excluded();
    }

    /**
     * A.7 deterministic key binding for {@code slashout}/{@code slashprogress}:
     * when the key carries an explicit confirming-anchor hash, that anchor must
     * agree with the ancestry fold's confirming beacon for the slashing block
     * when one is known. The two key blocks' ancestry membership itself is
     * checked by the caller before this runs.
     */
    Result slashKeyBinding(Sha256Hash slashing, Sha256Hash anchor) {
        if (slashing == null) {
            return Result.deferred("slashout-missing-slashing-block");
        }
        AncestryFold fold = foldC();
        if (fold == null) {
            return Result.deferred("slashout-ancestry-unavailable:" + foldDeferReason());
        }
        if (anchor != null) {
            Sha256Hash confirming = fold.confirmingBeacons().get(slashing);
            if (confirming != null && !confirming.equals(anchor)) {
                return Result.excluded(); // anchor is not the branch's confirming beacon
            }
        }
        return Result.included();
    }

    /**
     * A.7 exact canonical value for a {@code slashprogress} row: the recorded
     * {@code seized|penalty|minted} must equal the canonical slash replay for
     * the on-ancestry slashing block at the confirming anchor (a superseded
     * container is the deterministic {@code 0|0|true} no-op). Missing stake or
     * ancestry inputs defer rather than fabricate.
     */
    Result slashProgress(Sha256Hash slashing, Sha256Hash anchor, BigInteger seized,
            BigInteger penalty, boolean minted) {
        Result binding = slashKeyBinding(slashing, anchor);
        if (!binding.include()) {
            return binding;
        }
        Block body;
        try {
            body = readBlock(slashing);
        } catch (TransientCheckException e) {
            return Result.deferred("slashprogress-slashing-body:" + e.getMessage());
        }
        if (body == null) {
            return Result.deferred("slashprogress-slashing-body-missing:" + slashing);
        }
        long burnPosition;
        if (anchor != null) {
            Long anchorCl = positionOnC(anchor);
            if (anchorCl == null) {
                return Result.deferred("slashprogress-anchor-position-unavailable");
            }
            burnPosition = anchorCl > 0 ? anchorCl - 1L : -1L;
        } else {
            Long slashCl = headerChainlength.apply(slashing);
            if (slashCl == null) {
                slashCl = positionOnC(slashing);
            }
            if (slashCl == null) {
                return Result.deferred("slashprogress-slashing-position-unavailable");
            }
            burnPosition = slashCl;
        }
        Sha256Hash evidence;
        try {
            evidence = StakeService.evidenceHashOfBlock(body, store);
        } catch (RuntimeException e) {
            return Result.deferred("slashprogress-evidence-unavailable:"
                    + e.getMessage());
        }
        if (evidence != null) {
            SlashingScan scan = slashingScan();
            if (scan.evidenceIncomplete()) {
                return Result.deferred("slashprogress-evidence-scan-unavailable");
            }
            Sha256Hash best = scan.bestByEvidence().get(hex(evidence));
            if (best != null && !best.equals(slashing)) {
                return seized.signum() == 0 && penalty.signum() == 0 && minted
                        ? Result.included() : Result.excluded();
            }
        }
        ActionFact af = readActionFact(slashing);
        String expectedPubkey = null;
        if (af != null) {
            if (af.kind() != 'L') {
                return Result.deferred("slashprogress-slashing-fact-not-slashing");
            }
            if (af.pubkey() != null) {
                expectedPubkey = hex(af.pubkey());
            }
        } else {
            String lifecycle;
            try {
                lifecycle = StakeService.lifecycleConflictKey(body, store);
            } catch (RuntimeException e) {
                return Result.deferred("slashprogress-slashing-pubkey-unreadable:"
                        + e.getMessage());
            }
            if (lifecycle != null && lifecycle.startsWith("lifecycle:")) {
                String candidate = lifecycle.substring("lifecycle:".length());
                if (decodeHex(candidate) != null) {
                    expectedPubkey = normalizeHex(candidate);
                }
            }
        }
        if (expectedPubkey == null) {
            return Result.deferred("slashprogress-slashing-pubkey-unavailable");
        }
        byte[] pubkeyBytes = decodeHex(expectedPubkey);
        if (pubkeyBytes == null) {
            return Result.excluded();
        }
        StakeService.CanonicalSlashOutcome canonical = StakeService.canonicalSlashOutcome(
                body, pubkeyBytes, null, anchor, burnPosition, store, params);
        if (canonical == null || !canonical.available()) {
            return Result.deferred("slashprogress-outcome:"
                    + (canonical == null ? "slash-outcome-unavailable"
                            : canonical.deferReason()));
        }
        return minted && seized.compareTo(canonical.seized()) == 0
                && penalty.compareTo(canonical.penalty()) == 0
                ? Result.included() : Result.excluded();
    }

    /** Deterministic rich fields of a {@code slashout} value (A.7). */
    record SlashOutcomeFields(Sha256Hash generation, String pubkeyHex,
            byte[] withdrawalCredentials, Sha256Hash stakeTxHash, BigInteger amount,
            long burnPosition, long confirmingPosition, long withdrawableEpoch,
            BigInteger seized, BigInteger penalty) {
    }

    /**
     * A.7 deterministic applied/noop check for a {@code slashout} row whose key
     * blocks are on {@code ancestry(C)}.
     *
     * <p>Deterministic from the fold and block facts: (a) the confirming-anchor
     * binding, (b) the applied outcome's pubkey agrees with the slashing block
     * fact, (c) its generation is an on-ancestry STAKE block for the same
     * validator (and matches recorded withdrawal credentials/tx hash), (d) the
     * evaluation/burn and withdrawable positions follow the confirming anchor
     * or slashing block chainlength and the protocol withdrawal delay, and (e)
     * a container superseded by a better on-ancestry container is a no-op.</p>
     *
     * <p>The correlated penalty/seized magnitude is a function of the canonical
     * bond set and slash-window weights (and leak bond swaps). Those facts are
     * not available to this rule without replaying the bond/slash-ledger state,
     * so the exact {@code seized}/{@code penalty} replay remains an explicit
     * defer documented by the caller and tested separately; only its
     * arithmetic invariants and key/on-ancestry bindings are enforced here.
     * Missing block bodies/facts defer (never fabricate).</p>
     */
    Result slashOutcome(Sha256Hash slashing, Sha256Hash anchor, String status,
            SlashOutcomeFields fields) {
        Result binding = slashKeyBinding(slashing, anchor);
        if (!binding.include()) {
            return binding;
        }
        StakeRecord preFloorStake = null;
        Block body;
        try {
            body = readBlock(slashing);
        } catch (TransientCheckException e) {
            return Result.deferred("slashout-slashing-body:" + e.getMessage());
        }
        if (body == null) {
            return Result.deferred("slashout-slashing-body-missing:" + slashing);
        }
        // Position / withdrawable binding does not need the block body, but the
        // body was already required for the outcome above; evaluate it here so
        // a malformed position cannot pass merely because the anchor matched.
        long slots = Math.max(1L, slotsPerEpoch);
        if (fields == null) {
            return Result.excluded();
        }
        if (fields.burnPosition() != fields.confirmingPosition()) {
            return Result.excluded();
        }
        if (anchor != null) {
            Long anchorCl = positionOnC(anchor);
            if (anchorCl == null) {
                return Result.deferred("slashout-anchor-position-unavailable");
            }
            long expected = anchorCl > 0 ? anchorCl - 1L : -1L;
            if (expected >= 0) {
                if (fields.burnPosition() != expected) {
                    return Result.excluded();
                }
            } else if (fields.burnPosition() != -1L) {
                return Result.excluded();
            }
        } else {
            Long slashCl = headerChainlength.apply(slashing);
            if (slashCl == null) {
                slashCl = positionOnC(slashing);
            }
            if (slashCl == null) {
                return Result.deferred("slashout-slashing-position-unavailable");
            }
            if (fields.burnPosition() != -1L && fields.burnPosition() != slashCl) {
                return Result.excluded();
            }
        }
        if (fields.burnPosition() >= 0) {
            long expectedWithdrawable;
            try {
                expectedWithdrawable = Math.addExact(fields.burnPosition() / slots,
                        StakeService.withdrawalDelayEpochs(slots));
            } catch (ArithmeticException e) {
                return Result.deferred("slashout-withdrawable-overflow");
            }
            if (fields.withdrawableEpoch() != expectedWithdrawable) {
                return Result.excluded();
            }
        } else if (fields.withdrawableEpoch() != -1L) {
            return Result.excluded();
        }

        ActionFact af = readActionFact(slashing);
        if ("applied".equals(status)) {
            String expectedPubkey = null;
            if (af != null) {
                if (af.kind() != 'L') {
                    return Result.deferred("slashout-slashing-fact-not-slashing");
                }
                if (af.pubkey() != null) {
                    expectedPubkey = hex(af.pubkey());
                }
            } else {
                String lifecycle;
                try {
                    lifecycle = StakeService.lifecycleConflictKey(body, store);
                } catch (RuntimeException e) {
                    return Result.deferred("slashout-slashing-pubkey-unreadable:"
                            + e.getMessage());
                }
                if (lifecycle != null && lifecycle.startsWith("lifecycle:")) {
                    String candidate = lifecycle.substring("lifecycle:".length());
                    if (decodeHex(candidate) != null) {
                        expectedPubkey = normalizeHex(candidate);
                    }
                }
            }
            if (expectedPubkey == null) {
                return Result.deferred("slashout-slashing-pubkey-unavailable");
            }
            if (fields.pubkeyHex() == null
                    || !normalizeHex(fields.pubkeyHex()).equals(expectedPubkey)) {
                return Result.excluded(); // applied outcome names another validator
            }
            GenerationResolution generation = slashOutcomeGenerationResolution(fields.generation(),
                    fields.pubkeyHex(), fields.withdrawalCredentials(), fields.stakeTxHash());
            if (!generation.result().include()) {
                return generation.result();
            }
            preFloorStake = generation.preFloorStake();
        } else if (fields != null && (fields.seized().signum() != 0
                || fields.penalty().signum() != 0)) {
            return Result.excluded(); // a canonical noop records zero seized/penalty
        }
        Sha256Hash evidence;
        try {
            evidence = StakeService.evidenceHashOfBlock(body, store);
        } catch (RuntimeException e) {
            evidence = null;
        }
        if (evidence != null) {
            SlashingScan scan = slashingScan();
            Sha256Hash best = scan.bestByEvidence().get(hex(evidence));
            if (best != null && !best.equals(slashing) && "applied".equals(status)) {
                return Result.excluded(); // superseded container is a deterministic noop
            }
        }
        if ("applied".equals(status)) {
            byte[] pubkeyBytes = decodeHex(fields.pubkeyHex());
            if (pubkeyBytes == null) {
                return Result.excluded();
            }
            StakeService.CanonicalSlashOutcome canonical =
                    StakeService.canonicalSlashOutcome(body, pubkeyBytes, fields.generation(),
                            anchor, fields.burnPosition(), store, params, preFloorStake);
            if (canonical == null || !canonical.available()) {
                return Result.deferred("slashout-outcome:"
                        + (canonical == null ? "slash-outcome-unavailable"
                                : canonical.deferReason()));
            }
            if (fields.seized() == null || fields.penalty() == null
                    || fields.seized().compareTo(canonical.seized()) != 0
                    || fields.penalty().compareTo(canonical.penalty()) != 0) {
                return Result.excluded();
            }
        }
        return Result.included();
    }

    /**
     * A.7 on-ancestry generation/stake binding for an applied {@code slashout}.
     * A null generation is the identity-less genesis/config seed form (serde
     * uses {@code -}); a present generation must be a confirmed STAKE block on
     * {@code ancestry(C)} whose action fact/payload names the same pubkey and,
     * when present, the same withdrawal credentials and stake transaction.
     */
    Result slashOutcomeGeneration(Sha256Hash generation, String pubkeyHex,
            byte[] withdrawalCredentials, Sha256Hash stakeTxHash) {
        return slashOutcomeGenerationResolution(generation, pubkeyHex, withdrawalCredentials,
                stakeTxHash).result();
    }

    private GenerationResolution slashOutcomeGenerationResolution(Sha256Hash generation,
            String pubkeyHex, byte[] withdrawalCredentials, Sha256Hash stakeTxHash) {
        if (pubkeyHex == null || pubkeyHex.isBlank()) {
            return new GenerationResolution(Result.excluded(), null);
        }
        if (generation == null) {
            return new GenerationResolution(Result.included(), null);
        }
        Result anc = onAncestry(generation);
        if (anc.floor()) {
            return floorBaselineGeneration(generation, pubkeyHex, withdrawalCredentials,
                    stakeTxHash);
        }
        if (anc.exclude()) {
            return new GenerationResolution(Result.excluded(), null);
        }
        if (anc.defer()) {
            return new GenerationResolution(
                    Result.deferred("slashout-generation-ancestry:" + anc.reason()), null);
        }
        ActionFact af = readActionFact(generation);
        if (af != null) {
            if (af.kind() != 'S') {
                return new GenerationResolution(Result.excluded(), null);
            }
            if (af.pubkey() == null
                    || !normalizeHex(pubkeyHex).equals(hex(af.pubkey()))) {
                return new GenerationResolution(Result.excluded(), null);
            }
            if (withdrawalCredentials != null && af.withdrawalCredentials() != null
                    && !java.util.Arrays.equals(withdrawalCredentials,
                            af.withdrawalCredentials())) {
                return new GenerationResolution(Result.excluded(), null);
            }
            if (stakeTxHash != null && af.txHash() != null
                    && !stakeTxHash.equals(af.txHash())) {
                return new GenerationResolution(Result.excluded(), null);
            }
            return new GenerationResolution(Result.included(), null);
        }
        Block body;
        try {
            body = readBlock(generation);
        } catch (TransientCheckException e) {
            return new GenerationResolution(
                    Result.deferred("slashout-generation-body:" + e.getMessage()), null);
        }
        if (body == null) {
            return new GenerationResolution(
                    Result.deferred("slashout-generation-fact-unavailable"), null);
        }
        if (body.getBlockType() != BlockType.BLOCKTYPE_STAKE
                || body.getTransactions() == null || body.getTransactions().isEmpty()) {
            return new GenerationResolution(Result.excluded(), null);
        }
        try {
            Transaction tx = body.getTransactions().get(0);
            if (!StakeService.STAKE_DATA_CLASS.equals(tx.getDataClassName())
                    || tx.getData() == null) {
                return new GenerationResolution(Result.excluded(), null);
            }
            byte[][] parts = StakeService.parseStakeDepositData(tx.getData());
            if (parts == null || parts.length == 0 || parts[0] == null) {
                return new GenerationResolution(Result.excluded(), null);
            }
            if (!normalizeHex(pubkeyHex).equals(hex(parts[0]))) {
                return new GenerationResolution(Result.excluded(), null);
            }
            if (withdrawalCredentials != null && parts.length > 1 && parts[1] != null
                    && !java.util.Arrays.equals(withdrawalCredentials, parts[1])) {
                return new GenerationResolution(Result.excluded(), null);
            }
            if (stakeTxHash != null && !stakeTxHash.equals(tx.getHash())) {
                return new GenerationResolution(Result.excluded(), null);
            }
            return new GenerationResolution(Result.included(), null);
        } catch (Exception e) {
            return new GenerationResolution(
                    Result.deferred("slashout-generation-payload-unreadable:"
                            + e.getMessage()), null);
        }
    }

    /**
     * Resolves an applied {@code slashout}'s pre-floor generation reference.
     * The row's own ancestry membership is checked by the caller; here the
     * generation must name the authenticated floor-baseline stake row for the
     * same validator. Anything unauthenticated fails closed with a defer /
     * exclude instead of returning a FLOOR row decision that would drop an
     * above-floor outcome leaf.
     */
    private GenerationResolution floorBaselineGeneration(Sha256Hash generation,
            String pubkeyHex, byte[] withdrawalCredentials, Sha256Hash stakeTxHash) {
        BaselineStake baseline = floorBaselineStake(pubkeyHex);
        if (baseline == null) {
            return new GenerationResolution(
                    Result.deferred("slashout-generation-floor-baseline-unavailable"), null);
        }
        if (baseline.availability() == BaselineAvailability.DEFERRED) {
            return new GenerationResolution(
                    Result.deferred("slashout-generation-floor-baseline:" + baseline.reason()),
                    null);
        }
        if (baseline.availability() == BaselineAvailability.ABSENT
                || baseline.record() == null
                || baseline.record().getBlockHash() == null) {
            return new GenerationResolution(
                    Result.deferred("slashout-generation-floor-baseline-absent"), null);
        }
        StakeRecord record = baseline.record();
        if (record.getPubkey() == null
                || !normalizeHex(pubkeyHex).equals(hex(record.getPubkey()))) {
            return new GenerationResolution(Result.excluded(), null);
        }
        if (!generation.equals(record.getBlockHash())) {
            return new GenerationResolution(
                    Result.deferred("slashout-generation-not-floor-baseline"), null);
        }
        if (withdrawalCredentials != null && record.getWithdrawalCredentials() != null
                && !java.util.Arrays.equals(withdrawalCredentials,
                        record.getWithdrawalCredentials())) {
            return new GenerationResolution(Result.excluded(), null);
        }
        if (stakeTxHash != null && record.getTxHash() != null
                && !stakeTxHash.equals(record.getTxHash())) {
            return new GenerationResolution(Result.excluded(), null);
        }
        return new GenerationResolution(Result.included(), record);
    }

    private BaselineStake floorBaselineStake(String pubkeyHex) {
        if (floorStakeResolver == null || pubkeyHex == null) {
            return null;
        }
        try {
            return floorStakeResolver.resolve(normalizeHex(pubkeyHex));
        } catch (SnapshotStateCollector.FailClosedException e) {
            throw e;
        } catch (RuntimeException e) {
            return BaselineStake.deferred("floor-baseline-unreadable:" + e.getMessage());
        }
    }

    private synchronized SlashingScan slashingScan() {
        if (slashingScanResolved) {
            return slashingScan;
        }
        slashingScanResolved = true;
        AncestryFold fold = foldC();
        if (fold == null) {
            slashingScan = new SlashingScan(true, true, Map.of(), Map.of());
            return slashingScan;
        }
        Map<String, Long> positions = cPositions();
        List<Map.Entry<Sha256Hash, Long>> blocks = new ArrayList<>();
        if (positions != null) {
            for (Map.Entry<String, Long> e : positions.entrySet()) {
                Sha256Hash h = parseHash(e.getKey());
                if (h != null) {
                    blocks.add(Map.entry(h, e.getValue()));
                }
            }
        }
        blocks.sort(Comparator.comparingLong((Map.Entry<Sha256Hash, Long> e) -> e.getValue())
                .thenComparing(e -> e.getKey().toString()));
        boolean evidenceIncomplete = false;
        boolean validatorIncomplete = false;
        List<Container> containers = new ArrayList<>();
        for (Map.Entry<Sha256Hash, Long> e : blocks) {
            Sha256Hash hash = e.getKey();
            long foldPos = e.getValue();
            ActionFact af = readActionFact(hash);
            String type = headerType.apply(hash);
            boolean slashing;
            Block body = null;
            if (af != null && af.kind() != 0) {
                slashing = af.kind() == 'L';
            } else if (type != null) {
                slashing = type.toUpperCase(Locale.ROOT).contains("SLASHING");
            } else {
                try {
                    body = readBlock(hash);
                } catch (TransientCheckException ex) {
                    evidenceIncomplete = true;
                    validatorIncomplete = true;
                    continue;
                }
                if (body == null) {
                    // Unknown body/type could be a slashing container.
                    evidenceIncomplete = true;
                    validatorIncomplete = true;
                    continue;
                }
                slashing = body.getBlockType() == BlockType.BLOCKTYPE_SLASHING;
            }
            if (!slashing) {
                continue;
            }
            if (body == null) {
                try {
                    body = readBlock(hash);
                } catch (TransientCheckException ex) {
                    evidenceIncomplete = true;
                    validatorIncomplete = true;
                    continue;
                }
            }
            if (body == null) {
                evidenceIncomplete = true;
                validatorIncomplete = true;
                continue;
            }
            Sha256Hash evidence = StakeService.evidenceHashOfBlock(body, store);
            if (evidence == null) {
                evidenceIncomplete = true;
            }
            String pubHex = af != null && af.kind() == 'L' && af.pubkey() != null
                    ? hex(af.pubkey()) : null;
            if (pubHex == null) {
                validatorIncomplete = true;
            }
            Long headerPos = headerChainlength.apply(hash);
            long ordPos = headerPos != null ? headerPos : foldPos;
            if (ordPos > chainlength) {
                continue;
            }
            containers.add(new Container(hash, ordPos, evidence == null ? null : hex(evidence), pubHex));
        }
        Map<String, Sha256Hash> bestEvidence = new HashMap<>();
        Map<String, Sha256Hash> bestValidator = new HashMap<>();
        Map<String, Long> bestEvidencePos = new HashMap<>();
        Map<String, Long> bestValidatorPos = new HashMap<>();
        for (Container c : containers) {
            if (c.evidenceHex != null) {
                consider(bestEvidence, bestEvidencePos, c.evidenceHex, c.hash, c.position);
            }
            if (c.pubkeyHex != null) {
                consider(bestValidator, bestValidatorPos, c.pubkeyHex, c.hash, c.position);
            }
        }
        slashingScan = new SlashingScan(evidenceIncomplete, validatorIncomplete,
                Map.copyOf(bestEvidence), Map.copyOf(bestValidator));
        return slashingScan;
    }

    private static void consider(Map<String, Sha256Hash> best, Map<String, Long> bestPos,
            String key, Sha256Hash candidate, long position) {
        Sha256Hash existing = best.get(key);
        Long existingPos = bestPos.get(key);
        if (existing == null || position < existingPos
                || (position == existingPos && candidate.toString().compareTo(existing.toString()) < 0)) {
            best.put(key, candidate);
            bestPos.put(key, position);
        }
    }

    private record Container(Sha256Hash hash, long position, String evidenceHex, String pubkeyHex) {
    }

    private record SlashingScan(boolean evidenceIncomplete, boolean validatorsIncomplete,
            Map<String, Sha256Hash> bestByEvidence, Map<String, Sha256Hash> bestByValidator) {
    }

    // ------------------------------------------------------------------
    // stake_deposits lifecycle derivation
    // ------------------------------------------------------------------

    List<AncestryFold.BranchGeneration> generationsFor(AncestryFold.Derived derived, String pubkeyHex) {
        List<AncestryFold.BranchGeneration> out = new ArrayList<>();
        for (AncestryFold.BranchGeneration g : derived.generations()) {
            if (g != null && pubkeyHex.equals(normalizeHex(g.pubkeyHex()))) {
                out.add(g);
            }
        }
        out.sort(Comparator.comparingLong(AncestryFold.BranchGeneration::startPosition)
                .thenComparing(g -> g.originStakeBlock() == null ? "" : g.originStakeBlock().toString()));
        return out;
    }

    private Sha256Hash latestGeneration(AncestryFold.Derived derived, String pubkeyHex) {
        List<AncestryFold.BranchGeneration> gens = generationsFor(derived, pubkeyHex);
        if (gens.isEmpty()) {
            return null;
        }
        return gens.get(gens.size() - 1).originStakeBlock();
    }

    AncestryFold.BranchGeneration latestGeneration(AncestryFold.Derived derived, byte[] pubkey) {
        if (derived == null || pubkey == null) {
            return null;
        }
        List<AncestryFold.BranchGeneration> gens = generationsFor(derived, hex(pubkey));
        return gens.isEmpty() ? null : gens.get(gens.size() - 1);
    }

    /**
     * Latest non-null RANDAO commitment for each pubkey across the accepted
     * STAKE blocks on ancestry(C). Deterministic from branch action facts or
     * block bodies. Incomplete ancestry data is reported explicitly so the
     * caller can defer the affected rows instead of emitting raw local bytes.
     */
    RandaoMap canonicalRandaoCommitments(AncestryFold.Derived derived) {
        Map<String, byte[]> out = new LinkedHashMap<>();
        if (derived == null) {
            return new RandaoMap(false, out, "derived-unavailable");
        }
        List<Sha256Hash> accepted = new ArrayList<>(derived.acceptedStakeBlocks());
        Map<Sha256Hash, Long> pos = new HashMap<>();
        Map<String, Long> cpPos = cPositions();
        if (cpPos != null) {
            for (Sha256Hash h : accepted) {
                Long p = cpPos.get(hex(h));
                pos.put(h, p == null ? Long.MAX_VALUE : p);
            }
        }
        accepted.sort(Comparator.comparingLong((Sha256Hash h) -> pos.getOrDefault(h, Long.MAX_VALUE))
                .thenComparing(Sha256Hash::toString));
        for (Sha256Hash stakeBlock : accepted) {
            ActionFact af = readActionFact(stakeBlock);
            if (af != null && af.kind() == 'S' && af.pubkey() != null) {
                if (af.randaoCommitment() != null) {
                    out.put(hex(af.pubkey()), af.randaoCommitment());
                } else {
                    out.putIfAbsent(hex(af.pubkey()), null);
                }
                continue;
            }
            Block body;
            try {
                body = readBlock(stakeBlock);
            } catch (TransientCheckException e) {
                return new RandaoMap(false, out, "stake-block-unreadable:" + stakeBlock);
            }
            if (body == null) {
                return new RandaoMap(false, out, "stake-block-body-missing:" + stakeBlock);
            }
            if (body.getBlockType() != BlockType.BLOCKTYPE_STAKE
                    || body.getTransactions() == null || body.getTransactions().isEmpty()
                    || body.getTransactions().get(0).getData() == null) {
                continue;
            }
            byte[] pub;
            try {
                byte[][] parts = StakeService.parseStakeDepositData(
                        body.getTransactions().get(0).getData());
                pub = parts.length > 0 ? parts[0] : null;
            } catch (Exception e) {
                return new RandaoMap(false, out, "stake-payload-unreadable:" + stakeBlock);
            }
            if (pub == null) {
                continue;
            }
            byte[] commitment = StakeService.randaoCommitmentFromStakeBlock(body);
            if (commitment != null) {
                out.put(hex(pub), commitment);
            } else {
                out.putIfAbsent(hex(pub), null);
            }
        }
        return new RandaoMap(true, out, null);
    }

    /**
     * The canonical leak boundary beacon for {@code leakEpoch} on
     * {@code ancestry(C)}: the first (highest-position) reward-chain beacon at
     * or below chainlength {@code (leakEpoch + 1) * slotsPerEpoch}, matching
     * {@code CasperService.canonicalLeakBoundary}/{@code epochBoundaryHash}.
     *
     * <p>This is pure membership/position derivation from the ancestry fold;
     * it does not replay the leak arithmetic. A leak epoch whose boundary has
     * not been crossed at C cannot have a canonical processing result at C
     * ({@link LeakBoundaryState#NOT_CROSSED}); a missing/ambiguous fold defers
     * ({@link LeakBoundaryState#UNAVAILABLE}).</p>
     */
    synchronized LeakBoundary canonicalLeakBoundary(long leakEpoch) {
        if (leakEpoch < 0) {
            return LeakBoundary.unavailable("negative-leak-epoch");
        }
        LeakBoundary cached = leakBoundaryCache.get(leakEpoch);
        if (cached != null) {
            return cached;
        }
        LeakBoundary computed = computeCanonicalLeakBoundary(leakEpoch);
        leakBoundaryCache.put(leakEpoch, computed);
        return computed;
    }

    private LeakBoundary computeCanonicalLeakBoundary(long leakEpoch) {
        long target;
        try {
            target = Math.multiplyExact(Math.addExact(leakEpoch, 1L), slotsPerEpoch);
        } catch (ArithmeticException e) {
            return LeakBoundary.unavailable("leak-boundary-position-overflow");
        }
        if (chainlength <= target) {
            return LeakBoundary.notCrossed();
        }
        AncestryFold fold = foldC();
        if (fold == null) {
            return LeakBoundary.unavailable(foldDeferReason());
        }
        if (!fold.isComplete()) {
            return LeakBoundary.unavailable("leak-ancestry-incomplete");
        }
        Sha256Hash best = null;
        long bestPosition = Long.MIN_VALUE;
        for (AncestryFold.Beacon beacon : fold.beacons()) {
            if (beacon == null || beacon.hash() == null) {
                continue;
            }
            long cl = beacon.chainlength();
            if (cl <= chainlength && cl <= target) {
                if (cl > bestPosition) {
                    best = beacon.hash();
                    bestPosition = cl;
                } else if (cl == bestPosition && best != null
                        && !best.equals(beacon.hash())) {
                    return LeakBoundary.unavailable("leak-boundary-ambiguous");
                }
            }
        }
        if (best == null) {
            try {
                Sha256Hash floor = CasperService.canonicalEpochBoundaryHash(
                        leakEpoch + 1, checkpoint, chainlength, store, params);
                if (floor != null) {
                    return LeakBoundary.crossed(floor);
                }
            } catch (TransientCheckException e) {
                return LeakBoundary.unavailable("leak-boundary:"
                        + (e.getMessage() == null ? "unavailable" : e.getMessage()));
            }
            return LeakBoundary.unavailable("leak-boundary-unavailable");
        }
        return LeakBoundary.crossed(best);
    }

    /**
     * Whether a beacon whose chain epoch is {@code epoch + 1} exists on
     * ancestry(C), i.e. whether the chain ever scheduled the leak application
     * for {@code epoch}. Returns null when the ancestry fold is unavailable.
     */
    synchronized Boolean leakEpochScheduled(long epoch) {
        AncestryFold fold = foldC();
        if (fold == null) {
            return null;
        }
        long slots = Math.max(1L, slotsPerEpoch);
        for (AncestryFold.Beacon beacon : fold.beacons()) {
            if (beacon == null || beacon.hash() == null) {
                continue;
            }
            if (beacon.chainlength() / slots == epoch + 1L) {
                return Boolean.TRUE;
            }
        }
        return Boolean.FALSE;
    }

    /**
     * A.7 canonical leak processing outcome for {@code epoch} at checkpoint C.
     * APPLIED means the epoch was deterministically processed on ancestry(C)
     * and the exact finality/delay/basis outcome is available; ABSENT means no
     * canonical processing row can exist; DEFER means the chain inputs needed
     * are unavailable.
     */
    synchronized LeakEpochOutcome leakEpochOutcome(long epoch) {
        if (epoch < 0) {
            return LeakEpochOutcome.absentOutcome();
        }
        LeakEpochOutcome cached = leakOutcomeCache.get(epoch);
        if (cached != null) {
            return cached;
        }
        LeakEpochOutcome computed = computeLeakEpochOutcome(epoch);
        leakOutcomeCache.put(epoch, computed);
        return computed;
    }

    private LeakEpochOutcome computeLeakEpochOutcome(long epoch) {
        LeakBoundary boundary = canonicalLeakBoundary(epoch);
        if (boundary.state() == LeakBoundaryState.NOT_CROSSED) {
            return LeakEpochOutcome.absentOutcome();
        }
        if (boundary.state() == LeakBoundaryState.UNAVAILABLE) {
            return LeakEpochOutcome.deferOutcome("leak-boundary:" + boundary.reason());
        }
        if (boundary.hash() == null) {
            return LeakEpochOutcome.deferOutcome("leak-boundary-unavailable");
        }
        Boolean scheduled = leakEpochScheduled(epoch);
        if (scheduled == null) {
            return LeakEpochOutcome.deferOutcome("leak-ancestry:" + foldDeferReason());
        }
        if (!scheduled) {
            return LeakEpochOutcome.absentOutcome();
        }
        Block boundaryBlock;
        try {
            boundaryBlock = readBlock(boundary.hash());
        } catch (TransientCheckException e) {
            return LeakEpochOutcome.deferOutcome("leak-boundary-body:" + e.getMessage());
        }
        if (boundaryBlock == null) {
            return LeakEpochOutcome.deferOutcome("leak-boundary-body-missing:" + boundary.hash());
        }
        CasperService.CanonicalLeakOutcome outcome = CasperService.canonicalLeakOutcome(
                epoch, boundaryBlock, store, params);
        if (outcome == null || !outcome.available()) {
            return LeakEpochOutcome.deferOutcome(outcome == null ? "leak-outcome-unavailable"
                    : outcome.deferReason());
        }
        return new LeakEpochOutcome(LeakProcessingState.APPLIED, null, boundary.hash(), outcome);
    }

    /**
     * A.7 block-keyed {@code leakburn_<blockHash>_<txHash>_<index>} position
     * membership: the recorded burn position is the reward chainlength of the
     * canonical leak-boundary beacon that applied the leak (the same position
     * {@code applyLeakBondSwap} writes for its mint block), and it cannot
     * precede the bond block's own header chainlength (if known).
     */
    Result leakBurnPosition(long position, long bondHeaderChainlength) {
        if (position < 0) {
            return Result.excluded();
        }
        if (bondHeaderChainlength >= 0 && position < bondHeaderChainlength) {
            return Result.excluded();
        }
        AncestryFold fold = foldC();
        if (fold == null) {
            return Result.deferred("leakburn-position-ancestry:" + foldDeferReason());
        }
        if (!fold.isComplete()) {
            return Result.deferred("leakburn-position-ancestry-incomplete");
        }
        long slots = Math.max(1L, slotsPerEpoch);
        long lo = Math.max(0L, position / slots - 2L);
        long hi = Math.min(chainlength / slots, position / slots + 2L);
        for (long epoch = lo; epoch <= hi; epoch++) {
            LeakBoundary boundary = canonicalLeakBoundary(epoch);
            if (boundary.state() == LeakBoundaryState.CROSSED && boundary.hash() != null) {
                Long cl = positionOnC(boundary.hash());
                if (cl != null && cl == position) {
                    return Result.included();
                }
            } else if (boundary.state() == LeakBoundaryState.UNAVAILABLE
                    && boundary.reason() != null
                    && !"leak-boundary-unavailable".equals(boundary.reason())) {
                return Result.deferred("leakburn-position-boundary:" + boundary.reason());
            }
        }
        return Result.excluded();
    }

    /**
     * A.7 {@code leakburn_} value binding: {@code pubkey|amount|position} must
     * describe an original bond output of the STAKE block named in the key
     * ({@code <blockHash>_<txHash>_<index>}). The bond action fact or block
     * payload is read from the on-ancestry block; a missing fact/body defers,
     * a mismatch is excluded.
     */
    Result leakBurnBond(Sha256Hash bondBlock, Sha256Hash txHash, long outputIndex,
            String pubkeyHex, BigInteger amount) {
        if (bondBlock == null || txHash == null || pubkeyHex == null || amount == null
                || outputIndex < 0) {
            return Result.excluded();
        }
        ActionFact af = readActionFact(bondBlock);
        if (af != null) {
            if (af.kind() != 'S') {
                return Result.excluded();
            }
            if (af.pubkey() == null
                    || !normalizeHex(pubkeyHex).equals(hex(af.pubkey()))) {
                return Result.excluded();
            }
            if (af.txHash() == null || !af.txHash().equals(txHash)) {
                return Result.excluded();
            }
            if (af.bondOutputIndex() >= 0 && af.bondOutputIndex() != outputIndex) {
                return Result.excluded();
            }
            if (af.amount() == null || af.amount().compareTo(amount) != 0) {
                return Result.excluded();
            }
            return Result.included();
        }
        Block body;
        try {
            body = readBlock(bondBlock);
        } catch (TransientCheckException e) {
            return Result.deferred("leakburn-bond-body:" + e.getMessage());
        }
        if (body == null) {
            return Result.deferred("leakburn-bond-fact-unavailable");
        }
        if (body.getBlockType() != BlockType.BLOCKTYPE_STAKE
                || body.getTransactions() == null || body.getTransactions().isEmpty()) {
            return Result.excluded();
        }
        try {
            Transaction stakeTx = null;
            for (Transaction tx : body.getTransactions()) {
                if (tx != null && tx.getHash().equals(txHash)) {
                    stakeTx = tx;
                    break;
                }
            }
            if (stakeTx == null
                    || !StakeService.STAKE_DATA_CLASS.equals(stakeTx.getDataClassName())
                    || stakeTx.getData() == null) {
                return Result.excluded();
            }
            byte[][] parts = StakeService.parseStakeDepositData(stakeTx.getData());
            if (parts == null || parts.length == 0 || parts[0] == null
                    || !normalizeHex(pubkeyHex).equals(hex(parts[0]))) {
                return Result.excluded();
            }
            if (outputIndex > Integer.MAX_VALUE
                    || outputIndex >= stakeTx.getOutputs().size()) {
                return Result.excluded();
            }
            net.bigtai.core.TransactionOutput out = stakeTx.getOutput((int) outputIndex);
            if (out == null || out.getValue() == null
                    || out.getValue().getValue() == null
                    || !out.getValue().isBIG()
                    || out.getValue().getValue().compareTo(amount) != 0) {
                return Result.excluded();
            }
            return Result.included();
        } catch (Exception e) {
            return Result.deferred("leakburn-bond-payload-unreadable:" + e.getMessage());
        }
    }

    /**
     * A.7 exact leakburn outcome: whether the canonical leak processing at
     * {@code position} actually burned the original bond output named by the
     * key. Returns EXCLUDE when no active leak epoch exists at that position or
     * the bond is not eligible/live, INCLUDE when the bond is in the canonical
     * burn set, and DEFER only when the needed ancestry outcome is unavailable.
     */
    Result leakBurnOutcome(Sha256Hash bondBlock, Sha256Hash txHash, long outputIndex,
            String pubkeyHex, BigInteger amount, long position, long bondPosition) {
        if (bondBlock == null || txHash == null || pubkeyHex == null || position < 0) {
            return Result.excluded();
        }
        long slots = Math.max(1L, slotsPerEpoch);
        long lo = Math.max(0L, position / slots - 2L);
        long hi = Math.min(chainlength / slots, position / slots + 2L);
        List<Long> candidates = new ArrayList<>();
        String deferReason = null;
        for (long epoch = lo; epoch <= hi; epoch++) {
            LeakBoundary boundary = canonicalLeakBoundary(epoch);
            if (boundary.state() == LeakBoundaryState.UNAVAILABLE
                    && boundary.reason() != null
                    && !"leak-boundary-unavailable".equals(boundary.reason())) {
                deferReason = "leakburn-boundary:" + boundary.reason();
                continue;
            }
            if (boundary.state() == LeakBoundaryState.CROSSED && boundary.hash() != null) {
                Long cl = positionOnC(boundary.hash());
                if (cl != null && cl == position) {
                    candidates.add(epoch);
                }
            }
        }
        if (candidates.isEmpty()) {
            return deferReason == null ? Result.excluded()
                    : Result.deferred(deferReason);
        }
        String pub = normalizeHex(pubkeyHex);
        for (Long epoch : candidates) {
            LeakEpochOutcome eo = leakEpochOutcome(epoch);
            if (eo.defer()) {
                deferReason = "leakburn-outcome:" + eo.reason();
                continue;
            }
            if (eo.absent() || !eo.outcome().leakActive()) {
                continue;
            }
            CasperService.CanonicalLeakOutcome outcome = eo.outcome();
            String defer = outcome.deltaDeferReasons().get(pub);
            if (defer != null) {
                deferReason = "leakburn-outcome:" + defer;
                continue;
            }
            CasperService.CanonicalLeakDelta delta = outcome.deltas().get(pub);
            if (delta == null || !delta.valueReal()) {
                continue;
            }
            for (CasperService.CanonicalLeakBond bond : delta.burned()) {
                if (bond.blockHash() != null && bond.blockHash().equals(bondBlock)
                        && bond.txHash() != null && bond.txHash().equals(txHash)
                        && bond.outputIndex() == outputIndex
                        && bond.amount() != null && bond.amount().compareTo(amount) == 0) {
                    return Result.included();
                }
            }
        }
        return deferReason == null ? Result.excluded() : Result.deferred(deferReason);
    }

    private Boolean bondWouldBurnAtLeak(long epoch, LeakEpochOutcome eo, String pubkeyHex,
            Sha256Hash bondBlock, Sha256Hash txHash, long outputIndex, BigInteger amount,
            long bondPosition, int depth) {
        if (depth > SnapshotConstants.W_EPOCH + 2) {
            return null;
        }
        CasperService.CanonicalLeakOutcome outcome = eo.outcome();
        BigInteger pre = outcome.basis().get(pubkeyHex);
        if (pre == null || pre.signum() <= 0 || outcome.voters().contains(pubkeyHex)) {
            return Boolean.FALSE;
        }
        BigInteger nominal = InactivityLeakMath.delta(pre, outcome.delayCanonical(),
                Math.max(1L, slotsPerEpoch));
        if (nominal.signum() <= 0) {
            return Boolean.FALSE;
        }
        Sha256Hash boundaryHash = eo.boundary();
        Long boundaryPos = positionOnC(boundaryHash);
        if (boundaryPos == null) {
            return null;
        }
        if (bondPosition > boundaryPos) {
            return Boolean.FALSE; // the bond did not exist yet at this leak
        }
        // A bond consumed by an earlier canonical leak cannot be burned again.
        long fromEpoch = Math.max(0L, epoch - SnapshotConstants.W_EPOCH);
        for (long earlier = fromEpoch; earlier < epoch; earlier++) {
            LeakEpochOutcome prior = leakEpochOutcome(earlier);
            if (prior.defer()) {
                return null;
            }
            if (prior.absent() || !prior.outcome().leakActive()) {
                continue;
            }
            Long priorPos = positionOnC(prior.boundary());
            if (priorPos == null || priorPos >= boundaryPos) {
                continue;
            }
            Boolean priorBurned = bondWouldBurnAtLeak(earlier, prior, pubkeyHex, bondBlock,
                    txHash, outputIndex, amount, bondPosition, depth + 1);
            if (priorBurned == null) {
                return null;
            }
            if (priorBurned) {
                return Boolean.FALSE;
            }
        }
        return bondAcceptedAndLiveAt(boundaryHash, boundaryPos, pubkeyHex, bondBlock, txHash,
                outputIndex, bondPosition);
    }

    private Boolean bondAcceptedAndLiveAt(Sha256Hash boundaryHash, long boundaryPos,
            String pubkeyHex, Sha256Hash bondBlock, Sha256Hash txHash, long outputIndex,
            long bondPosition) {
        AncestryFold fold;
        AncestryFold.Derived derived;
        try {
            fold = AncestryFold.walkFromVerifiedFloor(boundaryHash, boundaryPos, store, params, expectedEraId);
            derived = fold.derive(store);
        } catch (TransientCheckException e) {
            return null;
        } catch (BlockStoreException e) {
            return null;
        } catch (RuntimeException e) {
            return null;
        }
        if (!derived.acceptedStakeBlocks().contains(bondBlock)) {
            return Boolean.FALSE;
        }
        Long bondConfirmedPosition = fold.positionOf(bondBlock);
        if (bondConfirmedPosition == null) {
            return Boolean.FALSE;
        }
        List<AncestryFold.BranchGeneration> gens = generationsFor(derived, pubkeyHex);
        if (gens.isEmpty()) {
            return Boolean.FALSE;
        }
        AncestryFold.BranchGeneration latest = gens.get(gens.size() - 1);
        if (latest.startPosition() > bondConfirmedPosition) {
            return Boolean.FALSE; // retired older generation
        }
        if (latest.exitPosition() >= 0 && latest.exitPosition() <= boundaryPos) {
            return Boolean.FALSE;
        }
        if (latest.slashPosition() >= 0 && latest.slashPosition() <= boundaryPos) {
            return Boolean.FALSE;
        }
        long boundaryEpoch = boundaryPos / Math.max(1L, slotsPerEpoch);
        if (latest.releaseEpoch() >= 0 && latest.releaseEpoch() <= boundaryEpoch) {
            return Boolean.FALSE;
        }
        try {
            if (StakeService.bondSpentOnAncestry(bondBlock, txHash, outputIndex,
                    boundaryHash, boundaryPos, store)) {
                return Boolean.FALSE;
            }
        } catch (TransientCheckException e) {
            return null;
        } catch (BlockStoreException e) {
            return null;
        }
        return Boolean.TRUE;
    }

    // ------------------------------------------------------------------
    // helpers
    // ------------------------------------------------------------------

    static String hex(Sha256Hash hash) {
        return hash == null ? null : hash.toString().toLowerCase(Locale.ROOT);
    }

    static String hex(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    static String normalizeHex(String s) {
        if (s == null) {
            return null;
        }
        String out = s.trim();
        if (out.startsWith("0x") || out.startsWith("0X")) {
            out = out.substring(2);
        }
        return out.toLowerCase(Locale.ROOT);
    }

    static Sha256Hash parseHash(String s) {
        if (s == null) {
            return null;
        }
        String h = normalizeHex(s);
        if (h.length() != 64) {
            return null;
        }
        try {
            return Sha256Hash.wrap(h);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static byte[] decodeHex(String s) {
        if (s == null) {
            return null;
        }
        String h = normalizeHex(s);
        if (h.isEmpty() || (h.length() & 1) != 0) {
            return null;
        }
        byte[] out = new byte[h.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = Character.digit(h.charAt(i * 2), 16);
            int lo = Character.digit(h.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) {
                return null;
            }
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static byte[] decodeHexStrict(String s, String what) {
        byte[] out = decodeHex(s);
        if (out == null) {
            throw new SnapshotStateCollector.FailClosedException("malformed " + what);
        }
        return out;
    }
}
