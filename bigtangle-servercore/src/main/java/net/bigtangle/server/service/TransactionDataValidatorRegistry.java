package net.bigtangle.server.service;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Process-wide registry of module-specific mempool transaction validators. */
public final class TransactionDataValidatorRegistry {

    private static final List<TransactionDataValidator> VALIDATORS = new CopyOnWriteArrayList<>();

    private TransactionDataValidatorRegistry() {
    }

    public static void register(TransactionDataValidator validator) {
        if (validator != null) {
            VALIDATORS.add(validator);
        }
    }

    public static List<TransactionDataValidator> validators() {
        return VALIDATORS;
    }

    public static void clear() {
        VALIDATORS.clear();
    }
}
