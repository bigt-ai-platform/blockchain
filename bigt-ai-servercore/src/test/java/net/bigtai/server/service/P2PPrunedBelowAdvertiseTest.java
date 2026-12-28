package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import net.bigtai.p2p.wire.P2PServices;
import net.bigtai.store.BlockStoreInterface;

/**
 * R7: P2P {@code prunedBelow} is derived from the persisted prune floor, not
 * from a static environment value.
 */
class P2PPrunedBelowAdvertiseTest {

    @Test
    void persistedFloorDrivesAdvertisedPrunedBelowAndServiceBits() throws Exception {
        assertEquals(0, P2PRelayService.toAdvertisedPrunedBelow(1),
                "floor 1 means nothing pruned and full history");
        assertEquals(40, P2PRelayService.toAdvertisedPrunedBelow(40));
        assertEquals(Integer.MAX_VALUE,
                P2PRelayService.toAdvertisedPrunedBelow(Long.MAX_VALUE));
        assertEquals(P2PServices.NODE_NETWORK, P2PRelayService.servicesFor(0));
        assertEquals(P2PServices.NODE_NETWORK_LIMITED, P2PRelayService.servicesFor(1));

        assertEquals(40, loadPrunedBelow(40));
        assertEquals(0, loadPrunedBelow(1));
    }

    private static int loadPrunedBelow(long persistedFloor) throws Exception {
        BlockStoreInterface store = (BlockStoreInterface) Proxy.newProxyInstance(
                P2PPrunedBelowAdvertiseTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class }, (proxy, method, args) -> {
                    if ("getPosState".equals(method.getName())
                            && args != null && "prune".equals(args[0])
                            && "blocks".equals(args[1])) {
                        return ByteBuffer.allocate(8).putLong(persistedFloor).array();
                    }
                    if (method.getReturnType() == boolean.class) {
                        return false;
                    }
                    if (method.getReturnType() == long.class) {
                        return 0L;
                    }
                    return null;
                });
        StoreService storeService = Mockito.mock(StoreService.class);
        Mockito.when(storeService.getStore()).thenReturn(store);
        P2PRelayService service = new P2PRelayService();
        java.lang.reflect.Field field = P2PRelayService.class.getDeclaredField("storeService");
        field.setAccessible(true);
        field.set(service, storeService);
        Method load = P2PRelayService.class.getDeclaredMethod("loadPrunedBelow");
        load.setAccessible(true);
        return (Integer) load.invoke(service);
    }
}
