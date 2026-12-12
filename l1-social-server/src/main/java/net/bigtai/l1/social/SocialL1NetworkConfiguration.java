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

    /**
     * 2026-12-20 review item 12: production params fix the consensus clock and
     * election mode; the node-local properties may only confirm them. Test
     * params are a disposable harness chain, so their launch values still apply.
     */
    private NetworkParameters clock(NetworkParameters params) {
        return net.bigtai.server.config.ChainClockConfiguration.apply(params,
                params instanceof SocialL1TestParams, slotIntervalMs,
                serverConfiguration.isSingleProposer());
    }
}
