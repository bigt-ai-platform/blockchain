package net.bigtai.server.service.base;

import net.bigtai.core.Block;

/**
 * Activation gate for the L0 consensus/payment fixes from
 * {@code plan/l0-mempool-payment-consensus-review.md}.
 *
 * <p>Every fix behind this gate changes which blocks L0 accepts, so per
 * {@code AGENTS.md} it may not take effect on a running node until an operator
 * sets an activation height. The default is {@link #NEVER_ACTIVATE}: the
 * legacy behaviour is preserved byte for byte, and nothing changes on L0
 * deployment until {@code -Dl0.consensusFix.activationHeight=H} (or the env var
 * {@value #ENV}) is set with a height the whole mesh agrees on.
 *
 * <p>Height semantics follow the PQ suite precedent
 * ({@code NetworkParameters.getPqSuiteActivationHeight}): the fix applies to
 * blocks at or above the configured height; {@code -1} (or unset, or
 * unparseable) means never.
 */
public final class L0ConsensusFixGate {

	/** System property naming the first block height at which the fixes apply. */
	public static final String PROPERTY = "l0.consensusFix.activationHeight";

	/** Environment variable equivalent of {@link #PROPERTY}. */
	public static final String ENV = "L0_CONSENSUS_FIX_ACTIVATION_HEIGHT";

	/** Never activate (the default): legacy behaviour, no consensus change. */
	public static final long NEVER_ACTIVATE = -1L;

	private L0ConsensusFixGate() {
	}

	/** The configured activation height, or {@link #NEVER_ACTIVATE}. */
	public static long activationHeight() {
		String raw = System.getProperty(PROPERTY);
		if (raw == null || raw.trim().isEmpty()) {
			raw = System.getenv(ENV);
		}
		if (raw == null || raw.trim().isEmpty()) {
			return NEVER_ACTIVATE;
		}
		try {
			long height = Long.parseLong(raw.trim());
			return height < 0 ? NEVER_ACTIVATE : height;
		} catch (NumberFormatException e) {
			return NEVER_ACTIVATE;
		}
	}

	/** True when the fixes apply to blocks at {@code height}. */
	public static boolean active(long height) {
		long activation = activationHeight();
		return activation != NEVER_ACTIVATE && height >= activation;
	}

	/** True when the fixes apply to {@code block}. */
	public static boolean active(Block block) {
		return block != null && active(block.getHeight());
	}
}
