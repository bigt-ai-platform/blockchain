package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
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
 * M6 (2026-12-01 review): an EMPTY accepted reference set is a legitimate
 * beacon state.
 *
 * <p>{@code verifyRewardChainConfirmReferenced} removed every reference the
 * conflict gate flagged and then did {@code if (allApprovedNewBlocks.size() <=
 * 1) return;}. The beacon itself is always in that set, so "empty accepted set"
 * became "return without confirming the beacon": the beacon stayed unconfirmed,
 * the next proposer referenced the same unusable block again, and the reward
 * chain stalled.
 *
 * <p>Fixture: the conflict gate is forced to drop the beacon's only reference
 * (a valid block that the gate flags). The beacon must still confirm.
 */
class EmptyAcceptedSetBeaconTest {

    @Test
    void anEmptyAcceptedSetStillConfirmsTheBeacon() throws Exception {
        NetworkParameters params = TestParams.get();
        Sha256Hash prev = Sha256Hash.of("prev-beacon".getBytes());
        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.getMaxConfirmedReward(any())).thenReturn(
                new TXReward(prev, true, false, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, 5L));
        when(cache.isTxValidated(any())).thenReturn(true);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getRewardChainLength(any())).thenReturn(5L);
        when(store.getRewardConfirmed(any())).thenReturn(false);
        when(store.getPosState(any(), any())).thenReturn(null);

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
                // The gate under test decides acceptance; solidification is
                // covered by its own production path.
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
            public boolean hasSpentInputs(Set<BlockWrap> blocks, boolean checkChainlength,
                    BlockStoreInterface s) {
                // This is exactly the gate's answer: the reference spends an
                // output already spent by a confirmed block.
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

        assertFalse(confirmed.contains(refHash), "the conflicting reference is not confirmed");
        assertTrue(confirmed.contains(beaconHash),
                "the beacon must confirm with an empty accepted set instead of stalling the chain");
    }
}
