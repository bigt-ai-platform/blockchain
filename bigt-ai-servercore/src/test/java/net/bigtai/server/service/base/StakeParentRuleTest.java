package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.store.BlockStoreInterface;

/**
 * K4 (2026-12-07 review): a STAKE deposit is only well-defined against a BEACON
 * (or genesis) parent.
 *
 * <p>With any other parent {@code stakeRecordFromBlock} collapsed the deposit
 * epoch to 0 and the per-epoch churn cap was skipped, so two nodes could derive
 * different validator sets for one block. EXIT and SLASHING already require a
 * beacon parent; STAKE must too.
 */
class StakeParentRuleTest {

    private NetworkParameters params;
    private ServiceBaseCheck check;
    private Method method;

    @BeforeEach
    void setUp() throws Exception {
        params = TestParams.get();
        check = new ServiceBaseCheck(mock(ServerConfiguration.class), params, null, null);
        method = ServiceBaseCheck.class.getDeclaredMethod("checkStakeDepositSolidity",
                Block.class, boolean.class, BlockStoreInterface.class);
        method.setAccessible(true);
    }

    @Test
    void aStakeBlockOnATransferParentIsInvalid() throws Exception {
        Block parent = block(BlockType.BLOCKTYPE_TRANSFER, Sha256Hash.of("p".getBytes()));
        Block stake = stakeOn(parent);

        Throwable thrown = invoke(stake, storeReturning(parent));
        assertTrue(thrown instanceof BlockStoreException,
                "a non-beacon parent must be a validation failure, got " + thrown);
        assertTrue(thrown.getMessage().contains("parent is not a beacon"),
                "the rejection must name the parent rule: " + thrown.getMessage());
    }

    @Test
    void aStakeBlockOnABeaconParentPassesTheParentRule() throws Exception {
        Block parent = block(BlockType.BLOCKTYPE_BEACON, Sha256Hash.of("p".getBytes()));
        Block stake = stakeOn(parent);

        Throwable thrown = invoke(stake, storeReturning(parent));
        // It proceeds to the structural STAKE check (this test's tx is not a
        // deposit), which proves the parent gate did not fire.
        assertTrue(thrown == null || !thrown.getMessage().contains("parent is not a beacon"),
                "a beacon parent must pass the parent gate, got " + thrown);
    }

    @Test
    void anUnreadableParentIsRetryable() throws Exception {
        Block parent = block(BlockType.BLOCKTYPE_BEACON, Sha256Hash.of("p".getBytes()));
        Block stake = stakeOn(parent);
        BlockStoreInterface broken = (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method m, Object[] args) {
                        switch (m.getName()) {
                            case "get":
                                throw new IllegalStateException("simulated store failure");
                            case "toString":
                                return "BrokenStore";
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return proxy == args[0];
                            default:
                                return null;
                        }
                    }
                });

        Throwable thrown = invoke(stake, broken);
        assertTrue(thrown instanceof net.bigtai.server.data.TransientCheckException,
                "a store read failure must be retryable, not an Invalid verdict: " + thrown);
    }

    private Throwable invoke(Block block, BlockStoreInterface store) throws Exception {
        try {
            method.invoke(check, block, true, store);
            return null;
        } catch (InvocationTargetException e) {
            return e.getCause();
        }
    }

    private Block stakeOn(Block parent) {
        Block stake = block(BlockType.BLOCKTYPE_STAKE, parent.getHash());
        stake.addTransaction(new Transaction(params));
        return stake;
    }

    private Block block(BlockType type, Sha256Hash prev) {
        Block b = Block.setBlock7(params, prev, Sha256Hash.of("branch".getBytes()),
                type.name(), 0, 0);
        return b;
    }

    private BlockStoreInterface storeReturning(Block parent) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method m, Object[] args) {
                        switch (m.getName()) {
                            case "get":
                                return parent.getHash().equals(args[0]) ? parent : null;
                            case "toString":
                                return "ParentStore";
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return proxy == args[0];
                            default:
                                if (m.getReturnType() == boolean.class) {
                                    return false;
                                }
                                if (m.getReturnType() == long.class) {
                                    return -1L;
                                }
                                return null;
                        }
                    }
                });
    }
}
