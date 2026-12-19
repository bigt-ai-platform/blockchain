package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.server.service.base.ServiceBaseCheck.ReferenceFeeCheck;
import net.bigtai.store.BlockStoreInterface;

/**
 * A pruned node must apply a recorded branch reference veto (and a recorded
 * accepted reference's fee) without loading old body bytes.
 */
class PrunedRecordedReferenceVetoTest {

    @Test
    void aRecordedVetoRejectsTheReferenceWithoutLoadingItsBody() throws Exception {
        NetworkParameters params = TestParams.get();
        Sha256Hash prevReward = Sha256Hash.of("prev-reward".getBytes(StandardCharsets.UTF_8));
        Sha256Hash pruned = Sha256Hash.of("pruned-losing-anchor".getBytes(StandardCharsets.UTF_8));
        String summary = new String(ReferenceVerdicts.frameSummary("B|1\nL|" + pruned + "\n"),
                StandardCharsets.UTF_8);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(eq(ReferenceVerdicts.OUTCOME_SERVICE),
                eq("sum|" + Utils.HEX.encode(prevReward.getBytes()))))
                .thenReturn(summary.getBytes(StandardCharsets.UTF_8));

        ReferenceVerdicts.Result verdict = ReferenceVerdicts.evaluate(10L, Set.of(pruned), store, null,
                prevReward, prevReward);
        assertEquals(Set.of(pruned), verdict.vetoed());
        assertEquals(Set.of(), verdict.accepted());

        Block beacon = Block.setBlock7(params, prevReward, prevReward,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        beacon.setHeight(100);
        RewardInfo ri = new RewardInfo(prevReward, new HashSet<>(Set.of(pruned)), 10L);
        ReferenceFeeCheck fees = ServiceBaseCheck.computeReferenceFees(beacon, ri, verdict,
                0L, Set.of(), store, params);
        assertNull(fees.missing, "a recorded veto is a verdict, not a missing dependency");
        assertEquals(BigInteger.ZERO, fees.total);
        verify(store, never()).get(pruned);
        verify(store, never()).getBlockEvaluationsByhashs(any());
    }

    @Test
    void aRecordedAcceptedReferenceUsesItsRecordedFeeWithoutItsBody() throws Exception {
        NetworkParameters params = TestParams.get();
        Sha256Hash prevReward = Sha256Hash.of("prev-reward-2".getBytes(StandardCharsets.UTF_8));
        Sha256Hash recorded = Sha256Hash.of("recorded-winner".getBytes(StandardCharsets.UTF_8));
        String summary = new String(ReferenceVerdicts.frameSummary(
                "B|1\nA|" + recorded + "\nF|" + recorded + "|1234\n"),
                StandardCharsets.UTF_8);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(eq(ReferenceVerdicts.OUTCOME_SERVICE),
                eq("sum|" + Utils.HEX.encode(prevReward.getBytes()))))
                .thenReturn(summary.getBytes(StandardCharsets.UTF_8));
        when(store.getBlockEvaluationsByhashs(eq(recorded)))
                .thenReturn(BlockEvaluation.build(recorded, 1L, 5L, 0L, 0L, 2L, true));

        ReferenceVerdicts.Result verdict = ReferenceVerdicts.evaluate(10L, Set.of(recorded), store, null,
                prevReward, prevReward);
        assertEquals(Set.of(recorded), verdict.accepted());

        Block beacon = Block.setBlock7(params, prevReward, prevReward,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        beacon.setHeight(100);
        RewardInfo ri = new RewardInfo(prevReward, new HashSet<>(Set.of(recorded)), 10L);
        ReferenceFeeCheck fees = ServiceBaseCheck.computeReferenceFees(beacon, ri, verdict,
                0L, Set.of(), store, params);
        assertNull(fees.missing, "a recorded accepted reference must not defer for a pruned body");
        assertEquals(0, fees.total.compareTo(BigInteger.valueOf(1234)));
        verify(store, never()).get(recorded);
    }

    @Test
    void recordedVetoConfirmsThroughTheProductionRewardPathWithoutItsBody() throws Exception {
        assertRecordedReferenceConfirms("B|1\nL|%s\n", false);
    }

    @Test
    void recordedAcceptedConfirmsThroughTheProductionRewardPathWithoutItsBody() throws Exception {
        assertRecordedReferenceConfirms("B|1\nA|%s\nF|%s|1234\n", true);
    }

    private void assertRecordedReferenceConfirms(String summaryTemplate, boolean recordedAccepted)
            throws Exception {
        NetworkParameters params = TestParams.get();
        Sha256Hash prevReward = Sha256Hash.of("pruned-prev".getBytes(StandardCharsets.UTF_8));
        Sha256Hash pruned = Sha256Hash.of("pruned-ref".getBytes(StandardCharsets.UTF_8));
        String summaryBody = String.format(summaryTemplate, pruned, pruned);
        String summary = new String(ReferenceVerdicts.frameSummary(summaryBody),
                StandardCharsets.UTF_8);

        Block beacon = Block.setBlock7(params, prevReward, prevReward,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        beacon.setHeight(100);
        RewardInfo ri = new RewardInfo(prevReward, new HashSet<>(Set.of(pruned)), 6L);
        Transaction tx = new Transaction(params);
        tx.setData(ri.toByteArray());
        beacon.addTransaction(tx);
        Sha256Hash actualBeaconHash = beacon.getHash();
        Sha256Hash expectedBeacon = actualBeaconHash;

        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.getMaxConfirmedReward(org.mockito.ArgumentMatchers.any()))
                .thenReturn(new TXReward(prevReward, true, false, Sha256Hash.ZERO_HASH,
                        Sha256Hash.ZERO_HASH, 5L));
        when(cache.isTxValidated(org.mockito.ArgumentMatchers.any(Sha256Hash.class))).thenReturn(true);
        when(cache.isTxValidated(org.mockito.ArgumentMatchers.any(Block.class))).thenReturn(true);

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getRewardChainLength(rig(prevReward))).thenReturn(5L);
        when(store.getRewardConfirmed(org.mockito.ArgumentMatchers.any())).thenReturn(false);
        when(store.getPosState(org.mockito.ArgumentMatchers.eq(ReferenceVerdicts.OUTCOME_SERVICE),
                org.mockito.ArgumentMatchers.eq("sum|" + Utils.HEX.encode(prevReward.getBytes()))))
                .thenReturn(summary.getBytes(StandardCharsets.UTF_8));
        when(store.isBlockPruned(rig(pruned))).thenReturn(true);

        Set<Sha256Hash> confirmed = new HashSet<>();
        Set<Sha256Hash> referencedValidationCalls = new HashSet<>();
        Set<Sha256Hash> blockWrapRequests = new HashSet<>();
        ServiceVerifyReward service = new ServiceVerifyReward(mock(ServerConfiguration.class), params,
                cache, null) {
            @Override
            public long getRewardCutoffHeight(Sha256Hash prevRewardHash, BlockStoreInterface s) {
                return 0L;
            }

            @Override
            protected SolidityState checkBeaconSolidity(Block b, BlockStoreInterface s) {
                return SolidityState.getSuccessState();
            }

            @Override
            public void solidifyBlocks(RewardInfo info, BlockStoreInterface s) {
            }

            @Override
            public void solidifyBlock(Block block, SolidityState state, boolean setChainlengthSuccess,
                    BlockStoreInterface s) {
            }

            @Override
            public BlockWrap getBlockWrap(Sha256Hash hash, BlockStoreInterface s) {
                blockWrapRequests.add(hash);
                if (hash.equals(expectedBeacon)) {
                    return new BlockWrap(beacon, BlockEvaluation.build(hash, 99L, -1L, 0L, 0L,
                            0L, false), params);
                }
                return null;
            }

            @Override
            protected SolidityState checkReferencedSolidity(Block b, BlockStoreInterface s,
                    Sha256Hash branchAnchor) {
                referencedValidationCalls.add(b.getHash());
                return SolidityState.getSuccessState();
            }

            @Override
            public void confirmBlocksSorted(BlockStoreInterface s, long chainlength, boolean checksum,
                    Collection<BlockWrap> blocks, HashSet<Sha256Hash> traversed) throws BlockStoreException {
                for (BlockWrap w : blocks) {
                    confirmed.add(w.getBlockHash());
                }
            }
        };

        service.verifyRewardChainConfirmReferenced(beacon, store);

        assertTrue(confirmed.contains(actualBeaconHash),
                "the beacon confirms even when its recorded reference body is pruned");
        assertFalse(confirmed.contains(pruned),
                "a recorded reference is not re-confirmed from its old body");
        assertFalse(referencedValidationCalls.contains(pruned),
                "recorded references skip full body validation");
        assertFalse(blockWrapRequests.contains(pruned),
                "recorded references are not loaded through getBlockWrap");
        verify(store, never()).get(pruned);
        verify(store, never()).getBlockWrap(pruned);
        assertTrue(recordedAccepted == summaryBody.contains("\nA|"));
    }

    private static Sha256Hash rig(Sha256Hash h) {
        return org.mockito.ArgumentMatchers.eq(h);
    }
}
