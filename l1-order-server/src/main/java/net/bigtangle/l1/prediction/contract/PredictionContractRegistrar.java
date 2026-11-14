package net.bigtangle.l1.prediction.contract;

import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import net.bigtangle.server.service.base.handler.ContractExecutorRegistry;

/**
 * Registers the {@link PredictionContractExecutor} under the prediction
 * contract classname with {@link ContractExecutorRegistry} so
 * {@code bigtangle-servercore}'s beacon confirmation path can invoke it
 * without a compile-time dependency on this module. Picked up automatically by
 * {@code OrderMatchL1ServerStart}'s {@code @ComponentScan("net.bigtangle")}.
 */
@Component
public class PredictionContractRegistrar {

    @PostConstruct
    public void register() {
        ContractExecutorRegistry.register(PredictionContractExecutor.CLASSNAME, new PredictionContractExecutor());
    }
}
