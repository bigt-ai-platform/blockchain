package net.bigtangle.l1.contract.validation;

import java.io.IOException;
import java.util.List;

import net.bigtangle.core.Block;
import net.bigtangle.core.Coin;
import net.bigtangle.core.ContractEventInfo;
import net.bigtangle.core.EVMTransactionInfo;
import net.bigtangle.core.Token;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.TransactionInput;
import net.bigtangle.core.TransactionOutput;
import net.bigtangle.core.UTXO;
import net.bigtangle.core.Utils;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.exception.VerificationException;
import net.bigtangle.exception.VerificationException.InvalidTransactionDataException;
import net.bigtangle.exception.VerificationException.MalformedTransactionDataException;
import net.bigtangle.exception.VerificationException.MissingTransactionDataException;
import net.bigtangle.server.data.SolidityState;
import net.bigtangle.store.BlockStoreInterface;

/** L1 contract-event and EVM transaction validation, owned by l1-order. */
public final class ContractValidationSupport {

    private ContractValidationSupport() {
    }

    public static SolidityState checkFullContractEvent(Block block, BlockStoreInterface store,
            boolean throwExceptions) throws BlockStoreException {
        return checkFormalContractEvent(block, store, throwExceptions);
    }

    public static SolidityState checkFormalContractEvent(Block block, BlockStoreInterface store,
            boolean throwExceptions) throws BlockStoreException {
        List<Transaction> transactions = block.getTransactions();
        if (transactions.get(0).getData() == null) {
            if (throwExceptions) throw new MissingTransactionDataException();
            return SolidityState.getFailState();
        }
        ContractEventInfo contractEventInfo;
        try {
            contractEventInfo = new ContractEventInfo().parse(transactions.get(0).getData());
        } catch (IOException e) {
            if (throwExceptions) throw new MalformedTransactionDataException();
            return SolidityState.getFailState();
        }
        if (!"ContractEventInfo".equals(transactions.get(0).getDataClassName())) {
            if (throwExceptions) throw new MalformedTransactionDataException();
            return SolidityState.getFailState();
        }
        if (contractEventInfo.getContractTokenid() == null) {
            if (throwExceptions) throw new InvalidTransactionDataException("Invalid contract tokenid");
            return SolidityState.getFailState();
        }
        new Utils().checkContractBase(contractEventInfo,
                store.getTokenID(contractEventInfo.getContractTokenid()).get(0));
        return SolidityState.getSuccessState();
    }

    public static SolidityState checkFullEVMTransaction(Block block, BlockStoreInterface store,
            boolean throwExceptions) throws BlockStoreException {
        List<Transaction> transactions = block.getTransactions();
        if (transactions.get(0).getData() == null) {
            if (throwExceptions) throw new MissingTransactionDataException();
            return SolidityState.getFailState();
        }
        EVMTransactionInfo info;
        try {
            info = new EVMTransactionInfo().parse(transactions.get(0).getData());
        } catch (IOException e) {
            if (throwExceptions) throw new MalformedTransactionDataException();
            return SolidityState.getFailState();
        }
        if (!"EVMTransactionInfo".equals(transactions.get(0).getDataClassName())) {
            if (throwExceptions) throw new MalformedTransactionDataException();
            return SolidityState.getFailState();
        }
        if (info.getContractTokenid() == null || info.getFromAddress() == null) {
            if (throwExceptions) throw new InvalidTransactionDataException("Invalid EVM contract tokenid or sender");
            return SolidityState.getFailState();
        }
        Token contract = store.getTokenID(info.getContractTokenid()).get(0);
        String classname = new Utils().findContractValue(contract.getTokenKeyValues(), "classname");
        if (!"net.bigtangle.l1.evm.EVMContract".equals(classname)) {
            if (throwExceptions) throw new VerificationException("Not an EVM contract");
            return SolidityState.getFailState();
        }
        if (info.getValue() == null || info.getGasPrice() == null) {
            if (throwExceptions) throw new InvalidTransactionDataException("EVM value and gasPrice are required");
            return SolidityState.getFailState();
        }
        if (info.getGasLimit() <= 0) {
            if (throwExceptions) throw new InvalidTransactionDataException("Invalid EVM gas limit");
            return SolidityState.getFailState();
        }
        if (info.getValue().signum() < 0) {
            if (throwExceptions) throw new InvalidTransactionDataException("Invalid EVM value");
            return SolidityState.getFailState();
        }
        String tokenid = info.getTokenid() != null ? info.getTokenid() : contract.getTokenid();
        Coin burned = countBurnedToken(block, store, tokenid);
        if (burned == null || !burned.getValue().equals(info.getValue())) {
            if (throwExceptions)
                throw new InvalidTransactionDataException("EVM deposit value does not match burned UTXOs");
            return SolidityState.getFailState();
        }
        if (info.isCall() && info.getTo() != null) {
            String to = info.getTo().startsWith("0x") || info.getTo().startsWith("0X") ? info.getTo().substring(2)
                    : info.getTo();
            if (to.length() != 40 || !to.matches("[0-9a-fA-F]+")) {
                if (throwExceptions) throw new InvalidTransactionDataException("Invalid EVM recipient address");
                return SolidityState.getFailState();
            }
        }
        return SolidityState.getSuccessState();
    }

    private static Coin countBurnedToken(Block block, BlockStoreInterface store, String tokenid)
            throws BlockStoreException {
        Coin burnedCoins = null;
        for (Transaction tx : block.getTransactions()) {
            for (TransactionInput in : tx.getInputs()) {
                UTXO prevOut = store.getTransactionOutput(in.getOutpoint().getBlockHash(),
                        in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
                if (prevOut == null) {
                    throw new IllegalStateException("EVM block spends a non-existent output " + in.getOutpoint());
                }
                if (Utils.HEX.encode(prevOut.getValue().getTokenid()).equals(tokenid)) {
                    if (burnedCoins == null) {
                        burnedCoins = Coin.valueOf(0, Utils.HEX.encode(prevOut.getValue().getTokenid()));
                    }
                    try {
                    burnedCoins = burnedCoins.add(prevOut.getValue());
                } catch (IllegalArgumentException e) {
                    throw new net.bigtangle.exception.VerificationException.InvalidOrderException(e.getMessage());
                }
                }
            }
            for (TransactionOutput out : tx.getOutputs()) {
                if (burnedCoins != null && Utils.HEX.encode(out.getValue().getTokenid()).equals(tokenid)) {
                    try {
                    try {
                        burnedCoins = burnedCoins.subtract(out.getValue());
                    } catch (IllegalArgumentException e) {
                        throw new net.bigtangle.exception.VerificationException.InvalidOrderException(e.getMessage());
                    }
                } catch (IllegalArgumentException e) {
                    throw new net.bigtangle.exception.VerificationException.InvalidOrderException(e.getMessage());
                }
                }
            }
        }
        return burnedCoins;
    }
}
