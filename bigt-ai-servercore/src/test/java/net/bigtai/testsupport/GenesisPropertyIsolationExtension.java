package net.bigtai.testsupport;

import org.junit.jupiter.api.extension.AfterEachCallback;
import org.junit.jupiter.api.extension.BeforeEachCallback;
import org.junit.jupiter.api.extension.ExtensionContext;

/**
 * Isolates the chain-neutral {@code genesis.validators} system property per
 * test so a fixture that registers bootstrap seeds cannot leak into a later
 * test's genesis configuration.
 */
public class GenesisPropertyIsolationExtension implements BeforeEachCallback, AfterEachCallback {
    private static final String PROPERTY = net.bigtai.store.GenesisValidatorSeeds.PROPERTY;
    private static final ExtensionContext.Namespace NS =
            ExtensionContext.Namespace.create(GenesisPropertyIsolationExtension.class);

    @Override
    public void beforeEach(ExtensionContext context) {
        String prior = System.getProperty(PROPERTY);
        context.getStore(NS).put("prior", prior == null ? "" : prior);
        System.clearProperty(PROPERTY);
    }

    @Override
    public void afterEach(ExtensionContext context) {
        String prior = context.getStore(NS).remove("prior", String.class);
        if (prior == null || prior.isEmpty()) {
            System.clearProperty(PROPERTY);
        } else {
            System.setProperty(PROPERTY, prior);
        }
    }
}
