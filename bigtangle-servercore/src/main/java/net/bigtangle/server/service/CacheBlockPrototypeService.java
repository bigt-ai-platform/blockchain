package net.bigtangle.server.service;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockEvaluation;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.core.TXReward;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.exception.NoBlockException;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.config.ServerConfiguration;
import net.bigtangle.server.core.BlockWrap;
import net.bigtangle.store.BlockStoreInterface;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.PriorityQueue;

@Service
public class CacheBlockPrototypeService {
	private static final Logger log = LoggerFactory.getLogger(CacheBlockPrototypeService.class);

	@Autowired
	protected NetworkParameters networkParameters;
	@Autowired
	protected ServerConfiguration serverConfiguration;
	@Autowired
	protected GhostService ghostService;

	/**
	 * The next block template: a block approving the two current GHOST tips.
	 * A tip this node cannot build on (body or a parent missing locally) is
	 * replaced by the other tip, then by the latest confirmed beacon or a solid
	 * block above it — never by an older anchor, which would put the new block
	 * below the beacons' reward cutoff and keep it from ever confirming.
	 */
	public Block getBlockPrototype(BlockStoreInterface store) throws BlockStoreException, NoBlockException {
		try {
			Block trunk = null;
			Block branch = null;
			try {
				List<Sha256Hash> tips = ghostService.getTwoTips(store);
				if (tips != null && !tips.isEmpty()) {
					trunk = usable(tips.get(0), store);
					branch = tips.size() > 1 ? usable(tips.get(1), store) : trunk;
				}
			} catch (Exception e) {
				log.debug("GHOST tips unavailable for the block prototype", e);
			}
			if (trunk == null) {
				trunk = branch;
			}
			if (trunk == null) {
				trunk = recentUsableBlock(store);
			}
			if (trunk == null) {
				throw new NoBlockException();
			}
			return Block.createBlock(networkParameters, trunk, branch == null ? trunk : branch);
		} catch (NoBlockException e) {
			throw e;
		} catch (Exception e) {
			log.debug("getBlockPrototype failed", e);
			throw new NoBlockException();
		}
	}

	/**
	 * The latest confirmed beacon, else the highest usable solid block at or above
	 * its height.
	 */
	private Block recentUsableBlock(BlockStoreInterface store) throws BlockStoreException {
		TXReward head = store.getMaxConfirmedReward();
		if (head == null) {
			return null;
		}
		Block block = usable(head.getBlockHash(), store);
		if (block != null) {
			return block;
		}
		BlockEvaluation headEval = store.getBlockEvaluationsByhashs(head.getBlockHash());
		if (headEval == null) {
			return null;
		}
		PriorityQueue<BlockWrap> solids = store.getSolidBlocksInIntervalDescending(headEval.getHeight(),
				Long.MAX_VALUE);
		if (solids == null) {
			return null;
		}
		while (!solids.isEmpty()) {
			Block candidate = usable(solids.poll().getBlock().getHash(), store);
			if (candidate != null) {
				return candidate;
			}
		}
		return null;
	}

	/**
	 * The block when it is stored, not missing a predecessor, and both its parents
	 * are present locally.
	 */
	private Block usable(Sha256Hash hash, BlockStoreInterface store) throws BlockStoreException {
		if (hash == null) {
			return null;
		}
		BlockEvaluation evaluation = store.getBlockEvaluationsByhashs(hash);
		if (evaluation == null || evaluation.getSolid() < 1) {
			return null;
		}
		Block block = store.get(hash);
		if (block == null || !present(block.getPrevBlockHash(), store)
				|| !present(block.getPrevBranchBlockHash(), store)) {
			return null;
		}
		return block;
	}

	private boolean present(Sha256Hash parent, BlockStoreInterface store) throws BlockStoreException {
		return parent == null || parent.equals(Sha256Hash.ZERO_HASH)
				|| store.getBlockEvaluationsByhashs(parent) != null;
	}

}
