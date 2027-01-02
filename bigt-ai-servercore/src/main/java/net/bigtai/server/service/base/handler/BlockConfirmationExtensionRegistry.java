package net.bigtai.server.service.base.handler;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Process-wide registry of {@link BlockConfirmationExtension}s.
 *
 * <p>Registration is idempotent per implementation class: several Spring
 * contexts can share one JVM (tests, local shells), so a re-registration
 * replaces the previous instance of the same class instead of accumulating
 * duplicates.</p>
 */
public final class BlockConfirmationExtensionRegistry {

    private static final List<BlockConfirmationExtension> EXTENSIONS =
            new CopyOnWriteArrayList<>();

    private BlockConfirmationExtensionRegistry() {
    }

    public static void register(BlockConfirmationExtension extension) {
        if (extension != null) {
            EXTENSIONS.removeIf(existing -> existing.getClass().equals(extension.getClass()));
            EXTENSIONS.add(extension);
        }
    }

    /** Registered extensions in registration order. */
    public static List<BlockConfirmationExtension> extensions() {
        return EXTENSIONS;
    }

    public static void clear() {
        EXTENSIONS.clear();
    }
}
