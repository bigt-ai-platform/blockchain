package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.lang.reflect.Proxy;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.VaultRecord;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-20 review item 23: the peg-in replay guard queried L0's OWN chain id
 * while the vault record is saved under the L1 DESTINATION id. The guard never
 * matched, so a re-submitted peg-in saved a second competing fee-free block
 * before the vault insert failed.
 */
class PegInReplayGuardChainIdTest {

    @Test
    void theGuardLooksUnderTheDestinationChainId() throws Exception {
        Sha256Hash lockBlock = Sha256Hash.of("lock-block".getBytes());
        VaultRecord record = new VaultRecord("SOCIAL", lockBlock, 0,
                Sha256Hash.of("l1-block".getBytes()), 1_000L, "00", "dest", false);

        BlockStoreInterface store = (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if ("getVaultUTXOsByChainId".equals(method.getName())) {
                        return "SOCIAL".equals(args[0]) ? List.of(record) : List.of();
                    }
                    if ("get".equals(method.getName())) {
                        return Block.setBlock7(new TestParams(), lockBlock, lockBlock,
                                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
                    }
                    if ("isBlockConfirmed".equals(method.getName())) {
                        return true;
                    }
                    if ("toString".equals(method.getName())) {
                        return "VaultStore";
                    }
                    if ("hashCode".equals(method.getName())) {
                        return System.identityHashCode(proxy);
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == args[0];
                    }
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == long.class) {
                        return -1L;
                    }
                    if (method.getReturnType() == int.class) {
                        return 0;
                    }
                    return null;
                });

        BridgeService bridge = new BridgeService();

        assertTrue(bridge.vaultExists(store, "SOCIAL", lockBlock, 0),
                "the record is keyed by the L1 destination id");
        assertFalse(bridge.vaultExists(store, "L0", lockBlock, 0),
                "querying L0's own id is exactly the bug");
    }
}
