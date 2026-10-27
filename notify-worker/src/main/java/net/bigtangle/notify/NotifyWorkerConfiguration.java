package net.bigtangle.notify;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import net.bigtangle.params.MainNetParams;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.params.TestParams;

/**
 * The worker's only chain-side dependency is address encoding/validation for
 * registration. {@code MainNetParams}/{@code TestParams} have the same genesis
 * and address headers as the L0 and L1-payment params; the chain id does not
 * affect address encoding, so no server module is pulled in.
 */
@Configuration
@EnableConfigurationProperties(NotifyProperties.class)
public class NotifyWorkerConfiguration {

    @Bean
    @Primary
    public NetworkParameters networkParameters(NotifyProperties props) {
        return "Test".equalsIgnoreCase(props.getNet()) ? new TestParams() : new MainNetParams();
    }
}
