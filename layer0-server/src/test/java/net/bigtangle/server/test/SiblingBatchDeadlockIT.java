package net.bigtangle.server.test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtangle.core.Address;
import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.TransactionOutPoint;
import net.bigtangle.core.TransactionOutput;
import net.bigtangle.core.UTXO;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.core.BlockWrap;
import net.bigtangle.server.service.base.ServiceBaseConnect;
import net.bigtangle.wallet.FreeStandingTransactionOutput;
import net.bigtangle.wallet.Wallet;

/**
 * Regression guard for the sibling-batch-block deadlock handling in
 * {@code ServiceBaseConfirmation.addAllUnconfirmedBlocks}.
 *
 * <p>The shared kafka mempool lets 2+ nodes drain the SAME transactions into
 * SIBLING batch blocks (each with a different parent, all spending the same
 * inputs). A first fix referenced one of them from the deadlock-break path even
 * when the shared outpoint was already spent by a block on the CONFIRMED chain.
 * That beacon is invalid (the referenced block double-spends confirmed state),
 * so every proposal was rejected and the confirmed chain froze (the live wedge
 * documented in {@code addAllUnconfirmedBlocks}).
 *
 * <p>Scenario here: one batch block (the "winner twin") confirmed and spent the
 * shared genesis UTXO; two later siblings re-spend it. {@code hasSpentInputs}
 * must reject both, and the deadlock-break must NOT reference either of them —
 * {@code refs=0} is a valid beacon and lets the chain advance, while the
 * siblings are dropped once the winner's spend is confirmed.
 */
public class SiblingBatchDeadlockIT extends AbstractIntegrationTest {

	private static final Logger log = LoggerFactory.getLogger(SiblingBatchDeadlockIT.class);

	private byte[] genesisKeySeed() {
		byte[] mlDsaSeed = new byte[32];
		java.util.Arrays.fill(mlDsaSeed, (byte) 0x01);
		return mlDsaSeed;
	}

	/** The genesis coinbase UTXO (index 0) — a real row in the outputs table. */
	private UTXO genesisUtxo() {
		Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
		Transaction coinbaseTx = genesis.getTransactions().get(0);
		TransactionOutput genesisOut = coinbaseTx.getOutput(0);
		UTXO utxo = new UTXO();
		utxo.setHash(coinbaseTx.getHash());
		utxo.setIndex(0);
		utxo.setValue(genesisOut.getValue());
		utxo.setCoinbase(true);
		utxo.setScript(genesisOut.getScriptPubKey());
		PQKey genesisKey = PQKey.fromMLDSA(genesisKeySeed());
		utxo.setAddress(Address.fromHash160(networkParameters, genesisKey.getPubKeyHash()).toBase58());
		utxo.setBlockHash(genesis.getHash());
		utxo.setTokenid(NetworkParameters.BIGTANGLE_TOKENID_STRING);
		utxo.setConfirmed(true);
		utxo.setSpent(false);
		return utxo;
	}

	/** A signed bc spend of the genesis coinbase to a fresh recipient. */
	private Transaction buildSpendTx(UTXO genesisUtxo, String memo) throws Exception {
		FreeStandingTransactionOutput coin = new FreeStandingTransactionOutput(networkParameters, genesisUtxo);
		Wallet w = Wallet.fromKeys(networkParameters, PQKey.fromMLDSA(genesisKeySeed()));
		Transaction tx = new Transaction(networkParameters);
		tx.addInput(genesisUtxo.getBlockHash(), coin);
		PQKey recipient = PQKey.createNew();
		tx.addOutput(genesisUtxo.getValue(),
				Address.fromHash160(networkParameters, recipient.getPubKeyHash()));
		w.signTransaction(tx, null);
		return tx;
	}

	@Test
	public void testConfirmedChainConflictIsNeverReferenced() throws Exception {
		// The conflict cache is a static ThreadLocal shared across the Spring
		// context; a previous test's resolution must not leak a stale NoConflict
		// for this outpoint.
		net.bigtangle.server.service.base.ServiceBaseConfirmation.clearConflictCache();

		UTXO genesisUtxo = genesisUtxo();
		Transaction tx = buildSpendTx(genesisUtxo, "sibling-deadlock");
		TransactionOutPoint op = tx.getInputs().get(0).getOutpoint();

		// TWO SIBLING batch blocks, different parents, SAME transaction spend.
		Block base = tipsService.getValidatedBlockPair(store).getLeft().getBlock();
		Block siblingA = Block.createBlock(networkParameters, base, base);
		siblingA.addTransaction(tx);
		blockSaveService.saveBatchBlock(siblingA, store);
		Sha256Hash hashA = siblingA.getHash();

		Block siblingB = Block.createBlock(networkParameters, base, siblingA);
		siblingB.addTransaction(tx);
		blockSaveService.saveBatchBlock(siblingB, store);
		Sha256Hash hashB = siblingB.getHash();
		assertTrue(!hashA.equals(hashB), "siblings must hash differently");
		assertTrue(store.getBlockEvaluationsByhashs(hashA).getChainlength() < 0, "siblingA must be non-chain");
		assertTrue(store.getBlockEvaluationsByhashs(hashB).getChainlength() < 0, "siblingB must be non-chain");

		// The WINNER TWIN confirmed and spent the shared genesis UTXO (positive
		// chainlength). Both siblings now re-spend an already-spent outpoint, so
		// hasSpentInputs rejects them — the deadlock precondition.
		//
		// Suppress the reference sweep while creating the winner: otherwise that
		// sweep references one of the just-created siblings and confirms it,
		// leaving nothing for the test's own sweep to evaluate (the original
		// version of this test silently did that).
		String previousReferenceAll = System.getProperty("pos.referenceAllBlocks");
		System.setProperty("pos.referenceAllBlocks", "false");
		Block winner;
		try {
			winner = makeRewardBlock();
		} finally {
			if (previousReferenceAll == null) {
				System.clearProperty("pos.referenceAllBlocks");
			} else {
				System.setProperty("pos.referenceAllBlocks", previousReferenceAll);
			}
		}
		Sha256Hash winnerHash = winner != null ? winner.getHash() : base.getHash();
		// Any positive chainlength marks the spender as confirmed for
		// hasSpentInputs. A huge value here would push the reward cutoff above
		// the siblings and hide them from the sweep entirely (the original test
		// did that and silently scanned 0 candidates).
		store.updateBlockEvaluationChainlength(winnerHash, 1L);
		store.updateTransactionOutputSpent(op.getBlockHash(), op.getTxHash(), op.getIndex(), true, winnerHash);
		store.commitDatabaseBatchWrite();
		// The sweep reads the @Cacheable("utxos") cache, not the DB directly; a
		// stale cache hides the poison (exactly the wild bug). Evict so the sweep
		// sees the true spent state and must reject ALL siblings.
		cacheBlockService.evictAllTransactionOutputs();

		// Direct proof of the deadlock precondition: hasSpentInputs must reject a
		// sibling spending the shared outpoint, else the sweep would add the first
		// sibling and the deadlock-break path would never be exercised.
		net.bigtangle.server.service.base.ServiceBaseConfirmation.clearConflictCache();
		ServiceBaseConnect probe = new ServiceBaseConnect(serverConfiguration, networkParameters,
				cacheBlockService, jsonmapper);
		// Probe sibling B only: hasSpentInputs parks the block it rejects
		// (solid=-1), which also removes it from the sweep's candidate query.
		// Sibling A must stay visible so the sweep itself performs the
		// rejection under test.
		BlockWrap wrapB = store.getBlockWraps(List.of(hashB)).get(0);
		boolean spentB = probe.hasSpentInputs(Set.of(wrapB), true, store);
		log.info("hasSpentInputs(siblingB) after winner-spend = {} (must be true to reproduce the deadlock)", spentB);
		assertTrue(spentB, "the winner spend must make hasSpentInputs reject the sibling — deadlock precondition");

		// Run the reference sweep exactly like the beacon proposal does.
		ServiceBaseConnect serviceBase = new ServiceBaseConnect(serverConfiguration, networkParameters,
				cacheBlockService, jsonmapper);
		long cutoffheight = serviceBase.getRewardCutoffHeight(
				cacheBlockService.getMaxConfirmedReward(store).getBlockHash(), store);
		List<BlockType> ordertypes = new ArrayList<>();
		ordertypes.add(BlockType.BLOCKTYPE_INITIAL);
		ordertypes.add(BlockType.BLOCKTYPE_TRANSFER);
		ordertypes.add(BlockType.BLOCKTYPE_TOKEN_CREATION);
		ordertypes.add(BlockType.BLOCKTYPE_FILE);
		ordertypes.add(BlockType.BLOCKTYPE_USERDATA);
		ordertypes.add(BlockType.BLOCKTYPE_GOVERNANCE);
		ordertypes.add(BlockType.BLOCKTYPE_CROSSTANGLE);
		ordertypes.add(BlockType.BLOCKTYPE_STAKE);
		ordertypes.add(BlockType.BLOCKTYPE_SLASHING);
		ordertypes.add(BlockType.BLOCKTYPE_EXIT);
		ordertypes.add(BlockType.BLOCKTYPE_ORDER_OPEN);
		ordertypes.add(BlockType.BLOCKTYPE_ORDER_CANCEL);
		ordertypes.add(BlockType.BLOCKTYPE_CONTRACT_EVENT);
		ordertypes.add(BlockType.BLOCKTYPE_CONTRACTEVENT_CANCEL);
		ordertypes.add(BlockType.BLOCKTYPE_EVM_DEPLOY);
		ordertypes.add(BlockType.BLOCKTYPE_EVM_CALL);

		// The sweep must actually see the valid candidate. (Passing a
		// pre-populated reference set would make every candidate hit
		// skipExisting and the conflict gate would never be evaluated — the
		// original version of this test did exactly that.)
		List<Sha256Hash> sweepCandidates = store.hashesFromNonChainHeigth(cutoffheight);
		log.info("cutoff={} sweep candidates={} hasA={} hasB={} clA={} clB={}",
				cutoffheight, sweepCandidates.size(), sweepCandidates.contains(hashA), sweepCandidates.contains(hashB),
				store.getBlockEvaluationsByhashs(hashA).getChainlength(),
				store.getBlockEvaluationsByhashs(hashB).getChainlength());
		// Sibling B is attached to sibling A's branch, so the store marks it
		// solid=-1 (invalid orphan) and the sweep's query excludes it. Sibling A
		// is the valid candidate the guard must reject; that is enough to prove
		// the confirmed-chain conflict is never referenced.
		assertTrue(sweepCandidates.contains(hashA),
				"the valid sibling must be a non-chain candidate above the cutoff");
		Set<BlockWrap> references = new HashSet<>();
		serviceBase.addAllUnconfirmedBlocks(references, cutoffheight, ordertypes, true, store);

		boolean referencedA = references.stream().anyMatch(w -> w.getBlockHash().equals(hashA));
		boolean referencedB = references.stream().anyMatch(w -> w.getBlockHash().equals(hashB));
		log.info("sweep candidates={} refs={} referenced siblingA={} siblingB={}",
				sweepCandidates.size(), references.size(), referencedA, referencedB);
		assertFalse(referencedA,
				"a sibling that double-spends the CONFIRMED chain must never be referenced "
						+ "(the beacon would be rejected and freeze the chain)");
		assertFalse(referencedB,
				"a sibling that double-spends the CONFIRMED chain must never be referenced "
						+ "(the beacon would be rejected and freeze the chain)");
		assertTrue(references.isEmpty(),
				"refs=0 is the correct liveness-safe outcome when every candidate conflicts with confirmed state");
	}
}
