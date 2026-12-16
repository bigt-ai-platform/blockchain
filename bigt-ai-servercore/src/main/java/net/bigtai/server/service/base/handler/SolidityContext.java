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

	private final Block block;
	private final BlockStoreInterface store;
	private final long height;
	private final boolean throwExceptions;
	private final boolean confirmation;
	private final long chainlength;
	private final Sha256Hash blockHash;
	private final ServiceBase base;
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

	public long chainlength() {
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
		return rejectedReferences;
	}

	/** The beacon confirming this block, carried explicitly through the call. */
	public Sha256Hash confirmingBeacon() {
		return confirmingBeacon;
	}

	/** The branch position against which branch-scoped decisions are judged. */
	public Sha256Hash branchAnchor() {
		return branchAnchor;
	}

	/** The one reference verdict for the confirming beacon, or null outside that pass. */
	public ReferenceVerdicts.Result referenceVerdict() {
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

		public SolidityContext build() {
			return new SolidityContext(this);
		}
	}
}
