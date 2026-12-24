package net.bigtai.server.layer0.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.EnumSet;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptOpCodes;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceBase;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;

/**
 * M4 (2026-12-23 review): L0 CROSSTANGLE validation must use the chain's
 * declared script verification flags, not Script.ALL_VERIFY_FLAGS.
 */
class L0CrosstangleFlagsTest {

    private static final class NoCltvParams extends TestParams {
        @Override
        public EnumSet<Script.VerifyFlag> getTransactionVerificationFlags() {
            return EnumSet.of(Script.VerifyFlag.P2SH);
        }
    }

    private static UTXO utxo(Sha256Hash blockHash, Sha256Hash txHash, Script script) {
        UTXO utxo = new UTXO();
        utxo.setBlockHash(blockHash);
        utxo.setHash(txHash);
        utxo.setIndex(0L);
        utxo.setValue(Coin.valueOf(1000, NetworkParameters.BIGT_AI_TOKENID));
        utxo.setScript(script);
        return utxo;
    }

    private static SolidityState check(NetworkParameters params) throws Exception {
        Sha256Hash outBlock = Sha256Hash.of("l0-flag-utxo-block".getBytes());
        Sha256Hash outTx = Sha256Hash.of("l0-flag-utxo-tx".getBytes());
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(outBlock, outTx, 0L))
                .thenReturn(utxo(outBlock, outTx,
                        new Script(new byte[] { (byte) ScriptOpCodes.OP_CHECKLOCKTIMEVERIFY })));

        Transaction tx = new Transaction(params);
        tx.addInput(outBlock, outTx, 0L, new Script(new byte[] { 0x51 }));
        tx.addOutput(Coin.valueOf(1000, NetworkParameters.BIGT_AI_TOKENID),
                Address.fromHash160(params, Utils.sha256hash160(PQKey.createNew().getPubKey())));

        Block genesis = net.bigtai.core.UtilGeneseBlock.createGenesis(params);
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        block.setHeight(1L);
        block.addTransaction(tx);

        ServiceBase base = mock(ServiceBase.class);
        when(base.getNetworkParameters()).thenReturn(params);
        SolidityContext ctx = SolidityContext.builder()
                .block(block).store(store).height(1L).chainlength(0L)
                .base(base).throwExceptions(true).build();
        return new L0AnchorHandler(null, null).checkFull(ctx);
    }

    @Test
    void l0UsesChainFlagsNotAllFlags() throws Exception {
        SolidityState noCltv = check(new NoCltvParams());
        assertEquals(SolidityState.State.Success, noCltv.getState(),
                "a chain disabling CHECKLOCKTIMEVERIFY must not be forced to ALL_VERIFY_FLAGS");

        SolidityState cltv = check(new TestParams());
        assertTrue(cltv.isFailState(),
                "a chain enabling CHECKLOCKTIMEVERIFY must reject the same spend");
    }
}
