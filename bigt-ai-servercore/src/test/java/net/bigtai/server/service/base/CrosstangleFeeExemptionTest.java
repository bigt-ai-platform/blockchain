package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.store.BlockStoreInterface;

/**
 * V3 (2026-12-17 review): only a verified-anchor CROSSTANGLE or a bridge
 * peg-out that spends a vault output is fee-exempt. An ordinary CROSSTANGLE
 * must pay the normal fee.
 */
class CrosstangleFeeExemptionTest {

    @Test
    void aPlainCrosstangleSpendIsNotAFeeExemptVaultSpend() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.isVaultOutput(any(), anyLong())).thenReturn(false);
        assertFalse(ServiceBaseCheck.isVaultSpend(crosstangleSpend(), store),
                "a non-vault CROSSTANGLE must pay the fee");
    }

    @Test
    void aBridgeVaultSpendIsFeeExempt() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.isVaultOutput(any(), anyLong())).thenReturn(true);
        assertTrue(ServiceBaseCheck.isVaultSpend(crosstangleSpend(), store),
                "a peg-out spending a vault output is a protocol message");
    }

    @Test
    void aSoleAnchorMessageIsFeeExempt() {
        TestParams params = new TestParams();
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        block.addTransaction(new Transaction(params));
        assertTrue(ServiceBaseCheck.isSoleAnchorMessage(block));
    }

    @Test
    void anAnchorPlusAValueTransactionIsNotFeeExempt() {
        TestParams params = new TestParams();
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        block.addTransaction(new Transaction(params));
        Transaction value = new Transaction(params);
        value.addOutput(net.bigtai.core.Coin.COIN,
                net.bigtai.core.ECKey.fromPrivate(java.math.BigInteger.valueOf(7)));
        block.addTransaction(value);
        assertFalse(ServiceBaseCheck.isSoleAnchorMessage(block));
    }

    @Test
    void anAnchorCarrierWithAnOutputIsNotFeeExempt() {
        TestParams params = new TestParams();
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addOutput(net.bigtai.core.Coin.COIN,
                net.bigtai.core.ECKey.fromPrivate(java.math.BigInteger.valueOf(8)));
        block.addTransaction(tx);
        assertFalse(ServiceBaseCheck.isSoleAnchorMessage(block));
    }

    private static Block crosstangleSpend() {
        TestParams params = new TestParams();
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(Sha256Hash.of("vault-block".getBytes()), Sha256Hash.of("vault-tx".getBytes()), 0,
                new Script(new byte[] { 0x51 }));
        block.addTransaction(tx);
        return block;
    }
}
