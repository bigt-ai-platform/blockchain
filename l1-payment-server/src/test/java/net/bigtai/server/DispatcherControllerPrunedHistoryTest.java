package net.bigtai.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.jupiter.api.Test;

import com.google.common.base.Stopwatch;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.params.ReqCmd;
import net.bigtai.params.TestParams;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.ErrorResponse;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.StoreService;
import net.bigtai.store.BlockStoreInterface;

/**
 * Phase 3a read audit: the payment node's attestation-slot selector returns
 * PRUNED_HISTORY/HISTORY_DEFERRED deterministically instead of an empty list.
 */
class DispatcherControllerPrunedHistoryTest {

    private static final Sha256Hash FLOOR_HASH = Sha256Hash.of("payment-floor".getBytes());

    private static final class FixedStoreService extends StoreService {
        private final BlockStoreInterface store;

        FixedStoreService(BlockStoreInterface store) {
            this.store = store;
        }

        @Override
        public BlockStoreInterface getStore() {
            return store;
        }
    }

    private static final class TestController extends DispatcherController {
        final AbstractResponse[] captured = new AbstractResponse[1];

        void wire(BlockStoreInterface store) throws Exception {
            ServerConfiguration configuration = new ServerConfiguration();
            configuration.setPermissioned(false);
            configuration.setServiceReady(true);
            java.lang.reflect.Field netField = BaseDispatcherController.class
                    .getDeclaredField("networkParameters");
            netField.setAccessible(true);
            netField.set(this, TestParams.get());
            this.serverConfiguration = configuration;
            this.storeService = new FixedStoreService(store);
        }

        AbstractResponse dispatchWith(HttpServletRequest request, String body) throws Exception {
            HttpServletResponse response = (HttpServletResponse) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { HttpServletResponse.class },
                    (proxy, method, args) -> defaultValue(method.getReturnType()));
            processDo(ReqCmd.getAttestations.name(),
                    body.getBytes(StandardCharsets.UTF_8), response, request);
            assertNotNull(captured[0], "a response must be written");
            return captured[0];
        }

        @Override
        public void outPrintJSONString(HttpServletResponse response, AbstractResponse body,
                Stopwatch watch, String reqCmd) {
            captured[0] = body;
        }
    }

    private static Object defaultValue(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == byte[].class) {
            return new byte[0];
        }
        return null;
    }

    private static HttpServletRequest request() {
        return (HttpServletRequest) Proxy.newProxyInstance(
                DispatcherControllerPrunedHistoryTest.class.getClassLoader(),
                new Class<?>[] { HttpServletRequest.class }, (proxy, method, args) -> {
                    if ("getRemoteAddr".equals(method.getName())) {
                        return "127.0.0.1";
                    }
                    if ("getRequestURI".equals(method.getName())) {
                        return "/getAttestations";
                    }
                    return defaultValue(method.getReturnType());
                });
    }

    private static byte[] floorBytes(long floor) {
        return ByteBuffer.allocate(8).putLong(floor).array();
    }

    private static BlockStoreInterface store(long floor, long floorSlot, boolean defer,
            List<AttestationData> attestations, AtomicLong requestedSlot) {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                DispatcherControllerPrunedHistoryTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getPosState": {
                            if (defer) {
                                throw new TransientCheckException("floor metadata unavailable");
                            }
                            if ("prune".equals(args[0]) && "blocks".equals(args[1])) {
                                return floorBytes(floor);
                            }
                            return null;
                        }
                        case "getRewardConfirmedAtHeight":
                            return ((Number) args[0]).longValue() == floor
                                    ? new TXReward(FLOOR_HASH, true, false, Sha256Hash.ZERO_HASH,
                                            null, floor)
                                    : null;
                        case "getBlockSlot":
                            return FLOOR_HASH.equals(args[0]) ? floorSlot : -1L;
                        case "getAttestationsForSlot":
                            requestedSlot.set(((Number) args[0]).longValue());
                            return new ArrayList<>(attestations);
                        case "close":
                            return null;
                        case "toString":
                            return "PaymentAttestationStore";
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        default:
                            return defaultValue(method.getReturnType());
                    }
                });
    }

    @Test
    void belowFloorSlotIsPruned() throws Exception {
        AtomicLong requested = new AtomicLong(-1L);
        TestController controller = new TestController();
        controller.wire(store(100L, 800L, false, List.of(), requested));
        AbstractResponse response = controller.dispatchWith(request(), "{\"slot\":799}");
        assertEquals(ErrorResponse.PRUNED_HISTORY, response.getErrorcode());
        assertEquals("pruned history: attestation slot 799 is below retained floor 100",
                response.getMessage());
        assertNotEquals(404, response.getErrorcode());
        assertEquals(-1L, requested.get(), "pruned read must not query attestations");
    }

    @Test
    void atFloorAndMissingSlotStayNormal() throws Exception {
        AtomicLong requested = new AtomicLong(-1L);
        TestController controller = new TestController();
        controller.wire(store(100L, 800L, false, List.of(), requested));
        AbstractResponse atFloor = controller.dispatchWith(request(), "{\"slot\":800}");
        assertNormal(atFloor);
        assertEquals(800L, requested.get());

        AbstractResponse missing = controller.dispatchWith(request(), "{\"slot\":900}");
        assertNormal(missing);
        assertEquals(900L, requested.get());
    }

    @Test
    void retainedAttestationDataIsReturned() throws Exception {
        AttestationData att = new AttestationData();
        att.setSlot(900L);
        att.setValidatorPubkey(new byte[] { 1, 2, 3 });
        AtomicLong requested = new AtomicLong(-1L);
        TestController controller = new TestController();
        controller.wire(store(100L, 800L, false, List.of(att), requested));
        AbstractResponse response = controller.dispatchWith(request(), "{\"slot\":900}");
        assertNormal(response);
        assertEquals(900L, requested.get());
    }

    @Test
    void unreadableFloorDefers() throws Exception {
        AtomicLong requested = new AtomicLong(-1L);
        TestController controller = new TestController();
        controller.wire(store(100L, 800L, true, List.of(), requested));
        AbstractResponse response = controller.dispatchWith(request(), "{\"slot\":900}");
        assertEquals(ErrorResponse.HISTORY_DEFERRED, response.getErrorcode());
        assertEquals("history deferred: floor metadata unavailable", response.getMessage());
    }

    private static void assertNormal(AbstractResponse response) {
        assertNotEquals(ErrorResponse.PRUNED_HISTORY, response.getErrorcode());
        assertNotEquals(ErrorResponse.HISTORY_DEFERRED, response.getErrorcode());
    }
}
