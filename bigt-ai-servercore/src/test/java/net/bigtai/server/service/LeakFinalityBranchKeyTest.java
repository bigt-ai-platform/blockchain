package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-09 review: {@code fstate_<epoch>} was validated only against
 * {@code boundary(epoch)}, which two branches can share while diverging inside
 * the inclusion window. The key now names the epoch's freeze block, or — before
 * the epoch freezes — the evaluation beacon that produced the state.
 */
class LeakFinalityBranchKeyTest {

    @Test
    void differentEvaluationBranchesDoNotShareTheSameFstateKey() throws Exception {
        NetworkParameters params = TestParams.get();
        CasperService casper = new CasperService();
        set(casper, "networkParameters", params);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getRewardChainLength(any())).thenReturn(-1L);
        when(store.get(any())).thenReturn(null);

        Block branchA = Block.setBlock7(params, Sha256Hash.of("a-prev".getBytes()),
                Sha256Hash.of("a-prev".getBytes()), BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Block branchB = Block.setBlock7(params, Sha256Hash.of("b-prev".getBytes()),
                Sha256Hash.of("b-prev".getBytes()), BlockType.BLOCKTYPE_BEACON.name(), 0, 0);

        assertNotEquals(casper.leakFinalityKey(5L, branchA, store),
                casper.leakFinalityKey(5L, branchB, store),
                "two evaluation branches must not share one fstate_<epoch> row");
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
