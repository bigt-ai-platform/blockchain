package net.bigtai.layer1.contract;

import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import net.bigtai.l1.contract.executor.ContractExecutorRegistry;

/**
 * Registers the Layer-1 {@link ContractEngine} (default) and the
 * {@link EVMContractEngine} (for the EVM contract classname) with the
 * {@link ContractExecutorRegistry} so {@code bigt-ai-servercore} can invoke
 * contract execution without a compile-time dependency on this module. Picked
 * up automatically by {@code ServerStart}'s {@code @ComponentScan("net.bigtai")}.
 */
@Component
public class ContractEngineRegistrar {

	@PostConstruct
	public void register() {
		ContractExecutorRegistry.register(new ContractEngine());
		ContractExecutorRegistry.register(EVMContractEngine.CLASSNAME, new EVMContractEngine());
	}
}
