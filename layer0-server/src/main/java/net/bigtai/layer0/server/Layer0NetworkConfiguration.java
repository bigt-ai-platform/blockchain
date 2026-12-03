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
        // M5: the slot interval is a chain parameter; carry the configured
        // value into it so SlotService's parameter-only consensus check agrees.
        params.setSlotIntervalMs(slotIntervalMs > 0 ? slotIntervalMs : 12_000L);
        // M5/M6: the election mode is a chain parameter too; carry the
        // configured flag so SlotService's parameter-only check agrees.
        params.setSingleProposer(serverConfiguration.isSingleProposer());
        return params;
    }
}
