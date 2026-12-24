package net.bigtai.server.service.base.handler;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.BlockType;
import net.bigtai.params.NetworkParameters;

/**
 * Process-wide table of handler factories registered by layer modules.
 *
 * <p>Registrations are owned by an explicit context/owner identity (or, for
 * the legacy overloads, by the {@link NetworkParameters} instance) and keyed by
 * {@code (owner, parameters, BlockType, handler class)}. Registering the same
 * class twice for the same scope and type is idempotent (the first instance is
 * kept), so repeated Spring contexts cannot overwrite an existing handler or
 * accumulate duplicates. Handlers that need stronger isolation should share a
 * context-owned {@link BlockTypeHandlerRegistry} instead of this table.
 *
 * <p>Selection is deterministic: registered entries are visited in
 * registration order; a more specific scope wins, and any remaining tie is
 * resolved by handler class name and logged. No iteration depends on
 * {@link java.util.HashMap} ordering.
 */
public final class BlockTypeHandlerRegistrations {

	private static final Logger log = LoggerFactory.getLogger(BlockTypeHandlerRegistrations.class);

	private static final Object LOCK = new Object();
	private static final Map<RegistrationKey, GlobalRegistration> REGISTRATIONS = new LinkedHashMap<>();
	private static final AtomicLong SEQUENCE = new AtomicLong();

	private BlockTypeHandlerRegistrations() {
	}

	private record RegistrationKey(Object owner, NetworkParameters params, BlockType type, Class<?> handlerClass) {
		@Override
		public boolean equals(Object other) {
			if (!(other instanceof RegistrationKey o)) {
				return false;
			}
			boolean ownerEqual = owner == null ? o.owner == null : owner == o.owner;
			boolean paramsEqual = params == null ? o.params == null : params == o.params;
			return ownerEqual && paramsEqual && type == o.type && handlerClass.equals(o.handlerClass);
		}

		@Override
		public int hashCode() {
			int ownerHash = owner == null ? 0 : System.identityHashCode(owner);
			int paramsHash = params == null ? 0 : System.identityHashCode(params);
			return ((ownerHash * 31 + paramsHash) * 31 + type.ordinal()) * 31 + handlerClass.hashCode();
		}
	}

	private static final class GlobalRegistration {
		final Object owner;
		final NetworkParameters params;
		final String chainScope;
		final BlockType type;
		final Class<?> handlerClass;
		final Supplier<BlockTypeHandler> supplier;
		final long sequence;

		GlobalRegistration(Object owner, NetworkParameters params, String chainScope, BlockType type,
				Class<?> handlerClass, Supplier<BlockTypeHandler> supplier, long sequence) {
			this.owner = owner;
			this.params = params;
			this.chainScope = chainScope;
			this.type = type;
			this.handlerClass = handlerClass;
			this.supplier = supplier;
			this.sequence = sequence;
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
		register(null, null, type, supplier);
	}

	/**
	 * Register a factory for the layer that owns {@code scopeParams}. Passing a
	 * non-null {@link NetworkParameters} binds the registration to that exact
	 * layer/context and its chain id.
	 */
	public static void register(NetworkParameters scopeParams, BlockType type,
			Supplier<BlockTypeHandler> supplier) {
		register(null, scopeParams, type, supplier);
	}

	/**
	 * Register a factory for an explicit context/owner. Two Spring contexts
	 * that share a chain id or even the same {@link NetworkParameters} bean have
	 * different owners and therefore never select each other's handlers.
	 */
	public static void register(Object owner, NetworkParameters scopeParams, BlockType type,
			Supplier<BlockTypeHandler> supplier) {
		if (type == null || supplier == null) {
			throw new IllegalArgumentException("handler type and supplier are required");
		}
		BlockTypeHandler probe = supplier.get();
		if (probe == null) {
			throw new IllegalArgumentException("handler supplier returned null for " + type);
		}
		String chainScope = scopeParams == null ? null : scopeOf(scopeParams);
		RegistrationKey key = new RegistrationKey(owner, scopeParams, type, probe.getClass());
		synchronized (LOCK) {
			if (REGISTRATIONS.containsKey(key)) {
				// Idempotent per (owner/scope, type, class): keep the first
				// instance deterministically instead of last-write-wins.
				return;
			}
			REGISTRATIONS.put(key, new GlobalRegistration(owner, scopeParams, chainScope, type,
					probe.getClass(), supplier, SEQUENCE.incrementAndGet()));
		}
	}

	/** Populate a fresh per-service registry from the registrations matching {@code params}. */
	public static void populate(BlockTypeHandlerRegistry registry, NetworkParameters params) {
		populate(registry, params, null);
	}

	/**
	 * Populate a registry with only unordered/global (owner-less) registrations.
	 * A helper service built without a context owner (for example
	 * {@code ReferenceVerdicts.validationBase}) must not capture handlers that
	 * belong to a specific Spring context.
	 */
	public static void populateUnscoped(BlockTypeHandlerRegistry registry, NetworkParameters params) {
		if (registry == null) {
			return;
		}
		List<GlobalRegistration> snapshot;
		synchronized (LOCK) {
			snapshot = new ArrayList<>(REGISTRATIONS.values());
		}
		snapshot.sort(Comparator.comparingLong(r -> r.sequence));
		String scope = scopeOf(params);
		Map<BlockType, GlobalRegistration> chosen = new EnumMap<>(BlockType.class);
		for (GlobalRegistration registration : snapshot) {
			if (registration.owner != null) {
				continue;
			}
			int rank = rank(registration, params, scope, null);
			if (rank <= 0) {
				continue;
			}
			GlobalRegistration current = chosen.get(registration.type);
			if (current == null || rank > rank(current, params, scope, null)
					|| (rank == rank(current, params, scope, null)
							&& registration.handlerClass != current.handlerClass
							&& registration.handlerClass.getName()
									.compareTo(current.handlerClass.getName()) < 0)) {
				chosen.put(registration.type, registration);
			}
		}
		for (Map.Entry<BlockType, GlobalRegistration> entry : chosen.entrySet()) {
			handlerRegistryRegister(registry, entry.getKey(), entry.getValue().supplier);
		}
	}

	/**
	 * Populate a registry from registrations owned by {@code owner}. When
	 * {@code owner} is non-null only that owner's registrations are eligible,
	 * which gives a Spring context complete isolation even if it shares chain
	 * id or parameter instance with another context.
	 */
	public static void populate(BlockTypeHandlerRegistry registry, NetworkParameters params, Object owner) {
		if (registry == null) {
			return;
		}
		List<GlobalRegistration> snapshot;
		synchronized (LOCK) {
			snapshot = new ArrayList<>(REGISTRATIONS.values());
		}
		snapshot.sort(Comparator.comparingLong(r -> r.sequence));
		String scope = scopeOf(params);
		Map<BlockType, GlobalRegistration> chosen = new EnumMap<>(BlockType.class);
		for (GlobalRegistration registration : snapshot) {
			if (owner != null && registration.owner != owner) {
				continue;
			}
			int rank = rank(registration, params, scope, owner);
			if (rank <= 0) {
				continue;
			}
			GlobalRegistration current = chosen.get(registration.type);
			if (current == null) {
				chosen.put(registration.type, registration);
				continue;
			}
			int currentRank = rank(current, params, scope, owner);
			if (rank > currentRank) {
				chosen.put(registration.type, registration);
			} else if (rank == currentRank
					&& registration.handlerClass != current.handlerClass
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

	private static int rank(GlobalRegistration registration, NetworkParameters params, String scope,
			Object owner) {
		if (owner != null) {
			return registration.owner == owner ? 3 : 0;
		}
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
			SEQUENCE.set(0L);
		}
	}
}
