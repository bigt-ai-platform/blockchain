package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.Utils;
import net.bigtai.params.MainNetParams;

/**
 * Regression guard for the L0 vault balance lookup: a multisig vault pays a
 * P2SH script, so {@code getBalances} must be keyed on the hash160 of that
 * script. Keying on a member key's hash160 (the old behaviour) found nothing
 * and silently skipped every peg-in.
 */
public class VaultBalanceKeyTest {

    @Test
    public void multisigVaultUsesTheP2shScriptHash() throws Exception {
        PQKey k1 = PQKey.createNew();
        PQKey k2 = PQKey.createNew();

        BridgeConfiguration cfg = new BridgeConfiguration();
        cfg.setVaultPubKeyHexList(List.of(Utils.HEX.encode(k1.getPubKey()), Utils.HEX.encode(k2.getPubKey())));
        cfg.setVaultM(1);

        BridgeService svc = new BridgeService();
        set(svc, "bridgeConfiguration", cfg);
        set(svc, "networkParameters", new MainNetParams());

        assertArrayEquals(svc.vaultScript().getPubKeyHash(),
                svc.vaultBalanceKeyHash160(),
                "multisig balance lookup must use the P2SH script hash");
        assertFalse(Arrays.equals(Utils.sha256hash160(k1.getPubKey()), svc.vaultBalanceKeyHash160()),
                "a member key hash must not be used for a multisig vault");
    }

    @Test
    public void singleKeyVaultUsesTheKeyHash() throws Exception {
        PQKey key = PQKey.createNew();

        BridgeConfiguration cfg = new BridgeConfiguration();
        cfg.setVaultPubKeyHex(Utils.HEX.encode(key.getPubKey()));

        BridgeService svc = new BridgeService();
        set(svc, "bridgeConfiguration", cfg);
        set(svc, "networkParameters", new MainNetParams());

        assertArrayEquals(Utils.sha256hash160(key.getPubKey()), svc.vaultBalanceKeyHash160());
    }

    private static void set(Object target, String field, Object value) throws Exception {
        Field f = BridgeService.class.getDeclaredField(field);
        f.setAccessible(true);
        f.set(target, value);
    }
}
