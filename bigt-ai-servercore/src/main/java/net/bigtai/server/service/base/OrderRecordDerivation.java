package net.bigtai.server.service.base;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

import net.bigtai.core.Block;
import net.bigtai.core.Coin;
import net.bigtai.core.OrderLimits;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Side;
import net.bigtai.core.Token;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;
import net.bigtai.exception.VerificationException.InvalidOrderException;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.store.BlockStoreInterface;

/**
 * One deterministic derivation of an {@link OrderRecord} from an order-open
 * block.
 *
 * <p>Connection ({@code OrderValidationSupport.connectOrder}) and the branch
 * verdict overlay ({@code ReferenceVerdicts.confirmOrderRecord}) used to
 * reconstruct the record with different rules: connect applied v1 escrow and
 * price normalization and selected a token row using the node-local
 * {@code isConfirmed} column, while the verdict overlay read the raw first
 * token row with no normalization. The derived record is consensus-visible
 * (decimals and price feed matching/payout arithmetic), so both paths now call
 * this class with the same branch-scoped inputs. Token selection only considers
 * rows whose issuance is accepted/confirmed on the branch, then orders those
 * rows by token index and block hash. The node-local confirmation flag is not a
 * branch fact: a branch overlay supplies branch truth in {@code isConfirmed},
 * while raw reads resolve confirmation from the block's branch ancestry.
 */
public final class OrderRecordDerivation {

    private static final Comparator<Token> TOKEN_ORDER = Comparator
            .comparingLong(Token::getTokenindex)
            .thenComparing(t -> t.getBlockHash() == null ? "" : t.getBlockHash().toString());

    private OrderRecordDerivation() {
    }

    /**
     * Deterministic token row for a token id. Rows whose issuance is not
     * accepted/confirmed on the branch are ignored; among branch rows the
     * selection is independent of row order and node-local confirmation flags.
     */
    public static Token canonicalToken(BlockStoreInterface store, String tokenid) throws BlockStoreException {
        return canonicalToken(store, tokenid, null);
    }

    /**
     * Branch-scoped token selection. {@code branchAnchor} is the reward-chain
     * anchor whose ancestry decides whether an issuance row belongs to the
     * branch; when the store is already a branch-effects overlay its normalized
     * {@code isConfirmed} flag is the branch truth.
     */
    public static Token canonicalToken(BlockStoreInterface store, String tokenid, Sha256Hash branchAnchor)
            throws BlockStoreException {
        return canonicalToken(store, tokenid, branchAnchor, false);
    }

    /**
     * Branch-scoped token selection with an explicit missing-anchor policy.
     * A connect path passes {@code requireBranchAnchor=true}: deriving from
     * the single node-local token row when the branch is unknown would make
     * consensus-visible decimals depend on local table contents.
     */
    public static Token canonicalToken(BlockStoreInterface store, String tokenid, Sha256Hash branchAnchor,
            boolean requireBranchAnchor) throws BlockStoreException {
        if (store == null || tokenid == null) {
            return null;
        }
        List<Token> rows = store.getTokenID(tokenid);
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        return canonicalToken(branchRows(store, rows, branchAnchor, requireBranchAnchor));
    }

    /** Deterministic token row among already branch-scoped {@code rows}. */
    public static Token canonicalToken(List<Token> rows) {
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        return rows.stream().min(TOKEN_ORDER).orElse(null);
    }

    /**
     * Filter {@code rows} to issuances accepted/confirmed on the branch. An
     * effects overlay has already rewritten {@code isConfirmed} to branch
     * truth, so only confirmed rows are eligible. On a raw store with an
     * anchor, confirmation is derived from the anchor ancestry. Legacy
     * fixtures without any branch context keep the historical preference for
     * locally confirmed rows, falling back to all rows when none is marked.
     */
    private static List<Token> branchRows(BlockStoreInterface store, List<Token> rows,
            Sha256Hash branchAnchor, boolean requireBranchAnchor) throws BlockStoreException {
        if (ReferenceVerdicts.isBranchOverlay(store)) {
            List<Token> accepted = new ArrayList<>();
            for (Token row : rows) {
                if (row != null && row.isConfirmed()) {
                    accepted.add(row);
                }
            }
            return accepted;
        }
        if (branchAnchor != null) {
            List<Token> accepted = new ArrayList<>();
            for (Token row : rows) {
                if (row == null || row.getBlockHash() == null) {
                    continue;
                }
                if (confirmationChainlength(store, row.getBlockHash(), branchAnchor) >= 0) {
                    accepted.add(row);
                }
            }
            return accepted;
        }
        if (requireBranchAnchor) {
            // Branch-anchored connect: an unresolved anchor is missing chain
            // data, not permission to fall back to one local row.
            throw new TransientCheckException(
                    "order token branch anchor is unavailable for " + rows.size() + " local row(s)");
        }
        // No branch context: the node-local confirmed flag is NOT a branch
        // fact. A single row cannot conflict and is kept for legacy fixtures;
        // multiple competing issuances are ambiguous without branch data, so
        // fail closed instead of choosing from the raw local table (or its
        // mutable confirmation flag).
        return rows.size() == 1 ? rows : List.of();
    }

    private static long confirmationChainlength(BlockStoreInterface store, Sha256Hash blockHash,
            Sha256Hash branchAnchor) throws BlockStoreException {
        try {
            long onAncestry = SettlementReferences.confirmationChainlengthOnAncestry(
                    blockHash, branchAnchor, store);
            if (onAncestry >= 0) {
                return onAncestry;
            }
        } catch (TransientCheckException e) {
            throw e;
        } catch (VerificationException.MissingDependencyException e) {
            throw new TransientCheckException(
                    "order token branch confirmation is unavailable for " + blockHash, e);
        } catch (BlockStoreException e) {
            throw e;
        }
        long effect = ReferenceVerdicts.effectConfirmationChainlength(store, blockHash);
        if (effect >= 0) {
            return effect;
        }
        return -1L;
    }

    /**
     * Derive the order row for {@code block}. Payload parse failures are a
     * deterministic {@link BlockInvalidException}; missing branch inputs (an
     * input UTXO or the traded token row) remain a retryable
     * {@link BlockStoreException}.
     */
    public static OrderRecord derive(Block block, NetworkParameters params, BlockStoreInterface store,
            boolean confirmed) throws BlockStoreException {
        return derive(block, params, store, confirmed, null);
    }

    public static OrderRecord derive(Block block, NetworkParameters params, BlockStoreInterface store,
            boolean confirmed, Sha256Hash branchAnchor) throws BlockStoreException {
        return derive(block, params, store, confirmed, branchAnchor, false);
    }

    /**
     * @param requireBranchAnchor when true, connect-style derivation refuses
     *            the legacy single-local-row fallback and defers until the
     *            branch anchor is available.
     */
    public static OrderRecord derive(Block block, NetworkParameters params, BlockStoreInterface store,
            boolean confirmed, Sha256Hash branchAnchor, boolean requireBranchAnchor)
            throws BlockStoreException {
        // The caller supplies the branch snapshot. Missing branch data is not
        // replaced with the node-local confirmed flag: branchRows fails closed
        // for ambiguous rows. Overlay stores carry branch truth directly.
        Sha256Hash anchor = branchAnchor;
        if (block == null || block.getTransactions() == null || block.getTransactions().isEmpty()) {
            throw new BlockInvalidException("ORDER_OPEN block has no transactions");
        }
        Transaction tx = block.getTransactions().get(0);
        byte[] data = tx.getData();
        if (data == null) {
            throw new BlockInvalidException("ORDER_OPEN block has no payload");
        }
        OrderOpenInfo info;
        try {
            info = new OrderOpenInfo().parseChecked(data);
        } catch (RuntimeException e) {
            throw new BlockInvalidException("malformed order-open payload", e);
        }
        if (info.getVersion() == 1) {
            Coin burned = countBurnedToken(block, store);
            if (burned == null) {
                throw new BlockInvalidException("version-1 order has no burned input");
            }
            BigInteger fee = params == null ? BigInteger.ZERO
                    : net.bigtai.server.fee.TransactionFeeAccounting.attachedFee(tx, params);
            info.setOfferValue(legacyVersionOneEscrow(burned, fee));
            info.setOfferTokenid(burned.getTokenHex());
        }
        boolean buy;
        try {
            if (info.getTargetTokenid() == null) {
                throw new BlockInvalidException("order has no target tokenid");
            }
            buy = info.buy();
        } catch (BlockInvalidException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BlockInvalidException("malformed order-open payload", e);
        }
        Side side = buy ? Side.BUY : Side.SELL;
        String tradedTokenid = buy ? info.getTargetTokenid() : info.getOfferTokenid();
        Token traded = canonicalToken(store, tradedTokenid, anchor, requireBranchAnchor);
        if (traded == null) {
            throw new BlockStoreException("order token is unknown for " + block.getHash());
        }
        OrderRecord record = new OrderRecord(block.getHash(), Sha256Hash.ZERO_HASH, info.getOfferValue(),
                info.getOfferTokenid(), confirmed, false, null, info.getTargetValue(), info.getTargetTokenid(),
                info.getBeneficiaryPubKey(), info.getValidToTime(), info.getValidFromTime(), side.name(),
                info.getBeneficiaryAddress(), info.getOrderBaseToken(), info.getPrice(), traded.getDecimals());
        try {
            applyVersionPrice(record, info);
        } catch (InvalidOrderException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new BlockInvalidException("cannot derive order price", e);
        }
        return record;
    }

    /** Burned value of an order block (all tokens; version-1 normalization). */
    public static Coin countBurnedToken(Block block, BlockStoreInterface store) throws BlockStoreException {
        Coin burnedCoins = null;
        for (Transaction tx : block.getTransactions()) {
            for (TransactionInput in : tx.getInputs()) {
                UTXO prevOut = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
                        in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
                if (prevOut == null) {
                    throw new IllegalStateException("block spends a non-existent output " + in.getOutpoint());
                }
                if (burnedCoins == null) {
                    burnedCoins = Coin.valueOf(0, Utils.HEX.encode(prevOut.getValue().getTokenid()));
                }
                try {
                    burnedCoins = burnedCoins.add(prevOut.getValue());
                } catch (IllegalArgumentException e) {
                    throw new InvalidOrderException(e.getMessage());
                }
            }
            for (TransactionOutput out : tx.getOutputs()) {
                if (burnedCoins == null) {
                    burnedCoins = Coin.valueOf(0, Utils.HEX.encode(out.getValue().getTokenid()));
                }
                try {
                    burnedCoins = burnedCoins.subtract(out.getValue());
                } catch (IllegalArgumentException e) {
                    throw new InvalidOrderException(e.getMessage());
                }
            }
        }
        return burnedCoins;
    }

    /** Burned value of a specific token in an order block (validation helper). */
    public static Coin countBurnedToken(Block block, String tokenid, BlockStoreInterface store)
            throws BlockStoreException {
        Coin burnedCoins = null;
        for (Transaction tx : block.getTransactions()) {
            for (TransactionInput in : tx.getInputs()) {
                UTXO prevOut = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
                        in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
                if (prevOut == null) {
                    throw new IllegalStateException("block spends a non-existent output " + in.getOutpoint());
                }
                if (Utils.HEX.encode(prevOut.getValue().getTokenid()).equals(tokenid)) {
                    if (burnedCoins == null) {
                        burnedCoins = Coin.valueOf(0, Utils.HEX.encode(prevOut.getValue().getTokenid()));
                    }
                    try {
                        burnedCoins = burnedCoins.add(prevOut.getValue());
                    } catch (IllegalArgumentException e) {
                        throw new InvalidOrderException(e.getMessage());
                    }
                }
            }
            for (TransactionOutput out : tx.getOutputs()) {
                if (burnedCoins != null && Utils.HEX.encode(out.getValue().getTokenid()).equals(tokenid)) {
                    try {
                        burnedCoins = burnedCoins.subtract(out.getValue());
                    } catch (IllegalArgumentException e) {
                        throw new InvalidOrderException(e.getMessage());
                    }
                }
            }
        }
        return burnedCoins;
    }

    /**
     * The version-1 payload has no offer field, so its escrow is derived from
     * the verified burn. A BIG wallet burn includes the attached native fee;
     * that fee is not escrow.
     */
    public static BigInteger legacyVersionOneEscrow(Coin burned, long fee) {
        return legacyVersionOneEscrow(burned, BigInteger.valueOf(fee));
    }

    public static BigInteger legacyVersionOneEscrow(Coin burned, BigInteger fee) {
        if (burned == null) {
            return BigInteger.ZERO;
        }
        if (!burned.isBIG()) {
            return burned.getValue();
        }
        return burned.getValue().subtract(fee == null ? BigInteger.ZERO : fee)
                .max(BigInteger.ZERO);
    }

    /** Legacy version-1 orders carry no price in the payload; derive it. */
    public static void applyVersionPrice(OrderRecord record, OrderOpenInfo info) {
        if (info.getVersion() != 1) {
            return;
        }
        boolean buy = NetworkParameters.BIGT_AI_TOKENID_STRING.equals(record.getOfferTokenid());
        if (buy) {
            record.setPrice(calc(record.getOfferValue(), record.getTokenDecimals(), record.getTargetValue()));
        } else {
            record.setPrice(calc(record.getTargetValue(), record.getTokenDecimals(), record.getOfferValue()));
        }
    }

    private static BigInteger calc(BigInteger m, int decimals, BigInteger d) {
        if (m == null || d == null || d.signum() <= 0) {
            throw new InvalidOrderException("Invalid order price dividend/divisor");
        }
        BigInteger price = m.multiply(BigInteger.TEN.pow(decimals)).divide(d);
        if (!OrderLimits.isValid(price)) {
            throw new InvalidOrderException("Derived price is outside 1 .. 2^256-1: " + price);
        }
        return price;
    }

    /** Compare the consensus-visible deterministic fields of two order records. */
    public static boolean sameDerivedFields(OrderRecord a, OrderRecord b) {
        if (a == null || b == null) {
            return a == b;
        }
        return Objects.equals(a.getOfferValue(), b.getOfferValue())
                && Objects.equals(a.getOfferTokenid(), b.getOfferTokenid())
                && Objects.equals(a.getTargetValue(), b.getTargetValue())
                && Objects.equals(a.getTargetTokenid(), b.getTargetTokenid())
                && Arrays.equals(a.getBeneficiaryPubKey(), b.getBeneficiaryPubKey())
                && Objects.equals(a.getValidToTime(), b.getValidToTime())
                && Objects.equals(a.getValidFromTime(), b.getValidFromTime())
                && a.getSide() == b.getSide()
                && Objects.equals(a.getBeneficiaryAddress(), b.getBeneficiaryAddress())
                && Objects.equals(a.getOrderBaseToken(), b.getOrderBaseToken())
                && Objects.equals(a.getPrice(), b.getPrice())
                && a.getTokenDecimals() == b.getTokenDecimals();
    }
}
