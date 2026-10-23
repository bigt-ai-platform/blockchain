package net.bigtangle.server.service;

import jakarta.annotation.PostConstruct;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import net.bigtangle.core.StakeRecord;
import net.bigtangle.core.Utils;
import net.bigtangle.core.ValidatorPubkeyIndex;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.store.BlockStoreInterface;

/**
 * Backs {@link ValidatorPubkeyIndex} with the store: every validator key ever
 * deposited is kept in pos_state, so compact beacons still decode after the
 * validator has withdrawn.
 */
@Component
public class ValidatorPubkeyStore {

    static final String SERVICE = "valkey";
    static final String BLS_SERVICE = "valbls";

    private static final Logger log = LoggerFactory.getLogger(ValidatorPubkeyStore.class);

    @Autowired
    private StoreService storeService;

    @PostConstruct
    public void init() {
        ValidatorPubkeyIndex.setFallback(this::lookup);
        ValidatorPubkeyIndex.setBlsFallback(this::lookupBls);
    }

    public static void remember(byte[] pubkey, byte[] blsPubkey, BlockStoreInterface store) throws BlockStoreException {
        ValidatorPubkeyIndex.register(pubkey);
        String key = Utils.HEX.encode(Utils.sha256hash160(pubkey));
        if (store.getPosState(SERVICE, key) == null) {
            store.savePosState(SERVICE, key, pubkey);
        }
        if (blsPubkey != null) {
            ValidatorPubkeyIndex.registerBls(pubkey, blsPubkey);
            if (store.getPosState(BLS_SERVICE, key) == null) {
                store.savePosState(BLS_SERVICE, key, blsPubkey);
            }
        }
    }

    private byte[] lookupBls(byte[] hash160) {
        BlockStoreInterface store = null;
        try {
            store = storeService.getStore();
            byte[] bls = store.getPosState(BLS_SERVICE, Utils.HEX.encode(hash160));
            if (bls != null) {
                return bls;
            }
            for (StakeRecord s : store.getAllStakeDeposits()) {
                if (s.getBlsPubkey() != null && java.util.Arrays.equals(Utils.sha256hash160(s.getPubkey()), hash160)) {
                    remember(s.getPubkey(), s.getBlsPubkey(), store);
                    return s.getBlsPubkey();
                }
            }
        } catch (Exception e) {
            log.warn("validator BLS key lookup failed for {}: {}", Utils.HEX.encode(hash160), e.getMessage());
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

    private byte[] lookup(byte[] hash160) {
        BlockStoreInterface store = null;
        try {
            store = storeService.getStore();
            byte[] key = store.getPosState(SERVICE, Utils.HEX.encode(hash160));
            if (key != null) {
                return key;
            }
            for (StakeRecord s : store.getAllStakeDeposits()) {
                if (java.util.Arrays.equals(Utils.sha256hash160(s.getPubkey()), hash160)) {
                    remember(s.getPubkey(), s.getBlsPubkey(), store);
                    return s.getPubkey();
                }
            }
        } catch (Exception e) {
            log.warn("validator key lookup failed for {}: {}", Utils.HEX.encode(hash160), e.getMessage());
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
