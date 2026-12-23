package net.bigtai.server.service.base.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BlockType;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.ServiceBase;
import net.bigtai.server.service.base.ServiceBaseCheck;

/**
 * Review finding: the process-wide handler list was append-only and the last
 * registration won, so a JVM hosting both L0 and L1 (tests, multi-layer
 * runtime) leaked handlers across layers. Registrations must be idempotent per
 * handler class and scoped to the layer that owns them.
 */
class BlockTypeHandlerRegistrationTest {

    private static final BlockType TYPE = BlockType.BLOCKTYPE_USERDATA;

    static class AlphaHandler implements BlockTypeHandler {
    }

    static class BetaHandler implements BlockTypeHandler {
    }

    static class GammaHandler implements BlockTypeHandler {
    }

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

    private static ServiceBaseCheck checker(TestParams params) {
        return new ServiceBaseCheck(null, params, null, null);
    }

    @Test
    void twoParamsInstancesWithDifferentChainsEachSeeTheirOwnHandler() {
        TestParams layerA = new ScopedParams("registry-test-layer-a");
        TestParams layerB = new ScopedParams("registry-test-layer-b");
        ServiceBase.registerGlobalHandler(layerA, TYPE, AlphaHandler::new);
        ServiceBase.registerGlobalHandler(layerB, TYPE, BetaHandler::new);

        assertEquals(AlphaHandler.class, checker(layerA).handlerFor(TYPE).orElseThrow().getClass());
        assertEquals(BetaHandler.class, checker(layerB).handlerFor(TYPE).orElseThrow().getClass());
    }

    @Test
    void registeringTheSameHandlerClassTwiceIsIdempotent() {
        TestParams params = new ScopedParams("registry-test-idempotent");
        ServiceBase.registerGlobalHandler(params, TYPE, AlphaHandler::new);
        ServiceBase.registerGlobalHandler(params, TYPE, AlphaHandler::new);

        assertEquals(AlphaHandler.class, checker(params).handlerFor(TYPE).orElseThrow().getClass());

        BlockTypeHandlerRegistry registry = new BlockTypeHandlerRegistry();
        AlphaHandler first = new AlphaHandler();
        registry.register(TYPE, first);
        registry.register(TYPE, new AlphaHandler());
        assertSame(first, registry.get(TYPE).orElseThrow(),
                "re-registering the same handler class must not replace the first instance");
    }

    @Test
    void equalChainIdTieIsResolvedDeterministicallyNotByRegistrationOrder() {
        TestParams first = new ScopedParams("registry-test-tie");
        TestParams second = new ScopedParams("registry-test-tie");
        TestParams reader = new ScopedParams("registry-test-tie");
        // Deliberately register the lexicographically larger class first.
        ServiceBase.registerGlobalHandler(first, TYPE, BetaHandler::new);
        ServiceBase.registerGlobalHandler(second, TYPE, AlphaHandler::new);

        assertEquals(AlphaHandler.class, checker(reader).handlerFor(TYPE).orElseThrow().getClass(),
                "a same-chain tie must choose by class name, not registration order");
    }

    @Test
    void perInstanceHandlerIsSharedWithFreshConnectorAndChecker() {
        TestParams params = new ScopedParams("registry-test-instance");
        ServiceBaseCheck check = checker(params);
        GammaHandler local = new GammaHandler();
        check.handlerRegistry().register(TYPE, local);

        ServiceBaseCheck freshCheck = check.newServiceBaseCheck();
        ServiceBase connector = check.newServiceBaseConnect();
        assertSame(local, freshCheck.handlerFor(TYPE).orElseThrow());
        assertSame(local, connector.handlerFor(TYPE).orElseThrow());
    }
}
