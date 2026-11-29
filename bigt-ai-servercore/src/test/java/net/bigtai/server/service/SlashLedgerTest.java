package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.store.BlockStoreInterface;

/**
 * The phase-3 evaluation point, as a predicate
 * ({@code plan/l0-consensus-redesign.md} §7).
 *
 * <p>"Slashed" must be answerable for a chain position, not only for "now":
 * otherwise a node that has replayed further rejects a historical EXIT the mesh
 * confirmed (C9), and the same block gets different verdicts on different nodes.
 */
public class SlashLedgerTest {

    /** pos_state-only store: enough for the ledger. */
    private BlockStoreInterface ledgerStore(Map<String, byte[]> rows) {
        return (BlockStoreInterface) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getPosState":
                            return rows.get(args[0] + "/" + args[1]);
                        case "savePosState":
                            rows.put(args[0] + "/" + args[1], (byte[]) args[2]);
                            return null;
                        case "deletePosState":
                            rows.remove(args[0] + "/" + args[1]);
                            return null;
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    public void aSlashAppliesOnlyFromItsOwnChainPositionOnwards() {
        Map<String, byte[]> rows = new HashMap<>();
        BlockStoreInterface store = ledgerStore(rows);
        byte[] validator = utf8("validator-1");

        assertFalse(StakeService.isSlashedAsOf(validator, 100, store),
                "a validator with no ledger row is not slashed at any position");

        StakeService.recordSlashAt(validator, 50, store);

        assertTrue(StakeService.isSlashedAsOf(validator, 50, store), "slashed at the slash position");
        assertTrue(StakeService.isSlashedAsOf(validator, 51, store), "and after it");
        assertFalse(StakeService.isSlashedAsOf(validator, 49, store),
                "C9: a block whose parent predates the slash must still see the validator as unslashed");
    }

    @Test
    public void theEarliestSlashWinsSoReplayIsOrderIndependent() {
        Map<String, byte[]> rows = new HashMap<>();
        BlockStoreInterface store = ledgerStore(rows);
        byte[] validator = utf8("validator-2");

        // Applied out of order: the later slash is recorded first.
        StakeService.recordSlashAt(validator, 80, store);
        StakeService.recordSlashAt(validator, 40, store);

        assertTrue(StakeService.isSlashedAsOf(validator, 40, store),
                "the earlier slash must win regardless of application order");
        assertFalse(StakeService.isSlashedAsOf(validator, 39, store));
    }

    @Test
    public void unknownPositionsAndKeysNeverClaimASlash() {
        BlockStoreInterface store = ledgerStore(new HashMap<>());
        assertFalse(StakeService.isSlashedAsOf(null, 10, store));
        assertFalse(StakeService.isSlashedAsOf(utf8("v"), -1, store));
        // Recording with an unknown position must not create a row that would
        // then claim a slash at position 0.
        StakeService.recordSlashAt(utf8("v"), -1, store);
        assertFalse(StakeService.isSlashedAsOf(utf8("v"), 0, store));
    }
}
