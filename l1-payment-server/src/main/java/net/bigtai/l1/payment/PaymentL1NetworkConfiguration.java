package net.bigtai.l1.payment;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import net.bigtai.layer1.params.PaymentL1Params;
import net.bigtai.layer1.params.PaymentL1TestParams;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.config.ServerConfiguration;

@Configuration
public class PaymentL1NetworkConfiguration {

    @Autowired
    ServerConfiguration serverConfiguration;

    @org.springframework.beans.factory.annotation.Value("${pos.slotIntervalMs:12000}")
    private long slotIntervalMs;

    @Value("${CHAIN_ID:PAYMENT}")
    private String chainId;

    @Bean
    @Primary
    public NetworkParameters networkParameters() {
        if ("Test".equals(serverConfiguration.getNet())) {
            return clock(new PaymentL1TestParams(chainId));
        }
        return clock(new PaymentL1Params(chainId));
    }

    /** M5: carry the configured slot interval into the chain parameters. */
    private NetworkParameters clock(NetworkParameters params) {
        params.setSlotIntervalMs(slotIntervalMs > 0 ? slotIntervalMs : 12_000L);
        params.setSingleProposer(serverConfiguration.isSingleProposer());
        return params;
    }
}
