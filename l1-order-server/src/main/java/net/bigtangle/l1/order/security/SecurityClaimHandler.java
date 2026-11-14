package net.bigtangle.l1.order.security;

import java.math.BigInteger;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.SecurityActionInfo;
import net.bigtangle.core.SecurityClaimInfo;
import net.bigtangle.core.SecurityClaimType;
import net.bigtangle.core.SecurityMerkle;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.TransactionInput;
import net.bigtangle.core.TransactionOutput;
import net.bigtangle.core.UTXO;
import net.bigtangle.core.UserData;
import net.bigtangle.core.Utils;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.l1.order.store.OrderBlockStore;
import net.bigtangle.server.data.SolidityState;
import net.bigtangle.server.service.base.ServiceBaseConfirmation;
import net.bigtangle.server.service.base.handler.BlockTypeHandler;
import net.bigtangle.server.service.base.handler.SolidityContext;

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
        return validate(ctx, true);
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

    private SolidityState validate(SolidityContext ctx, boolean withStore) throws BlockStoreException {
        if (withStore && ctx.base() != null
                && !SecurityActivation.isActive(ctx.base().getNetworkParameters(), ctx.chainlength())) {
            return SolidityState.getFailState();
        }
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
                || (!vote && (claim.getPayoutAmount() == null || claim.getPayoutAmount().signum() <= 0))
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
        if (ctx.chainlength() > 0 && ctx.chainlength() < action.getPayChainlength()) {
            return SolidityState.getFailState();
        }
        if (SecurityActionSupport.latestToken(ctx.store(), action.getTokenId()) == null) {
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
        if (!vote && !paysEntitledAddress(tx, claim, ctx)) {
            return SolidityState.getFailState();
        }
        return SolidityState.getSuccessState();
    }

    /**
     * A claim must actually pay the entitlement to the entitled address. The
     * payout is a normal UTXO output from a claim/issuer vault; the standard
     * value-conservation checks still apply to the transaction.
     */
    private boolean paysEntitledAddress(Transaction tx, SecurityClaimInfo claim, SolidityContext ctx) {
        if (claim.getPayoutTokenId() == null || claim.getPayoutTokenId().isEmpty()
                || claim.getPayoutAmount() == null || claim.getPayoutAmount().signum() <= 0) {
            return false;
        }
        for (TransactionOutput out : tx.getOutputs()) {
            if (out.getValue() == null
                    || !claim.getPayoutTokenId().equals(out.getValue().getTokenHex())
                    || out.getValue().getValue().compareTo(claim.getPayoutAmount()) < 0) {
                continue;
            }
            try {
                net.bigtangle.core.Address address = out.getScriptPubKey()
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
