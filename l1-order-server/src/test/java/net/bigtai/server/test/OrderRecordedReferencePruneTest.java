package net.bigtai.server.test;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.PreparedStatement;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BeaconCommitment;
import net.bigtai.core.Block;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.store.DatabaseFullBlockStoreBase;

/**
 * 2026-12-23 review item 1: on the ORDER chain a beacon that re-references a
 * recorded accepted block must keep that block in its accepted/settlement set
 * (and therefore its fee) even when the referenced body has been pruned. This
 * drives the real production confirm path — no checkBeaconSolidity,
 * solidifyBlocks or confirmBlocksSorted overrides.
 */
public class OrderRecordedReferencePruneTest extends L1OrderIntegrationTest {

    @Test
    public void orderBeaconRetainsPrunedRecordedAcceptedReference() throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);

        // A real fee-paying block X confirmed by the first beacon B1.
        Transaction tx = createTestTransaction();
        Block x = createAndAddNextBlockWithTransaction(genesis, genesis, tx, false);
        Block b1 = makeRewardBlock(x);
        assertNotNull(b1, "precondition: B1 was created");
        assertTrue(getBlockEvaluation(x.getHash(), store).isConfirmed(),
                "precondition: X is confirmed by B1");
        ReferenceVerdicts.BranchRecorded recordedAtB1 =
                ReferenceVerdicts.recordedOnBranch(store, b1.getHash());
        assertTrue(recordedAtB1.isAccepted(x.getHash()),
                "precondition: X is recorded accepted at B1");

        // Physically blank X's body (what fullpruned does) and drop local caches.
        blankBlockBody(x.getHash());
        assertNull(store.get(x.getHash()), "precondition: X body is unavailable");
        assertTrue(store.isBlockPruned(x.getHash()), "precondition: X is pruned");
        cacheBlockService.evictBlock();

        // A valid next beacon B2 whose reward set names the recorded accepted X.
        BlockWrap b1Wrap = blockService.getBlockWrap(b1.getHash(), store);
        Block b2 = rewardService.createMiningRewardBlock(b1.getHash(), b1Wrap, b1Wrap, false, store);
        assertNotNull(b2, "precondition: B2 candidate built");
        RewardInfo ri = new RewardInfo().parseChecked(b2.getTransactions().get(0).getData());
        ri.setBlocks(new HashSet<>(Set.of(x.getHash())));
        b2.getTransactions().get(0).setData(ri.toByteArray());
        resign(b2);

        blockSaveService.saveBlock(b2, store);
        blockGraph.updateChain(false);

        TXReward head = cacheBlockService.getMaxConfirmedReward(store);
        assertEquals(b2.getHash(), head.getBlockHash(),
                "B2 confirms even though its recorded reference body is pruned");

        // The ORDER accepted/settlement set retained X.
        byte[] settlement = store.getPosState("ordersettle", b2.getHash().toString());
        assertNotNull(settlement, "confirmation records the accepted settlement set");
        assertTrue(bytesContainHash(settlement, x.getHash()),
                "a recorded accepted reference named by an ORDER beacon stays in the settlement set");
        assertTrue(ReferenceVerdicts.recordedOnBranch(store, b2.getHash()).isAccepted(x.getHash()),
                "the branch summary carried the recorded accepted fact forward");
    }

    private void blankBlockBody(Sha256Hash hash) throws Exception {
        DatabaseFullBlockStoreBase db = (DatabaseFullBlockStoreBase) store;
        try (PreparedStatement ps = db.getConnection()
                .prepareStatement("UPDATE blocks SET block = ? WHERE hash = ?")) {
            ps.setBytes(1, new byte[0]);
            ps.setBytes(2, hash.getBytes());
            assertEquals(1, ps.executeUpdate(), "precondition: X's stored body was pruned");
        }
    }

    private static boolean bytesContainHash(byte[] bytes, Sha256Hash hash) {
        byte[] target = hash.getBytes();
        for (int offset = 0; offset + target.length <= bytes.length; offset += target.length) {
            if (Arrays.equals(target, Arrays.copyOfRange(bytes, offset, offset + target.length))) {
                return true;
            }
        }
        return false;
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
