package net.bigtai.server.service.base;

import java.math.BigInteger;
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
import net.bigtai.exception.VerificationException.InvalidOrderException;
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
 * this class with the same branch-stable inputs. In particular token selection
 * never reads a local confirmation flag: rows are ordered by token index and
 * then block hash, which every node that holds the same branch rows agrees on.
 */
public final class OrderRecordDerivation {

    private static final Comparator<Token> TOKEN_ORDER = Comparator
            .comparingLong(Token::getTokenindex)
            .thenComparing(t -> t.getBlockHash() == null ? "" : t.getBlockHash().toString())
            .thenComparingInt(Token::getDecimals);

    private OrderRecordDerivation() {
    }

    /** Deterministic token row for a token id, independent of row order and local flags. */
    public static Token canonicalToken(BlockStoreInterface store, String tokenid) throws BlockStoreException {
        if (store == null || tokenid == null) {
            return null;
        }
        return canonicalToken(store.getTokenID(tokenid));
    }

    /** Deterministic token row among {@code rows}, independent of row order and local flags. */
    public static Token canonicalToken(List<Token> rows) {
        if (rows == null || rows.isEmpty()) {
            return null;
        }
        return rows.stream().min(TOKEN_ORDER).orElse(null);
    }

    /**
     * Derive the order row for {@code block}. Payload parse failures are a
     * deterministic {@link BlockInvalidException}; missing branch inputs (an
     * input UTXO or the traded token row) remain a retryable
     * {@link BlockStoreException}.
     */
    public static OrderRecord derive(Block block, NetworkParameters params, BlockStoreInterface store,
            boolean confirmed) throws BlockStoreException {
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
            long fee = params == null ? 0L : params.getDefaultFee();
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
        Token traded = canonicalToken(store, tradedTokenid);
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
        if (burned == null) {
            return BigInteger.ZERO;
        }
        if (!burned.isBIG()) {
            return burned.getValue();
        }
        return burned.getValue().subtract(BigInteger.valueOf(fee)).max(BigInteger.ZERO);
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
