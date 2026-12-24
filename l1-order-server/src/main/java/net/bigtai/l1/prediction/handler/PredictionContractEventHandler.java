package net.bigtai.l1.prediction.handler;

import org.json.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Block;
import net.bigtai.core.ContractEventInfo;
import net.bigtai.core.Token;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.l1.contract.handler.ContractConnectHelper;
import net.bigtai.l1.contract.validation.ContractValidationSupport;
import net.bigtai.l1.prediction.contract.PredictionConfig;
import net.bigtai.l1.prediction.contract.PredictionContractExecutor;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;

/**
 * Solidity/connect/confirm wiring for {@code BLOCKTYPE_CONTRACT_EVENT} on the
 * L1-order chain (copy of the contract-chain handler, kept local so the
 * order/prediction node does not depend on l1-contract-server).
 *
 * <p>The pre-confirm veto is what protects prediction funds: confirmation
 * records the beacon's reference set and spends each block's inputs
 * independently of the contract executor, so filtering references inside the
 * engine is too late. Rejecting the event here — before
 * {@code confirmBlockTransactionSpentBatch} runs — keeps an unauthorized or
 * unsettleable event's collateral with its sender.</p>
 */
public class PredictionContractEventHandler implements BlockTypeHandler {

    private static final Logger log = LoggerFactory.getLogger(PredictionContractEventHandler.class);

    @Override
    public SolidityState checkFull(SolidityContext ctx) throws BlockStoreException {
        long boundary = ctx.chainlength();
        // D3/F7: the single-transaction rule binds from block 0 on ORDER, so
        // the activation-height conjunct is gone. A negative (unknown) reward
        // chainlength still defers this to hardened pre-confirm.
        if (boundary >= 0 && ctx.block().getTransactions().size() != 1) {
            if (ctx.throwExceptions()) {
                throw new net.bigtai.exception.VerificationException.InvalidTransactionDataException(
                        "a prediction event block must contain exactly one transaction");
            }
            return SolidityState.getFailState();
        }
        return ContractValidationSupport.checkFormalContractEvent(ctx.block(), ctx.store(), ctx.throwExceptions());
    }

    /**
     * Reject a prediction event that could not be settled at the confirming
     * chainlength: an unsupported market (policy-controlled collateral/outcome
     * tokens) or a value-moving event whose beneficiary did not authorize the
     * event transaction. Store failures propagate — a read error must never be
     * turned into a deterministic rejection.
     */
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
        if (block.getTransactions().isEmpty()) {
            return true;
        }
        if (block.getTransactions().size() != 1) {
            log.warn("prediction event rejected: multiple transactions in one action block {}",
                    block.getHash());
            return false;
        }
        ContractEventInfo info;
        try {
            info = new ContractEventInfo().parseChecked(block.getTransactions().get(0).getData());
        } catch (Exception e) {
            return true; // malformed payload is checkFull's business
        }
        String contractid = info.getContractTokenid();
        if (contractid == null || contractid.isEmpty()) {
            return true;
        }
        Token contract = net.bigtai.l1.order.token.CanonicalToken.of(ctx.store(), contractid);
        if (contract == null) {
            return true; // unknown contract is checkFull's business
        }
        String classname = new Utils().findContractValue(contract.getTokenKeyValues(), "classname");
        if (!PredictionContractExecutor.CLASSNAME.equals(classname)) {
            return true;
        }

        // 1. The market must be settleable at this height. An unsupported
        //    market (stablecoin collateral/outcome tokens) can never produce a
        //    valid settlement, so its event must not consume the sender's
        //    collateral. A store read failure is NOT a rejection.
        try {
            PredictionContractExecutor.validateMarket(ctx.store(), params, contractid, ctx.chainlength());
        } catch (BlockStoreException e) {
            throw e;
        } catch (RuntimeException unsupported) {
            log.warn("prediction event rejected: market {} unsupported at chainlength {}: {}", contractid,
                    ctx.chainlength(), unsupported.getMessage());
            return false;
        }

        // 1b. A BIG-collateral event must burn its declared collateral PLUS
        //     the native fee. Only the mempool enforced this before, so a block
        //     sent straight over p2p reached settlement, threw there and
        //     aborted every other event in the beacon. Rejecting here keeps
        //     the inputs with the sender; the settlement uses the same rule.
        try {
            PredictionConfig cfg = PredictionConfig.fromToken(contractid, contract);
            if (PredictionContractExecutor.isBigCollateralUnderfunded(block, info, cfg, ctx.store())) {
                log.warn("prediction event rejected: declared BIG collateral {} is not covered by the burn "
                        + "plus fee in {}", info.getOfferValue(), block.getHash());
                return false;
            }
        } catch (net.bigtai.exception.VerificationException.MissingDependencyException missing) {
            throw missing;
        } catch (RuntimeException unreadableConfig) {
            log.warn("prediction event rejected: unreadable market config for {}", block.getHash());
            return false;
        }

        // 2. The action JSON must be readable before confirmation queues the
        //    event's input spend. The executor cannot apply (or refund) an
        //    event whose JSON it cannot parse, so accepting it here would
        //    consume the funding without a corresponding state transition.
        String actionJson = info.getOfferSystem();
        if (actionJson == null || actionJson.trim().isEmpty()) {
            log.warn("prediction event rejected: missing action JSON for {}", block.getHash());
            return false;
        }
        String action;
        try {
            action = new JSONObject(actionJson).optString("action", "");
            if (action.isEmpty()) {
                log.warn("prediction event rejected: missing action for {}", block.getHash());
                return false;
            }
        } catch (RuntimeException malformed) {
            log.warn("prediction event rejected: malformed action JSON for {}: {}", block.getHash(),
                    malformed.getMessage());
            return false;
        }
        if ("create".equals(action)) {
            // A resolver must be payable before the market is accepted. A PQ
            // address is not reversible to a script and a never-active member
            // has no recorded destination; paying it later would throw during
            // dispute settlement.
            try {
                PredictionConfig cfg = PredictionConfig.fromToken(contractid, contract);
                PredictionContractExecutor.requireDistinctCommittee(cfg);
                for (String member : cfg.committee) {
                    try {
                        net.bigtai.crypto.pq.PQAddress address = net.bigtai.crypto.pq.PQAddress.fromHex(member);
                        if (address.network() != net.bigtai.crypto.pq.PQConstants.NETWORK_TESTNET) {
                            log.warn("prediction create rejected: resolver identity has the wrong PQ network for {}",
                                    block.getHash());
                            return false;
                        }
                    } catch (RuntimeException malformedIdentity) {
                        log.warn("prediction create rejected: malformed resolver identity for {}", block.getHash());
                        return false;
                    }
                    if (!PredictionContractExecutor.isBase58Address(params, cfg.payoutDestination(member))) {
                        log.warn("prediction create rejected: committee member has no usable payout destination "
                                + "for {}", block.getHash());
                        return false;
                    }
                }
            } catch (RuntimeException malformedConfig) {
                log.warn("prediction create rejected: unreadable committee config for {}", block.getHash());
                return false;
            }
        }

        // 3. Every value-moving event, including `create` (which escrows the
        //    outcome tokens into the vault), must be authorized by the
        //    beneficiary in the event transaction itself. Without a verified
        //    key there is no recoverable refund destination if the event is
        //    cancelled or cannot execute.
        byte[] payoutScript = PredictionContractExecutor.verifiedPayoutScript(block,
                info.getBeneficiaryAddress(), ctx.store(), params);
        if (payoutScript == null) {
            log.warn("prediction event rejected: beneficiary did not authorize event transaction {} "
                    + "(no verified spend by that key)", block.getHash());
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
        ContractConnectHelper.connectContractEvent(ctx.block(), ctx.store());
    }
}
