package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import net.bigtai.core.Address;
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
import net.bigtai.core.Utils;
import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.crypto.pq.SignatureBundle;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.SlotService;
import net.bigtai.wallet.FreeStandingTransactionOutput;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.SettlementReferences;

/**
 * 2026-12-23 latest review: an epoch-start ORDER proposal sweeps already
 * confirmed and unconfirmed blocks, and {@code selectForBeacon} retains every
 * reference already recorded accepted on the parent branch. The combined
 * declared set must still respect {@link SettlementReferences#MAX_PER_CYCLE},
 * or the proposer emits a beacon every validator rejects.
 */
public class OrderEpochStartProposalReferenceBoundTest extends L1OrderIntegrationTest {

    @Autowired
    private SlotService slotService;

    @Test
    public void epochStartProposalWithManyAcceptedCandidatesStaysWithinPerCycleLimit() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        rewardService.ensureTestProposer(store);
        PQKey validator = RewardService.TEST_PROPOSER;

        Transaction xTx = createTestTransaction();
        Block x = createAndAddNextBlockWithTransaction(genesis, genesis, xTx, false);
        Block b0 = makeRewardBlock(x);
        assertNotNull(b0, "precondition: B0 was created");

        long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
        long parentChainlength = 2 * slotsPerEpoch;
        long parentSlot = parentChainlength - 1;
        long targetSlot = parentChainlength;
        long nowSeconds = System.currentTimeMillis() / 1000L;

        Block parent = Block.createBlock(networkParameters, b0, b0);
        parent.setBlockType(BlockType.BLOCKTYPE_BEACON);
        parent.setHeight(b0.getHeight() + 1);
        parent.setTime(nowSeconds - 2);
        RewardInfo parentRi = new RewardInfo(b0.getHash(), new HashSet<>(), parentChainlength);
        parent.setLastMiningRewardBlock(parentChainlength);
        Transaction parentRewardTx = new Transaction(networkParameters);
        parentRewardTx.setData(parentRi.toByteArray());
        parent.addTransaction(parentRewardTx);
        SlotData parentSlotData = new SlotData(parentSlot, parentSlot / slotsPerEpoch, 0, b0.getHash());
        parentSlotData.setAttestations(new ArrayList<>());
        parentSlotData.setAttestationRoot(
                CasperService.computeAttestationRoot(new ArrayList<>()));
        parentSlotData.setProposerReveal(net.bigtai.server.service.RandaoService
                .bootstrapProposerReveal(validator.getPubKey(), parentSlot));
        Transaction parentSlotTx = SlotDataCodec.toTransaction(networkParameters, parentSlotData);
        parent.addTransaction(parentSlotTx);
        parentSlotData.setProposerSignature(validator
                .sign(BeaconCommitment.compute(parent, parentSlotData)).serialize());
        parentSlotTx.setData(SlotDataCodec.encodeCompact(parentSlotData));
        parentSlotTx.resetHash();
        parent.invalidateTransactionHashes();
        store.put(parent);
        store.updateBlockEvaluationChainlength(parent.getHash(), parentChainlength);
        store.updateBlockEvaluationConfirmed(parent.getHash(), true);
        store.updateBlockEvaluationSolid(parent.getHash(), 2L);
        store.insertReward(parent.getHash(), b0.getHash(), parentChainlength);
        store.updateRewardConfirmed(parent.getHash(), true);

        // 45 valid unconfirmed fee-paying blocks are swept by
        // addAllUnconfirmedBlocks and every one is recorded accepted on the
        // parent branch summary.
        PQKey walletKey = wallet.walletKeys(null).get(0);
        Transaction genesisTx = genesis.getTransactions().get(0);
        Script genesisScript = genesisTx.getOutput(0).getScriptPubKey();
        long fee = networkParameters.getDefaultFee();
        List<Sha256Hash> candidates = new ArrayList<>();
        for (int i = 0; i < 45; i++) {
            UTXO utxo = new UTXO();
            utxo.setHash(genesisTx.getHash());
            utxo.setIndex(2_000_000_000L + i);
            utxo.setValue(new Coin(BigInteger.valueOf(fee).multiply(BigInteger.TEN),
                    NetworkParameters.BIGT_AI_TOKENID));
            utxo.setCoinbase(true);
            utxo.setScript(genesisScript);
            utxo.setAddress(Address.fromHash160(networkParameters, walletKey.getPubKeyHash()).toBase58());
            utxo.setBlockHash(genesis.getHash());
            utxo.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
            utxo.setConfirmed(true);
            utxo.setSpent(false);
            store.addUnspentTransactionOutput(new ArrayList<>(List.of(utxo)));

            FreeStandingTransactionOutput spendable = new FreeStandingTransactionOutput(networkParameters, utxo);
            Transaction tx = new Transaction(networkParameters);
            tx.setVersion(PQConstants.TX_PQ_VERSION);
            tx.addOutput(TransactionOutput.fromCoinKey(networkParameters, tx,
                    new Coin(BigInteger.valueOf(fee).multiply(BigInteger.valueOf(9)),
                            NetworkParameters.BIGT_AI_TOKENID), walletKey));
            TransactionInput input = tx.addInput(utxo.getBlockHash(), spendable);
            input.getOutpoint().connectedOutput = spendable;
            Sha256Hash sighash = tx.hashForSignature(0, spendable.getScriptBytes(),
                    Transaction.SigHash.ALL, false);
            SignatureBundle signature = walletKey.sign(sighash);
            input.setScriptSig(ScriptBuilder.createInputScriptForPQ(signature, walletKey));

            Block b = Block.setBlock7(networkParameters, parent.getHash(), parent.getHash(),
                    BlockType.BLOCKTYPE_TRANSFER.name(), parent.getTimeSeconds() + 1 + i,
                    parentChainlength);
            b.setHeight(parent.getHeight() + 1);
            b.addTransaction(tx);
            b.invalidateTransactionHashes();
            store.put(b);
            candidates.add(b.getHash());
        }
        candidates.sort(Comparator.comparing(Sha256Hash::toString));
        StringBuilder summary = new StringBuilder("B|1\n");
        for (Sha256Hash hash : candidates) {
            summary.append("A|").append(hash).append('\n');
        }
        store.savePosState(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(parent.getHash().getBytes()),
                ReferenceVerdicts.frameSummary(summary.toString()));

        Block proposed = slotService.proposeBeaconBlock(targetSlot, validator, store);
        assertNotNull(proposed, "precondition: the epoch-start slot must produce a proposed beacon");
        RewardInfo ri = new RewardInfo().parseChecked(proposed.getTransactions().get(0).getData());
        assertNotNull(ri, "precondition: the proposed beacon carries RewardInfo");
        assertTrue(ri.getBlocks().size() <= SettlementReferences.MAX_PER_CYCLE,
                "the proposed beacon must not declare more than the per-cycle limit, got "
                        + ri.getBlocks().size());
        assertEquals(SettlementReferences.MAX_PER_CYCLE, ri.getBlocks().size(),
                "the deterministic hash prefix of the 45 recorded-accepted candidates is retained");
        TXReward headBefore = cacheBlockService.getMaxConfirmedReward(store);
        assertNotNull(headBefore, "precondition: the confirmed reward head is readable");
    }
}
