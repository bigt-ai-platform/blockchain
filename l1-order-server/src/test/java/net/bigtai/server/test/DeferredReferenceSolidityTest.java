package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BeaconCommitment;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutput;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.crypto.pq.SignatureBundle;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.wallet.FreeStandingTransactionOutput;

/**
 * 2026-12-23 latest review item 2: a declared-but-deferred reference whose
 * dependency is unavailable must not be solidified or required for beacon
 * solidity. The accepted reference T must confirm and O must remain explicitly
 * deferred until its funding dependency S is confirmed by an earlier beacon.
 */
public class DeferredReferenceSolidityTest extends L1OrderIntegrationTest {

    @Test
    public void acceptedReferenceConfirmsWhileDeferredReferenceHasUnavailableDependency()
            throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);

        PQKey walletKey = wallet.walletKeys(null).get(0);
        List<UTXO> initialOutputs = getBalance(false, walletKey);
        assertFalse(initialOutputs.isEmpty(), "precondition: wallet has a bootstrap output");
        Transaction xTx = splitIntoTwoOutputs(getLargeUTXO(initialOutputs), walletKey);
        Block x = createAndAddNextBlockWithTransaction(genesis, genesis, xTx, false);
        Block b0 = makeRewardBlock(x);
        assertNotNull(b0, "precondition: B0 was created");
        assertTrue(getBlockEvaluation(x.getHash(), store).isConfirmed(),
                "precondition: X is confirmed by B0");

        Block tip = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
        List<UTXO> confirmedOutputs = getBalance(false, walletKey);
        assertTrue(confirmedOutputs.size() >= 2,
                "precondition: X has at least two confirmed wallet outputs to fund T and S");

        // T is a valid fee-paying transfer whose funding (X) is already confirmed.
        Transaction tTx = transferTransaction(confirmedOutputs.get(0), walletKey);
        Block t = createAndAddNextBlockWithTransaction(tip, tip, tTx, false);
        assertNotNull(t, "precondition: T block created");
        Transaction tStoredTx = t.getTransactions().get(0);
        UTXO tOut = store.getTransactionOutput(t.getHash(), tStoredTx.getHash(), 0);
        assertNotNull(tOut, "precondition: T's output is stored for the order input");

        // S is the missing DAG parent/dependency for O. It is a valid transfer
        // too, but kept out of the store while B1 is confirmed.
        Transaction sTx = transferTransaction(confirmedOutputs.get(1), walletKey);
        Block s = transferBlock(tip, sTx);
        assertFalse(s.getHash().equals(t.getHash()), "precondition: S and T are distinct blocks");

        // O is a valid transfer spending T's output, but with S as its DAG parent.
        // O is deferred on B1 because its funding T is confirmed by the same
        // beacon, not earlier; its DAG dependency S is unavailable.
        Transaction oTx = transferTransaction(tOut, walletKey);
        Block o = Block.setBlock7(networkParameters, s.getHash(), s.getHash(),
                BlockType.BLOCKTYPE_TRANSFER.name(), s.getTimeSeconds(),
                s.getLastMiningRewardBlock());
        o.setHeight(s.getHeight() + 1);
        o.addTransaction(oTx);
        o.invalidateTransactionHashes();
        store.put(o);

        // B1 declares T (funded by confirmed X) and O (funded by missing S).
        BlockWrap b0Wrap = blockService.getBlockWrap(b0.getHash(), store);
        Block b1 = rewardService.createMiningRewardBlock(b0.getHash(), b0Wrap, b0Wrap, false, store);
        assertNotNull(b1, "precondition: B1 candidate built");
        RewardInfo ri1 = new RewardInfo().parseChecked(b1.getTransactions().get(0).getData());
        ri1.setBlocks(new HashSet<>(Set.of(t.getHash(), o.getHash())));
        b1.getTransactions().get(0).setData(ri1.toByteArray());
        resign(b1);
        blockSaveService.saveBlock(b1, store);
        blockGraph.updateChain(false);

        TXReward head = cacheBlockService.getMaxConfirmedReward(store);
        assertTrue(b1.getHash().equals(head.getBlockHash()),
                "B1 must confirm T even though deferred O's dependency S is unavailable");
        assertTrue(getBlockEvaluation(t.getHash(), store).isConfirmed(),
                "the accepted reference T confirms on B1");
        assertFalse(getBlockEvaluation(o.getHash(), store).isConfirmed(),
                "the deferred reference O is not confirmed by B1");
        ReferenceVerdicts.BranchRecorded atB1 = ReferenceVerdicts.recordedOnBranch(store, b1.getHash());
        assertTrue(atB1.isAccepted(t.getHash()));
        assertTrue(atB1.isDeferred(o.getHash()),
                "O must be recorded deferred, not vetoed or dropped");
        assertFalse(atB1.isVetoed(o.getHash()));

        // Dependency arrives: S is stored and confirmed by B2, while O remains
        // unconfirmed/deferred from B1.
        store.put(s);
        BlockWrap b1Wrap = blockService.getBlockWrap(b1.getHash(), store);
        Block b2 = rewardService.createMiningRewardBlock(b1.getHash(), b1Wrap, b1Wrap, false, store);
        assertNotNull(b2, "precondition: B2 candidate built");
        RewardInfo ri2 = new RewardInfo().parseChecked(b2.getTransactions().get(0).getData());
        ri2.setBlocks(new HashSet<>(Set.of(s.getHash())));
        b2.getTransactions().get(0).setData(ri2.toByteArray());
        resign(b2);
        blockSaveService.saveBlock(b2, store);
        blockGraph.updateChain(false);

        head = cacheBlockService.getMaxConfirmedReward(store);
        assertTrue(b2.getHash().equals(head.getBlockHash()), "B2 must confirm S");
        assertTrue(getBlockEvaluation(s.getHash(), store).isConfirmed(),
                "the dependency S arrives and confirms on B2");
        assertFalse(getBlockEvaluation(o.getHash(), store).isConfirmed(),
                "O remains deferred from B1 until its dependency S arrives");

        // B3 re-declares O after S has arrived and T was confirmed earlier: O settles.
        BlockWrap b2Wrap = blockService.getBlockWrap(b2.getHash(), store);
        Block b3 = rewardService.createMiningRewardBlock(b2.getHash(), b2Wrap, b2Wrap, false, store);
        assertNotNull(b3, "precondition: B3 candidate built");
        RewardInfo ri3 = new RewardInfo().parseChecked(b3.getTransactions().get(0).getData());
        ri3.setBlocks(new HashSet<>(Set.of(o.getHash())));
        b3.getTransactions().get(0).setData(ri3.toByteArray());
        resign(b3);
        blockSaveService.saveBlock(b3, store);
        blockGraph.updateChain(false);

        head = cacheBlockService.getMaxConfirmedReward(store);
        assertTrue(b3.getHash().equals(head.getBlockHash()), "B3 must confirm the previously deferred O");
        assertTrue(getBlockEvaluation(o.getHash(), store).isConfirmed(),
                "O settles once its dependency S is confirmed earlier");
        ReferenceVerdicts.BranchRecorded atB3 = ReferenceVerdicts.recordedOnBranch(store, b3.getHash());
        assertTrue(atB3.isAccepted(o.getHash()));
        assertFalse(atB3.isDeferred(o.getHash()));
    }

    /**
     * 2026-12-23 latest review item 2: a deferred reference whose spent source
     * output is not stored at all must not stall connect validation. Only the
     * accepted/selected set (T) is validated and confirmed; O stays deferred.
     */
    @Test
    public void deferredReferenceWithUnavailableSourceOutputDoesNotStallAcceptedReference()
            throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        PQKey walletKey = wallet.walletKeys(null).get(0);
        List<UTXO> initialOutputs = getBalance(false, walletKey);
        assertFalse(initialOutputs.isEmpty(), "precondition: wallet has a bootstrap output");
        Transaction xTx = splitIntoTwoOutputs(getLargeUTXO(initialOutputs), walletKey);
        Block x = createAndAddNextBlockWithTransaction(genesis, genesis, xTx, false);
        Block b0 = makeRewardBlock(x);
        assertNotNull(b0, "precondition: B0 was created");

        Block tip = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
        List<UTXO> confirmedOutputs = getBalance(false, walletKey);
        assertTrue(confirmedOutputs.size() >= 2,
                "precondition: X has at least two confirmed wallet outputs");
        Transaction tTx = transferTransaction(confirmedOutputs.get(0), walletKey);
        Block t = createAndAddNextBlockWithTransaction(tip, tip, tTx, false);
        assertNotNull(t, "precondition: T block created");

        // O is deferred and spends an outpoint of a source block that is not
        // stored anywhere (getTransactionOutput returns null). Confirm-new must
        // validate only accepted T, not this deferred reference.
        Sha256Hash missingSource = Sha256Hash.of(
                "unavailable-deferred-source".getBytes(StandardCharsets.UTF_8));
        Sha256Hash missingTx = Sha256Hash.of(
                "unavailable-deferred-source-tx".getBytes(StandardCharsets.UTF_8));
        Transaction oTx = new Transaction(networkParameters);
        oTx.setVersion(PQConstants.TX_PQ_VERSION);
        oTx.addInput(missingSource, missingTx, 0, new Script(new byte[] { 0x51 }));
        Block o = Block.setBlock7(networkParameters, tip.getHash(), tip.getHash(),
                BlockType.BLOCKTYPE_TRANSFER.name(), tip.getTimeSeconds(),
                tip.getLastMiningRewardBlock());
        o.setHeight(tip.getHeight() + 1);
        o.addTransaction(oTx);
        o.invalidateTransactionHashes();
        store.put(o);

        assertBeaconConfirmsAcceptedAndDefers(b0, t, o,
                "B1 must confirm T even when deferred O spends an unavailable output");
    }

    /**
     * 2026-12-23 latest review item 2: a deferred reference whose source block
     * exists but is NOT confirmed/declared must not turn validateDeclared into a
     * false -> Invalid verdict; T confirms and O stays deferred.
     */
    @Test
    public void deferredReferenceWithUnconfirmedSourceOutputDoesNotInvalidateAcceptedReference()
            throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        PQKey walletKey = wallet.walletKeys(null).get(0);
        List<UTXO> initialOutputs = getBalance(false, walletKey);
        assertFalse(initialOutputs.isEmpty(), "precondition: wallet has a bootstrap output");
        Transaction xTx = splitIntoTwoOutputs(getLargeUTXO(initialOutputs), walletKey);
        Block x = createAndAddNextBlockWithTransaction(genesis, genesis, xTx, false);
        Block b0 = makeRewardBlock(x);
        assertNotNull(b0, "precondition: B0 was created");

        Block tip = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
        List<UTXO> confirmedOutputs = getBalance(false, walletKey);
        assertTrue(confirmedOutputs.size() >= 2,
                "precondition: X has at least two confirmed wallet outputs");

        // U is a stored but unconfirmed transfer; its output is visible to the
        // store but is neither declared by B1 nor confirmed on B1's ancestry.
        Transaction uTx = transferTransaction(confirmedOutputs.get(1), walletKey);
        Block u = createAndAddNextBlockWithTransaction(tip, tip, uTx, false);
        assertNotNull(u, "precondition: U block created");
        assertFalse(getBlockEvaluation(u.getHash(), store).isConfirmed(),
                "precondition: U is unconfirmed");
        UTXO uOut = store.getTransactionOutput(u.getHash(), u.getTransactions().get(0).getHash(), 0);
        assertNotNull(uOut, "precondition: U's output is stored");

        Transaction tTx = transferTransaction(confirmedOutputs.get(0), walletKey);
        Block t = createAndAddNextBlockWithTransaction(tip, tip, tTx, false);
        assertNotNull(t, "precondition: T block created");

        // O spends U's unconfirmed output; U is deliberately not declared by B1.
        Transaction oTx = transferTransaction(uOut, walletKey);
        Block o = Block.setBlock7(networkParameters, tip.getHash(), tip.getHash(),
                BlockType.BLOCKTYPE_TRANSFER.name(), tip.getTimeSeconds(),
                tip.getLastMiningRewardBlock());
        o.setHeight(tip.getHeight() + 1);
        o.addTransaction(oTx);
        o.invalidateTransactionHashes();
        store.put(o);

        assertBeaconConfirmsAcceptedAndDefers(b0, t, o,
                "B1 must confirm T while deferred O spends an unconfirmed source");
    }

    private void assertBeaconConfirmsAcceptedAndDefers(Block b0, Block accepted, Block deferred,
            String message) throws Exception {
        BlockWrap b0Wrap = blockService.getBlockWrap(b0.getHash(), store);
        Block b1 = rewardService.createMiningRewardBlock(b0.getHash(), b0Wrap, b0Wrap, false, store);
        assertNotNull(b1, "precondition: B1 candidate built");
        RewardInfo ri1 = new RewardInfo().parseChecked(b1.getTransactions().get(0).getData());
        ri1.setBlocks(new HashSet<>(Set.of(accepted.getHash(), deferred.getHash())));
        b1.getTransactions().get(0).setData(ri1.toByteArray());
        resign(b1);
        blockSaveService.saveBlock(b1, store);
        blockGraph.updateChain(false);

        TXReward head = cacheBlockService.getMaxConfirmedReward(store);
        assertTrue(b1.getHash().equals(head.getBlockHash()), message);
        assertTrue(getBlockEvaluation(accepted.getHash(), store).isConfirmed(),
                "the accepted reference confirms");
        assertFalse(getBlockEvaluation(deferred.getHash(), store).isConfirmed(),
                "the deferred reference is not confirmed");
        ReferenceVerdicts.BranchRecorded atB1 = ReferenceVerdicts.recordedOnBranch(store, b1.getHash());
        assertTrue(atB1.isAccepted(accepted.getHash()));
        assertTrue(atB1.isDeferred(deferred.getHash()),
                "the deferred reference is recorded deferred, not dropped");
        assertFalse(atB1.isVetoed(deferred.getHash()));
    }

    private Transaction splitIntoTwoOutputs(UTXO utxo, PQKey walletKey) throws Exception {
        FreeStandingTransactionOutput spendable =
                new FreeStandingTransactionOutput(networkParameters, utxo);
        BigInteger fee = BigInteger.valueOf(networkParameters.getDefaultFee());
        BigInteger half = utxo.getValue().getValue().subtract(fee)
                .divide(BigInteger.valueOf(2));
        assertTrue(half.compareTo(fee) > 0, "precondition: bootstrap output splits into two spendable outputs");
        Coin halfCoin = new Coin(half, NetworkParameters.BIGT_AI_TOKENID);
        Transaction tx = new Transaction(networkParameters);
        tx.setVersion(PQConstants.TX_PQ_VERSION);
        tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx, halfCoin, walletKey));
        tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx, halfCoin, walletKey));
        TransactionInput input = tx.addInput(utxo.getBlockHash(), spendable);
        input.getOutpoint().connectedOutput = spendable;
        Sha256Hash sighash = tx.hashForSignature(0, spendable.getScriptBytes(),
                Transaction.SigHash.ALL, false);
        SignatureBundle signature = walletKey.sign(sighash);
        input.setScriptSig(ScriptBuilder.createInputScriptForPQ(signature, walletKey));
        return tx;
    }

    private Transaction transferTransaction(UTXO utxo, PQKey walletKey) throws Exception {
        FreeStandingTransactionOutput spendable =
                new FreeStandingTransactionOutput(networkParameters, utxo);
        Coin fee = new Coin(networkParameters.getDefaultFee(), NetworkParameters.BIGT_AI_TOKENID);
        Coin output = utxo.getValue().subtract(fee);
        assertTrue(output.getValue().signum() > 0, "precondition: spendable output covers fee");
        Transaction tx = new Transaction(networkParameters);
        tx.setVersion(PQConstants.TX_PQ_VERSION);
        tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx, output, walletKey));
        TransactionInput input = tx.addInput(utxo.getBlockHash(), spendable);
        input.getOutpoint().connectedOutput = spendable;
        Sha256Hash sighash = tx.hashForSignature(0, spendable.getScriptBytes(),
                Transaction.SigHash.ALL, false);
        SignatureBundle signature = walletKey.sign(sighash);
        input.setScriptSig(ScriptBuilder.createInputScriptForPQ(signature, walletKey));
        return tx;
    }

    private Block transferBlock(Block parent, Transaction tx) throws Exception {
        Block block = Block.setBlock7(networkParameters, parent.getHash(), parent.getHash(),
                BlockType.BLOCKTYPE_TRANSFER.name(), parent.getTimeSeconds(),
                parent.getLastMiningRewardBlock());
        block.setHeight(parent.getHeight() + 1);
        block.addTransaction(tx);
        block.invalidateTransactionHashes();
        return block;
    }

    private static void resign(Block beacon) throws Exception {
        SlotData sd = null;
        Transaction slotTx = null;
        for (Transaction tx : beacon.getTransactions()) {
            if (SlotDataCodec.isSlotData(tx.getDataClassName()) && tx.getData() != null) {
                sd = SlotDataCodec.decode(tx);
                slotTx = tx;
                break;
            }
        }
        if (sd == null || slotTx == null) {
            return;
        }
        sd.setProposerSignature(RewardService.TEST_PROPOSER
                .sign(BeaconCommitment.compute(beacon, sd)).serialize());
        slotTx.setData(SlotDataCodec.encodeCompact(sd));
        slotTx.resetHash();
        beacon.invalidateTransactionHashes();
    }
}
