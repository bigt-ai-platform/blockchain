package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.StakeService;
import net.bigtai.store.BlockStoreInterface;

/**
 * R-3 (2026-12-15 review): the slashing-refund release lookup used to return
 * "cannot decide yet" BEFORE the value-conservation and script checks. A
 * validator could therefore spend a refund output into more value than it
 * holds while the node deferred forever.
 */
class SlashingRefundValueConservationTest {

    @Test
    void aRefundSpendThatCreatesValueFailsEvenWhenTheReleaseEpochIsUndecidable() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block slashing = Block.createBlock(params, genesis, genesis);
        slashing.setBlockType(BlockType.BLOCKTYPE_SLASHING);

        Sha256Hash refundTx = Sha256Hash.of("refund-tx".getBytes());
        long refundIndex = StakeService.SLASHING_REFUND_OUTPUT_INDEX;

        Block spend = Block.createBlock(params, genesis, genesis);
        spend.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        Transaction tx = new Transaction(params);
        tx.addInput(slashing.getHash(), refundTx, refundIndex, new Script(new byte[] { 0x51 }));
        // 20 out from a 10-value refund: value is created.
        tx.addOutput(new Coin(BigInteger.valueOf(20), NetworkParameters.BIGT_AI_TOKENID),
                new Script(new byte[] { 0x51 }));
        spend.addTransaction(tx);
        spend.invalidateTransactionHashes();

        UTXO refund = new UTXO();
        refund.setBlockHash(slashing.getHash());
        refund.setHash(refundTx);
        refund.setIndex(refundIndex);
        refund.setValue(new Coin(BigInteger.TEN, NetworkParameters.BIGT_AI_TOKENID));
        refund.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        refund.setScript(new Script(new byte[] { 0x51 }));
        refund.setConfirmed(true);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(genesis.getHash())).thenReturn(genesis);
        when(store.get(slashing.getHash())).thenReturn(slashing);
        when(store.get(any())).thenReturn(null);
        when(store.getTransactionOutputs(anyList())).thenReturn(Map.of(
                tx.getInputs().get(0).getOutpoint(), refund));

        ServiceBaseCheck check = new ServiceBaseCheck(null, params, null, null);
        Method method = ServiceBaseCheck.class.getDeclaredMethod("checkFullTransactionalSolidity",
                Block.class, long.class, boolean.class, BlockStoreInterface.class);
        method.setAccessible(true);

        SolidityState state = (SolidityState) method.invoke(check, spend, 1L, false, store);

        assertTrue(state.isFailState(),
                "outputs above inputs must Fail even when the refund release epoch is undecidable");
    }
}
