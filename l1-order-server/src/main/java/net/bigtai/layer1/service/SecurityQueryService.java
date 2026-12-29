package net.bigtai.layer1.service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import net.bigtai.core.BlockType;
import net.bigtai.core.SecurityActionInfo;
import net.bigtai.core.SecurityClaimInfo;
import net.bigtai.core.SecurityEntitlement;
import net.bigtai.core.SecuritySnapshot;
import net.bigtai.core.UTXO;
import net.bigtai.core.UserData;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.exception.PrunedHistoryException;
import net.bigtai.l1.order.security.CanonicalSecurityRowFilter;
import net.bigtai.l1.order.store.OrderBlockStore;
import net.bigtai.store.BlockStoreInterface;

/**
 * Read-only security queries for the L1-order API. Actions/claims are stored as
 * UserData rows; snapshots/entitlements are projected into security_* tables.
 *
 * <p>Visibility is delegated to the shared
 * {@link CanonicalSecurityRowFilter}: a row is included when its owning block
 * is canonically confirmed on the current ancestry, queued earlier in the
 * current confirm pass, or pruned/absent at/below a verified snapshot floor
 * with a verified full-state floor membership/terminator proof. Rows whose
 * chain position or floor proof cannot be read defer rather than silently
 * disappearing; a below-retained-floor row without a verified floor proof
 * reports {@link PrunedHistoryException}.</p>
 */
@Service
public class SecurityQueryService {

    public List<Map<String, Object>> actions(BlockStoreInterface store, String tokenId)
            throws BlockStoreException, PrunedHistoryException {
        List<Map<String, Object>> result = new ArrayList<>();
        List<UserData> rows = store.getUserDataListByBlocktype(BlockType.BLOCKTYPE_SECURITY_ACTION.ordinal());
        if (rows == null) {
            return result;
        }
        CanonicalSecurityRowFilter filter = new CanonicalSecurityRowFilter(store);
        for (UserData row : rows) {
            if (row == null || !filter.include(row)) {
                continue;
            }
            try {
                SecurityActionInfo info = new SecurityActionInfo().parse(row.getData());
                if (tokenId == null || tokenId.isEmpty() || tokenId.equals(info.getTokenId())) {
                    result.add(actionMap(info, row));
                }
            } catch (Exception e) {
                // ignore malformed row
            }
        }
        return result;
    }

    public Map<String, Object> action(BlockStoreInterface store, String actionId)
            throws BlockStoreException, PrunedHistoryException {
        List<UserData> rows = store.getUserDataListByBlocktype(BlockType.BLOCKTYPE_SECURITY_ACTION.ordinal());
        if (rows == null) {
            return null;
        }
        CanonicalSecurityRowFilter filter = new CanonicalSecurityRowFilter(store);
        for (UserData row : rows) {
            if (row == null || !filter.include(row)) {
                continue;
            }
            try {
                SecurityActionInfo info = new SecurityActionInfo().parse(row.getData());
                if (actionId.equals(info.computeActionId())) {
                    return actionMap(info, row);
                }
            } catch (Exception e) {
                // ignore malformed row
            }
        }
        return null;
    }

    public List<Map<String, Object>> claims(BlockStoreInterface store, String actionId)
            throws BlockStoreException, PrunedHistoryException {
        List<Map<String, Object>> result = new ArrayList<>();
        List<UserData> rows = store.getUserDataListByBlocktype(BlockType.BLOCKTYPE_SECURITY_CLAIM.ordinal());
        if (rows == null) {
            return result;
        }
        CanonicalSecurityRowFilter filter = new CanonicalSecurityRowFilter(store);
        for (UserData row : rows) {
            if (row == null || !filter.include(row)) {
                continue;
            }
            try {
                SecurityClaimInfo claim = new SecurityClaimInfo().parse(row.getData());
                if (actionId == null || actionId.equals(claim.getActionId())) {
                    result.add(claimMap(claim, row));
                }
            } catch (Exception e) {
                // ignore malformed row
            }
        }
        return result;
    }

    public SecuritySnapshot snapshot(BlockStoreInterface store, String actionId) throws BlockStoreException {
        return OrderBlockStore.of(store).getSecuritySnapshot(actionId);
    }

    public List<SecurityEntitlement> entitlements(BlockStoreInterface store, String actionId)
            throws BlockStoreException {
        return OrderBlockStore.of(store).getSecurityEntitlements(actionId);
    }

    public Map<String, Object> supply(BlockStoreInterface store, String tokenId) throws Exception {
        BigInteger total = BigInteger.ZERO;
        for (UTXO utxo : store.getOpenAllOutputs(tokenId)) {
            if (utxo.getValue() != null) {
                total = total.add(utxo.getValue().getValue());
            }
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("tokenid", tokenId);
        map.put("supply", total.toString());
        return map;
    }

    private Map<String, Object> actionMap(SecurityActionInfo info, UserData row) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("actionid", info.computeActionId());
        map.put("blockhash", row.getBlockhash().toString());
        map.put("actiontype", info.getActionType());
        map.put("assetclass", info.getAssetClass());
        map.put("tokenid", info.getTokenId());
        map.put("sequence", info.getSequence());
        map.put("recordchainlength", info.getRecordChainlength());
        map.put("exchainlength", info.getExChainlength());
        map.put("paychainlength", info.getPayChainlength());
        map.put("entitlementroot", info.getEntitlementRoot());
        map.put("entitlementtotal", info.getEntitlementTotal().toString());
        map.put("payouttokenid", info.getPayoutTokenId());
        map.put("payoutpool", info.getPayoutPool().toString());
        map.put("successortokenid", info.getSuccessorTokenId());
        return map;
    }

    private Map<String, Object> claimMap(SecurityClaimInfo claim, UserData row) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("blockhash", row.getBlockhash().toString());
        map.put("actionid", claim.getActionId());
        map.put("claimtype", claim.getClaimType());
        map.put("addresshash", claim.getAddressHash());
        map.put("amount", claim.getAmount().toString());
        map.put("payouttokenid", claim.getPayoutTokenId());
        map.put("payoutamount", claim.getPayoutAmount().toString());
        map.put("nullifier", claim.computeNullifier());
        return map;
    }
}
