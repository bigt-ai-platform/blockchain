package net.bigtai.l1.prediction.handler;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.ContractEventCancelInfo;
import net.bigtai.core.ContractEventInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.VerificationException;
import net.bigtai.exception.VerificationException.InvalidTransactionDataException;
import net.bigtai.exception.VerificationException.MalformedTransactionDataException;
import net.bigtai.exception.VerificationException.MissingTransactionDataException;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.l1.contract.handler.ContractConnectHelper;
import net.bigtai.l1.prediction.contract.PredictionContractExecutor;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;

/**
 * Solidity/connect/confirm wiring for {@code BLOCKTYPE_CONTRACTEVENT_CANCEL}
 * on the prediction chain (voids a pending event before it is collected).
 *
 * <p>A cancellation suppresses the target event by hash in
 * {@link PredictionContractExecutor#collect}, so it must be authorized by the
 * same key that owns that event. The wallet produces the inputless
 * data-signature form ({@code Wallet.contractEventCancel} signs the
 * transaction hash and stores the bundle in {@code dataSignature}; the fee is
 * a separate transaction), so this check verifies exactly that format against
 * the key that provably authorized the target event.</p>
 */
public class PredictionContractEventCancelHandler implements BlockTypeHandler {

    private static final Logger log = LoggerFactory.getLogger(PredictionContractEventCancelHandler.class);

    @Override
    public SolidityState checkFormal(SolidityContext ctx) throws BlockStoreException {
        return validateFormal(ctx);
    }

    @Override
    public SolidityState checkFull(SolidityContext ctx) throws BlockStoreException {
        SolidityState formal = validateFormal(ctx);
        if (formal.notSuccessState()) {
            return formal;
        }
        // M-F: the cancel's verdict depends on its target event (owner
        // authorization), so the target is a solidity dependency, exactly like
        // an ORDER cancel's target order. Without it a node that has the target
        // vetoed an unauthorized cancel while a node that lacked it confirmed
        // it and spent its inputs. A target that never arrives keeps the cancel
        // unsolid, so it is never referenced and cannot stall a beacon.
        if (ctx.store() != null) {
            Sha256Hash targetHash = parseCancel(ctx).getBlockHash();
            if (ctx.store().get(targetHash) == null) {
                return SolidityState.from(targetHash, true);
            }
        }
        return SolidityState.getSuccessState();
    }

    private SolidityState validateFormal(SolidityContext ctx) {
        Block block = ctx.block();
        if (block == null) {
            return reject(ctx, new InvalidTransactionDataException("missing cancellation block"));
        }
        List<Transaction> transactions = block.getTransactions();
        // D3/F7: the single-transaction rule binds from block 0 on ORDER. A
        // negative (unknown) reward chainlength keeps the defensive deferral.
        if (ctx.chainlength() >= 0 && (transactions == null || transactions.size() != 1)) {
            return reject(ctx, new InvalidTransactionDataException(
                    "a prediction cancellation block must contain exactly one transaction"));
        }
        if (transactions == null || transactions.isEmpty()) {
            return reject(ctx, new MissingTransactionDataException());
        }
        Transaction tx = transactions.get(0);
        if (!"ContractEventCancelInfo".equals(tx.getDataClassName())) {
            return reject(ctx, new MalformedTransactionDataException());
        }
        if (tx.getData() == null) {
            return reject(ctx, new MissingTransactionDataException());
        }
        try {
            ContractEventCancelInfo info = new ContractEventCancelInfo().parseChecked(tx.getData());
            if (info.getBlockHash() == null) {
                return reject(ctx, new InvalidTransactionDataException("Invalid target block hash"));
            }
        } catch (RuntimeException malformed) {
            return reject(ctx, new MalformedTransactionDataException());
        }
        return SolidityState.getSuccessState();
    }

    private static ContractEventCancelInfo parseCancel(SolidityContext ctx) {
        return new ContractEventCancelInfo().parseChecked(ctx.block().getTransactions().get(0).getData());
    }

    private static SolidityState reject(SolidityContext ctx, VerificationException reason) {
        if (ctx.throwExceptions()) {
            throw reason;
        }
        return SolidityState.getFailState();
    }

    @Override
    public boolean checkPreConfirm(SolidityContext ctx) throws BlockStoreException {
        if (ctx.store() == null || ctx.base() == null || ctx.block() == null) {
            return true;
        }
        NetworkParameters params = ctx.base().getNetworkParameters();
        // D3/F7: no activation height to consult. A null params or an unknown
        // (negative) chainlength still defers, exactly as the old
        // "not hardened" escape did; there is no legacy rule set any more.
        if (params == null || ctx.chainlength() < 0) {
            return true;
        }
        Block block = ctx.block();
        if (block.getTransactions() == null || block.getTransactions().isEmpty()) {
            return false;
        }
        if (block.getTransactions().size() != 1) {
            log.warn("prediction cancellation rejected: multiple transactions in one action block {}",
                    block.getHash());
            return false;
        }
        Transaction tx = block.getTransactions().get(0);
        if (!"ContractEventCancelInfo".equals(tx.getDataClassName())) {
            log.warn("prediction cancellation rejected: wrong payload class {} in block {}",
                    tx.getDataClassName(), block.getHash());
            return false;
        }
        ContractEventCancelInfo cancel;
        try {
            cancel = new ContractEventCancelInfo().parseChecked(tx.getData());
        } catch (RuntimeException malformed) {
            log.warn("prediction cancellation rejected: malformed payload in block {}", block.getHash());
            return false;
        }
        Sha256Hash targetHash = cancel.getBlockHash();
        if (targetHash == null) {
            return false;
        }
        Block target = ctx.store().get(targetHash);
        if (target == null) {
            // checkFull makes the target a solidity dependency, so this is a
            // transiently unreadable store, not an absent event. Deciding
            // "accept" here would spend the cancel's inputs on this node only.
            throw new net.bigtai.exception.VerificationException.MissingDependencyException(
                    "prediction cancellation target unavailable " + targetHash);
        }
        if (target.getBlockType() != BlockType.BLOCKTYPE_CONTRACT_EVENT
                || target.getTransactions().isEmpty()) {
            // Not an event: there is nothing this cancel could suppress.
            return true;
        }
        ContractEventInfo info;
        try {
            info = new ContractEventInfo().parseChecked(target.getTransactions().get(0).getData());
        } catch (Exception malformed) {
            return true;
        }
        String contractid = info.getContractTokenid();
        if (contractid == null || contractid.isEmpty()) {
            return true;
        }
        Token contract = net.bigtai.l1.order.token.CanonicalToken.of(ctx.store(), contractid);
        if (contract == null) {
            return true;
        }
        String classname = new Utils().findContractValue(contract.getTokenKeyValues(), "classname");
        if (!PredictionContractExecutor.CLASSNAME.equals(classname)) {
            return true;
        }
        String owner = info.getBeneficiaryAddress();
        if (owner == null || owner.isEmpty()) {
            log.warn("prediction cancel rejected: target event {} has no owner to authorize it", targetHash);
            return false;
        }
        // The owner authorization is committed in the cancellation payload
        // (and therefore in the transaction/block hash). dataSignature is
        // excluded from the tx hash, so it can never decide consensus.
        if (!PredictionContractExecutor.isCancellationAuthorized(block, target, owner, params)) {
            log.warn("prediction cancel rejected: target owner did not authorize cancellation {}", block.getHash());
            return false;
        }
        return true;
    }

    @Override
    public void confirm(SolidityContext ctx) throws BlockStoreException {
        ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(), ctx.confirmation(),
                ctx.store());
    }

    @Override
    public boolean connectStateRequired() {
        return true;
    }

    @Override
    public void connect(SolidityContext ctx) throws BlockStoreException {
        ContractConnectHelper.connectContractEventCancel(ctx.block(), ctx.store());
    }
}
