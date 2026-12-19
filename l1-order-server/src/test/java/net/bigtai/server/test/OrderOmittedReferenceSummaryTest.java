package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BeaconCommitment;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.OrderCancelInfo;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.AncestryFold;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.SettlementReferences;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-23 latest review: an ORDER beacon can declare an extra reference
 * that {@link SettlementReferences#select} omits (its funding was not
 * confirmed by an earlier beacon). Confirmation must still account for every
 * declared hash in the branch summary so later ancestry and epoch-reward reads
 * do not defer forever.
 */
public class OrderOmittedReferenceSummaryTest extends L1OrderIntegrationTest {

    @Test
    public void orderBeaconDeclaringAnOmittedUnfundableReferenceRecordsItAsDeferred() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);

        Transaction tx = createTestTransaction();
        Block x = createAndAddNextBlockWithTransaction(genesis, genesis, tx, false);
        Block b1 = makeRewardBlock(x);
        assertNotNull(b1, "precondition: B1 was created");
        assertTrue(getBlockEvaluation(x.getHash(), store).isConfirmed(),
                "precondition: X is confirmed by B1");

        BlockWrap b1Wrap = blockService.getBlockWrap(b1.getHash(), store);
        Block b2 = rewardService.createMiningRewardBlock(b1.getHash(), b1Wrap, b1Wrap, false, store);
        assertNotNull(b2, "precondition: B2 candidate built");

        // An unfundable reference: S has never been confirmed on B1's reward
        // ancestry and E spends S. ORDER selection therefore defers E before
        // evaluating the handler (E would later be vetoed once selected).
        Block s = Block.setBlock7(networkParameters, b1.getHash(), b1.getHash(),
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), b1.getTimeSeconds(), b1.getLastMiningRewardBlock());
        s.setHeight(b1.getHeight() + 1);
        Transaction sCancel = new Transaction(networkParameters);
        sCancel.setDataClassName("OrderCancelInfo");
        sCancel.setData(new OrderCancelInfo(Sha256Hash.of("target-order-s".getBytes())).toByteArray());
        s.addTransaction(sCancel);
        s.addTransaction(new Transaction(networkParameters));
        s.invalidateTransactionHashes();
        store.put(s);

        Sha256Hash sourceTxHash = Sha256Hash.of("s-tx".getBytes());
        net.bigtai.core.UTXO funding = new net.bigtai.core.UTXO();
        funding.setHash(sourceTxHash);
        funding.setBlockHash(s.getHash());
        funding.setIndex(0L);
        funding.setValue(new net.bigtai.core.Coin(java.math.BigInteger.ONE,
                NetworkParameters.BIGT_AI_TOKENID));
        funding.setAddress(null);
        funding.setScript(new net.bigtai.script.Script(new byte[] {}));
        funding.setSpent(false);
        funding.setConfirmed(false);
        store.addUnspentTransactionOutput(java.util.List.of(funding));

        Block e = Block.setBlock7(networkParameters, s.getHash(), s.getHash(),
                BlockType.BLOCKTYPE_ORDER_CANCEL.name(), s.getTimeSeconds(), s.getLastMiningRewardBlock());
        e.setHeight(b1.getHeight() + 1);
        Transaction cancelTx = new Transaction(networkParameters);
        cancelTx.setDataClassName("OrderCancelInfo");
        cancelTx.setData(new OrderCancelInfo(Sha256Hash.of("target-order".getBytes())).toByteArray());
        cancelTx.addInput(s.getHash(), sourceTxHash, 0,
                new net.bigtai.script.Script(new byte[] {}));
        e.addTransaction(cancelTx);
        e.addTransaction(new Transaction(networkParameters));
        e.invalidateTransactionHashes();
        store.put(e);

        RewardInfo ri = new RewardInfo().parseChecked(b2.getTransactions().get(0).getData());
        ri.setBlocks(new HashSet<>(Set.of(s.getHash(), e.getHash())));
        b2.getTransactions().get(0).setData(ri.toByteArray());
        resign(b2);

        blockSaveService.saveBlock(b2, store);
        blockGraph.updateChain(false);

        TXReward head = cacheBlockService.getMaxConfirmedReward(store);
        assertTrue(b2.getHash().equals(head.getBlockHash()), "B2 must confirm");
        assertTrue(store.getBlockEvaluationsByhashs(e.getHash()) == null
                        || !store.getBlockEvaluationsByhashs(e.getHash()).isConfirmed(),
                "the omitted unfundable reference must not confirm");

        ReferenceVerdicts.BranchRecorded recorded = ReferenceVerdicts.recordedOnBranch(store, b2.getHash());
        assertTrue(recorded.isDeferred(e.getHash()),
                "the omitted declared reference must be explicitly recorded as deferred");
        assertFalse(recorded.isVetoed(e.getHash()),
                "deferral is not a permanent veto; a later beacon may still select and evaluate it");
        assertFalse(recorded.isAccepted(e.getHash()));

        assertTrue(ReferenceVerdicts.acceptedReferencesOnBeacon(
                store, b2.getHash(), Set.of(e.getHash())).isEmpty(),
                "accepted-reference ancestry read must not defer or accept on the deferred reference");
        Set<Sha256Hash> confirmed = SettlementReferences.confirmedBlocksOnAncestry(
                b2.getHash(), store, 10);
        assertFalse(confirmed.contains(e.getHash()));
        AncestryFold.walk(b2.getHash(), -1L, store, networkParameters);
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
