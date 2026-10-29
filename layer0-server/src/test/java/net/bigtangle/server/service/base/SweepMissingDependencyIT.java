package net.bigtangle.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockEvaluation;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.TransactionInput;
import net.bigtangle.core.TransactionOutPoint;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.params.MainNetParams;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.core.BlockWrap;
import net.bigtangle.server.service.CacheBlockService;
import net.bigtangle.store.BlockStoreInterface;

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

    @BeforeEach
    public void setUp() throws Exception {
        networkParameters = MainNetParams.get();
        store = mock(BlockStoreInterface.class);
        serviceBase = new ServiceBaseConnect(null, networkParameters, mock(CacheBlockService.class),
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
}
