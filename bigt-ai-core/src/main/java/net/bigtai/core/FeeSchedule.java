package net.bigtai.core;

import java.util.Set;

/**
 * Versioned, genesis-defined fee schedule (plan/fee-market.md v1).
 *
 * <p>All fields of an enabled schedule are consensus inputs and are committed
 * by {@code NetworkParameters.consensusDigest()}. A disabled schedule is
 * omitted from the digest so legacy chains keep their historical genesis
 * hashes.</p>
 */
public final class FeeSchedule {

    /** Fixed v1 policy version. Changing any fixed v1 constant needs v2. */
    public static final int V1 = 1;

    /** Fixed v1 policy constants; they are not node properties. */
    public static final long INCLUDED_WEIGHT = 13_000L;
    public static final long SIGOP_WEIGHT = 64L;
    public static final long EXTRA_OUTPUT_WEIGHT = 64L;
    public static final long FEE_RATE_DENOMINATOR = 1_000L;

    /** Proposed v1 defaults (0.5 BIG base, 10,000 units per 1000 weight). */
    public static final long V1_BASE_FEE = 500_000L;
    public static final long V1_FEE_RATE_PER_KB = 10_000L;

    /**
     * Provisional v1 resource ceilings. Phase 0 calibration may revise them
     * only by shipping a new chain genesis.
     */
    public static final int V1_MAX_TX_BYTES = 1_024 * 1_024;
    public static final int V1_MAX_TX_PERSISTENT_BYTES = 256 * 1_024;
    public static final int V1_MAX_BLOCK_BYTES = 20 * 1_024 * 1_024;
    public static final int V1_MAX_BLOCK_PERSISTENT_BYTES = 2 * 1_024 * 1_024;
    public static final long V1_MAX_BLOCK_WEIGHT = 25_000_000L;

    /**
     * Fixed v1 persistent-payload table. Bytes of a transaction whose
     * dataClassName is in this table are counted a second time because the
     * payload is persisted beyond the immediate UTXO effect. Protocol message
     * classes are explicitly excluded; unknown classes count as persistent so
     * an unrecognised payload cannot avoid storage pricing.
     */
    public static final Set<String> PERSISTENT_DATA_CLASSES = Set.of(
            "TOKEN",
            "PAYMULTISIGN",
            "CONTACTINFO",
            "MYHOMEADDRESS",
            "UPLOADFILE",
            "UploadfileInfo",
            "FILE",
            "USERDATA",
            "UserData",
            "VOS",
            "SERVERURL",
            "LANG",
            "BlockSolveType",
            "UserSettingDataInfo",
            "OrderOpen",
            "OrderOpenInfo",
            "OrderCancelInfo",
            "IdentityData",
            "KeyValueList",
            "Prescription",
            "Certificate",
            "NFT",
            "SocialRecord",
            "SecurityActionInfo",
            "SecurityClaimInfo",
            "ContractEventInfo",
            "ContractEventCancelInfo",
            "EVMTransactionInfo",
            "StablecoinPolicy",
            "PredictionPayout");

    /**
     * Protocol/transient data classes that are not stored as application
     * payload rows. They are exempt from the persistent surcharge (their
     * canonical bytes are still priced by {@code canonicalTxBytes}).
     */
    public static final Set<String> NON_PERSISTENT_DATA_CLASSES = Set.of(
            "SlotData2",
            "LayerAnchor",
            "BridgeBurnInfo",
            "BridgeLightClientUpdate",
            "PegInInfo",
            "VaultReleaseInfo",
            "IssueWrappedToken",
            "StakeDeposit",
            "SlashingProof",
            "ExitRequest");

    private final int version;
    private final boolean enabled;
    private final long baseFee;
    private final long feeRatePerKb;
    private final int maxTxBytes;
    private final int maxTxPersistentBytes;
    private final int maxBlockBytes;
    private final int maxBlockPersistentBytes;
    private final long maxBlockWeight;

    public FeeSchedule(int version, boolean enabled, long baseFee, long feeRatePerKb,
            int maxTxBytes, int maxTxPersistentBytes, int maxBlockBytes,
            int maxBlockPersistentBytes, long maxBlockWeight) {
        if (version < 0) {
            throw new IllegalArgumentException("fee schedule version must be >= 0");
        }
        if (baseFee < 0 || feeRatePerKb < 0) {
            throw new IllegalArgumentException("fee schedule amounts must be non-negative");
        }
        if (maxTxBytes < 0 || maxTxPersistentBytes < 0 || maxBlockBytes < 0
                || maxBlockPersistentBytes < 0 || maxBlockWeight < 0) {
            throw new IllegalArgumentException("fee schedule ceilings must be non-negative");
        }
        if (enabled && (maxTxBytes <= 0 || maxBlockBytes <= 0 || maxBlockWeight <= 0)) {
            throw new IllegalArgumentException("enabled fee schedule needs positive size/weight ceilings");
        }
        if (enabled) {
            if (maxTxBytes > maxBlockBytes) {
                throw new IllegalArgumentException("maxTxBytes cannot exceed maxBlockBytes");
            }
            if (maxTxPersistentBytes > maxBlockPersistentBytes) {
                throw new IllegalArgumentException(
                        "maxTxPersistentBytes cannot exceed maxBlockPersistentBytes");
            }
        }
        this.version = version;
        this.enabled = enabled;
        this.baseFee = baseFee;
        this.feeRatePerKb = feeRatePerKb;
        this.maxTxBytes = maxTxBytes;
        this.maxTxPersistentBytes = maxTxPersistentBytes;
        this.maxBlockBytes = maxBlockBytes;
        this.maxBlockPersistentBytes = maxBlockPersistentBytes;
        this.maxBlockWeight = maxBlockWeight;
    }

    /** The proposed v1 schedule: 0.5 BIG base, 10,000 per 1000 weight. */
    public static FeeSchedule v1() {
        return new FeeSchedule(V1, true, V1_BASE_FEE, V1_FEE_RATE_PER_KB,
                V1_MAX_TX_BYTES, V1_MAX_TX_PERSISTENT_BYTES,
                V1_MAX_BLOCK_BYTES, V1_MAX_BLOCK_PERSISTENT_BYTES,
                V1_MAX_BLOCK_WEIGHT);
    }

    /** Legacy flat-fee mode: no weight fee and no schedule ceilings. */
    public static FeeSchedule disabled() {
        return new FeeSchedule(0, false, 0L, 0L, 0, 0, 0, 0, 0L);
    }

    public int getVersion() {
        return version;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public long getBaseFee() {
        return baseFee;
    }

    public long getFeeRatePerKb() {
        return feeRatePerKb;
    }

    public int getMaxTxBytes() {
        return maxTxBytes;
    }

    public int getMaxTxPersistentBytes() {
        return maxTxPersistentBytes;
    }

    public int getMaxBlockBytes() {
        return maxBlockBytes;
    }

    public int getMaxBlockPersistentBytes() {
        return maxBlockPersistentBytes;
    }

    public long getMaxBlockWeight() {
        return maxBlockWeight;
    }

    /** Fixed v1 included weight; currently identical for every schedule version. */
    public long getIncludedWeight() {
        return INCLUDED_WEIGHT;
    }

    /**
     * Persistent bytes charged for a transaction under this schedule's fixed
     * v1 classification table.
     */
    public long persistentPayloadBytes(Transaction tx) {
        if (tx == null || tx.getData() == null || tx.getData().length == 0) {
            return 0L;
        }
        String dataClassName = tx.getDataClassName();
        if (dataClassName == null || dataClassName.isEmpty()) {
            return tx.getData().length;
        }
        if (NON_PERSISTENT_DATA_CLASSES.contains(dataClassName)) {
            return 0L;
        }
        // Known persistent classes and unknown application payloads both pay
        // the persistent surcharge; the latter is fail-safe against evasion.
        return tx.getData().length;
    }

    /** Canonical string committed by the chain parameter digest when enabled. */
    public String canonicalString() {
        return "version=" + version
                + ";enabled=" + enabled
                + ";baseFee=" + baseFee
                + ";feeRatePerKb=" + feeRatePerKb
                + ";includedWeight=" + INCLUDED_WEIGHT
                + ";sigopWeight=" + SIGOP_WEIGHT
                + ";extraOutputWeight=" + EXTRA_OUTPUT_WEIGHT
                + ";persistentMultiplier=2"
                + ";executionUnits=0"
                + ";persistentClasses=" + String.join(",", PERSISTENT_DATA_CLASSES.stream().sorted().toList())
                + ";nonPersistentClasses="
                + String.join(",", NON_PERSISTENT_DATA_CLASSES.stream().sorted().toList())
                + ";maxTxBytes=" + maxTxBytes
                + ";maxTxPersistentBytes=" + maxTxPersistentBytes
                + ";maxBlockBytes=" + maxBlockBytes
                + ";maxBlockPersistentBytes=" + maxBlockPersistentBytes
                + ";maxBlockWeight=" + maxBlockWeight;
    }

    @Override
    public String toString() {
        return canonicalString();
    }
}
