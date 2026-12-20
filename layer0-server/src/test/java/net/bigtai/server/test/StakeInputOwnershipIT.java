package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.service.StakeService;
import net.bigtai.server.service.base.ServiceBaseCheck;
import net.bigtai.store.BlockStoreInterface;

/** A STAKE block must not be able to bond a UTXO its signer does not own. */
public class StakeInputOwnershipIT extends AbstractIntegrationTest {

    private BlockStoreInterface store;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        store = storeService.getStore();
    }

    private UTXO fund(PQKey owner) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        UTXO u = new UTXO();
        u.setHash(genesis.getTransactions().get(0).getHash());
        u.setIndex(2_000_000_000L + System.nanoTime() % 1_000_000L);
        u.setValue(new Coin(StakeService.MIN_STAKE.add(BigInteger.valueOf(100_000)),
                NetworkParameters.BIGT_AI_TOKENID));
        u.setCoinbase(true);
        u.setScript(ScriptBuilder.createOutputScript(owner));
        u.setAddress(Address.fromHash160(networkParameters, Utils.sha256hash160(owner.getPubKey())).toBase58());
        u.setBlockHash(genesis.getHash());
        u.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        u.setConfirmed(true);
        u.setSpent(false);
        store.addUnspentTransactionOutput(new ArrayList<>(List.of(u)));
        return u;
    }

    /** Same construction as StakeService.processDeposit, but the signer is chosen by the test. */
    private Block stakeBlock(UTXO utxo, PQKey depositKey) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block b = Block.createBlock(networkParameters, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_STAKE);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        Script script = utxo.getScript();
        TransactionInput in = tx.addInput(utxo.getBlockHash(), utxo.getTxHash(), utxo.getIndex(), script);
        tx.addOutput(utxo.getValue().subtract(Coin.FEE_DEFAULT), depositKey);
        byte[] proof = depositKey.sign(StakeService.stakeProofHash(depositKey.getPubKey(),
                utxo.getBlockHash(), utxo.getTxHash(), utxo.getIndex())).serialize();
        tx.setData(StakeService.buildStakeDepositData(depositKey.getPubKey(), depositKey.getPubKey(), proof,
                net.bigtai.server.service.RandaoService.proposerCommitment(depositKey)));
        Sha256Hash sighash = tx.hashForSignature(0, script.getProgram(), Transaction.SigHash.ALL, false);
        in.setScriptSig(ScriptBuilder.createInputScriptForPQ(depositKey.sign(sighash), depositKey));
        b.addTransaction(tx);
        return b;
    }

    private ServiceBaseCheck checker() {
        return new ServiceBaseCheck(serverConfiguration, networkParameters, cacheBlockService, jsonmapper);
    }

    @Test
    public void stakeWithoutProofOfPossessionIsRejected() throws Exception {
        PQKey validator = PQKey.createNew();
        UTXO own = fund(validator);
        Block b = stakeBlockWithoutProof(own, validator);
        assertThrows(Exception.class, () -> checker().checkSolidity(b, true, store, false),
                "H6: a STAKE that does not prove possession of its validator key must be rejected");
    }

    /** The same block shape, but with the pre-H6 payload (no proof of possession). */
    private Block stakeBlockWithoutProof(UTXO utxo, PQKey depositKey) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block b = Block.createBlock(networkParameters, genesis, genesis);
        b.setBlockType(BlockType.BLOCKTYPE_STAKE);
        Transaction tx = new Transaction(networkParameters);
        tx.setDataClassName(StakeService.STAKE_DATA_CLASS);
        tx.setData(StakeService.buildStakeDepositData(depositKey.getPubKey(), depositKey.getPubKey(), null,
                net.bigtai.server.service.RandaoService.proposerCommitment(depositKey)));
        Script script = utxo.getScript();
        TransactionInput in = tx.addInput(utxo.getBlockHash(), utxo.getTxHash(), utxo.getIndex(), script);
        tx.addOutput(utxo.getValue().subtract(Coin.FEE_DEFAULT), depositKey);
        Sha256Hash sighash = tx.hashForSignature(0, script.getProgram(), Transaction.SigHash.ALL, false);
        in.setScriptSig(ScriptBuilder.createInputScriptForPQ(depositKey.sign(sighash), depositKey));
        b.addTransaction(tx);
        return b;
    }

    @Test
    public void stakeOfAnotherKeysUtxoIsRejected() throws Exception {
        UTXO victims = fund(PQKey.createNew());
        Block theft = stakeBlock(victims, PQKey.createNew());
        assertThrows(Exception.class, () -> checker().checkSolidity(theft, true, store, false));
    }

    @Test
    public void stakeOfOwnUtxoIsAccepted() throws Exception {
        PQKey validator = PQKey.createNew();
        Block own = stakeBlock(fund(validator), validator);
        assertFalse(checker().checkSolidity(own, true, store, false).isFailState());
    }
}
