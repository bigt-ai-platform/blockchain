package net.bigtai.server.service;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.Set;

import net.bigtai.core.Block;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.SolidityState;
import net.bigtai.server.service.base.ServiceVerifyReward;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * Builds a real {@link ServiceVerifyReward} confirmation path over a real
 * store for PostgreSQL-backed consensus regression tests. The shared
 * reference verdict, branch-summary recording, reward/fee enforcement and
 * handler confirmation all run; only unrelated solidity/solidify hooks are
 * isolated so a fixture can focus on the reference verdict under test.
 */
public final class ConsensusConfirmTestSupport {

    private ConsensusConfirmTestSupport() {
    }

    public static ServiceVerifyReward confirmVerifier(NetworkParameters params, BlockStoreInterface store)
            throws Exception {
        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.isTxValidated(any(Sha256Hash.class))).thenReturn(true);
        when(cache.isTxValidated(any(Block.class))).thenReturn(true);
        when(cache.getMaxConfirmedReward(any(BlockStoreInterface.class))).thenReturn(store.getMaxConfirmedReward());
        ServiceVerifyReward verifier = new ServiceVerifyReward(new ServerConfiguration(), params, cache,
                Json.jsonmapper()) {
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
            public BlockWrap getBlockWrap(Sha256Hash hash, BlockStoreInterface s) throws BlockStoreException {
                Block b = s.get(hash);
                if (b == null) {
                    return null;
                }
                return new BlockWrap(b, s.getBlockEvaluationsByhashs(hash), params);
            }

            @Override
            protected SolidityState checkReferencedSolidity(Block b, BlockStoreInterface s,
                    Sha256Hash branchAnchor) {
                return SolidityState.getSuccessState();
            }

            @Override
            public boolean hasSpentInputs(Set<BlockWrap> blocks, boolean checkChainlength,
                    BlockStoreInterface s) {
                return false;
            }
        };
        return verifier;
    }
}
