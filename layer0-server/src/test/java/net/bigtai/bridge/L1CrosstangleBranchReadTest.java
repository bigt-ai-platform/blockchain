package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.util.EnumSet;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Transaction;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptOpCodes;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.handler.SolidityContext;
import net.bigtai.store.BlockStoreInterface;

/**
 * Bridge consensus reads must use the configured script flags and chain-derived
 * bond state, never always-on flags or a node-local stake row.
 */
public class L1CrosstangleBranchReadTest {

    private static final class NoCltvParams extends TestParams {
        @Override
        public EnumSet<Script.VerifyFlag> getTransactionVerificationFlags() {
            return EnumSet.of(Script.VerifyFlag.P2SH);
        }
    }

    private Block crosstangle(NetworkParameters params, Transaction tx) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block block = Block.createBlock(params, genesis, genesis);
        block.setBlockType(BlockType.BLOCKTYPE_CROSSTANGLE);
        block.setHeight(1L);
        block.addTransaction(tx);
        return block;
    }

    private UTXO utxo(Sha256Hash blockHash, Sha256Hash txHash, Script script) {
        UTXO utxo = new UTXO();
        utxo.setBlockHash(blockHash);
        utxo.setHash(txHash);
        utxo.setIndex(0L);
        utxo.setValue(Coin.valueOf(1000, NetworkParameters.BIGT_AI_TOKENID));
        utxo.setScript(script);
        return utxo;
    }

    @Test
    public void conservationUsesConfiguredVerificationFlagsNotAllFlags() throws Exception {
        NetworkParameters params = new NoCltvParams();
        Sha256Hash outBlock = Sha256Hash.of("flag-utxo-block".getBytes());
        Sha256Hash outTx = Sha256Hash.of("flag-utxo-tx".getBytes());
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(outBlock, outTx, 0L))
                .thenReturn(utxo(outBlock, outTx,
                        new Script(new byte[] { (byte) ScriptOpCodes.OP_CHECKLOCKTIMEVERIFY })));

        Transaction tx = new Transaction(params);
        tx.addInput(outBlock, outTx, 0L, new Script(new byte[] { 0x51 }));
        tx.addOutput(Coin.valueOf(1000, NetworkParameters.BIGT_AI_TOKENID),
                Address.fromHash160(params, Utils.sha256hash160(PQKey.createNew().getPubKey())));
        Block block = crosstangle(params, tx);

        L1CrosstangleHandler configured = new L1CrosstangleHandler(new BridgeConfiguration(), params);
        SolidityState state = configured.checkFull(SolidityContext.builder()
                .block(block).store(store).height(1L).chainlength(0L).throwExceptions(true).build());
        assertEquals(SolidityState.State.Success, state.getState(),
                "a chain that disables CHECKLOCKTIMEVERIFY must not be forced to ALL_VERIFY_FLAGS");

        L1CrosstangleHandler cltv = new L1CrosstangleHandler(new BridgeConfiguration(), new TestParams());
        SolidityState cltvState = cltv.checkFull(SolidityContext.builder()
                .block(crosstangle(new TestParams(), tx)).store(store)
                .height(1L).chainlength(0L).throwExceptions(true).build());
        assertTrue(cltvState.isFailState(),
                "the same spend must fail when the configured flags enable CHECKLOCKTIMEVERIFY");
    }

    @Test
    public void staleLocalStakeRowDoesNotGuardBridgeOutput() throws Exception {
        NetworkParameters params = new TestParams();
        Sha256Hash outBlock = Sha256Hash.of("stale-bond-block".getBytes());
        Sha256Hash outTx = Sha256Hash.of("stale-bond-tx".getBytes());
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getTransactionOutput(outBlock, outTx, 0L))
                .thenReturn(utxo(outBlock, outTx, new Script(new byte[] { 0x51 })));
        StakeRecord stale = new StakeRecord();
        stale.setAmount(BigInteger.valueOf(1000));
        stale.setBlockHash(outBlock);
        stale.setTxHash(outTx);
        when(store.getStakeDepositByOutput(outBlock, outTx)).thenReturn(stale);

        Transaction tx = new Transaction(params);
        tx.addInput(outBlock, outTx, 0L, new Script(new byte[] { 0x51 }));
        tx.addOutput(Coin.valueOf(1000, NetworkParameters.BIGT_AI_TOKENID),
                Address.fromHash160(params, Utils.sha256hash160(PQKey.createNew().getPubKey())));

        L1CrosstangleHandler handler = new L1CrosstangleHandler(new BridgeConfiguration(), params);
        SolidityState state = handler.checkFull(SolidityContext.builder()
                .block(crosstangle(params, tx)).store(store)
                .height(1L).chainlength(0L).throwExceptions(true).build());
        assertEquals(SolidityState.State.Success, state.getState(),
                "a node-local stake row without chain bond evidence must not reject the spend");
    }
}
