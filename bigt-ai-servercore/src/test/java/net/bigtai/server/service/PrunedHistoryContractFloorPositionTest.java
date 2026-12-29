package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.UTXO;
import net.bigtai.exception.PrunedHistoryException;
import net.bigtai.params.TestParams;
import net.bigtai.server.data.TransactionStatus;
import net.bigtai.server.data.TransactionStatusRecord;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.store.BlockStoreInterface;

/**
 * R10/R15/R20, Phase 3a: height/time/list/status/output floor helpers stay
 * deterministic and defer (never guess) when floor metadata is unreadable.
 */
class PrunedHistoryContractFloorPositionTest {

    private static final Sha256Hash FLOOR_HASH = Sha256Hash.of("floor".getBytes());

    private static byte[] floorBytes(long floor) {
        return ByteBuffer.allocate(8).putLong(floor).array();
    }

    private static BlockStoreInterface store(long floor, Long height, Long timeSeconds)
            throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(anyString(), anyString())).thenAnswer(inv -> {
            String service = inv.getArgument(0);
            String key = inv.getArgument(1);
            if ("prune".equals(service) && "blocks".equals(key)) {
                return floorBytes(floor);
            }
            return null;
        });
        TXReward reward = new TXReward(FLOOR_HASH, true, false,
                Sha256Hash.ZERO_HASH, null, floor);
        when(store.getRewardConfirmedAtHeight(floor)).thenReturn(reward);
        if (height != null) {
            when(store.getBlockEvaluationsByhashs(FLOOR_HASH)).thenReturn(
                    BlockEvaluation.build(FLOOR_HASH, height, floor, 0L, 0L, 2L, true));
        }
        if (timeSeconds != null) {
            Block block = new Block(TestParams.get());
            block.setTime(timeSeconds);
            when(store.get(FLOOR_HASH)).thenReturn(block);
        }
        return store;
    }

    @Test
    void floorHeightAndHeightChecksUseFloorBlockMetadata() throws Exception {
        BlockStoreInterface store = store(100L, 1000L, 5000L);
        assertEquals(1000L, PrunedHistoryContract.floorHeight(store));
        assertThrows(PrunedHistoryException.class,
                () -> PrunedHistoryContract.requireHeightReadable(store, "header", 999L));
        PrunedHistoryContract.requireHeightReadable(store, "header", 1000L);
        assertThrows(PrunedHistoryException.class,
                () -> PrunedHistoryContract.requireHeightRangeReadable(store, "blocks", 999L, 2000L));
        PrunedHistoryContract.requireHeightRangeReadable(store, "blocks", 1000L, 2000L);
    }

    @Test
    void missingFloorBlockMetadataDefersInsteadOfPruning() throws Exception {
        BlockStoreInterface store = store(100L, null, null);
        assertThrows(TransientCheckException.class,
                () -> PrunedHistoryContract.requireHeightReadable(store, "header", 50L));
        assertThrows(TransientCheckException.class,
                () -> PrunedHistoryContract.requireTimeRangeReadable(store, "output", 1L, 2L));
    }

    @Test
    void unprunedStoreNeverNeedsFloorBlockMetadata() throws Exception {
        BlockStoreInterface store = store(1L, null, null);
        assertEquals(0L, PrunedHistoryContract.floorHeight(store));
        assertEquals(-1L, PrunedHistoryContract.floorBlockTimeSeconds(store));
        assertEquals(-1L, PrunedHistoryContract.floorBlockSlot(store));
        PrunedHistoryContract.requireHeightReadable(store, "header", 0L);
        PrunedHistoryContract.requireTimeRangeReadable(store, "output", 0L, 1L);
        PrunedHistoryContract.requireSlotReadable(store, "attestation", 0L);
        PrunedHistoryContract.requireEpochReadable(store, "bridge", 1L,
                new TestParams().getSlotsPerEpoch());
    }

    @Test
    void slotAndEpochChecksRejectBelowFloorButAllowBoundaryAndDeferOnMissingMetadata()
            throws Exception {
        BlockStoreInterface store = store(100L, 1000L, 5000L);
        when(store.getBlockSlot(FLOOR_HASH)).thenReturn(800L);
        assertEquals(800L, PrunedHistoryContract.floorBlockSlot(store));
        PrunedHistoryException slotBelow = assertThrows(PrunedHistoryException.class,
                () -> PrunedHistoryContract.requireSlotReadable(store, "attestation", 799L));
        assertEquals("pruned history: attestation slot 799 is below retained floor 100",
                slotBelow.getMessage());
        PrunedHistoryContract.requireSlotReadable(store, "attestation", 800L);

        long slots = new TestParams().getSlotsPerEpoch();
        long rawEpoch = 100L / slots;
        final long epochAtFloor = rawEpoch * slots < 100L ? rawEpoch + 1L : rawEpoch;
        PrunedHistoryContract.requireEpochReadable(store, "bridge", epochAtFloor, slots);
        if (epochAtFloor > 1L) {
            PrunedHistoryException epochBelow = assertThrows(PrunedHistoryException.class,
                    () -> PrunedHistoryContract.requireEpochReadable(store, "bridge",
                            epochAtFloor - 1L, slots));
            assertEquals("pruned history: bridge epoch " + (epochAtFloor - 1L)
                    + " is below retained floor 100", epochBelow.getMessage());
        }
        PrunedHistoryContract.requireEpochReadable(store, "bridge", 0L, slots);

        BlockStoreInterface noSlot = store(100L, 1000L, 5000L);
        when(noSlot.getBlockSlot(FLOOR_HASH)).thenReturn(-1L);
        assertThrows(TransientCheckException.class,
                () -> PrunedHistoryContract.requireSlotReadable(noSlot, "attestation", 900L));
    }

    @Test
    void timeRangeChecksRejectBelowFloorButAllowRetainedAndUnboundedStart() throws Exception {
        BlockStoreInterface store = store(100L, 1000L, 5000L);
        PrunedHistoryException below = assertThrows(PrunedHistoryException.class,
                () -> PrunedHistoryContract.requireTimeRangeReadable(store, "output", 4000L, 6000L));
        assertEquals("pruned history: output time range 4000..6000 is below retained floor 100",
                below.getMessage());
        assertThrows(PrunedHistoryException.class,
                () -> PrunedHistoryContract.requireTimeRangeReadable(store, "order", null, 4000L));
        PrunedHistoryContract.requireTimeRangeReadable(store, "output", 5000L, 6000L);
        PrunedHistoryContract.requireTimeRangeReadable(store, "output", null, null);
        PrunedHistoryContract.requireTimeRangeReadable(store, "output", null, 6000L);
    }

    @Test
    void transactionStatusChecksUseChainlengthOrOwningBlock() throws Exception {
        Sha256Hash oldBlock = Sha256Hash.of("old-status-block".getBytes());
        Sha256Hash atBlock = Sha256Hash.of("floor-status-block".getBytes());
        Sha256Hash tx1 = Sha256Hash.of("tx1".getBytes());
        Sha256Hash tx2 = Sha256Hash.of("tx2".getBytes());
        BlockStoreInterface store = store(100L, 1000L, 5000L);
        when(store.getBlockEvaluationsByhashs(oldBlock)).thenReturn(
                BlockEvaluation.build(oldBlock, 50L, 50L, 0L, 0L, 2L, true));
        when(store.getBlockEvaluationsByhashs(atBlock)).thenReturn(
                BlockEvaluation.build(atBlock, 100L, 100L, 0L, 0L, 2L, true));

        TransactionStatusRecord byChainlength = new TransactionStatusRecord(
                tx1, TransactionStatus.CONFIRMED, null, 99L, "addr", 1L, 2L);
        assertThrows(PrunedHistoryException.class,
                () -> PrunedHistoryContract.assertTransactionStatusReadable(
                        store, byChainlength, "transaction"));

        TransactionStatusRecord byBlock = new TransactionStatusRecord(
                tx1, TransactionStatus.CONFIRMED, oldBlock, null, "addr", 1L, 2L);
        assertThrows(PrunedHistoryException.class,
                () -> PrunedHistoryContract.assertTransactionStatusReadable(
                        store, byBlock, "transaction"));

        TransactionStatusRecord retained = new TransactionStatusRecord(
                tx2, TransactionStatus.CONFIRMED, atBlock, null, "addr", 1L, 2L);
        PrunedHistoryContract.assertTransactionStatusesReadable(
                store, List.of(retained), "transaction");
        PrunedHistoryContract.assertTransactionStatusReadable(store, null, "transaction");
    }

    @Test
    void rewardListCheckRejectsOnlyBelowFloorRows() throws Exception {
        BlockStoreInterface store = store(100L, 1000L, 5000L);
        Sha256Hash old = Sha256Hash.of("old-reward".getBytes());
        Sha256Hash retained = Sha256Hash.of("retained-reward".getBytes());
        PrunedHistoryException e = assertThrows(PrunedHistoryException.class,
                () -> PrunedHistoryContract.assertRewardsReadable(store,
                        List.of(new TXReward(retained, true, false, Sha256Hash.ZERO_HASH,
                                null, 100L),
                                new TXReward(old, true, false, Sha256Hash.ZERO_HASH,
                                        null, 99L)),
                        "reward"));
        assertEquals("pruned history: reward " + old + " is below retained floor 100",
                e.getMessage());
        PrunedHistoryContract.assertRewardsReadable(store,
                List.of(new TXReward(retained, true, false, Sha256Hash.ZERO_HASH, null, 100L)),
                "reward");
        PrunedHistoryContract.assertRewardsReadable(store, List.of(), "reward");
    }

    @Test
    void outputCheckRejectsBelowFloorSpenderButKeepsUnspentOldOutput() throws Exception {
        BlockStoreInterface store = store(100L, 1000L, 5000L);
        Sha256Hash owner = Sha256Hash.of("owner".getBytes());
        Sha256Hash oldSpender = Sha256Hash.of("old-spender".getBytes());
        when(store.getBlockEvaluationsByhashs(oldSpender)).thenReturn(
                BlockEvaluation.build(oldSpender, 50L, 50L, 0L, 0L, 2L, true));

        UTXO spent = new UTXO();
        spent.setBlockHash(owner);
        spent.setIndex(0L);
        spent.setSpent(true);
        spent.setSpenderBlockHash(oldSpender);
        assertThrows(PrunedHistoryException.class,
                () -> PrunedHistoryContract.assertOutputReadable(store, spent, "output", "k"));

        UTXO unspent = new UTXO();
        unspent.setBlockHash(owner);
        unspent.setIndex(0L);
        unspent.setSpent(false);
        PrunedHistoryContract.assertOutputReadable(store, unspent, "output", "k");
    }
}
