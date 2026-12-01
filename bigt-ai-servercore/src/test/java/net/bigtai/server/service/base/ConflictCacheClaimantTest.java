package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.core.ConflictCandidate;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * H-4 (phase-2 review): the per-cycle TXOUT conflict cache was keyed by the
 * outpoint alone and filled from the FIRST claimant. A second block claiming
 * the same outpoint in the same cycle therefore read the first block's
 * "no conflict" verdict and could double-spend the outpoint. The key now names
 * the claiming block too.
 */
class ConflictCacheClaimantTest {

    @Test
    void aSecondClaimantIsNotServedTheFirstClaimantsVerdict() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block first = Block.createBlock(params, genesis, genesis);
        first.setTime(genesis.getTimeSeconds() + 1);
        Block second = Block.createBlock(params, genesis, genesis);
        second.setTime(genesis.getTimeSeconds() + 2);
        // The source block of the fabricated output: stored but not referenced
        // by a beacon yet (chainlength -1), so the H7 source rule allows it.
        Block creatorBlock = Block.createBlock(params, genesis, genesis);
        creatorBlock.setTime(genesis.getTimeSeconds() + 3);

        BlockEvaluation firstEval = BlockEvaluation.build(first.getHash(), 1, 7,
                System.currentTimeMillis(), System.currentTimeMillis(), 2, true);
        BlockEvaluation secondEval = BlockEvaluation.build(second.getHash(), 2, 8,
                System.currentTimeMillis(), System.currentTimeMillis(), 2, true);

        Sha256Hash creator = creatorBlock.getHash();
        Sha256Hash txHash = Sha256Hash.of("tx".getBytes());
        UTXO spent = new UTXO();
        spent.setBlockHash(creator);
        spent.setHash(txHash);
        spent.setIndex(0);
        spent.setSpenderBlockHash(first.getHash());
        spent.setSpent(true);
        spent.setConfirmed(true);
        spent.setValue(new net.bigtai.core.Coin(java.math.BigInteger.TEN,
                NetworkParameters.BIGT_AI_TOKENID));
        spent.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        spent.setScript(new net.bigtai.script.Script(new byte[] { 0x51 }));

        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.getTransactionOutput(any(), any()))
                .thenReturn(Json.jsonmapper().writeValueAsBytes(spent));
        when(cache.getBlock(eq(first.getHash()), any())).thenReturn(first.bitcoinSerialize());
        when(cache.getBlockEvaluation(eq(first.getHash()), any()))
                .thenReturn(Json.jsonmapper().writeValueAsBytes(firstEval));
        when(cache.getBlock(eq(creator), any())).thenReturn(creatorBlock.bitcoinSerialize());
        when(cache.getBlockEvaluation(eq(creator), any())).thenReturn(Json.jsonmapper().writeValueAsBytes(
                BlockEvaluation.build(creator, 1, -1, System.currentTimeMillis(),
                        System.currentTimeMillis(), 2, false)));

        ServiceBaseConfirmation service = new ServiceBaseConfirmation(null, params, cache, Json.jsonmapper()) {
            @Override
            protected void confirm(BlockWrap blockWrap, HashSet<Sha256Hash> traversedBlockHashes, long chainlength,
                    boolean confirmation, BlockStoreInterface store) {
            }

            @Override
            protected void connectTypeSpecificUTXOs(Block block, BlockStoreInterface blockStore) {
            }

            @Override
            protected void connectUTXOs(Block block, BlockStoreInterface blockStore) {
            }

            @Override
            protected void connectUTXOs(Block block, List<Transaction> transactions,
                    BlockStoreInterface blockStore) {
            }

            @Override
            public void calculateBlockOrderMatchingResult(Block block, BlockStoreInterface blockStore) {
            }
        };
        ServiceBaseConfirmation.clearConflictCache();

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        TransactionOutPoint op = TransactionOutPoint.fromTransactionOutPoint4(params, 0, creator, txHash);

        ConflictCandidate mine = ConflictCandidate.fromTransactionOutpoint(
                new BlockWrap(first, firstEval, params), op);
        ConflictCandidate other = ConflictCandidate.fromTransactionOutpoint(
                new BlockWrap(second, secondEval, params), op);

        assertEquals(ServiceBaseConfirmation.NoConflict,
                service.hasConflictDependencyChainlength(mine, false, store),
                "precondition: the first claimant IS the spender");
        assertEquals(7L, service.hasConflictDependencyChainlength(other, false, store),
                "the second claimant must see the first block's conflicting spend");
    }
}
