package net.bigtai.server.stablecoin;

import java.util.List;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StablecoinPolicy;
import net.bigtai.core.Token;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UserData;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;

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
        return validateFull(ctx);
    }

    @Override
    public SolidityState checkFormal(SolidityContext ctx) throws BlockStoreException {
        return validateStateless(ctx.block()) == null
                ? SolidityState.getFailState() : SolidityState.getSuccessState();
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
            net.bigtai.server.service.MempoolService mempool =
                    net.bigtai.server.service.MempoolService.getProcessInstance();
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

    /**
     * Stateless checks shared by formal and full validation: block/transaction
     * shape, BIG-only fee inputs/outputs, policy payload parses, sorted list
     * root and hex token id. Deliberately NEVER reads the store; database
     * state belongs in {@link #validateFull}.
     */
    private StablecoinPolicy validateStateless(Block block) {
        if (block == null) {
            return null;
        }
        Transaction tx = StablecoinPolicySupport.onlyTransaction(block);
        if (tx == null || tx.getData() == null
                || !StablecoinPolicySupport.DATA_CLASS_NAME.equals(tx.getDataClassName())) {
            return null;
        }
        // Policy blocks now pay the normal BIG fee, so the single transaction
        // has a BIG input and change output. It must not move any other token.
        if (tx.getOutputs() != null) {
            for (TransactionOutput out : tx.getOutputs()) {
                if (out.getValue() == null || !out.getValue().isBIG()) {
                    return null;
                }
            }
        }
        if (tx.getInputs() != null) {
            for (TransactionInput in : tx.getInputs()) {
                if (in == null || in.getOutpoint() == null) {
                    return null;
                }
            }
        }
        StablecoinPolicy policy;
        try {
            policy = new StablecoinPolicy().parse(tx.getData());
        } catch (Exception e) {
            return null;
        }
        if (policy.getTokenid() == null || policy.getTokenid().isEmpty()
                || policy.getPolicyversion() <= 0 || policy.getTokenBlockHash() == null
                || !policy.isValidList()) {
            return null;
        }
        try {
            // Token ids are hex public keys; reject anything that could break
            // the store lookup or inject SQL.
            net.bigtai.core.Utils.HEX.decode(policy.getTokenid());
        } catch (RuntimeException e) {
            return null;
        }
        return policy;
    }

    private SolidityState validateFull(SolidityContext ctx) throws BlockStoreException {
        StablecoinPolicy policy = validateStateless(ctx.block());
        if (policy == null) {
            return SolidityState.getFailState();
        }
        if (ctx.store() == null) {
            // Preserve the store-less full-check behaviour: the stateless
            // verdict above is the only one derivable without a store.
            return SolidityState.getSuccessState();
        }
        if (ctx.base() != null && ctx.base().getNetworkParameters() != null
                && !ctx.base().getNetworkParameters().isStablecoinPolicyActive(ctx.chainlength())) {
            return SolidityState.getFailState();
        }
        Transaction tx = StablecoinPolicySupport.onlyTransaction(ctx.block());
        if (tx.getInputs() != null) {
            for (TransactionInput in : tx.getInputs()) {
                UTXO utxo = ctx.store().getTransactionOutput(in.getOutpoint().getBlockHash(),
                        in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
                if (utxo == null || utxo.getValue() == null || !utxo.getValue().isBIG()) {
                    return SolidityState.getFailState();
                }
            }
        }

        Sha256Hash branchAnchor = StablecoinPolicySupport.branchAnchorFor(ctx, ctx.store());
        Token token = StablecoinPolicySupport.latestTokenOnAncestry(ctx.store(), policy.getTokenid(), branchAnchor);
        Token first = StablecoinPolicySupport.firstIssuanceTokenOnAncestry(ctx.store(), policy.getTokenid(),
                branchAnchor);
        if (token == null || first == null || !StablecoinPolicySupport.isStablecoinToken(first)
                || !policy.getTokenBlockHash().equals(token.getBlockHash())) {
            return SolidityState.getFailState();
        }
        String chainId = ctx.base() == null ? null : ctx.base().getNetworkParameters().getChainId();
        if (!StablecoinPolicySupport.verifyAuthority(ctx.block(), token, ctx.store(), chainId)) {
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
        if (ctx.base() != null && ctx.base().getNetworkParameters() != null
                && !ctx.base().getNetworkParameters().isStablecoinPolicyActive(ctx.chainlength())) {
            return false;
        }
        StablecoinPolicy policy = StablecoinPolicySupport.parsePolicy(ctx.block());
        if (policy == null) {
            return false;
        }
        // Version continuity is an ancestry fact: compare the predecessor with
        // the latest policy CONFIRMED on the confirming branch, independent of
        // whether that predecessor has finished its binding delay yet. Transfer
        // enforcement keeps the delayed binding view in StablecoinTransferHandler.
        net.bigtai.core.Sha256Hash branchAnchor = StablecoinPolicySupport.branchAnchorFor(ctx, ctx.store());
        StablecoinPolicySupport.ActivePolicy latestConfirmed = StablecoinPolicySupport
                .activePolicyOnAncestry(ctx.store(), policy.getTokenid(), branchAnchor, Long.MAX_VALUE,
                        ctx.blockHash());
        if (policy.getPolicyversion() == 1) {
            // First policy for the token: no policy may already be confirmed on
            // the ancestry. Competing v1 blocks are rejected by the
            // POLICYISSUANCE conflict point, not here.
            return latestConfirmed == null;
        }
        if (latestConfirmed == null || policy.getPreviousPolicyHash() == null) {
            return false;
        }
        return policy.getPolicyversion() == latestConfirmed.policy.getPolicyversion() + 1
                && policy.getPreviousPolicyHash().equals(latestConfirmed.blockHash);
    }

}
