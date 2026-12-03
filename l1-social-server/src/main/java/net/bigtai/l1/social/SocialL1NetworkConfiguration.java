package net.bigtai.l1.social;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import net.bigtai.layer1.params.SocialL1Params;
import net.bigtai.layer1.params.SocialL1TestParams;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ServerConfiguration;

@Configuration
public class SocialL1NetworkConfiguration {

    @Autowired
    ServerConfiguration serverConfiguration;

    @org.springframework.beans.factory.annotation.Value("${pos.slotIntervalMs:12000}")
    private long slotIntervalMs;

    @Value("${CHAIN_ID:SOCIAL}")
    private String chainId;

    @Bean
    @Primary
    public NetworkParameters networkParameters() {
        if ("Test".equals(serverConfiguration.getNet())) {
            return clock(new SocialL1TestParams(chainId));
        }
        return clock(new SocialL1Params(chainId));
    }

    /** M5: carry the configured slot interval into the chain parameters. */
    private NetworkParameters clock(NetworkParameters params) {
        params.setSlotIntervalMs(slotIntervalMs > 0 ? slotIntervalMs : 12_000L);
        params.setSingleProposer(serverConfiguration.isSingleProposer());
        return params;
    }
}
