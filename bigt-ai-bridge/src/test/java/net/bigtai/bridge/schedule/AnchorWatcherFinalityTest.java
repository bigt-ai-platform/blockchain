package net.bigtai.bridge.schedule;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.server.data.LockObject;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.StoreService;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.store.BlockStoreInterface;

/**
 * M2 (2026-12-23 review): the watcher's finality guard must use the
 * chain-derived finalized anchor, not node-local in-memory checkpoints, and
 * must defer when the ancestry is unreadable.
 */
class AnchorWatcherFinalityTest {

    @Test
    void inMemoryFinalityStateDoesNotChangeTheAdoptionVerdict() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block head = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Block conflict = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 1, 0);

        CasperService empty = null;
        CasperService stale = casperWithFinalizedCheckpoint(conflict.getHash(), 1L);
        CasperService current = casperWithFinalizedCheckpoint(genesis.getHash(), 1L);
        assertNotNull(stale.getLastFinalizedCheckpoint(), "fixture must expose an in-memory checkpoint");

        for (CasperService casper : new CasperService[] { empty, stale, current }) {
            AtomicBoolean adopted = new AtomicBoolean(false);
            AnchorWatcherService watcher = reorgWatcher(params, adopted);
            set(watcher, "casperService", casper);
            BlockStoreInterface store = store(genesis, head, conflict, genesis.getHash());
            AnchorRecord anchor = new AnchorRecord(params.getChainId(), head.getHash(), 42L,
                    Sha256Hash.of("root".getBytes()), "sig", Sha256Hash.of("anchor-block".getBytes()), true);

            assertTrue(watcher.reorgToAnchoredTip(anchor, store),
                    "the chain-derived finality (none on the genesis tip) allows the anchored branch");
            assertTrue(adopted.get(), "adoption must proceed identically regardless of in-memory finality");
        }
    }

    @Test
    void chainDerivedFinalityRefusalAndUnreadableAncestryAreHonored() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block head = Block.setBlock7(params, genesis.getHash(), genesis.getHash(),
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Sha256Hash finalized = Sha256Hash.of("chain-finalized".getBytes());

        AtomicBoolean adopted = new AtomicBoolean(false);
        AnchorWatcherService refusing = new AnchorWatcherService() {
            @Override
            protected CasperService.ChainFinalityAnchor finalizedAnchorFor(Block tip, BlockStoreInterface store) {
                return new CasperService.ChainFinalityAnchor(1L, finalized, 1L);
            }

            @Override
            protected boolean descendsFromFinalized(Sha256Hash anchoredTip, Sha256Hash finalizedBlock,
                    BlockStoreInterface store) {
                return false;
            }

            @Override
            protected ServiceVerifyReward.ReorgOutcome adoptAnchoredBranch(BlockStoreInterface store,
                    ServiceVerifyReward verifyReward, Block anchoredHead) {
                adopted.set(true);
                return new ServiceVerifyReward.ReorgOutcome(null,
                        ServiceVerifyReward.ReorgStatus.ADOPTED);
            }
        };
        configureReorgWatcher(refusing, params);
        AnchorRecord anchor = new AnchorRecord(params.getChainId(), head.getHash(), 42L,
                Sha256Hash.of("root".getBytes()), "sig", Sha256Hash.of("anchor-block".getBytes()), true);
        assertFalse(refusing.reorgToAnchoredTip(anchor, store(genesis, head, head, genesis.getHash())),
                "an anchored tip that does not descend from the chain-derived finality must be refused");
        assertFalse(adopted.get(), "a refused anchor must not be adopted");

        AtomicBoolean adoptedDeferred = new AtomicBoolean(false);
        AnchorWatcherService unreadable = new AnchorWatcherService() {
            @Override
            protected CasperService.ChainFinalityAnchor finalizedAnchorFor(Block tip, BlockStoreInterface store) {
                throw new TransientCheckException("finality ancestry unreadable");
            }

            @Override
            protected ServiceVerifyReward.ReorgOutcome adoptAnchoredBranch(BlockStoreInterface store,
                    ServiceVerifyReward verifyReward, Block anchoredHead) {
                adoptedDeferred.set(true);
                return new ServiceVerifyReward.ReorgOutcome(null,
                        ServiceVerifyReward.ReorgStatus.ADOPTED);
            }
        };
        configureReorgWatcher(unreadable, params);
        assertFalse(unreadable.reorgToAnchoredTip(anchor, store(genesis, head, head, genesis.getHash())),
                "an unreadable finality ancestry must defer the reorg, never allow it");
        assertFalse(adoptedDeferred.get(), "a deferred anchor must not be adopted");
    }

    private static AnchorWatcherService reorgWatcher(NetworkParameters params, AtomicBoolean adopted) throws Exception {
        AnchorWatcherService watcher = new AnchorWatcherService() {
            @Override
            protected ServiceVerifyReward.ReorgOutcome adoptAnchoredBranch(BlockStoreInterface store,
                    ServiceVerifyReward verifyReward, Block anchoredHead) {
                adopted.set(true);
                return new ServiceVerifyReward.ReorgOutcome(null,
                        ServiceVerifyReward.ReorgStatus.ADOPTED);
            }
        };
        configureReorgWatcher(watcher, params);
        return watcher;
    }

    private static void configureReorgWatcher(AnchorWatcherService watcher, NetworkParameters params)
            throws Exception {
        set(watcher, "networkParameters", params);
        set(watcher, "serverConfiguration", new ServerConfiguration());
        set(watcher, "cacheBlockService", new CacheBlockService());
        set(watcher, "jsonmapper", new ObjectMapper());
        set(watcher, "casperService", null);
        set(watcher, "storeService", new StoreService() {
            @Override
            public BlockStoreInterface getStore() {
                return null;
            }
        });
    }

    private static BlockStoreInterface store(Block genesis, Block head, Block conflict, Sha256Hash maxHash) {
        Map<Sha256Hash, Block> blocks = new HashMap<>();
        blocks.put(genesis.getHash(), genesis);
        blocks.put(head.getHash(), head);
        blocks.put(conflict.getHash(), conflict);
        TXReward tip = new TXReward();
        tip.setBlockHash(maxHash);
        tip.setChainLength(0L);
        AtomicInteger canonicalReads = new AtomicInteger();
        AtomicReference<LockObject> lockRow = new AtomicReference<>();
        return (BlockStoreInterface) Proxy.newProxyInstance(
                AnchorWatcherFinalityTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        switch (method.getName()) {
                            case "get":
                                return blocks.get(args[0]);
                            case "getMaxConfirmedReward":
                                return tip;
                            case "getRewardConfirmedAtHeight": {
                                if (canonicalReads.getAndIncrement() == 0) {
                                    return null;
                                }
                                TXReward confirmed = new TXReward();
                                confirmed.setBlockHash(head.getHash());
                                confirmed.setChainLength(42L);
                                return confirmed;
                            }
                            case "selectLockobject":
                                return lockRow.get();
                            case "insertLockobject":
                                lockRow.set((LockObject) args[0]);
                                return null;
                            case "deleteLockobject":
                                lockRow.set(null);
                                return null;
                            case "close":
                                return null;
                            case "toString":
                                return "FinalityTestStore";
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
    }

    @SuppressWarnings("unchecked")
    private static CasperService casperWithFinalizedCheckpoint(Sha256Hash blockHash, long epoch) throws Exception {
        CasperService casper = new CasperService();
        Class<?> cpClass = Class.forName("net.bigtai.server.service.CasperService$Checkpoint");
        Constructor<?> ctor = cpClass.getDeclaredConstructor(Sha256Hash.class, long.class);
        ctor.setAccessible(true);
        Object checkpoint = ctor.newInstance(blockHash, epoch);
        Field finalized = cpClass.getDeclaredField("finalized");
        finalized.setAccessible(true);
        finalized.setBoolean(checkpoint, true);
        Field mapField = CasperService.class.getDeclaredField("checkpoints");
        mapField.setAccessible(true);
        ((ConcurrentHashMap<Long, Object>) mapField.get(casper)).put(epoch, checkpoint);
        return casper;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field field = AnchorWatcherService.class.getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
