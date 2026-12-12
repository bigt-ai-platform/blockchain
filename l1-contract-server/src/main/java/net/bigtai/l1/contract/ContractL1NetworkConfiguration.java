package net.bigtai.l1.contract;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import net.bigtai.layer1.params.ContractL1Params;
import net.bigtai.layer1.params.ContractL1TestParams;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ServerConfiguration;

@Configuration
public class ContractL1NetworkConfiguration {

    @Autowired
    ServerConfiguration serverConfiguration;

    @org.springframework.beans.factory.annotation.Value("${pos.slotIntervalMs:12000}")
    private long slotIntervalMs;

    @Bean
    @Primary
    public NetworkParameters networkParameters() {
        if ("Test".equals(serverConfiguration.getNet())) {
            return clock(new ContractL1TestParams());
        }
        return clock(new ContractL1Params());
    }

    /**
     * 2026-12-20 review item 12: production params fix the consensus clock and
     * election mode; the node-local properties may only confirm them. Test
     * params are a disposable harness chain, so their launch values still apply.
     */
    private NetworkParameters clock(NetworkParameters params) {
        return net.bigtai.server.config.ChainClockConfiguration.apply(params,
                params instanceof ContractL1TestParams, slotIntervalMs,
                serverConfiguration.isSingleProposer());
    }
}
