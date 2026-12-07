package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.UTXO;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.core.ConflictCandidate;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * VAL-N12 (2026-12-13 review): the conflict check gave up ("no conflict")
 * whenever the spender block's BODY was not stored — the spender is older than
 * the 40-beacon reward window, or a {@code fullpruned} store blanked its bytes.
 * A spend older than the lookback could therefore be spent a second time.
 *
 * <p>The durable spend index keeps the outpoint-to-spender fact even after the
 * body is gone, so the check must report the conflict from the index instead of
 * falling back to "no conflict". A store without an index row keeps the legacy
 * answer (a fresh genesis writes the row for every confirmed spend).
 */
class SpendIndexConflictTest {

    private record Fixture(NetworkParameters params, Block creator, Block claimant, Block spender,
            Sha256Hash txHash, TransactionOutPoint op, BlockWrap claimantWrap) {
    }

    private Fixture fixture(String tag) throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block creator = Block.createBlock(params, genesis, genesis);
        Block claimant = Block.createBlock(params, genesis, genesis);
        claimant.setTime(genesis.getTimeSeconds() + 1);
        Block spender = Block.createBlock(params, genesis, genesis);
        spender.setTime(genesis.getTimeSeconds() + 2);
        Sha256Hash txHash = Sha256Hash.of((tag + "-tx").getBytes());
        TransactionOutPoint op = TransactionOutPoint.fromTransactionOutPoint4(params, 0, creator.getHash(), txHash);
        return new Fixture(params, creator, claimant, spender, txHash, op,
                new BlockWrap(claimant, BlockEvaluation.buildInitial(claimant), params));
    }

    @Test
    void aDeepSpendIsAConflictWhenTheSpenderBodyIsGone() throws Exception {
        Fixture f = fixture("deep-spend");
        ServiceBaseConfirmation service = service(spentBy(f), f.creator());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        // The spender body is gone: neither the cache nor the store has it.
        when(store.get(eq(f.spender().getHash()))).thenReturn(null);
        when(store.getSpendIndex(eq(f.creator().getHash()), eq(f.txHash()), eq(0L)))
                .thenReturn(new BlockStoreInterface.SpendIndexEntry(f.spender().getHash(), 7L));

        ConflictCandidate candidate = ConflictCandidate.fromTransactionOutpoint(f.claimantWrap(), f.op());

        assertEquals(7L, service.hasConflictDependencyChainlength(candidate, true, store),
                "the durable index must supply the confirmed position for a deep spend");
        assertEquals(7L, service.hasConflictDependencyChainlength(candidate, false, store),
                "the index still names the conflicting position in the non-chainlength mode");
    }

    @Test
    void aMissingIndexRowKeepsTheLegacyAnswer() throws Exception {
        Fixture f = fixture("legacy-spend");
        ServiceBaseConfirmation service = service(spentBy(f), f.creator());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(eq(f.spender().getHash()))).thenReturn(null);
        when(store.get(eq(f.creator().getHash()))).thenReturn(f.creator());
        when(store.getSpendIndex(eq(f.creator().getHash()), eq(f.txHash()), eq(0L))).thenReturn(null);

        assertEquals(ServiceBaseConfirmation.NoConflict,
                service.hasConflictDependencyChainlength(
                        ConflictCandidate.fromTransactionOutpoint(f.claimantWrap(), f.op()), true, store),
                "a store with no durable record keeps the pre-VAL-N12 behaviour");
    }

    @Test
    void anUnreadableIndexDefersInsteadOfPermittingTheSpend() throws Exception {
        Fixture f = fixture("unreadable-index");
        ServiceBaseConfirmation service = service(spentBy(f), f.creator());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(eq(f.spender().getHash()))).thenReturn(null);
        when(store.getSpendIndex(any(), any(), anyLong())).thenThrow(new BlockStoreException("index unavailable"));

        assertThrows(TransientCheckException.class,
                () -> service.hasConflictDependencyChainlength(
                        ConflictCandidate.fromTransactionOutpoint(f.claimantWrap(), f.op()), true, store),
                "an unreadable index is missing state, not a permit to double spend");
    }

    private UTXO spentBy(Fixture f) {
        UTXO spent = new UTXO();
        spent.setBlockHash(f.creator().getHash());
        spent.setHash(f.txHash());
        spent.setIndex(0);
        spent.setSpenderBlockHash(f.spender().getHash());
        spent.setSpent(true);
        spent.setConfirmed(true);
        spent.setValue(new net.bigtai.core.Coin(java.math.BigInteger.TEN, NetworkParameters.BIGT_AI_TOKENID));
        spent.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        spent.setScript(new net.bigtai.script.Script(new byte[] { 0x51 }));
        return spent;
    }

    private ServiceBaseConfirmation service(UTXO spent, Block creator) throws Exception {
        NetworkParameters params = TestParams.get();
        CacheBlockService cache = mock(CacheBlockService.class);
        when(cache.getTransactionOutput(any(), any())).thenReturn(Json.jsonmapper().writeValueAsBytes(spent));
        when(cache.getBlock(any(), any())).thenReturn(null);
        when(cache.getBlock(eq(creator.getHash()), any())).thenReturn(creator.bitcoinSerialize());
        when(cache.getBlockEvaluation(any(), any())).thenReturn(null);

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
            protected void connectUTXOs(Block block, List<net.bigtai.core.Transaction> transactions,
                    BlockStoreInterface blockStore) {
            }

            @Override
            public void calculateBlockOrderMatchingResult(Block block, BlockStoreInterface blockStore) {
            }
        };
        ServiceBaseConfirmation.clearConflictCache();
        return service;
    }
}
