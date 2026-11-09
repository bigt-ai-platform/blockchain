package net.bigtangle.server.stablecoin;

import java.util.List;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.StablecoinPolicy;
import net.bigtangle.core.Token;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.TransactionInput;
import net.bigtangle.core.TransactionOutput;
import net.bigtangle.core.UTXO;
import net.bigtangle.core.UserData;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.server.data.SolidityState;
import net.bigtangle.server.service.base.ServiceBaseConfirmation;
import net.bigtangle.server.service.base.handler.BlockTypeHandler;
import net.bigtangle.server.service.base.handler.SolidityContext;

/**
 * Validates and persists a {@link StablecoinPolicy} block.
 *
 * <p>The policy is stored as a {@link UserData} row with the
 * {@code BLOCKTYPE_STABLECOIN_POLICY} block type. Every version is kept;
 * transfer enforcement reads the latest <em>confirmed</em> policy.</p>
 */
public class StablecoinPolicyHandler implements BlockTypeHandler {

    @Override
    public SolidityState checkFull(SolidityContext ctx) throws BlockStoreException {
        return validate(ctx);
    }

    @Override
    public SolidityState checkFormal(SolidityContext ctx) throws BlockStoreException {
        return validate(ctx);
    }

    @Override
    public void confirm(SolidityContext ctx) throws BlockStoreException {
        if (ctx.confirmation()) {
            Block block = ctx.block();
            StablecoinPolicy policy = StablecoinPolicySupport.parsePolicy(block);
            if (policy == null) {
                throw new BlockStoreException("StablecoinPolicy data missing");
            }
            Transaction tx = StablecoinPolicySupport.onlyTransaction(block);
            if (!alreadyStored(ctx, policy.getTokenid())) {
                UserData userData = new UserData();
                userData.setBlockhash(ctx.blockHash());
                userData.setDataclassname(StablecoinPolicySupport.DATA_CLASS_NAME);
                userData.setData(tx.getData());
                userData.setPubKey(policy.getTokenid());
                userData.setBlocktype(BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal());
                ctx.store().insertUserData(userData);
            }
            // A policy just became part of confirmed history. Drop already
            // admitted transfers of this token so they are not batched against
            // the old policy; clients resubmit and hit the new admission check.
            net.bigtangle.server.service.MempoolService mempool =
                    net.bigtangle.server.service.MempoolService.getProcessInstance();
            if (mempool != null) {
                mempool.evictTokenTransactions(policy.getTokenid());
            }
        }
        ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(),
                ctx.confirmation(), ctx.store());
    }

    private boolean alreadyStored(SolidityContext ctx, String tokenid) throws BlockStoreException {
        List<UserData> rows = ctx.store().getUserDataListWithBlocktypePubKeyList(
                BlockType.BLOCKTYPE_STABLECOIN_POLICY.ordinal(), List.of(tokenid));
        for (UserData row : rows) {
            if (ctx.blockHash().equals(row.getBlockhash())) {
                return true;
            }
        }
        return false;
    }

    private SolidityState validate(SolidityContext ctx) throws BlockStoreException {
        if (ctx.store() == null) {
            // Formal checks can run without a store; the full check enforces
            // the policy when the store is available.
            return SolidityState.getSuccessState();
        }
        Block block = ctx.block();
        Transaction tx = StablecoinPolicySupport.onlyTransaction(block);
        if (tx == null || tx.getData() == null
                || !StablecoinPolicySupport.DATA_CLASS_NAME.equals(tx.getDataClassName())) {
            return SolidityState.getFailState();
        }
        // Policy blocks now pay the normal BIG fee, so the single transaction
        // has a BIG input and change output. It must not move any other token.
        for (TransactionOutput out : tx.getOutputs()) {
            if (out.getValue() == null || !out.getValue().isBIG()) {
                return SolidityState.getFailState();
            }
        }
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

        StablecoinPolicy policy;
        try {
            policy = new StablecoinPolicy().parse(tx.getData());
        } catch (Exception e) {
            return SolidityState.getFailState();
        }
        if (policy.getTokenid() == null || policy.getTokenid().isEmpty()
                || policy.getPolicyversion() <= 0 || !policy.isValidList()) {
            return SolidityState.getFailState();
        }
        try {
            // Token ids are hex public keys; reject anything that could break
            // the store lookup or inject SQL.
            net.bigtangle.core.Utils.HEX.decode(policy.getTokenid());
        } catch (RuntimeException e) {
            return SolidityState.getFailState();
        }

        Token token = StablecoinPolicySupport.latestToken(ctx.store(), policy.getTokenid());
        if (token == null || !StablecoinPolicySupport.isStablecoinToken(token)
                || policy.getTokenBlockHash() == null
                || !policy.getTokenBlockHash().equals(token.getBlockHash())) {
            return SolidityState.getFailState();
        }
        String chainId = ctx.base() == null ? null : ctx.base().getNetworkParameters().getChainId();
        if (!StablecoinPolicySupport.verifyAuthority(block, token, ctx.store(), chainId)) {
            return SolidityState.getFailState();
        }

        // Version continuity is chain-derived and is enforced in
        // checkPreConfirm against the policy in force at the confirming
        // chainlength. Doing it here against "latest confirmed" made the
        // verdict depend on how far this node's confirmation had progressed.
        return SolidityState.getSuccessState();
    }

    @Override
    public boolean checkPreConfirm(SolidityContext ctx) throws BlockStoreException {
        if (ctx.store() == null) {
            return true;
        }
        StablecoinPolicy policy = StablecoinPolicySupport.parsePolicy(ctx.block());
        if (policy == null) {
            return false;
        }
        long limit = ctx.chainlength() - StablecoinPolicySupport.policyDelay();
        StablecoinPolicySupport.ActivePolicy inForce = StablecoinPolicySupport
                .activePolicy(ctx.store(), policy.getTokenid(), limit, ctx.blockHash());
        if (policy.getPolicyversion() == 1) {
            // First policy for the token: nothing may be in force yet.
            // Competing v1 blocks are rejected by the POLICYISSUANCE conflict
            // point, not here.
            return inForce == null;
        }
        if (inForce == null || policy.getPreviousPolicyHash() == null) {
            return false;
        }
        return policy.getPolicyversion() == inForce.policy.getPolicyversion() + 1
                && policy.getPreviousPolicyHash().equals(inForce.blockHash);
    }

}
