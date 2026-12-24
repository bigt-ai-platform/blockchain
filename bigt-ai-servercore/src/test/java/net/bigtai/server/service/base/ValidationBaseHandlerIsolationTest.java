package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import net.bigtai.core.BlockType;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.BlockTypeHandlerRegistryConfiguration;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.store.BlockStoreInterface;

/**
 * Review finding: ReferenceVerdicts.validationBase(store, null) rebuilt a
 * service with an unowned registry, and owner-null population considered every
 * context-scoped registration. Two Spring contexts sharing chain id or
 * NetworkParameters could therefore select each other's handler instance.
 */
class ValidationBaseHandlerIsolationTest {

    private static final BlockType TYPE = BlockType.BLOCKTYPE_USERDATA;

    private static final class ScopedParams extends TestParams {
        private final String chainId;

        ScopedParams(String chainId) {
            this.chainId = chainId;
        }

        @Override
        public String getChainId() {
            return chainId;
        }
    }

    /** Lexicographically smaller so a leak would win the class-name tie-break. */
    static class AaaContextHandler implements BlockTypeHandler {
        final Object contextService;

        AaaContextHandler(Object contextService) {
            this.contextService = contextService;
        }
    }

    static class ZzzLegacyHandler implements BlockTypeHandler {
    }

    @Test
    void validationBaseDoesNotSelectOwnerScopedHandlersFromAnotherContext() throws Exception {
        try (AnnotationConfigApplicationContext contextA = new AnnotationConfigApplicationContext(
                BlockTypeHandlerRegistryConfiguration.class);
                AnnotationConfigApplicationContext contextB = new AnnotationConfigApplicationContext(
                        BlockTypeHandlerRegistryConfiguration.class)) {
            ScopedParams shared = new ScopedParams("validation-base-isolation-test");
            Object serviceA = new Object();
            Object serviceB = new Object();
            // Simulate the layer configurations: owner-scoped registrations in
            // the process-wide table plus a context registry bean.
            ServiceBase.registerGlobalHandler(contextA, shared, TYPE,
                    () -> new AaaContextHandler(serviceA));
            ServiceBase.registerGlobalHandler(contextB, shared, TYPE,
                    () -> new AaaContextHandler(serviceB));
            // A legacy unscoped registration must still be usable by an
            // unowned service; it is the only eligible handler here.
            ServiceBase.registerGlobalHandler(shared, TYPE, ZzzLegacyHandler::new);

            BlockStoreInterface store = mock(BlockStoreInterface.class);
            when(store.getParams()).thenReturn(shared);

            BlockStoreInterface view = ReferenceVerdicts.validationView(store, null);
            ServiceBase base = ReferenceVerdicts.validationBase(view, null);
            BlockTypeHandler selected = base.handlerFor(TYPE).orElseThrow();

            assertTrue(selected instanceof ZzzLegacyHandler,
                    "an owner-null validation base must ignore owner-scoped context handlers, got "
                            + selected.getClass().getName());
            assertEquals(ZzzLegacyHandler.class, selected.getClass());

            // The context-owned registries stay isolated per Spring context.
            net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry registryA =
                    contextA.getBean(net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry.class);
            net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry registryB =
                    contextB.getBean(net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry.class);
            org.junit.jupiter.api.Assertions.assertNotSame(registryA, registryB);
        }
    }
}
