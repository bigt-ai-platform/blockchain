package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.AttestationData;
import net.bigtai.core.BeaconCommitment;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Coin;
import net.bigtai.core.OrderOpenInfo;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Side;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.Token;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TXReward;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.core.ValidatorPubkeyIndex;
import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.crypto.pq.SignatureBundle;
import net.bigtai.params.NetworkParameters;
import net.bigtai.script.Script;
import net.bigtai.script.ScriptBuilder;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.AncestryFold;
import net.bigtai.server.service.AttestationSigner;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.EpochRewardService;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.wallet.FreeStandingTransactionOutput;

/**
 * 2026-12-23 review follow-up: a valid ORDER_OPEN that spends a transfer
 * declared by the SAME ORDER beacon is deferred for that cycle. It must be
 * recorded as deferred (not vetoed): the transfer confirms, and a later beacon
 * still settles the order once its funding was confirmed earlier.
 */
public class OrderDeferredReferenceSettlementTest extends L1OrderIntegrationTest {

    @Test
    public void sameBeaconFundingDefersOrderUntilALaterBeaconConfirmsIt() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);

        // Confirm an initial transfer so slots/epochs are past genesis and the
        // wallet has a confirmed change output for the funding transfer T.
        Transaction xTx = createTestTransaction();
        Block x = createAndAddNextBlockWithTransaction(genesis, genesis, xTx, false);
        Block b0 = makeRewardBlock(x);
        assertNotNull(b0, "precondition: B0 was created");
        assertTrue(getBlockEvaluation(x.getHash(), store).isConfirmed(),
                "precondition: X is confirmed by B0");

        // T: a valid unconfirmed transfer funding the order.
        Block tip = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
        Transaction tTx = createTestTransaction();
        Block t = createAndAddNextBlockWithTransaction(tip, tip, tTx, false);
        assertFalse(getBlockEvaluation(t.getHash(), store).isConfirmed(),
                "precondition: T is unconfirmed before B1");

        // A canonical target token row for the BUY side of the order.
        String targetTokenId = Utils.HEX.encode(
                Sha256Hash.of("deferred-order-target-token".getBytes(StandardCharsets.UTF_8)).getBytes());
        Token targetToken = new Token(targetTokenId, "Target");
        targetToken.setAmount(BigInteger.valueOf(1_000_000));
        targetToken.setDecimals(0);
        targetToken.setDomainNameBlockHash(Sha256Hash.ZERO_HASH.toString());
        store.insertToken(Sha256Hash.of("deferred-order-target-token-block".getBytes(StandardCharsets.UTF_8)),
                targetToken);

        // O: a valid ORDER_OPEN spending one output of T.
        Block fundBlock = t;
        Transaction fundTx = t.getTransactions().get(0);
        UTXO tOut = store.getTransactionOutput(fundBlock.getHash(), fundTx.getHash(), 1);
        assertNotNull(tOut, "precondition: T's change output is stored for the order input");
        assertTrue(tOut.getValue().getValue().compareTo(
                BigInteger.valueOf(networkParameters.getDefaultFee())) > 0,
                "precondition: the order input covers the offer and fee");
        FreeStandingTransactionOutput spendable = new FreeStandingTransactionOutput(networkParameters, tOut);
        PQKey walletKey = wallet.walletKeys(null).get(0);
        long nowMs = System.currentTimeMillis();
        BigInteger offer = tOut.getValue().getValue()
                .subtract(BigInteger.valueOf(networkParameters.getDefaultFee()));
        OrderOpenInfo info = new OrderOpenInfo(BigInteger.ONE, targetTokenId, walletKey.getPubKey(),
                nowMs + 3_600_000L, nowMs - 60_000L, Side.BUY,
                walletKey.toAddressString(networkParameters), NetworkParameters.BIGT_AI_TOKENID_STRING,
                BigInteger.ONE, offer, NetworkParameters.BIGT_AI_TOKENID_STRING);
        Transaction orderTx = new Transaction(networkParameters);
        orderTx.setVersion(PQConstants.TX_PQ_VERSION);
        orderTx.setDataClassName("OrderOpen");
        orderTx.setData(info.toByteArray());
        TransactionInput orderInput = orderTx.addInput(fundBlock.getHash(), spendable);
        orderInput.getOutpoint().connectedOutput = spendable;
        Sha256Hash sighash = orderTx.hashForSignature(0, spendable.getScriptBytes(),
                Transaction.SigHash.ALL, false);
        SignatureBundle signature = walletKey.sign(sighash);
        Script inputScript = ScriptBuilder.createInputScriptForPQ(signature, walletKey);
        orderInput.setScriptSig(inputScript);
        Block o = Block.setBlock7(networkParameters, fundBlock.getHash(), fundBlock.getHash(),
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), fundBlock.getTimeSeconds(),
                fundBlock.getLastMiningRewardBlock());
        o.setHeight(fundBlock.getHeight() + 1);
        o.addTransaction(orderTx);
        o.invalidateTransactionHashes();
        store.put(o);

        // B1 declares BOTH T and the valid order O funded by T.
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
        assertTrue(b1.getHash().equals(head.getBlockHash()), "B1 must confirm");
        assertTrue(getBlockEvaluation(t.getHash(), store).isConfirmed(),
                "T confirms on the same beacon");
        assertFalse(getBlockEvaluation(o.getHash(), store).isConfirmed(),
                "O is deferred because its funding T is confirmed by the same beacon, not earlier");

        ReferenceVerdicts.BranchRecorded atB1 = ReferenceVerdicts.recordedOnBranch(store, b1.getHash());
        assertTrue(atB1.isDeferred(o.getHash()),
                "the omitted declared order must be recorded as deferred");
        assertFalse(atB1.isVetoed(o.getHash()),
                "a funding deferral must not become a permanent veto");
        assertFalse(atB1.isAccepted(o.getHash()));
        assertTrue(atB1.isAccepted(t.getHash()));
        assertFalse(ReferenceVerdicts.acceptedReferencesOnBeacon(
                store, b1.getHash(), Set.of(t.getHash(), o.getHash())).contains(o.getHash()));
        AncestryFold.walk(b1.getHash(), -1L, store, networkParameters);

        // B2 re-declares O. T was confirmed by an earlier beacon now, so the
        // production selection, verdict and confirmation must accept O.
        BlockWrap b1Wrap = blockService.getBlockWrap(b1.getHash(), store);
        Block b2 = rewardService.createMiningRewardBlock(b1.getHash(), b1Wrap, b1Wrap, false, store);
        assertNotNull(b2, "precondition: B2 candidate built");
        RewardInfo ri2 = new RewardInfo().parseChecked(b2.getTransactions().get(0).getData());
        ri2.setBlocks(new HashSet<>(Set.of(o.getHash())));
        b2.getTransactions().get(0).setData(ri2.toByteArray());
        resign(b2);
        blockSaveService.saveBlock(b2, store);
        blockGraph.updateChain(false);

        head = cacheBlockService.getMaxConfirmedReward(store);
        assertTrue(b2.getHash().equals(head.getBlockHash()), "B2 must confirm");
        assertTrue(getBlockEvaluation(o.getHash(), store).isConfirmed(),
                "the later beacon must confirm the previously deferred valid order");

        ReferenceVerdicts.BranchRecorded atB2 = ReferenceVerdicts.recordedOnBranch(store, b2.getHash());
        assertTrue(atB2.isAccepted(o.getHash()),
                "the branch summary must update the deferred order to accepted");
        assertFalse(atB2.isDeferred(o.getHash()),
                "acceptance resolves the earlier deferral");
        assertFalse(atB2.isVetoed(o.getHash()));
    }

    /**
     * 2026-12-23 latest review: on an epoch-start ORDER beacon the validation
     * fee check must use the same accepted-reference selection as proposal and
     * confirmation. T is selected and O (funded by T in the same beacon) is
     * deferred, so only T's fee is payable. The beacon must confirm with O
     * deferred and a later beacon must settle O.
     */
    @Test
    public void epochStartBeaconPaysOnlyTheSelectedTransferFeeAndDefersDependentOrder() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);

        // Confirm X so the funding transfer T has confirmed change to spend.
        Transaction xTx = createTestTransaction();
        Block x = createAndAddNextBlockWithTransaction(genesis, genesis, xTx, false);
        Block b0 = makeRewardBlock(x);
        assertNotNull(b0, "precondition: B0 was created");
        assertTrue(getBlockEvaluation(x.getHash(), store).isConfirmed(),
                "precondition: X is confirmed by B0");

        // T: a valid unconfirmed transfer funding the order.
        Block tip = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
        Transaction tTx = createTestTransaction();
        Block t = createAndAddNextBlockWithTransaction(tip, tip, tTx, false);
        assertFalse(getBlockEvaluation(t.getHash(), store).isConfirmed(),
                "precondition: T is unconfirmed before the target beacon");

        String targetTokenId = Utils.HEX.encode(
                Sha256Hash.of("epoch-start-deferred-order-target".getBytes(StandardCharsets.UTF_8)).getBytes());
        Token targetToken = new Token(targetTokenId, "Target");
        targetToken.setAmount(BigInteger.valueOf(1_000_000));
        targetToken.setDecimals(0);
        targetToken.setDomainNameBlockHash(Sha256Hash.ZERO_HASH.toString());
        store.insertToken(Sha256Hash.of("epoch-start-deferred-order-target-block".getBytes(StandardCharsets.UTF_8)),
                targetToken);

        // O: a valid ORDER_OPEN spending one output of T.
        Block fundBlock = t;
        Transaction fundTx = t.getTransactions().get(0);
        UTXO tOut = store.getTransactionOutput(fundBlock.getHash(), fundTx.getHash(), 1);
        assertNotNull(tOut, "precondition: T's change output is stored for the order input");
        assertTrue(tOut.getValue().getValue().compareTo(
                BigInteger.valueOf(networkParameters.getDefaultFee())) > 0,
                "precondition: the order input covers the offer and fee");
        FreeStandingTransactionOutput spendable = new FreeStandingTransactionOutput(networkParameters, tOut);
        PQKey walletKey = wallet.walletKeys(null).get(0);
        long nowMs = System.currentTimeMillis();
        BigInteger offer = tOut.getValue().getValue()
                .subtract(BigInteger.valueOf(networkParameters.getDefaultFee()));
        OrderOpenInfo info = new OrderOpenInfo(BigInteger.ONE, targetTokenId, walletKey.getPubKey(),
                nowMs + 3_600_000L, nowMs - 60_000L, Side.BUY,
                walletKey.toAddressString(networkParameters), NetworkParameters.BIGT_AI_TOKENID_STRING,
                BigInteger.ONE, offer, NetworkParameters.BIGT_AI_TOKENID_STRING);
        Transaction orderTx = new Transaction(networkParameters);
        orderTx.setVersion(PQConstants.TX_PQ_VERSION);
        orderTx.setDataClassName("OrderOpen");
        orderTx.setData(info.toByteArray());
        TransactionInput orderInput = orderTx.addInput(fundBlock.getHash(), spendable);
        orderInput.getOutpoint().connectedOutput = spendable;
        Sha256Hash sighash = orderTx.hashForSignature(0, spendable.getScriptBytes(),
                Transaction.SigHash.ALL, false);
        SignatureBundle signature = walletKey.sign(sighash);
        Script inputScript = ScriptBuilder.createInputScriptForPQ(signature, walletKey);
        orderInput.setScriptSig(inputScript);
        Block o = Block.setBlock7(networkParameters, fundBlock.getHash(), fundBlock.getHash(),
                BlockType.BLOCKTYPE_ORDER_OPEN.name(), fundBlock.getTimeSeconds(),
                fundBlock.getLastMiningRewardBlock());
        o.setHeight(fundBlock.getHeight() + 1);
        o.addTransaction(orderTx);
        o.invalidateTransactionHashes();
        store.put(o);

        // Build a confirmed reward parent at chainlength 64 / slot 63 carrying
        // an attestation for rewarded chain epoch 0. Its reward ancestry points
        // at B0 so X is confirmed earlier. The signed SlotData for the target
        // beacon is then slot 64 (an epoch start under slotsPerEpoch=32).
        long slotsPerEpoch = networkParameters.getSlotsPerEpoch();
        long parentChainlength = 2 * slotsPerEpoch;
        long parentSlot = parentChainlength - 1;
        long targetSlot = parentChainlength;
        rewardService.ensureTestProposer(store);
        PQKey validator = RewardService.TEST_PROPOSER;
        long voteSlot = AttestationData.assignedSlot(validator.getPubKey(), 0, slotsPerEpoch);
        AttestationData vote = new AttestationData();
        vote.setSlot(voteSlot);
        vote.setEpoch(voteSlot / slotsPerEpoch);
        vote.setSourceEpoch(0);
        vote.setTargetEpoch(0);
        vote.setBeaconBlockHash(b0.getHash());
        vote.setTargetCheckpoint(genesis.getHash());
        vote.setSourceCheckpoint(genesis.getHash());
        vote.setValidatorPubkey(validator.getPubKey());
        ValidatorPubkeyIndex.register(validator.getPubKey());
        CasperService.useAttestationPolicy(networkParameters);
        AttestationSigner.sign(vote, validator, networkParameters);

        long nowSeconds = System.currentTimeMillis() / 1000L;
        Block parent = Block.createBlock(networkParameters, b0, b0);
        parent.setBlockType(BlockType.BLOCKTYPE_BEACON);
        parent.setHeight(Math.max(b0.getHeight(), Math.max(t.getHeight(), o.getHeight())));
        parent.setTime(nowSeconds - 2);
        RewardInfo parentRi = new RewardInfo(b0.getHash(), new HashSet<>(), parentChainlength);
        Transaction parentRewardTx = new Transaction(networkParameters);
        parentRewardTx.setData(parentRi.toByteArray());
        parent.addTransaction(parentRewardTx);
        SlotData parentSlotData = new SlotData(parentSlot, parentSlot / slotsPerEpoch, 0, b0.getHash());
        List<AttestationData> parentVotes = new ArrayList<>();
        parentVotes.add(vote);
        parentSlotData.setAttestations(parentVotes);
        parentSlotData.setAttestationRoot(CasperService.computeAttestationRoot(parentVotes));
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
        store.savePosState(ReferenceVerdicts.OUTCOME_SERVICE,
                "sum|" + Utils.HEX.encode(parent.getHash().getBytes()),
                ReferenceVerdicts.frameSummary("B|1\n"));

        // The target epoch-start beacon declares BOTH T and dependent O, but
        // pays only T's fee surplus. Confirmation selects T and defers O.
        long targetChainlength = parentChainlength + 1;
        BigInteger tFee = SlotService.computeFeeSurplus(t, store, networkParameters, targetChainlength);
        assertTrue(tFee.signum() > 0, "precondition: T has a non-zero fee surplus");

        Block target = Block.createBlock(networkParameters, parent, parent);
        target.setBlockType(BlockType.BLOCKTYPE_BEACON);
        target.setHeight(parent.getHeight() + 1);
        target.setTime(nowSeconds - 1);
        RewardInfo targetRi = new RewardInfo(parent.getHash(),
                new HashSet<>(Set.of(t.getHash(), o.getHash())), targetChainlength);
        target.setLastMiningRewardBlock(targetChainlength);
        Transaction targetRewardTx = new Transaction(networkParameters);
        targetRewardTx.setData(targetRi.toByteArray());
        target.addTransaction(targetRewardTx);

        long rewardEpoch = SlotService.rewardVoterEpoch(targetSlot, parentChainlength,
                slotsPerEpoch, true);
        List<StakeRecord> splitValidators = SlotService.selectionValidators(rewardEpoch, targetSlot,
                parent, store, slotsPerEpoch);
        Set<String> splitVoters = CasperService.votersForEpoch(rewardEpoch, parent.getHash(),
                store, slotsPerEpoch);
        Map<String, BigInteger> plan = EpochRewardService.planEpochRewards(tFee, splitValidators,
                splitVoters, networkParameters);
        assertFalse(plan.isEmpty(), "precondition: epoch fee split has a voter recipient");
        for (Map.Entry<String, BigInteger> entry : plan.entrySet()) {
            Transaction payout = new Transaction(networkParameters);
            payout.addOutput(new Coin(entry.getValue(), NetworkParameters.BIGT_AI_TOKENID),
                    Address.fromBase58(networkParameters, entry.getKey()));
            target.addTransaction(payout);
        }

        SlotData targetSlotData = new SlotData(targetSlot, targetSlot / slotsPerEpoch, 0, parent.getHash());
        targetSlotData.setAttestations(new ArrayList<>());
        targetSlotData.setAttestationRoot(CasperService.computeAttestationRoot(new ArrayList<>()));
        targetSlotData.setProposerReveal(net.bigtai.server.service.RandaoService
                .bootstrapProposerReveal(validator.getPubKey(), targetSlot));
        Transaction targetSlotTx = SlotDataCodec.toTransaction(networkParameters, targetSlotData);
        target.addTransaction(targetSlotTx);
        targetSlotData.setProposerSignature(validator
                .sign(BeaconCommitment.compute(target, targetSlotData)).serialize());
        targetSlotTx.setData(SlotDataCodec.encodeCompact(targetSlotData));
        targetSlotTx.resetHash();
        target.invalidateTransactionHashes();

        blockSaveService.saveBlock(target, store);
        blockGraph.updateChain(false);

        TXReward head = cacheBlockService.getMaxConfirmedReward(store);
        assertTrue(target.getHash().equals(head.getBlockHash()),
                "the epoch-start beacon paying only T's fee must confirm");
        assertTrue(getBlockEvaluation(t.getHash(), store).isConfirmed(),
                "T confirms on the epoch-start beacon");
        assertFalse(getBlockEvaluation(o.getHash(), store).isConfirmed(),
                "O is deferred because its funding T is confirmed by the same beacon, not earlier");

        ReferenceVerdicts.BranchRecorded atTarget = ReferenceVerdicts.recordedOnBranch(store, target.getHash());
        assertTrue(atTarget.isAccepted(t.getHash()));
        assertTrue(atTarget.isDeferred(o.getHash()), "the deferred order must be recorded as deferred");
        assertFalse(atTarget.isVetoed(o.getHash()));

        // A later beacon re-declares O; T is now confirmed earlier, so O settles.
        BlockWrap targetWrap = blockService.getBlockWrap(target.getHash(), store);
        Block next = rewardService.createMiningRewardBlock(target.getHash(), targetWrap, targetWrap, false, store);
        assertNotNull(next, "precondition: later beacon candidate built");
        RewardInfo nextRi = new RewardInfo().parseChecked(next.getTransactions().get(0).getData());
        nextRi.setBlocks(new HashSet<>(Set.of(o.getHash())));
        next.getTransactions().get(0).setData(nextRi.toByteArray());
        resign(next);
        blockSaveService.saveBlock(next, store);
        blockGraph.updateChain(false);

        head = cacheBlockService.getMaxConfirmedReward(store);
        assertTrue(next.getHash().equals(head.getBlockHash()), "the later beacon must confirm O");
        assertTrue(getBlockEvaluation(o.getHash(), store).isConfirmed(),
                "the later beacon confirms the previously deferred order");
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
