package net.bigtai.server.stablecoin;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.server.service.base.ServiceBase;
import net.bigtai.store.BlockStoreInterface;

/**
 * On an ORDER chain a transfer may only confirm value that was itself
 * confirmed: otherwise a transfer spending a vetoed source could confirm and
 * later be treated as accepted funding for an order.
 */
class StablecoinTransferFundingTest {

    /** ORDER-chain parameters: the funding/settlement rule is active. */
    private static final class OrderParams extends TestParams {
        @Override
        public boolean orderSettlementChain() {
            return true;
        }
    }

    private Block transfer(TestParams params, Sha256Hash source) {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(source, Sha256Hash.of("source-tx".getBytes(StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        block.addTransaction(tx);
        return block;
    }

    private boolean preConfirm(Block block, BlockStoreInterface store, TestParams params) throws Exception {
        return preConfirm(block, store, params, null);
    }

    private boolean preConfirm(Block block, BlockStoreInterface store, TestParams params,
            Set<Sha256Hash> rejectedReferences) throws Exception {
        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(params);
        SolidityContext ctx = SolidityContext.builder().block(block).store(store).chainlength(10)
                .confirmation(true).blockHash(block.getHash()).base(base)
                .rejectedReferences(rejectedReferences).build();
        return new StablecoinTransferHandler().checkPreConfirm(ctx);
    }

    @Test
    void aTransferCannotConfirmOnAVetoedSource() throws Exception {
        OrderParams params = new OrderParams();
        Sha256Hash source = Sha256Hash.of("vetoed-source".getBytes(StandardCharsets.UTF_8));
        Block transfer = transfer(params, source);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockEvaluationsByhashs(source))
                .thenReturn(BlockEvaluation.build(source, 1, -1, 0, 0, -1, false));

        assertFalse(preConfirm(transfer, store, params, Set.of(source)),
                "a vetoed source must not be laundered through a confirmed transfer");
    }

    @Test
    void pendingSourceIsDeferredBySelectionNotVetoedByTheHandler() throws Exception {
        OrderParams params = new OrderParams();
        Sha256Hash source = Sha256Hash.of("pending-source".getBytes(StandardCharsets.UTF_8));
        Block transfer = transfer(params, source);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockEvaluationsByhashs(source))
                .thenReturn(BlockEvaluation.build(source, 1, -1, 0, 0, 0, false));

        // A pending source has not been rejected, so the handler does not
        // permanently invalidate the transfer. SettlementReferences defers it
        // instead (see aTransferWithAPendingSourceIsDeferredUntilItConfirms);
        // this predicate is the deterministic veto backstop.
        assertTrue(preConfirm(transfer, store, params));
    }

    @Test
    void aStaleLocalParkedFlagDoesNotVetoABranchAcceptedSource() throws Exception {
        OrderParams params = new OrderParams();
        Sha256Hash source = Sha256Hash.of("parked-source".getBytes(StandardCharsets.UTF_8));
        Block transfer = transfer(params, source);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockEvaluationsByhashs(source))
                .thenReturn(BlockEvaluation.build(source, 1, -1, 0, 0, -1, false));

        assertTrue(preConfirm(transfer, store, params, Set.of()),
                "the local solid<0 parking flag is not a branch veto");
    }

    @Test
    void aTransferOnConfirmedSourceIsAllowed() throws Exception {
        OrderParams params = new OrderParams();
        Sha256Hash source = Sha256Hash.of("confirmed-source".getBytes(StandardCharsets.UTF_8));
        Block transfer = transfer(params, source);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockEvaluationsByhashs(source))
                .thenReturn(BlockEvaluation.build(source, 1, 1, 0, 0, 2, true));

        assertTrue(preConfirm(transfer, store, params));
    }
}
