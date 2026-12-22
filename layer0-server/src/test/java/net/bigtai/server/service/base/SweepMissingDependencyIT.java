package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.core.TransactionInput;
import net.bigtai.core.TransactionOutPoint;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.MainNetParams;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.CacheBlockService;
import net.bigtai.store.BlockStoreInterface;

/**
 * Regression for the 2026-10-28 ORDER halt: a block spending an output of a
 * block no node holds was swept into every beacon, and every beacon then failed
 * checkReferencedBlockRequirements (MissingPredecessor) — chain stuck.
 */
public class SweepMissingDependencyIT {

    private NetworkParameters networkParameters;
    private ServiceBaseConnect serviceBase;
    private BlockStoreInterface store;
    private Block base;
    private CacheBlockService cacheBlockService;

    @BeforeEach
    public void setUp() throws Exception {
        networkParameters = MainNetParams.get();
        store = mock(BlockStoreInterface.class);
        cacheBlockService = mock(CacheBlockService.class);
        serviceBase = new ServiceBaseConnect(null, networkParameters, cacheBlockService,
                new ObjectMapper());
        base = UtilGeneseBlock.createGenesis(networkParameters);
        when(store.getBlockEvaluationsByhashs(base.getHash())).thenReturn(BlockEvaluation.buildInitial(base));
    }

    @Test
    public void testBlockWithAbsentInputSourceIsNotReferable() throws Exception {
        Sha256Hash absent = Sha256Hash.of(new byte[] { 0x42, 0x10, 0x28 });

        Block block = Block.createBlock(networkParameters, base, base);
        Transaction tx = new Transaction(networkParameters);
        tx.addInput(TransactionInput.fromOutpoint4(networkParameters, tx, new byte[0],
                TransactionOutPoint.fromTransactionOutPoint4(networkParameters, 0, absent, absent)));
        block.addTransaction(tx);

        for (long solid : new long[] { 0, 2 }) {
            BlockEvaluation evaluation = BlockEvaluation.buildInitial(block);
            evaluation.setSolid(solid);
            assertTrue(serviceBase.hasMissingDependency(new BlockWrap(block, evaluation, networkParameters), store),
                    "an absent input source must make the candidate unreferable even when solid=" + solid);
        }

        Block clean = Block.createBlock(networkParameters, base, base);
        for (long solid : new long[] { 0, 2 }) {
            BlockEvaluation evaluation = BlockEvaluation.buildInitial(clean);
            evaluation.setSolid(solid);
            assertFalse(serviceBase.hasMissingDependency(new BlockWrap(clean, evaluation, networkParameters), store),
                    "a candidate whose parents exist and has no foreign inputs stays referable");
        }
    }

    @Test
    public void testChildOfAbsentParentIsNotReferable() throws Exception {
        Block absentParent = Block.createBlock(networkParameters, base, base);
        Block child = Block.createBlock(networkParameters, absentParent, absentParent);

        for (long solid : new long[] { 0, 2 }) {
            BlockEvaluation evaluation = BlockEvaluation.buildInitial(child);
            evaluation.setSolid(solid);
            assertTrue(serviceBase.hasMissingDependency(new BlockWrap(child, evaluation, networkParameters), store),
                    "a block whose parent is absent must not be referable even when solid=" + solid);
        }
    }

    @Test
    public void testLocalTxValidatedCacheCannotHideAbsentInputSource() throws Exception {
        Sha256Hash absent = Sha256Hash.of(new byte[] { 0x42, 0x10, 0x29 });
        Block block = Block.createBlock(networkParameters, base, base);
        Transaction tx = new Transaction(networkParameters);
        tx.addInput(TransactionInput.fromOutpoint4(networkParameters, tx, new byte[0],
                TransactionOutPoint.fromTransactionOutPoint4(networkParameters, 0, absent, absent)));
        block.addTransaction(tx);
        BlockEvaluation evaluation = BlockEvaluation.buildInitial(block);
        evaluation.setSolid(2);
        when(cacheBlockService.isTxValidated(block)).thenReturn(true);

        assertTrue(serviceBase.hasMissingDependency(new BlockWrap(block, evaluation, networkParameters), store),
                "a node-local tx-validated cache must not hide a missing required source block");
    }
}
