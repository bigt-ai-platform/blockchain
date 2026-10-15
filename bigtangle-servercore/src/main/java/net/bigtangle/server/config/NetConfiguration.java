/*******************************************************************************
 *  Copyright   2018  Inasset GmbH. 
 *  
 *******************************************************************************/
package net.bigtangle.server.config;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import net.bigtangle.params.MainNetParams;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.params.TestParams;

@Configuration
public class NetConfiguration {

    @Autowired
    ServerConfiguration serverConfiguration;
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
        // Chain-scoped consensus flag (must be identical on every node of the
        // chain): single-proposer election for chains deployed with one proposer.
        params.setSingleProposer(serverConfiguration.isSingleProposer());
        return params;
    }
    
    
}
