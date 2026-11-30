package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.L0ConsensusFixGate;
import net.bigtai.store.BlockStoreInterface;

/**
 * F-08 (2026-11-29 review): the "far-future target" guard compared a CHAIN
 * epoch ({@code AttestationData.targetEpoch}) against a WALL epoch. The wall
 * epoch is orders of magnitude larger, so the guard never fired and bogus
 * targets were persisted into {@code casper/evotes_<pubkey>}. The bound is now
 * chain-domain and generous enough for a lagging receiver.
 *
 * <p>Sixth review, finding 4: this is node-local hardening and must be
 * enforced UNCONDITIONALLY. The earlier implementation tied both the receive
 * bound and the {@code evotes_} ceiling to G5, which made the shipped default
 * looser than HEAD and left K8 open. These tests never enable G5.
 */
class FarFutureTargetDomainTest {

    @AfterEach
    void clearGates() {
        System.clearProperty(L0ConsensusFixGate.BOOTSTRAP_WINDOW_EPOCH_PROPERTY);
    }

    @Test
    void absurdFutureTargetsAreRejectedWithTheGateOff() {
        assertFalse(L0ConsensusFixGate.bootstrapWindowActive(10), "G5 is off in this test");
        assertTrue(CasperService.isFarFutureTarget(1_000, 10));
        assertTrue(CasperService.isFarFutureTarget(10 + CasperService.FAR_FUTURE_TARGET_SLACK_EPOCHS + 1, 10));
    }

    @Test
    void legitimateAndLaggingVotesAreAccepted() {
        assertFalse(CasperService.isFarFutureTarget(10, 10));
        assertFalse(CasperService.isFarFutureTarget(11, 10));
        assertFalse(CasperService.isFarFutureTarget(10 + CasperService.FAR_FUTURE_TARGET_SLACK_EPOCHS, 10),
                "a receiver lagging by the whole slack window must accept the vote");
        assertFalse(CasperService.isFarFutureTarget(0, 0));
    }

    /**
     * The persisted row must stay bounded even when the in-memory map was
     * inflated by 1000 bogus future targets (a node that lagged while they were
     * admitted, or a store restored from an older build).
     */
    @Test
    void persistedEpochVotesDropUnboundedFutureTargets() throws Exception {
        CasperService casper = new CasperService();
        set(casper, "networkParameters", TestParams.get());
        FakeStore store = new FakeStore();
        long chainEpoch = 10;
        @SuppressWarnings("unchecked")
        Map<String, ConcurrentHashMap<Long, Sha256Hash>> targets =
                (Map<String, ConcurrentHashMap<Long, Sha256Hash>>) field(casper, "epochVoteTargets");
        ConcurrentHashMap<Long, Sha256Hash> votes = new ConcurrentHashMap<>();
        for (long epoch = chainEpoch + CasperService.FAR_FUTURE_TARGET_SLACK_EPOCHS + 1;
                epoch < chainEpoch + CasperService.FAR_FUTURE_TARGET_SLACK_EPOCHS + 1 + 1_000; epoch++) {
            votes.put(epoch, Sha256Hash.of(("bogus-" + epoch).getBytes()));
        }
        votes.put(chainEpoch, Sha256Hash.of("near".getBytes()));
        targets.put("aa", votes);

        casper.persistEpochVotes("aa", chainEpoch, store.proxy());

        String row = new String(store.saved, java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(row.contains(chainEpoch + ":"), "a near-epoch vote is still persisted");
        assertTrue(row.length() < 200,
                "the evotes_ row must stay bounded instead of carrying 1000 bogus future epochs: " + row.length());
        long maxPersisted = -1;
        for (String part : row.split(";")) {
            int colon = part.indexOf(':');
            if (colon <= 0) {
                continue;
            }
            maxPersisted = Math.max(maxPersisted, Long.parseLong(part.substring(0, colon)));
        }
        assertTrue(maxPersisted <= chainEpoch + CasperService.FAR_FUTURE_TARGET_SLACK_EPOCHS,
                "no persisted epoch may exceed the chain-domain ceiling, found " + maxPersisted);
        assertTrue(maxPersisted <= chainEpoch, "only the near-epoch vote should remain");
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
