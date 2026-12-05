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
            // VAL-4: confirmed STAKE keys are indexed at confirmation
            // (PosTransitionService), so no per-miss ledger scan runs here.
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
