package net.bigtangle.server.service;

import java.util.HashSet;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import net.bigtangle.core.Block;
import net.bigtangle.core.Sha256Hash;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.exception.NoBlockException;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.config.ServerConfiguration;
import net.bigtangle.store.BlockStoreInterface;

@Service
public class CacheBlockPrototypeService {
	  private static final Logger log  =
	  LoggerFactory.getLogger(CacheBlockPrototypeService.class);

	@Autowired
	protected NetworkParameters networkParameters;
	@Autowired
	protected ServerConfiguration serverConfiguration;
	@Autowired
	protected GhostService ghostService;

	/**
	 * The next block template, anchored at the justified GHOST root. If that
	 * body is unavailable, use the highest solid block whose ancestry is fully
	 * present locally rather than creating another unconnectable successor.
	 */
	public Block getBlockPrototype(BlockStoreInterface store) throws BlockStoreException, NoBlockException {
		try {
			// A justified GHOST root can sit on ancestry this node never received
			// (a range of missing blocks). Attaching a successor to it makes signToken
			// fail checkReferencedBlockRequirements with MissingPredecessor,
			// and retrying cannot help. Anchor new blocks on the highest
			// justified checkpoint instead: it is solid, so its ancestry is
			// present locally, and the block joins the DAG as a branch tip.
			Block trunk = null;
			try {
				Sha256Hash root = ghostService.getDagRoot(store);
				trunk = root == null ? null : store.get(root);
			} catch (Exception e) {
				log.debug("getDagRoot unavailable for the block prototype", e);
			}
			// The justified checkpoint itself can be one of the blocks this node
			// never received. Fall back to the highest solid block that IS in the
			// local store; its ancestry is present, so a token block attached to
			// it passes checkReferencedBlockRequirements.
			if (trunk == null) {
				java.util.PriorityQueue<net.bigtangle.server.core.BlockWrap> solids =
						store.getSolidBlocksInIntervalDescending(0, Long.MAX_VALUE);
				if (solids != null) {
					for (net.bigtangle.server.core.BlockWrap wrap : solids) {
						Block candidate = wrap.getBlock();
						if (candidate != null && ancestryPresent(store, candidate)) {
							trunk = candidate;
							break;
						}
					}
				}
			}
			if (trunk == null) {
				throw new NoBlockException();
			}
			return Block.createBlock(networkParameters, trunk, trunk);
		} catch (NoBlockException e) {
			throw e;
		} catch (Exception e) {
			log.debug("getBlockPrototype failed", e);
			throw new NoBlockException();
		}
	}

	/** True when every ancestor needed to validate {@code block} is present locally. */
	private boolean ancestryPresent(BlockStoreInterface store, Block block) throws BlockStoreException {
		Set<Sha256Hash> visited = new HashSet<>();
		Block current = block;
		while (current != null) {
			if (!visited.add(current.getHash())) {
				return false;
			}
			Sha256Hash prev = current.getPrevBlockHash();
			if (prev == null || prev.equals(Sha256Hash.ZERO_HASH)) {
				return true;
			}
			Sha256Hash branchPrev = current.getPrevBranchBlockHash();
			if (branchPrev != null && !branchPrev.equals(Sha256Hash.ZERO_HASH) && store.get(branchPrev) == null) {
				return false;
			}
			current = store.get(prev);
			if (current == null) {
				return false;
			}
		}
		return false;
	}

}
