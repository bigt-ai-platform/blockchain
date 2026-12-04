package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * H5 (2026-12-09 review): the churn cap counted confirmation-ledger rows by
 * their confirming position. Stakes in one batch counted each other, exits
 * could be counted twice, and a block deferred into a later epoch was not
 * counted there at all. Count applied transitions for the APPLY epoch instead.
 */
class ChurnCountsAppliedTransitionsTest {

    @Test
    void confirmationLedgerRowsAreNotAppliedTransitions() {
        NetworkParameters params = TestParams.get();
        long spe = params.getSlotsPerEpoch();
        long epoch = 7L;
        Block stake = block(params, "churn-self", BlockType.BLOCKTYPE_STAKE);

        Map<String, byte[]> state = new HashMap<>();
        // The old counting source: confirmation rows at the epoch's position.
        state.put("stakeconf/aa:bb", String.valueOf(epoch * spe).getBytes(StandardCharsets.UTF_8));
        state.put("exitledger/cc:dd", String.valueOf(epoch * spe).getBytes(StandardCharsets.UTF_8));

        assertEquals(0, PosTransitionService.churnUsedByOthers(stake, epoch, spe, store(state)),
                "confirmation-ledger rows are not applied transitions");
    }

    @Test
    void appliedTransitionsForTheApplyEpochAreCountedOnce() {
        NetworkParameters params = TestParams.get();
        long spe = params.getSlotsPerEpoch();
        long epoch = 7L;
        Block self = block(params, "churn-self", BlockType.BLOCKTYPE_STAKE);
        Block other1 = block(params, "churn-1", BlockType.BLOCKTYPE_STAKE);
        Block other2 = block(params, "churn-2", BlockType.BLOCKTYPE_STAKE);
        Block later = block(params, "churn-3", BlockType.BLOCKTYPE_STAKE);
        Block exit = block(params, "churn-exit", BlockType.BLOCKTYPE_EXIT);

        Map<String, byte[]> state = new HashMap<>();
        state.put("postx/x_" + self.getHash(), (BlockType.BLOCKTYPE_STAKE.name() + "|" + epoch).getBytes(StandardCharsets.UTF_8));
        state.put("postx/x_" + other1.getHash(), (BlockType.BLOCKTYPE_STAKE.name() + "|" + epoch).getBytes(StandardCharsets.UTF_8));
        state.put("postx/x_" + other2.getHash(), (BlockType.BLOCKTYPE_STAKE.name() + "|" + epoch).getBytes(StandardCharsets.UTF_8));
        // A different apply epoch, a different block type, and a legacy marker
        // with no epoch must not count.
        state.put("postx/x_" + later.getHash(), (BlockType.BLOCKTYPE_STAKE.name() + "|" + (epoch + 1)).getBytes(StandardCharsets.UTF_8));
        state.put("postx/x_" + exit.getHash(), (BlockType.BLOCKTYPE_EXIT.name() + "|" + epoch).getBytes(StandardCharsets.UTF_8));
        state.put("postx/x_" + block(params, "churn-legacy", BlockType.BLOCKTYPE_STAKE).getHash(),
                BlockType.BLOCKTYPE_STAKE.name().getBytes(StandardCharsets.UTF_8));

        assertEquals(2, PosTransitionService.churnUsedByOthers(self, epoch, spe, store(state)),
                "only applied STAKE transitions for THIS apply epoch count, excluding self");
    }

    private static Block block(NetworkParameters params, String label, BlockType type) {
        Sha256Hash hash = Sha256Hash.of(label.getBytes(StandardCharsets.UTF_8));
        return Block.setBlock7(params, hash, hash, type.name(), 0, 0);
    }

    private static BlockStoreInterface store(Map<String, byte[]> state) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                ChurnCountsAppliedTransitionsTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getPosStateByServicePrefix":
                            return new HashMap<>(state);
                        case "toString":
                            return "churn-store";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            if (method.getReturnType() == boolean.class) {
                                return false;
                            }
                            if (method.getReturnType() == long.class) {
                                return 0L;
                            }
                            return null;
                    }
                });
    }
}
