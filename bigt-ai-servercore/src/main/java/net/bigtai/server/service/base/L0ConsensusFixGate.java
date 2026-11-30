package net.bigtai.server.service.base;

import net.bigtai.core.Block;

/**
 * Activation gate for the L0 consensus/payment fixes from
 * {@code plan/l0-mempool-payment-consensus-review.md}.
 *
 * <p>Every fix behind this gate changes which blocks L0 accepts, so per
 * {@code AGENTS.md} it may not take effect on a running node until an operator
 * sets an activation height. The default is {@link #NEVER_ACTIVATE}: the
 * legacy behaviour is preserved byte for byte, and nothing changes on L0
 * deployment until {@code -Dl0.consensusFix.activationHeight=H} (or the env var
 * {@value #ENV}) is set with a height the whole mesh agrees on.
 *
 * <p>Height semantics follow the PQ suite precedent
 * ({@code NetworkParameters.getPqSuiteActivationHeight}): the fix applies to
 * blocks at or above the configured height; {@code -1} (or unset, or
 * unparseable) means never.
 */
public final class L0ConsensusFixGate {

	/** System property naming the first block height at which the fixes apply. */
	public static final String PROPERTY = "l0.consensusFix.activationHeight";

	/** Environment variable equivalent of {@link #PROPERTY}. */
	public static final String ENV = "L0_CONSENSUS_FIX_ACTIVATION_HEIGHT";

	/**
	 * Activating the election changes (C2/C7/C8) by EPOCH rather than by block
	 * height: an epoch is {@code slot / slotsPerEpoch}, a pure function of chain
	 * data, so proposer and verifier flip on the same slot with no boundary skew.
	 * An operator maps the agreed activation height H to its slot epoch and sets
	 * this property on every node. Default: never.
	 */
	public static final String EPOCH_PROPERTY = "l0.consensusFix.activationEpoch";

	/** Environment variable equivalent of {@link #EPOCH_PROPERTY}. */
	public static final String EPOCH_ENV = "L0_CONSENSUS_FIX_ACTIVATION_EPOCH";

	/**
	 * Phase-3 activation: C6 (bond set) → C1b (transitions at confirm) → C5
	 * (deterministic slashing) → C9 (slashing validity at the parent). One epoch
	 * for the whole group, because C1b alone changes when state becomes live
	 * while C5/C6/C9 define what that state means; rolling them out separately
	 * would split the mesh on a state semantic, not just on a schedule.
	 * Default: never.
	 */
	public static final String STATE_TRANSITION_EPOCH_PROPERTY = "l0.consensusFix.stateTransitionEpoch";

	/** Environment variable equivalent of {@link #STATE_TRANSITION_EPOCH_PROPERTY}. */
	public static final String STATE_TRANSITION_EPOCH_ENV = "L0_CONSENSUS_FIX_STATE_TRANSITION_EPOCH";

	/**
	 * Fork-choice activation: L9 (supermajority denominator at the split point)
	 * and L10 (GHOST weight before the hash tie-break). Separate from the state
	 * group: these change which branch is adopted without changing what a
	 * confirmed block means. Default: never.
	 */
	public static final String FORK_CHOICE_EPOCH_PROPERTY = "l0.consensusFix.forkChoiceEpoch";

	/** Environment variable equivalent of {@link #FORK_CHOICE_EPOCH_PROPERTY}. */
	public static final String FORK_CHOICE_EPOCH_ENV = "L0_CONSENSUS_FIX_FORK_CHOICE_EPOCH";

	/**
	 * Slash-ledger activation: write a slash's real chain position even below
	 * gate B.
	 *
	 * <p>
	 * Gate A's EXIT check consults the slash ledger, but the ledger was only ever
	 * written with {@code evaluationChainlength}, which is {@code -1} for a
	 * SLASHING block (that expression parses {@code RewardInfo} from the block's
	 * own tx 0). Every live slash therefore wrote NO row and the EXIT check took
	 * its fail-closed branch. Correcting that changes which historical EXIT
	 * blocks are accepted, so it gets its own epoch: an operator enables it on
	 * the whole mesh at the same epoch, without also enabling the bond set and
	 * confirm-time application. Default: never. Gate B implies it.
	 */
	public static final String SLASH_LEDGER_EPOCH_PROPERTY = "l0.consensusFix.slashLedgerEpoch";

	/** Environment variable equivalent of {@link #SLASH_LEDGER_EPOCH_PROPERTY}. */
	public static final String SLASH_LEDGER_EPOCH_ENV = "L0_CONSENSUS_FIX_SLASH_LEDGER_EPOCH";

	/**
	 * Strict-finality activation (2026-11-29 review F-01): Casper requires MORE
	 * than 2/3 of the active stake, but the deployed comparison is
	 * {@code voted >= floor(2T/3)}. With three equal validators two votes
	 * finalize (exactly 2/3), and integer division rounds the bar down for most
	 * totals. Enabling this epoch switches both the justification test and the
	 * consecutive-epoch link to {@code voted * 3 > total * 2}. Default: never,
	 * so replay of pre-activation history stays byte-identical.
	 */
	public static final String STRICT_FINALITY_EPOCH_PROPERTY = "l0.consensusFix.strictFinalityEpoch";

	/** Environment variable equivalent of {@link #STRICT_FINALITY_EPOCH_PROPERTY}. */
	public static final String STRICT_FINALITY_EPOCH_ENV = "L0_CONSENSUS_FIX_STRICT_FINALITY_EPOCH";

	/**
	 * Election-snapshot activation (review F-04): the frozen {@code validators_}
	 * set must be derived from the boundary beacon's CHAIN epoch, not from the
	 * beacon's wall-clock slot epoch. The wall epoch (hundreds of thousands) is
	 * far above every chain epoch, so {@code activated_epoch <= ?} admitted every
	 * deposit and the activation delay was bypassed. Default: never.
	 */
	public static final String ELECTION_SNAPSHOT_EPOCH_PROPERTY = "l0.consensusFix.electionSnapshotEpoch";

	/** Environment variable equivalent of {@link #ELECTION_SNAPSHOT_EPOCH_PROPERTY}. */
	public static final String ELECTION_SNAPSHOT_EPOCH_ENV = "L0_CONSENSUS_FIX_ELECTION_SNAPSHOT_EPOCH";

	/**
	 * Per-epoch withdrawal release activation (review F-02): bond release must be
	 * a pure function of the chain epoch, not "up to churnLimit records per
	 * confirmation batch". Enabling this epoch records the deterministic release
	 * set for {@code e} under {@code withdraw/rel_<e>} and replays exactly that
	 * set on every later call, so one bulk confirm and N single confirms release
	 * the same stake. Default: never.
	 */
	public static final String WITHDRAWAL_EPOCH_PROPERTY = "l0.consensusFix.withdrawEpochEpoch";

	/** Environment variable equivalent of {@link #WITHDRAWAL_EPOCH_PROPERTY}. */
	public static final String WITHDRAWAL_EPOCH_ENV = "L0_CONSENSUS_FIX_WITHDRAW_EPOCH_EPOCH";

	/**
	 * Inactivity-leak activation (review F-03/F-07). The leak currently has no
	 * live caller; wiring it changes already-active state transitions, and the
	 * revert must first become bond-aware (it must subtract the leak delta, never
	 * overwrite the aggregate with an absolute pre-value). This gate reserves the
	 * epoch for that coordinated activation. Default: never.
	 */
	public static final String INACTIVITY_LEAK_EPOCH_PROPERTY = "l0.consensusFix.inactivityLeakEpoch";

	/** Environment variable equivalent of {@link #INACTIVITY_LEAK_EPOCH_PROPERTY}. */
	public static final String INACTIVITY_LEAK_EPOCH_ENV = "L0_CONSENSUS_FIX_INACTIVITY_LEAK_EPOCH";

	/**
	 * Bootstrap-election-window activation (review F-05): once a node's own
	 * finality is within a bounded number of chain epochs of its confirmed tip,
	 * strict finalized-seeded election is enforced without consulting any peer's
	 * advertised finalized chainlength. A single peer can therefore no longer hold
	 * the lenient window open. Default: never.
	 */
	public static final String BOOTSTRAP_WINDOW_EPOCH_PROPERTY = "l0.consensusFix.bootstrapWindowEpoch";

	/** Environment variable equivalent of {@link #BOOTSTRAP_WINDOW_EPOCH_PROPERTY}. */
	public static final String BOOTSTRAP_WINDOW_EPOCH_ENV = "L0_CONSENSUS_FIX_BOOTSTRAP_WINDOW_EPOCH";

	/** Never activate (the default): legacy behaviour, no consensus change. */
	public static final long NEVER_ACTIVATE = -1L;

	private L0ConsensusFixGate() {
	}

	/** The configured activation height, or {@link #NEVER_ACTIVATE}. */
	public static long activationHeight() {
		String raw = System.getProperty(PROPERTY);
		if (raw == null || raw.trim().isEmpty()) {
			raw = System.getenv(ENV);
		}
		if (raw == null || raw.trim().isEmpty()) {
			return NEVER_ACTIVATE;
		}
		try {
			long height = Long.parseLong(raw.trim());
			return height < 0 ? NEVER_ACTIVATE : height;
		} catch (NumberFormatException e) {
			return NEVER_ACTIVATE;
		}
	}

	/** True when the fixes apply to blocks at {@code height}. */
	public static boolean active(long height) {
		long activation = activationHeight();
		return activation != NEVER_ACTIVATE && height >= activation;
	}

	/** True when the fixes apply to {@code block}. */
	public static boolean active(Block block) {
		return block != null && active(block.getHeight());
	}

	private static long readLong(String property, String env) {
		String raw = System.getProperty(property);
		if (raw == null || raw.trim().isEmpty()) {
			raw = System.getenv(env);
		}
		if (raw == null || raw.trim().isEmpty()) {
			return NEVER_ACTIVATE;
		}
		try {
			long value = Long.parseLong(raw.trim());
			return value < 0 ? NEVER_ACTIVATE : value;
		} catch (NumberFormatException e) {
			return NEVER_ACTIVATE;
		}
	}

	/** Configured activation epoch, or {@link #NEVER_ACTIVATE}. */
	public static long activationEpoch() {
		return readLong(EPOCH_PROPERTY, EPOCH_ENV);
	}

	private static final java.util.concurrent.atomic.AtomicLong CONFIRMED_STAKE_FALLBACK =
			new java.util.concurrent.atomic.AtomicLong();

	/**
	 * C1: times the confirmed-stake filter had to fall back to the unfiltered
	 * active set because filtering left no validators at all. Like the C3
	 * bootstrap counter, this should only be non-zero while a chain's deposits are
	 * still unconfirmed (cold start, or a reorg that unconfirmed the last
	 * depositor) — a healthy mesh keeps it at zero, so a non-zero value is the
	 * signal that the filter is being bypassed.
	 */
	public static long confirmedStakeFallback() {
		return CONFIRMED_STAKE_FALLBACK.get();
	}

	/** Package-visible so the store can record a fallback without exposing a setter. */
	public static void noteConfirmedStakeFallback() {
		CONFIRMED_STAKE_FALLBACK.incrementAndGet();
	}

	/** True when the election fixes apply to slot epoch {@code epoch}. */
	public static boolean activeEpoch(long epoch) {
		long activation = activationEpoch();
		return activation != NEVER_ACTIVATE && epoch >= activation;
	}

	/** Configured state-transition activation epoch, or {@link #NEVER_ACTIVATE}. */
	public static long stateTransitionEpoch() {
		return readLong(STATE_TRANSITION_EPOCH_PROPERTY, STATE_TRANSITION_EPOCH_ENV);
	}

	/**
	 * True when the C6/C1b/C5/C9 group applies to a block at {@code chainEpoch}.
	 * Callers must pass the BLOCK's chain epoch (derived from the block's own
	 * position), never the node's tip: the gate decides what a block means, so
	 * it has to be a function of the block.
	 */
	public static boolean stateTransitionActive(long chainEpoch) {
		long activation = stateTransitionEpoch();
		return activation != NEVER_ACTIVATE && chainEpoch >= activation;
	}

	/** Configured slash-ledger activation epoch, or {@link #NEVER_ACTIVATE}. */
	public static long slashLedgerEpoch() {
		return readLong(SLASH_LEDGER_EPOCH_PROPERTY, SLASH_LEDGER_EPOCH_ENV);
	}

	/** True when a slash at {@code chainEpoch} records its real position. */
	public static boolean slashLedgerActive(long chainEpoch) {
		long activation = slashLedgerEpoch();
		return activation != NEVER_ACTIVATE && chainEpoch >= activation;
	}

	/** Configured strict-finality activation epoch, or {@link #NEVER_ACTIVATE}. */
	public static long strictFinalityEpoch() {
		return readLong(STRICT_FINALITY_EPOCH_PROPERTY, STRICT_FINALITY_EPOCH_ENV);
	}

	/** True when strict ({@code > 2/3}) finality applies at {@code chainEpoch}. */
	public static boolean strictFinalityActive(long chainEpoch) {
		long activation = strictFinalityEpoch();
		return activation != NEVER_ACTIVATE && chainEpoch >= activation;
	}

	/** Configured election-snapshot activation epoch, or {@link #NEVER_ACTIVATE}. */
	public static long electionSnapshotEpoch() {
		return readLong(ELECTION_SNAPSHOT_EPOCH_PROPERTY, ELECTION_SNAPSHOT_EPOCH_ENV);
	}

	/** True when the election snapshot uses the boundary CHAIN epoch at {@code chainEpoch}. */
	public static boolean electionSnapshotActive(long chainEpoch) {
		long activation = electionSnapshotEpoch();
		return activation != NEVER_ACTIVATE && chainEpoch >= activation;
	}

	/** Configured per-epoch withdrawal activation epoch, or {@link #NEVER_ACTIVATE}. */
	public static long withdrawalEpoch() {
		return readLong(WITHDRAWAL_EPOCH_PROPERTY, WITHDRAWAL_EPOCH_ENV);
	}

	/** True when withdrawals are released once per {@code chainEpoch}. */
	public static boolean withdrawalEpochActive(long chainEpoch) {
		long activation = withdrawalEpoch();
		return activation != NEVER_ACTIVATE && chainEpoch >= activation;
	}

	/** Configured inactivity-leak activation epoch, or {@link #NEVER_ACTIVATE}. */
	public static long inactivityLeakEpoch() {
		return readLong(INACTIVITY_LEAK_EPOCH_PROPERTY, INACTIVITY_LEAK_EPOCH_ENV);
	}

	/** True when the inactivity leak applies at {@code chainEpoch}. */
	public static boolean inactivityLeakActive(long chainEpoch) {
		long activation = inactivityLeakEpoch();
		return activation != NEVER_ACTIVATE && chainEpoch >= activation;
	}

	/** Configured bootstrap-window activation epoch, or {@link #NEVER_ACTIVATE}. */
	public static long bootstrapWindowEpoch() {
		return readLong(BOOTSTRAP_WINDOW_EPOCH_PROPERTY, BOOTSTRAP_WINDOW_EPOCH_ENV);
	}

	/** True when the peer-hint-free bootstrap predicate applies at {@code chainEpoch}. */
	public static boolean bootstrapWindowActive(long chainEpoch) {
		long activation = bootstrapWindowEpoch();
		return activation != NEVER_ACTIVATE && chainEpoch >= activation;
	}

	/** Configured fork-choice activation epoch, or {@link #NEVER_ACTIVATE}. */
	public static long forkChoiceEpoch() {
		return readLong(FORK_CHOICE_EPOCH_PROPERTY, FORK_CHOICE_EPOCH_ENV);
	}

	/** True when L9/L10 apply at the split point's {@code chainEpoch}. */
	public static boolean forkChoiceActive(long chainEpoch) {
		long activation = forkChoiceEpoch();
		return activation != NEVER_ACTIVATE && chainEpoch >= activation;
	}

	// ---- instrumentation -------------------------------------------------

	private static final java.util.concurrent.atomic.AtomicLong BOND_ROWS_WRITTEN =
			new java.util.concurrent.atomic.AtomicLong();
	private static final java.util.concurrent.atomic.AtomicLong BOND_ROWS_REVERTED =
			new java.util.concurrent.atomic.AtomicLong();
	private static final java.util.concurrent.atomic.AtomicLong POS_TRANSITIONS_APPLIED =
			new java.util.concurrent.atomic.AtomicLong();
	private static final java.util.concurrent.atomic.AtomicLong POS_TRANSITIONS_REVERTED =
			new java.util.concurrent.atomic.AtomicLong();
	private static final java.util.concurrent.atomic.AtomicLong DUPLICATE_SLASH_SKIPPED =
			new java.util.concurrent.atomic.AtomicLong();

	/** C6: bond rows written (live apply + backfill). */
	public static long bondRowsWritten() {
		return BOND_ROWS_WRITTEN.get();
	}

	/** C6: bond rows removed by a reorg revert. */
	public static long bondRowsReverted() {
		return BOND_ROWS_REVERTED.get();
	}

	/** C1b: confirm-path transitions applied. */
	public static long posTransitionsApplied() {
		return POS_TRANSITIONS_APPLIED.get();
	}

	/** C1b: confirm-path transitions reverted. */
	public static long posTransitionsReverted() {
		return POS_TRANSITIONS_REVERTED.get();
	}

	/** C5: later containers of an already-applied piece of evidence (no-ops). */
	public static long duplicateSlashSkipped() {
		return DUPLICATE_SLASH_SKIPPED.get();
	}

	public static void noteBondRowWritten() {
		BOND_ROWS_WRITTEN.incrementAndGet();
	}

	public static void noteBondRowReverted() {
		BOND_ROWS_REVERTED.incrementAndGet();
	}

	public static void notePosTransitionApplied() {
		POS_TRANSITIONS_APPLIED.incrementAndGet();
	}

	public static void notePosTransitionReverted() {
		POS_TRANSITIONS_REVERTED.incrementAndGet();
	}

	public static void noteDuplicateSlashSkipped() {
		DUPLICATE_SLASH_SKIPPED.incrementAndGet();
	}
}
