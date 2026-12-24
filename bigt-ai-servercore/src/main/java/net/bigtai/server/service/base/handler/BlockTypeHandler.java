package net.bigtai.server.service.base.handler;

import java.util.List;

import net.bigtai.core.Block;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.data.SolidityState;
import net.bigtai.store.BlockStoreInterface;

/**
 * Strategy for the per-{@link net.bigtai.core.BlockType} validation and
 * confirmation logic that used to live inside the three big
 * {@code switch (BlockType)} statements of {@code ServiceBaseCheck} /
 * {@code ServiceBaseConfirmation}.
 *
 * <p>This is the seam that lets Layer 0 and Layer 1 live in separate modules:
 * the base servercore class keeps only the generic transactional solidity and
 * the dispatch switch; each layer module ships concrete handlers
 * ({@code TokenCreationHandler}, {@code OrderOpenHandler}, ...) and registers
 * them for the {@code BlockType}s it supports. See {@code LAYERING-PLAN.md}.
 *
 * <p>Every method receives a {@link SolidityContext} so a handler never needs
 * to extend the base class or touch its private state directly.
 */
public interface BlockTypeHandler {

	/**
	 * Deep solidity check including DAG dependencies (mirrors
	 * {@code ServiceBaseCheck.checkFullTypeSpecificSolidity}). Return
	 * {@link SolidityState#getSuccessState()} if there is nothing type-specific
	 * to check for this handler.
	 */
	default SolidityState checkFull(SolidityContext ctx) throws BlockStoreException {
		return SolidityState.getSuccessState();
	}

	/**
	 * Cheap self-contained check (mirrors
	 * {@code ServiceBaseCheck.checkFormalTypeSpecificSolidity}).
	 */
	default SolidityState checkFormal(SolidityContext ctx) throws BlockStoreException {
		return SolidityState.getSuccessState();
	}

	/**
	 * Pre-confirm veto: called for a block about to be CONFIRMED, BEFORE any of
	 * its outputs are marked confirmed. A handler returns false to reject the
	 * block at confirmation (it is marked invalid and excluded from future
	 * confirmation passes). This is the hook for consensus-level, chain-derived
	 * guards that must NOT run in {@link #checkFull} (where a node's local view
	 * can legitimately lag the confirmed chain).
	 */
	default boolean checkPreConfirm(SolidityContext ctx) throws BlockStoreException {
		return true;
	}

	/**
	 * Deterministic conflict key for reference evaluation. References with the
	 * same non-null key are mutually exclusive inside one beacon and against
	 * the confirming beacon's reward ancestry: the first accepted reference
	 * wins and later copies are vetoed deterministically (never from a local
	 * table). Default null means the block type has no such conflict domain.
	 */
	default String referenceConflictKey(Block block) {
		return null;
	}

	/**
	 * All deterministic conflict keys for a reference. A block may carry more
	 * than one uniqueness identity (for example a domain token's token identity
	 * and its domain name identity); every key is checked for an intra-beacon
	 * conflict. The first key, when present, is the persisted branch conflict
	 * key returned by {@link #referenceConflictKey(Block)}.
	 */
	default List<String> referenceConflictKeys(Block block) {
		String key = referenceConflictKey(block);
		return key == null || key.isEmpty() ? List.of() : List.of(key);
	}

	/**
	 * Deterministic ordering key for pre-confirm effects inside one beacon.
	 * Handlers whose decision depends on another accepted reference (e.g. a
	 * security action sequence or an action-before-claim dependency) return a
	 * key whose lexicographic order is the dependency order. Empty means the
	 * default (height, hash) order.
	 */
	default String preConfirmOrderKey(Block block) {
		return "";
	}

	/**
	 * Confirmation hook (mirrors
	 * {@code ServiceBaseConfirmation.confirmBlockTransactionWithType}). Called
	 * on both confirm and unconfirm passes ({@code ctx.confirmation}).
	 */
	default void confirm(SolidityContext ctx) throws BlockStoreException {
		// no-op by default
	}

	/**
	 * Connect hook (mirrors
	 * {@code ServiceBaseConnect.connectTypeSpecificUTXOs}). Called when a block
	 * is connected to the store to insert type-specific state (tokens, orders,
	 * contract events, etc.).
	 */
	default void connect(SolidityContext ctx) throws BlockStoreException {
		// no-op by default
	}

	/**
	 * True when {@link #connect(SolidityContext)} writes consensus-visible
	 * state for this block type (tokens, orders, contract events, etc.). The
	 * connect pass fails closed when a handler declares this capability but
	 * does not actually implement {@code connect}, and reconnect repair re-runs
	 * connect for solid blocks of this type. Default false means the type has
	 * no repairable connect state.
	 */
	default boolean connectStateRequired() {
		return false;
	}

	/**
	 * True when re-delivering an already-solid block must re-run
	 * {@link #connect(SolidityContext)} to repair deterministic derived state
	 * (for example an order row whose decimals/price were written before the
	 * deterministic derivation). Defaults to the required-connect capability so
	 * every stateful handler opts into repair; types with no connect state stay
	 * cheap.
	 */
	default boolean repairConnectOnReconnect() {
		return connectStateRequired();
	}

	/**
	 * True when {@link #connect(SolidityContext)} derives state from branch
	 * token truth and needs the caller's branch anchor resolved when it was
	 * not supplied. Default false keeps connect from walking block ancestry
	 * for handlers that do not read it.
	 */
	default boolean connectUsesBranchAnchor() {
		return false;
	}
}
