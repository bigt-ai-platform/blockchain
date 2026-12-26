package net.bigtai.server.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BridgeSigningRecord;
import net.bigtai.core.BridgeValidatorSetCommitment;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.TXReward;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.store.BlockStoreInterface;

@Service
public class SlashingService {

    private static final Logger log = LoggerFactory.getLogger(SlashingService.class);

    /**
     * Votes are pruned by EPOCH AGE, not by a raw count, so a validator cannot
     * push a slashable vote out of the window by voting a lot. A vote stays for
     * this many epochs past the newest vote; an older vote can no longer form a
     * slashable pair with a new vote. A hard cap bounds memory against a
     * spammy validator (only ~32 votes/epoch are possible in practice).
     */
    private static final int SLASHING_LOOKBACK_EPOCHS = 8;
    /**
     * Item 7 (2026-12-19 review): a vote is accepted up to
     * {@link CasperService#FAR_FUTURE_TARGET_SLACK_EPOCHS} ahead of the chain, so
     * the retained window must also cover that slack. Pruning only the lookback
     * behind the newest vote let one in-bound far-future vote delete a pair that
     * was still evaluable.
     */
    private static final int PRUNE_LOOKBACK_EPOCHS = 20;
    private static final int MAX_VOTE_HISTORY = 4096;

    private final ConcurrentHashMap<String, List<AttestationData>> voteHistory = new ConcurrentHashMap<>();
    /** SLS-N1: one pos_state row per vote; append is O(1). */
    private static final String VOTE_PREFIX = "attv_";

    /**
     * C-4 (2026-12-04 review): evidence pairs already accepted by the HTTP
     * proof endpoint. A repeated submission of the SAME pair used to run two
     * full attestation verifications and propose another slashing block every
     * time. Bounded and process-local: on overflow it is cleared (a later
     * duplicate is re-processed; applying a slash is idempotent).
     */
    private static final int MAX_HANDLED_PROOFS = 8192;
    private final java.util.Set<String> handledProofs = ConcurrentHashMap.newKeySet();

    /**
     * 2026-12-19 review: structural evidence validity checked BEFORE the
     * dedup key is built. The key serializes the head hash and validator key,
     * so both must be present; a request omitting {@code beaconBlockHash}
     * reached {@link #claimProof} and threw a NullPointerException before the
     * signature check could reject it with 403.
     */
    public static boolean isWellFormedEvidence(AttestationData att) {
        return att != null
                && att.getValidatorPubkey() != null && att.getValidatorPubkey().length > 0
                && att.getBeaconBlockHash() != null;
    }

    /** True exactly once per distinct evidence pair in this process. */
    public boolean claimProof(AttestationData a, AttestationData b) {
        if (!isWellFormedEvidence(a) || !isWellFormedEvidence(b)) {
            return false;
        }
        String key = proofKey(a, b);
        if (!handledProofs.add(key)) {
            return false;
        }
        if (handledProofs.size() > MAX_HANDLED_PROOFS) {
            handledProofs.clear();
        }
        return true;
    }

    /** Releases a claim whose submission failed, so a retry is still possible. */
    public void releaseProof(AttestationData a, AttestationData b) {
        if (isWellFormedEvidence(a) && isWellFormedEvidence(b)) {
            handledProofs.remove(proofKey(a, b));
        }
    }

    /**
     * F5: claim a bridge-sidecar evidence key exactly once per process before
     * the expensive signature verification or block proposal.
     */
    public boolean claimProofKey(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        if (!handledProofs.add("key|" + key)) {
            return false;
        }
        if (handledProofs.size() > MAX_HANDLED_PROOFS) {
            handledProofs.clear();
        }
        return true;
    }

    /** Releases a bridge-sidecar claim whose submission failed. */
    public void releaseProofKey(String key) {
        if (key != null && !key.isEmpty()) {
            handledProofs.remove("key|" + key);
        }
    }

    private String proofKey(AttestationData a, AttestationData b) {
        String ka = serialize(a);
        String kb = serialize(b);
        return ka.compareTo(kb) <= 0 ? ka + "\n" + kb : kb + "\n" + ka;
    }

    @Autowired
    private StakeService stakeService;

    @Autowired
    private StoreService storeService;

    @PostConstruct
    public void restoreState() {
        // Idempotent reload: rebuild from persisted state, never merge into a
        // stale in-memory map.
        voteHistory.clear();
        try {
            BlockStoreInterface store = storeService.getStore();
            try {
                Map<String, byte[]> saved = store.getPosStateByService("slash");
                for (Map.Entry<String, byte[]> e : saved.entrySet()) {
                    if (e.getKey().startsWith("att_")) {
                        String pubkeyHex = e.getKey().substring(4);
                        List<AttestationData> list = parseHistory(
                                new String(e.getValue(), java.nio.charset.StandardCharsets.UTF_8));
                        if (!list.isEmpty()) {
                            voteHistory.put(pubkeyHex, list);
                        }
                    } else if (e.getKey().startsWith(VOTE_PREFIX)) {
                        // SLS-N1: append-only per-vote rows.
                        AttestationData att = parsePersisted(
                                new String(e.getValue(), java.nio.charset.StandardCharsets.UTF_8));
                        if (att == null || att.getValidatorPubkey() == null) {
                            continue;
                        }
                        String pubkeyHex = Utils.HEX.encode(att.getValidatorPubkey());
                        List<AttestationData> list = voteHistory.computeIfAbsent(pubkeyHex,
                                k -> new ArrayList<>());
                        boolean duplicate = false;
                        for (AttestationData known : list) {
                            if (sameVote(known, att)) {
                                duplicate = true;
                                break;
                            }
                        }
                        if (!duplicate) {
                            list.add(att);
                        }
                    }
                }
            } finally {
                store.close();
            }
        } catch (Exception e) {
            log.trace("No prior slashing state to restore", e);
        }
    }

    /** Parses a persisted per-validator vote list ("slot|...|sig" entries joined by ';'). */
    private List<AttestationData> parseHistory(String raw) {
        List<AttestationData> list = new ArrayList<>();
        if (raw == null || raw.isEmpty()) {
            return list;
        }
        for (String entry : raw.split(";")) {
            AttestationData att = parsePersisted(entry);
            if (att != null) {
                list.add(att);
            }
        }
        return list;
    }

    private AttestationData parsePersisted(String raw) {
        try {
            String[] parts = raw.split("\\|");
            if (parts.length < 3) {
                return null;
            }
            AttestationData att = new AttestationData();
            att.setSlot(Long.parseLong(parts[0]));
            att.setBeaconBlockHash(Sha256Hash.wrap(Utils.HEX.decode(parts[1])));
            att.setValidatorPubkey(Utils.HEX.decode(parts[2]));
            if (parts.length >= 4) att.setEpoch(Long.parseLong(parts[3]));
            if (parts.length >= 5) att.setSourceEpoch(Long.parseLong(parts[4]));
            if (parts.length >= 6) att.setTargetEpoch(Long.parseLong(parts[5]));
            if (parts.length >= 7 && !parts[6].isEmpty()) {
                att.setSourceCheckpoint(Sha256Hash.wrap(Utils.HEX.decode(parts[6])));
            }
            if (parts.length >= 8 && !parts[7].isEmpty()) {
                att.setTargetCheckpoint(Sha256Hash.wrap(Utils.HEX.decode(parts[7])));
            }
            if (parts.length >= 9 && !parts[8].isEmpty()) {
                att.setSignature(Utils.HEX.decode(parts[8]));
            }
            if (parts.length >= 10 && !parts[9].isEmpty()) {
                att.setRandaoCommitment(Utils.HEX.decode(parts[9]));
            }
            if (parts.length >= 11 && !parts[10].isEmpty()) {
                att.setRandaoReveal(Utils.HEX.decode(parts[10]));
            }
            if (parts.length >= 12 && !parts[11].isEmpty()) {
                att.setBridgeCheckpointSignature(Utils.HEX.decode(parts[11]));
            }
            return att;
        } catch (Exception e) {
            return null;
        }
    }

    private String serialize(AttestationData att) {
        StringBuilder sb = new StringBuilder();
        sb.append(att.getSlot()).append('|')
                .append(att.getBeaconBlockHash() != null ? att.getBeaconBlockHash().toString() : "").append('|')
                .append(att.getValidatorPubkey() != null ? Utils.HEX.encode(att.getValidatorPubkey()) : "")
                .append('|').append(att.getEpoch()).append('|')
                .append(att.getSourceEpoch()).append('|').append(att.getTargetEpoch()).append('|')
                .append(att.getSourceCheckpoint() != null ? att.getSourceCheckpoint().toString() : "").append('|')
                .append(att.getTargetCheckpoint() != null ? att.getTargetCheckpoint().toString() : "").append('|')
                .append(att.getSignature() != null ? Utils.HEX.encode(att.getSignature()) : "").append('|')
                // H11: the commit/reveal pair must survive a restart, or a
                // prior attestation cannot evidence a later missing reveal.
                .append(att.getRandaoCommitment() != null ? Utils.HEX.encode(att.getRandaoCommitment()) : "")
                .append('|')
                .append(att.getRandaoReveal() != null ? Utils.HEX.encode(att.getRandaoReveal()) : "")
                // H1: the bridge sidecar signature is covered by the vote
                // signature, so persisted evidence must keep it or the
                // restored attestation's message hash (and signature) changes.
                .append('|')
                .append(att.getBridgeCheckpointSignature() != null
                        ? Utils.HEX.encode(att.getBridgeCheckpointSignature()) : "");
        return sb.toString();
    }

    /** SLS-N1: append ONE vote, O(1) in the validator's history size. */
    private void persistAttestation(AttestationData att) {
        try {
            BlockStoreInterface store = storeService.getStore();
            try {
                store.savePosState("slash", voteKey(att),
                        serialize(att).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } finally {
                store.close();
            }
        } catch (Exception e) {
            log.debug("Failed to persist slashing vote", e);
        }
    }

    private void deleteAttestation(AttestationData att) {
        try {
            BlockStoreInterface store = storeService.getStore();
            try {
                store.deletePosState("slash", voteKey(att));
            } finally {
                store.close();
            }
        } catch (Exception e) {
            log.debug("Failed to delete pruned slashing vote", e);
        }
    }

    private static String voteKey(AttestationData att) {
        String pubkey = att.getValidatorPubkey() == null ? "" : Utils.HEX.encode(att.getValidatorPubkey());
        String target = att.getTargetCheckpoint() == null ? "" : att.getTargetCheckpoint().toString();
        return VOTE_PREFIX + pubkey + "_" + att.getSlot() + "_" + att.getTargetEpoch() + "_" + target;
    }

    /**
     * Oldest target epoch retained: the newest vote minus the lookback and the
     * acceptance slack, capped at zero.
     */
    static long pruneCutEpoch(long newestTargetEpoch) {
        return Math.max(0L, newestTargetEpoch - PRUNE_LOOKBACK_EPOCHS);
    }

    /**
     * Records a vote in the per-validator history, pruning by EPOCH AGE (a vote
     * older than the lookback plus the acceptance slack past the newest can no
     * longer form a slashable pair) and persisting the full history.
     */
    private void recordVote(AttestationData att) {
        recordVote(att, -1L);
    }

    /**
     * 2026-12-20 review item 10: prune against the CHAIN epoch (20 epochs
     * retained), not the validator's own newest target. A single in-bound
     * far-future vote could otherwise move the cut and delete an evaluable pair
     * (18 was also two epochs short of the embeddable range).
     */
    private void recordVote(AttestationData att, long chainEpoch) {
        String key = Utils.HEX.encode(att.getValidatorPubkey());
        List<AttestationData> history = voteHistory.computeIfAbsent(key, k -> new ArrayList<>());
        synchronized (history) {
            // C-4 (2026-12-04 review): dedupe against the WHOLE history, not
            // just the last entry. Re-delivery of an already-known vote (the
            // normal case on a gossip mesh) used to rewrite the validator's
            // entire persisted history every time. An exact duplicate changes
            // nothing, so it must not reach persistAttestation at all.
            for (AttestationData v : history) {
                if (sameVote(v, att)) {
                    return;
                }
            }
            // H2 (2026-12-03 review): prune on the CHAIN target epoch axis.
            // Using `att.getEpoch()` (the clock/slot epoch) pruned every
            // historical chain vote whenever a slot was far ahead of the
            // confirmed chainlength, so the conflicting pair was lost before it
            // could be detected. -1 marks "no target" and is never pruned.
            List<AttestationData> pruned = new ArrayList<>();
            // If the chain epoch could not be read, SKIP pruning rather than
            // fall back to the validator's own newest target: a single
            // far-future vote (or a transient store failure) must never move
            // the cut and erase an earlier evidence pair on this node. The
            // MAX_VOTE_HISTORY bound below still caps memory.
            if (chainEpoch >= 0) {
                long cut = pruneCutEpoch(chainEpoch);
                for (java.util.Iterator<AttestationData> it = history.iterator(); it.hasNext();) {
                    AttestationData v = it.next();
                    if (v.getTargetEpoch() >= 0 && v.getTargetEpoch() < cut) {
                        pruned.add(v);
                        it.remove();
                    }
                }
            }
            history.add(att);
            trimTarget(history, att.getTargetEpoch(), att.getTargetCheckpoint());
            while (history.size() > MAX_VOTE_HISTORY) {
                pruned.add(history.remove(0));
            }
            persistAttestation(att);
            for (AttestationData old : pruned) {
                deleteAttestation(old);
            }
        }
    }

    /**
     * 2026-12-20 review item 10: key the history by
     * {@code (target epoch, target checkpoint)}, the only identity that matters
     * for a consistent validator. Slot, head and source epoch are NOT part of it:
     * 4096 filler votes that differ only in those fields used to push the real
     * vote out of the bounded history. Two different target checkpoints for one
     * epoch stay distinct — that is exactly the form-(b) double vote we keep.
     *
     * <p>Detection still runs BEFORE this dedup: the first vote of a conflicting
     * pair is already in the list when the second one is scanned, so collapsing
     * afterwards cannot erase the evidence.
     */
    private boolean sameVote(AttestationData a, AttestationData b) {
        // 2026-12-21 review item 7: the identity must keep slot and head.
        // Collapsing a target to one entry dropped a later same-slot vote and
        // with it the double-vote evidence (and dropped a later source epoch
        // needed for surround evidence). Fillers are bounded per target instead
        // (see trimTarget), not by losing evidence. The source epoch is excluded
        // so source-epoch filler votes collapse.
        return a.getSlot() == b.getSlot()
                && java.util.Objects.equals(a.getBeaconBlockHash(), b.getBeaconBlockHash())
                && a.getTargetEpoch() == b.getTargetEpoch()
                && java.util.Objects.equals(a.getTargetCheckpoint(), b.getTargetCheckpoint());
    }

    /** Per-(target, checkpoint) retained entries; fillers cannot evict evidence. */
    private static final int MAX_PER_TARGET = 8;

    /**
     * Keep the first and last vote, plus the min/max source epochs, for one
     * (target epoch, target checkpoint). Everything else is filler: it can be
     * re-offered, but it cannot push the evidence out of the bounded history.
     */
    private void trimTarget(List<AttestationData> history, long targetEpoch, Sha256Hash targetCheckpoint) {
        List<AttestationData> group = new ArrayList<>();
        for (AttestationData v : history) {
            if (v.getTargetEpoch() == targetEpoch
                    && java.util.Objects.equals(v.getTargetCheckpoint(), targetCheckpoint)) {
                group.add(v);
            }
        }
        if (group.size() <= MAX_PER_TARGET) {
            return;
        }
        AttestationData first = group.get(0);
        AttestationData last = group.get(group.size() - 1);
        AttestationData minSource = first;
        AttestationData maxSource = first;
        for (AttestationData v : group) {
            if (v.getSourceEpoch() < minSource.getSourceEpoch()) {
                minSource = v;
            }
            if (v.getSourceEpoch() > maxSource.getSourceEpoch()) {
                maxSource = v;
            }
        }
        java.util.Set<AttestationData> keep = java.util.Collections.newSetFromMap(
                new java.util.IdentityHashMap<>());
        keep.add(first);
        keep.add(last);
        keep.add(minSource);
        keep.add(maxSource);
        for (java.util.Iterator<AttestationData> it = history.iterator(); it.hasNext();) {
            AttestationData v = it.next();
            if (v.getTargetEpoch() == targetEpoch
                    && java.util.Objects.equals(v.getTargetCheckpoint(), targetCheckpoint)
                    && !keep.contains(v)) {
                it.remove();
            }
        }
    }

    /**
     * Ethereum's slashable double-vote forms:
     * <p>(a) same slot, two different heads (beacon block hashes), and
     * <p>(b) same target epoch, two different target checkpoints.
     *
     * <p>Form (b) was disabled for a real reason: during the FIRST confirmed
     * position of an epoch the boundary used to be node-local, so honest
     * validators attesting in that window produced different targets (the
     * 4-node prodsim slashed all four). Two things now make it safe, and both
     * are conditions of this rule:
     * <ol>
     *   <li>{@code ValidatorDutyService} ABSTAINS unless the target is the
     *       cached, chain-derived canonical checkpoint for the epoch, so no
     *       honest attestation carries a transient target any more.</li>
     *   <li>The signing guard refuses a second attestation in the SAME target
     *       epoch with a different target checkpoint (or source epoch), so an
     *       honest key can never produce the pair this form matches. A node
     *       that lost or rolled back its duty record is the case the penalty
     *       exists for.</li>
     * </ol>
     *
     * <p>K10 (2026-12-02): this is a fresh-genesis rule. A pre-reset chain
     * already contains honest same-epoch target pairs from the epoch-2528
     * race; enabling it there would retroactively slash them, which is why it
     * ships with a new genesis rather than behind a height gate.
     *
     * <p>Both checkpoints must be non-null and non-zero: a null/zero target is
     * the transient placeholder the exclusion registry also ignores, and two
     * different placeholders are not a finality vote at all.
     *
     * <p>The caller is responsible for the two attestations belonging to the
     * SAME validator and being {@link AttestationData#authentic authenticated};
     * every call site already enforces both. Form (b) does not compare heads:
     * a validator may not cast two different finality votes for one epoch even
     * when the head is unchanged.
     *
     * <p>Surround detection stays disabled — its disproof is the source-epoch
     * regression, which is a separate rule from this one.
     */
    public static boolean isDoubleVote(AttestationData a, AttestationData b) {
        if (a == null || b == null) {
            return false;
        }
        // Form (a): same slot, two different heads.
        if (a.getSlot() == b.getSlot()
                && a.getBeaconBlockHash() != null && b.getBeaconBlockHash() != null
                && !a.getBeaconBlockHash().equals(b.getBeaconBlockHash())) {
            return true;
        }
        // Form (b): same target epoch, two different real target checkpoints.
        // Form (c): same target epoch and same real target checkpoint, but
        // different signed vote data (e.g. a different source or head). A
        // null/ZERO target remains a transient placeholder, never evidence.
        if (a.getTargetEpoch() >= 0 && a.getTargetEpoch() == b.getTargetEpoch()) {
            Sha256Hash ta = a.getTargetCheckpoint();
            Sha256Hash tb = b.getTargetCheckpoint();
            if (ta == null || tb == null
                    || Sha256Hash.ZERO_HASH.equals(ta) || Sha256Hash.ZERO_HASH.equals(tb)) {
                return false;
            }
            if (!ta.equals(tb)) {
                return true;
            }
            return a.getMessageHash() != null && b.getMessageHash() != null
                    && !a.getMessageHash().equals(b.getMessageHash());
        }
        return false;
    }

    /**
     * Ethereum's surround-vote slashable pattern (strict epoch containment).
     * C4 (2026-12-06 review) re-enables this as a PURE epoch comparison: the
     * signer binds its source to the target's ancestry-justified checkpoint and
     * the signing guard refuses both surround directions, so a containment pair
     * is evidence of equivocation again. No store read is involved.
     */
    public static boolean isSurroundVote(AttestationData a, AttestationData b) {
        if (a == null || b == null) {
            return false;
        }
        long as = a.getSourceEpoch();
        long at = a.getTargetEpoch();
        long bs = b.getSourceEpoch();
        long bt = b.getTargetEpoch();
        if (as < 0 || bs < 0 || at < 0 || bt < 0) {
            return false;
        }
        return (as < bs && bt < at) || (bs < as && at < bt);
    }

    /**
     * C4: double vote, surround vote (pure epoch containment) or a proven
     * missing RANDAO reveal. Surround has no store dependency: the signing
     * guard now refuses a surrounding pair, so an honest validator cannot
     * produce one after a reorg regression.
     */
    public static boolean isSlashableAttestationPair(AttestationData a, AttestationData b) {
        if (a == null || b == null) {
            return false;
        }
        return isDoubleVote(a, b)
                || isSurroundVote(a, b)
                || RandaoService.isWithholding(a, b)
                || RandaoService.isWithholding(b, a);
    }

    /** Parses one bridge signing record from a JSON map/string or an instance. */
    public static BridgeSigningRecord parseBridgeSigningRecord(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof BridgeSigningRecord record) {
            return record;
        }
        try {
            if (raw instanceof Map<?, ?>) {
                return net.bigtai.utils.Json.jsonmapper().convertValue(raw,
                        BridgeSigningRecord.class);
            }
            if (raw instanceof String text) {
                return net.bigtai.utils.Json.jsonmapper().readValue(text,
                        BridgeSigningRecord.class);
            }
        } catch (Exception malformed) {
            return null;
        }
        return null;
    }

    /** Map/JSON overload of {@link #isSlashableBridgeSidecar(BridgeSigningRecord, BridgeSigningRecord, BlockStoreInterface, NetworkParameters)}. */
    public static boolean isSlashableBridgeSidecar(Object record1, Object record2,
            BlockStoreInterface store, NetworkParameters params) {
        return isSlashableBridgeSidecar(parseBridgeSigningRecord(record1),
                parseBridgeSigningRecord(record2), store, params);
    }

    /**
     * F5 predicate 1: two valid bridge checkpoint records by the same signer
     * for the same source chain and target epoch commit to different TARGET
     * commitments. The digest is recomputed from the evidence fields and each
     * signature is verified; a malformed, wrong-key or non-verifying record is
     * not evidence. Different chains are never a conflict.
     *
     * <p>F3 (2026-12-26 review): only a differing target commitment
     * ({@code checkpoint}, {@code confirmedBlocksRoot} or
     * {@code validatorSetHash}) is a conflict, matching the sidecar design's
     * "source-checkpoint regression after a reorg is not slashable" rule. A
     * record whose source fields differ but whose target commitment is
     * identical is an honest re-announcement, not equivocation, and is never
     * slashing evidence.</p>
     */
    public static boolean isSlashableBridgeSidecar(BridgeSigningRecord record1,
            BridgeSigningRecord record2, BlockStoreInterface store, NetworkParameters params) {
        if (record1 == null || record2 == null) {
            return false;
        }
        // F5 (2026-12-26 review): bridge sidecar commitments only exist on a
        // bridge light-client chain. On any other chain the evidence is
        // deterministically not applicable (never a transient deferral).
        if (params != null && !params.isBridgeLightClientEnabled()) {
            return false;
        }
        if (!record1.structurallyValid() || !record2.structurallyValid()) {
            return false;
        }
        String chainId = record1.getChainId();
        if (!chainId.equals(record2.getChainId())) {
            return false;
        }
        if (params != null && params.getChainId() != null
                && !params.getChainId().equals(chainId)) {
            return false;
        }
        String signer1 = record1.signerPubkeyHex();
        String signer2 = record2.signerPubkeyHex();
        if (signer1 == null || !signer1.equals(signer2)) {
            return false;
        }
        if (record1.getEpoch() != record2.getEpoch()) {
            return false;
        }
        if (!record1.verifySignature() || !record2.verifySignature()) {
            return false;
        }
        Sha256Hash digest1 = record1.digest();
        Sha256Hash digest2 = record2.digest();
        if (digest1 == null || digest2 == null
                || java.util.Arrays.equals(digest1.getBytes(), digest2.getBytes())) {
            return false;
        }
        // F3: only the TARGET commitment differing is a conflict. A source-only
        // difference (previousEpoch / previousCheckpoint) leaves the target
        // unchanged and is not slashable.
        return !java.util.Objects.equals(record1.checkpointHash(),
                        record2.checkpointHash())
                || !java.util.Objects.equals(record1.validatorSetHashValue(),
                        record2.validatorSetHashValue())
                || !java.util.Objects.equals(record1.confirmedBlocksRootValue(),
                        record2.confirmedBlocksRootValue());
    }

    /**
     * Branch finality from an explicit reward tip. Consensus validation must
     * pass the confirming branch tip; never read the node's local confirmed
     * tip. Missing ancestry throws a retryable exception.
     */
    public static CasperService.ChainFinalityAnchor finalizedAnchorForBranch(Block branchTip,
            BlockStoreInterface store, NetworkParameters params) {
        if (branchTip == null || store == null || params == null) {
            return null;
        }
        return CasperService.finalizedAnchorOnAncestry(branchTip, store,
                Math.max(1L, params.getSlotsPerEpoch()));
    }

    /** Local proposal pre-check helper: finality at this node's confirmed tip. */
    public static CasperService.ChainFinalityAnchor finalizedAnchorAtLocalTip(
            BlockStoreInterface store, NetworkParameters params) throws BlockStoreException {
        if (store == null || params == null) {
            return null;
        }
        TXReward tip = store.getMaxConfirmedReward();
        if (tip == null || tip.getBlockHash() == null) {
            return null;
        }
        return finalizedAnchorForBranch(store.get(tip.getBlockHash()), store, params);
    }

    /**
     * Minimum branch position at which a SLASHING block is adjudicated: its own
     * chain parent. Never the later confirming beacon's reward parent — the
     * same block must receive one verdict standalone, in the sweep, during
     * reference validation, and when applied/confirmed.
     *
     * <p>Missing parent chain data is a deferral ({@link TransientCheckException}),
     * not a verdict.</p>
     */
    public static Block slashingBlockBranchParent(Block slashingBlock, BlockStoreInterface store) {
        if (slashingBlock == null || store == null) {
            return null;
        }
        Sha256Hash parent = slashingBlock.getPrevBlockHash();
        if (parent == null) {
            return null;
        }
        try {
            Block block = store.get(parent);
            if (block == null) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "slashing block parent is unavailable at " + parent);
            }
            return block;
        } catch (net.bigtai.server.data.TransientCheckException e) {
            throw e;
        } catch (Exception e) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "slashing block parent is unreadable at " + parent, e);
        }
    }

    /** Branch anchor hash for a SLASHING block's own chain position. */
    public static Sha256Hash slashingBlockBranchAnchor(Block slashingBlock, BlockStoreInterface store) {
        Block parent = slashingBlockBranchParent(slashingBlock, store);
        return parent == null ? null : parent.getHash();
    }

    /**
     * Finalized anchor from the SLASHING block's own chain position. Admission,
     * sweep, confirmation re-validation and application must all call this
     * function so no caller-supplied later anchor can change predicate 2.
     */
    public static CasperService.ChainFinalityAnchor finalizedAnchorForSlashingBlock(
            Block slashingBlock, BlockStoreInterface store, NetworkParameters params) {
        if (slashingBlock == null || store == null || params == null) {
            return null;
        }
        Block parent = slashingBlockBranchParent(slashingBlock, store);
        if (parent == null) {
            return null;
        }
        return finalizedAnchorForBranch(parent, store, params);
    }

    /** Map/JSON overload of {@link #contradictsFinalizedCheckpoint(BridgeSigningRecord, CasperService.ChainFinalityAnchor, BlockStoreInterface, NetworkParameters)}. */
    public static boolean contradictsFinalizedCheckpoint(Object record,
            CasperService.ChainFinalityAnchor finalizedAnchor, BlockStoreInterface store,
            NetworkParameters params) {
        return contradictsFinalizedCheckpoint(parseBridgeSigningRecord(record), finalizedAnchor,
                store, params);
    }

    /**
     * F5 predicate 2 (review fix): one valid record at or below the BRANCH's
     * finalized epoch. A record for a competing checkpoint at that epoch is an
     * honest losing-fork vote when it was signed before finality, so a single
     * record whose checkpoint differs from the canonical finalized boundary is
     * NOT slashable. Only a record that names the EXACT canonical finalized
     * boundary but commits a different deterministic confirmed-blocks root or
     * validator-set hash is self-contradictory evidence. Conflicting
     * checkpoints are caught by predicate 1 (two signed records).
     *
     * <p>The finalized anchor must be derived from the SLASHING block's own
     * chain position ({@link #finalizedAnchorForSlashingBlock}); the evidence
     * is only slashable when its target epoch is finalized on that position.
     * The evidence's {@code finalizedEpoch} field is ignored. Missing branch
     * data throws {@link net.bigtai.server.data.TransientCheckException} so the
     * caller defers instead of marking the block permanently invalid.</p>
     */
    public static boolean contradictsFinalizedCheckpoint(BridgeSigningRecord record,
            CasperService.ChainFinalityAnchor finalizedAnchor, BlockStoreInterface store,
            NetworkParameters params) {
        if (record == null || store == null || params == null || finalizedAnchor == null
                || finalizedAnchor.epoch() <= 0 || finalizedAnchor.blockHash() == null) {
            return false;
        }
        // F5 (2026-12-26 review): a non-light-client chain commits no bridge
        // validator-set hash at its epoch boundaries, so bridge-sidecar
        // evidence is deterministically not applicable there instead of
        // deferring forever on the missing commitment.
        if (!params.isBridgeLightClientEnabled()) {
            return false;
        }
        if (!record.structurallyValid() || !record.verifySignature()) {
            return false;
        }
        if (params.getChainId() != null && !params.getChainId().equals(record.getChainId())) {
            return false;
        }
        if (record.getEpoch() > finalizedAnchor.epoch()) {
            return false;
        }
        Sha256Hash canonicalBoundary = canonicalBoundaryAt(record.getEpoch(), finalizedAnchor,
                store, params);
        if (canonicalBoundary == null) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "canonical branch boundary is unavailable at epoch " + record.getEpoch());
        }
        if (!canonicalBoundary.equals(record.checkpointHash())) {
            // A lone vote for a competing checkpoint at an unfinalized-time
            // epoch is not evidence of equivocation; predicate 1 requires two
            // distinct signed digests.
            return false;
        }
        try {
            long slots = Math.max(1L, params.getSlotsPerEpoch());
            long chainlength = BridgeLightClientCommitments.checkpointChainlength(
                    record.getEpoch(), slots);
            if (chainlength > 0) {
                Sha256Hash canonicalRoot = BridgeLightClientCommitments.confirmedRootForBoundary(
                        store, canonicalBoundary, chainlength);
                if (canonicalRoot == null) {
                    throw new net.bigtai.server.data.TransientCheckException(
                            "canonical confirmed-blocks root is unavailable at epoch "
                                    + record.getEpoch());
                }
                if (!canonicalRoot.equals(record.confirmedBlocksRootValue())) {
                    return true;
                }
            }
            Block canonicalBlock = store.get(canonicalBoundary);
            boolean bodyPresent = canonicalBlock != null
                    && canonicalBlock.getTransactions() != null
                    && !canonicalBlock.getTransactions().isEmpty()
                    && canonicalBlock.getTransactions().get(0) != null
                    && canonicalBlock.getTransactions().get(0).getData() != null;
            Sha256Hash canonicalSetHash = null;
            if (bodyPresent) {
                RewardInfo rewardInfo = new RewardInfo().parseChecked(
                        canonicalBlock.getTransactions().get(0).getData());
                canonicalSetHash = rewardInfo == null ? null
                        : rewardInfo.getValidatorSetHash();
                if (canonicalSetHash != null
                        && !canonicalSetHash.equals(record.validatorSetHashValue())) {
                    return true;
                }
            }
            if (canonicalSetHash == null) {
                // F1 (2026-12-26 review): a pruned boundary body must NOT be
                // treated as "not conflicting". Reconstruct the canonical set
                // hash from durable reward rows so archive and fullpruned stores
                // reach the same verdict. A body that exists without a
                // commitment is a deterministic invalid boundary; only genuinely
                // missing durable chain data defers.
                Sha256Hash expected = durableValidatorSetHashAt(store, canonicalBoundary,
                        record.getEpoch(), chainlength);
                if (expected == null) {
                    if (!bodyPresent) {
                        throw new net.bigtai.server.data.TransientCheckException(
                                "canonical validator-set commitment is unavailable at epoch "
                                        + record.getEpoch());
                    }
                    return false;
                }
                if (!expected.equals(record.validatorSetHashValue())) {
                    return true;
                }
            }
            return false;
        } catch (net.bigtai.server.data.TransientCheckException transientRead) {
            throw transientRead;
        } catch (Exception unavailable) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "canonical finalized boundary facts are unreadable at epoch "
                            + record.getEpoch(), unavailable);
        }
    }

    /**
     * F1 (2026-12-26 review): the canonical bridge validator-set hash at a
     * boundary derived from DURABLE chain facts (the txreward parent row plus
     * the stake ancestry), or {@code null} when no valid commitment exists.
     * Unreadable durable rows throw {@link TransientCheckException} so callers
     * defer instead of treating a missing body as "not conflicting".
     */
    private static Sha256Hash durableValidatorSetHashAt(BlockStoreInterface store,
            Sha256Hash canonicalBoundary, long epoch, long chainlength) {
        if (store == null || canonicalBoundary == null || chainlength <= 0) {
            return null;
        }
        Sha256Hash prevRewardHash;
        try {
            prevRewardHash = store.getRewardPrevBlockHash(canonicalBoundary);
        } catch (net.bigtai.server.data.TransientCheckException transientRead) {
            throw transientRead;
        } catch (Exception unreadable) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "durable reward parent is unreadable at epoch " + epoch, unreadable);
        }
        if (prevRewardHash == null || Sha256Hash.ZERO_HASH.equals(prevRewardHash)) {
            return null;
        }
        java.util.List<StakeRecord> active;
        try {
            active = BridgeLightClientCommitments.activeValidatorsForBoundary(
                    store, epoch, prevRewardHash, chainlength);
        } catch (net.bigtai.server.data.TransientCheckException transientRead) {
            throw transientRead;
        } catch (Exception unreadable) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "durable validator set is unreadable at epoch " + epoch, unreadable);
        }
        if (active == null || active.isEmpty()) {
            return null;
        }
        try {
            return BridgeValidatorSetCommitment.hashStakeRecords(active);
        } catch (IllegalArgumentException overLimit) {
            // An over-limit set has no valid bridge commitment: deterministic.
            return null;
        }
    }

    /**
     * Branch canonical boundary at {@code epoch}, derived ONLY from the
     * finalized branch anchor's reward ancestry. No node-local confirmed row
     * or local tip is consulted.
     */
    private static Sha256Hash canonicalBoundaryAt(long epoch,
            CasperService.ChainFinalityAnchor finalizedAnchor, BlockStoreInterface store,
            NetworkParameters params) {
        if (epoch < 0 || store == null || params == null || finalizedAnchor == null) {
            return null;
        }
        if (epoch == finalizedAnchor.epoch()) {
            return finalizedAnchor.blockHash();
        }
        long slots = Math.max(1L, params.getSlotsPerEpoch());
        try {
            Sha256Hash boundary = CasperService.epochBoundaryHash(epoch,
                    finalizedAnchor.blockHash(), finalizedAnchor.chainlength(), slots, store);
            if (boundary == null) {
                throw new net.bigtai.server.data.TransientCheckException(
                        "branch boundary is unavailable at epoch " + epoch);
            }
            return boundary;
        } catch (net.bigtai.server.data.TransientCheckException transientRead) {
            throw transientRead;
        } catch (Exception unavailable) {
            throw new net.bigtai.server.data.TransientCheckException(
                    "branch boundary is unreadable at epoch " + epoch, unavailable);
        }
    }

    /**
     * C-2 (2026-12-04 review): the store-aware surround test. Strict epoch
     * containment alone is NOT enough on this chain: an honest validator's
     * source is the justified checkpoint of its branch, which can REGRESS
     * after a reorg, so a later (higher target, lower source) vote looks like
     * a surround. A real offence requires the two source checkpoints to be on
     * INCOMPATIBLE branches — if one source is an ancestor of the other, the
     * pair is a reorg regression, not equivocation.
     */
    public boolean isSurroundProof(AttestationData a, AttestationData b, BlockStoreInterface store) {
        if (!isSurroundVote(a, b)) {
            return false;
        }
        Sha256Hash sa = a.getSourceCheckpoint();
        Sha256Hash sb = b.getSourceCheckpoint();
        if (sa == null || sb == null || Sha256Hash.ZERO_HASH.equals(sa) || Sha256Hash.ZERO_HASH.equals(sb)) {
            return false;
        }
        try {
            return !CasperService.descendsFrom(sa, sb, store)
                    && !CasperService.descendsFrom(sb, sa, store);
        } catch (Exception e) {
            return false; // ancestry unreadable: never slash on a guess
        }
    }

    /**
     * Detects a double vote: the same validator attesting two different heads
     * for the same slot. Records the vote and returns the conflicting prior
     * attestation (the evidence for a slashing block), or null if no double.
     */
    public AttestationData checkDoubleVote(AttestationData att) {
        return checkDoubleVote(att, -1L);
    }

    AttestationData checkDoubleVote(AttestationData att, long chainEpoch) {
        if (att.getValidatorPubkey() == null) {
            return null;
        }
        String key = Utils.HEX.encode(att.getValidatorPubkey());
        List<AttestationData> history = voteHistory.get(key);
        if (history != null) {
            synchronized (history) {
                for (AttestationData existing : history) {
                    if (isDoubleVote(existing, att)) {
                        log.warn("SLASHING: double vote by pubkey={} at slot={}",
                                key, att.getSlot());
                        recordVote(att, chainEpoch);
                        return existing;
                    }
                }
            }
        }
        recordVote(att, chainEpoch);
        return null;
    }

    /**
     * Detects a surround vote via epoch containment against ALL of the
     * validator's recent votes (a single-latest comparison misses surround
     * violations). Records the vote and returns the conflicting prior
     * attestation (the evidence), or null if no surround.
     */
    public AttestationData checkSurroundVote(AttestationData att) {
        return checkSurroundVote(att, null);
    }

    /**
     * C4: surround detection is a pure epoch comparison. The old store-aware
     * variant never slashed the normal same-chain surround and treated a
     * missing block as proof; it is intentionally not used here.
     */
    public AttestationData checkSurroundVote(AttestationData att, BlockStoreInterface store) {
        return checkSurroundVote(att, store, -1L);
    }

    AttestationData checkSurroundVote(AttestationData att, BlockStoreInterface store, long chainEpoch) {
        if (att.getValidatorPubkey() == null) {
            return null;
        }
        String key = Utils.HEX.encode(att.getValidatorPubkey());
        List<AttestationData> history = voteHistory.get(key);
        if (history != null) {
            synchronized (history) {
                for (AttestationData prev : history) {
                    if (isSurroundVote(prev, att)) {
                        log.warn("SLASHING: surround vote by pubkey={}", key);
                        recordVote(att, chainEpoch);
                        return prev;
                    }
                }
            }
        }
        recordVote(att, chainEpoch);
        return null;
    }

    /**
     * H11 blocking offence: the current attestation is the SAME validator's
     * next-epoch vote after a commitment, with no matching reveal. Returns the
     * prior (commitment) attestation as the evidence, or null.
     *
     * <p>Both attestations are signed, so the pair proves the offence on its
     * own; `ServiceBaseCheck` and `applySlashingBlock` accept it like a double
     * vote, which means the existing confiscate/eject and reorg-revert paths
     * apply unchanged.
     */
    public AttestationData checkRandaoWithholding(AttestationData att) {
        return checkRandaoWithholding(att, -1L);
    }

    AttestationData checkRandaoWithholding(AttestationData att, long chainEpoch) {
        if (att == null || att.getValidatorPubkey() == null) {
            return null;
        }
        String key = Utils.HEX.encode(att.getValidatorPubkey());
        List<AttestationData> history = voteHistory.get(key);
        if (history != null) {
            synchronized (history) {
                for (AttestationData prev : history) {
                    if (RandaoService.isWithholding(prev, att)) {
                        log.warn("SLASHING: missing RANDAO reveal by pubkey={} epoch={}",
                                key, att.getTargetEpoch());
                        recordVote(att, chainEpoch);
                        return prev;
                    }
                }
            }
        }
        recordVote(att, chainEpoch);
        return null;
    }

    public void processSlashing(byte[] pubkey, BlockStoreInterface store) throws Exception {
        stakeService.slashValidator(pubkey, store);
    }
}
