package net.bigtangle.server.service.base.handler;

import java.util.Optional;

/** Process-wide registration point for the order confirmation extension. */
public final class OrderConfirmationExtensionRegistry {

    private static volatile OrderConfirmationExtension extension;

    private OrderConfirmationExtensionRegistry() {
    }

    public static void register(OrderConfirmationExtension value) {
        extension = value;
    }

    public static Optional<OrderConfirmationExtension> get() {
        return Optional.ofNullable(extension);
    }

    public static void clear() {
        extension = null;
    }
}
