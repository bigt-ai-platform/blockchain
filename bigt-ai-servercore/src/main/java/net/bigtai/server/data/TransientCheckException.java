package net.bigtai.server.data;

/**
 * C-5/R5/R8 (2026-12-04 review): a consensus input could not be derived from
 * chain data <b>right now</b> because of a store failure or an incomplete
 * chain read.
 *
 * <p>This is deliberately distinct from an {@code Invalid} verdict. A node that
 * is behind, or whose database briefly failed, has not proved that a block is
 * invalid; treating the two the same marks honest blocks permanently
 * {@code FailState} and forks the node off the mesh. Every caller that computes
 * a chain fact from store reads must throw this instead of returning a partial
 * set or an empty answer, and the outermost validation layer must translate it
 * into a <b>retryable</b> state ({@code MissingCalculation} /
 * {@code MissingDependency}), never into {@code Invalid}.
 *
 * <p>Unchecked on purpose: the predicates it passes through return primitive
 * booleans/maps, and a checked exception at every signature would push the
 * same handling into dozens of call sites without adding safety.
 */
public class TransientCheckException extends RuntimeException {

	private static final long serialVersionUID = 1L;

	public TransientCheckException(String message) {
		super(message);
	}

	public TransientCheckException(String message, Throwable cause) {
		super(message, cause);
	}
}
