package net.bigtai.server.service;

import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import jakarta.annotation.PostConstruct;
import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Utils;
import net.bigtai.params.ReqCmd;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ScheduleConfiguration;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;
import net.bigtai.utils.OkHttp3Util;

@Service
public class ValidatorDutyService {

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    protected P2PRelayService p2pRelayService;


    private static final Logger log = LoggerFactory.getLogger(ValidatorDutyService.class);

    /** Max epochs a validator's justified checkpoint may trail the chain epoch
     *  before finality is considered lagging (logged — votes are NEVER withheld,
     *  see {@link #isFinalityLagging} and attest()). */
    private static final long ATTEST_MAX_SOURCE_LAG = 8;

    /**
     * True when this validator's justified checkpoint trails the chain epoch by
     * more than {@link #ATTEST_MAX_SOURCE_LAG}. Used ONLY to log the situation:
     * votes are never suppressed for it. Justification is evaluated only for
     * epochs near the confirmed tip (SlotTickService.epochTick →
     * processEpoch(chainEpoch-1) → finalizeCheckpoint), so a validator that
     * stops voting whenever finality lags makes the stall permanent — the
     * lagging epochs are never re-evaluated and can never recover.
     */
    static boolean isFinalityLagging(long sourceEpoch, long chainEpoch) {
        return sourceEpoch > 0 && sourceEpoch < chainEpoch - ATTEST_MAX_SOURCE_LAG;
    }

    /** Last source epoch we logged a lagging-finality note for (log rate limiting). */
    private volatile long lastCatchUpLogEpoch = -1;

    /** Throttles the degenerate source/target abstention log (per epoch pair). */
    private volatile String lastDegenerateLinkLog = "";

    /** Throttles the same-epoch-conflict abstention log (per epoch/checkpoint pair). */
    private volatile String lastSameEpochAbstainLog = "";

    @Autowired
    private SlotService slotService;

    @Autowired
    private CasperService casperService;

    @Autowired
    private net.bigtai.kafka.KafkaMessageProducer kafkaMessageProducer;

    @Autowired
    private GhostService ghostService;

    @Autowired
    private CacheBlockService cacheBlockService;

    /**
     * Bootstrap warmup: confirmed chainlength below this runs with a SINGLE
     * deterministic proposer (the first selection validator). See the gate in
     * {@link #performDuty()} — prevents same-height sibling forks from
     * fragmenting a freshly booted mesh before votes can arbitrate.
     */
    private static final long WARMUP_SLOTS = Long.getLong("pos.warmupSlots", 32);

    /**
     * Single-proposer mode for small meshes ({@code pos.proposeEnabled},
     * default true). A node with this FALSE still attests every slot (its vote
     * counts toward finality) but NEVER proposes. On a 2-validator chain two
     * independent producers each build their own branch the moment their views
     * diverge, and with equal stake neither branch ever reaches 2/3 — finality
     * is permanently frozen above the divergence. Running ONE producer with the
     * second validator as a pure attester gives a single linear chain that both
     * attest (2/2), so justification/finalization resume. Deterministic on the
     * voting side: every node computes the same election; the non-proposing
     * node simply skips its elected slots.
     */
    @org.springframework.beans.factory.annotation.Value("${pos.proposeEnabled:true}")
    private boolean proposeEnabled = true;

    @Autowired
    private ServerConfiguration serverConfiguration;

    @Autowired
    private RequesterSeedDiscovery requesterSeedDiscovery;

    @Autowired
    private ScheduleConfiguration scheduleConfiguration;

    @Autowired
    private NetworkParameters networkParameters;

    @Autowired
    private StoreService storeService;

    @Autowired
    private StakeService stakeService;

    @Value("${pos.validatorKey:}")
    private String configuredValidatorKey;

    /**
     * Password-protected keystore file holding the validator seed (see
     * pass.md). When set, it wins over {@code pos.validatorKey}: the seed is
     * decrypted at boot with the password read from
     * {@code pos.validatorKeyPasswordFile} and never comes from the process
     * environment. When unset, the hex property path below applies.
     */
    @Value("${pos.validatorKeyFile:}")
    private String validatorKeyFile;

    @Value("${pos.validatorKeyPasswordFile:}")
    private String validatorKeyPasswordFile;

    /**
     * Whether this node performs validator duties (propose beacons, attest).
     * Disabled on the L0 HTTP server in a split-node setup so only the
     * consensus node proposes — otherwise two processes sharing the same
     * validator key both run the slot tick and produce competing beacons,
     * forking the chain and orphaning transaction blocks (payments stuck in
     * BATCHED). The validator key must STAY configured for stakeDeposit auth.
     */
    @Value("${pos.dutyEnabled:true}")
    private boolean dutyEnabled = true;

    /**
     * CR-1/CR-4 imported-floor validator gate scoped to THIS node (M-5): the
     * counters, lastDecision(), state-change log and probe memos belong to this
     * chain only, so two stores or chains in one JVM never share a verdict.
     * M-2/M-6: the gate resolves the confirmed tip through the duty path's own
     * accessor. M-3: it dry-runs this service's enforced duty reads before
     * allowing duty.
     */
    private final ImportedFloorValidatorGate validatorDutyGate = new ImportedFloorValidatorGate()
            .setConfirmedTipReader(store -> slotService == null ? null
                    : slotService.confirmedTipBlock(store))
            .setReadProbe(this::probeEnforcedDutyReads);

    private PQKey validatorKey;

    private long lastDutySlot = -1;
    /** AA-1: slot whose proposer part finished (proposed or not the proposer). */
    private long proposerPartDoneSlot = Long.MIN_VALUE;
    /** AA-1: last allowed PROPOSE decision, for ATTEST failure attribution. */
    private ImportedFloorValidatorGate.Decision lastProposeDecision;
    private long lastProposeDecisionSlot = Long.MIN_VALUE;

    /** X-3/Y-2: shared per-role bounded retry budget for enforced reads. */
    private final RetryBudget enforcedReadRetries =
            new RetryBudget(ImportedFloorValidatorGate.MAX_PROBES_PER_SLOT);

    /** Z-2: at most one builder-gate evaluation/probe may run at a time. */
    private final AtomicBoolean builderGateProbeInProgress = new AtomicBoolean();

    /** X-3: test hook for deterministic retry spacing. */
    void setClockMillis(LongSupplier clock) {
        enforcedReadRetries.setClockMillis(clock);
    }

    /** W-1/W-3: which read phase is active, so a deferral is attributed correctly. */
    private static final class ReadPhase {
        boolean active;
        ImportedFloorValidatorGate.DutyRole role;
        String call = "performDuty";

        void begin(ImportedFloorValidatorGate.DutyRole role, String call) {
            this.active = true;
            this.role = role;
            this.call = call;
        }

        void end() {
            this.active = false;
        }
    }

    // Slashing-protection state (PERSISTED — survives restarts). A validator
    // that restarts mid-slot must never sign a second, different beacon or
    // attestation for an already-signed slot: that is equivocation and gets
    // slashed. These records are the local slashing-protection DB.
    private long lastProposedSlot = -1;
    private long lastAttestedSlot = -1;
    private Sha256Hash lastAttestedHead;
    private Sha256Hash lastAttestedTarget;

    @PostConstruct
    public void init() {
        if (validatorKeyFile != null && !validatorKeyFile.isEmpty()) {
            loadKeyFromFile();
        } else if (configuredValidatorKey != null && !configuredValidatorKey.isEmpty()) {
            try {
                this.validatorKey = PQKey.fromPrivateKeyHex(configuredValidatorKey);
            } catch (Exception e) {
                log.warn("Invalid pos.validatorKey config (expected 64-hex ML-DSA-only or 128-hex dual seed): {}", e.getMessage());
            }
        }
        restoreDutyState();
    }

    /** Decrypts the keystore file into the duty key. Any failure leaves the key unset (non-validating), never wrong. */
    private void loadKeyFromFile() {
        if (validatorKeyPasswordFile == null || validatorKeyPasswordFile.isEmpty()) {
            log.warn("pos.validatorKeyFile is set but pos.validatorKeyPasswordFile is empty — validator duties disabled");
            return;
        }
        char[] password;
        try {
            password = new String(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(validatorKeyPasswordFile)),
                    java.nio.charset.StandardCharsets.UTF_8).trim().toCharArray();
        } catch (Exception e) {
            log.warn("Cannot read pos.validatorKeyPasswordFile {} — validator duties disabled", validatorKeyPasswordFile);
            return;
        }
        try {
            byte[] seed = net.bigtai.crypto.ValidatorKeyStore
                    .read(java.nio.file.Path.of(validatorKeyFile), password);
            try {
                this.validatorKey = PQKey.fromPrivateKeyHex(Utils.HEX.encode(seed));
                log.info("Validator key loaded from keystore file {}", validatorKeyFile);
            } finally {
                java.util.Arrays.fill(seed, (byte) 0);
            }
        } catch (Exception e) {
            log.warn("Cannot decrypt {} (wrong password?) — validator duties disabled", validatorKeyFile);
        }
    }

    /** (Re)loads the persisted slashing-protection records, replacing in-memory state. */
    public void restoreDutyState() {
        lastProposedSlot = -1;
        lastAttestedSlot = -1;
        lastAttestedHead = null;
        lastAttestedTarget = null;
        // Fail closed until the read succeeds: after a failed read the guard
        // would otherwise believe nothing was ever signed.
        markDutyStateUnreliable();
        try {
            BlockStoreInterface store = storeService.getStore();
            try {
                byte[] prop = store.getPosState("duty", "proposed_slot");
                if (prop != null) {
                    lastProposedSlot = Long.parseLong(new String(prop, java.nio.charset.StandardCharsets.UTF_8));
                }
                byte[] att = store.getPosState("duty", "attested");
                if (att != null) {
                    String[] p = new String(att, java.nio.charset.StandardCharsets.UTF_8).split(":");
                    if (p.length == 3) {
                        lastAttestedSlot = Long.parseLong(p[0]);
                        lastAttestedHead = Sha256Hash.wrap(Utils.HEX.decode(p[1]));
                        lastAttestedTarget = Sha256Hash.wrap(Utils.HEX.decode(p[2]));
                    }
                }
            } finally {
                store.close();
            }
            markDutyStateReliable();
        } catch (Exception e) {
            log.warn("Duty state unreadable; refusing to sign until it can be restored", e);
        }
    }

    /**
     * 2026-12-19 review (Phase A #6): false when the persisted duty state could
     * not be read or written. The guard is then UNKNOWN, not empty: signing
     * could double-sign after a restart, so it fails closed until a successful
     * read restores the state.
     */
    private volatile boolean dutyStateReliable = true;

    void markDutyStateUnreliable() {
        dutyStateReliable = false;
    }

    void markDutyStateReliable() {
        dutyStateReliable = true;
    }

    /** Slashing protection: never sign a beacon for a slot at or below the last proposed one. */
    public boolean mayPropose(long slot) {
        return dutyStateReliable && slot > lastProposedSlot;
    }

    /**
     * Slashing protection: one attestation per slot. Re-attesting a slot is only
     * permitted with BYTE-IDENTICAL content (same head and target) — any other
     * re-vote for the same slot is a slashable double vote.
     */
    public boolean mayAttest(long slot, Sha256Hash head, Sha256Hash target) {
        if (!dutyStateReliable) {
            return false;
        }
        if (slot > lastAttestedSlot) {
            return true;
        }
        if (slot < lastAttestedSlot || lastAttestedHead == null || lastAttestedTarget == null) {
            return false;
        }
        return head.equals(lastAttestedHead) && target.equals(lastAttestedTarget);
    }

    /**
     * 2026-12-20 review item 9: returns false when the record could not be
     * persisted. The caller must then ABORT the proposal: a signed beacon whose
     * slot was not recorded can be signed again after a restart (self-slash).
     */
    /**
     * 2026-12-20 review item 9: retry a failed duty-state restore. Returns true
     * when the guard is reliable, either already or after a successful read.
     */
    boolean retryDutyStateIfUnreliable() {
        if (dutyStateReliable) {
            return true;
        }
        restoreDutyState();
        return dutyStateReliable;
    }

    boolean recordProposed(long slot, BlockStoreInterface store) {
        try {
            store.savePosState("duty", "proposed_slot",
                    String.valueOf(slot).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            lastProposedSlot = slot;
            return true;
        } catch (Exception e) {
            // Fail closed until the state is readable again.
            markDutyStateUnreliable();
            log.warn("Failed to persist proposal duty for slot {}", slot, e);
            return false;
        }
    }

    /**
     * A vote must link two DISTINCT checkpoints: the source epoch strictly
     * behind the target epoch. After a finality catch-up the justified epoch
     * can reach the chain-top epoch, making source == target; such a vote is
     * degenerate (it would justify an epoch from itself) and would be refused
     * by the signing guard — it must never be built in the first place.
     */
    static boolean linkIsSignable(long sourceEpoch, long targetEpoch) {
        return targetEpoch > sourceEpoch;
    }

    /**
     * Guard rule: within the SAME target epoch the signed vote data may not
     * change at all. A reorg, or two assigned slots landing on the same chain
     * target epoch, must not produce a second different vote for that epoch:
     * same target epoch with different vote data is now a slashable double
     * vote, so the signer abstains until the target epoch advances.
     */
    static boolean sameEpochConflict(AttestationData previous, AttestationData att) {
        return previous != null && att != null
                && att.getTargetEpoch() == previous.getTargetEpoch()
                && !java.util.Objects.equals(att.getMessageHash(), previous.getMessageHash());
    }

    /**
     * Guard rule: within the SAME source epoch the source checkpoint may not
     * change (a reorged justified checkpoint must not be silently re-voted).
     */
    static boolean sameSourceEpochConflict(AttestationData previous, AttestationData att) {
        return previous != null && att != null
                && att.getSourceEpoch() == previous.getSourceEpoch()
                && !java.util.Objects.equals(att.getSourceCheckpoint(), previous.getSourceCheckpoint());
    }

    /**
     * The complete signing-guard predicate for a candidate against the last
     * signed record: any regression (slot, source or target epoch) or any
     * within-epoch change (source checkpoint, target checkpoint, slot content)
     * would be refused. Shared by {@link #reserveAttestation} (refuse) and the
     * attest path (abstain quietly) so the two can never drift apart.
     */
    static boolean guardWouldRefuse(AttestationData previous, AttestationData att) {
        if (previous == null || att == null) {
            return false;
        }
        // H8 (2026-12-03 review): a SOURCE epoch may move BACKWARDS when the
        // target strictly advances. After a reorg across a justified checkpoint
        // the demoted justified epoch is lower than the last signed source; the
        // vote is still a legal, non-conflicting link. The old unconditional
        // source-regression rule made the validator abstain forever while the
        // inactivity leak kept burning its bond.
        boolean targetAdvanced = att.getTargetEpoch() > previous.getTargetEpoch();
        return !java.util.Arrays.equals(previous.getValidatorPubkey(), att.getValidatorPubkey())
                || att.getSlot() < previous.getSlot()
                || att.getTargetEpoch() < previous.getTargetEpoch()
                // C4: BOTH surround directions are slashable now. The H8
                // "source may regress when the target advances" allowance is
                // exactly one half of a surround pair and must be refused.
                || net.bigtai.server.service.SlashingService.isSurroundVote(previous, att)
                || (!targetAdvanced && att.getSourceEpoch() < previous.getSourceEpoch())
                || sameSourceEpochConflict(previous, att)
                || sameEpochConflict(previous, att)
                || (att.getSlot() == previous.getSlot()
                    && !java.util.Objects.equals(att.getMessageHash(), previous.getMessageHash()));
    }

    /**
     * Replace the pre-per-validator duty record when this key has none.
     *
     * <p>The legacy row ({@code duty/attested}, {@code slot:head:target}) predates
     * the per-validator guard and cannot say which epochs a given key signed, so
     * the guard used to refuse forever. That is what a node restored from a
     * peer's database looks like (its own guard row is missing, the peer's legacy
     * row is present) — its validator silently stops signing and the chain, while
     * still producing blocks, never finalizes again.
     */
    static boolean needsLegacyDutyMigration(byte[] perKeyRecord, byte[] legacyRecord) {
        return perKeyRecord == null && legacyRecord != null;
    }

    /**
     * True when the store already has confirmed reward-chain history beyond
     * genesis. A validator with no per-key duty record on such a chain cannot be
     * assumed fresh: its database may have been restored from a peer, and its
     * previous signature history is unknown (the 2026-12-21 mesh stage-5
     * double vote).
     */
    static boolean hasConfirmedChainHistory(BlockStoreInterface store)
            throws net.bigtai.exception.BlockStoreException {
        net.bigtai.core.TXReward tip = store.getMaxConfirmedReward();
        return tip != null && tip.getChainLength() > 0;
    }

    /**
     * Recover this validator's last signed vote that is already embedded in a
     * confirmed beacon. Used when the per-key duty row is missing on a live
     * chain (a database restored from a peer, or a fresh validator joining an
     * existing chain): the chain's embedded, signature-valid attestations are
     * the only durable evidence of what this key already signed.
     */
    /**
     * Outcome of walking the confirmed reward chain for this key's latest
     * embedded vote. {@code complete} is false when the walk could not reach
     * genesis (pruned/unconfirmed/missing block, cycle, or lookback bound) and
     * therefore cannot prove that no prior vote exists: the signer must then
     * fail closed unless an operator floor authorizes the discontinuity.
     */
    static final class DutyHistory {
        final AttestationData lastVote;
        final boolean complete;
        final String incompleteReason;

        DutyHistory(AttestationData lastVote, boolean complete, String incompleteReason) {
            this.lastVote = lastVote;
            this.complete = complete;
            this.incompleteReason = incompleteReason;
        }
    }

    static DutyHistory reconstructChainVisibleDutyHistory(byte[] validatorPubkey,
            BlockStoreInterface store) throws Exception {
        if (validatorPubkey == null || validatorPubkey.length == 0) {
            return new DutyHistory(null, false, "validator pubkey missing");
        }
        net.bigtai.core.TXReward tip = store.getMaxConfirmedReward();
        if (tip == null || tip.getBlockHash() == null) {
            return new DutyHistory(null, true, null);
        }
        long slotsPerEpoch = store.getParams() != null
                ? store.getParams().getSlotsPerEpoch()
                : net.bigtai.server.service.SlotService.SLOTS_PER_EPOCH_DEFAULT;
        long maxSteps = Math.max(1L, CasperService.ATTESTATION_LOOKBACK_EPOCHS * slotsPerEpoch);
        java.util.Set<Sha256Hash> visited = new java.util.HashSet<>();
        Sha256Hash cursor = tip.getBlockHash();
        AttestationData latest = null;
        long steps = 0;
        while (cursor != null && steps < maxSteps) {
            if (!visited.add(cursor)) {
                return new DutyHistory(latest, false, "cycle at reward block " + cursor);
            }
            steps++;
            Block b = store.get(cursor);
            if (b == null) {
                if (store.isBlockPruned(cursor)) {
                    return new DutyHistory(latest, false, "pruned reward block " + cursor);
                }
                if (!CanonicalConfirmation.isConfirmed(cursor, store)) {
                    return new DutyHistory(latest, false, "unconfirmed reward block " + cursor);
                }
                throw new net.bigtai.exception.BlockStoreException(
                        "duty-history reconstruction missing confirmed block " + cursor);
            }
            if (b.getBlockType() == BlockType.BLOCKTYPE_INITIAL) {
                return new DutyHistory(latest, true, null);
            }
            for (AttestationData a : CasperService.embeddedAttestationsOf(b)) {
                if (a != null && java.util.Arrays.equals(a.getValidatorPubkey(), validatorPubkey)
                        && (latest == null || a.getSlot() > latest.getSlot())) {
                    latest = a;
                }
            }
            RewardInfo ri = new RewardInfo().parseChecked(b.getTransactions().get(0).getData());
            if (ri == null) {
                throw new net.bigtai.exception.BlockStoreException(
                        "duty-history reconstruction unreadable header at " + cursor);
            }
            Sha256Hash prev = ri.getPrevRewardHash();
            if (prev == null || Sha256Hash.ZERO_HASH.equals(prev)) {
                return new DutyHistory(latest, false,
                        "reward chain ended before genesis at " + cursor);
            }
            cursor = prev;
        }
        return new DutyHistory(latest, false,
                "reward history walk exceeded lookback bound " + maxSteps + " blocks before genesis");
    }

    /**
     * Backwards-compatible read-only view of the reconstructed vote (ignores
     * completeness). The signing guard uses the full {@link DutyHistory}.
     */
    static AttestationData reconstructChainVisibleLastVote(byte[] validatorPubkey,
            BlockStoreInterface store) throws Exception {
        return reconstructChainVisibleDutyHistory(validatorPubkey, store).lastVote;
    }

    /**
     * True only for a key that cannot yet have signed anything: its stake is
     * not active in the current confirmed chain epoch ({@code activated >
     * chainEpoch}; {@link StakeService#getEffectiveStake} is zero). Such a key
     * has had no signing window, so a missing per-key duty row is safe to
     * seed.
     *
     * <p>Any activation at or before the current chain epoch has had a live
     * signing window: the duty attests to the current chain epoch as soon as
     * {@code activated <= chainEpoch}, so a restored node that already signed
     * a vote for the current activation epoch could re-sign a conflicting one.
     * Those keys, including genesis seeds and the first signable epoch, must
     * reconstruct the confirmed chain history and fail closed unless the
     * operator supplies the explicit migration floor.
     */
    static boolean isGenuinelyFreshActivation(byte[] validatorPubkey, BlockStoreInterface store)
            throws Exception {
        if (validatorPubkey == null || validatorPubkey.length == 0) {
            return false;
        }
        StakeRecord stake = store.getStakeDeposit(validatorPubkey);
        if (stake == null || stake.isRefundLock()) {
            return false;
        }
        long slotsPerEpoch = store.getParams() != null
                ? store.getParams().getSlotsPerEpoch()
                : net.bigtai.server.service.SlotService.SLOTS_PER_EPOCH_DEFAULT;
        long chainEpoch = SlotService.currentChainEpoch(store, slotsPerEpoch);
        long activated = stake.getActivatedEpoch();
        if (activated < 0) {
            return false;
        }
        return activated > chainEpoch;
    }

    /**
     * Explicit operator-gated migration: seed this key's guard with the
     * candidate vote only when the operator supplies a floor strictly below its
     * target epoch. Used for a legacy row and for a reconstructed chain-visible
     * conflict.
     */
    private boolean migrateDutyHistoryAndSign(AttestationData att, BlockStoreInterface store,
            String key, byte[] legacy, String history) throws Exception {
        if (!legacyDutyMigrationEnabled()) {
            log.error("Refusing to sign: {} requires explicit migration"
                    + " (set pos.duty.migrateLegacy=true and pos.duty.migrateLegacyFloorEpoch)"
                    + " for validator {}", history, shortPubkey(att.getValidatorPubkey()));
            return false;
        }
        long floorEpoch = legacyDutyMigrationFloorEpoch();
        if (floorEpoch < 0) {
            log.error("Refusing to sign: {} migration requires an operator-supplied"
                    + " floor epoch (pos.duty.migrateLegacyFloorEpoch) for validator {}",
                    history, shortPubkey(att.getValidatorPubkey()));
            return false;
        }
        if (att.getTargetEpoch() <= floorEpoch) {
            log.error("Refusing to sign: {} migration floor epoch {} is not below"
                    + " candidate target epoch {} for validator {}", history, floorEpoch,
                    att.getTargetEpoch(), shortPubkey(att.getValidatorPubkey()));
            return false;
        }
        log.warn("Migrating {} for validator {} above floor {}: legacy={}"
                        + " -> signing targetEpoch={} slot={}",
                history, shortPubkey(att.getValidatorPubkey()),
                floorEpoch,
                legacy == null ? "<none>"
                        : new String(legacy, java.nio.charset.StandardCharsets.UTF_8),
                att.getTargetEpoch(), att.getSlot());
        store.savePosState("duty", key, Json.jsonmapper().writeValueAsBytes(att));
        store.commitDatabaseBatchWrite();
        return true;
    }

    /**
     * Legacy duty migration fails closed by default. An operator restoring a
     * node from a peer must opt in with {@code pos.duty.migrateLegacy=true} and
     * supply {@code pos.duty.migrateLegacyFloorEpoch=<epoch>}; signing is only
     * allowed for a candidate target epoch strictly above that floor. Without
     * both, the node refuses to sign rather than seed the guard with a vote
     * that may already have been signed on another branch.
     */
    static boolean legacyDutyMigrationEnabled() {
        return "true".equalsIgnoreCase(System.getProperty("pos.duty.migrateLegacy", "false"));
    }

    /**
     * The operator-supplied signing floor for legacy migration: the last epoch
     * whose signing history is unknown/unsafe. Returns a negative value when the
     * property is absent or malformed, which must refuse the migration.
     */
    static long legacyDutyMigrationFloorEpoch() {
        String raw = System.getProperty("pos.duty.migrateLegacyFloorEpoch");
        if (raw == null || raw.trim().isEmpty()) {
            return -1L;
        }
        try {
            long value = Long.parseLong(raw.trim());
            return value >= 0 ? value : -1L;
        } catch (NumberFormatException e) {
            return -1L;
        }
    }

    synchronized boolean reserveAttestation(AttestationData att, BlockStoreInterface store) {
        if (att == null || att.getValidatorPubkey() == null || att.getValidatorPubkey().length == 0
                || att.getBeaconBlockHash() == null || att.getSourceCheckpoint() == null
                || att.getTargetCheckpoint() == null || att.getSlot() < 0 || att.getSourceEpoch() < 0
                || !linkIsSignable(att.getSourceEpoch(), att.getTargetEpoch())) {
            return false;
        }
        String key = "attestation_guard_" + Sha256Hash.of(att.getValidatorPubkey());
        try {
            byte[] saved = store.getPosState("duty", key);
            byte[] legacy = saved == null ? store.getPosState("duty", "attested") : null;
            boolean legacyRow = needsLegacyDutyMigration(saved, legacy);
            if (legacyRow) {
                // The legacy row is another key's / pre-migration history: it
                // cannot say what THIS key signed, so require the operator floor.
                return migrateDutyHistoryAndSign(att, store, key, legacy, "legacy duty history");
            }
            if (saved == null && hasConfirmedChainHistory(store)) {
                if (!isGenuinelyFreshActivation(att.getValidatorPubkey(), store)) {
                    DutyHistory history =
                            reconstructChainVisibleDutyHistory(att.getValidatorPubkey(), store);
                    if (!history.complete) {
                        // A pruned/unconfirmed/missing ancestor means the walk
                        // cannot prove the key has no prior vote. Fail closed
                        // exactly like a restored database; only an explicit
                        // operator floor may authorize the discontinuity.
                        return migrateDutyHistoryAndSign(att, store, key, null,
                                "incomplete chain-reconstructed duty history: "
                                        + history.incompleteReason);
                    }
                    if (history.lastVote != null && guardWouldRefuse(history.lastVote, att)) {
                        // A restored database has no local guard row but the
                        // confirmed chain still carries this validator's last vote.
                        // Never sign a conflicting same-target/regressing vote; an
                        // operator floor may explicitly authorize the discontinuity.
                        return migrateDutyHistoryAndSign(att, store, key, null,
                                "chain-reconstructed duty history");
                    }
                    if (history.lastVote == null) {
                        // The validator was already active in confirmed history
                        // but no vote is visible: it may be a fresh active key or
                        // a restored node whose prior vote was only in an
                        // unconfirmed/losing beacon. Without an operator floor the
                        // guard cannot distinguish them, so it fails closed.
                        return migrateDutyHistoryAndSign(att, store, key, null,
                                "missing duty history on a live chain for an active validator");
                    }
                }
            }
            if (saved != null) {
                AttestationData previous = Json.jsonmapper().readValue(saved, AttestationData.class);
                if (guardWouldRefuse(previous, att)) {
                    log.error("Refusing conflicting attestation: slot={} sourceEpoch={} targetEpoch={}",
                            att.getSlot(), att.getSourceEpoch(), att.getTargetEpoch());
                    return false;
                }
            }
            store.savePosState("duty", key, Json.jsonmapper().writeValueAsBytes(att));
            store.commitDatabaseBatchWrite();
            return true;
        } catch (Exception e) {
            log.error("Refusing to sign: cannot persist attestation safety record", e);
            return false;
        }
    }

    /** Short hex identity of a validator key for logs (never the whole key). */
    private static String shortPubkey(byte[] pubkey) {
        String hex = net.bigtai.core.Utils.HEX.encode(pubkey);
        return hex.length() > 16 ? hex.substring(0, 16) + "…" : hex;
    }

    /** The last signed attestation recorded by the guard, or null (read-only preview). */
    private AttestationData lastSignedAttestation(BlockStoreInterface store) {
        try {
            byte[] saved = store.getPosState("duty",
                    "attestation_guard_" + Sha256Hash.of(validatorKey.getPubKey()));
            return saved == null ? null : Json.jsonmapper().readValue(saved, AttestationData.class);
        } catch (Exception e) {
            // Treat as absent: reserveAttestation remains the authority.
            return null;
        }
    }

    private void recordAttested(long slot, Sha256Hash head, Sha256Hash target, BlockStoreInterface store) {
        lastAttestedSlot = slot;
        lastAttestedHead = head;
        lastAttestedTarget = target;
        try {
            store.savePosState("duty", "attested",
                    (slot + ":" + head.toString() + ":" + target.toString())
                            .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception e) {
            // Same fail-closed rule as a proposal: signed but not durable.
            markDutyStateUnreliable();
            log.warn("Failed to persist attestation duty for slot {}", slot, e);
        }
    }

    public void setValidatorKey(PQKey key) {
        this.validatorKey = key;
    }

    public PQKey getValidatorKey() {
        return validatorKey;
    }

    /** Current wall-clock slot, for gate memoization in other services. */
    public long getCurrentSlotPublic() {
        return slotService.getCurrentSlot();
    }

    /** The imported-floor validator gate scoped to this node (M-5). */
    public ImportedFloorValidatorGate validatorGate() {
        return validatorDutyGate;
    }

    /** The slot the duty path would act on now, or -1 when the slot service is absent. */
    public long currentDutySlot() {
        return slotService == null ? -1L : slotService.getCurrentSlot();
    }

    /** One read-only step of the enforced duty path probed by the gate (M-3). */
    @FunctionalInterface
    private interface DutyRead {
        void run() throws Exception;
    }

    private static String readDeferral(String call, DutyRead read) {
        try {
            read.run();
            return null;
        } catch (Exception e) {
            String msg = e.getMessage();
            return call + " deferred: "
                    + (msg == null || msg.isEmpty() ? e.getClass().getSimpleName() : msg);
        }
    }

    private static Block readBlockOrNull(BlockStoreInterface store, Sha256Hash hash) {
        if (store == null || hash == null) {
            return null;
        }
        try {
            return store.get(hash);
        } catch (Exception unreadable) {
            return null;
        }
    }

    /**
     * M-3 (2027-01-01 consensus reset review), V-3: read-only dry run of the
     * reads this service performs after selection, in enforcement order and
     * bound to the SAME service instances the duty uses. The probe is split by
     * duty role: {@code BUILD} and {@code PROPOSE} prove {@code selectProposer}
     * (the RANDAO seed derivation, V-8: the gate already dry-runs
     * {@code selectionValidators}); {@code ATTEST} adds
     * {@code AttestationScheduleService.forSlot}, {@code getEffectiveStake} and
     * the {@code CasperService} checkpoint/ancestry reads. GHOST reads are not
     * probed: proposing and attesting already handle a GHOST failure per slot
     * (V-3). Any deferral returns a cause naming the failing call, which the
     * gate turns into a refusal. Never writes the store and never signs.
     */
    private String probeEnforcedDutyReads(BlockStoreInterface store, long slot,
            long slotsPerEpoch, Long expectedEraId,
            ImportedFloorValidatorGate.DutyRole role) {
        String deferral;
        if (slotService != null && (deferral = readDeferral("selectProposer",
                () -> slotService.selectProposer(slot, store))) != null) {
            return deferral;
        }
        if (role != ImportedFloorValidatorGate.DutyRole.ATTEST) {
            return null;
        }
        if ((deferral = readDeferral("AttestationScheduleService.forSlot",
                () -> AttestationScheduleService.forSlot(slot, null, store, slotsPerEpoch))) != null) {
            return deferral;
        }
        if (stakeService != null && validatorKey != null) {
            byte[] pubkey = validatorKey.getPubKey();
            if ((deferral = readDeferral("getEffectiveStake",
                    () -> stakeService.getEffectiveStake(pubkey, store))) != null) {
                return deferral;
            }
        }
        if (casperService != null) {
            long[] targetEpoch = new long[1];
            if ((deferral = readDeferral("currentChainEpoch", () -> targetEpoch[0] =
                    Math.max(0L, SlotService.currentChainEpoch(store, slotsPerEpoch)))) != null) {
                return deferral;
            }
            if ((deferral = readDeferral("getJustifiedCheckpoint",
                    () -> casperService.getJustifiedCheckpoint(store))) != null) {
                return deferral;
            }
            if ((deferral = readDeferral("highestConfirmableEpoch", () -> targetEpoch[0] =
                    casperService.highestConfirmableEpoch(store, targetEpoch[0]))) != null) {
                return deferral;
            }
            Sha256Hash[] target = new Sha256Hash[1];
            if ((deferral = readDeferral("attestationCheckpoint", () -> {
                CasperService.Checkpoint cp =
                        casperService.attestationCheckpoint(targetEpoch[0], store);
                target[0] = cp == null ? null : cp.getBlockHash();
            })) != null) {
                return deferral;
            }
            final Block targetBlock = readBlockOrNull(store, target[0]);
            if (targetBlock != null) {
                long[] ancestrySource = new long[1];
                if ((deferral = readDeferral("highestJustifiedEpochOnAncestry",
                        () -> ancestrySource[0] = casperService.highestJustifiedEpochOnAncestry(
                                targetBlock, targetEpoch[0], store))) != null) {
                    return deferral;
                }
                if ((deferral = readDeferral("boundaryOnAncestry",
                        () -> casperService.boundaryOnAncestry(targetBlock, ancestrySource[0],
                                store))) != null) {
                    return deferral;
                }
            }
            if ((deferral = readDeferral("isCanonicalCheckpoint",
                    () -> casperService.isCanonicalCheckpoint(targetEpoch[0], target[0],
                            store))) != null) {
                return deferral;
            }
        }
        return null;
    }

    /** X-3: builder gate answer plus whether it is a retryable refusal. */
    public record BuilderGateDecision(boolean builder, boolean retryable) {
    }

    /**
     * True when this node holds block-building rights for the CURRENT slot:
     * the same proposer election (+ bootstrap warmup restriction) that gates
     * beacon proposals.
     *
     * <p>Non-beacon block building (mempool → TRANSFER batch blocks) MUST be
     * gated by this identically. Every node receives every transaction via the
     * kafka stream, so an ungated builder wraps the same transactions into a
     * DIFFERENT competing block per node; the copies spend identical outpoints,
     * conflict pairwise in {@code checkSpentByOther}, and starve each other
     * forever (observed: payment batches stuck at solid=2 / chainlength<0 with
     * refs≈1 per sweep, while every replica held its own losing copy).
     */
    public boolean isCurrentBlockBuilder() {
        return currentBlockBuilderGate().builder();
    }

    /**
     * X-3: distinguishes a retryable gate/read refusal from "not the proposer"
     * so the batch builder does not cache the former for the whole slot.
     */
    public BuilderGateDecision currentBlockBuilderGate() {
        if (validatorKey == null || !dutyEnabled || !proposeEnabled) {
            return new BuilderGateDecision(false, false);
        }
        // Z-2: overlapping 100 ms ticks must not each open a store and wait on
        // probeLock. Only one evaluation owns the probe; other ticks answer a
        // retryable "no" before opening any store.
        if (!builderGateProbeInProgress.compareAndSet(false, true)) {
            return new BuilderGateDecision(false, true);
        }
        try {
            return currentBlockBuilderGateExclusive();
        } finally {
            builderGateProbeInProgress.set(false);
        }
    }

    /** One builder-gate evaluation at a time; caller owns the in-progress flag. */
    private BuilderGateDecision currentBlockBuilderGateExclusive() {
        // Y-2: inside the retry gap (or after the slot limit) answer before
        // opening a store or hashing the membership images. This reads the slot
        // only after a BUILD refusal has already been recorded.
        long minGap = RetryBudget.retryGapMillis(networkParameters);
        LongSupplier builderSlot = () -> {
            try {
                return slotService == null ? -1L : slotService.getCurrentSlot();
            } catch (Exception unreadable) {
                return -1L;
            }
        };
        RetryBudget.Admission gateAdmission = validatorDutyGate.preStoreAdmission(
                ImportedFloorValidatorGate.DutyRole.BUILD, builderSlot, minGap);
        if (gateAdmission == RetryBudget.Admission.EXHAUSTED) {
            return new BuilderGateDecision(false, false);
        }
        if (gateAdmission == RetryBudget.Admission.DELAYED) {
            return new BuilderGateDecision(false, true);
        }
        RetryBudget.Admission admission = enforcedReadRetries.admit(
                ImportedFloorValidatorGate.DutyRole.BUILD, builderSlot, minGap);
        if (admission == RetryBudget.Admission.EXHAUSTED) {
            return new BuilderGateDecision(false, false);
        }
        if (admission == RetryBudget.Admission.DELAYED) {
            return new BuilderGateDecision(false, true);
        }
        BlockStoreInterface store = null;
        long slot = -1L;
        AtomicReference<ImportedFloorValidatorGate.Decision> gateDecision =
                new AtomicReference<>();
        try {
            store = storeService.getStore();
            // CR-1/CR-4 (plan §16.30 Option B): a snapshot-imported floor has no live
            // stake history below its W_confirmed window, so this node must not build
            // blocks until the floor is at least one withdrawal delay old. The gate
            // records the deterministic reason and logs the state change.
            // M-2: the live-read probe anchors on the slot the duty would act on;
            // the supplier is lazy so a refusal that needs no slot never reads it.
            // V-3: building needs only selection and proposer reads.
            ImportedFloorValidatorGate.Decision decision = validatorDutyGate.evaluate(store,
                    networkParameters.getSlotsPerEpoch(), null, this::currentDutySlot,
                    ImportedFloorValidatorGate.DutyRole.BUILD);
            gateDecision.set(decision);
            if (decision.refused()) {
                return new BuilderGateDecision(false, decision.retryable());
            }
            final BlockStoreInterface snapshotStore = store;
            slot = slotService.getCurrentSlot();
            List<StakeRecord> validators = SlotService.selectionValidators(slot,
                    () -> slotService.confirmedTipBlock(snapshotStore), store,
                    networkParameters.getSlotsPerEpoch());
            long proposerIdx = slotService.selectProposer(slot, store);
            if (!(proposerIdx >= 0 && proposerIdx < validators.size())) {
                return new BuilderGateDecision(false, false);
            }
            StakeRecord proposer = validators.get((int) proposerIdx);
            boolean isProposer = java.util.Arrays.equals(proposer.getPubkey(), validatorKey.getPubKey());
            if (!isProposer) {
                return new BuilderGateDecision(false, false);
            }
            long tipCl;
            try {
                tipCl = cacheBlockService.getMaxConfirmedReward(store).getChainLength();
            } catch (Exception e) {
                tipCl = 0;
            }
            if (tipCl >= WARMUP_SLOTS) {
                return new BuilderGateDecision(true, false);
            }
            // Bootstrap warmup: mirror the beacon gate's deterministic
            // first-validator rule (lexicographically-lowest pubkey among ALL
            // registered deposits — identical on every node).
            String myPk = Utils.HEX.encode(validatorKey.getPubKey());
            String minPk = null;
            for (StakeRecord r : store.getAllStakeDeposits()) {
                if (r == null || r.getPubkey() == null || r.isRefundLock()) {
                    continue;
                }
                String pk = Utils.HEX.encode(r.getPubkey());
                if (minPk == null || pk.compareTo(minPk) < 0) {
                    minPk = pk;
                }
            }
            return new BuilderGateDecision(myPk.equals(minPk), false);
        } catch (Exception e) {
            // W-5: every builder failure keeps a trace even when it is not a
            // publishable floor read refusal.
            log.debug("isCurrentBlockBuilder failed: {}", e.getMessage());
            // M-3/V-2: a read that deferred after the gate allowed duty publishes
            // a gate refusal state instead of a debug line the operator cannot
            // see; the decision this call received is passed in.
            ImportedFloorValidatorGate.Decision gate = gateDecision.get();
            boolean retryable = false;
            if (gate != null && gate.allowed() && gate.hasVerifiedFloor()
                    && e instanceof TransientCheckException) {
                long failureSlot = slot >= 0L ? slot : gate.slot();
                if (failureSlot >= 0L) {
                    RetryBudget.Admission failure = enforcedReadRetries.admit(
                            ImportedFloorValidatorGate.DutyRole.BUILD, failureSlot,
                            RetryBudget.retryGapMillis(networkParameters));
                    if (failure == RetryBudget.Admission.ATTEMPT) {
                        retryable = enforcedReadRetries.recordFailure(
                                ImportedFloorValidatorGate.DutyRole.BUILD, failureSlot,
                                e.getMessage());
                    } else if (failure == RetryBudget.Admission.DELAYED) {
                        retryable = true;
                    }
                }
            }
            ImportedFloorValidatorGate.Decision published =
                    validatorDutyGate.recordEnforcedReadDeferral("isCurrentBlockBuilder",
                            gate, ImportedFloorValidatorGate.DutyRole.BUILD, retryable, e);
            return new BuilderGateDecision(false,
                    retryable && published != null && published.refused()
                            && published.retryable());
        } finally {
            if (store != null) {
                try {
                    store.close();
                } catch (Exception ignore) {
                }
            }
        }
    }

    public void performDuty() throws Exception {
        if (validatorKey == null) {
            return;
        }
        if (!dutyEnabled) {
            // API/requester node: holds the key for stakeDeposit authorization
            // but must not propose/attest (a second producer with the same key
            // double-signs each slot and forks the beacon chain).
            return;
        }
        // 2026-12-20 review item 9: a failed duty-state read used to silence the
        // validator until restart. Retry the restore on every later tick and
        // only resume signing once the guard is reliable again.
        if (!retryDutyStateIfUnreliable()) {
            log.debug("Duty state is still unreadable; not signing this tick");
            return;
        }
        long slot = slotService.getCurrentSlot();
        // The slot tick may run several times per slot (the tick period can be
        // shorter than pos.slotIntervalMs). Proposing/attesting more than once
        // per slot creates multiple beacons for the same slot, which the
        // slashing detector treats as a double vote. Perform duty once per
        // slot. This guard runs BEFORE any DB access so fast tick rates are
        // cheap. lastDutySlot is set AFTER the duty ran: a failed duty may be
        // retried within the slot — the persisted slashing-protection records
        // make any retry safe.
        if (slot == lastDutySlot) {
            return;
        }
        // Z-4: while this slot's PROPOSE enforced read is inside its retry gap,
        // return quietly instead of repeating the full probe and clearing the
        // caches again. A failure in another role has its own budget and does
        // not block proposing. Nodes without a floor never record attempts, so
        // their behaviour is unchanged.
        long minGap = RetryBudget.retryGapMillis(networkParameters);
        boolean proposerPartDone = proposerPartDoneSlot == slot;
        RetryBudget.Admission retry = enforcedReadRetries.admit(
                proposerPartDone ? ImportedFloorValidatorGate.DutyRole.ATTEST
                        : ImportedFloorValidatorGate.DutyRole.PROPOSE,
                slot, minGap);
        if (retry != RetryBudget.Admission.ATTEMPT) {
            return;
        }
        long epoch = slotService.getEpochForSlot(slot);
        AtomicReference<ImportedFloorValidatorGate.Decision> gateDecision =
                new AtomicReference<>();
        if (proposerPartDone && lastProposeDecision != null
                && lastProposeDecisionSlot == slot && lastProposeDecision.allowed()) {
            // AA-1: the schedule read may fail before ATTEST's own gate
            // evaluation. Keep the last allowed PROPOSE decision so the
            // failure is still counted and published as an ATTEST refusal.
            gateDecision.set(lastProposeDecision);
        }
        ReadPhase readPhase = new ReadPhase();
        try {
            performDutyAtSlot(slot, epoch, gateDecision, readPhase);
        } catch (Exception e) {
            // M-3 (minimum reduction), V-2: only a TransientCheckException raised
            // by a read, under the decision this call received that has a verified
            // persisted floor, publishes a refusal state. A failure while
            // proposing, signing or publishing leaves the gate state unchanged,
            // and the passed-in decision prevents cross-thread attribution.
            if (readPhase.active) {
                ImportedFloorValidatorGate.DutyRole role = readPhase.role == null
                        ? ImportedFloorValidatorGate.DutyRole.ATTEST : readPhase.role;
                ImportedFloorValidatorGate.Decision decision = gateDecision.get();
                boolean retryable = false;
                if (decision != null && decision.allowed() && decision.hasVerifiedFloor()
                        && e instanceof TransientCheckException) {
                    RetryBudget.Admission admission = enforcedReadRetries.admit(role, slot,
                            RetryBudget.retryGapMillis(networkParameters));
                    if (admission == RetryBudget.Admission.ATTEMPT) {
                        retryable = enforcedReadRetries.recordFailure(role, slot,
                                e.getMessage());
                        if (!retryable) {
                            lastDutySlot = slot;
                        }
                    } else if (admission == RetryBudget.Admission.DELAYED) {
                        retryable = true;
                    } else {
                        retryable = false;
                        lastDutySlot = slot;
                    }
                }
                validatorDutyGate.recordEnforcedReadDeferral(readPhase.call,
                        decision, readPhase.role, retryable, e);
            }
            throw e;
        }
    }

    /** The duty body for {@code slot}, after the once-per-slot guard. */
    private void performDutyAtSlot(long slot, long epoch,
            AtomicReference<ImportedFloorValidatorGate.Decision> gateDecision,
            ReadPhase readPhase) throws Exception {
        if (proposerPartDoneSlot == slot) {
            // AA-1: proposer part finished earlier in this slot (proposal
            // attempted or not the proposer). Go straight to attestation with
            // its own gate evaluation instead of repeating the full PROPOSE
            // probe after an ATTEST failure cleared the caches.
            boolean consumed = attest(slot, epoch, gateDecision, readPhase);
            if (consumed) {
                lastDutySlot = slot;
            }
            return;
        }
        boolean isProposer = false;
        BlockStoreInterface store = storeService.getStore();
        try {
            // CR-1/CR-4 (plan §16.30 Option B): a snapshot-imported floor has no live
            // stake history below its W_confirmed window, while the withdrawal/lease
            // lookback is longer. Refuse propose/attest until the floor is at least one
            // withdrawal delay old; the gate records a deterministic reason, increments
            // its refusal counter and logs the state change. One evaluation per slot,
            // like the warmup skip below.
            // V-3: proposing needs selection and proposer reads only.
            ImportedFloorValidatorGate.Decision decision = validatorDutyGate.evaluate(store,
                    networkParameters.getSlotsPerEpoch(), null, slot,
                    ImportedFloorValidatorGate.DutyRole.PROPOSE);
            gateDecision.set(decision);
            if (decision.refused()) {
                if (!decision.retryable()) {
                    lastDutySlot = slot;
                }
                return;
            }
            // M-3/V-2: exceptions from the reads below may publish a floor refusal.
            readPhase.begin(ImportedFloorValidatorGate.DutyRole.PROPOSE, "performDuty");
            // The proposer index refers to the SELECTION SNAPSHOT list (two epochs
            // back), the same list beacon validation recomputes it from — looking
            // it up in the live set would misidentify the proposer whenever the
            // two differ (activation/exit/top-up within the lookback window).
            final BlockStoreInterface snapshotStore = store;
            List<StakeRecord> validators = SlotService.selectionValidators(slot,
                    () -> slotService.confirmedTipBlock(snapshotStore), store,
                    networkParameters.getSlotsPerEpoch());
            long proposerIdx = slotService.selectProposer(slot, store);
            if (proposerIdx >= 0 && proposerIdx < validators.size()) {
                StakeRecord proposer = validators.get((int) proposerIdx);
                isProposer = java.util.Arrays.equals(proposer.getPubkey(), validatorKey.getPubKey());
            }
            // Single-proposer mode (pos.proposeEnabled=false): never propose,
            // but STILL attest below — the vote is what matters for finality.
            isProposer = isProposer && proposeEnabled;

            // BOOTSTRAP WARMUP: while the confirmed chain is shorter than
            // WARMUP_SLOTS, only the FIRST selection validator produces
            // beacons. Confirmation (~seconds per connect) lags production
            // (one beacon per slot per validator), so concurrent
            // slots seed same-height sibling forks that fragment small
            // meshes — observed as 4 conflicting heads on a fresh 5-node
            // boot, with no majority evidence to reconcile them. A single
            // deterministic producer grows genesis linearly until there is
            // enough confirmed chain for votes/reconciliation to be decisive.
            // Deterministic across nodes: the active set is chain-derived.
            //
            // NOTE: this warmup restriction is deliberately gated to a short
            // fresh chain. Applying the "lowest pubkey" rule to the WHOLE
            // bootstrap window on a live chain stalls the mesh (the deposit set
            // is only eventually consistent, so nodes disagree on the chosen
            // proposer and reject honest beacons) — observed on the 3-node prod
            // mesh. The pre-snapshot window is instead closed by WRITING the
            // validator snapshot (ServiceVerifyReward.processConfirmedPosState).
            if (isProposer) {
                long tipCl = 0;
                try {
                    tipCl = cacheBlockService.getMaxConfirmedReward(store).getChainLength();
                } catch (Exception e) {
                    log.debug("warmup: confirmed length unavailable: {}", e.getMessage());
                }
                if (tipCl < WARMUP_SLOTS) {
                    boolean firstValidator = false;
                    try {
                        String myPk = Utils.HEX.encode(validatorKey.getPubKey());
                        String minPk = null;
                        for (StakeRecord r : store.getAllStakeDeposits()) {
                            if (r == null || r.getPubkey() == null || r.isRefundLock()) {
                                continue;
                            }
                            String pk = Utils.HEX.encode(r.getPubkey());
                            if (minPk == null || pk.compareTo(minPk) < 0) {
                                minPk = pk;
                            }
                        }
                        firstValidator = minPk != null && minPk.equals(myPk);
                    } catch (Exception e) {
                        log.debug("warmup: first-validator pick failed: {}", e.getMessage());
                    }
                    if (!firstValidator) {
                        log.debug("warmup: confirmed chainlength {} < {} — only the first "
                                + "selection validator proposes", tipCl, WARMUP_SLOTS);
                        lastDutySlot = slot;
                        return;
                    }
                }
            }
        } finally {
            store.close();
        }

        // V-2: proposing, signing and publishing are not reads; a failure there
        // must leave the gate state unchanged.
        readPhase.end();
        if (isProposer) {
            store = storeService.getStore();
            try {
                if (mayPropose(slot)) {
                    // Record BEFORE signing: a crash afterwards costs one missed
                    // slot; an unrecorded proposal followed by a crash could
                    // produce a second signed beacon for the slot (self-slash).
                    // A failed record aborts the proposal instead of broadcasting
                    // a signature the node cannot protect across a restart.
                    if (recordProposed(slot, store)) {
                        slotService.proposeBeaconBlock(slot, validatorKey, store);
                    } else {
                        log.warn("Slashing protection: could not persist proposal for slot {}; "
                                + "skipping", slot);
                    }
                } else {
                    log.debug("Slashing protection: already proposed for slot {}, skipping", slot);
                }
            } finally {
                store.close();
            }
        }

        proposerPartDoneSlot = slot;
        ImportedFloorValidatorGate.Decision proposeDecision = gateDecision.get();
        if (proposeDecision != null && proposeDecision.allowed()) {
            lastProposeDecision = proposeDecision;
            lastProposeDecisionSlot = slot;
        }
        boolean consumed = attest(slot, epoch, gateDecision, readPhase);
        if (consumed) {
            lastDutySlot = slot;
        }
    }

    private boolean attest(long slot, long epoch,
            AtomicReference<ImportedFloorValidatorGate.Decision> gateDecision,
            ReadPhase readPhase) throws Exception {
        // Z-4: the ATTEST retry gap is separate from PROPOSE. While delayed or
        // exhausted, do not run the schedule/enforced reads again or consume
        // the slot here; the terminal failure already consumed it.
        if (enforcedReadRetries.admit(ImportedFloorValidatorGate.DutyRole.ATTEST, slot,
                RetryBudget.retryGapMillis(networkParameters))
                != RetryBudget.Admission.ATTEMPT) {
            return false;
        }
        BlockStoreInterface store = storeService.getStore();
        try {
            // W-3: the schedule read belongs to ATTEST and may defer; attribute
            // it to that role so the gate publishes the refusal instead of
            // keeping an earlier PROPOSE allow.
            readPhase.begin(ImportedFloorValidatorGate.DutyRole.ATTEST,
                    "AttestationScheduleService.forSlot");
            AttestationScheduleService.View schedule = AttestationScheduleService.forSlot(slot,
                    null, store, networkParameters.getSlotsPerEpoch());
            readPhase.end();
            // X-4: the schedule read recovered. Clear only the refusal that
            // this read published; an ATTEST refusal from the gate stays.
            validatorDutyGate.clearEnforcedReadDeferral(
                    ImportedFloorValidatorGate.DutyRole.ATTEST,
                    "AttestationScheduleService.forSlot");
            if (schedule.epoch() != epoch
                    || schedule.assignedSlot(validatorKey.getPubKey()) != slot) {
                return true;
            }
            // V-3: the attestation-only reads (schedule, stake and Casper) are
            // proven only in this validator's assigned slot.
            ImportedFloorValidatorGate.Decision attestDecision = validatorDutyGate.evaluate(store,
                    networkParameters.getSlotsPerEpoch(), null, slot,
                    ImportedFloorValidatorGate.DutyRole.ATTEST);
            gateDecision.set(attestDecision);
            if (attestDecision.refused()) {
                return !attestDecision.retryable();
            }
            readPhase.begin(ImportedFloorValidatorGate.DutyRole.ATTEST, "performDuty");
            // Do not attest before this validator's deposit is ACTIVE (the
            // MAX_SEED_LOOKAHEAD+1 activation delay): every receiver rejects
            // such votes as non-validator (CasperService.processVote), so
            // publishing them only burns a signature and
            // pollutes the attestation stream during bootstrap.
            if (stakeService.getEffectiveStake(validatorKey.getPubKey(), store) <= 0) {
                log.debug("Abstaining from attestation slot {}: deposit not active yet", slot);
                return true;
            }
            Sha256Hash beaconHead = cacheBlockService.getMaxConfirmedReward(store).getBlockHash();
            if (beaconHead == null) {
                beaconHead = ghostService.getDagRoot(store);
            }
            // PoS fork choice: attest to the LMD-GHOST head from the SAME root
            // the proposer and the connect-side fork choice use
            // (getDagRoot(), the highest justified checkpoint) so proposal,
            // attestation and reorg-decision all name the same head.
            try {
                Sha256Hash ghostRoot = ghostService.getDagRoot(store);
                Sha256Hash ghostHead = ghostService.executeGhost(ghostRoot, store);
                if (ghostHead != null) {
                    beaconHead = ghostHead;
                }
            } catch (Exception e) {
                log.debug("ghost attestation target failed, using confirmed head: {}", e.getMessage());
            }

            // CHAIN-derived attestation target. The beacon chain advances ~1
            // confirmed block per proposer slot, so the wall-clock epoch
            // (slot/slotsPerEpoch) runs FAR ahead of the chain epoch (confirmed
            // chainlength/slotsPerEpoch) on a
            // young chain. Targeting the wall-clock epoch makes every node derive
            // a different (or non-existent) epoch-boundary checkpoint, so
            // attestations fragment and 2/3 justification never forms. Targeting
            // the CHAIN epoch (deterministic from confirmed chainlength) makes
            // all nodes agree on the same checkpoint — the source of convergence.
            long chainEpoch = SlotService.currentChainEpoch(store, networkParameters.getSlotsPerEpoch());

            // Store-aware: a justified checkpoint this node no longer confirms
            // must not be published as our vote source (peers would reject it).
            // Null falls through to the genesis anchor below.
            CasperService.Checkpoint justified = casperService.getJustifiedCheckpoint(store);
            // BOOTSTRAP LIVENESS: with no justified checkpoint beyond genesis,
            // anchor votes at the GENESIS checkpoint (epoch 0 — justified and
            // finalized by definition, deterministic on every node). Abstaining
            // until a "real" justified checkpoint exists is self-defeating:
            // justification NEEDS those votes, so the abstention perpetuated
            // itself and froze finality permanently on any chain that failed to
            // justify within its first two epochs (observed: mesh at epoch 14
            // with justifiedEpoch null forever, every validator abstaining).
            long sourceEpoch = justified != null ? justified.epoch : 0;
            long targetEpoch = Math.max(0, chainEpoch);
            // FINALITY CATCH-UP: a justified checkpoint far behind the chain
            // epoch is a stall symptom, NOT a reason to abstain — justification
            // is only ever evaluated for epochs near the confirmed tip, so a
            // validator that withholds its vote whenever finality lags makes
            // the lag permanent (the old epochs are never re-evaluated). Keep
            // voting the chain-top epoch: once the mesh is on one chain, a
            // supermajority link from the (lagging) justified source straight
            // to the top re-justifies the head and consecutive-epoch
            // finalization resumes within ~2 epochs. Vote at the top is also
            // the ONLY target the evaluation pass can count (processEpoch(chain
            // epoch-1)); a vote to an older source+1 boundary could never be
            // re-evaluated.
            if (isFinalityLagging(sourceEpoch, chainEpoch) && lastCatchUpLogEpoch != sourceEpoch) {
                lastCatchUpLogEpoch = sourceEpoch;
                log.info("Finality catch-up: justifiedEpoch={} chainEpoch={} — continuing to vote {} -> {}",
                        sourceEpoch, chainEpoch, sourceEpoch, targetEpoch);
            }
            // STALL LIVENESS + DETERMINISM: the chain epoch is computed from
            // the live confirmed tip, but an epoch boundary is only derivable
            // when the tip is strictly past it — with the tip sitting exactly
            // on an epoch boundary the top epoch's checkpoint is transient and
            // abstaining here would freeze attestation production forever.
            // Fall back to the highest epoch whose boundary IS derivable from
            // the CONFIRMED CHAIN (a pure function of the store tip), NOT to
            // this node's in-memory checkpoint cache: a stale cache can sit at
            // a different epoch on each node after a stall, so the two attest
            // different checkpoints and quorum fragments (live L0 split at
            // cl 48430, eu1/eu2/eu3 diverging exactly at the epoch 6054
            // boundary).
            targetEpoch = casperService.highestConfirmableEpoch(store, targetEpoch);

            // C4: derive BOTH the target and the source from the target's
            // ancestry. The local justified checkpoint is node-local and may be
            // stale after a reorg; it is no longer what the signer publishes.
            // R6 (2026-12-05 review): read-only derivation — the duty must not
            // block on the reorg monitor.
            Sha256Hash targetCheckpoint = casperService.attestationCheckpoint(targetEpoch, store).getBlockHash();
            Block targetBlock = store.get(targetCheckpoint);
            Sha256Hash sourceCheckpoint = null;
            if (targetBlock != null) {
                long ancestrySource = casperService.highestJustifiedEpochOnAncestry(targetBlock,
                        targetEpoch, store);
                sourceCheckpoint = casperService.boundaryOnAncestry(targetBlock, ancestrySource, store);
                if (sourceCheckpoint != null) {
                    sourceEpoch = ancestrySource;
                }
            }
            if (sourceCheckpoint == null) {
                // Lock-free fallback: the duty must not block behind a reorg.
                sourceCheckpoint = casperService.ensureCheckpointWithoutChainLock(0, store).getBlockHash();
                sourceEpoch = 0L;
            }

            // DEGENERATE LINK: after a finality catch-up the justified epoch can
            // reach the chain-top epoch (source == target). A vote must link two
            // distinct checkpoints; signing this one is refused by the guard
            // (source changed within the same target epoch vs the last signed
            // record — potential equivocation), so abstain and wait for the
            // chain epoch to advance instead of emitting a refusal every slot.
            if (!linkIsSignable(sourceEpoch, targetEpoch)) {
                String pair = sourceEpoch + "->" + targetEpoch;
                if (!pair.equals(lastDegenerateLinkLog)) {
                    lastDegenerateLinkLog = pair;
                    log.info("Abstaining from attestation slot {}: source epoch {} is not behind "
                            + "target epoch {} — waiting for the chain epoch to advance",
                            slot, sourceEpoch, targetEpoch);
                }
                return true;
            }

            // ABSTAIN when the epoch boundary is not yet derivable: the fallback
            // target above is a node-local transient (this node's confirmed head)
            // that no other validator can match, so attesting it produces
            // permanently uncountable votes and fragments quorum (observed:
            // justification pinned at 3/5 while one voter named divergent
            // targets). A canonical boundary appears within a slot or two.
            if (!casperService.isCanonicalCheckpoint(targetEpoch, targetCheckpoint, store)) {
                log.debug("Abstaining from attestation slot {}: epoch-{} boundary not derivable yet "
                        + "(transient target {})", slot, targetEpoch,
                        Utils.HEX.encode(targetCheckpoint.getBytes()));
                return true;
            }

            // V-2: signing and publishing a vote are not reads.
            readPhase.end();
            // Slashing protection: one attestation per slot; only a
            // byte-identical re-vote is safe after a restart.
            if (!mayAttest(slot, beaconHead, targetCheckpoint)) {
                log.warn("Slashing protection: refusing to re-attest slot {} with different content", slot);
                return true;
            }
            AttestationData att = new AttestationData();
            att.setSlot(slot);
            att.setEpoch(epoch);
            att.setSourceEpoch(sourceEpoch);
            att.setTargetEpoch(targetEpoch);
            att.setBeaconBlockHash(beaconHead);
            att.setSourceCheckpoint(sourceCheckpoint);
            att.setTargetCheckpoint(targetCheckpoint);
            att.setValidatorPubkey(validatorKey.getPubKey());
            att.setBridgeCheckpointSignature(
                    signBridgeCheckpoint(sourceEpoch, sourceCheckpoint, targetEpoch,
                            targetCheckpoint, store));

            // H11 commit–reveal RANDAO: bind the current epoch's secret with a
            // reveal and commit to the NEXT epoch's secret in the same signed
            // attestation. The secret is derived from this validator's key; it
            // is never persisted, and publishing the reveal is safe (preimage
            // resistance) while the commitment makes the later reveal binding.
            byte[] randaoSeed = RandaoService.validatorSeedMaterial(validatorKey);
            if (randaoSeed != null) {
                att.setRandaoReveal(RandaoService.randaoSecret(randaoSeed, targetEpoch));
                byte[] nextSecret = RandaoService.randaoSecret(randaoSeed, targetEpoch + 1);
                att.setRandaoCommitment(RandaoService.randaoCommitment(nextSecret,
                        validatorKey.getPubKey(), targetEpoch + 1));
            }

            // SAME-EPOCH / REGRESSION ABSTENTION: a reorg can roll the chain
            // back (target/source epoch regression) or change a boundary the
            // node already signed. The guard MUST refuse such a vote —
            // re-signing would be equivocation — so pre-screen against the last
            // signed record with the FULL guard predicate and abstain quietly
            // until the chain moves past the recorded epochs instead of
            // emitting a guard error every slot.
            AttestationData lastSigned = lastSignedAttestation(store);
            if (lastSigned != null && guardWouldRefuse(lastSigned, att)) {
                String pair = att.getSourceEpoch() + "->" + att.getTargetEpoch() + ":"
                        + Utils.HEX.encode(targetCheckpoint.getBytes());
                if (!pair.equals(lastSameEpochAbstainLog)) {
                    lastSameEpochAbstainLog = pair;
                    log.info("Abstaining from attestation slot {}: the epoch {}-{} link conflicts with the "
                            + "last signed record (regression or boundary/source change by a reorg) — "
                            + "waiting for the chain to advance", slot, att.getSourceEpoch(), att.getTargetEpoch());
                }
                return true;
            }

            if (!reserveAttestation(att, store)) {
                return true;
            }
            recordAttested(slot, beaconHead, targetCheckpoint, store);

            // The signature covers the FULL attestation message (slot, epoch,
            // checkpoints, head, pubkey, RANDAO commitment/reveal) bound to this
            // chain, so it is verifiable end-to-end and never valid elsewhere.
            AttestationSigner.sign(att, validatorKey, networkParameters);

            casperService.processVote(att, store);

            // P2P first: the vote must not wait for an optional broker.
            if (p2pRelayService != null) {
                p2pRelayService.announceAttestation(att);
            }

            // Optional second path for consumers; send() is non-blocking.
            try {
                kafkaMessageProducer.sendAttestation(Utils.HEX.encode(att.getValidatorPubkey()),
                        Json.jsonmapper().writeValueAsBytes(att));
            } catch (Exception e) {
                log.debug("Kafka attestation publish failed: {}", e.getMessage());
            }

            // Best-effort loopback broadcast — GOSSIP-FALLBACK ONLY: with the
            // kafka consumers active (runKafkaStream) the sendAttestation
            // publish above already delivers this vote to every validator;
            // the HTTP copies were re-verified and re-gossiped by each
            // receiver for zero information (measurable CPU burn).
            // HTTP gossip fallback: with Kafka off, keep it alongside P2P.
            // Votes decide the justified checkpoint, so a missed P2P vote
            // delays confirmation; the duplicate HTTP copy is the tested
            // safety net and only costs one re-verification.
            if (!serverConfiguration.getRunKafkaStream()) {
                try {
                    List<String> discovered = requesterSeedDiscovery.getRequesters();
                    String[] urls;
                    if (!discovered.isEmpty()) {
                        urls = discovered.toArray(new String[0]);
                    } else {
                        urls = new String[] { "http://localhost:" + serverConfiguration.getPort() };
                    }
                    for (int i = 0; i < urls.length; i++) {
                        String base = RequesterSeedDiscovery.normalizeBase(urls[i]);
                        urls[i] = (base.contains("://") ? base : "http://" + base)
                                + "/" + ReqCmd.submitAttestation.name();
                    }
                    OkHttp3Util.postGossip(urls, Json.jsonmapper().writeValueAsBytes(att));
                } catch (Exception e) {
                    log.debug("Loopback attestation post failed: {}", e.getMessage());
                }
            }
            return true;
        } finally {
            store.close();
        }
    }

    /**
     * Sidecar signature over the bridge checkpoint transition derived from
     * the target boundary block. It is intentionally not part of the
     * consensus attestation message: block payloads stay the same size, while
     * full attestation gossip/persistence carries the extra signature used to
     * build light-client certificates. If the boundary commitment or previous
     * checkpoint is unavailable, no sidecar is emitted (fail closed).
     */
    private byte[] signBridgeCheckpoint(long sourceEpoch, Sha256Hash sourceCheckpoint,
            long targetEpoch, Sha256Hash targetCheckpoint, BlockStoreInterface store) {
        if (targetEpoch <= 0 || targetCheckpoint == null || store == null
                || validatorKey == null || networkParameters == null) {
            return null;
        }
        if (sourceEpoch < 0 || sourceEpoch >= targetEpoch || sourceCheckpoint == null) {
            return null;
        }
        try {
            long slots = networkParameters.getSlotsPerEpoch();
            long boundaryChainlength = BridgeLightClientCommitments.checkpointChainlength(
                    targetEpoch, slots);
            if (boundaryChainlength <= 0) {
                return null;
            }
            Block target = store.get(targetCheckpoint);
            if (target == null || target.getTransactions() == null
                    || target.getTransactions().isEmpty()) {
                return null;
            }
            net.bigtai.core.RewardInfo ri = new net.bigtai.core.RewardInfo()
                    .parseChecked(target.getTransactions().get(0).getData());
            if (ri == null || ri.getChainlength() != boundaryChainlength
                    || ri.getValidatorSetHash() == null) {
                return null;
            }
            // C1/C2: sign the REAL source of this vote, not a synthetic
            // targetEpoch - 1 link. The certificate then carries the actual
            // supermajority link and may skip epochs after a finality catch-up.
            Sha256Hash root = BridgeLightClientCommitments.confirmedRootForBoundary(store,
                    targetCheckpoint, boundaryChainlength);
            if (root == null) {
                return null;
            }
            Sha256Hash digest = net.bigtai.core.BridgeCheckpointDigest.signingDigest(
                    networkParameters.getChainId(), sourceEpoch, sourceCheckpoint, targetEpoch,
                    targetCheckpoint, ri.getValidatorSetHash(), root);
            // F5 honest signing guard: a key signs at most ONE bridge digest per
            // (chain, target epoch). Re-signing the identical digest is safe;
            // signing a different commitment for the same target epoch would be
            // slashable evidence of equivocation.
            String guardKey = "bridge_sidecar_" + Sha256Hash.of(validatorKey.getPubKey())
                    + "_" + Utils.HEX.encode(
                            networkParameters.getChainId().getBytes(
                                    java.nio.charset.StandardCharsets.UTF_8))
                    + "_" + targetEpoch;
            byte[] saved = store.getPosState("duty", guardKey);
            if (saved != null && saved.length > 0) {
                String previous = new String(saved,
                        java.nio.charset.StandardCharsets.UTF_8).trim();
                if (!previous.equals(digest.toString())) {
                    log.warn("Refusing conflicting bridge sidecar for {} epoch {}: already "
                            + "signed {}", networkParameters.getChainId(), targetEpoch, previous);
                    return null;
                }
            } else {
                store.savePosState("duty", guardKey,
                        digest.toString().getBytes(
                                java.nio.charset.StandardCharsets.UTF_8));
            }
            return validatorKey.sign(digest).serialize();
        } catch (Exception e) {
            log.debug("Bridge checkpoint sidecar unavailable for epoch {}: {}",
                    targetEpoch, e.getMessage());
            return null;
        }
    }
}
