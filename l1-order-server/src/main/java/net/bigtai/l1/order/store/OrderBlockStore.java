package net.bigtai.l1.order.store;

import java.util.List;

import net.bigtai.core.OrderExecutionResult;
import net.bigtai.core.SecurityEntitlement;
import net.bigtai.core.SecuritySnapshot;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.store.BlockStoreInterface;

/**
 * L1-order storage capability. Adds the security-action state that only the
 * order chain provisions.
 */
public interface OrderBlockStore extends BlockStoreInterface {

    void insertSecuritySnapshot(SecuritySnapshot snapshot) throws BlockStoreException;

    SecuritySnapshot getSecuritySnapshot(String actionId) throws BlockStoreException;

    void insertSecurityEntitlements(List<SecurityEntitlement> entitlements) throws BlockStoreException;

    List<SecurityEntitlement> getSecurityEntitlements(String actionId) throws BlockStoreException;

    SecurityEntitlement getSecurityEntitlement(String actionId, String addressHash) throws BlockStoreException;

    void markSecurityEntitlementClaimed(String actionId, String addressHash, Sha256Hash claimBlockHash,
            Sha256Hash claimTxHash) throws BlockStoreException;

    void unmarkSecurityEntitlementClaimed(String actionId, String addressHash) throws BlockStoreException;

    void updateOrderConfirmedOnly(Sha256Hash blockhash, boolean confirm) throws BlockStoreException;

    /**
     * Repair the consensus-visible derived fields (escrow, price, decimals,
     * side, beneficiary, validity) of an existing order row from a
     * deterministic re-derivation of its block. Confirmed/spent state is
     * untouched.
     */
    void updateOrderDerivedFields(net.bigtai.core.OrderRecord order) throws BlockStoreException;

    /**
     * Undo the settlement performed by one beacon: every order row that beacon
     * marked spent becomes unspent again. Used by unconfirmation so a rollback
     * does not depend on the recomputed match reproducing the same spent set.
     */
    int clearOrderSettlementBySpender(Sha256Hash spenderBlockHash) throws BlockStoreException;

    void insertOrderResult(OrderExecutionResult record, Sha256Hash blockhash) throws BlockStoreException;

    void updateOrderResultSpent(Sha256Hash result, Sha256Hash spentBlock, boolean spent) throws BlockStoreException;

    void updateOrderResultConfirmed(Sha256Hash result, boolean confirm) throws BlockStoreException;

    Orderresult getOrderResult(Sha256Hash blockhash) throws BlockStoreException;

    List<Orderresult> getOrderresultWithPrev(Sha256Hash prevhash) throws BlockStoreException;

    Orderresult getMaxRewardChainlengthOrderresult() throws BlockStoreException;

    Orderresult getMaxConfirmedOrderresult() throws BlockStoreException;

    List<Orderresult> getLowerConfirmedOrderresult(long chainlength) throws BlockStoreException;

    void updateOrderresultChainlength(Sha256Hash blockhash, long chainlength) throws BlockStoreException;

    /** Requires the security state; throws if this store is not an order store. */
    static OrderBlockStore of(BlockStoreInterface store) {
        if (store instanceof OrderBlockStore orderStore) {
            return orderStore;
        }
        throw new IllegalStateException(
                "security actions require an l1-order store, got " + store.getClass().getName());
    }
}
