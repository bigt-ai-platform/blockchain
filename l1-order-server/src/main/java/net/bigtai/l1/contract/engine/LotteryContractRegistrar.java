package net.bigtai.l1.contract.engine;

import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import net.bigtai.l1.contract.executor.ContractExecutorRegistry;

/**
 * Registers the legacy lottery {@link ContractEngine} as the default contract
 * executor for L1-order (and any chain built on it). The contract engine is
 * classname-gated: it only executes {@code LotteryContract} tokens and returns
 * null for other contract types, so prediction/EVM contracts keep using their
 * exact-classname executors.
 */
@Component
public class LotteryContractRegistrar {

	@PostConstruct
	public void register() {
		ContractExecutorRegistry.register(new ContractEngine());
	}
}
