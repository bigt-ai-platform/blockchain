package net.bigtai.l1.order.security;

import java.math.BigInteger;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SecurityActionInfo;
import net.bigtai.core.SecurityClaimInfo;
import net.bigtai.core.SecurityClaimType;
import net.bigtai.core.SecurityMerkle;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UserData;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.l1.order.store.OrderBlockStore;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBaseConfirmation;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.server.stablecoin.StablecoinPolicySupport;
import net.bigtai.server.stablecoin.StablecoinTransferHandler;

/**
 * Consensus handler for {@code BLOCKTYPE_SECURITY_CLAIM}.
 *
 * <p>Validates a Merkle entitlement proof, binds the claim to an input owned by
 * the entitled address, and records the nullifier so the same entitlement
 * cannot be claimed twice. The payout itself is a normal UTXO transfer from a
 * claim vault, so the standard value-conservation checks still apply.</p>
 */
public class SecurityClaimHandler implements BlockTypeHandler {

    private static final Logger log = LoggerFactory.getLogger(SecurityClaimHandler.class);

    @Override
    public SolidityState checkFull(SolidityContext ctx) throws BlockStoreException {
        // checkFull runs before the block has an authoritative chainlength (-1)
        // and its verdict is permanent, so it must not read height or mutable
        // confirmed state (action confirmed, nullifier used, policy lists).
        // Those rules bind at checkPreConfirm, at the confirming beacon's height.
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
        if (ctx.store() == null) {
            return true;
        }
        return validate(ctx, true).getState() == SolidityState.State.Success;
    }


    @Override
    public String preConfirmOrderKey(Block block) {
        SecurityClaimInfo claim = SecurityActionSupport.parseClaim(block);
        if (claim == null || claim.getActionId() == null) {
            return "";
        }
        return "1|" + claim.getActionId() + "|" + String.valueOf(claim.computeNullifier());
    }

    private SolidityState validate(SolidityContext ctx, boolean withStore) throws BlockStoreException {
        if (withStore && ctx.base() != null
                && !SecurityActivation.isActive(ctx.base().getNetworkParameters(), ctx.chainlength())) {
            return SolidityState.getFailState();
        }
        // D3/F7: hardened settlement rules bind from block 0 on ORDER, so the
        // only remaining condition is whether this path has a store/chain to
        // read at all. Removing the old activation height also removes the
        // "replay below activation" escape the legacy verdict relied on.
        final boolean hardening = withStore && ctx.base() != null && ctx.chainlength() >= 0;
        Block block = ctx.block();
        Transaction tx = SecurityActionSupport.onlyTransaction(block);
        if (tx == null || tx.getData() == null
                || !SecurityActionSupport.CLAIM_DATA_CLASS.equals(tx.getDataClassName())) {
            return SolidityState.getFailState();
        }
        SecurityClaimInfo claim;
        try {
            claim = new SecurityClaimInfo().parse(tx.getData());
        } catch (Exception e) {
            return SolidityState.getFailState();
        }
        SecurityClaimType claimType = claim.claimTypeEnum();
        boolean vote = claimType == SecurityClaimType.VOTE;
        if (claimType == null || claim.getActionId() == null || claim.getActionId().isEmpty()
                || !SecurityActionSupport.isHex32(claim.getAddressHash())
                || claim.getAmount() == null || claim.getAmount().signum() <= 0
                || (!hardening && !vote && (claim.getPayoutAmount() == null || claim.getPayoutAmount().signum() <= 0))
                || claim.getProof() == null) {
            return SolidityState.getFailState();
        }
        String nullifier = claim.computeNullifier();
        if (!SecurityActionSupport.isHex32(nullifier)) {
            return SolidityState.getFailState();
        }

        if (!withStore || ctx.store() == null) {
            return SolidityState.getSuccessState();
        }
        SecurityActionSupport.StoredAction stored =
                SecurityActionSupport.confirmedAction(ctx.store(), claim.getActionId());
        if (stored == null) {
            return SolidityState.getFailState();
        }
        SecurityActionInfo action = stored.info;
        if (ctx.chainlength() >= 0 && ctx.chainlength() < action.getPayChainlength()) {
            return SolidityState.getFailState();
        }
        Sha256Hash branchAnchor = StablecoinPolicySupport.branchAnchorFor(ctx, ctx.store());
        if (SecurityActionSupport.latestToken(ctx.store(), action.getTokenId(), branchAnchor) == null) {
            return SolidityState.getFailState();
        }
        if (action.getEntitlementTotal() != null && action.getEntitlementTotal().signum() > 0
                && claim.getAmount().compareTo(action.getEntitlementTotal()) > 0) {
            return SolidityState.getFailState();
        }
        if (action.getPayoutTokenId() != null && !action.getPayoutTokenId().isEmpty() && !vote) {
            String actual = claim.getPayoutTokenId();
            boolean matches = action.getPayoutTokenId().equals(actual)
                    || action.getSuccessorTokenId() != null && action.getSuccessorTokenId().equals(actual);
            if (!matches) {
                return SolidityState.getFailState();
            }
        }
        if (SecurityActionSupport.isNullifierUsed(ctx.store(), nullifier)) {
            return SolidityState.getFailState();
        }
        Sha256Hash root;
        try {
            root = Sha256Hash.wrap(Utils.HEX.decode(action.getEntitlementRoot()));
        } catch (RuntimeException e) {
            return SolidityState.getFailState();
        }
        Sha256Hash leaf = SecurityMerkle.leafHash(claim.getActionId(), claim.getAddressHash(), claim.getAmount());
        if (!SecurityMerkle.verify(root, leaf, claim.getProof())) {
            return SolidityState.getFailState();
        }
        if (!spendsEntitledAddress(tx, claim.getAddressHash(), ctx)) {
            return SolidityState.getFailState();
        }
        if (!vote && !paysEntitledAddress(tx, claim, ctx, hardening)) {
            return SolidityState.getFailState();
        }
        // A claim is a value movement like any transfer. The whole-transaction
        // check covers every input owner and every policy-controlled output —
        // not just the first qualifying entitlement output — and applies to
        // vote claims too (they still spend).
        if (hardening && !StablecoinTransferHandler.isTransactionEligibleAt(tx, ctx.store(),
                ctx.base().getNetworkParameters(),
                ctx.chainlength() - StablecoinPolicySupport.policyDelay(ctx.base().getNetworkParameters()),
                branchAnchor)) {
            return SolidityState.getFailState();
        }
        return SolidityState.getSuccessState();
    }

    /**
     * A claim must actually pay the entitlement to the entitled address.
     *
     * <p>Hardened mode compares the output with the Merkle-proven
     * {@code claim.amount}, not the self-declared {@code payoutAmount}: paying
     * less used to consume the nullifier for a short payment even though
     * ordinary UTXO value conservation still held. Below the hardening height
     * the original {@code payoutAmount} comparison is preserved.</p>
     */
    private boolean paysEntitledAddress(Transaction tx, SecurityClaimInfo claim, SolidityContext ctx,
            boolean hardening) {
        if (claim.getPayoutTokenId() == null || claim.getPayoutTokenId().isEmpty()) {
            return false;
        }
        BigInteger required = hardening ? claim.getAmount() : claim.getPayoutAmount();
        if (required == null || required.signum() <= 0) {
            return false;
        }
        for (TransactionOutput out : tx.getOutputs()) {
            if (out.getValue() == null
                    || !claim.getPayoutTokenId().equals(out.getValue().getTokenHex())
                    || out.getValue().getValue().compareTo(required) < 0) {
                continue;
            }
            try {
                net.bigtai.core.Address address = out.getScriptPubKey()
                        .getToAddress(ctx.base().getNetworkParameters());
                if (address != null && claim.getAddressHash()
                        .equals(SecurityActionSupport.addressHash(address.toBase58()))) {
                    return true;
                }
            } catch (Exception e) {
                // try the next output
            }
        }
        return false;
    }

    /**
     * At least one input must be owned by the entitled address. That input is
     * signed by the holder's key, so this binds the Merkle proof to the
     * transaction signer. Fee inputs from other addresses are allowed.
     */
    private boolean spendsEntitledAddress(Transaction tx, String addressHash, SolidityContext ctx)
            throws BlockStoreException {
        for (TransactionInput in : tx.getInputs()) {
            if (in.getOutpoint() == null) {
                continue;
            }
            UTXO utxo = ctx.store().getTransactionOutput(in.getOutpoint().getBlockHash(),
                    in.getOutpoint().getTxHash(), in.getOutpoint().getIndex());
            if (utxo == null) {
                continue;
            }
            String hash = SecurityActionSupport.addressHash(utxo.getAddress());
            if (addressHash.equals(hash)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void confirm(SolidityContext ctx) throws BlockStoreException {
        SecurityClaimInfo claim = SecurityActionSupport.parseClaim(ctx.block());
        if (claim == null) {
            throw new BlockStoreException("SecurityClaimInfo data missing");
        }
        String nullifier = claim.computeNullifier();
        if (ctx.confirmation()) {
            if (!alreadyStored(ctx, nullifier)) {
                UserData userData = new UserData();
                userData.setBlockhash(ctx.blockHash());
                userData.setDataclassname(SecurityActionSupport.CLAIM_DATA_CLASS);
                userData.setData(SecurityActionSupport.onlyTransaction(ctx.block()).getData());
                userData.setPubKey(nullifier);
                userData.setBlocktype(BlockType.BLOCKTYPE_SECURITY_CLAIM.ordinal());
                ctx.store().insertUserData(userData);
            }
            Transaction tx = SecurityActionSupport.onlyTransaction(ctx.block());
            OrderBlockStore.of(ctx.store()).markSecurityEntitlementClaimed(claim.getActionId(), claim.getAddressHash(),
                    ctx.blockHash(), tx == null ? null : tx.getHash());
            log.info("security claim confirmed action={} addressHash={} claimType={} amount={} chainlength={}",
                    claim.getActionId(), claim.getAddressHash(), claim.getClaimType(),
                    claim.getAmount(), ctx.chainlength());
        } else {
            OrderBlockStore.of(ctx.store()).unmarkSecurityEntitlementClaimed(claim.getActionId(), claim.getAddressHash());
        }
        ServiceBaseConfirmation.queueBlockEvaluation(ctx.blockHash(), ctx.chainlength(),
                ctx.confirmation(), ctx.store());
    }

    private boolean alreadyStored(SolidityContext ctx, String nullifier) throws BlockStoreException {
        List<UserData> rows = ctx.store().getUserDataListWithBlocktypePubKeyList(
                BlockType.BLOCKTYPE_SECURITY_CLAIM.ordinal(), List.of(nullifier));
        for (UserData row : rows) {
            if (ctx.blockHash().equals(row.getBlockhash())) {
                return true;
            }
        }
        return false;
    }
}
