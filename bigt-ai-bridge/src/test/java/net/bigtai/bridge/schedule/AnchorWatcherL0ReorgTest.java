package net.bigtai.bridge.schedule;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.data.LockObject;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.StoreService;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.store.BlockStoreInterface;

/**
 * H4 (2026-12-07 review): the bridge change makes an L0 anchor reorg take the
 * same ordered-batch adoption path as ORDER, under the persisted chain lock.
 * That is L0 deployment behaviour, so it is pinned here: a non-ORDER network
 * must acquire the lock and call the adoption helper instead of the historical
 * unbatched {@code handleNewBestChain}.
 */
class AnchorWatcherL0ReorgTest {

    @Test
    void anL0AnchorReorgTakesTheChainLockAndAdoptionPath() throws Exception {
        NetworkParameters params = TestParams.get();
        assertFalse(params.orderSettlementChain(), "this test is the L0 (non-ORDER) case");

        Sha256Hash headHash = Sha256Hash.of("anchored-head".getBytes());
        Block genesis = Block.setBlock7(params, Sha256Hash.of("genesis-parent".getBytes()),
                Sha256Hash.of("branch".getBytes()), BlockType.BLOCKTYPE_INITIAL.name(), 0, 0);
        Block head = Block.setBlock7(params, genesis.getHash(), Sha256Hash.of("branch".getBytes()),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);

        TXReward canonical = new TXReward();
        canonical.setBlockHash(headHash);
        canonical.setChainLength(42L);

        AtomicInteger lockInserts = new AtomicInteger();
        AtomicInteger lockDeletes = new AtomicInteger();
        AtomicReference<LockObject> lockRow = new AtomicReference<>();
        AtomicInteger canonicalReads = new AtomicInteger();
        BlockStoreInterface store = (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        switch (method.getName()) {
                            case "get":
                                return headHash.equals(args[0]) ? head : null;
                            case "getRewardConfirmedAtHeight":
                                // Not canonical before adoption; canonical after.
                                return canonicalReads.getAndIncrement() == 0 ? null : canonical;
                            case "selectLockobject":
                                return lockRow.get();
                            case "insertLockobject":
                                lockInserts.incrementAndGet();
                                lockRow.set((LockObject) args[0]);
                                return null;
                            case "deleteLockobject":
                                lockDeletes.incrementAndGet();
                                lockRow.set(null);
                                return null;
                            case "close":
                                return null;
                            case "toString":
                                return "AnchorLockStore";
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
                                if (method.getReturnType() == int.class) {
                                    return 0;
                                }
                                return null;
                        }
                    }
                });

        AtomicBoolean adopted = new AtomicBoolean(false);
        AnchorWatcherService watcher = new AnchorWatcherService() {
            @Override
            protected ServiceVerifyReward.ReorgOutcome adoptAnchoredBranch(BlockStoreInterface s,
                    ServiceVerifyReward verifier, Block anchoredHead) {
                adopted.set(true);
                return new ServiceVerifyReward.ReorgOutcome(null,
                        ServiceVerifyReward.ReorgStatus.ADOPTED);
            }
        };
        set(watcher, "networkParameters", params);
        set(watcher, "serverConfiguration", new ServerConfiguration());
        set(watcher, "cacheBlockService", new CacheBlockService());
        set(watcher, "jsonmapper", new ObjectMapper());
        set(watcher, "casperService", null);
        set(watcher, "storeService", new StoreService() {
            @Override
            public BlockStoreInterface getStore() {
                return store;
            }
        });

        AnchorRecord anchor = new AnchorRecord(params.getChainId(), headHash, 42L,
                Sha256Hash.of("root".getBytes()), "sig", Sha256Hash.of("anchor-block".getBytes()), true);

        assertTrue(watcher.reorgToAnchoredTip(anchor, store),
                "the anchored tip is adopted and becomes canonical");
        assertTrue(adopted.get(), "L0 must use the ordered-batch adoption helper, not the old path");
        assertTrue(lockInserts.get() > 0, "the anchor reorg must hold the persisted chain lock");
        assertTrue(lockDeletes.get() > 0, "the chain lock is released after the reorg");
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = AnchorWatcherService.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
