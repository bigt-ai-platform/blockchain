package net.bigtai.state;

/**
 * Protocol constants for the finalized state snapshot (FSS) codecs and floor
 * records. Values are fixed by
 * {@code plan/consensus-state-snapshot-history-compaction.md} (R15, R16, R20,
 * R24, R26, A.9, A.10, A.11 and A.13); changing one changes the wire/state
 * format and requires a fresh genesis.
 */
public final class SnapshotConstants {

    private SnapshotConstants() {
    }

    /** Chainlengths retained above the finalized checkpoint window start (R15). */
    public static final long FINALITY_WALK_STEPS = 4096L;
    public static final long ATTESTATION_LOOKBACK_EPOCHS = 10L;
    public static final long PRUNE_KEEP_MARGIN = 512L;
    public static final long BOOTSTRAP_FINALITY_LAG_EPOCHS = 4L;

    /** Baseline slots per epoch used to pin the protocol window constants. */
    public static final long SLOTS_PER_EPOCH = 8L;

    /** R15 root window constants: 4688 chainlengths, 15 epochs, 120 slots at 8 slots. */
    public static final long W_CONFIRMED =
            FINALITY_WALK_STEPS + ATTESTATION_LOOKBACK_EPOCHS * SLOTS_PER_EPOCH + PRUNE_KEEP_MARGIN;
    public static final long W_EPOCH =
            ATTESTATION_LOOKBACK_EPOCHS + BOOTSTRAP_FINALITY_LAG_EPOCHS + 1L;
    public static final long W_SLOT = W_EPOCH * SLOTS_PER_EPOCH;

    /** Canonical leaf and chunk limits (§4.2, R26). */
    public static final int MAX_KEY_MATERIAL_BYTES = 65_536;
    public static final int MAX_CANONICAL_LEAF_BYTES = 25_165_824; // 24 MiB
    public static final int CHUNK_MAX_BYTES = 1_048_576; // 1 MiB
    public static final int CHUNK_MAX_LEAVES = 4096;

    /** Snapshot wire/control-message caps from A.11/R26 (all below the 32 MiB P2P default). */
    public static final int MAX_REQUEST_BYTES = 4_096;
    public static final int MAX_OFF_BYTES = 1_024;
    public static final int MAX_REJECT_BYTES = 1_024;
    public static final long MAX_QC_BYTES = 8L * 1024L * 1024L; // 8 MiB
    public static final long MAX_MANIFEST_BYTES = 8L * 1024L * 1024L; // 8 MiB
    public static final long MAX_PROOF_BYTES = 8L * 1024L * 1024L; // 8 MiB
    public static final long MAX_BODY_BYTES = 1_048_576L; // 1 MiB
    public static final int MAX_MODULE_SELECTION_BYTES = 65_536; // 64 KiB
    public static final int MAX_VOTE_BYTES = 8_192;
    public static final int MAX_SINGLE_LEAF_PROOF_BYTES = MAX_CANONICAL_LEAF_BYTES + 16_384;
    public static final int MAX_CHUNK_MESSAGE_BYTES = MAX_CANONICAL_LEAF_BYTES + 4_096;
    public static final int MAX_BODY_MESSAGE_BYTES =
            (int) MAX_BODY_BYTES + MAX_MODULE_SELECTION_BYTES + 4_096;
    public static final int MAX_ABS_REQUEST_BYTES = MAX_KEY_MATERIAL_BYTES + 4_096; // 69,632

    /** Node-local floor membership image caps (A.10). */
    public static final int MAX_FLOOR_IMAGE_BYTES = 512 * 1024 * 1024; // 512 MiB
    public static final int MAX_FLOOR_IMAGE_LEAVES = 8_000_000;

    /** Withdrawal delay in slots (protocol constant). */
    public static final long WITHDRAWAL_DELAY_SLOTS = 8_192L;

    /** Schema format versions (A.13). */
    public static final int SNAPSHOT_SCHEMA_FORMAT_VERSION = 1;
    public static final int MODULE_SCHEMA_SET_VERSION = 1;
    public static final int SCHEMA_VERSION_BASELINE =
            (SNAPSHOT_SCHEMA_FORMAT_VERSION << 16) | MODULE_SCHEMA_SET_VERSION;

    /** Domain separation strings for hashed records. */
    public static final String STATE_ROOT_DOMAIN = "BIGT-STATE-V1";
    public static final String FLOOR_MEMBERSHIP_DOMAIN = "BIGT-FLOORMEM-V1";
    public static final String STAGE_ROW_DOMAIN = "BIGT-STAGE-ROW-V1";
    public static final String STAGE_DOMAIN = "BIGT-STAGE-V1";
    public static final String HEADER_CHAIN_EMPTY_DOMAIN = "BIGT-HDR-CHAIN-EMPTY-V1";
    public static final String HEADER_CHAIN_DOMAIN = "BIGT-HDR-CHAIN-V1";

    /** R15 {@code W_confirmed(slotsPerEpoch)} in chainlengths. */
    public static long wConfirmed(long slotsPerEpoch) {
        if (slotsPerEpoch <= 0) {
            throw new IllegalArgumentException("slotsPerEpoch must be positive");
        }
        return FINALITY_WALK_STEPS + ATTESTATION_LOOKBACK_EPOCHS * slotsPerEpoch + PRUNE_KEEP_MARGIN;
    }

    /** R15 {@code W_slot(slotsPerEpoch)} = W_epoch * slotsPerEpoch. */
    public static long wSlot(long slotsPerEpoch) {
        if (slotsPerEpoch <= 0) {
            throw new IllegalArgumentException("slotsPerEpoch must be positive");
        }
        return W_EPOCH * slotsPerEpoch;
    }

    /**
     * The required pre-window header anchor chainlength for a checkpoint,
     * {@code max(0, checkpointChainlength - W_confirmed) - 1} (R20/A.10).
     */
    public static long expectedHeaderAnchorChainlength(long checkpointChainlength) {
        return expectedHeaderAnchorChainlength(checkpointChainlength, SLOTS_PER_EPOCH);
    }

    public static long expectedHeaderAnchorChainlength(long checkpointChainlength,
            long slotsPerEpoch) {
        return Math.max(0L, checkpointChainlength - wConfirmed(slotsPerEpoch)) - 1L;
    }
}
