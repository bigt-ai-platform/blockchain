package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * STK-N2 (2026-12-11 review): the save path defers the refund/reporter mint to
 * confirmation so the correlated penalty can be computed at the confirming
 * position. The persisted progress record therefore carries whether the rewards
 * were already minted. A two-field record predates that lifecycle: on the fresh
 * chain it cannot occur, so it is an error rather than "already minted".
 */
class SlashProgressDeferredTest {

    @Test
    void aDeferredSaveIsNotMarkedMinted() throws Exception {
        NetworkParameters params = TestParams.get();
        Block slashing = block(params);
        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = store(pos);

        Object progress = save(slashing, BigInteger.valueOf(100), BigInteger.ZERO, false, store);
        assertFalse(minted(progress), "the deferred save must not claim the rewards were minted");
        assertTrue(new String(pos.get(slashing.getHash().toString()), StandardCharsets.UTF_8)
                        .endsWith("|false"),
                "the persisted record carries the deferred mark");
    }

    @Test
    void aLegacyTwoFieldRecordIsAnErrorNotAlreadyMinted() throws Exception {
        NetworkParameters params = TestParams.get();
        Block slashing = block(params);
        Map<String, byte[]> pos = new HashMap<>();
        pos.put(slashing.getHash().toString(), "100|16".getBytes(StandardCharsets.UTF_8));

        java.lang.reflect.InvocationTargetException thrown = assertThrows(
                java.lang.reflect.InvocationTargetException.class,
                () -> read(slashing, store(pos)));
        assertTrue(thrown.getCause() instanceof net.bigtai.server.data.TransientCheckException,
                "a two-field row must not silently suppress the deferred mint");
    }

    private static Block block(NetworkParameters params) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_SLASHING);
        b.setHeight(1);
        return b;
    }

    private static Object save(Block block, BigInteger seized, BigInteger penalty, boolean minted,
            BlockStoreInterface store) throws Exception {
        Method m = StakeService.class.getDeclaredMethod("saveSlashProgress", Block.class,
                BigInteger.class, BigInteger.class, boolean.class, BlockStoreInterface.class);
        m.setAccessible(true);
        return m.invoke(null, block, seized, penalty, minted, store);
    }

    private static Object read(Block block, BlockStoreInterface store) throws Exception {
        Method m = StakeService.class.getDeclaredMethod("readSlashProgress", Block.class,
                BlockStoreInterface.class);
        m.setAccessible(true);
        return m.invoke(null, block, store);
    }

    private static boolean minted(Object progress) throws Exception {
        Method m = progress.getClass().getDeclaredMethod("minted");
        m.setAccessible(true);
        return (boolean) m.invoke(progress);
    }

    private static Object field(Object progress, String name) throws Exception {
        Method m = progress.getClass().getDeclaredMethod(name);
        m.setAccessible(true);
        return m.invoke(progress);
    }

    private static BlockStoreInterface store(Map<String, byte[]> pos) {
        return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                SlashProgressDeferredTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getPosState":
                            return pos.get((String) args[1]);
                        case "savePosState":
                            pos.put((String) args[1], (byte[]) args[2]);
                            return null;
                        case "toString":
                            return "slash-progress-store";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            if (method.getReturnType() == boolean.class) {
                                return false;
                            }
                            if (method.getReturnType() == long.class) {
                                return -1L;
                            }
                            return null;
                    }
                });
    }
}
