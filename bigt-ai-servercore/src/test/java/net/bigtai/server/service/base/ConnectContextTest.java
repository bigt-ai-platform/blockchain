package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;

/**
 * Connect must use the same handler the validator used and must hand handlers
 * a well-formed {@link SolidityContext}: the block position, not a default
 * confirmation/unknown-length context.
 */
class ConnectContextTest {

    private static final TestParams PARAMS = new TestParams();

    private static final class RecordingHandler implements BlockTypeHandler {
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
        when(store.getBlockEvaluationsByhashs(block.getHash()))
                .thenReturn(BlockEvaluation.build(block.getHash(), 5L, 9L, 0, 0, 1, false));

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
        assertEquals(9L, ctx.chainlength());
        assertFalse(ctx.confirmation(), "connect runs before confirmation");
        assertEquals(SolidityContext.Mode.CONNECT, ctx.mode());
        assertTrue(ctx.isConnectContext());
        assertFalse(ctx.throwExceptions());
        assertThrows(IllegalStateException.class, ctx::branchAnchor,
                "connect has no branch anchor; null must not look like a real branch position");
        assertThrows(IllegalStateException.class, ctx::rejectedReferences);
        assertThrows(IllegalStateException.class, ctx::confirmingBeacon);
        assertThrows(IllegalStateException.class, ctx::referenceVerdict);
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
    void connectUsesUnknownChainlengthWhenNoEvaluationRowExists() throws Exception {
        ServiceBaseConnect connector = new ServiceBaseConnect(null, PARAMS, null, null);
        RecordingHandler handler = new RecordingHandler();
        connector.handlerRegistry().register(BlockType.BLOCKTYPE_USERDATA, handler);

        Block block = block(BlockType.BLOCKTYPE_USERDATA);
        BlockStoreInterface store = mock(BlockStoreInterface.class);

        connector.connectTypeSpecificUTXOs(block, store);

        assertEquals(1, handler.contexts.size());
        assertEquals(-1L, handler.contexts.get(0).chainlength(),
                "an unknown chainlength must defer height-dependent rules");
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
}
