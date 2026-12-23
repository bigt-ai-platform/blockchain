package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-22 review R-6: the beacon time-window check must distinguish
 * missing chain state (a parent this node does not have yet, which defers)
 * from a malformed reward header (a deterministic rejection). A malformed
 * parent header used to make {@code rewardParentBlock} return {@code null},
 * which the window check treated as "missing" and failed open.
 */
class BeaconTimeWindowMalformedParentTest {

    @Test
    void aMalformedRewardHeaderRejectsInsteadOfFailingOpen() throws Exception {
        BootstrapWindowTestSupport s = new BootstrapWindowTestSupport();
        Block malformed = Block.createBlock(s.params, s.genesis, s.genesis);
        malformed.setTime(1_700_000_000L);
        malformed.setBlockType(BlockType.BLOCKTYPE_BEACON);
        Transaction reward = new Transaction(s.params);
        reward.setData("not-a-reward-info".getBytes(StandardCharsets.UTF_8));
        malformed.addTransaction(reward);
        malformed.addTransaction(SlotDataCodec.toTransaction(s.params,
                new SlotData(2L, 0L, 0, s.genesis.getHash())));

        assertFalse(windowValid(s.check(), malformed, s.store()),
                "a beacon with a malformed reward header must not pass the time window");
    }

    @Test
    void aMissingRewardParentDefersInsteadOfRejecting() throws Exception {
        BootstrapWindowTestSupport s = new BootstrapWindowTestSupport();
        Block child = Block.createBlock(s.params, s.genesis, s.genesis);
        child.setTime(1_700_000_000L);
        child.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(1L);
        ri.setPrevRewardHash(Sha256Hash.of("not-local-yet".getBytes(StandardCharsets.UTF_8)));
        ri.setBlocks(new HashSet<>());
        Transaction reward = new Transaction(s.params);
        reward.setData(ri.toByteArray());
        child.addTransaction(reward);
        child.addTransaction(SlotDataCodec.toTransaction(s.params,
                new SlotData(2L, 0L, 0, s.genesis.getHash())));

        java.lang.reflect.Method m = ServiceBaseCheck.class.getDeclaredMethod(
                "beaconTimeWindowValid", Block.class, SlotData.class, BlockStoreInterface.class);
        m.setAccessible(true);
        java.lang.reflect.InvocationTargetException thrown =
                org.junit.jupiter.api.Assertions.assertThrows(java.lang.reflect.InvocationTargetException.class,
                        () -> m.invoke(s.check(), child, SlotDataCodec.of(child), s.store()));
        org.junit.jupiter.api.Assertions.assertInstanceOf(TransientCheckException.class,
                thrown.getCause(),
                "a parent this node does not have yet is a deferred dependency, not a rejection");
    }

    @Test
    void theFirstBeaconAfterGenesisHasNoSignedSlotAnchor() throws Exception {
        BootstrapWindowTestSupport s = new BootstrapWindowTestSupport();
        Block first = s.beacon(s.genesis, 2L, 1L, 0);
        assertTrue(windowValid(s.check(), first, s.store()),
                "genesis carries no SlotData, so the first beacon only gets the timestamp rules");
    }

    private static boolean windowValid(ServiceBaseCheck check, Block beacon, BlockStoreInterface store)
            throws Exception {
        Method m = ServiceBaseCheck.class.getDeclaredMethod("beaconTimeWindowValid", Block.class, SlotData.class,
                BlockStoreInterface.class);
        m.setAccessible(true);
        return (boolean) m.invoke(check, beacon, SlotDataCodec.of(beacon), store);
    }
}
