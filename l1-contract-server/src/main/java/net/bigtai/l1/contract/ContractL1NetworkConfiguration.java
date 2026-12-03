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

    /** M5: carry the configured slot interval into the chain parameters. */
    private NetworkParameters clock(NetworkParameters params) {
        params.setSlotIntervalMs(slotIntervalMs > 0 ? slotIntervalMs : 12_000L);
        params.setSingleProposer(serverConfiguration.isSingleProposer());
        return params;
    }
}
