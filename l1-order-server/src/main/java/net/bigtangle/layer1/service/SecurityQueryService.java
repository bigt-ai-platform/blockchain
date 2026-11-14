package net.bigtangle.layer1.service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import net.bigtangle.core.BlockType;
import net.bigtangle.core.SecurityActionInfo;
import net.bigtangle.core.SecurityClaimInfo;
import net.bigtangle.core.SecurityEntitlement;
import net.bigtangle.core.SecuritySnapshot;
import net.bigtangle.l1.order.store.OrderBlockStore;
import net.bigtangle.core.UserData;
import net.bigtangle.core.UTXO;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.store.BlockStoreInterface;

/**
 * Read-only security queries for the L1-order API. Actions/claims are stored as
 * UserData rows; snapshots/entitlements are projected into security_* tables.
 */
@Service
public class SecurityQueryService {

    public List<Map<String, Object>> actions(BlockStoreInterface store, String tokenId) throws BlockStoreException {
        List<Map<String, Object>> result = new ArrayList<>();
        for (UserData row : store.getUserDataListByBlocktype(BlockType.BLOCKTYPE_SECURITY_ACTION.ordinal())) {
            if (row.getBlockhash() == null || !store.isBlockConfirmed(row.getBlockhash())) {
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

    public Map<String, Object> action(BlockStoreInterface store, String actionId) throws BlockStoreException {
        for (UserData row : store.getUserDataListByBlocktype(BlockType.BLOCKTYPE_SECURITY_ACTION.ordinal())) {
            if (row.getBlockhash() == null || !store.isBlockConfirmed(row.getBlockhash())) {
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

    public List<Map<String, Object>> claims(BlockStoreInterface store, String actionId) throws BlockStoreException {
        List<Map<String, Object>> result = new ArrayList<>();
        for (UserData row : store.getUserDataListByBlocktype(BlockType.BLOCKTYPE_SECURITY_CLAIM.ordinal())) {
            if (row.getBlockhash() == null || !store.isBlockConfirmed(row.getBlockhash())) {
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
