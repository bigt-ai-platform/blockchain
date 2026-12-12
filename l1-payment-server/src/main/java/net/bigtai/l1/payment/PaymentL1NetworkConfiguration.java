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

    /**
     * 2026-12-20 review item 12: production params fix the consensus clock and
     * election mode; the node-local properties may only confirm them. Test
     * params are a disposable harness chain, so their launch values still apply.
     */
    private NetworkParameters clock(NetworkParameters params) {
        return net.bigtai.server.config.ChainClockConfiguration.apply(params,
                params instanceof PaymentL1TestParams, slotIntervalMs,
                serverConfiguration.isSingleProposer());
    }
}
