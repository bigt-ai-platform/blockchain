package net.bigtai.server.service.base.handler;

import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.server.service.base.ReferenceVerdicts;
import net.bigtai.server.service.base.ServiceBase;
import net.bigtai.store.BlockStoreInterface;

/**
 * Context handed to a {@link BlockTypeHandler}. It exposes everything the
 * extracted per-type methods need from the base service hierarchy, without
 * forcing handlers to extend it.
 *
 * <p>{@code base()} gives access to the shared helpers (reward/token/UTXO
 * utilities) that still live on {@link ServiceBase} and are {@code protected} -
 * handlers must live in the same package or go through the accessor methods
 * the base exposes. For Phase 0 the handlers are kept minimal, so most need
 * only the block, store and flags shown here.
 */
public final class SolidityContext {

	/**
	 * Explicit context lifecycle. {@link #CONNECT} is a branch-neutral connect
	 * pass: branch-scoped accessors are forbidden instead of silently returning
	 * null, so a handler cannot mistake "unavailable" for a real branch position.
	 */
	public enum Mode {
		VALIDATION, CONFIRMATION, CONNECT
	}

	private final Block block;
	private final BlockStoreInterface store;
	private final long height;
	private final boolean throwExceptions;
	private final boolean confirmation;
	private final long chainlength;
	private final Sha256Hash blockHash;
	private final ServiceBase base;
	private final Mode mode;
	private final java.util.Set<net.bigtai.core.Sha256Hash> rejectedReferences;
	private final Sha256Hash confirmingBeacon;
	private final Sha256Hash branchAnchor;
	private final ReferenceVerdicts.Result referenceVerdict;

	private SolidityContext(Builder b) {
		this.block = b.block;
		this.store = b.store;
		this.height = b.height;
		this.throwExceptions = b.throwExceptions;
		this.confirmation = b.confirmation;
		this.chainlength = b.chainlength;
		this.blockHash = b.blockHash;
		this.base = b.base;
		this.mode = b.mode;
		this.rejectedReferences = b.rejectedReferences;
		this.confirmingBeacon = b.confirmingBeacon;
		this.branchAnchor = b.branchAnchor;
		this.referenceVerdict = b.referenceVerdict;
	}

	public Block block() {
		return block;
	}

	public BlockStoreInterface store() {
		return store;
	}

	public long height() {
		return height;
	}

	public boolean throwExceptions() {
		return throwExceptions;
	}

	public boolean confirmation() {
		return confirmation;
	}

	/** Explicit lifecycle mode of this context. */
	public Mode mode() {
		return mode;
	}

	public boolean isConnectContext() {
		return mode == Mode.CONNECT;
	}

	private void requireBranchContext(String accessor) {
		if (mode == Mode.CONNECT) {
			throw new IllegalStateException(
					accessor + " is not a branch-neutral connect fact; connect handlers cannot read it");
		}
	}

	/**
	 * Chain position visible to this context. In {@link Mode#CONNECT} this is
	 * not a branch-verified fact at all: reading it fails closed so a connect
	 * handler cannot mistake the node-local evaluation row for chain state.
	 */
	public long chainlength() {
		if (mode == Mode.CONNECT) {
			throw new IllegalStateException(
					"chainlength is not a branch-neutral connect fact; connect handlers cannot read it");
		}
		return chainlength;
	}

	public Sha256Hash blockHash() {
		return blockHash;
	}

	public ServiceBase base() {
		return base;
	}

	/**
	 * References already vetoed in this same beacon, or null when the caller
	 * is not running the shared reference-verdict pass (legacy direct handler
	 * callers may still use the old store predicate).
	 */
	public java.util.Set<net.bigtai.core.Sha256Hash> rejectedReferences() {
		requireBranchContext("rejectedReferences");
		return rejectedReferences;
	}

	/** The beacon confirming this block, carried explicitly through the call. */
	public Sha256Hash confirmingBeacon() {
		requireBranchContext("confirmingBeacon");
		return confirmingBeacon;
	}

	/** The branch position against which branch-scoped decisions are judged. */
	public Sha256Hash branchAnchor() {
		if (mode == Mode.CONNECT) {
			if (branchAnchor == null) {
				throw new IllegalStateException(
						"branchAnchor is unavailable for this connect context");
			}
			return branchAnchor;
		}
		requireBranchContext("branchAnchor");
		return branchAnchor;
	}

	/**
	 * The branch snapshot supplied to a connect pass, or null when the caller
	 * has none. A connect handler that depends on branch token truth must pass
	 * this to derivation; a missing snapshot fails closed there instead of
	 * reading node-local confirmation flags.
	 */
	public Sha256Hash connectBranchAnchor() {
		if (mode != Mode.CONNECT) {
			throw new IllegalStateException("connectBranchAnchor is only valid in CONNECT mode");
		}
		return branchAnchor;
	}

	/** The one reference verdict for the confirming beacon, or null outside that pass. */
	public ReferenceVerdicts.Result referenceVerdict() {
		requireBranchContext("referenceVerdict");
		return referenceVerdict;
	}

	public static Builder builder() {
		return new Builder();
	}

	public static final class Builder {
		private Block block;
		private BlockStoreInterface store;
		private long height;
		private boolean throwExceptions;
		private boolean confirmation = true;
		private long chainlength;
		private Sha256Hash blockHash;
		private ServiceBase base;
		private java.util.Set<net.bigtai.core.Sha256Hash> rejectedReferences;
		private Sha256Hash confirmingBeacon;
		private Sha256Hash branchAnchor;
		private ReferenceVerdicts.Result referenceVerdict;
		private Mode mode = Mode.VALIDATION;

		public Builder block(Block v) { this.block = v; return this; }
		public Builder store(BlockStoreInterface v) { this.store = v; return this; }
		public Builder height(long v) { this.height = v; return this; }
		public Builder throwExceptions(boolean v) { this.throwExceptions = v; return this; }
		public Builder confirmation(boolean v) { this.confirmation = v; return this; }
		public Builder chainlength(long v) { this.chainlength = v; return this; }
		public Builder blockHash(Sha256Hash v) { this.blockHash = v; return this; }
		public Builder base(ServiceBase v) { this.base = v; return this; }
		public Builder rejectedReferences(java.util.Set<net.bigtai.core.Sha256Hash> v) {
			this.rejectedReferences = v == null ? null
					: java.util.Collections.unmodifiableSet(new java.util.HashSet<>(v));
			return this;
		}
		public Builder confirmingBeacon(Sha256Hash v) { this.confirmingBeacon = v; return this; }
		public Builder branchAnchor(Sha256Hash v) { this.branchAnchor = v; return this; }
		public Builder referenceVerdict(ReferenceVerdicts.Result v) { this.referenceVerdict = v; return this; }
		public Builder mode(Mode v) { this.mode = v == null ? Mode.VALIDATION : v; return this; }

		public SolidityContext build() {
			return new SolidityContext(this);
		}
	}

	/** Build the connect context for a block on the branch ending at {@code branchAnchor}. */
	public static SolidityContext connectContext(Block block, BlockStoreInterface store, ServiceBase base,
			Sha256Hash branchAnchor) {
		return builder().mode(Mode.CONNECT).confirmation(false).block(block).store(store).base(base)
				.height(block == null ? 0L : block.getHeight())
				.blockHash(block == null ? null : block.getHash())
				.chainlength(-1L).branchAnchor(branchAnchor).throwExceptions(false).build();
	}
}
