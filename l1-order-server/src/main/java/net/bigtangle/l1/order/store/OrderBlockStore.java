package net.bigtangle.l1.order.store;

import java.util.List;

import net.bigtangle.core.SecurityEntitlement;
import net.bigtangle.core.SecuritySnapshot;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.store.BlockStoreInterface;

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

    /** Requires the security state; throws if this store is not an order store. */
    static OrderBlockStore of(BlockStoreInterface store) {
        if (store instanceof OrderBlockStore orderStore) {
            return orderStore;
        }
        throw new IllegalStateException(
                "security actions require an l1-order store, got " + store.getClass().getName());
    }
}
