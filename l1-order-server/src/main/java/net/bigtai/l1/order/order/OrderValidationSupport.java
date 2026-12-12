package net.bigtai.l1.order.order;

import java.io.IOException;
import java.math.BigInteger;
import java.util.List;

import com.google.common.math.LongMath;

import net.bigtai.core.Block;
import net.bigtai.core.Coin;
import net.bigtai.core.OrderCancelInfo;
import net.bigtai.core.OrderLimits;
import net.bigtai.core.OrderMath;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.OrderRecord;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Side;
import net.bigtai.core.Token;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException.InvalidOrderException;
import net.bigtai.exception.VerificationException.InvalidTransactionDataException;
import net.bigtai.exception.VerificationException.MalformedTransactionDataException;
import net.bigtai.exception.VerificationException.MissingTransactionDataException;
import net.bigtai.exception.VerificationException.TransactionOutputsDisallowedException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.SolidityState;
import net.bigtai.store.BlockStoreInterface;

/**
 * L1-order order-open/order-cancel validation. This used to live in the shared
 * {@code ServiceBaseCheck}; the order handlers own it now.
 */
public final class OrderValidationSupport {

    private final NetworkParameters networkParameters;
    private final BlockStoreInterface store;

    public OrderValidationSupport(NetworkParameters networkParameters, BlockStoreInterface store) {
        this.networkParameters = networkParameters;
        this.store = store;
    }

    public SolidityState checkFullOrderOpen(Block block, long height, boolean throwExceptions)
            throws BlockStoreException {
        List<Transaction> transactions = block.getTransactions();
        if (enforceSingleton(height) && transactions.size() != 1) {
            if (throwExceptions) throw new InvalidTransactionDataException(
                    "an ORDER_OPEN block must contain exactly one transaction");
            return SolidityState.getFailState();
        }
        if (transactions.get(0).getData() == null) {
            if (throwExceptions) throw new MissingTransactionDataException();
            return SolidityState.getFailState();
        }
        OrderOpenInfo orderInfo;
        try {
            orderInfo = new OrderOpenInfo().parse(transactions.get(0).getData());
        } catch (IOException e) {
            if (throwExceptions) throw new MalformedTransactionDataException();
            return SolidityState.getFailState();
        }
        if (!"OrderOpen".equals(transactions.get(0).getDataClassName())) {
            if (throwExceptions) throw new MalformedTransactionDataException();
            return SolidityState.getFailState();
        }
        if (orderInfo.getTargetTokenid() == null) {
            if (throwExceptions) throw new InvalidTransactionDataException("Invalid target tokenid");
            return SolidityState.getFailState();
        }
        if (!isValidAmount(orderInfo.getTargetValue())) {
            if (throwExceptions) throw new InvalidTransactionDataException("Invalid target value");
            return SolidityState.getFailState();
        }
        Coin burnedCoins = orderInfo.getVersion() > 1
                ? countBurnedToken(block, orderInfo.getOfferTokenid())
                : countBurnedToken(block);
        if (burnedCoins == null || burnedCoins.getValue().signum() <= 0) {
            return SolidityState.getFailState();
        }
        // The escrow is a Coin (BigInteger). An oversized one is rejected by
        // the exact equality below, never by a silent long truncation.
        if (orderInfo.getVersion() == 1) {
            // Legacy payloads carry no offer amount. The wallet attached the
            // native fee to a BIG burn, so the escrow is the burn minus that
            // fee; non-BIG burns have no attached native fee. Use the same
            // split at validation and connection, or a v1 BIG order can never
            // satisfy both checks.
            orderInfo.setOfferValue(legacyVersionOneEscrow(burnedCoins,
                    networkParameters.getDefaultFee()));
            orderInfo.setOfferTokenid(burnedCoins.getTokenHex());
        }
        // Independently of the fee subtraction and any rounding: a zero (or
        // out-of-range) offer is not a valid order.
        if (!isValidAmount(orderInfo.getOfferValue())) {
            if (throwExceptions) throw new InvalidOrderException("Invalid offer value: " + orderInfo.getOfferValue());
            return SolidityState.getFailState();
        }
        if (burnedCoins.isBIG()) {
            if (!burnedCoins.subtract(new Coin(networkParameters.getDefaultFee(),
                    NetworkParameters.BIGT_AI_TOKENID))
                    .equals(new Coin(orderInfo.getOfferValue(), Utils.HEX.decode(orderInfo.getOfferTokenid())))) {
                if (throwExceptions)
                    throw new InvalidOrderException("The Transaction data burnedCoins is not same as OfferValue .");
                return SolidityState.getFailState();
            }
        } else if (!burnedCoins
                .equals(new Coin(orderInfo.getOfferValue(), Utils.HEX.decode(orderInfo.getOfferTokenid())))) {
            if (throwExceptions)
                throw new InvalidOrderException("The Transaction data burnedCoins is not same as OfferValue .");
            return SolidityState.getFailState();
        }
        if (checkOrderBaseToken(orderInfo, burnedCoins)) {
            if (throwExceptions)
                throw new InvalidOrderException(
                        "Invalid exchange combination. Ensure order base token is sold or bought.");
            return SolidityState.getFailState();
        }
        if (orderInfo.getVersion() > 1 && !OrderLimits.isValid(orderInfo.getPrice())) {
            if (throwExceptions) throw new InvalidOrderException("The given order's price is not integer.");
            return SolidityState.getFailState();
        }
        if (orderInfo.getVersion() > 1 && !coversLimitPrice(orderInfo)) {
            if (throwExceptions)
                throw new InvalidOrderException(orderInfo.buy()
                        ? "The order's base amount does not cover its quantity at the stated limit price"
                        : "The order's declared base exceeds the proceeds at the stated limit price");
            return SolidityState.getFailState();
        }
        if (orderInfo.getValidToTime() > Math.addExact(orderInfo.getValidFromTime(),
                NetworkParameters.ORDER_TIMEOUT_MAX)) {
            if (throwExceptions) throw new InvalidOrderException("The given order's timeout is too long.");
            return SolidityState.getFailState();
        }
        if (!PQKey.fromPublicOnly(orderInfo.getBeneficiaryPubKey()).toAddress(networkParameters).toBase58()
                .equals(orderInfo.getBeneficiaryAddress())) {
            if (throwExceptions) throw new InvalidOrderException("The address does not match with the given pubkey.");
            return SolidityState.getFailState();
        }
        return SolidityState.getSuccessState();
    }

    /**
     * The base side of the order at the stated limit, using the settlement
     * rounding (truncation).
     *
     * <p>A BUY escrows base, so {@code offerValue} must cover
     * {@code floor(price * targetValue / scale)}; otherwise a partial fill
     * drives the escrow below zero.</p>
     *
     * <p>A SELL escrows tokens and its {@code targetValue} is the expected base,
     * not funds. The limit price is the executable guarantee, so the declared
     * expectation may not exceed what that limit can yield: a seller asking for
     * more base than {@code floor(price * offerValue / scale)} has stated a
     * price it is not willing to trade at. Below that bound the target is
     * informational.</p>
     */
    boolean coversLimitPrice(OrderOpenInfo info) throws BlockStoreException {
        String tradedTokenid = info.buy() ? info.getTargetTokenid() : info.getOfferTokenid();
        Token traded = net.bigtai.l1.order.token.CanonicalToken.of(store, tradedTokenid);
        if (traded == null) {
            return false;
        }
        int decimals = traded.getDecimals();
        Integer shift = networkParameters.getOrderPriceShift(info.getOrderBaseToken());
        int scale = decimals + (shift == null ? 0 : shift);
        if (info.buy()) {
            return coversLimitPrice(info.getOfferValue(), info.getTargetValue(), info.getPrice(), scale);
        }
        return sellTargetWithinLimit(info.getTargetValue(), info.getOfferValue(), info.getPrice(), scale);
    }

    /** Pure rule shared with tests: buy escrow >= floor(price * quantity / 10^scale). */
    public static boolean coversLimitPrice(BigInteger base, BigInteger quantity, BigInteger price, int scale) {
        if (base == null || quantity == null || price == null) {
            return false;
        }
        return base.compareTo(OrderMath.matchedValue(price, quantity, scale)) >= 0;
    }

    /**
     * Pure rule shared with tests: a sell target must not exceed the base the
     * stated limit can yield. Below it the target is informational.
     */
    public static boolean sellTargetWithinLimit(BigInteger target, BigInteger quantity, BigInteger price, int scale) {
        if (target == null || quantity == null || price == null) {
            return false;
        }
        return target.compareTo(OrderMath.matchedValue(price, quantity, scale)) <= 0;
    }

    public SolidityState checkFormalOrderOpen(Block block, boolean throwExceptions) {
        return checkFormalOrderOpen(block, -1L, throwExceptions);
    }

    public SolidityState checkFormalOrderOpen(Block block, long chainlength, boolean throwExceptions) {
        List<Transaction> transactions = block.getTransactions();
        if (enforceSingleton(chainlength) && transactions.size() != 1) {
            if (throwExceptions) throw new InvalidTransactionDataException(
                    "an ORDER_OPEN block must contain exactly one transaction");
            return SolidityState.getFailState();
        }
        if (transactions.get(0).getData() == null) {
            if (throwExceptions) throw new MissingTransactionDataException();
            return SolidityState.getFailState();
        }
        OrderOpenInfo orderInfo;
        try {
            orderInfo = new OrderOpenInfo().parse(transactions.get(0).getData());
        } catch (IOException e) {
            if (throwExceptions) throw new MalformedTransactionDataException();
            return SolidityState.getFailState();
        }
        if (!"OrderOpen".equals(transactions.get(0).getDataClassName())) {
            if (throwExceptions) throw new MalformedTransactionDataException();
            return SolidityState.getFailState();
        }
        if (orderInfo.getTargetTokenid() == null) {
            if (throwExceptions) throw new InvalidTransactionDataException("Invalid target tokenid");
            return SolidityState.getFailState();
        }
        if (!isValidAmount(orderInfo.getTargetValue())) {
            if (throwExceptions)
                throw new InvalidTransactionDataException("Invalid target value: " + orderInfo.getTargetValue());
            return SolidityState.getFailState();
        }
        if (orderInfo.getVersion() > 1 && !isValidAmount(orderInfo.getOfferValue())) {
            if (throwExceptions)
                throw new InvalidTransactionDataException("Invalid offer value: " + orderInfo.getOfferValue());
            return SolidityState.getFailState();
        }
        if (orderInfo.getValidToTime() > Math.addExact(orderInfo.getValidFromTime(),
                NetworkParameters.ORDER_TIMEOUT_MAX)) {
            if (throwExceptions) throw new InvalidOrderException("The given order's timeout is too long.");
            return SolidityState.getFailState();
        }
        if (!PQKey.fromPublicOnly(orderInfo.getBeneficiaryPubKey()).toAddress(networkParameters).toBase58()
                .equals(orderInfo.getBeneficiaryAddress())) {
            if (throwExceptions) throw new InvalidOrderException("The address does not match with the given pubkey.");
            return SolidityState.getFailState();
        }
        return SolidityState.getSuccessState();
    }

    public SolidityState checkFullOrderCancel(Block block, long height, boolean throwExceptions)
            throws BlockStoreException {
        if (enforceSingleton(height) && block.getTransactions().size() != 1) {
            if (throwExceptions) throw new InvalidTransactionDataException(
                    "an ORDER_CANCEL block must contain exactly one transaction");
            return SolidityState.getFailState();
        }
        if (!block.getTransactions().get(0).getOutputs().isEmpty()) {
            if (throwExceptions) throw new TransactionOutputsDisallowedException();
            return SolidityState.getFailState();
        }
        Transaction tx = block.getTransactions().get(0);
        if (tx.getData() == null) {
            if (throwExceptions) throw new MissingTransactionDataException();
            return SolidityState.getFailState();
        }
        OrderCancelInfo info;
        try {
            info = new OrderCancelInfo().parse(tx.getData());
        } catch (IOException e) {
            if (throwExceptions) throw new MalformedTransactionDataException();
            return SolidityState.getFailState();
        }
        if (info.getBlockHash() == null) {
            if (throwExceptions) throw new InvalidTransactionDataException("Invalid target txhash");
            return SolidityState.getFailState();
        }
        OrderRecord order = store.getOrder(info.getBlockHash(), Sha256Hash.ZERO_HASH);
        if (order == null) {
            return SolidityState.from(info.getBlockHash(), true);
        }
        // Signature/authorization is decided by the shared matcher+pre-confirm
        // verdict, which knows the activation height. Full validation therefore
        // never depends on the uncommitted dataSignature.
        return SolidityState.getSuccessState();
    }

    /**
     * The single ORDER cancellation authorization verdict. Below activation it
     * verifies the historical tx-hash signature; above activation it verifies
     * the committed payload. A missing target order is retryable in both.
     */
    public boolean checkOrderCancelAuthorized(Block block, boolean hardened) throws BlockStoreException {
        return net.bigtai.server.service.base.OrderCancelAuthorization.isAuthorized(block, store, hardened);
    }

    public SolidityState checkFormalOrderCancel(Block block, boolean throwExceptions) {
        return checkFormalOrderCancel(block, -1L, throwExceptions);
    }

    public SolidityState checkFormalOrderCancel(Block block, long chainlength, boolean throwExceptions) {
        if (enforceSingleton(chainlength) && block.getTransactions().size() != 1) {
            if (throwExceptions) throw new InvalidTransactionDataException(
                    "an ORDER_CANCEL block must contain exactly one transaction");
            return SolidityState.getFailState();
        }
        if (!block.getTransactions().get(0).getOutputs().isEmpty()) {
            if (throwExceptions) throw new TransactionOutputsDisallowedException();
            return SolidityState.getFailState();
        }
        Transaction tx = block.getTransactions().get(0);
        if (tx.getData() == null) {
            if (throwExceptions) throw new MissingTransactionDataException();
            return SolidityState.getFailState();
        }
        OrderCancelInfo info;
        try {
            info = new OrderCancelInfo().parse(tx.getData());
        } catch (IOException e) {
            if (throwExceptions) throw new MalformedTransactionDataException();
            return SolidityState.getFailState();
        }
        if (info.getBlockHash() == null) {
            if (throwExceptions) throw new InvalidTransactionDataException("Invalid target txhash");
            return SolidityState.getFailState();
        }
        return SolidityState.getSuccessState();
    }

    private boolean enforceSingleton(long chainlength) {
        // D3/F7: hardening binds from block 0 on ORDER. The height test is the
        // defensive "unknown chainlength" case only; no activation height is
        // consulted any more.
        return chainlength >= 0 && networkParameters != null;
    }

    private boolean checkOrderBaseToken(OrderOpenInfo orderInfo, Coin burnedCoins) {
        return burnedCoins.getTokenHex().equals(orderInfo.getOrderBaseToken())
                && orderInfo.getTargetTokenid().equals(orderInfo.getOrderBaseToken())
                || !burnedCoins.getTokenHex().equals(orderInfo.getOrderBaseToken())
                        && !orderInfo.getTargetTokenid().equals(orderInfo.getOrderBaseToken());
    }

    public Coin countBurnedToken(Block block) throws BlockStoreException {
        Coin burnedCoins = null;
        for (Transaction tx : block.getTransactions()) {
            for (TransactionInput in : tx.getInputs()) {
                UTXO prevOut = store.getTransactionOutput(in.getOutpoint().getBlockHash(), in.getOutpoint().getTxHash(),
                        in.getOutpoint().getIndex());
                if (prevOut == null) {
                    throw new IllegalStateException("block spends a non-existent output " + in.getOutpoint());
                }
                if (burnedCoins == null) {
                    burnedCoins = Coin.valueOf(0, Utils.HEX.encode(prevOut.getValue().getTokenid()));
                }
                try {
                    burnedCoins = burnedCoins.add(prevOut.getValue());
                } catch (IllegalArgumentException e) {
                    throw new net.bigtai.exception.VerificationException.InvalidOrderException(e.getMessage());
                }
            }
            for (TransactionOutput out : tx.getOutputs()) {
                if (burnedCoins == null) {
                    burnedCoins = Coin.valueOf(0, Utils.HEX.encode(out.getValue().getTokenid()));
                }
                try {
                    burnedCoins = burnedCoins.subtract(out.getValue());
                } catch (IllegalArgumentException e) {
                    throw new net.bigtai.exception.VerificationException.InvalidOrderException(e.getMessage());
                }
            }
        }
        return burnedCoins;
    }

    public Coin countBurnedToken(Block block, String tokenid) throws BlockStoreException {
        Coin burnedCoins = null;
        for (Transaction tx : block.getTransactions()) {
            for (TransactionInput in : tx.getInputs()) {
                UTXO prevOut = store.getTransactionOutput(in.getOutpoint().getBlockHash(), in.getOutpoint().getTxHash(),
                        in.getOutpoint().getIndex());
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
                        throw new net.bigtai.exception.VerificationException.InvalidOrderException(e.getMessage());
                    }
                }
            }
            for (TransactionOutput out : tx.getOutputs()) {
                if (burnedCoins != null && Utils.HEX.encode(out.getValue().getTokenid()).equals(tokenid)) {
                    try {
                        burnedCoins = burnedCoins.subtract(out.getValue());
                    } catch (IllegalArgumentException e) {
                        throw new net.bigtai.exception.VerificationException.InvalidOrderException(e.getMessage());
                    }
                }
            }
        }
        return burnedCoins;
    }
    public void connectOrder(Block block) throws BlockStoreException {
        try {
            OrderOpenInfo reqInfo = new OrderOpenInfo().parse(block.getTransactions().get(0).getData());
            if (reqInfo.getVersion() == 1) {
                Coin burned = countBurnedToken(block);
                reqInfo.setOfferValue(legacyVersionOneEscrow(burned,
                        networkParameters.getDefaultFee()));
                reqInfo.setOfferTokenid(burned.getTokenHex());
            }
            boolean buy = reqInfo.buy();
            Side side = buy ? Side.BUY : Side.SELL;
            Token traded = net.bigtai.l1.order.token.CanonicalToken.of(store,
                    buy ? reqInfo.getTargetTokenid() : reqInfo.getOfferTokenid());
            if (traded == null) {
                throw new BlockStoreException("order token is unknown for " + block.getHash());
            }
            int decimals = traded.getDecimals();
            OrderRecord record = new OrderRecord(block.getHash(), Sha256Hash.ZERO_HASH, reqInfo.getOfferValue(),
                    reqInfo.getOfferTokenid(), false, false, null, reqInfo.getTargetValue(), reqInfo.getTargetTokenid(),
                    reqInfo.getBeneficiaryPubKey(), reqInfo.getValidToTime(), reqInfo.getValidFromTime(), side.name(),
                    reqInfo.getBeneficiaryAddress(), reqInfo.getOrderBaseToken(), reqInfo.getPrice(), decimals);
            versionPrice(record, reqInfo);
            List<OrderRecord> orders = new java.util.ArrayList<>();
            orders.add(record);
            store.insertOrder(orders);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

    /**
     * The version-1 payload has no offer field, so its escrow is derived from
     * the verified burn. A BIG wallet burn includes the attached native fee;
     * that fee is not escrow. Used identically by validation and connection so
     * both compute the same historical amount.
     */
    static BigInteger legacyVersionOneEscrow(Coin burned, long fee) {
        if (burned == null) {
            return BigInteger.ZERO;
        }
        if (!burned.isBIG()) {
            return burned.getValue();
        }
        return burned.getValue().subtract(java.math.BigInteger.valueOf(fee))
                .max(BigInteger.ZERO);
    }

    /** A valid order amount or price: the shared 1 .. 2^256-1 ORDER bound. */
    public static boolean isValidAmount(BigInteger value) {
        return OrderLimits.isValid(value);
    }

    /** Legacy version-1 orders carry no price in the payload; derive it. */
    void versionPrice(OrderRecord record, OrderOpenInfo reqInfo) {
        if (reqInfo.getVersion() != 1) {
            return;
        }
        boolean buy = record.getOfferTokenid().equals(NetworkParameters.BIGT_AI_TOKENID_STRING);
        if (buy) {
            record.setPrice(calc(record.getOfferValue(), record.getTokenDecimals(), record.getTargetValue()));
        } else {
            record.setPrice(calc(record.getTargetValue(), record.getTokenDecimals(), record.getOfferValue()));
        }
    }

    /**
     * Derive the price for a legacy payload, entirely in BigInteger (the scale
     * is a power of ten that a token may make larger than long arithmetic can
     * hold). The existing truncating division is preserved.
     */
    private BigInteger calc(BigInteger m, int decimals, BigInteger d) {
        BigInteger price = m.multiply(BigInteger.TEN.pow(decimals)).divide(d);
        if (!OrderLimits.isValid(price)) {
            throw new InvalidOrderException("Derived price is outside 1 .. 2^256-1: " + price);
        }
        return price;
    }

    public void connectCancelOrder(Block block) throws BlockStoreException {
        try {
            OrderCancelInfo info = new OrderCancelInfo().parse(block.getTransactions().get(0).getData());
            net.bigtai.core.OrderCancel record = new net.bigtai.core.OrderCancel(info.getBlockHash());
            record.setBlockHash(block.getHash());
            store.insertCancelOrder(record);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
    }

}
