package net.bigtangle.server.security;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import net.bigtangle.core.SecurityActionInfo;
import net.bigtangle.core.SecurityActionCalculator;
import net.bigtangle.core.SecurityEntitlement;
import net.bigtangle.core.SecurityMerkle;
import net.bigtangle.core.SecuritySnapshot;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.Token;
import net.bigtangle.core.UTXO;
import net.bigtangle.core.Utils;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.store.BlockStoreInterface;
import net.bigtangle.utils.Json;
import org.springframework.stereotype.Service;

/**
 * Builds the holder snapshot and Merkle entitlement set for a corporate action
 * using the as-of output query.
 */
@Service
public class SecuritySnapshotService {

    public SecuritySnapshot build(BlockStoreInterface store, SecurityActionInfo action, Sha256Hash blockHash)
            throws Exception {
        List<UTXO> outputs = store.getOutputsAsOf(action.getTokenId(), action.getRecordChainlength());
        return build(store, action, outputs, blockHash);
    }

    public SecuritySnapshot build(BlockStoreInterface store, SecurityActionInfo action, List<UTXO> outputs,
            Sha256Hash blockHash) throws Exception {
        Map<String, BigInteger> balances = new TreeMap<>();
        for (UTXO utxo : outputs) {
            if (utxo == null || utxo.getValue() == null || utxo.getValue().getValue().signum() <= 0) {
                continue;
            }
            String address = utxo.getAddress();
            if (address == null || address.isEmpty()) {
                continue;
            }
            balances.merge(address, utxo.getValue().getValue(), BigInteger::add);
        }

        List<HolderLeaf> holders = new ArrayList<>();
        String actionId = action.computeActionId();
        Token token = SecurityActionSupport.latestToken(store, action.getTokenId());
        for (Map.Entry<String, BigInteger> e : balances.entrySet()) {
            String addressHash = SecurityActionSupport.addressHash(e.getKey());
            if (addressHash == null) {
                continue;
            }
            BigInteger entitlement = SecurityActionCalculator.entitlement(token, action, e.getValue());
            if (entitlement.signum() <= 0) {
                continue;
            }
            holders.add(new HolderLeaf(e.getKey(), addressHash, entitlement,
                    SecurityMerkle.leafHash(actionId, addressHash, entitlement)));
        }
        holders.sort(Comparator.comparing(h -> h.leaf.toString()));

        List<Sha256Hash> leaves = new ArrayList<>(holders.size());
        BigInteger total = BigInteger.ZERO;
        for (HolderLeaf h : holders) {
            leaves.add(h.leaf);
            total = total.add(h.amount);
        }
        SecurityMerkle.Tree tree = SecurityMerkle.tree(leaves);
        if (action.getEntitlementTotal() != null && action.getEntitlementTotal().signum() > 0
                && total.compareTo(action.getEntitlementTotal()) != 0) {
            throw new IllegalStateException("snapshot total " + total + " != declared "
                    + action.getEntitlementTotal());
        }

        SecuritySnapshot snapshot = new SecuritySnapshot();
        snapshot.setActionId(actionId);
        snapshot.setTokenId(action.getTokenId());
        snapshot.setRecordChainlength(action.getRecordChainlength());
        snapshot.setBlockHash(blockHash);
        snapshot.setHolderCount(holders.size());
        snapshot.setTotalAmount(total);
        snapshot.setMerkleRoot(Utils.HEX.encode(tree.root().getBytes()));
        snapshot.setCreatedTime(System.currentTimeMillis() / 1000);

        List<SecurityEntitlement> entitlements = new ArrayList<>(holders.size());
        for (int i = 0; i < holders.size(); i++) {
            HolderLeaf h = holders.get(i);
            SecurityEntitlement e = new SecurityEntitlement();
            e.setActionId(actionId);
            e.setAddressHash(h.addressHash);
            e.setAddress(h.address);
            e.setAmount(h.amount);
            e.setProof(Json.jsonmapper().writeValueAsString(tree.proof(i)));
            entitlements.add(e);
        }
        store.insertSecuritySnapshot(snapshot);
        store.insertSecurityEntitlements(entitlements);
        return snapshot;
    }

    private static final class HolderLeaf {
        final String address;
        final String addressHash;
        final BigInteger amount;
        final Sha256Hash leaf;

        HolderLeaf(String address, String addressHash, BigInteger amount, Sha256Hash leaf) {
            this.address = address;
            this.addressHash = addressHash;
            this.amount = amount;
            this.leaf = leaf;
        }
    }
}
