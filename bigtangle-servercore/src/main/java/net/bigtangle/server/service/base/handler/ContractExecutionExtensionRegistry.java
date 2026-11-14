package net.bigtangle.server.service.base.handler;

import java.util.Optional;

/** Process-wide registration point for the contract execution extension. */
public final class ContractExecutionExtensionRegistry {

    private static volatile ContractExecutionExtension extension;

    private ContractExecutionExtensionRegistry() {
    }

    public static void register(ContractExecutionExtension value) {
        extension = value;
    }

    public static Optional<ContractExecutionExtension> get() {
        return Optional.ofNullable(extension);
    }

    public static void clear() {
        extension = null;
    }
}
