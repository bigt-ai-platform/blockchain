package net.bigtai.server.fee;

import java.util.Set;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;

/**
 * Exact-shaped protocol fee exemptions for the v1 fee market. An exempt
 * message never makes other transactions in the same block free.
 */
public final class FeeExemption {

    public static final String STAKE = "StakeDeposit";
    public static final String SLASHING = "SlashingProof";
    public static final String EXIT = "ExitRequest";
    public static final String LAYER_ANCHOR = "LayerAnchor";
    public static final String BRIDGE_UPDATE = "BridgeLightClientUpdate";
    public static final String PEG_IN = "PegInInfo";
    public static final String VAULT_RELEASE = "VaultReleaseInfo";
    public static final String ISSUE_WRAPPED = "IssueWrappedToken";

    private static final Set<String> PROTOCOL_DATA_CLASSES = Set.of(
            STAKE, SLASHING, EXIT, LAYER_ANCHOR, BRIDGE_UPDATE, PEG_IN,
            VAULT_RELEASE, ISSUE_WRAPPED);

    private FeeExemption() {
    }

    /**
     * Whether one transaction is a protocol message that pays no weight fee.
     *
     * @param block                 containing block
     * @param tx                    transaction being validated
     * @param coinbase              whether the transaction is a coinbase
     * @param mintTx                whether the block validator classified it as a protocol mint
     * @param crosstangleFeeExempt  whether the CROSSTANGLE block is the exact authorized protocol shape
     */
    public static boolean isProtocolExempt(Block block, Transaction tx, boolean coinbase,
            boolean mintTx, boolean crosstangleFeeExempt) {
        if (tx == null) {
            return false;
        }
        if (coinbase || mintTx) {
            return true;
        }
        BlockType type = block == null ? null : block.getBlockType();
        String dataClass = tx.getDataClassName();
        if (type == BlockType.BLOCKTYPE_BEACON) {
            // RewardInfo and compact SlotData are zero-input protocol messages;
            // any input-bearing transaction in a beacon must still pay.
            return tx.getInputs() == null || tx.getInputs().isEmpty()
                    || SlotDataCodec.isSlotData(dataClass);
        }
        if (type == BlockType.BLOCKTYPE_STAKE) {
            return STAKE.equals(dataClass);
        }
        if (type == BlockType.BLOCKTYPE_SLASHING) {
            return SLASHING.equals(dataClass);
        }
        if (type == BlockType.BLOCKTYPE_EXIT) {
            return EXIT.equals(dataClass);
        }
        if (type == BlockType.BLOCKTYPE_CROSSTANGLE) {
            // Exact protocol message classes are exempt even when an unrelated
            // ordinary transfer sits in the same block; that transfer still
            // pays its own fee. A bridge burn is never exempt: its fee is
            // required on top of the burned native BIG amount.
            return LAYER_ANCHOR.equals(dataClass) || BRIDGE_UPDATE.equals(dataClass)
                    || PEG_IN.equals(dataClass) || VAULT_RELEASE.equals(dataClass)
                    || ISSUE_WRAPPED.equals(dataClass);
        }
        return false;
    }

    /** Mempool approximation: protocol data classes are not asked for a fee. */
    public static boolean isProtocolDataClass(String dataClass) {
        return dataClass != null && (PROTOCOL_DATA_CLASSES.contains(dataClass)
                || SlotDataCodec.isSlotData(dataClass));
    }
}
