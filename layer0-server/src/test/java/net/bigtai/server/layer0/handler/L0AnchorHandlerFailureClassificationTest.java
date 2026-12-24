package net.bigtai.server.layer0.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Proxy;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.exception.BlockInvalidException;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.bridge.AnchorService;
import net.bigtai.bridge.LayerAnchor;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * C1 (2026-12-23 review): a store read failure during CROSSTANGLE validation
 * is a deferral, never a permanent Invalid verdict. Deterministic value-rule
 * failures still fail the block.
 */
class L0AnchorHandlerFailureClassificationTest {

    private static final TestParams PARAMS = new TestParams();

    @Test
    void aStoreReadFailureOnAnInputDefersInsteadOfInvalidating() {
        Block block = crosstangleBlock();
        Transaction tx = new Transaction(PARAMS);
        tx.addInput(Sha256Hash.of("funding-block".getBytes()), Sha256Hash.of("funding-tx".getBytes()), 0,
                new net.bigtai.script.Script(new byte[] {}));
        block.addTransaction(tx);

        BlockStoreInterface store = (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    if ("getTransactionOutput".equals(method.getName())) {
                        throw new BlockStoreException("transient database read failure");
                    }
                    return defaultReturn(method.getReturnType());
                });

        L0AnchorHandler handler = new L0AnchorHandler(null, null);
        SolidityState state = handler.checkFull(ctx(block, store));
        assertEquals(SolidityState.State.MissingCalculation, state.getState(),
                "getTransactionOutput failure must defer, not permanently reject a valid block");
    }

    @Test
    void valueCreationWithoutInputsIsStillAnInvalidVerdict() {
        Block block = crosstangleBlock();
        Transaction tx = new Transaction(PARAMS);
        tx.addOutput(Coin.valueOf(5, net.bigtai.params.NetworkParameters.BIGT_AI_TOKENID_STRING),
                new net.bigtai.script.Script(new byte[] {}));
        block.addTransaction(tx);

        BlockStoreInterface store = emptyStore();
        L0AnchorHandler handler = new L0AnchorHandler(null, null);
        SolidityState state = handler.checkFull(ctx(block, store));
        assertEquals(SolidityState.State.Invalid, state.getState(),
                "a zero-input value-creating CROSSTANGLE tx is deterministic Invalid");
    }

    @Test
    void aConservingBlockStillSucceeds() {
        Block block = crosstangleBlock();
        block.addTransaction(new Transaction(PARAMS));

        BlockStoreInterface store = emptyStore();
        L0AnchorHandler handler = new L0AnchorHandler(null, null);
        SolidityState state = handler.checkFull(ctx(block, store));
        assertEquals(SolidityState.State.Success, state.getState());
    }

    @Test
    void anchorValidationStoreFailureDefersButDeterministicInvalidFails() throws Exception {
        Block block = crosstangleBlock();
        Transaction tx = new Transaction(PARAMS);
        tx.setDataClassName("LayerAnchor");
        LayerAnchor anchor = new LayerAnchor("ordermatch", "ordermatch:32",
                Sha256Hash.of("anchor-head".getBytes()), 32,
                Sha256Hash.of("anchor-root".getBytes()), null, new net.bigtai.core.MerkleProof(),
                null);
        tx.setData(anchor.toByteArray());
        block.addTransaction(tx);

        AnchorService anchorService = mock(AnchorService.class);
        doThrow(new BlockStoreException("branch read failed"))
                .when(anchorService).validateNewAnchor(any(), nullable(Sha256Hash.class), any());
        L0AnchorHandler handler = new L0AnchorHandler(anchorService, null);
        SolidityState deferred = handler.checkFull(ctx(block, emptyStore()));
        assertEquals(SolidityState.State.MissingCalculation, deferred.getState(),
                "C5: a failed branch read must defer, never permanently invalidate");

        AnchorService invalidService = mock(AnchorService.class);
        doThrow(new BlockInvalidException("stale anchor"))
                .when(invalidService).validateNewAnchor(any(), nullable(Sha256Hash.class), any());
        SolidityState invalid = new L0AnchorHandler(invalidService, null)
                .checkFull(ctx(block, emptyStore()));
        assertEquals(SolidityState.State.Invalid, invalid.getState(),
                "a deterministic anchor rule failure is Invalid");
    }

    private static Block crosstangleBlock() {
        Block block = Block.setBlock7(PARAMS, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        return block;
    }

    private static SolidityContext ctx(Block block, BlockStoreInterface store) {
        return SolidityContext.builder().block(block).store(store)
                .blockHash(block.getHash()).confirmation(false).build();
    }

    private static BlockStoreInterface emptyStore() {
        return (BlockStoreInterface) Proxy.newProxyInstance(
                L0AnchorHandlerFailureClassificationTest.class.getClassLoader(),
                new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> defaultReturn(method.getReturnType()));
    }

    private static Object defaultReturn(Class<?> type) {
        if (type == boolean.class) {
            return false;
        }
        if (type == long.class) {
            return 0L;
        }
        if (type == int.class) {
            return 0;
        }
        return null;
    }
}
