package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashSet;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.Transaction;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.SlotService;
import net.bigtai.store.BlockStoreInterface;

/**
 * L0-4: the beacon time window is a consensus rule, so its bounds come from
 * the network parameters, never from a node's pos.slotIntervalMs or
 * pos.maxClockSkewMs. Two nodes with different local settings used to
 * disagree on whether the same beacon was valid.
 */
class BeaconTimeWindowConsensusTest {

    private Long savedInterval;
    private Long savedSkew;

    @AfterEach
    void restoreClockConfiguration() throws Exception {
        if (savedInterval != null) {
            setStatic("CONFIGURED_SLOT_INTERVAL_MS", savedInterval);
            setStatic("CONFIGURED_MAX_CLOCK_SKEW_MS", savedSkew);
        }
    }

    @Test
    void theWindowIgnoresTheNodesLocalClockSettings() throws Exception {
        BootstrapWindowTestSupport s = new BootstrapWindowTestSupport();
        BlockStoreInterface store = s.store();
        long parentTime = 1_700_000_000L;
        Block parent = beacon(s, s.genesis, 10, 1, parentTime);

        // A node configured with a 1 s slot and no skew: the old window would be
        // parent + 1 s + 1 s for one slot.
        savedInterval = SlotService.configuredSlotIntervalMs();
        savedSkew = SlotService.configuredMaxClockSkewMs();
        setStatic("CONFIGURED_SLOT_INTERVAL_MS", 1_000L);
        setStatic("CONFIGURED_MAX_CLOCK_SKEW_MS", 0L);

        long period = s.params.getMaxSlotIntervalMs() / 1000;
        long skew = s.params.getBeaconClockSkewMs() / 1000;
        Block inside = beacon(s, parent, 11, 2, parentTime + period + skew);
        Block outside = beacon(s, parent, 11, 3, parentTime + period + skew + 1);

        ServiceBaseCheck check = s.check();
        assertTrue(windowValid(check, inside, store), "the network window admits an honest one-slot beacon");
        assertFalse(windowValid(check, outside, store), "and still bounds it, independent of local settings");
    }

    @Test
    void aWindowReadFailureDefersInsteadOfRejecting() throws Exception {
        // VAL-N3 (2026-12-11 review): a store failure while reading the reward
        // parent used to be swallowed into `false`, so one node permanently
        // rejected a beacon every other node accepted.
        BootstrapWindowTestSupport s = new BootstrapWindowTestSupport();
        long parentTime = 1_700_000_000L;
        Block parent = beacon(s, s.genesis, 10, 1, parentTime);
        Block child = beacon(s, parent, 11, 2, parentTime + 1);
        BlockStoreInterface failing = storeThatThrowsOnGet();

        InvocationTargetException thrown = assertThrows(InvocationTargetException.class,
                () -> windowValid(s.check(), child, failing));
        assertTrue(thrown.getCause() instanceof TransientCheckException,
                "a read failure must surface as a deferral, not a false verdict");
    }

    private static BlockStoreInterface storeThatThrowsOnGet() {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                BeaconTimeWindowConsensusTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if (method.getName().equals("get")) {
                        throw new net.bigtai.exception.BlockStoreException("injected read failure");
                    }
                    if (method.getName().equals("toString")) {
                        return "failing-store";
                    }
                    if (method.getName().equals("hashCode")) {
                        return System.identityHashCode(proxy);
                    }
                    if (method.getName().equals("equals")) {
                        return proxy == args[0];
                    }
                    return null;
                });
    }

    private static Block beacon(BootstrapWindowTestSupport s, Block parent, long slot, long chainlength,
            long timeSeconds) throws Exception {
        Block b = Block.createBlock(s.params, parent, parent);
        b.setTime(timeSeconds);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new HashSet<>());
        Transaction rtx = new Transaction(s.params);
        rtx.setData(ri.toByteArray());
        b.addTransaction(rtx);
        b.addTransaction(SlotDataCodec.toTransaction(s.params,
                new SlotData(slot, slot / s.spe, (int) chainlength, parent.getHash())));
        s.blocks.put(b.getHash(), b);
        return b;
    }

    private static boolean windowValid(ServiceBaseCheck check, Block beacon, BlockStoreInterface store)
            throws Exception {
        Method m = ServiceBaseCheck.class.getDeclaredMethod("beaconTimeWindowValid", Block.class, SlotData.class,
                BlockStoreInterface.class);
        m.setAccessible(true);
        return (boolean) m.invoke(check, beacon, SlotDataCodec.of(beacon), store);
    }

    private static void setStatic(String name, long value) throws Exception {
        Field f = SlotService.class.getDeclaredField(name);
        f.setAccessible(true);
        f.setLong(null, value);
    }
}
