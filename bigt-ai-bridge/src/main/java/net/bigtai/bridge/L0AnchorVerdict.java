package net.bigtai.bridge;

/**
 * Result of verifying an untrusted L0 anchor record claim.
 *
 * <p>A failed proof fetch is not evidence that the burn is unsettled: it only
 * means this node could not decide, so callers must treat {@link #UNKNOWN} as
 * a deferral (hold back only the affected burn) rather than re-embedding a
 * burn that L0 may already have committed.</p>
 */
public enum L0AnchorVerdict {
    /** The anchor block and its burns are proven included in finalized L0. */
    VERIFIED,
    /** The claimed anchor is provably not the committed record. */
    DISPROVED,
    /** No decision was possible (endpoint unavailable/timeout/incomplete). */
    UNKNOWN
}
