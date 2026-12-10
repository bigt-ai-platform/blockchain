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
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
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
 * VAL-N12/N1 (2026-12-13/14 reviews): the conflict check gave up ("no conflict")
 * whenever the spender block's BODY was not stored. The durable spend index is
 * keyed by (outpoint, confirming beacon); the check must find the row whose
 * beacon is on the claimant's branch, and must DEFER when a spent output has no
 * row at all.
 */
class SpendIndexConflictTest {

    private record Fixture(NetworkParameters params, Block genesis, Block creator, Block claimant, Block spender,
            Sha256Hash txHash, TransactionOutPoint op, BlockWrap claimantWrap) {
    }

    private Fixture fixture(String tag) throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block creator = Block.createBlock(params, genesis, genesis);
        Block claimant = Block.createBlock(params, genesis, genesis);
        claimant.setBlockType(BlockType.BLOCKTYPE_BEACON);
        claimant.setTime(genesis.getTimeSeconds() + 1);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(genesis.getHash(), new HashSet<>(List.of(creator.getHash())), 7L)
                .toByteArray());
        claimant.addTransaction(tx);
        claimant.invalidateTransactionHashes();
        Block spender = Block.createBlock(params, genesis, genesis);
        spender.setTime(genesis.getTimeSeconds() + 2);
        Sha256Hash txHash = Sha256Hash.of((tag + "-tx").getBytes());
        TransactionOutPoint op = TransactionOutPoint.fromTransactionOutPoint4(params, 0, creator.getHash(), txHash);
        return new Fixture(params, genesis, creator, claimant, spender, txHash, op,
                new BlockWrap(claimant, BlockEvaluation.buildInitial(claimant), params));
    }

    @Test
    void aDeepSpendIsAConflictWhenTheSpenderBodyIsGone() throws Exception {
        Fixture f = fixture("deep-spend");
        ServiceBaseConfirmation service = service(spentBy(f), f.creator());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(eq(f.spender().getHash()))).thenReturn(null);
        when(store.get(eq(f.genesis().getHash()))).thenReturn(f.genesis());
        when(store.getSpendIndexes(eq(f.creator().getHash()), eq(f.txHash()), eq(0L)))
                .thenReturn(List.of(new BlockStoreInterface.SpendIndexEntry(f.spender().getHash(), 7L,
                        f.genesis().getHash())));

        ConflictCandidate candidate = ConflictCandidate.fromTransactionOutpoint(f.claimantWrap(), f.op());
        assertEquals(7L, service.hasConflictDependencyChainlength(candidate, true, store),
                "the durable index must supply the confirmed position for a deep spend");
    }

    @Test
    void aSpentOutputWithNoIndexRowDefers() throws Exception {
        Fixture f = fixture("missing-index");
        ServiceBaseConfirmation service = service(spentBy(f), f.creator());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(eq(f.spender().getHash()))).thenReturn(null);
        when(store.get(eq(f.genesis().getHash()))).thenReturn(f.genesis());
        when(store.getSpendIndexes(eq(f.creator().getHash()), eq(f.txHash()), eq(0L))).thenReturn(List.of());

        assertThrows(TransientCheckException.class,
                () -> service.hasConflictDependencyChainlength(
                        ConflictCandidate.fromTransactionOutpoint(f.claimantWrap(), f.op()), true, store),
                "N1: a spent output without a durable row is missing state, not a pass");
    }

    /**
     * R-8 (2026-12-15 review): a non-beacon claimant has no RewardInfo parent,
     * so the old anchor lookup returned null and a pruned node deferred
     * forever. Its nearest beacon ancestor is the branch anchor.
     */
    @Test
    void aNonBeaconClaimantAnchorsOnItsParentBeacon() throws Exception {
        Fixture f = fixture("non-beacon-claimant");
        Block parentBeacon = f.claimant();
        Block claimant = Block.createBlock(f.params(), parentBeacon, parentBeacon);
        claimant.setBlockType(BlockType.BLOCKTYPE_TRANSFER);
        claimant.setTime(parentBeacon.getTimeSeconds() + 1);
        Transaction tx = new Transaction(f.params());
        tx.addInput(f.creator().getHash(), f.txHash(), 0, new net.bigtai.script.Script(new byte[] { 0x51 }));
        claimant.addTransaction(tx);
        claimant.invalidateTransactionHashes();
        BlockWrap claimantWrap = new BlockWrap(claimant, BlockEvaluation.buildInitial(claimant), f.params());

        ServiceBaseConfirmation service = service(spentBy(f), f.creator());
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(eq(f.spender().getHash()))).thenReturn(null);
        when(store.get(eq(f.genesis().getHash()))).thenReturn(f.genesis());
        when(store.get(eq(parentBeacon.getHash()))).thenReturn(parentBeacon);
        when(store.getSpendIndexes(eq(f.creator().getHash()), eq(f.txHash()), eq(0L)))
                .thenReturn(List.of(new BlockStoreInterface.SpendIndexEntry(f.spender().getHash(), 7L,
                        parentBeacon.getHash())));

        ConflictCandidate candidate = ConflictCandidate.fromTransactionOutpoint(claimantWrap, f.op());
        assertEquals(7L, service.hasConflictDependencyChainlength(candidate, true, store),
                "the parent beacon must anchor a non-beacon claimant's spend-index read");
    }

    @Test
    void anUnreadableIndexDefersInsteadOfPermittingTheSpend() throws Exception {
        Fixture f = fixture("unreadable-index");
        ServiceBaseConfirmation service = service(spentBy(f), f.creator());

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.get(eq(f.spender().getHash()))).thenReturn(null);
        when(store.getSpendIndexes(any(), any(), anyLong())).thenThrow(new BlockStoreException("index unavailable"));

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
