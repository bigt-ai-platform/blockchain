package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.HashSet;
import java.util.Set;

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
import net.bigtai.exception.VerificationException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.Script;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.store.BlockStoreInterface;

/**
 * C1 (2026-12-06 review): a declared reference conflict is judged on the
 * BEACON'S OWN reward ancestry, never on this node's spend state.
 */
class ConflictingReferenceBranchScopeTest {

    private final NetworkParameters params = TestParams.get();
    private final Sha256Hash sourceBlock = Sha256Hash.of("source".getBytes());
    private final Sha256Hash sourceTx = Sha256Hash.of("source-tx".getBytes());
    private final TransactionOutPoint outpoint = TransactionOutPoint.fromTransactionOutPoint4(params, 0,
            sourceBlock, sourceTx);

    @Test
    void aSpendOnAnotherBranchDoesNotInvalidateTheReference() throws Exception {
        Block referenced = referencingBlock("referenced", outpoint);
        Block spender = referencingBlock("other-branch-spender", outpoint);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block anchor = beacon("anchor", genesis.getHash(), 10L, Set.of(sourceBlock));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        stubSummary(store);
        stubBeaconSummary(store, anchor);
        UTXO spent = spentBy(spender);
        when(store.getBlockWrap(referenced.getHash())).thenReturn(wrap(referenced));
        when(store.getTransactionOutput(eq(sourceBlock), eq(sourceTx), eq(0L))).thenReturn(spent);
        when(store.get(spender.getHash())).thenReturn(spender);
        when(store.get(sourceBlock)).thenReturn(sourceBlock());
        when(store.getBlockWrap(sourceBlock)).thenReturn(wrap(sourceBlock()));
        when(store.get(anchor.getHash())).thenReturn(anchor);
        when(store.get(genesis.getHash())).thenReturn(genesis);
        when(store.get(sourceBlock)).thenReturn(sourceBlock());
        when(store.getBlockWrap(sourceBlock)).thenReturn(wrap(sourceBlock()));
        // N1: the durable index names the sibling branch (the spender itself is
        // its confirming beacon), so the spend is visible but NOT on this anchor.
        when(store.getSpendIndexes(eq(sourceBlock), eq(sourceTx), eq(0L)))
                .thenReturn(java.util.List.of(new BlockStoreInterface.SpendIndexEntry(
                        spender.getHash(), 10L, spender.getHash())));

        assertTrue(SettlementReferences.validateDeclared(Set.of(referenced.getHash()),
                anchor.getHash(), null, store),
                "a spend confirmed only on a competing branch is not a conflict here");
    }

    @Test
    void aSpendConfirmedOnTheBeaconsOwnAncestryInvalidatesTheReference() throws Exception {
        Block referenced = referencingBlock("referenced", outpoint);
        Block spender = referencingBlock("same-branch-spender", outpoint);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block anchor = beacon("anchor", genesis.getHash(), 10L, Set.of(spender.getHash()));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        stubSummary(store);
        stubBeaconSummary(store, anchor);
        // The local spender row may name something else (a competing branch),
        // but the ancestry content still proves the spend.
        UTXO unspent = unspent();
        when(store.getBlockWrap(referenced.getHash())).thenReturn(wrap(referenced));
        when(store.getBlockWrap(spender.getHash())).thenReturn(wrap(spender));
        when(store.getTransactionOutput(eq(sourceBlock), eq(sourceTx), eq(0L))).thenReturn(unspent);
        when(store.get(anchor.getHash())).thenReturn(anchor);
        when(store.get(genesis.getHash())).thenReturn(genesis);
        when(store.get(sourceBlock)).thenReturn(sourceBlock());
        when(store.getBlockWrap(sourceBlock)).thenReturn(wrap(sourceBlock()));

        assertFalse(SettlementReferences.validateDeclared(Set.of(referenced.getHash()),
                anchor.getHash(), null, store),
                "the ancestry-confirmed spend is a chain fact on the beacon's branch");
    }

    @Test
    void aLocalSpenderVisibleOnAncestryIsInvalid() throws Exception {
        Block referenced = referencingBlock("referenced-local", outpoint);
        Block spender = referencingBlock("same-branch-local", outpoint);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block anchor = beacon("anchor-local", genesis.getHash(), 10L, Set.of(spender.getHash()));

        BlockStoreInterface store = mock(BlockStoreInterface.class);
        stubSummary(store);
        stubBeaconSummary(store, anchor);
        UTXO spent = spentBy(spender);
        when(store.getBlockWrap(referenced.getHash())).thenReturn(wrap(referenced));
        when(store.getBlockWrap(spender.getHash())).thenReturn(wrap(spender));
        when(store.getTransactionOutput(eq(sourceBlock), eq(sourceTx), eq(0L))).thenReturn(spent);
        when(store.get(anchor.getHash())).thenReturn(anchor);
        when(store.get(genesis.getHash())).thenReturn(genesis);
        when(store.get(sourceBlock)).thenReturn(sourceBlock());
        when(store.getBlockWrap(sourceBlock)).thenReturn(wrap(sourceBlock()));

        assertFalse(SettlementReferences.validateDeclared(Set.of(referenced.getHash()),
                anchor.getHash(), null, store));
    }

    @Test
    void twoReferencesSpendingTheSameOutputConflictInsideTheSet() throws Exception {
        Block first = referencingBlock("first", outpoint);
        Block second = referencingBlock("second", outpoint);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        stubSummary(store);
        when(store.getBlockWrap(first.getHash())).thenReturn(wrap(first));
        when(store.getBlockWrap(second.getHash())).thenReturn(wrap(second));

        assertFalse(SettlementReferences.validateDeclared(Set.of(first.getHash(), second.getHash()),
                Sha256Hash.of("anchor".getBytes()), null, store),
                "an intra-set conflict is visible from block content alone");
    }

    @Test
    void aBurnedOutputIsAConflictOnEveryBranch() throws Exception {
        Block referenced = referencingBlock("burned", outpoint);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block anchor = beacon("anchor-burn", genesis.getHash(), 10L, new HashSet<>());
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        stubSummary(store);
        UTXO burned = burned();
        when(store.getBlockWrap(referenced.getHash())).thenReturn(wrap(referenced));
        when(store.getTransactionOutput(eq(sourceBlock), eq(sourceTx), eq(0L))).thenReturn(burned);
        when(store.get(anchor.getHash())).thenReturn(anchor);
        when(store.get(genesis.getHash())).thenReturn(genesis);
        when(store.get(sourceBlock)).thenReturn(sourceBlock());
        when(store.getBlockWrap(sourceBlock)).thenReturn(wrap(sourceBlock()));
        net.bigtai.core.StakeBond bond = new net.bigtai.core.StakeBond(sourceBlock, sourceTx, 0,
                new byte[] { 1 }, java.math.BigInteger.TEN, 0);
        bond.setBurnedAt(1L);
        bond.setBurnedBy(anchor.getHash());
        when(store.getStakeBondByOutput(eq(sourceBlock), eq(sourceTx), eq(0L))).thenReturn(bond);

        assertFalse(SettlementReferences.validateDeclared(Set.of(referenced.getHash()),
                anchor.getHash(), null, store),
                "ZERO_HASH means burned and can never fund the reference");
    }

    @Test
    void missingOutputAndStoreFailureAreRetryable() throws Exception {
        Block referenced = referencingBlock("missing", outpoint);
        Block genesis = UtilGeneseBlock.createGenesis(params);
        Block anchor = beacon("anchor-missing", genesis.getHash(), 10L, new HashSet<>());
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        stubSummary(store);
        when(store.getBlockWrap(referenced.getHash())).thenReturn(wrap(referenced));
        when(store.getTransactionOutput(any(), any(), eq(0L))).thenReturn(null);
        when(store.get(anchor.getHash())).thenReturn(anchor);
        when(store.get(genesis.getHash())).thenReturn(genesis);
        when(store.get(sourceBlock)).thenReturn(sourceBlock());
        when(store.getBlockWrap(sourceBlock)).thenReturn(wrap(sourceBlock()));
        assertThrows(VerificationException.MissingDependencyException.class,
                () -> SettlementReferences.validateDeclared(Set.of(referenced.getHash()),
                        anchor.getHash(), null, store));

        BlockStoreInterface failing = mock(BlockStoreInterface.class);
        stubSummary(failing);
        when(failing.getBlockWrap(referenced.getHash())).thenReturn(wrap(referenced));
        when(failing.getTransactionOutput(any(), any(), eq(0L))).thenThrow(new BlockStoreException("down"));
        when(failing.get(anchor.getHash())).thenReturn(anchor);
        when(failing.get(genesis.getHash())).thenReturn(genesis);
        assertThrows(BlockStoreException.class,
                () -> SettlementReferences.validateDeclared(Set.of(referenced.getHash()),
                        anchor.getHash(), null, failing));
    }

    private static void stubSummary(BlockStoreInterface store) throws Exception {
        when(store.getPosState(eq(ReferenceVerdicts.OUTCOME_SERVICE), anyString()))
                .thenReturn(ReferenceVerdicts.frameSummary("B|1\n"));
    }

    private static void stubBeaconSummary(BlockStoreInterface store, Block beacon) throws Exception {
        RewardInfo ri = new RewardInfo().parseChecked(beacon.getTransactions().get(0).getData());
        StringBuilder sb = new StringBuilder("B|1\n");
        if (ri != null && ri.getBlocks() != null) {
            for (Sha256Hash ref : ri.getBlocks()) {
                sb.append("A|").append(ref).append('\n');
            }
        }
        when(store.getPosState(eq(ReferenceVerdicts.OUTCOME_SERVICE),
                eq("sum|" + net.bigtai.core.Utils.HEX.encode(beacon.getHash().getBytes()))))
                .thenReturn(ReferenceVerdicts.frameSummary(sb.toString()));
    }

    /** A non-beacon placeholder for a stored funding block. */
    private Block sourceBlock() {
        return Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
    }

    private Block referencingBlock(String seed, TransactionOutPoint spent) throws Exception {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.addInput(spent.getBlockHash(), spent.getTxHash(), spent.getIndex(), new Script(new byte[0]));
        block.addTransaction(tx);
        block.setTime(1_600_000_000L + seed.hashCode());
        return block;
    }

    private Block beacon(String seed, Sha256Hash prevReward, long chainlength, Set<Sha256Hash> blocks)
            throws Exception {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevReward == null ? Sha256Hash.ZERO_HASH : prevReward, blocks,
                chainlength).toByteArray());
        block.addTransaction(tx);
        block.setTime(1_600_000_000L + seed.hashCode());
        return block;
    }

    private BlockWrap wrap(Block block) {
        return new BlockWrap(block, BlockEvaluation.buildInitial(block), params);
    }

    private UTXO spentBy(Block spender) {
        UTXO utxo = mock(UTXO.class);
        when(utxo.getSpenderBlockHash()).thenReturn(spender.getHash());
        when(utxo.isSpent()).thenReturn(true);
        when(utxo.isConfirmed()).thenReturn(true); // R-4: the source block is a chain fact
        return utxo;
    }

    private UTXO burned() {
        UTXO utxo = mock(UTXO.class);
        when(utxo.getSpenderBlockHash()).thenReturn(Sha256Hash.ZERO_HASH);
        when(utxo.isSpent()).thenReturn(true);
        when(utxo.isConfirmed()).thenReturn(true);
        return utxo;
    }

    private UTXO unspent() {
        UTXO utxo = mock(UTXO.class);
        when(utxo.getSpenderBlockHash()).thenReturn(null);
        when(utxo.isSpent()).thenReturn(false);
        when(utxo.isConfirmed()).thenReturn(true);
        return utxo;
    }
}
