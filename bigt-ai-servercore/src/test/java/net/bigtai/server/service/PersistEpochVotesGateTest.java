package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.L0ConsensusFixGate;
import net.bigtai.store.BlockStoreInterface;

/**
 * K8 (sixth review, finding 4): the persisted {@code evotes_} ceiling is
 * NODE-LOCAL hardening and is applied UNCONDITIONALLY. The earlier
 * implementation only bounded the row when G5 was configured, so the shipped
 * default could still persist unbounded future target epochs — looser than
 * HEAD. The caller now passes the chain epoch it already read for the receive
 * bound, so the vote path still reads {@code getMaxConfirmedReward()} at most
 * once.
 */
class PersistEpochVotesGateTest {

    private CasperService casper;
    private FakeStore store;
    private static final String VKEY = "aa";
    private static final long CHAIN_EPOCH = 10;

    @BeforeEach
    void setUp() throws Exception {
        System.clearProperty(L0ConsensusFixGate.BOOTSTRAP_WINDOW_EPOCH_PROPERTY);
        casper = new CasperService();
        set(casper, "networkParameters", TestParams.get());
        store = new FakeStore();
        @SuppressWarnings("unchecked")
        Map<String, ConcurrentHashMap<Long, Sha256Hash>> targets =
                (Map<String, ConcurrentHashMap<Long, Sha256Hash>>) field(casper, "epochVoteTargets");
        ConcurrentHashMap<Long, Sha256Hash> votes = new ConcurrentHashMap<>();
        votes.put(1_000L, Sha256Hash.of("future".getBytes()));
        votes.put(5L, Sha256Hash.of("near".getBytes()));
        targets.put(VKEY, votes);
    }

    @Test
    void ceilingIsAppliedWithTheGateOff() throws Exception {
        assertFalse(L0ConsensusFixGate.bootstrapWindowActive(CHAIN_EPOCH), "G5 is off");
        persist();
        String row = new String(store.saved, java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(row.contains("1000:"),
                "the persisted window is bounded above by the chain epoch + slack even with G5 off");
        assertTrue(row.contains("5:"), "a near-epoch vote is still persisted");
        assertEquals(0, store.chainEpochReads,
                "the caller already read the chain epoch, so persistEpochVotes must not query it again");
    }

    @Test
    void ceilingRemainsAppliedWhenTheGateIsConfigured() throws Exception {
        System.setProperty(L0ConsensusFixGate.BOOTSTRAP_WINDOW_EPOCH_PROPERTY, "0");
        persist();
        String row = new String(store.saved, java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(row.contains("1000:"));
        assertTrue(row.contains("5:"));
        assertEquals(0, store.chainEpochReads);
    }

    private void persist() throws Exception {
        casper.persistEpochVotes(VKEY, CHAIN_EPOCH, store.proxy());
    }

    private static Object field(Object target, String name) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }

    private static final class FakeStore implements java.lang.reflect.InvocationHandler {
        final Map<String, byte[]> pos = new HashMap<>();
        byte[] saved;
        int chainEpochReads;

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class }, this);
        }

        @Override
        public Object invoke(Object proxy, java.lang.reflect.Method method, Object[] arguments) {
            switch (method.getName()) {
                case "getPosState":
                    return pos.get(arguments[0] + "/" + arguments[1]);
                case "savePosState":
                    saved = (byte[]) arguments[2];
                    pos.put(arguments[0] + "/" + arguments[1], saved);
                    return null;
                case "getMaxConfirmedReward":
                    chainEpochReads++;
                    return null;
                case "toString":
                    return "FakeStore";
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == arguments[0];
                default:
                    throw new UnsupportedOperationException(method.getName());
            }
        }
    }
}
