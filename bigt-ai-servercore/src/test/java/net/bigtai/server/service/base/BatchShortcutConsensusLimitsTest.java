package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutput;
import net.bigtai.exception.VerificationException.InvalidTransactionException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * C-5 batch path (2026-12-22 consensus review): blocks confirmed through the
 * producer batch shortcut skip the UTXO/script pass, so the explicit size and
 * sigop ceilings in {@code checkFullTransactionalSolidity} must reject blocks
 * every non-producer peer would reject.
 */
class BatchShortcutConsensusLimitsTest {

    private final NetworkParameters params = new TestParams();

    @Test
    void batchShortcutRejectsATransactionAboveMaxTxBytesBeforeTheShortcut() throws Exception {
        Block block = block(BlockType.BLOCKTYPE_TRANSFER);
        Transaction tx = new Transaction(params);
        tx.setData(new byte[NetworkParameters.MAX_TX_BYTES + 1]);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();

        Throwable cause = callBatch(block);
        assertTrue(cause instanceof InvalidTransactionException, String.valueOf(cause));
        assertTrue(cause.getMessage().contains("consensus size limit"), cause.getMessage());
    }

    @Test
    void batchShortcutRejectsABlockAboveTheConsensusSigopCeiling() throws Exception {
        Block block = block(BlockType.BLOCKTYPE_TRANSFER);
        int ops = (NetworkParameters.MAX_BLOCK_SIGOPS / 20) + 2;
        byte[] script = new byte[ops];
        java.util.Arrays.fill(script, (byte) 0xae); // OP_CHECKMULTISIG (counted as 20 sigops)
        Transaction tx = new Transaction(params);
        tx.addOutput(new TransactionOutput(params, tx, Coin.valueOf(1), script));
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        assertTrue(tx.getSigOpCount() > NetworkParameters.MAX_BLOCK_SIGOPS,
                "fixture must exceed the block sigop ceiling");

        Throwable cause = callBatch(block);
        assertTrue(cause instanceof InvalidTransactionException, String.valueOf(cause));
        assertTrue(cause.getMessage().contains("sigop limit"), cause.getMessage());
    }

    private Block block(BlockType type) throws Exception {
        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(params);
        Block b = Block.createBlock(params, genesis, genesis);
        b.setBlockType(type);
        b.setHeight(1);
        return b;
    }

    private Throwable callBatch(Block block) throws Exception {
        ServiceBaseCheck check = new ServiceBaseCheck(null, params, null, null);
        Method m = ServiceBaseCheck.class.getDeclaredMethod("checkFullTransactionalSolidity",
                Block.class, long.class, boolean.class, BlockStoreInterface.class, boolean.class);
        m.setAccessible(true);
        try {
            m.invoke(check, block, 1L, true, null, true);
        } catch (InvocationTargetException e) {
            return e.getCause();
        }
        throw new AssertionError("batch validation accepted a consensus-invalid block");
    }
}
