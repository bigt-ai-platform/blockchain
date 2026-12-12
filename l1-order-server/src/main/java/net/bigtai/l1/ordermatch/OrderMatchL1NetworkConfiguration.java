package net.bigtai.l1.ordermatch;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import net.bigtai.layer0.params.Layer0TestParams;
import net.bigtai.layer1.params.OrderMatchL1Params;
import net.bigtai.layer1.params.OrderMatchL1TestParams;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ServerConfiguration;

@Configuration
public class OrderMatchL1NetworkConfiguration {

    @Autowired
    ServerConfiguration serverConfiguration;

    @org.springframework.beans.factory.annotation.Value("${pos.slotIntervalMs:12000}")
    private long slotIntervalMs;

    @Bean
    @Primary
    public NetworkParameters networkParameters() {
        // Remote integration tests run the L1 order server on the shared
        // Layer-0 chain so order blocks created on L0 are visible to it.
        // Override server.chain=L0 to opt into this mode.
        if ("L0".equals(serverConfiguration.getChain())) {
            return clock(new Layer0TestParams());
        }
        if ("Test".equals(serverConfiguration.getNet())) {
            return clock(new OrderMatchL1TestParams());
        }
        return clock(new OrderMatchL1Params());
    }

    /**
     * 2026-12-20 review item 12: production params fix the consensus clock and
     * election mode; the node-local properties may only confirm them. Test
     * params are a disposable harness chain, so their launch values still apply.
     */
    private NetworkParameters clock(NetworkParameters params) {
        return net.bigtai.server.config.ChainClockConfiguration.apply(params,
                params instanceof OrderMatchL1TestParams, slotIntervalMs,
                serverConfiguration.isSingleProposer());
    }
}
