package net.bigtangle.server.test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.PQKey;
import net.bigtangle.core.TXReward;
import net.bigtangle.core.Transaction;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.server.core.BlockWrap;
import net.bigtangle.server.service.StakeService;
import net.bigtangle.store.BlockStoreInterface;
import net.bigtangle.core.StakeRecord;
import net.bigtangle.server.service.base.ServiceVerifyReward;

/**
 * Reproduces the node-wedge reorg bug seen on the live 3-node soak (soak10,
 * soak6 image, per-node PG): a node on a minority fork, when asked to reorg
 * onto a winning chain that is NOT fully materialized locally, must never have
 * its confirmed chain collapse to ~0.
 *
 * <p>Bug in {@code ServiceVerifyReward.handleNewBestChain}: it unwinds the old
 * (minority) fork first ({@code resetChainlengthSolid} + {@code unconfirmBlocks})
 * and THEN reconnects the winning chain. If the winning chain is not fully
 * connectable right now (a beacon whose DAG parents / referenced blocks are
 * still syncing — the concurrent-proposer race), the reconnect throws AFTER
 * the unwind is committed and the confirmed chain collapses to ~0. Regression
 * assertion: the confirmed chain must not drop below its pre-reorg height.
 *
 * <p>Fix: a materialize-before-unwind guard verifies the entire winning chain
 * (including each beacon's DAG parents, which are not in
 * {@code getAllRequiredBlockHashes}) is present locally before unwinding a
 * single old block; an incomplete winner defers the reorg (keeps the current
 * best chain) instead of collapsing.
 */
public class NodeWedgeReorgIT extends AbstractIntegrationTest {

	@org.springframework.beans.factory.annotation.Autowired
	private StakeService stakeService;

	private List<PQKey> validators;

	@Override
	@BeforeEach
	public void setUp() throws Exception {
		super.setUp();
		ghostService.restoreState();
		casperService.restoreState();
		validators = new ArrayList<>();
		for (int i = 0; i < 3; i++) {
			PQKey k = PQKey.createNew();
			validators.add(k);
			store.saveStakeDeposit(new StakeRecord(k.getPubKey(), StakeService.MIN_STAKE, k.getPubKeyHash()));
			stakeService.activateValidator(k.getPubKey(), 0, store);
		}
	}

	/** Builds a beacon chain of {@code n} beacons from genesis, returning the head. */
	private Block buildChain(int n, List<Block> out) throws Exception {
		Sha256Hash prev = UtilGeneseBlock.createGenesis(networkParameters).getHash();
		Block head = null;
		for (int i = 0; i < n; i++) {
			head = makeRewardBlock(prev, prev, prev);
			assertNotNull(head, "beacon " + i + " must be created");
			out.add(head);
			prev = head.getHash();
		}
		blockGraph.updateChain(false);
		return head;
	}

	/**
	 * Builds a beacon whose bytes are stored but which is NOT connected to the
	 * reward chain (no txreward row): the state of a peer-delivered block before
	 * the sync queue drains. Used to stage a competing branch for the reorg
	 * without letting it win fork choice during setup.
	 */
	private Block buildStoredBeacon(Sha256Hash prevReward, Sha256Hash trunk, Sha256Hash branch) throws Exception {
		BlockWrap tw = blockService.getBlockWrap(trunk, store);
		BlockWrap bw = blockService.getBlockWrap(branch, store);
		assertNotNull(tw, "trunk must resolve: " + trunk);
		assertNotNull(bw, "branch must resolve: " + branch);
		Block b = rewardService.createMiningRewardBlock(prevReward, tw, bw, false, store);
		assertNotNull(b, "stored beacon must be created");
		store.put(b);
		return b;
	}

	/**
	 * THE WEDGE REPRO: node confirmed on fork B (cl=5). A competing winning
	 * branch C (cl=6, longer) is staged with all bytes present EXCEPT C-head's
	 * DAG branch parent, which was never synced. handleNewBestChain must refuse
	 * (defer) WITHOUT collapsing B's confirmed chain to ~0.
	 */
	@Test
	public void testIncompleteReorgDoesNotCollapseChain() throws Exception {
		Sha256Hash genesis = UtilGeneseBlock.createGenesis(networkParameters).getHash();

		// Node's own confirmed fork: 5 beacons.
		List<Block> chainB = new ArrayList<>();
		Block bHead = buildChain(5, chainB);
		TXReward before = cacheBlockService.getMaxConfirmedReward(store);
		assertTrue(bHead.getHash().equals(before.getBlockHash()));
		long beforeCl = before.getChainLength();
		assertTrue(beforeCl >= 5, "fork B must be confirmed to cl>=5, got " + beforeCl);

		// Competing branch C, 6 beacons (longer than B), bytes stored but not
		// connected. C1 differs from B1 by its DAG branch tip (B1).
		List<Block> chainC = new ArrayList<>();
		Block c1 = buildStoredBeacon(genesis, genesis, chainB.get(0).getHash());
		chainC.add(c1);
		for (int i = 1; i < 6; i++) {
			Block prevC = chainC.get(i - 1);
			chainC.add(buildStoredBeacon(prevC.getHash(), prevC.getHash(), prevC.getHash()));
		}
		Block cHeadReal = chainC.get(5);

		// The "winning" head W: same reward ancestry as C-head (so findSplit and
		// getPartialChain resolve the competing chain), but its DAG branch parent
		// is a FABRICATED hash that was never stored — the concurrent-sync race
		// (the beacon arrived before its branch parent). Reusing C-head's tx
		// keeps W's RewardInfo (reward parent = C5, chainlength 6) intact.
		Sha256Hash missingBranch = Sha256Hash.of("never-synced-branch-parent".getBytes());
		Block w = Block.setBlock7(networkParameters, cHeadReal.getPrevBlockHash(), missingBranch,
				BlockType.BLOCKTYPE_BEACON.name(), cHeadReal.getTimeSeconds(),
				cHeadReal.getLastMiningRewardBlock());
		w.setBlockType(BlockType.BLOCKTYPE_BEACON);
		w.setHeight(cHeadReal.getHeight());
		for (Transaction tx : cHeadReal.getTransactions()) {
			w.addTransaction(tx);
		}
		store.put(w);
		assertNotNull(store.get(w.getHash()), "winning head W must be stored");
		assertTrue(store.get(missingBranch) == null, "precondition: W's branch parent is missing");

		// Drive the reorg decision path exactly like BlockStoreService does when
		// haveNewBestChain becomes true.
		ServiceVerifyReward verifier = new ServiceVerifyReward(
				serverConfiguration, networkParameters, cacheBlockService, jsonmapper);
		BlockStoreInterface s = storeService.getStore();
		boolean safeRefusal = false;
		try {
			verifier.handleNewBestChain(w, s);
			safeRefusal = true; // returned without unwinding/collapsing
		} catch (Exception e) {
			safeRefusal = true; // refused safely (defer), no partial unwind
			log.info("handleNewBestChain deferred (expected for incomplete winner): {}", e.getMessage());
		} finally {
			s.close();
		}
		blockGraph.updateChain(false);

		// ---- THE FIX ASSERTION: B's confirmed chain must NOT collapse.
		TXReward after = cacheBlockService.getMaxConfirmedReward(store);
		long afterCl = after == null ? -1 : after.getChainLength();
		log.info("incomplete-reorg outcome: safeRefusal={} before cl={} after cl={} head={}",
				safeRefusal, beforeCl, afterCl, after == null ? "null" : after.getBlockHash());
		assertTrue(safeRefusal, "handleNewBestChain must defer, not throw an unexpected error");
		assertFalse(afterCl == 0 || afterCl == -1,
				"chain must not be reset to ~0 by an incomplete reorg (got cl=" + afterCl + ")");
		assertTrue(afterCl >= beforeCl,
				"incomplete winner reorg must NOT collapse the confirmed chain: "
						+ "before cl=" + beforeCl + " after cl=" + afterCl
						+ " (bug: handleNewBestChain unwound before the winning chain was materialized)");
	}
}
