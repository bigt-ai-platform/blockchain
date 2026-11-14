package net.bigtangle.l1.contract.validation;

import java.io.IOException;

import net.bigtangle.core.ContractEventInfo;
import net.bigtangle.core.EVMTransactionInfo;
import net.bigtangle.core.Transaction;
import net.bigtangle.exception.VerificationException;
import net.bigtangle.server.service.TransactionDataValidator;

/** Mempool store-free validation for contract-event and EVM transactions. */
public class ContractTransactionValidator implements TransactionDataValidator {

    @Override
    public boolean supports(String dataClassName) {
        return "ContractEventInfo".equals(dataClassName) || "EVMTransactionInfo".equals(dataClassName);
    }

    @Override
    public void validate(Transaction tx) throws VerificationException {
        if ("ContractEventInfo".equals(tx.getDataClassName())) {
            verifyContractEventData(tx);
        } else {
            verifyEVMData(tx);
        }
    }

    private void verifyContractEventData(Transaction tx) {
        ContractEventInfo info;
        try {
            info = new ContractEventInfo().parse(tx.getData());
        } catch (IOException e) {
            throw new VerificationException.MalformedTransactionDataException();
        }
        if (info.getContractTokenid() == null) {
            throw new VerificationException.InvalidTransactionDataException("Invalid contract tokenid");
        }
    }

    private void verifyEVMData(Transaction tx) {
        EVMTransactionInfo info;
        try {
            info = new EVMTransactionInfo().parse(tx.getData());
        } catch (IOException e) {
            throw new VerificationException.MalformedTransactionDataException();
        }
        if (info.getContractTokenid() == null || info.getFromAddress() == null) {
            throw new VerificationException.InvalidTransactionDataException(
                    "Invalid EVM contract tokenid or sender");
        }
        if (info.getValue() == null || info.getGasPrice() == null) {
            throw new VerificationException.InvalidTransactionDataException("EVM value and gasPrice are required");
        }
        if (info.getGasLimit() <= 0) {
            throw new VerificationException.InvalidTransactionDataException("Invalid EVM gas limit");
        }
        if (info.getValue().signum() < 0) {
            throw new VerificationException.InvalidTransactionDataException("Invalid EVM value");
        }
    }
}
