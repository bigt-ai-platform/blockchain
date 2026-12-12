package net.bigtai.layer0.server;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import net.bigtai.layer0.params.Layer0Params;
import net.bigtai.layer0.params.Layer0TestParams;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ServerConfiguration;

@Configuration("layer0ServerNetworkConfiguration")
public class Layer0NetworkConfiguration {

    @org.springframework.beans.factory.annotation.Value("${pos.slotIntervalMs:12000}")
    private long slotIntervalMs;

    @Bean
    @Primary
    public NetworkParameters networkParameters(ServerConfiguration serverConfiguration) {
        NetworkParameters params = "Test".equals(serverConfiguration.getNet())
                ? new Layer0TestParams()
                : new Layer0Params();
        // 2026-12-20 review item 12: production params already fix these
        // consensus values; the node-local properties may only confirm them.
        return net.bigtai.server.config.ChainClockConfiguration.apply(params,
                params instanceof Layer0TestParams, slotIntervalMs,
                serverConfiguration.isSingleProposer());
    }
}
