package net.bigtai.server.service.base;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Process-wide counters for the L0 consensus fixes that used to ship behind
 * activation gates.
 *
 * <p>
 * The gates were removed when L0/ORDER were re-cut from genesis; the fixes now
 * apply at every epoch. These counters are the phase-0 instrumentation that
 * keeps the fixes observable: a healthy mesh should keep the fallback and
 * duplicate-slash counters at zero after bootstrap, so a rising value is a
 * signal, not a log line buried among thousands.
 */
public final class ConsensusFixMetrics {

	private static final AtomicLong CONFIRMED_STAKE_FALLBACK = new AtomicLong();
	private static final AtomicLong BOND_ROWS_WRITTEN = new AtomicLong();
	private static final AtomicLong BOND_ROWS_REVERTED = new AtomicLong();
	private static final AtomicLong POS_TRANSITIONS_APPLIED = new AtomicLong();
	private static final AtomicLong POS_TRANSITIONS_REVERTED = new AtomicLong();
	private static final AtomicLong DUPLICATE_SLASH_SKIPPED = new AtomicLong();

	private ConsensusFixMetrics() {
	}

	/**
	 * C1: times the confirmed-stake filter had to fall back to the unfiltered
	 * active set because filtering left no validators at all. This should only
	 * be non-zero while a chain's deposits are still unconfirmed (cold start, or
	 * a reorg that unconfirmed the last depositor).
	 */
	public static long confirmedStakeFallback() {
		return CONFIRMED_STAKE_FALLBACK.get();
	}

	/** Package-visible so the store can record a fallback without exposing a setter. */
	public static void noteConfirmedStakeFallback() {
		CONFIRMED_STAKE_FALLBACK.incrementAndGet();
	}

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
