package net.bigtai.server.service.base.handler;

import java.util.EnumMap;
import java.util.Map;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.bigtai.core.BlockType;

/**
 * Holds the {@link BlockTypeHandler} registered per {@link BlockType}.
 *
 * <p>Layer modules register their handlers here (e.g. layer0 registers a
 * {@code RewardHandler} for {@code BLOCKTYPE_BEACON}); the base
 * {@code ServiceBaseCheck}/{@code ServiceBaseConfirmation} switches consult it
 * and delegate when a handler is present, otherwise fall back to the existing
 * in-class behaviour. This keeps the extraction incremental: a handler can be
 * moved out of the base class one {@code BlockType} at a time without changing
 * behaviour.
 */
public final class BlockTypeHandlerRegistry {

	private static final Logger log = LoggerFactory.getLogger(BlockTypeHandlerRegistry.class);

	private final Map<BlockType, BlockTypeHandler> handlers = new EnumMap<>(BlockType.class);

	/**
	 * Register the handler for a block type. Re-registering the same handler
	 * class is idempotent (the first instance is kept), so repeated Spring
	 * contexts / {@code @PostConstruct} invocations do not accumulate or
	 * replace an equivalent handler. A different handler class is an explicit
	 * instance-level override (used by tests and extensions); it replaces the
	 * current handler and is logged.
	 */
	public void register(BlockType type, BlockTypeHandler handler) {
		if (type == null || handler == null) {
			throw new IllegalArgumentException("handler type and instance are required");
		}
		BlockTypeHandler existing = handlers.get(type);
		if (existing != null && existing.getClass().equals(handler.getClass())) {
			return;
		}
		if (existing != null) {
			log.info("replacing {} handler {} with {}", type, existing.getClass().getName(),
					handler.getClass().getName());
		}
		handlers.put(type, handler);
	}

	/** The handler for the type, if any has been registered. */
	public Optional<BlockTypeHandler> get(BlockType type) {
		return Optional.ofNullable(handlers.get(type));
	}

	/** True if a handler is registered for the type. */
	public boolean has(BlockType type) {
		return handlers.containsKey(type);
	}
}
