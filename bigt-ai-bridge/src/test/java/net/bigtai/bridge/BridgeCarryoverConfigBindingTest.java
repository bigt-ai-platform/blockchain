package net.bigtai.bridge;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * The deploy script passes the skip list as an environment variable. Guard the
 * exact spelling: a typo would silently leave the bridge minting locks that
 * the genesis carry-over already contains.
 */
public class BridgeCarryoverConfigBindingTest {

    @Test
    public void skipOutpointsFileBindsFromTheDockerEnvName() {
        StandardEnvironment env = new StandardEnvironment();
        env.getPropertySources().addFirst(new SystemEnvironmentPropertySource("test",
                Map.of("BRIDGE_PEG_IN_SKIP_OUTPOINTS_FILE", "/bridge-peg-in-skip.txt")));

        BridgeConfiguration cfg = Binder.get(env)
                .bind("bridge", Bindable.of(BridgeConfiguration.class))
                .orElseGet(BridgeConfiguration::new);

        assertEquals("/bridge-peg-in-skip.txt", cfg.getPegInSkipOutpointsFile());
    }
}
