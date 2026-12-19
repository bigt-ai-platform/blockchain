package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;

/**
 * VAL-N5 (2026-12-12 review): reference membership is a CHAIN fact. The old
 * confirm gate filtered the accepted set with {@code hasSpentInputs}, which
 * reads this node's {@code outputs.spenderblockhash}; a reference spent on a
 * competing branch was dropped here (and the F1 fee check then rejected the
 * beacon on this node only). The set must come from the beacon's own ancestry.
 */
class BranchDerivedReferenceMembershipTest {

    @Test
    void aLocallySpentReferenceStaysAcceptedWhenTheAncestryDoesNotConflict() throws Exception {
        NetworkParameters params = TestParams.get();
        Sha256Hash prev = Sha256Hash.of("prev-beacon".getBytes());
        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.getMaxConfirmedReward(any())).thenReturn(
                new TXReward(prev, true, false, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, 5L));
        when(cache.isTxValidated(any(Sha256Hash.class))).thenReturn(true);
        when(cache.isTxValidated(any(net.bigtai.core.Block.class))).thenReturn(true);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getRewardChainLength(any())).thenReturn(5L);
        when(store.getRewardConfirmed(any())).thenReturn(false);
        when(store.getPosState(any(), any())).thenReturn(null);
        when(store.getPosState(org.mockito.ArgumentMatchers.eq("refout"),
                org.mockito.ArgumentMatchers.eq("sum|" + net.bigtai.core.Utils.HEX.encode(prev.getBytes()))))
                .thenReturn(net.bigtai.server.service.base.ReferenceVerdicts.frameSummary("B|1\n"));

        Transaction rewardTx = new Transaction(params);
        rewardTx.setDataClassName("RewardInfo");
        RewardInfo ri = new RewardInfo(prev, new HashSet<>(), 6L);
        Block ref = Block.setBlock7(params, prev, prev, BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Sha256Hash refHash = ref.getHash();
        ri.getBlocks().add(refHash);
        rewardTx.setData(ri.toByteArray());

        Block beacon = Block.setBlock7(params, prev, prev, BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        beacon.addTransaction(rewardTx);
        Sha256Hash beaconHash = beacon.getHash();

        BlockWrap refWrap = new BlockWrap(ref, BlockEvaluation.build(refHash, 0, -1,
                System.currentTimeMillis(), System.currentTimeMillis(), 0, false), params);
        when(store.getBlockWrap(refHash)).thenReturn(refWrap);

        Set<Sha256Hash> confirmed = new HashSet<>();
        ServiceVerifyReward verifier = new ServiceVerifyReward(mock(ServerConfiguration.class), params,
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
                // The membership gate is under test; solidification has its own path.
            }

            @Override
            public void solidifyBlock(Block block, SolidityState state, boolean setChainlengthSuccess,
                    BlockStoreInterface s) {
            }

            @Override
            public BlockWrap getBlockWrap(Sha256Hash hash, BlockStoreInterface s) {
                Block b = hash.equals(beaconHash) ? beacon : hash.equals(refHash) ? ref : null;
                if (b == null) {
                    return null;
                }
                return new BlockWrap(b, BlockEvaluation.build(hash, 0, -1,
                        System.currentTimeMillis(), System.currentTimeMillis(), 0, false), params);
            }

            @Override
            protected SolidityState checkReferencedSolidity(Block b, BlockStoreInterface s,
                    Sha256Hash branchAnchor) {
                // This test isolates accepted-set membership; the synthetic
                // reference has no fee-paying transaction. VX-1 validation is
                // covered by its own test.
                return SolidityState.getSuccessState();
            }

            @Override
            public boolean hasSpentInputs(Set<BlockWrap> blocks, boolean checkChainlength,
                    BlockStoreInterface s) {
                // The LOCAL spender row says the reference is already spent (on
                // a competing branch). Branch-derived membership must ignore it.
                return true;
            }

            @Override
            public void confirmBlocksSorted(BlockStoreInterface s, long chainlength, boolean checksum,
                    Collection<BlockWrap> blocks, HashSet<Sha256Hash> traversed) throws BlockStoreException {
                for (BlockWrap w : blocks) {
                    confirmed.add(w.getBlockHash());
                }
            }
        };

        verifier.verifyRewardChainConfirmReferenced(beacon, store);

        assertTrue(confirmed.contains(refHash),
                "a local spender on another branch must not remove the declared reference");
        assertTrue(confirmed.contains(beaconHash), "the beacon confirms with its declared reference");
    }
}
