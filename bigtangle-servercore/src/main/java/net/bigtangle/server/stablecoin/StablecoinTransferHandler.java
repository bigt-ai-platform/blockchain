package net.bigtangle.server.stablecoin;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtangle.core.Address;
import net.bigtangle.core.Block;
import net.bigtangle.core.StablecoinPolicy;
import net.bigtangle.core.Token;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.TransactionInput;
import net.bigtangle.core.TransactionOutput;
import net.bigtangle.core.UTXO;
import net.bigtangle.core.Utils;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.data.SolidityState;
import net.bigtangle.server.service.base.ServiceBaseConfirmation;
import net.bigtangle.server.service.base.handler.BlockTypeHandler;
import net.bigtangle.server.service.base.handler.SolidityContext;
import net.bigtangle.store.BlockStoreInterface;

/**
 * Consensus enforcement of the stablecoin policy on transfers: every input
 * owner and every output recipient of a stablecoin token must be eligible.
 * Non-stablecoin transfers pass through unchanged.
 */
public class StablecoinTransferHandler implements BlockTypeHandler {

    private static final Logger log = LoggerFactory.getLogger(StablecoinTransferHandler.class);

    /**
     * Receive-time checks are deliberately policy-free: policy state is
     * chain-derived, and a node whose confirmed view lags would otherwise mark
     * a block invalid that another node accepts. Enforcement happens in
     * {@link #checkPreConfirm} against the policy in force at the confirming
     * chainlength.
     */
    @Override
    public SolidityState checkFull(SolidityContext ctx) throws BlockStoreException {
        return SolidityState.getSuccessState();
    }

    @Override
    public void confirm(SolidityContext ctx) throws BlockStoreException {
        ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(),
                ctx.confirmation(), ctx.store());
    }

    @Override
    public SolidityState checkFormal(SolidityContext ctx) throws BlockStoreException {
        return SolidityState.getSuccessState();
    }

    /**
     * Binding check: runs when the block is about to be CONFIRMED at
     * {@code ctx.chainlength()}, before any output is confirmed. The policy in
     * force is the highest version confirmed at or before
     * {@code chainlength - policyDelay}, so every node confirming the same
     * beacon reaches the same verdict.
     */
    @Override
    public boolean checkPreConfirm(SolidityContext ctx) throws BlockStoreException {
        BlockStoreInterface store = ctx.store();
        if (store == null || ctx.base() == null) {
            return true;
        }
        NetworkParameters params = ctx.base().getNetworkParameters();
        final long limit = ctx.chainlength() - StablecoinPolicySupport.policyDelay();
        ScrollablePolicyLookup lookup = tokenid -> {
            if (NetworkParameters.BIGTANGLE_TOKENID_STRING.equals(tokenid)) {
                // Native BIG is never a stablecoin; avoid a policy query on the
                // hot path for ordinary fee payments/transfers.
                return null;
            }
            StablecoinPolicySupport.ActivePolicy active =
                    StablecoinPolicySupport.activePolicy(store, tokenid, limit);
            return active == null ? null : active.policy;
        };
        for (Transaction tx : ctx.block().getTransactions()) {
            if (!checkTransaction(tx, null, store, params, lookup)) {
                log.debug("stablecoin pre-confirm veto token policy: block {} chainlength {}",
                        ctx.blockHash(), ctx.chainlength());
                return false;
            }
        }
        return true;
    }

    @FunctionalInterface
    private interface ScrollablePolicyLookup {
        StablecoinPolicy find(String tokenid) throws BlockStoreException;
    }

    /**
     * Mempool admission check: applies the same input-owner / output-recipient
     * rules as the block handler to a single transaction, so a policy-violating
     * transfer is rejected before it reaches a batch block.
     */
    public static boolean isTransactionEligible(Transaction tx, BlockStoreInterface store,
            NetworkParameters params) throws BlockStoreException {
        return isTransactionEligible(tx, null, store, params);
    }

    /**
     * @param inputUtxos already-resolved inputs in transaction input order, or
     *            {@code null} to resolve them from the store. The mempool
     *            passes its already-fetched UTXOs to avoid a second read per
     *            input on the admission hot path.
     */
    public static boolean isTransactionEligible(Transaction tx, List<UTXO> inputUtxos,
            BlockStoreInterface store, NetworkParameters params) throws BlockStoreException {
        if (tx == null || store == null) {
            return true;
        }
        Map<String, Token> tokenCache = new HashMap<>();
        Map<String, StablecoinPolicy> policyCache = new HashMap<>();
        return checkTransaction(tx, inputUtxos, store, params,
                tokenid -> policy(store, tokenid, tokenCache, policyCache));
    }

    /**
     * Eligibility of one transaction against the policy in force at
     * {@code maxChainlength}. Used by order handlers' confirmation-time checks
     * so they share exactly the transfer rules.
     */
    public static boolean isTransactionEligibleAt(Transaction tx, BlockStoreInterface store,
            NetworkParameters params, long maxChainlength) throws BlockStoreException {
        if (tx == null || store == null) {
            return true;
        }
        ScrollablePolicyLookup lookup = tokenid -> {
            if (NetworkParameters.BIGTANGLE_TOKENID_STRING.equals(tokenid)) {
                return null;
            }
            StablecoinPolicySupport.ActivePolicy active =
                    StablecoinPolicySupport.activePolicy(store, tokenid, maxChainlength);
            return active == null ? null : active.policy;
        };
        return checkTransaction(tx, null, store, params, lookup);
    }

    /**
     * Confirmation-time eligibility of token-creation mint outputs: a paused
     * token cannot be minted, and every mint recipient must be eligible under
     * the policy in force at {@code maxChainlength}. The first issuance has no
     * policy yet, so it passes.
     */
    public static boolean mintOutputsEligible(Block block, BlockStoreInterface store,
            NetworkParameters params, long maxChainlength) throws BlockStoreException {
        if (block == null || store == null) {
            return true;
        }
        for (Transaction tx : block.getTransactions()) {
            for (TransactionOutput out : tx.getOutputs()) {
                if (out.getValue() == null) {
                    continue;
                }
                String tokenid = Utils.HEX.encode(out.getValue().getTokenid());
                if (NetworkParameters.BIGTANGLE_TOKENID_STRING.equals(tokenid)) {
                    continue;
                }
                StablecoinPolicySupport.ActivePolicy active =
                        StablecoinPolicySupport.activePolicy(store, tokenid, maxChainlength);
                if (active == null) {
                    continue;
                }
                if (active.policy.isPaused()) {
                    return false;
                }
                String address = null;
                try {
                    Address to = out.getScriptPubKey().getToAddress(params);
                    address = to == null ? null : to.toBase58();
                } catch (Exception e) {
                    address = null;
                }
                byte[] hash = StablecoinPolicySupport.addressHash(address);
                if (hash == null || !active.policy.isEligible(hash)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean checkTransaction(Transaction tx, List<UTXO> inputUtxos, BlockStoreInterface store,
            NetworkParameters params, ScrollablePolicyLookup lookup) throws BlockStoreException {
        List<TransactionInput> inputs = tx.getInputs();
        if (inputs != null) {
            for (int index = 0; index < inputs.size(); index++) {
                TransactionInput input = inputs.get(index);
                if (input.getOutpoint() == null) {
                    continue;
                }
                UTXO prevOut = inputUtxos != null && index < inputUtxos.size() ? inputUtxos.get(index) : null;
                if (prevOut == null && store != null) {
                    prevOut = store.getTransactionOutput(
                            input.getOutpoint().getBlockHash(),
                            input.getOutpoint().getTxHash(),
                            input.getOutpoint().getIndex());
                }
                if (prevOut == null || prevOut.getValue() == null) {
                    // Missing dependencies are handled by the general
                    // transactional check; do not turn them into a policy fail.
                    continue;
                }
                String tokenid = Utils.HEX.encode(prevOut.getValue().getTokenid());
                StablecoinPolicy policy = lookup.find(tokenid);
                if (policy == null) {
                    continue;
                }
                if (policy.isPaused()) {
                    log.debug("stablecoin transfer rejected: token {} paused", tokenid);
                    return false;
                }
                if (!eligible(policy, prevOut.getAddress())) {
                    log.debug("stablecoin transfer rejected: token {} input address {} mode {} entries {}",
                            tokenid, prevOut.getAddress(), policy.getModeEnum(),
                            policy.getEntries() == null ? 0 : policy.getEntries().size());
                    return false;
                }
            }
        }

        List<TransactionOutput> outputs = tx.getOutputs();
        if (outputs != null) {
            for (TransactionOutput output : outputs) {
                if (output.getValue() == null) {
                    continue;
                }
                String tokenid = Utils.HEX.encode(output.getValue().getTokenid());
                StablecoinPolicy policy = lookup.find(tokenid);
                if (policy == null) {
                    continue;
                }
                if (policy.isPaused()) {
                    log.debug("stablecoin transfer rejected: token {} paused", tokenid);
                    return false;
                }
                String address;
                try {
                    Address to = output.getScriptPubKey().getToAddress(params);
                    address = to == null ? null : to.toString();
                } catch (Exception e) {
                    address = null;
                }
                if (!eligible(policy, address)) {
                    log.debug("stablecoin transfer rejected: token {} output address {} mode {} entries {}",
                            tokenid, address, policy.getModeEnum(),
                            policy.getEntries() == null ? 0 : policy.getEntries().size());
                    return false;
                }
            }
        }
        return true;
    }

    private static StablecoinPolicy policy(BlockStoreInterface store, String tokenid,
            Map<String, Token> tokenCache, Map<String, StablecoinPolicy> policyCache)
            throws BlockStoreException {
        if (NetworkParameters.BIGTANGLE_TOKENID_STRING.equals(tokenid)) {
            // Native BIG is never a stablecoin; skip the token lookup on the
            // mempool hot path for ordinary fee payments.
            return null;
        }
        if (policyCache.containsKey(tokenid)) {
            return policyCache.get(tokenid);
        }
        Token token = tokenCache.get(tokenid);
        if (token == null) {
            token = StablecoinPolicySupport.latestToken(store, tokenid);
            tokenCache.put(tokenid, token);
        }
        StablecoinPolicy policy = null;
        if (token != null && StablecoinPolicySupport.isStablecoinToken(token)) {
            policy = StablecoinPolicySupport.latestPolicy(store, tokenid, true);
            log.debug("stablecoin policy lookup token {} -> {}", tokenid,
                    policy == null ? "none" : policy.getPolicyversion());
        }
        policyCache.put(tokenid, policy);
        return policy;
    }

    private static boolean eligible(StablecoinPolicy policy, String address) {
        if (address == null || address.isEmpty()) {
            return false;
        }
        byte[] hash = StablecoinPolicySupport.addressHash(address);
        return hash != null && policy.isEligible(hash);
    }
}
