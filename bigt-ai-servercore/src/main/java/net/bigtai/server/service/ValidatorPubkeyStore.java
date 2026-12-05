package net.bigtai.server.service;

import jakarta.annotation.PostConstruct;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import net.bigtai.core.StakeRecord;
import net.bigtai.core.Utils;
import net.bigtai.core.ValidatorPubkeyIndex;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.store.BlockStoreInterface;

/**
 * Backs {@link ValidatorPubkeyIndex} with the store: every validator key ever
 * deposited is kept in pos_state, so compact beacons still decode after the
 * validator has withdrawn.
 */
@Component
public class ValidatorPubkeyStore {

    static final String SERVICE = "valkey";

    private static final Logger log = LoggerFactory.getLogger(ValidatorPubkeyStore.class);

    @Autowired
    private StoreService storeService;

    @PostConstruct
    public void init() {
        ValidatorPubkeyIndex.setFallback(this::lookup);
    }

    public static void remember(byte[] pubkey, BlockStoreInterface store) throws BlockStoreException {
        ValidatorPubkeyIndex.register(pubkey);
        String key = Utils.HEX.encode(Utils.sha256hash160(pubkey));
        if (store.getPosState(SERVICE, key) == null) {
            store.savePosState(SERVICE, key, pubkey);
        }
    }

    /**
     * Scan the confirmed-STAKE ledger for a stored STAKE block whose deposit
     * pubkey hashes to {@code hash160}. Pure block content, so it resolves keys
     * for a branch this node never applied. A store failure throws
     * {@link net.bigtai.core.PubkeyLookupException} (defer), never null.
     */
    static byte[] lookupConfirmedStakeKey(BlockStoreInterface store, byte[] hash160) throws Exception {
        for (String key : store.getPosStateKeysByServicePrefix(
                StakeService.STAKE_CONFIRMATION_SERVICE, "")) {
            int sep = key.indexOf(':');
            String hex = sep > 0 ? key.substring(0, sep) : key;
            net.bigtai.core.Sha256Hash stakeHash;
            try {
                stakeHash = net.bigtai.core.Sha256Hash.wrap(hex);
            } catch (Exception ignore) {
                continue;
            }
            net.bigtai.core.Block block = store.get(stakeHash);
            if (block == null || block.getBlockType() != net.bigtai.core.BlockType.BLOCKTYPE_STAKE
                    || block.getTransactions() == null || block.getTransactions().isEmpty()
                    || block.getTransactions().get(0).getData() == null) {
                continue;
            }
            byte[][] parts = StakeService.parseStakeDepositData(block.getTransactions().get(0).getData());
            if (parts.length > 0 && parts[0] != null
                    && java.util.Arrays.equals(Utils.sha256hash160(parts[0]), hash160)) {
                return parts[0];
            }
        }
        return null;
    }

    private byte[] lookup(byte[] hash160) {
        BlockStoreInterface store = null;
        try {
            store = storeService.getStore();
            byte[] key = store.getPosState(SERVICE, Utils.HEX.encode(hash160));
            if (key != null) {
                return key;
            }
            for (StakeRecord s : store.getAllStakeDeposits()) {
                if (s.isRefundLock()) {
                    continue;
                }
                if (java.util.Arrays.equals(Utils.sha256hash160(s.getPubkey()), hash160)) {
                    remember(s.getPubkey(), store);
                    return s.getPubkey();
                }
            }
            // VAL-4/H7 (review 2026-12-05): a node that never APPLIED a branch
            // still holds that branch's confirmed STAKE blocks. Resolve the
            // attester key from the branch-keyed confirmation ledger, so the
            // local stake table is not the source of truth for identity.
            byte[] fromLedger = lookupConfirmedStakeKey(store, hash160);
            if (fromLedger != null) {
                remember(fromLedger, store);
                return fromLedger;
            }
        } catch (net.bigtai.core.PubkeyLookupException e) {
            throw e;
        } catch (Exception e) {
            log.warn("validator key lookup failed for {}: {}", Utils.HEX.encode(hash160), e.getMessage());
            // VAL-4 (review 2026-12-05): a failed lookup is not "unknown key".
            // The index must not memoize it as a miss; the caller defers.
            throw new net.bigtai.core.PubkeyLookupException(
                    "validator key lookup failed for " + Utils.HEX.encode(hash160), e);
        } finally {
            if (store != null) {
                try {
                    store.close();
                } catch (Exception ignored) {
                    // connection already released
                }
            }
        }
        return null;
    }
}
