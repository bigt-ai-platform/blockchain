package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertThrows;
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
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;

/**
 * VX-1/VX-2 (2026-12-17 review): a beacon is Invalid when any block it names
 * fails FULL validation. Before this rule the confirm path only re-checked
 * signatures and the embedded STAKE/EXIT authorization, so a block that failed
 * the value/fee/type checks was silently dropped and the beacon still confirmed
 * the rest — and the dropped block still counted as "confirmed" to ancestry
 * readers for the confirmation window.
 *
 * <p>The reference here is a fee-less, empty TRANSFER: it passes the old
 * signature/authorization probes but fails value validation. The beacon must be
 * rejected, and nothing may be confirmed.
 */
class InvalidReferenceMakesBeaconInvalidTest {

    @Test
    void aBeaconNamingAReferenceThatFailsValueValidationIsRejected() throws Exception {
        NetworkParameters params = TestParams.get();
        Sha256Hash prev = Sha256Hash.of("prev-beacon-vx1".getBytes());
        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.getMaxConfirmedReward(any())).thenReturn(
                new TXReward(prev, true, false, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, 5L));
        when(cache.isTxValidated(any(Sha256Hash.class))).thenReturn(true);
        when(cache.isTxValidated(any(Block.class))).thenReturn(true);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getRewardChainLength(any())).thenReturn(5L);
        when(store.getRewardConfirmed(any())).thenReturn(false);
        when(store.getPosState(any(), any())).thenReturn(null);

        // Fee-less, empty TRANSFER: formally parseable, value-invalid.
        Block ref = Block.setBlock7(params, prev, prev, BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Sha256Hash refHash = ref.getHash();
        Block beacon = beacon(params, prev, refHash, 6L);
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
            public void confirmBlocksSorted(BlockStoreInterface s, long chainlength, boolean checksum,
                    Collection<BlockWrap> blocks, HashSet<Sha256Hash> traversed) throws BlockStoreException {
                for (BlockWrap w : blocks) {
                    confirmed.add(w.getBlockHash());
                }
            }
        };

        assertThrows(VerificationException.class,
                () -> verifier.verifyRewardChainConfirmReferenced(beacon, store),
                "VX-1: a beacon naming an invalid reference is itself Invalid");
        assertTrue(confirmed.isEmpty(),
                "VX-1/VX-2: the beacon must not confirm any part of a set containing an invalid reference");
    }

    private static Block beacon(NetworkParameters params, Sha256Hash prev, Sha256Hash reference,
            long chainlength) {
        Transaction rewardTx = new Transaction(params);
        rewardTx.setDataClassName("RewardInfo");
        RewardInfo ri = new RewardInfo(prev, new HashSet<>(), chainlength);
        ri.getBlocks().add(reference);
        rewardTx.setData(ri.toByteArray());
        Block beacon = Block.setBlock7(params, prev, prev, BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        beacon.addTransaction(rewardTx);
        return beacon;
    }
}
