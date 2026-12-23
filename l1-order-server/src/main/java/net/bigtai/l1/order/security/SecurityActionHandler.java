package net.bigtai.l1.order.security;

import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.SecurityActionInfo;
import net.bigtai.core.SecurityActionType;
import net.bigtai.core.SecurityProfile;
import net.bigtai.core.Token;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UserData;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;

/**
 * Consensus handler for {@code BLOCKTYPE_SECURITY_ACTION}.
 *
 * <p>One block carries one signed equity/bond corporate action. The action is
 * stored as a {@code UserData} row keyed by its deterministic action id. The
 * first slice records and validates the action; entitlement snapshots, Merkle
 * roots and payouts are projected/executed by later slices.</p>
 */
public class SecurityActionHandler implements BlockTypeHandler {

    private static final Logger log = LoggerFactory.getLogger(SecurityActionHandler.class);

    @Override
    public SolidityState checkFull(SolidityContext ctx) throws BlockStoreException {
        // checkFull runs before the block has an authoritative chainlength (-1)
        // and its verdict is permanent, so it must not read height or mutable
        // store state. Token, signer and sequence rules bind at checkPreConfirm.
        if (ctx.base() != null && !SecurityActivation.isAllowed(ctx.base().getNetworkParameters())) {
            return SolidityState.getFailState();
        }
        return validate(ctx, false);
    }

    @Override
    public SolidityState checkFormal(SolidityContext ctx) throws BlockStoreException {
        return validate(ctx, false);
    }

    @Override
    public boolean checkPreConfirm(SolidityContext ctx) throws BlockStoreException {
        if (ctx.store() == null || ctx.base() == null) {
            return true;
        }
        if (validate(ctx, true).getState() != SolidityState.State.Success) {
            return false;
        }
        SecurityActionInfo action = SecurityActionSupport.parseAction(ctx.block());
        if (action == null) {
            return false;
        }
        SecurityActionSupport.StoredAction latest =
                SecurityActionSupport.latestConfirmedAction(ctx.store(), action.getTokenId());
        long expected = latest == null ? 1 : latest.info.getSequence() + 1;
        if (action.getSequence() != expected) {
            return false;
        }
        SecurityActionSupport.StoredAction sameId =
                SecurityActionSupport.confirmedAction(ctx.store(), action.computeActionId());
        if (sameId != null && !sameId.blockHash.equals(ctx.blockHash())) {
            return false;
        }
        return true;
    }


    @Override
    public String preConfirmOrderKey(Block block) {
        SecurityActionInfo action = SecurityActionSupport.parseAction(block);
        if (action == null || action.getTokenId() == null) {
            return "";
        }
        return "0|" + action.getTokenId() + "|" + String.format("%020d", action.getSequence());
    }

    private SolidityState validate(SolidityContext ctx, boolean withStore) throws BlockStoreException {
        if (withStore && ctx.base() != null
                && !SecurityActivation.isActive(ctx.base().getNetworkParameters(), ctx.chainlength())) {
            return SolidityState.getFailState();
        }
        Block block = ctx.block();
        Transaction tx = SecurityActionSupport.onlyTransaction(block);
        if (tx == null || tx.getData() == null
                || !SecurityActionSupport.ACTION_DATA_CLASS.equals(tx.getDataClassName())) {
            return SolidityState.getFailState();
        }
        // An action block only pays the normal BIG fee. It must not move any
        // other token; payouts/claims are separate blocks.
        for (TransactionOutput out : tx.getOutputs()) {
            if (out.getValue() == null || !out.getValue().isBIG()) {
                return SolidityState.getFailState();
            }
        }
        if (withStore && ctx.store() != null) {
            for (TransactionInput in : tx.getInputs()) {
                if (in.getOutpoint() == null) {
                    return SolidityState.getFailState();
                }
                UTXO utxo = ctx.store().getTransactionOutput(in.getOutpoint().getBlockHash(),
                        in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
                if (utxo == null || utxo.getValue() == null || !utxo.getValue().isBIG()) {
                    return SolidityState.getFailState();
                }
            }
        }

        SecurityActionInfo action;
        try {
            action = new SecurityActionInfo().parse(tx.getData());
        } catch (Exception e) {
            return SolidityState.getFailState();
        }
        SecurityActionType type = action.actionTypeEnum();
        if (type == null || action.getTokenId() == null || action.getTokenId().isEmpty()
                || action.getSequence() <= 0 || action.getRecordChainlength() <= 0
                || action.getPayChainlength() < action.getRecordChainlength()
                || (action.getExChainlength() > 0
                        && action.getExChainlength() > action.getRecordChainlength())) {
            return SolidityState.getFailState();
        }
        if ((!SecurityProfile.EQUITY.equals(action.getAssetClass())
                && !SecurityProfile.BOND.equals(action.getAssetClass()))
                || action.getTermsHash() == null || action.getTermsHash().isEmpty()
                || action.getLegalDocHash() == null || action.getLegalDocHash().isEmpty()
                || !SecurityActionSupport.isHex32(action.getEntitlementRoot())
                || action.getEntitlementTotal() == null || action.getEntitlementTotal().signum() < 0
                || action.getPayoutPool() == null || action.getPayoutPool().signum() < 0
                || (action.getPayoutPool().signum() > 0
                        && (action.getPayoutTokenId() == null || action.getPayoutTokenId().isEmpty()))) {
            return SolidityState.getFailState();
        }

        if (!withStore || ctx.store() == null) {
            return SolidityState.getSuccessState();
        }
        Token token = SecurityActionSupport.latestToken(ctx.store(), action.getTokenId(),
                StablecoinPolicySupport.branchAnchorFor(ctx, ctx.store()));
        if (token == null || !SecurityProfile.isSecurityToken(token)
                || !SecurityActionSupport.sameAssetClass(action, token)) {
            return SolidityState.getFailState();
        }
        String ruleError = net.bigtai.core.SecurityActionRules.validate(action, token);
        if (ruleError != null) {
            return SolidityState.getFailState();
        }
        NetworkParameters params = ctx.base() == null ? null : ctx.base().getNetworkParameters();
        if (!SecurityProfile.securityCreationAllowed(params, token)) {
            return SolidityState.getFailState();
        }
        String chainId = params == null ? null : params.getChainId();
        if (!SecurityActionSupport.verifyActionAuthority(block, token, ctx.store(), chainId)) {
            return SolidityState.getFailState();
        }
        return SolidityState.getSuccessState();
    }

    @Override
    public void confirm(SolidityContext ctx) throws BlockStoreException {
        if (ctx.confirmation()) {
            SecurityActionInfo action = SecurityActionSupport.parseAction(ctx.block());
            if (action == null) {
                throw new BlockStoreException("SecurityActionInfo data missing");
            }
            String actionId = action.computeActionId();
            if (!alreadyStored(ctx, actionId)) {
                UserData userData = new UserData();
                userData.setBlockhash(ctx.blockHash());
                userData.setDataclassname(SecurityActionSupport.ACTION_DATA_CLASS);
                userData.setData(SecurityActionSupport.onlyTransaction(ctx.block()).getData());
                userData.setPubKey(actionId);
                userData.setBlocktype(BlockType.BLOCKTYPE_SECURITY_ACTION.ordinal());
                ctx.store().insertUserData(userData);
            }
            log.info("security action confirmed token={} action={} type={} chainlength={}",
                    action.getTokenId(), actionId, action.getActionType(), ctx.chainlength());
        }
        ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(),
                ctx.confirmation(), ctx.store());
    }

    private boolean alreadyStored(SolidityContext ctx, String actionId) throws BlockStoreException {
        List<UserData> rows = ctx.store().getUserDataListWithBlocktypePubKeyList(
                BlockType.BLOCKTYPE_SECURITY_ACTION.ordinal(), List.of(actionId));
        for (UserData row : rows) {
            if (ctx.blockHash().equals(row.getBlockhash())) {
                return true;
            }
        }
        return false;
    }
}
