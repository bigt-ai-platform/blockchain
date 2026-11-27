package net.bigtai.l1.prediction.handler;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.ContractEventCancelInfo;
import net.bigtai.core.ContractEventInfo;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Token;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.exception.BlockStoreException;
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
    public boolean checkPreConfirm(SolidityContext ctx) throws BlockStoreException {
        if (ctx.store() == null || ctx.base() == null || ctx.block() == null) {
            return true;
        }
        NetworkParameters params = ctx.base().getNetworkParameters();
        if (params == null || !params.isHardeningActive(ctx.chainlength())) {
            return true;
        }
        Block block = ctx.block();
        if (block.getTransactions().isEmpty()) {
            return true;
        }
        ContractEventCancelInfo cancel;
        try {
            cancel = new ContractEventCancelInfo().parseChecked(block.getTransactions().get(0).getData());
        } catch (RuntimeException malformed) {
            return true; // malformed payload is checkFull's business
        }
        Sha256Hash targetHash = cancel.getBlockHash();
        if (targetHash == null) {
            return true;
        }
        Block target = ctx.store().get(targetHash);
        if (target == null || target.getBlockType() != BlockType.BLOCKTYPE_CONTRACT_EVENT
                || target.getTransactions().isEmpty()) {
            // Without a readable target event there is nothing this cancel could
            // suppress; the missing dependency is handled elsewhere.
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
        List<Token> tokens = ctx.store().getTokenID(contractid);
        if (tokens == null || tokens.isEmpty()) {
            return true;
        }
        String classname = new Utils().findContractValue(tokens.get(0).getTokenKeyValues(), "classname");
        if (!PredictionContractExecutor.CLASSNAME.equals(classname)) {
            return true;
        }
        String owner = info.getBeneficiaryAddress();
        if (owner == null || owner.isEmpty()) {
            log.warn("prediction cancel rejected: target event {} has no owner to authorize it", targetHash);
            return false;
        }
        // A cancellation is the wallet's inputless data-signature form:
        // `Wallet.contractEventCancel` signs the transaction hash and stores
        // the SignatureBundle in dataSignature (its fee is a separate
        // transaction). Verify that exact format against the key that provably
        // authorized the target event's own spend; naming the owner in the
        // cancellation payload is not proof.
        PQKey ownerKey = PredictionContractExecutor.verifiedBeneficiaryKey(target, owner, ctx.store(), params);
        if (ownerKey == null) {
            log.warn("prediction cancel rejected: target event {} has no verified owner key", targetHash);
            return false;
        }
        Transaction cancelTx = block.getTransactions().get(0);
        byte[] signature = cancelTx.getDataSignature();
        if (signature == null || !PQScriptUtils.verifyPQ(ownerKey.getPubKey(), signature, cancelTx.getHash())) {
            log.warn("prediction cancel rejected: target owner did not sign cancellation {}", block.getHash());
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
    public void connect(SolidityContext ctx) throws BlockStoreException {
        ContractConnectHelper.connectContractEventCancel(ctx.block(), ctx.store());
    }
}
