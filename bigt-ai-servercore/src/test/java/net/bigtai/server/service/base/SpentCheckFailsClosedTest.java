package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * M7 of {@code plan/l0-consensus-review-2026-12-01.md}.
 *
 * <p>Two consensus guards treated an ERROR as permission:
 * <ul>
 * <li>{@code hasSpentInputs} caught a store failure around the whole check and
 * returned {@code false} ("no block spends an input"), so a beacon could be
 * confirmed without the spent-input check ever running;</li>
 * <li>the monotone-finality guard in the reorg path caught every exception and
 * continued, so a reorg that could not read the finalized checkpoint proceeded
 * to unwind as if it were above finality.</li>
 * </ul>
 * A failing check is not a passing check: both must fail closed.
 */
class SpentCheckFailsClosedTest {

    @Test
    void aStoreErrorDuringTheSpentCheckIsRetryableNotAPermit() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block spender = Block.createBlock(params, genesis, genesis);
        spender.setTime(genesis.getTimeSeconds() + 1);

        Transaction tx = new Transaction(params);
        tx.addInput(Sha256Hash.of("source".getBytes()), Sha256Hash.of("source-tx".getBytes()), 0,
                new net.bigtai.script.Script(new byte[] { 0x51 }));
        spender.addTransaction(tx);
        spender.invalidateTransactionHashes();

        ServiceBaseConfirmation service = new ServiceBaseConfirmation(null, params, null, Json.jsonmapper()) {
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
        when(store.getOutputSpentStatus(any())).thenThrow(new BlockStoreException("store unavailable"));

        BlockWrap wrap = new BlockWrap(spender, net.bigtai.core.BlockEvaluation.buildInitial(spender), params);
        // H5/K6 (2026-12-07): a store error is missing chain state, not a
        // conflict. It must stay RETRYABLE; the old "treat as spent" answer
        // invalidated the block and dropped its references permanently.
        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.server.data.TransientCheckException.class,
                () -> service.hasSpentInputs(new HashSet<>(List.of(wrap)), false, store),
                "a spent-input check that cannot read the store must defer, not decide");
    }

    @Test
    void aFinalityGuardErrorDefersTheReorgInsteadOfProceeding() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block newHead = Block.createBlock(params, genesis, genesis);
        newHead.setBlockType(BlockType.BLOCKTYPE_BEACON);
        newHead.setTime(genesis.getTimeSeconds() + 1);

        CacheBlockService cache = mock(CacheBlockService.class);
        TXReward tip = new TXReward();
        tip.setBlockHash(genesis.getHash());
        tip.setChainLength(1);
        when(cache.getMaxConfirmedReward(any())).thenReturn(tip);

        ServiceVerifyReward verify = new ServiceVerifyReward(mock(ServerConfiguration.class), params, cache,
                Json.jsonmapper()) {
            @Override
            public Block findSplit(Block newChainHead, Block oldChainHead, BlockStoreInterface store) {
                // A real split below the new head: unwind is required.
                return UtilGeneseBlock.createGenesis(params);
            }

            @Override
            protected LinkedList<Block> getPartialChain(Block higher, Block lower, BlockStoreInterface store) {
                return new LinkedList<>();
            }
        };

        net.bigtai.server.service.CasperService casper = mock(net.bigtai.server.service.CasperService.class);
        when(casper.getLastFinalizedCheckpoint(any()))
                .thenThrow(new RuntimeException("finality store unavailable"));
        verify.setCasperServiceProvider(new org.springframework.beans.factory.ObjectProvider<>() {
            @Override
            public net.bigtai.server.service.CasperService getObject() {
                return casper;
            }

            @Override
            public net.bigtai.server.service.CasperService getObject(Object... args) {
                return casper;
            }

            @Override
            public net.bigtai.server.service.CasperService getIfAvailable() {
                return casper;
            }

            @Override
            public net.bigtai.server.service.CasperService getIfUnique() {
                return casper;
            }
        });

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(eq(genesis.getHash()))).thenReturn(genesis);

        ServiceVerifyReward.ReorgOutcome outcome = verify.handleNewBestChainAttempt(newHead, store, null, false);
        assertEquals(ServiceVerifyReward.ReorgStatus.DEFERRED, outcome.status(),
                "M7: an unreadable finalized checkpoint must DEFER the reorg, never unwind as if allowed");
        assertFalse(outcome.reconnectFailed(), "nothing was unwound");
    }
}
