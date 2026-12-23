package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-22 review R-5: the inactivity-leak finality key must not silently
 * fall back to the evaluation beacon's own hash when the chain-derived freeze
 * position cannot be read. A store read failure is missing chain state and must
 * defer, not pick a node-local cache key.
 */
class LeakFinalityKeyFailureTest {

    @Test
    void aReadFailureWhileDerivingTheFreezeKeyDefers() throws Exception {
        NetworkParameters params = TestParams.get();
        CasperService casper = new CasperService();
        set(casper, "networkParameters", params);

        Block boundary = Block.setBlock7(params, Sha256Hash.of("prev".getBytes()),
                Sha256Hash.of("prev".getBytes()), BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        BlockStoreInterface unreadable = (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if ("get".equals(method.getName())) {
                        throw new BlockStoreException("injected reward-chain read failure");
                    }
                    return defaultReturn(proxy, method, args);
                });

        assertThrows(TransientCheckException.class,
                () -> casper.leakFinalityKey(10L, boundary, unreadable),
                "an unreadable freeze position must abort the leak pass instead of using a local key");
    }

    @Test
    void aNormalDerivationStillUsesTheChainDerivedFreezeBeacon() throws Exception {
        NetworkParameters params = TestParams.get();
        long spe = params.getSlotsPerEpoch();
        CasperService casper = new CasperService();
        set(casper, "networkParameters", params);

        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block previous = beacon(params, genesis, 11 * spe);
        Block boundary = beacon(params, previous, 12 * spe);

        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(boundary.getHash(), boundary);
        blocks.put(previous.getHash(), previous);
        FakeStore fake = new FakeStore(blocks);

        assertEquals("fstate_10_" + previous.getHash(),
                casper.leakFinalityKey(10L, boundary, fake.proxy()),
                "the key names the chain-derived boundary(epoch+1), not the evaluation beacon");
    }

    private static Block beacon(NetworkParameters params, Block parent, long chainlength) throws Exception {
        Block b = Block.createBlock(params, parent, parent);
        b.setBlockType(BlockType.BLOCKTYPE_BEACON);
        RewardInfo ri = new RewardInfo();
        ri.setChainlength(chainlength);
        ri.setPrevRewardHash(parent.getHash());
        ri.setBlocks(new java.util.HashSet<>());
        Transaction tx = new Transaction(params);
        tx.setData(ri.toByteArray());
        b.addTransaction(tx);
        return b;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Class<?> c = target.getClass();
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(target, value);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Object defaultReturn(Object proxy, Method method, Object[] args) {
        switch (method.getName()) {
            case "toString":
                return "test-store";
            case "hashCode":
                return System.identityHashCode(proxy);
            case "equals":
                return proxy == args[0];
            default:
                break;
        }
        Class<?> type = method.getReturnType();
        if (type == boolean.class) {
            return false;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == int.class) {
            return 0;
        }
        return null;
    }

    private static final class FakeStore implements InvocationHandler {
        private final Map<Sha256Hash, Block> blocks;

        FakeStore(Map<Sha256Hash, Block> blocks) {
            this.blocks = blocks;
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(
                    LeakFinalityKeyFailureTest.class.getClassLoader(),
                    new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, Method method, Object[] args) {
            if ("get".equals(method.getName())) {
                return blocks.get(args[0]);
            }
            return defaultReturn(proxy, method, args);
        }
    }
}
