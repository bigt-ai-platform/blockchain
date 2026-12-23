package net.bigtai.server.service.base.handler;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.BlockType;
import net.bigtai.params.NetworkParameters;

/**
 * Process-wide table of handler factories registered by layer modules.
 *
 * <p>The old implementation was an append-only list: every Spring context
 * appended another copy, the last registration for a {@link BlockType} won,
 * and a JVM hosting more than one layer (unit/integration tests, future
 * multi-chain runtimes) selected handlers from the wrong layer. This table is
 * keyed by the registering parameter instance (identity), the chain scope and
 * the handler class, so:
 *
 * <ul>
 *   <li>registering the same handler class twice for the same scope and type
 *       is idempotent;</li>
 *   <li>a service built with the same {@link NetworkParameters} instance (the
 *       Spring bean of its layer) selects that layer's handler even when
 *       another layer has registered a conflicting handler for the same
 *       {@link BlockType};</li>
 *   <li>services constructed with an equal but different parameters instance
 *       fall back to the chain id, and then to unscoped (test/legacy)
 *       registrations.</li>
 * </ul>
 *
 * <p>Selection is deterministic when two different handler classes tie at the
 * same precedence (class name order) rather than depending on registration
 * order, and any tie is logged.
 */
public final class BlockTypeHandlerRegistrations {

	private static final Logger log = LoggerFactory.getLogger(BlockTypeHandlerRegistrations.class);

	private static final Object LOCK = new Object();
	private static final Map<RegistrationKey, GlobalRegistration> REGISTRATIONS = new HashMap<>();

	private BlockTypeHandlerRegistrations() {
	}

	private record RegistrationKey(NetworkParameters params, BlockType type, Class<?> handlerClass) {
		@Override
		public boolean equals(Object other) {
			return other instanceof RegistrationKey o && params == o.params && type == o.type
					&& handlerClass.equals(o.handlerClass);
		}

		@Override
		public int hashCode() {
			return (System.identityHashCode(params) * 31 + type.ordinal()) * 31 + handlerClass.hashCode();
		}
	}

	private static final class GlobalRegistration {
		final NetworkParameters params;
		final String chainScope;
		final BlockType type;
		final Class<?> handlerClass;
		final Supplier<BlockTypeHandler> supplier;

		GlobalRegistration(NetworkParameters params, String chainScope, BlockType type,
				Class<?> handlerClass, Supplier<BlockTypeHandler> supplier) {
			this.params = params;
			this.chainScope = chainScope;
			this.type = type;
			this.handlerClass = handlerClass;
			this.supplier = supplier;
		}
	}

	/** Chain scope used to match registrations to services. */
	public static String scopeOf(NetworkParameters params) {
		if (params == null) {
			return null;
		}
		String chainId = params.getChainId();
		return chainId != null && !chainId.isBlank() ? chainId : params.getClass().getName();
	}

	/** Register a factory unscoped (applies to every chain when nothing more specific exists). */
	public static void register(BlockType type, Supplier<BlockTypeHandler> supplier) {
		register(null, type, supplier);
	}

	/**
	 * Register a factory for the layer that owns {@code scopeParams}. Passing a
	 * non-null {@link NetworkParameters} binds the registration to that exact
	 * layer/context and its chain id.
	 */
	public static void register(NetworkParameters scopeParams, BlockType type,
			Supplier<BlockTypeHandler> supplier) {
		if (type == null || supplier == null) {
			throw new IllegalArgumentException("handler type and supplier are required");
		}
		BlockTypeHandler probe = supplier.get();
		if (probe == null) {
			throw new IllegalArgumentException("handler supplier returned null for " + type);
		}
		String chainScope = scopeParams == null ? null : scopeOf(scopeParams);
		RegistrationKey key = new RegistrationKey(scopeParams, type, probe.getClass());
		synchronized (LOCK) {
			REGISTRATIONS.put(key, new GlobalRegistration(scopeParams, chainScope, type, probe.getClass(),
					supplier));
		}
	}

	/** Populate a fresh per-service registry from the registrations matching {@code params}. */
	public static void populate(BlockTypeHandlerRegistry registry, NetworkParameters params) {
		if (registry == null) {
			return;
		}
		List<GlobalRegistration> snapshot;
		synchronized (LOCK) {
			snapshot = new ArrayList<>(REGISTRATIONS.values());
		}
		String scope = scopeOf(params);
		Map<BlockType, GlobalRegistration> chosen = new EnumMap<>(BlockType.class);
		for (GlobalRegistration registration : snapshot) {
			int rank = rank(registration, params, scope);
			if (rank <= 0) {
				continue;
			}
			GlobalRegistration current = chosen.get(registration.type);
			if (current == null) {
				chosen.put(registration.type, registration);
				continue;
			}
			int currentRank = rank(current, params, scope);
			if (rank > currentRank) {
				chosen.put(registration.type, registration);
			} else if (rank == currentRank
					&& registration.handlerClass.getName().compareTo(current.handlerClass.getName()) < 0) {
				log.warn("multiple {} handlers at the same scope ({}) for {}: choosing {} over {}",
						registration.type, scope, registration.type,
						registration.handlerClass.getName(), current.handlerClass.getName());
				chosen.put(registration.type, registration);
			}
		}
		for (Map.Entry<BlockType, GlobalRegistration> entry : chosen.entrySet()) {
			handlerRegistryRegister(registry, entry.getKey(), entry.getValue().supplier);
		}
	}

	private static void handlerRegistryRegister(BlockTypeHandlerRegistry registry, BlockType type,
			Supplier<BlockTypeHandler> supplier) {
		BlockTypeHandler handler = supplier.get();
		if (handler != null) {
			registry.register(type, handler);
		}
	}

	private static int rank(GlobalRegistration registration, NetworkParameters params, String scope) {
		if (registration.params != null && params != null && registration.params == params) {
			return 3;
		}
		if (registration.chainScope != null && scope != null && registration.chainScope.equals(scope)) {
			return 2;
		}
		if (registration.params == null && registration.chainScope == null) {
			return 1;
		}
		return 0;
	}

	/** Test-only reset so a test can install a fresh registration set. */
	public static void clearForTests() {
		synchronized (LOCK) {
			REGISTRATIONS.clear();
		}
	}
}
