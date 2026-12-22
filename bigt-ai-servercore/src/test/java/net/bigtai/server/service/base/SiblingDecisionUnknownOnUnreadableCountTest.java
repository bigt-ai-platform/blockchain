package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.service.GhostService;
import net.bigtai.server.service.SlotService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * M2: an unreadable active-validator count must yield
 * {@link GhostService.AdoptDecision#UNKNOWN}, never a zero-count verdict that
 * lowers the majority gate and lets a transient read failure supersede a
 * confirmed sibling marker.
 */
class SiblingDecisionUnknownOnUnreadableCountTest {

    @Test
    void unreadableActiveCountReturnsUnknown() throws Exception {
        NetworkParameters params = TestParams.get();
        Fixture fixture = new Fixture(params);
        ServiceVerifyReward service = new ServiceVerifyReward(
                mock(ServerConfiguration.class), params, null, Json.jsonmapper());

        Method decisionMethod = ServiceVerifyReward.class.getDeclaredMethod("siblingDecision",
                Block.class, Sha256Hash.class, boolean.class, boolean.class,
                BlockStoreInterface.class);
        decisionMethod.setAccessible(true);
        GhostService.AdoptDecision decision = (GhostService.AdoptDecision) decisionMethod.invoke(
                service, fixture.candidate, fixture.marker.getHash(), true, true,
                fixture.failingCountStore());

        assertEquals(GhostService.AdoptDecision.UNKNOWN, decision,
                "missing active-count state must defer the sibling comparison");
    }

    /**
     * The same failure through the equal-chainlength gate must reject the
     * beacon as an undecided dependency before any marker is superseded.
     */
    @Test
    void unreadableActiveCountNeverSupersedesTheConfirmedMarker() throws Exception {
        NetworkParameters params = TestParams.get();
        Fixture fixture = new Fixture(params);
        ServiceVerifyReward service = new ServiceVerifyReward(
                mock(ServerConfiguration.class), params, null, Json.jsonmapper());

        Map<String, byte[]> pos = new HashMap<>();
        pos.put("chainlen/cl_2", fixture.marker.getHash().getBytes());
        BlockStoreInterface store = fixture.store(pos, true);

        Method gate = ServiceVerifyReward.class.getDeclaredMethod(
                "sameChainlengthGateEntry", Block.class, long.class, BlockStoreInterface.class);
        gate.setAccessible(true);

        Throwable thrown = assertThrows(InvocationTargetException.class,
                () -> gate.invoke(service, fixture.candidate, 2L, store)).getCause();
        assertEquals(net.bigtai.exception.VerificationException.MissingDependencyException.class,
                thrown.getClass(),
                "UNKNOWN must defer instead of superseding the confirmed marker: " + thrown);
        assertEquals(fixture.marker.getHash(),
                Sha256Hash.wrap(pos.get("chainlen/cl_2")),
                "the confirmed marker stays recorded after the undecided comparison");
    }

    @Test
    void canonicalMarkerRowNotLocalConfirmedFlagDecidesTheChainlengthGate() throws Exception {
        NetworkParameters params = TestParams.get();
        Fixture fixture = new Fixture(params);
        ServiceVerifyReward service = new ServiceVerifyReward(
                mock(ServerConfiguration.class), params, null, Json.jsonmapper());

        Map<String, byte[]> pos = new HashMap<>();
        pos.put("chainlen/cl_2", fixture.marker.getHash().getBytes());
        Method gate = ServiceVerifyReward.class.getDeclaredMethod(
                "sameChainlengthGateEntry", Block.class, long.class, BlockStoreInterface.class);
        gate.setAccessible(true);

        // Local per-hash flag says confirmed, canonical confirmed-at-height row
        // says a different block occupies this height: the stale marker must
        // reopen, not quarantine the candidate.
        BlockStoreInterface staleMarker = fixture.store(pos, true, false, 2L);
        Object reopened = gate.invoke(service, fixture.candidate, 2L, staleMarker);
        assertEquals(fixture.candidate.getHash(), reopened,
                "the canonical height row, not the local confirmed flag, decides marker liveness");

        // Local flag says unconfirmed, canonical row still names the marker:
        // the marker is live and the gate must attempt the sibling comparison.
        BlockStoreInterface liveMarker = fixture.store(pos, false, true, 2L);
        Throwable thrown = assertThrows(InvocationTargetException.class,
                () -> gate.invoke(service, fixture.candidate, 2L, liveMarker)).getCause();
        assertEquals(net.bigtai.exception.VerificationException.MissingDependencyException.class,
                thrown.getClass(),
                "an unreadable count on a canonically confirmed marker must defer");
    }

    @Test
    void canonicalMarkerRowNotLocalConfirmedFlagDecidesTheSlotGate() throws Exception {
        NetworkParameters params = TestParams.get();
        Fixture fixture = new Fixture(params);
        ServiceVerifyReward service = new ServiceVerifyReward(
                mock(ServerConfiguration.class), params, null, Json.jsonmapper());

        Method gate = ServiceVerifyReward.class.getDeclaredMethod(
                "sameSlotGateEntry", Block.class, BlockStoreInterface.class);
        gate.setAccessible(true);
        Map<String, byte[]> stalePos = new HashMap<>();
        stalePos.put("slotmap/beacon_10", fixture.marker.getHash().getBytes());
        Object reopened = gate.invoke(service, fixture.candidate,
                fixture.store(stalePos, true, false, 6L));
        assertEquals(fixture.candidate.getHash(), reopened,
                "a stale slot marker whose canonical height moved must reopen");

        Map<String, byte[]> livePos = new HashMap<>();
        livePos.put("slotmap/beacon_10", fixture.marker.getHash().getBytes());
        Throwable thrown = assertThrows(InvocationTargetException.class,
                () -> gate.invoke(service, fixture.candidate,
                        fixture.store(livePos, false, true, 6L))).getCause();
        assertEquals(net.bigtai.exception.VerificationException.MissingDependencyException.class,
                thrown.getClass(),
                "a canonically live marker must still reach the sibling comparison");
    }

    private static final class Fixture {
        final Block genesis;
        final Block marker;
        final Block candidate;

        Fixture(NetworkParameters params) throws Exception {
            genesis = UtilGeneseBlock.createGenesis(params);
            marker = beacon(params, genesis, "marker");
            candidate = beacon(params, marker, "candidate");
        }

        BlockStoreInterface failingCountStore() {
            return store(new HashMap<>(), false);
        }

        BlockStoreInterface store(Map<String, byte[]> pos, boolean markerConfirmed) {
            return store(pos, markerConfirmed, markerConfirmed, 2L);
        }

        BlockStoreInterface store(Map<String, byte[]> pos, boolean localConfirmed,
                boolean canonicalConfirmed, long canonicalChainlength) {
            return (BlockStoreInterface) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                    (proxy, method, arguments) -> {
                        switch (method.getName()) {
                            case "get": {
                                Sha256Hash hash = (Sha256Hash) arguments[0];
                                if (hash.equals(genesis.getHash())) {
                                    return genesis;
                                }
                                if (hash.equals(marker.getHash())) {
                                    return marker;
                                }
                                if (hash.equals(candidate.getHash())) {
                                    return candidate;
                                }
                                return null;
                            }
                            case "getRewardChainLength": {
                                Sha256Hash hash = (Sha256Hash) arguments[0];
                                if (hash.equals(marker.getHash())) {
                                    return 1L;
                                }
                                if (hash.equals(candidate.getHash())) {
                                    return 2L;
                                }
                                return 0L;
                            }
                            case "getRewardConfirmed":
                                return localConfirmed;
                            case "getRewardConfirmedAtHeight": {
                                long cl = ((Number) arguments[0]).longValue();
                                return canonicalConfirmed && cl == canonicalChainlength
                                        ? new net.bigtai.core.TXReward(marker.getHash(),
                                                true, false, null, null, cl)
                                        : null;
                            }
                            case "getActiveStakeDepositsOnAncestry": {
                                throw new net.bigtai.server.data.TransientCheckException(
                                        "injected active-count read failure");
                            }
                            case "getPosState": {
                                String key = arguments[0] + "/" + arguments[1];
                                return pos.get(key);
                            }
                            case "savePosState": {
                                pos.put(arguments[0] + "/" + arguments[1], (byte[]) arguments[2]);
                                return null;
                            }
                            case "deletePosState":
                                pos.remove(arguments[0] + "/" + arguments[1]);
                                return null;
                            case "getPosStateByServicePrefix":
                            case "getPosStateByService":
                                return new HashMap<String, byte[]>();
                            case "getPosStateKeysByServicePrefix":
                                return new HashSet<String>();
                            case "getMaxConfirmedReward":
                                return null;
                            case "getParams":
                                return TestParams.get();
                            case "toString":
                                return "FailingActiveCountStore";
                            case "hashCode":
                                return System.identityHashCode(proxy);
                            case "equals":
                                return proxy == arguments[0];
                            default:
                                return defaultValue(method.getReturnType());
                        }
                    });
        }

        private static Object defaultValue(Class<?> type) {
            if (!type.isPrimitive()) {
                return null;
            }
            if (type == boolean.class) {
                return false;
            }
            if (type == long.class) {
                return 0L;
            }
            if (type == int.class) {
                return 0;
            }
            return 0;
        }

        private static Block beacon(NetworkParameters params, Block parent, String tag) throws Exception {
            Block block = Block.setBlock7(params, parent.getHash(), parent.getHash(),
                    BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
            block.setTime(parent.getTimeSeconds() + tag.length());
            Transaction tx = new Transaction(params);
            tx.setData(new RewardInfo(parent.getHash(), new HashSet<>(), tag.length()).toByteArray());
            block.addTransaction(tx);
            try {
                net.bigtai.core.SlotData sd = new net.bigtai.core.SlotData(10L, 1L, 0L, parent.getHash());
                sd.setAttestations(new java.util.ArrayList<>());
                sd.setAttestationRoot(net.bigtai.server.service.CasperService
                        .computeAttestationRoot(sd.getAttestations()));
                block.addTransaction(net.bigtai.core.SlotDataCodec.toTransaction(params, sd));
            } catch (java.io.IOException e) {
                throw new AssertionError(e);
            }
            block.invalidateTransactionHashes();
            return block;
        }
    }
}
