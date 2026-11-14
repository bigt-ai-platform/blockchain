package net.bigtangle.l1.order.order;

import java.io.IOException;

import net.bigtangle.core.OrderCancelInfo;
import net.bigtangle.core.OrderOpenInfo;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Transaction;
import net.bigtangle.exception.VerificationException;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.service.TransactionDataValidator;

/** Mempool payload validation for order-open and order-cancel transactions. */
public class OrderTransactionValidator implements TransactionDataValidator {

    private final NetworkParameters networkParameters;

    public OrderTransactionValidator(NetworkParameters networkParameters) {
        this.networkParameters = networkParameters;
    }

    @Override
    public boolean supports(String dataClassName) {
        return "OrderOpen".equals(dataClassName) || "OrderCancelInfo".equals(dataClassName);
    }

    @Override
    public void validate(Transaction tx) throws VerificationException {
        if ("OrderOpen".equals(tx.getDataClassName())) {
            verifyOrderOpenData(tx);
        } else {
            verifyOrderCancelData(tx);
        }
    }

    private void verifyOrderOpenData(Transaction tx) {
        try {
            OrderOpenInfo info = new OrderOpenInfo().parse(tx.getData());
            if (info.getTargetTokenid() == null) {
                throw new VerificationException.InvalidTransactionDataException("Invalid target tokenid");
            }
            if (info.getTargetValue() < 1 || info.getTargetValue() > Long.MAX_VALUE) {
                throw new VerificationException.InvalidTransactionDataException("Invalid target value");
            }
            long from = info.getValidFromTime() == null ? 0 : info.getValidFromTime();
            long to = info.getValidToTime() == null ? 0 : info.getValidToTime();
            if (to > Math.addExact(from, NetworkParameters.ORDER_TIMEOUT_MAX)) {
                throw new VerificationException.InvalidTransactionException(
                        "Order timeout exceeds maximum of " + NetworkParameters.ORDER_TIMEOUT_MAX
                                + " seconds (validFrom=" + from + ", validTo=" + to + ")");
            }
            if (!PQKey.fromPublicOnly(info.getBeneficiaryPubKey()).toAddress(networkParameters).toBase58()
                    .equals(info.getBeneficiaryAddress())) {
                throw new VerificationException.InvalidOrderException(
                        "The address does not match with the given pubkey.");
            }
        } catch (VerificationException e) {
            throw e;
        } catch (Exception e) {
            throw new VerificationException("Mempool: malformed order transaction data: " + e.getMessage());
        }
    }

    private void verifyOrderCancelData(Transaction tx) {
        if (!tx.getOutputs().isEmpty()) {
            throw new VerificationException.TransactionOutputsDisallowedException();
        }
        OrderCancelInfo info;
        try {
            info = new OrderCancelInfo().parse(tx.getData());
        } catch (IOException e) {
            throw new VerificationException.MalformedTransactionDataException();
        }
        if (info.getBlockHash() == null) {
            throw new VerificationException.InvalidTransactionDataException("Invalid target txhash");
        }
    }
}
