package net.bigtangle.server.service.base;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockEvaluation;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.TransactionInput;
import net.bigtangle.core.TransactionOutPoint;
import net.bigtangle.server.core.BlockWrap;
import net.bigtangle.server.test.AbstractIntegrationTest;

/**
 * Regression for the 2026-10-28 ORDER halt: an unsolid block spending an output
 * of a block no node holds was swept into every beacon, and every beacon then
 * failed checkReferencedBlockRequirements (MissingPredecessor) — chain stuck.
 */
public class SweepMissingDependencyIT extends AbstractIntegrationTest {

	@Test
	public void testUnsolidBlockWithAbsentInputSourceIsNotReferable() throws Exception {
		ServiceBaseConnect serviceBase = new ServiceBaseConnect(serverConfiguration, networkParameters,
				cacheBlockService, jsonmapper);
		Block base = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
		Sha256Hash absent = Sha256Hash.of(new byte[] { 0x42, 0x10, 0x28 });

		Block block = Block.createBlock(networkParameters, base, base);
		Transaction tx = new Transaction(networkParameters);
		tx.addInput(TransactionInput.fromOutpoint4(networkParameters, tx, new byte[0],
				TransactionOutPoint.fromTransactionOutPoint4(networkParameters, 0, absent, absent)));
		block.addTransaction(tx);

		BlockEvaluation unsolid = BlockEvaluation.buildInitial(block);
		unsolid.setSolid(0);
		assertTrue(serviceBase.hasMissingDependency(new BlockWrap(block, unsolid, networkParameters), store),
				"an input sourced from an absent block must make the candidate unreferable");

		BlockEvaluation solid = BlockEvaluation.buildInitial(block);
		solid.setSolid(2);
		assertFalse(serviceBase.hasMissingDependency(new BlockWrap(block, solid, networkParameters), store),
				"solid=2 already passed checkSolidity");

		Block clean = Block.createBlock(networkParameters, base, base);
		BlockEvaluation cleanEval = BlockEvaluation.buildInitial(clean);
		cleanEval.setSolid(0);
		assertFalse(serviceBase.hasMissingDependency(new BlockWrap(clean, cleanEval, networkParameters), store),
				"a candidate whose parents exist and has no foreign inputs stays referable");
	}
}
