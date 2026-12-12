/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtai.server.config;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import net.bigtai.params.MainNetParams;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

@Configuration
public class NetConfiguration {

    @Autowired
    ServerConfiguration serverConfiguration;

    /**
     * M5: the chain's slot interval, read from the same property that builds
     * {@link NetworkParameters}. SlotService uses the PARAMETERS value for
     * consensus and refuses to start if this property disagrees.
     */
    @org.springframework.beans.factory.annotation.Value("${pos.slotIntervalMs:12000}")
    private long slotIntervalMs;

    @Bean
    @ConditionalOnMissingBean(NetworkParameters.class)
    public NetworkParameters networkParameters() {
        NetworkParameters params;
        if("Mainnet".equals(serverConfiguration.getNet())) {
            params = new MainNetParams();
        } else if("Test".equals(serverConfiguration.getNet())) {
            params = new TestParams();
        } else {
            params = new TestParams();
        }
        // 2026-12-20 review item 12: production params fix these consensus
        // values; a node-local property may only confirm them.
        return ChainClockConfiguration.apply(params,
                params instanceof TestParams, slotIntervalMs,
                serverConfiguration.isSingleProposer());
    }
    
    
}
