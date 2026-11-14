package net.bigtangle.l1.contract.confirmation;

import org.springframework.stereotype.Component;

import jakarta.annotation.PostConstruct;
import net.bigtangle.l1.contract.validation.ContractTransactionValidator;
import net.bigtangle.server.service.TransactionDataValidatorRegistry;
import net.bigtangle.server.service.base.handler.ContractExecutionExtensionRegistry;

/**
 * Registers the shared L1 contract/EVM/prediction confirmation extension.
 * Scanned by l1-order, l1-contract and l1-evm (they all package l1-order).
 */
@Component
public class ContractExecutionRegistrar {

    @PostConstruct
    public void register() {
        ContractExecutionExtensionRegistry.register(new L1ContractExecutionConfirmation());
        TransactionDataValidatorRegistry.register(new ContractTransactionValidator());
    }
}
