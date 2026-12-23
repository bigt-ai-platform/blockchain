package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.store.BlockStoreInterface;

/**
 * A veto propagates through the funding chain: order -> transfer T -> transfer
 * U. T is not itself vetoed, so a direct-input check would admit the order even
 * though its value ultimately comes from a rejected block.
 */
class OrderFundingSupportTest {

    private final TestParams params = new TestParams();

    private Block blockWithInput(BlockType type, Sha256Hash dependency) {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, type.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(dependency, Sha256Hash.of("tx".getBytes(StandardCharsets.UTF_8)), 0,
                new net.bigtai.script.Script(new byte[] {}));
        block.addTransaction(tx);
        return block;
    }

    @Test
    void aVetoDeeperInTheFundingChainReachesTheOrder() throws Exception {
        Sha256Hash u = Sha256Hash.of("u".getBytes(StandardCharsets.UTF_8));
        Block t = blockWithInput(BlockType.BLOCKTYPE_TRANSFER, u);
        Sha256Hash tHash = t.getHash();
        Block order = blockWithInput(BlockType.BLOCKTYPE_ORDER_OPEN, tHash);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockEvaluationsByhashs(tHash))
                .thenReturn(BlockEvaluation.build(tHash, 1, -1, 0, 0, 0, false));
        when(store.getBlockEvaluationsByhashs(u))
                .thenReturn(BlockEvaluation.build(u, 1, -1, 0, 0, -1, false));
        when(store.getBlockWrap(tHash))
                .thenReturn(new BlockWrap(t, BlockEvaluation.build(tHash, 1, -1, 0, 0, 0, false), params));

        assertTrue(OrderFundingSupport.spendsVetoedFunding(order, store),
                "the rejected ancestor vetoes the order through the unconfirmed transfer");
    }

    @Test
    void aCleanFundingChainIsAdmitted() throws Exception {
        Sha256Hash u = Sha256Hash.of("clean-u".getBytes(StandardCharsets.UTF_8));
        Block t = blockWithInput(BlockType.BLOCKTYPE_TRANSFER, u);
        Sha256Hash tHash = t.getHash();
        Block order = blockWithInput(BlockType.BLOCKTYPE_ORDER_OPEN, tHash);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockEvaluationsByhashs(tHash))
                .thenReturn(BlockEvaluation.build(tHash, 1, -1, 0, 0, 0, false));
        when(store.getBlockEvaluationsByhashs(u))
                .thenReturn(BlockEvaluation.build(u, 1, -1, 0, 0, 0, false));
        when(store.getBlockWrap(tHash))
                .thenReturn(new BlockWrap(t, BlockEvaluation.build(tHash, 1, -1, 0, 0, 0, false), params));

        assertFalse(OrderFundingSupport.spendsVetoedFunding(order, store));
    }

    @Test
    void confirmedFundingIsAnAcceptedAnchor() throws Exception {
        Sha256Hash u = Sha256Hash.of("old-veto".getBytes(StandardCharsets.UTF_8));
        Block t = blockWithInput(BlockType.BLOCKTYPE_TRANSFER, u);
        Sha256Hash tHash = t.getHash();
        Block order = blockWithInput(BlockType.BLOCKTYPE_ORDER_OPEN, tHash);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        // T is confirmed: its output is accepted history, so a veto on an
        // ancestor does not reach the order through it.
        when(store.getBlockEvaluationsByhashs(tHash))
                .thenReturn(BlockEvaluation.build(tHash, 1, 1, 0, 0, 2, true));
        when(store.getRewardChainLength(tHash)).thenReturn(1L);
        when(store.getRewardConfirmedAtHeight(1L))
                .thenReturn(new TXReward(tHash, true, false, Sha256Hash.ZERO_HASH,
                        Sha256Hash.ZERO_HASH, 1L));

        assertFalse(OrderFundingSupport.spendsVetoedFunding(order, store));
    }

    @Test
    void aStaleLocalSolidFlagDoesNotVetoFundingInTheBranchVerdictPath() throws Exception {
        Sha256Hash u = Sha256Hash.of("branch-clean-u".getBytes(StandardCharsets.UTF_8));
        Block t = blockWithInput(BlockType.BLOCKTYPE_TRANSFER, u);
        Sha256Hash tHash = t.getHash();
        Block order = blockWithInput(BlockType.BLOCKTYPE_ORDER_OPEN, tHash);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getBlockEvaluationsByhashs(tHash))
                .thenReturn(BlockEvaluation.build(tHash, 1, -1, 0, 0, 0, false));
        when(store.getBlockEvaluationsByhashs(u))
                .thenReturn(BlockEvaluation.build(u, 1, -1, 0, 0, -1, false));
        when(store.getBlockWrap(tHash))
                .thenReturn(new BlockWrap(t, BlockEvaluation.build(tHash, 1, -1, 0, 0, 0, false), params));

        assertFalse(OrderFundingSupport.spendsVetoedFunding(order, store, java.util.Set.of()),
                "the branch verdict, not a node-local solid<0 parking flag, decides funding vetoes");
    }
}
