package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.BlockTypeHandlerRegistry;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;

/**
 * Connect must use the same handler the validator used, must fail closed when
 * a required type has no handler, and must not expose node-local chain state
 * as if it were a branch fact.
 */
class ConnectContextTest {

    private static final TestParams PARAMS = new TestParams();

    private static class RecordingHandler implements BlockTypeHandler {
        final List<SolidityContext> contexts = new ArrayList<>();

        @Override
        public void connect(SolidityContext ctx) {
            contexts.add(ctx);
        }
    }

    private static Block block(BlockType type) {
        Block block = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, type.name(), 0, 0);
        block.setHeight(5L);
        return block;
    }

    @Test
    void connectSelectsTheValidatorsPerInstanceHandlerAndPopulatesContext() throws Exception {
        ServiceBaseCheck checker = new ServiceBaseCheck(null, PARAMS, null, null);
        RecordingHandler handler = new RecordingHandler();
        checker.handlerRegistry().register(BlockType.BLOCKTYPE_USERDATA, handler);

        Block block = block(BlockType.BLOCKTYPE_USERDATA);
        BlockStoreInterface store = mock(BlockStoreInterface.class);

        ServiceBaseConnect connector = checker.newServiceBaseConnect();
        assertSame(handler, connector.handlerFor(BlockType.BLOCKTYPE_USERDATA).orElseThrow(),
                "connect must select the same handler as validation");
        connector.connectTypeSpecificUTXOs(block, store);

        assertEquals(1, handler.contexts.size());
        SolidityContext ctx = handler.contexts.get(0);
        assertEquals(block, ctx.block());
        assertSame(store, ctx.store());
        assertEquals(5L, ctx.height());
        assertEquals(block.getHash(), ctx.blockHash());
        assertFalse(ctx.confirmation(), "connect runs before confirmation");
        assertEquals(SolidityContext.Mode.CONNECT, ctx.mode());
        assertTrue(ctx.isConnectContext());
        assertFalse(ctx.throwExceptions());
        assertThrows(IllegalStateException.class, ctx::chainlength,
                "connect must not expose the node-local evaluation chainlength as branch data");
        assertNull(ctx.connectBranchAnchor(),
                "no branch snapshot was supplied for this connect pass");
        assertThrows(IllegalStateException.class, ctx::branchAnchor,
                "connect has no branch anchor; null must not look like a real branch position");
        assertThrows(IllegalStateException.class, ctx::rejectedReferences);
        assertThrows(IllegalStateException.class, ctx::confirmingBeacon);
        assertThrows(IllegalStateException.class, ctx::referenceVerdict);
    }

    @Test
    void connectContextCarriesTheExplicitBranchAnchorSuppliedByTheCaller() throws Exception {
        ServiceBaseCheck checker = new ServiceBaseCheck(null, PARAMS, null, null);
        RecordingHandler handler = new RecordingHandler();
        checker.handlerRegistry().register(BlockType.BLOCKTYPE_USERDATA, handler);

        Block block = block(BlockType.BLOCKTYPE_USERDATA);
        Sha256Hash anchor = Sha256Hash.of("branch-anchor".getBytes());
        checker.connectTypeSpecificUTXOs(block, mock(BlockStoreInterface.class), anchor);

        assertEquals(1, handler.contexts.size());
        SolidityContext ctx = handler.contexts.get(0);
        assertEquals(anchor, ctx.connectBranchAnchor());
        assertEquals(anchor, ctx.branchAnchor());
        assertThrows(IllegalStateException.class, ctx::chainlength);
    }

    @Test
    void connectHandlerCannotSilentlyTreatMissingBranchDataAsReal() {
        ServiceBaseCheck checker = new ServiceBaseCheck(null, PARAMS, null, null);
        BlockTypeHandler branchReader = new BlockTypeHandler() {
            @Override
            public void connect(SolidityContext ctx) {
                ctx.branchAnchor();
            }
        };
        checker.handlerRegistry().register(BlockType.BLOCKTYPE_USERDATA, branchReader);

        Block block = block(BlockType.BLOCKTYPE_USERDATA);
        assertThrows(IllegalStateException.class, () -> checker.newServiceBaseConnect()
                .connectTypeSpecificUTXOs(block, mock(BlockStoreInterface.class)));
    }

    @Test
    void connectHandlerReadingChainlengthFailsClosed() {
        ServiceBaseCheck checker = new ServiceBaseCheck(null, PARAMS, null, null);
        BlockTypeHandler chainlengthReader = new BlockTypeHandler() {
            @Override
            public void connect(SolidityContext ctx) {
                ctx.chainlength();
            }
        };
        checker.handlerRegistry().register(BlockType.BLOCKTYPE_USERDATA, chainlengthReader);

        Block block = block(BlockType.BLOCKTYPE_USERDATA);
        assertThrows(IllegalStateException.class, () -> checker.newServiceBaseConnect()
                .connectTypeSpecificUTXOs(block, mock(BlockStoreInterface.class)));
    }

    @Test
    void requiredTypeWithoutHandlerFailsClosedInsteadOfSkippingConnect() {
        BlockTypeHandlerRegistry empty = new BlockTypeHandlerRegistry();
        ServiceBaseConnect connector = new ServiceBaseConnect(null, PARAMS, null, null, empty);
        for (BlockType type : List.of(BlockType.BLOCKTYPE_ORDER_OPEN, BlockType.BLOCKTYPE_ORDER_CANCEL,
                BlockType.BLOCKTYPE_CONTRACT_EVENT, BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL)) {
            Block block = block(type);
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> connector.connectTypeSpecificUTXOs(block, mock(BlockStoreInterface.class)),
                    type + " connect inserts consensus-visible state and cannot be a silent no-op");
            assertTrue(error.getMessage().contains(type.name()));
        }
    }

    @Test
    void malformedTokenConnectPayloadIsConsensusInvalidNotRetryable() {
        ServiceBaseConnect connector = new ServiceBaseConnect(null, PARAMS, null, null);
        Block block = block(BlockType.BLOCKTYPE_TOKEN_CREATION);
        Transaction tx = new Transaction(PARAMS);
        tx.setDataClassName("TokenInfo");
        tx.setData(new byte[] { 1, 2, 3 });
        block.addTransaction(tx);

        assertThrows(BlockInvalidException.class,
                () -> connector.connectToken(block, mock(BlockStoreInterface.class)));
    }

    @Test
    void tokenConnectWithoutPayloadIsConsensusInvalid() {
        ServiceBaseConnect connector = new ServiceBaseConnect(null, PARAMS, null, null);
        Block empty = block(BlockType.BLOCKTYPE_TOKEN_CREATION);

        assertThrows(BlockInvalidException.class,
                () -> connector.connectToken(empty, mock(BlockStoreInterface.class)));
        assertTrue(empty.getTransactions().isEmpty());
    }

    @org.junit.jupiter.api.AfterEach
    void clearConfigurationHealth() {
        ConnectConfigurationHealth.clearAllForTests();
    }

    @Test
    void noOpHandlerForStatefulTypeFailsClosedInsteadOfSkippingConnect() {
        BlockTypeHandlerRegistry registry = new BlockTypeHandlerRegistry();
        ServiceBaseConnect connector = new ServiceBaseConnect(null, PARAMS, null, null, registry);
        for (BlockType type : List.of(BlockType.BLOCKTYPE_TOKEN_CREATION, BlockType.BLOCKTYPE_ORDER_OPEN,
                BlockType.BLOCKTYPE_ORDER_CANCEL, BlockType.BLOCKTYPE_CONTRACT_EVENT,
                BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL)) {
            registry.register(type, new BlockTypeHandler() {
                @Override
                public boolean connectStateRequired() {
                    return true;
                }
            });
            Block block = block(type);
            ConnectConfigurationException error = assertThrows(ConnectConfigurationException.class,
                    () -> connector.connectTypeSpecificUTXOs(block, mock(BlockStoreInterface.class)),
                    type + " requires connect state but inherits the no-op connect");
            assertTrue(error.getMessage().contains(type.name()));
            assertTrue(ConnectConfigurationHealth.hasFailures(),
                    "a local configuration failure must be visible to readiness");
        }
    }

    @Test
    void statefulHandlerWithConnectImplementationPasses() throws Exception {
        ServiceBaseCheck checker = new ServiceBaseCheck(null, PARAMS, null, null);
        RecordingHandler handler = new RecordingHandler() {
            @Override
            public boolean connectStateRequired() {
                return true;
            }
        };
        checker.handlerRegistry().register(BlockType.BLOCKTYPE_ORDER_OPEN, handler);
        checker.newServiceBaseConnect()
                .connectTypeSpecificUTXOs(block(BlockType.BLOCKTYPE_ORDER_OPEN), mock(BlockStoreInterface.class));
        assertEquals(1, handler.contexts.size());
        assertFalse(ConnectConfigurationHealth.hasFailures());
    }

    @Test
    void branchAnchoredConnectWithoutResolvableAnchorDefersInsteadOfUsingNull() {
        ServiceBaseCheck checker = new ServiceBaseCheck(null, PARAMS, null, null);
        RecordingHandler handler = new RecordingHandler() {
            @Override
            public boolean connectStateRequired() {
                return true;
            }

            @Override
            public boolean connectUsesBranchAnchor() {
                return true;
            }
        };
        checker.handlerRegistry().register(BlockType.BLOCKTYPE_ORDER_OPEN, handler);
        Block block = block(BlockType.BLOCKTYPE_ORDER_OPEN);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.exception.VerificationException.MissingDependencyException.class,
                () -> checker.newServiceBaseConnect().connectTypeSpecificUTXOs(block, store),
                "an unresolved branch anchor must defer, never invoke connect with null");
        assertTrue(handler.contexts.isEmpty());
    }

    @Test
    void branchAnchoredConnectUsesExplicitAnchor() throws Exception {
        ServiceBaseCheck checker = new ServiceBaseCheck(null, PARAMS, null, null);
        RecordingHandler handler = new RecordingHandler() {
            @Override
            public boolean connectStateRequired() {
                return true;
            }

            @Override
            public boolean connectUsesBranchAnchor() {
                return true;
            }
        };
        checker.handlerRegistry().register(BlockType.BLOCKTYPE_ORDER_OPEN, handler);
        Sha256Hash anchor = Sha256Hash.of("explicit-anchor".getBytes());
        checker.connectTypeSpecificUTXOs(block(BlockType.BLOCKTYPE_ORDER_OPEN),
                mock(BlockStoreInterface.class), anchor);
        assertEquals(1, handler.contexts.size());
        assertEquals(anchor, handler.contexts.get(0).connectBranchAnchor());
    }
}
