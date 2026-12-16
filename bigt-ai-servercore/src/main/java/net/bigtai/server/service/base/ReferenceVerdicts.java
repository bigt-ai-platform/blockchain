package net.bigtai.server.service.base;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StablecoinPolicy;
import net.bigtai.core.Token;
import net.bigtai.core.TokenInfo;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.UTXO;
import net.bigtai.core.UserData;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.BlockStoreInterface.OutputSpentStatus;
import net.bigtai.core.Utils;

/**
 * One reference-verdict function shared by every site that decides whether a
 * beacon reference is accepted: proposal construction, the producer sweep, the
 * mint check, reward enforcement and confirmation.
 *
 * <p>References are applied in a deterministic ordered transition: each
 * accepted reference contributes its confirmation effects (confirmed block,
 * user-data/action/policy rows, UTXO spends, token/order confirmation state) to
 * an overlay that later references in the same beacon observe. The verdict is
 * evaluated at the beacon's own chainlength and never rewrites branch-derived
 * prior vetoes ({@code solid < 0}).
 */
public final class ReferenceVerdicts {

    private ReferenceVerdicts() {
    }

    private record OutpointKey(Sha256Hash blockHash, Sha256Hash txHash, long index) {
        static OutpointKey of(TransactionOutPoint op) {
            return new OutpointKey(op.getBlockHash(), op.getTxHash(), op.getIndex());
        }
    }

    /** One accepted reference's confirmation effect. */
    public static final class Effect {
        private final Sha256Hash blockHash;
        private final BlockType blockType;
        private final List<UserData> userData;

        Effect(Sha256Hash blockHash, BlockType blockType, List<UserData> userData) {
            this.blockHash = blockHash;
            this.blockType = blockType;
            this.userData = Collections.unmodifiableList(new ArrayList<>(userData));
        }

        public Sha256Hash blockHash() { return blockHash; }
        public BlockType blockType() { return blockType; }
        public List<UserData> userData() { return userData; }
    }

    /** One block's reference outcome on the confirming branch. */
    public record Outcome(String conflictKey, Sha256Hash blockHash, boolean accepted) {}

    /** The single result carried between all consumers. */
    public static final class Result {
        private final long beaconChainlength;
        private final List<Sha256Hash> ordered;
        private final Set<Sha256Hash> accepted;
        private final Set<Sha256Hash> vetoed;
        private final List<Effect> effects;
        private final List<Outcome> outcomes;
        private final Set<Sha256Hash> branchVetoed;
        private final Map<Sha256Hash, java.math.BigInteger> feeSurplus;

        Result(long beaconChainlength, List<Sha256Hash> ordered, Set<Sha256Hash> accepted,
                Set<Sha256Hash> vetoed, List<Effect> effects, List<Outcome> outcomes,
                Set<Sha256Hash> branchVetoed) {
            this(beaconChainlength, ordered, accepted, vetoed, effects, outcomes, branchVetoed,
                    Collections.emptyMap());
        }

        Result(long beaconChainlength, List<Sha256Hash> ordered, Set<Sha256Hash> accepted,
                Set<Sha256Hash> vetoed, List<Effect> effects, List<Outcome> outcomes,
                Set<Sha256Hash> branchVetoed, Map<Sha256Hash, java.math.BigInteger> feeSurplus) {
            this.beaconChainlength = beaconChainlength;
            this.ordered = Collections.unmodifiableList(ordered);
            this.accepted = Collections.unmodifiableSet(accepted);
            this.vetoed = Collections.unmodifiableSet(vetoed);
            this.effects = Collections.unmodifiableList(effects);
            this.outcomes = Collections.unmodifiableList(outcomes);
            this.branchVetoed = Collections.unmodifiableSet(branchVetoed);
            this.feeSurplus = Collections.unmodifiableMap(
                    feeSurplus == null ? Collections.emptyMap() : feeSurplus);
        }

        public long beaconChainlength() { return beaconChainlength; }
        public List<Sha256Hash> ordered() { return ordered; }
        public Set<Sha256Hash> accepted() { return accepted; }
        public Set<Sha256Hash> vetoed() { return vetoed; }
        public List<Effect> effects() { return effects; }
        public List<Outcome> outcomes() { return outcomes; }
        public Set<Sha256Hash> branchVetoed() { return branchVetoed; }
        public java.math.BigInteger feeSurplus(Sha256Hash hash) { return feeSurplus.get(hash); }
        public Map<Sha256Hash, java.math.BigInteger> feeSurpluses() { return feeSurplus; }
        public boolean wasEvaluated(Sha256Hash hash) {
            return accepted.contains(hash) || vetoed.contains(hash);
        }
        public boolean isAccepted(Sha256Hash hash) { return accepted.contains(hash); }
        public boolean isVetoed(Sha256Hash hash) { return vetoed.contains(hash); }
    }

    /** pos_state service: branch-indexed reference outcomes keyed by confirming beacon. */
    public static final String OUTCOME_SERVICE = "refout";

    /**
     * Branch-recorded outcomes at one reward position. Reading these is a
     * single pos_state lookup; it never loads referenced block bodies or walks
     * declared ancestry.
     */
    public static final class BranchRecorded {
        private final Set<Sha256Hash> accepted;
        private final Set<Sha256Hash> vetoed;

        BranchRecorded(Set<Sha256Hash> accepted, Set<Sha256Hash> vetoed) {
            this.accepted = Collections.unmodifiableSet(new LinkedHashSet<>(
                    accepted == null ? Set.of() : accepted));
            this.vetoed = Collections.unmodifiableSet(new LinkedHashSet<>(
                    vetoed == null ? Set.of() : vetoed));
        }

        public boolean isAccepted(Sha256Hash hash) {
            return hash != null && accepted.contains(hash);
        }

        public boolean isVetoed(Sha256Hash hash) {
            return hash != null && vetoed.contains(hash);
        }

        public boolean isRecorded(Sha256Hash hash) {
            return isAccepted(hash) || isVetoed(hash);
        }

        public Set<Sha256Hash> accepted() {
            return accepted;
        }

        public Set<Sha256Hash> vetoed() {
            return vetoed;
        }

        public Set<Sha256Hash> allRecorded() {
            Set<Sha256Hash> all = new LinkedHashSet<>(accepted);
            all.addAll(vetoed);
            return Collections.unmodifiableSet(all);
        }
    }

    /** Load the branch-recorded reference outcomes at {@code rewardParent}. */
    public static BranchRecorded recordedOnBranch(BlockStoreInterface store, Sha256Hash rewardParent)
            throws BlockStoreException {
        if (store == null || rewardParent == null) {
            return new BranchRecorded(Set.of(), Set.of());
        }
        ReferenceConflicts conflicts = new ReferenceConflicts(store, null, rewardParent);
        conflicts.preload();
        return new BranchRecorded(conflicts.acceptedOnAncestry, conflicts.branchVetoed);
    }

    private static String keyHash(String key) {
        if (key == null) {
            return "-";
        }
        return Sha256Hash.of(key.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    private static String outcomeKey(Sha256Hash beacon, String kind, String keyHash, Sha256Hash hash) {
        return Utils.HEX.encode(beacon.getBytes()) + "|" + kind + "|" + keyHash + "|" + hash;
    }

    private static final String SUMMARY_PREFIX = "sum|";

    private static String summaryKey(Sha256Hash beacon) {
        return SUMMARY_PREFIX + Utils.HEX.encode(beacon.getBytes());
    }

    private static Sha256Hash rewardParentOf(Sha256Hash beaconHash, BlockStoreInterface store) {
        if (beaconHash == null || store == null) {
            return null;
        }
        try {
            Block b = store.get(beaconHash);
            if (b == null || b.getBlockType() != BlockType.BLOCKTYPE_BEACON
                    || b.getTransactions() == null || b.getTransactions().isEmpty()
                    || b.getTransactions().get(0).getData() == null) {
                return null;
            }
            net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                    .parseChecked(b.getTransactions().get(0).getData());
            return ri == null ? null : ri.getPrevRewardHash();
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Record every outcome produced while confirming {@code beacon} on its
     * branch AND materialize the cumulative branch-position summary at this
     * beacon. A later reference queries that one summary at its parent: no
     * ancestry rescan and no loading of old referenced block bytes.
     */
    public static void recordOutcomes(BlockStoreInterface store, Sha256Hash beacon, Result result) {
        recordOutcomes(store, beacon, null, result);
    }

    /**
     * Record outcomes with the beacon's reward parent supplied explicitly by
     * the caller (already parsed from the beacon header), so recording never
     * re-reads the beacon body.
     */
    public static void recordOutcomes(BlockStoreInterface store, Sha256Hash beacon,
            Sha256Hash knownRewardParent, Result result) {
        if (store == null || beacon == null || result == null) {
            return;
        }
        try {
            for (Outcome outcome : result.outcomes()) {
                if (outcome == null || outcome.blockHash() == null) {
                    continue;
                }
                String kh = keyHash(outcome.conflictKey());
                String key = outcomeKey(beacon, outcome.accepted() ? "W" : "L", kh, outcome.blockHash());
                try {
                    store.savePosState(OUTCOME_SERVICE, key, outcome.blockHash().getBytes());
                } catch (UnsupportedOperationException unsupported) {
                    return;
                }
            }
            Map<String, Sha256Hash> winners = new LinkedHashMap<>();
            Set<Sha256Hash> accepted = new LinkedHashSet<>();
            Set<Sha256Hash> losing = new LinkedHashSet<>();
            Map<Sha256Hash, java.math.BigInteger> fees = new LinkedHashMap<>();
            Sha256Hash parent = knownRewardParent != null ? knownRewardParent
                    : rewardParentOf(beacon, store);
            if (parent != null && !Sha256Hash.ZERO_HASH.equals(parent)) {
                byte[] parentSummary = store.getPosState(OUTCOME_SERVICE, summaryKey(parent));
                if (parentSummary != null) {
                    parseSummary(new String(parentSummary, java.nio.charset.StandardCharsets.UTF_8),
                            winners, accepted, losing, fees);
                } else {
                    Block parentBlock = store.get(parent);
                    if (parentBlock == null) {
                        throw new VerificationException.MissingDependencyException(
                                "reference branch summary is missing at parent " + parent);
                    }
                    if (parentBlock.getBlockType() != BlockType.BLOCKTYPE_INITIAL) {
                        if (parentBlock.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                            throw new VerificationException(
                                    "anchor reward ancestry reaches a non-beacon parent: " + parent
                                            + " type=" + parentBlock.getBlockType());
                        }
                        throw new VerificationException.MissingDependencyException(
                                "reference branch summary is missing at parent beacon " + parent);
                    }
                    // A genesis parent has an explicit empty branch position.
                }
            }
            for (Outcome outcome : result.outcomes()) {
                if (outcome == null || outcome.blockHash() == null) {
                    continue;
                }
                if (outcome.accepted()) {
                    accepted.add(outcome.blockHash());
                    if (outcome.conflictKey() != null) {
                        winners.put(keyHash(outcome.conflictKey()), outcome.blockHash());
                    }
                } else {
                    losing.add(outcome.blockHash());
                }
            }
            losing.addAll(result.branchVetoed());
            accepted.addAll(result.accepted());
            fees.putAll(result.feeSurpluses());
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, Sha256Hash> e : winners.entrySet()) {
                sb.append("W|").append(e.getKey()).append('|').append(e.getValue()).append('\n');
            }
            java.util.List<Sha256Hash> sortedAccepted = new ArrayList<>(accepted);
            sortedAccepted.sort(Comparison::compareHash);
            for (Sha256Hash h : sortedAccepted) {
                sb.append("A|").append(h).append('\n');
            }
            java.util.List<Sha256Hash> sortedFees = new ArrayList<>(fees.keySet());
            sortedFees.sort(Comparison::compareHash);
            for (Sha256Hash h : sortedFees) {
                java.math.BigInteger fee = fees.get(h);
                if (fee != null && accepted.contains(h)) {
                    sb.append("F|").append(h).append('|').append(fee).append('\n');
                }
            }
            java.util.List<Sha256Hash> sortedLosing = new ArrayList<>(losing);
            sortedLosing.sort(Comparison::compareHash);
            for (Sha256Hash h : sortedLosing) {
                sb.append("L|").append(h).append('\n');
            }
            store.savePosState(OUTCOME_SERVICE, summaryKey(beacon),
                    sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            throw new TransientCheckException(
                    "reference outcomes could not be recorded for beacon " + beacon, e);
        }
    }

    private static final class Comparison {
        static int compareHash(Sha256Hash a, Sha256Hash b) {
            return a.toString().compareTo(b.toString());
        }
    }

    private static void parseSummary(String text, Map<String, Sha256Hash> winners,
            Set<Sha256Hash> accepted, Set<Sha256Hash> losing) {
        parseSummary(text, winners, accepted, losing, new HashMap<>());
    }

    private static void parseSummary(String text, Map<String, Sha256Hash> winners,
            Set<Sha256Hash> accepted, Set<Sha256Hash> losing,
            Map<Sha256Hash, java.math.BigInteger> fees) {
        if (text == null || text.isEmpty()) {
            return;
        }
        for (String line : text.split("\n")) {
            if (line.isEmpty()) {
                continue;
            }
            String[] parts = line.split("\\|", -1);
            try {
                if ("W".equals(parts[0]) && parts.length >= 3) {
                    Sha256Hash h = Sha256Hash.wrap(parts[2]);
                    winners.put(parts[1], h);
                    accepted.add(h);
                } else if ("A".equals(parts[0]) && parts.length >= 2) {
                    accepted.add(Sha256Hash.wrap(parts[1]));
                } else if ("F".equals(parts[0]) && parts.length >= 3) {
                    fees.put(Sha256Hash.wrap(parts[1]), new java.math.BigInteger(parts[2]));
                } else if ("L".equals(parts[0]) && parts.length >= 2) {
                    losing.add(Sha256Hash.wrap(parts[1]));
                }
            } catch (Exception ignore) {
                // malformed summary line: skip
            }
        }
    }

    /** Branch-local effects accumulated while applying references in order. */
    private static final class Effects {
        final long beaconChainlength;
        final Map<Sha256Hash, Boolean> verdicts = new HashMap<>();
        final Map<Sha256Hash, Block> blocks = new HashMap<>();
        final List<UserData> userData = new ArrayList<>();
        final List<Effect> effects = new ArrayList<>();
        final Map<OutpointKey, Sha256Hash> spentOutputs = new HashMap<>();
        final Map<Sha256Hash, Token> confirmedTokensByBlock = new HashMap<>();
        final Map<String, List<Token>> confirmedTokensById = new HashMap<>();
        final Set<Sha256Hash> confirmedOrders = new HashSet<>();

        Effects(long beaconChainlength) {
            this.beaconChainlength = beaconChainlength;
        }

        void accept(Block block) {
            Sha256Hash hash = block.getHash();
            verdicts.put(hash, Boolean.TRUE);
            blocks.put(hash, block);
            List<UserData> added = effectsOf(block);
            userData.addAll(added);
            effects.add(new Effect(hash, block.getBlockType(), added));
            recordSpends(block, hash);
            recordConfirmedToken(block, hash);
            if (block.getBlockType() == BlockType.BLOCKTYPE_ORDER_OPEN) {
                confirmedOrders.add(hash);
            }
        }

        void veto(Block block) {
            verdicts.put(block.getHash(), Boolean.FALSE);
            blocks.put(block.getHash(), block);
        }

        Boolean verdict(Sha256Hash hash) {
            return verdicts.get(hash);
        }

        private void recordSpends(Block block, Sha256Hash spender) {
            if (block.getTransactions() == null) {
                return;
            }
            for (Transaction tx : block.getTransactions()) {
                if (tx == null || tx.isCoinBase() || tx.getInputs() == null) {
                    continue;
                }
                for (TransactionInput in : tx.getInputs()) {
                    if (in == null || in.getOutpoint() == null) {
                        continue;
                    }
                    TransactionOutPoint op = in.getOutpoint();
                    if (op.getBlockHash() == null || op.getTxHash() == null) {
                        continue;
                    }
                    spentOutputs.putIfAbsent(OutpointKey.of(op), spender);
                }
            }
        }

        private void recordConfirmedToken(Block block, Sha256Hash hash) {
            if (block.getBlockType() != BlockType.BLOCKTYPE_TOKEN_CREATION
                    || block.getTransactions() == null || block.getTransactions().isEmpty()) {
                return;
            }
            Transaction tx = block.getTransactions().get(0);
            if (tx == null || tx.getData() == null) {
                return;
            }
            try {
                TokenInfo info = new TokenInfo().parse(tx.getData());
                Token token = info.getToken();
                if (token == null) {
                    return;
                }
                token.setConfirmed(true);
                token.setBlockHash(hash);
                confirmedTokensByBlock.put(hash, token);
                if (token.getTokenid() != null) {
                    confirmedTokensById.computeIfAbsent(token.getTokenid(), k -> new ArrayList<>()).add(token);
                }
            } catch (Exception ignore) {
                // Malformed token creation is rejected elsewhere; no overlay effect.
            }
        }
    }

    /** Confirmation-visible user-data rows produced by an accepted reference. */
    private static List<UserData> effectsOf(Block block) {
        List<UserData> out = new ArrayList<>();
        if (block == null || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return out;
        }
        BlockType type = block.getBlockType();
        if (type == BlockType.BLOCKTYPE_STABLECOIN_POLICY) {
            StablecoinPolicy policy = StablecoinPolicySupport.parsePolicy(block);
            if (policy == null) {
                return out;
            }
            Transaction tx = block.getTransactions().get(0);
            UserData row = new UserData();
            row.setBlockhash(block.getHash());
            row.setDataclassname(StablecoinPolicySupport.DATA_CLASS_NAME);
            row.setData(tx.getData());
            row.setPubKey(policy.getTokenid());
            row.setBlocktype(BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal());
            out.add(row);
        } else if (type == BlockType.BLOCKTYPE_SECURITY_ACTION
                || type == BlockType.BLOCKTYPE_SECURITY_CLAIM) {
            Transaction tx = block.getTransactions().get(0);
            if (tx == null || tx.getData() == null) {
                return out;
            }
            String pubKey = null;
            try {
                if (type == BlockType.BLOCKTYPE_SECURITY_ACTION) {
                    net.bigtai.core.SecurityActionInfo action =
                            new net.bigtai.core.SecurityActionInfo().parse(tx.getData());
                    pubKey = action == null ? null : action.computeActionId();
                } else {
                    net.bigtai.core.SecurityClaimInfo claim =
                            new net.bigtai.core.SecurityClaimInfo().parse(tx.getData());
                    pubKey = claim == null ? null : claim.computeNullifier();
                }
            } catch (Exception ignore) {
                pubKey = null;
            }
            UserData row = new UserData();
            row.setBlockhash(block.getHash());
            row.setDataclassname(tx.getDataClassName());
            row.setData(tx.getData());
            row.setPubKey(pubKey);
            row.setBlocktype(type.ordinal());
            out.add(row);
        }
        return out;
    }

    /**
     * Evaluate every referenced block at {@code beaconChainlength} in ordered,
     * branch-local transition order. Missing blocks are a retryable dependency;
     * handler/store failures propagate.
     */
    public static Result evaluate(long beaconChainlength, Collection<Sha256Hash> references,
            BlockStoreInterface store, ServiceBase base) throws BlockStoreException {
        return evaluate(beaconChainlength, references, store, base, null);
    }

    /**
     * Branch-anchored variant: {@code ancestryAnchor} is the confirming
     * beacon's reward parent (fixed before the candidate beacon is chosen).
     * Slashing applicability is judged on this branch, never on the SLASHING
     * container's submitter-chosen parent.
     */
    public static Result evaluate(long beaconChainlength, Collection<Sha256Hash> references,
            BlockStoreInterface store, ServiceBase base, Sha256Hash ancestryAnchor)
            throws BlockStoreException {
        Sha256Hash anchorParent = deriveAnchorParent(ancestryAnchor, references, store);
        return evaluate(beaconChainlength, references, store, base, ancestryAnchor, anchorParent);
    }

    /**
     * Explicit branch-anchored variant: {@code beaconRewardParent} is the
     * confirming beacon's own reward parent (never its submitter-chosen DAG
     * parent). Anchor conflicts are resolved strictly on that reward ancestry.
     */
    public static Result evaluate(long beaconChainlength, Collection<Sha256Hash> references,
            BlockStoreInterface store, ServiceBase base, Sha256Hash ancestryAnchor,
            Sha256Hash beaconRewardParent)
            throws BlockStoreException {
        if (references == null || references.isEmpty()) {
            return new Result(beaconChainlength, List.of(), new LinkedHashSet<>(), new LinkedHashSet<>(),
                    List.of(), List.of(), new LinkedHashSet<>());
        }
        if (store == null) {
            throw new VerificationException.MissingDependencyException(
                    "reference verdict store unavailable");
        }
        List<Sha256Hash> requested = new ArrayList<>(new LinkedHashSet<>(references));
        requested.removeIf(java.util.Objects::isNull);
        Effects effects = new Effects(beaconChainlength);
        ReferenceConflicts conflicts = new ReferenceConflicts(store, base, beaconRewardParent);
        // Read branch-indexed effects BEFORE loading candidate block bytes: a
        // pruned node must still reject a recorded-losing reference (and accept
        // an idempotent recorded winner) without fetching old block bodies.
        conflicts.preload();
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        Set<Sha256Hash> inSet = new LinkedHashSet<>();
        List<Sha256Hash> input = new ArrayList<>();
        Map<Sha256Hash, Boolean> state = new HashMap<>();
        Set<Sha256Hash> accepted = new LinkedHashSet<>();
        Set<Sha256Hash> vetoed = new LinkedHashSet<>();
        Set<Sha256Hash> vetoedSoFar = new HashSet<>();
        List<Sha256Hash> evaluationOrder = new ArrayList<>();
        for (Sha256Hash hash : requested) {
            if (conflicts.branchVetoed.contains(hash)) {
                state.put(hash, false);
                vetoed.add(hash);
                vetoedSoFar.add(hash);
                evaluationOrder.add(hash);
                conflicts.recordOutcome(null, hash, false);
                continue;
            }
            if (conflicts.acceptedOnAncestry.contains(hash)) {
                // The branch summary is the authoritative verdict for a fact
                // already accepted on this ancestry. Return it before loading
                // or revalidating the old body, so a pruned node and a node
                // retaining the bytes reach the same answer.
                state.put(hash, true);
                accepted.add(hash);
                evaluationOrder.add(hash);
                conflicts.recordOutcome(null, hash, true);
                continue;
            }
            Block block = loadBlock(hash, store);
            if (block == null) {
                throw new VerificationException.MissingDependencyException(
                        "referenced block " + hash + " is not stored");
            }
            blocks.put(hash, block);
            inSet.add(hash);
            input.add(hash);
        }
        input.sort((a, b) -> {
            Block left = blocks.get(a);
            Block right = blocks.get(b);
            // Handler dependency ordering is PRIMARY: action sequence order and
            // action-before-claim must not be defeated by an unrelated DAG
            // height. Generic height/hash only breaks ties with the same key.
            String leftKey = orderKey(base, left);
            String rightKey = orderKey(base, right);
            int c = leftKey.compareTo(rightKey);
            if (c != 0) {
                return c;
            }
            c = Long.compare(left.getHeight(), right.getHeight());
            return c != 0 ? c : a.toString().compareTo(b.toString());
        });

        Sha256Hash branchAnchor = beaconRewardParent != null ? beaconRewardParent : ancestryAnchor;
        for (Sha256Hash hash : input) {
            evaluateRecursive(hash, beaconChainlength, branchAnchor, store, base, blocks, inSet, state,
                    vetoedSoFar, accepted, vetoed, evaluationOrder, effects, conflicts, new HashSet<>());
        }
        Set<Sha256Hash> branchVetoed = new LinkedHashSet<>(conflicts.branchVetoed);
        branchVetoed.addAll(vetoedSoFar);
        Map<Sha256Hash, java.math.BigInteger> fees = new LinkedHashMap<>(conflicts.onAncestryFees);
        for (Map.Entry<Sha256Hash, Block> e : blocks.entrySet()) {
            if (accepted.contains(e.getKey()) && e.getValue() != null) {
                java.math.BigInteger fee = feeSurplusOf(e.getValue(), store);
                if (fee != null) {
                    fees.put(e.getKey(), fee);
                }
            }
        }
        return new Result(beaconChainlength, evaluationOrder, accepted, vetoed,
                effects.effects, conflicts.outcomes, branchVetoed, fees);
    }

    /**
     * Legacy callers passed either the confirming beacon itself or its reward
     * parent. If the block being evaluated names the candidate references it is
     * the confirming beacon, so its own reward parent is the scan start; an
     * ancestor context is scanned inclusively. A non-beacon block is kept as
     * the start marker so the scan rejects it deterministically.
     */
    private static Sha256Hash deriveAnchorParent(Sha256Hash ancestryAnchor,
            Collection<Sha256Hash> references, BlockStoreInterface store) throws BlockStoreException {
        if (ancestryAnchor == null || store == null) {
            return null;
        }
        Block anchor = store.get(ancestryAnchor);
        if (anchor == null) {
            // Missing ancestry is handled as a deferral only when an anchor
            // reference actually needs the ancestry query.
            return ancestryAnchor;
        }
        if (anchor.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
            return null;
        }
        if (anchor.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
            return ancestryAnchor;
        }
        try {
            net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                    .parseChecked(anchor.getTransactions().get(0).getData());
            if (ri != null && ri.getBlocks() != null && references != null) {
                for (Sha256Hash ref : references) {
                    if (ref != null && ri.getBlocks().contains(ref)) {
                        return ri.getPrevRewardHash();
                    }
                }
            }
        } catch (Exception ignore) {
            // Leave the beacon as the context; normal verification reports a
            // malformed reward header separately.
        }
        return ancestryAnchor;
    }

    /**
     * Deterministic conflict resolution for references with a handler-defined
     * conflict key (today: LayerAnchor (chainId, L1 height)). The accepted set
     * is built in reference order; an earlier accepted reference or an anchor
     * already referenced on the confirming beacon's reward ancestry wins, and
     * a later copy is vetoed. No local anchor table is consulted.
     */
    private static final class ReferenceConflicts {
        private final BlockStoreInterface store;
        private final ServiceBase base;
        private final Sha256Hash rewardParent;
        private final Map<String, Sha256Hash> acceptedHere = new LinkedHashMap<>();
        private final Map<String, Sha256Hash> onAncestry = new LinkedHashMap<>();
        private final Set<Sha256Hash> branchVetoed = new LinkedHashSet<>();
        private final Set<Sha256Hash> acceptedOnAncestry = new LinkedHashSet<>();
        private final Map<Sha256Hash, java.math.BigInteger> onAncestryFees = new LinkedHashMap<>();
        private final List<Outcome> outcomes = new ArrayList<>();
        private boolean ancestryLoaded;
        private RuntimeException deferredFailure;

        ReferenceConflicts(BlockStoreInterface store, ServiceBase base, Sha256Hash rewardParent) {
            this.store = store;
            this.base = base;
            this.rewardParent = rewardParent;
        }

        String keyOf(Block block) {
            if (block == null || base == null) {
                return null;
            }
            try {
                return base.handlerFor(block.getBlockType())
                        .map(handler -> handler.referenceConflictKey(block))
                        .orElse(null);
            } catch (Exception e) {
                return null;
            }
        }

        boolean conflicts(String key, Sha256Hash blockHash) throws BlockStoreException {
            if (key == null) {
                return false;
            }
            Sha256Hash prior = acceptedHere.get(key);
            if (prior != null && !prior.equals(blockHash)) {
                return true;
            }
            if (deferredFailure != null) {
                throw deferredFailure;
            }
            ensureAncestryLoaded();
            if (branchVetoed.contains(blockHash)) {
                return true;
            }
            Sha256Hash ancestor = onAncestry.get(keyHash(key));
            return ancestor != null && !ancestor.equals(blockHash);
        }

        void accept(String key, Sha256Hash blockHash) {
            if (key != null) {
                acceptedHere.putIfAbsent(key, blockHash);
            }
        }

        void recordOutcome(String key, Sha256Hash blockHash, boolean accepted) {
            outcomes.add(new Outcome(key, blockHash, accepted));
        }

        void preload() throws BlockStoreException {
            ensureAncestryLoaded();
        }

        private void ensureAncestryLoaded() throws BlockStoreException {
            if (ancestryLoaded) {
                return;
            }
            ancestryLoaded = true;
            if (rewardParent == null || store == null) {
                return;
            }
            byte[] summary;
            try {
                summary = store.getPosState(OUTCOME_SERVICE, summaryKey(rewardParent));
            } catch (Exception e) {
                throw new TransientCheckException(
                        "reference branch summary is unreadable at " + rewardParent, e);
            }
            if (summary != null) {
                parseSummary(new String(summary, java.nio.charset.StandardCharsets.UTF_8),
                        onAncestry, acceptedOnAncestry, branchVetoed, onAncestryFees);
                return;
            }
            Block parentBlock;
            try {
                parentBlock = store.get(rewardParent);
            } catch (Exception e) {
                throw new TransientCheckException(
                        "reference branch parent is unreadable at " + rewardParent, e);
            }
            if (parentBlock != null) {
                if (parentBlock.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                    return; // genesis is an explicit empty branch position
                }
                if (parentBlock.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                    throw new VerificationException(
                            "anchor reward ancestry reaches a non-beacon parent: " + rewardParent
                                    + " type=" + parentBlock.getBlockType());
                }
            }
            // Every confirmed beacon materializes its branch summary. A missing
            // row is missing state, never a trigger to rescan arbitrary history.
            throw new VerificationException.MissingDependencyException(
                    "reference branch summary is missing at " + rewardParent);
        }
    }

    private static String orderKey(ServiceBase base, Block block) {
        if (base == null || block == null) {
            return "";
        }
        try {
            return base.handlerFor(block.getBlockType())
                    .map(handler -> handler.preConfirmOrderKey(block))
                    .orElse("");
        } catch (Exception ignore) {
            return "";
        }
    }

    private static java.math.BigInteger feeSurplusOf(Block block, BlockStoreInterface store) {
        if (block == null || store == null) {
            return null;
        }
        try {
            net.bigtai.params.NetworkParameters params = store.getParams();
            if (params == null) {
                return null;
            }
            return net.bigtai.server.service.SlotService.computeFeeSurplus(block, store, params);
        } catch (Exception ignore) {
            // The consumer still computes it when the body is available and
            // defers when not; an unrecorded fee is never treated as zero.
            return null;
        }
    }

    private static Block loadBlock(Sha256Hash hash, BlockStoreInterface store)
            throws BlockStoreException {
        Block block = store.get(hash);
        if (block == null) {
            try {
                BlockWrap wrap = store.getBlockWrap(hash);
                block = wrap == null ? null : wrap.getBlock();
            } catch (Exception ignore) {
                block = null;
            }
        }
        return block;
    }

    private static boolean evaluateRecursive(Sha256Hash hash, long beaconChainlength,
            Sha256Hash ancestryAnchor, BlockStoreInterface store, ServiceBase base,
            Map<Sha256Hash, Block> blocks, Set<Sha256Hash> inSet,
            Map<Sha256Hash, Boolean> state, Set<Sha256Hash> vetoedSoFar,
            Set<Sha256Hash> accepted, Set<Sha256Hash> vetoed, List<Sha256Hash> evaluationOrder,
            Effects effects, ReferenceConflicts conflicts, Set<Sha256Hash> visiting)
            throws BlockStoreException {
        Boolean done = state.get(hash);
        if (done != null) {
            return done;
        }
        if (!visiting.add(hash)) {
            return true; // defensive cycle guard
        }
        Block block = blocks.get(hash);
        if (block == null) {
            block = loadBlock(hash, store);
            if (block == null) {
                throw new VerificationException.MissingDependencyException(
                        "referenced block " + hash + " is not stored");
            }
            blocks.put(hash, block);
        }
        boolean rejected = false;
        // Funding dependencies in this same beacon are applied first, so their
        // accepted effects are visible to this reference.
        if (block.getTransactions() != null) {
            for (Transaction tx : block.getTransactions()) {
                if (tx.isCoinBase() || tx.getInputs() == null) {
                    continue;
                }
                for (TransactionInput input : tx.getInputs()) {
                    if (input.getOutpoint() == null) {
                        continue;
                    }
                    Sha256Hash source = input.getOutpoint().getBlockHash();
                    if (source != null && inSet.contains(source) && !source.equals(hash)) {
                        boolean sourceAccepted = evaluateRecursive(source, beaconChainlength,
                                ancestryAnchor, store, base, blocks, inSet, state, vetoedSoFar,
                                accepted, vetoed, evaluationOrder, effects, conflicts, visiting);
                        if (!sourceAccepted) {
                            rejected = true;
                        }
                    }
                }
            }
        }
        String conflictKey = conflicts.keyOf(block);
        if (!rejected && conflicts.conflicts(conflictKey, hash)) {
            rejected = true;
        }
        if (!rejected) {
            Set<Sha256Hash> alreadyRejected = new HashSet<>(vetoedSoFar);
            alreadyRejected.addAll(conflicts.branchVetoed);
            BlockStoreInterface effective = effectiveStore(store, effects, alreadyRejected);
            rejected = !preConfirmAllows(block, beaconChainlength, ancestryAnchor, alreadyRejected,
                    effective, base);
        }
        visiting.remove(hash);
        state.put(hash, !rejected);
        evaluationOrder.add(hash);
        conflicts.recordOutcome(conflictKey, hash, !rejected);
        if (rejected) {
            vetoed.add(hash);
            vetoedSoFar.add(hash);
            conflicts.branchVetoed.add(hash);
            effects.veto(block);
        } else {
            conflicts.accept(conflictKey, hash);
            accepted.add(hash);
            effects.accept(block);
        }
        return !rejected;
    }

    /** The one pre-confirm predicate, at the beacon's chainlength. */
    public static boolean preConfirmAllows(Block referenced, long beaconChainlength,
            Set<Sha256Hash> rejectedReferences, BlockStoreInterface store, ServiceBase base)
            throws BlockStoreException {
        return preConfirmAllows(referenced, beaconChainlength, null, rejectedReferences, store, base);
    }

    /** Branch-anchored pre-confirm predicate. */
    public static boolean preConfirmAllows(Block referenced, long beaconChainlength,
            Sha256Hash ancestryAnchor, Set<Sha256Hash> rejectedReferences,
            BlockStoreInterface store, ServiceBase base) throws BlockStoreException {
        if (referenced == null) {
            return false;
        }
        if (referenced.getBlockType() == BlockType.BLOCKTYPE_SLASHING && ancestryAnchor != null) {
            // Verification applicability and confirmation apply must use the
            // confirming beacon's branch, not the container's chosen parent.
            if (!net.bigtai.server.service.StakeService.slashingAppliesOnBranch(
                    referenced, ancestryAnchor, store)) {
                return false;
            }
        }
        Optional<BlockTypeHandler> handler = base == null
                ? Optional.empty() : base.handlerFor(referenced.getBlockType());
        if (handler.isEmpty()) {
            return true;
        }
        SolidityContext ctx = SolidityContext.builder()
                .block(referenced).store(store).blockHash(referenced.getHash())
                .height(referenced.getHeight()).chainlength(beaconChainlength)
                .confirmation(false).rejectedReferences(rejectedReferences)
                .branchAnchor(ancestryAnchor).base(base).build();
        try {
            return handler.get().checkPreConfirm(ctx);
        } catch (TransientCheckException e) {
            throw e;
        } catch (BlockStoreException e) {
            throw e;
        } catch (Exception e) {
            throw new TransientCheckException(
                    "pre-confirm veto is not derivable for " + referenced.getHashAsString(), e);
        }
    }

    /**
     * Overlay view of the store carrying the earlier accepted references'
     * effects. Branch-derived prior vetoes (real {@code solid < 0} rows) are
     * preserved untouched; only the explicit branch verdicts from this beacon
     * are layered on top.
     */
    static BlockStoreInterface effectiveStore(BlockStoreInterface delegate, Effects effects) {
        return effectiveStore(delegate, effects, Collections.emptySet());
    }

    static BlockStoreInterface effectiveStore(BlockStoreInterface delegate, Effects effects,
            Set<Sha256Hash> branchVetoed) {
        if (delegate == null || effects == null) {
            return delegate;
        }
        return (BlockStoreInterface) Proxy.newProxyInstance(
                BlockStoreInterface.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    String name = method.getName();
                    try {
                        switch (name) {
                            case "toString":
                                return "ReferenceEffects[" + delegate + "]";
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return proxy == args[0];
                            case "getBlockEvaluationsByhashs": {
                                Sha256Hash h = (Sha256Hash) args[0];
                                Boolean verdict = effects.verdict(h);
                                if (verdict != null) {
                                    Block b = effects.blocks.get(h);
                                    long height = b == null ? 0L : b.getHeight();
                                    if (verdict) {
                                        return BlockEvaluation.build(h, height, effects.beaconChainlength,
                                                0L, 0L, 2L, true);
                                    }
                                    return BlockEvaluation.build(h, height, -1L, 0L, 0L, -1L, false);
                                }
                                Object real = invoke(delegate, method, args);
                                if (branchVetoed != null && branchVetoed.contains(h)) {
                                    long height = 0L;
                                    if (real instanceof BlockEvaluation e) {
                                        height = e.getHeight();
                                    }
                                    return BlockEvaluation.build(h, height, -1L, 0L, 0L, -1L, false);
                                }
                                // Local solid<0 parking is NOT a branch fact:
                                // normalize it away for the branch evaluation.
                                if (real instanceof BlockEvaluation e && e.getSolid() < 0) {
                                    return BlockEvaluation.build(h, e.getHeight(), e.getChainlength() < 0 ? 0L
                                            : e.getChainlength(), 0L, 0L, 0L, false);
                                }
                                return real;
                            }
                            case "isBlockConfirmed": {
                                Sha256Hash h = (Sha256Hash) args[0];
                                Boolean verdict = effects.verdict(h);
                                if (verdict != null) {
                                    return verdict;
                                }
                                break;
                            }
                            case "getBlockWrap": {
                                Sha256Hash h = (Sha256Hash) args[0];
                                Boolean verdict = effects.verdict(h);
                                if (verdict != null) {
                                    Block b = effects.blocks.get(h);
                                    if (b == null) {
                                        b = (Block) invoke(delegate, net.bigtai.store.BlockStoreInterface.class
                                                .getMethod("get", Sha256Hash.class), new Object[] { h });
                                    }
                                    BlockEvaluation eval = verdict
                                            ? BlockEvaluation.build(h, b == null ? 0 : b.getHeight(),
                                                    effects.beaconChainlength, 0L, 0L, 2L, true)
                                            : BlockEvaluation.build(h, b == null ? 0 : b.getHeight(),
                                                    -1L, 0L, 0L, -1L, false);
                                    return b == null ? null : new BlockWrap(b, eval, b.getParams());
                                }
                                break;
                            }
                            case "getUserDataListByBlocktype": {
                                int blocktype = (Integer) args[0];
                                List<UserData> merged = new ArrayList<>();
                                Object real = invoke(delegate, method, args);
                                if (real instanceof List<?> list) {
                                    for (Object row : list) {
                                        merged.add((UserData) row);
                                    }
                                }
                                for (UserData added : effects.userData) {
                                    if (added.getBlocktype() == blocktype && !containsRow(merged, added)) {
                                        merged.add(added);
                                    }
                                }
                                return merged;
                            }
                            case "getUserDataListWithBlocktypePubKeyList": {
                                int blocktype = (Integer) args[0];
                                @SuppressWarnings("unchecked")
                                List<String> keys = (List<String>) args[1];
                                List<UserData> merged = new ArrayList<>();
                                Object real = invoke(delegate, method, args);
                                if (real instanceof List<?> list) {
                                    for (Object row : list) {
                                        merged.add((UserData) row);
                                    }
                                }
                                for (UserData added : effects.userData) {
                                    if (added.getBlocktype() == blocktype && added.getPubKey() != null
                                            && keys != null && keys.contains(added.getPubKey())
                                            && !containsRow(merged, added)) {
                                        merged.add(added);
                                    }
                                }
                                return merged;
                            }
                            case "getTransactionOutput": {
                                Sha256Hash blockHash = (Sha256Hash) args[0];
                                Sha256Hash txHash = (Sha256Hash) args[1];
                                long index = ((Number) args[2]).longValue();
                                UTXO utxo = (UTXO) invoke(delegate, method, args);
                                return applySpend(utxo, new OutpointKey(blockHash, txHash, index), effects);
                            }
                            case "getTransactionOutputs": {
                                Sha256Hash blockHash = (Sha256Hash) args[0];
                                Sha256Hash txHash = (Sha256Hash) args[1];
                                @SuppressWarnings("unchecked")
                                Collection<Long> indices = (Collection<Long>) args[2];
                                Map<Long, UTXO> real = new LinkedHashMap<>();
                                Object value = invoke(delegate, method, args);
                                if (value instanceof Map<?, ?> map) {
                                    for (Map.Entry<?, ?> e : map.entrySet()) {
                                        real.put(((Number) e.getKey()).longValue(), (UTXO) e.getValue());
                                    }
                                }
                                if (indices != null) {
                                    for (Long idx : indices) {
                                        if (idx != null && real.containsKey(idx)) {
                                            real.put(idx, applySpend(real.get(idx),
                                                    new OutpointKey(blockHash, txHash, idx), effects));
                                        }
                                    }
                                }
                                return real;
                            }
                            case "getOutputSpentStatus": {
                                @SuppressWarnings("unchecked")
                                Collection<TransactionOutPoint> outpoints =
                                        (Collection<TransactionOutPoint>) args[0];
                                Map<TransactionOutPoint, OutputSpentStatus> real = new LinkedHashMap<>();
                                Object value = invoke(delegate, method, args);
                                if (value instanceof Map<?, ?> map) {
                                    for (Map.Entry<?, ?> e : map.entrySet()) {
                                        real.put((TransactionOutPoint) e.getKey(),
                                                (OutputSpentStatus) e.getValue());
                                    }
                                }
                                if (outpoints != null) {
                                    for (TransactionOutPoint op : outpoints) {
                                        if (op == null) {
                                            continue;
                                        }
                                        Sha256Hash spender = effects.spentOutputs.get(OutpointKey.of(op));
                                        if (spender != null) {
                                            real.put(op, new OutputSpentStatus(true, spender,
                                                    effects.beaconChainlength));
                                        }
                                    }
                                }
                                return real;
                            }
                            case "getTokenID": {
                                String tokenid = (String) args[0];
                                List<Token> merged = new ArrayList<>();
                                Object real = invoke(delegate, method, args);
                                if (real instanceof List<?> list) {
                                    for (Object row : list) {
                                        Token token = (Token) row;
                                        if (token.getBlockHash() != null
                                                && effects.confirmedTokensByBlock.containsKey(token.getBlockHash())) {
                                            token.setConfirmed(true);
                                        }
                                        merged.add(token);
                                    }
                                }
                                List<Token> added = effects.confirmedTokensById.get(tokenid);
                                if (added != null) {
                                    for (Token token : added) {
                                        boolean present = false;
                                        for (Token existing : merged) {
                                            if (token.getBlockHash() != null
                                                    && token.getBlockHash().equals(existing.getBlockHash())) {
                                                present = true;
                                                break;
                                            }
                                        }
                                        if (!present) {
                                            merged.add(token);
                                        }
                                    }
                                }
                                return merged;
                            }
                            case "getTokenByBlockHash": {
                                Sha256Hash hash = (Sha256Hash) args[0];
                                Token token = (Token) invoke(delegate, method, args);
                                Token added = effects.confirmedTokensByBlock.get(hash);
                                if (added != null) {
                                    if (token == null) {
                                        return added;
                                    }
                                    token.setConfirmed(true);
                                }
                                return token;
                            }
                            case "getTokenAnyConfirmed": {
                                String tokenid = (String) args[0];
                                long tokenIndex = ((Number) args[1]).longValue();
                                List<Token> added = effects.confirmedTokensById.get(tokenid);
                                if (added != null) {
                                    for (Token token : added) {
                                        if (token.getTokenindex() == tokenIndex) {
                                            return true;
                                        }
                                    }
                                }
                                break;
                            }
                            case "getTokenIssuingConfirmedBlock": {
                                String tokenid = (String) args[0];
                                long tokenIndex = ((Number) args[1]).longValue();
                                List<Token> added = effects.confirmedTokensById.get(tokenid);
                                if (added != null) {
                                    for (Token token : added) {
                                        if (token.getTokenindex() == tokenIndex
                                                && effects.blocks.containsKey(token.getBlockHash())) {
                                            Block b = effects.blocks.get(token.getBlockHash());
                                            return new BlockWrap(b, BlockEvaluation.build(
                                                    b.getHash(), b.getHeight(),
                                                    effects.beaconChainlength, 0L, 0L, 2L, true),
                                                    b.getParams());
                                        }
                                    }
                                }
                                break;
                            }
                            case "getOrder": {
                                Sha256Hash orderHash = (Sha256Hash) args[0];
                                OrderRecord order = (OrderRecord) invoke(delegate, method, args);
                                if (order == null && effects.confirmedOrders.contains(orderHash)) {
                                    order = confirmOrderRecord(effects.blocks.get(orderHash), delegate);
                                }
                                if (order != null && effects.confirmedOrders.contains(order.getBlockHash())) {
                                    order.setConfirmed(true);
                                }
                                return order;
                            }
                            default:
                                break;
                        }
                        return invoke(delegate, method, args);
                    } catch (InvocationTargetException e) {
                        Throwable cause = e.getCause();
                        if (cause instanceof RuntimeException re) {
                            throw re;
                        }
                        if (cause instanceof Error er) {
                            throw er;
                        }
                        throw cause;
                    }
                });
    }

    private static boolean containsRow(List<UserData> rows, UserData candidate) {
        for (UserData row : rows) {
            if (java.util.Objects.equals(row.getBlockhash(), candidate.getBlockhash())
                    && java.util.Objects.equals(row.getBlocktype(), candidate.getBlocktype())
                    && java.util.Objects.equals(row.getDataclassname(), candidate.getDataclassname())
                    && java.util.Objects.equals(row.getPubKey(), candidate.getPubKey())) {
                return true;
            }
        }
        return false;
    }

    private static UTXO applySpend(UTXO utxo, OutpointKey key, Effects effects) {
        if (utxo == null) {
            return null;
        }
        Sha256Hash spender = effects.spentOutputs.get(key);
        if (spender != null) {
            utxo.setSpent(true);
            utxo.setSpenderBlockHash(spender);
            utxo.setConfirmed(true);
        }
        return utxo;
    }

    private static OrderRecord confirmOrderRecord(Block block, BlockStoreInterface store) {
        if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_ORDER_OPEN
                || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return null;
        }
        try {
            Transaction tx = block.getTransactions().get(0);
            OrderOpenInfo info = new OrderOpenInfo().parse(tx.getData());
            int decimals = 0;
            Token token = null;
            String tokenid = info.buy() ? info.getTargetTokenid() : info.getOfferTokenid();
            try {
                List<Token> tokens = store.getTokenID(tokenid);
                if (tokens != null && !tokens.isEmpty()) {
                    token = tokens.get(0);
                    decimals = token.getDecimals();
                }
            } catch (Exception ignore) {
                // decimals are not part of authorization applicability
            }
            return new OrderRecord(block.getHash(), net.bigtai.core.Sha256Hash.ZERO_HASH,
                    info.getOfferValue(), info.getOfferTokenid(), true, false, null,
                    info.getTargetValue(), info.getTargetTokenid(), info.getBeneficiaryPubKey(),
                    info.getValidToTime(), info.getValidFromTime(),
                    info.buy() ? "BUY" : "SELL", info.getBeneficiaryAddress(),
                    info.getOrderBaseToken(), info.getPrice(), decimals);
        } catch (Exception ignore) {
            return null;
        }
    }

    private static Object invoke(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            method.setAccessible(true);
            return method.invoke(target, args);
        } catch (InvocationTargetException e) {
            throw e;
        }
    }
}
