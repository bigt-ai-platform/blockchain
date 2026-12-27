package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-18 review item: a STAKE rejected by applyStakeBlock must not write
 * the per-block applied marker, because churnUsedByOthers counts that marker as
 * a consumed join slot. An honest STAKE in the same epoch must still apply.
 */
class RejectedStakeJoinSlotTest {

    @Test
    void rejectedStakeDoesNotConsumeTheJoinSlot() {
        NetworkParameters params = TestParams.get();
        long spe = params.getSlotsPerEpoch();
        long epoch = 5L;
        Block beacon = block(params, "stake-slot-beacon", BlockType.BLOCKTYPE_BEACON);
        Block rejected = block(params, "rejected-stake", BlockType.BLOCKTYPE_STAKE);
        Block honest = block(params, "honest-stake", BlockType.BLOCKTYPE_STAKE);

        TestState state = new TestState();
        OutcomeStakeService stakeService = new OutcomeStakeService();
        stakeService.rejected.add(rejected.getHash());

        // Rejected STAKE: no state change, no x_ / beacon marker, slot free.
        PosTransitionService.applyTransition(stakeService, rejected, epoch, epoch, spe,
                beacon, false, state.proxy());
        assertNull(state.get("postx", PosTransitionService.key(rejected)),
                "rejected STAKE must not write its applied marker");
        assertNull(state.get("postx", PosTransitionService.beaconKey(beacon, rejected)),
                "rejected STAKE must not write a confirming-beacon marker");
        assertEquals(0L, PosTransitionService.churnUsedByOthers(rejected, epoch, spe, state.proxy()),
                "rejected STAKE must not consume the epoch join slot");
        assertFalse(PosTransitionService.churnDefers(
                PosTransitionService.churnUsedByOthers(rejected, epoch, spe, state.proxy()),
                PosTransitionService.churnCap(32)), "the join slot remains available");

        // Honest STAKE in the same epoch applies and consumes exactly one slot.
        PosTransitionService.applyTransition(stakeService, honest, epoch, epoch, spe,
                beacon, false, state.proxy());
        byte[] marker = state.get("postx", PosTransitionService.key(honest));
        assertNotNull(marker, "honest STAKE must write its applied marker");
        assertEquals("BLOCKTYPE_STAKE|" + epoch,
                new String(marker, StandardCharsets.UTF_8));
        assertNotNull(state.get("postx", PosTransitionService.beaconKey(beacon, honest)));
        assertEquals(1L, PosTransitionService.churnUsedByOthers(rejected, epoch, spe, state.proxy()),
                "only the honest applied STAKE counts");
        assertFalse(PosTransitionService.churnDefers(
                PosTransitionService.churnUsedByOthers(rejected, epoch, spe, state.proxy()),
                PosTransitionService.churnCap(32)),
                "one applied transition does not exhaust the unified four-slot churn budget");
        assertTrue(PosTransitionService.churnDefers(4L, PosTransitionService.churnCap(32)));
    }

    @Test
    void malformedOrEmptyStakeReportsNoStateChange() throws Exception {
        NetworkParameters params = TestParams.get();
        Block emptyStake = block(params, "empty-stake", BlockType.BLOCKTYPE_STAKE);
        StakeService stakeService = new StakeService();
        assertFalse(stakeService.applyStakeBlockChanged(emptyStake, null, -1L, null),
                "a STAKE with no transaction must not report an applied change");
    }

    private static Block block(NetworkParameters params, String label, BlockType type) {
        Sha256Hash hash = Sha256Hash.of(label.getBytes(StandardCharsets.UTF_8));
        return Block.setBlock7(params, hash, hash, type.name(), 0, 0);
    }

    private static final class OutcomeStakeService extends StakeService {
        final Set<Sha256Hash> rejected = new HashSet<>();

        @Override
        public boolean applyStakeBlockChanged(Block block, BlockStoreInterface store,
                long activationEpochOverride, Block confirmingBeacon) {
            return !rejected.contains(block.getHash());
        }
    }

    private static final class TestState {
        final Map<String, byte[]> rows = new HashMap<>();

        private static String id(Object service, Object key) {
            return service + "/" + key;
        }

        byte[] get(String service, String key) {
            return rows.get(id(service, key));
        }

        BlockStoreInterface proxy() {
            List<net.bigtai.core.StakeRecord> active = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                active.add(null);
            }
            return (BlockStoreInterface) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                    (proxy, method, args) -> switch (method.getName()) {
                        case "getPosState" -> rows.get(id(args[0], args[1]));
                        case "savePosState" -> {
                            rows.put(id(args[0], args[1]), (byte[]) args[2]);
                            yield null;
                        }
                        case "deletePosState" -> {
                            rows.remove(id(args[0], args[1]));
                            yield null;
                        }
                        case "getPosStateByServicePrefix" -> {
                            String service = (String) args[0];
                            String prefix = (String) args[1];
                            Map<String, byte[]> out = new HashMap<>();
                            for (Map.Entry<String, byte[]> e : rows.entrySet()) {
                                String rowId = e.getKey();
                                String svc = service + "/";
                                if (rowId.startsWith(svc)
                                        && rowId.substring(svc.length()).startsWith(prefix)) {
                                    out.put(rowId.substring(svc.length()), e.getValue());
                                }
                            }
                            yield out;
                        }
                        case "getActiveStakeDepositsOnAncestry" -> active;
                        case "toString" -> "rejected-stake-test-store";
                        case "hashCode" -> System.identityHashCode(proxy);
                        case "equals" -> proxy == args[0];
                        default -> {
                            if (method.getReturnType() == boolean.class) {
                                yield false;
                            }
                            if (method.getReturnType() == long.class) {
                                yield 0L;
                            }
                            yield null;
                        }
                    });
        }
    }
}
