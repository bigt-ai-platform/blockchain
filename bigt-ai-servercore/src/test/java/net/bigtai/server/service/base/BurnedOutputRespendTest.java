package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.math.BigInteger;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Coin;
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
 * C1 of {@code plan/l0-consensus-review-2026-12-01.md}.
 *
 * <p>A bond burned by a slashing is marked spent with
 * {@link Sha256Hash#ZERO_HASH} as the "spender". The same marker is used to
 * cancel the slashing refund/reporter mints on an unwind. There is no block
 * with that hash, so the conflict check fell into its "cannot load the spender
 * block" branch and answered {@link ServiceBaseConfirmation#NoConflict} — the
 * burned output could be confirmed as spent a second time.
 *
 * <p>An output that is spent by anything other than the current block is a
 * conflict; an unloadable spender marker must fail closed, never "allowed".
 */
class BurnedOutputRespendTest {

    @Test
    void aBurnedOutputCanNeverBeSpentAgain() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);

        Block creator = Block.createBlock(params, genesis, genesis);
        creator.setTime(genesis.getTimeSeconds() + 1);
        Block resPender = Block.createBlock(params, genesis, genesis);
        resPender.setTime(genesis.getTimeSeconds() + 2);

        Sha256Hash creatorHash = creator.getHash();
        Sha256Hash burnedTx = Sha256Hash.of("bonded-deposit-tx".getBytes());

        // Confiscated bond: spent, but the "spender" is ZERO_HASH — the burn
        // marker written by StakeService.confiscateBond (and the cancelled
        // slashing mint on an unwind).
        UTXO burned = new UTXO();
        burned.setBlockHash(creatorHash);
        burned.setHash(burnedTx);
        burned.setIndex(0);
        burned.setSpenderBlockHash(Sha256Hash.ZERO_HASH);
        burned.setSpent(true);
        burned.setConfirmed(false);
        burned.setValue(new Coin(BigInteger.TEN, NetworkParameters.BIGT_AI_TOKENID));
        burned.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        burned.setScript(new net.bigtai.script.Script(new byte[] { 0x51 }));

        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.getTransactionOutput(any(), any()))
                .thenReturn(Json.jsonmapper().writeValueAsBytes(burned));
        // Neither the creating block nor the ZERO_HASH "spender" is loadable.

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
        TransactionOutPoint op = TransactionOutPoint.fromTransactionOutPoint4(params, 0, creatorHash, burnedTx);
        ConflictCandidate spend = ConflictCandidate.fromTransactionOutpoint(
                new BlockWrap(resPender, BlockEvaluation.buildInitial(resPender), params), op);

        long verdict = service.hasConflictDependencyChainlength(spend, false, store);
        assertTrue(service.hasConflictDependency(verdict, false),
                "C1: a burned output can never be spent again; got verdict " + verdict);

        // The chainlength form must reach the same fail-closed answer.
        ServiceBaseConfirmation.clearConflictCache();
        long chained = service.hasConflictDependencyChainlength(spend, true, store);
        assertTrue(service.hasConflictDependency(chained, true),
                "C1: the chainlength conflict path must also reject a spend of a burned output; got "
                        + chained);
    }
}
