package net.bigtangle.l1.contract.confirmation;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.regex.Pattern;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.ComponentScan;

import net.bigtangle.l1.contract.validation.ContractTransactionValidator;
import net.bigtangle.l1.ordermatch.OrderMatchL1ServerStart;
import net.bigtangle.server.service.TransactionDataValidatorRegistry;
import net.bigtangle.server.service.base.handler.ContractExecutionExtensionRegistry;

/** Guards the runtime registration required by the moved prediction/contract code. */
class ContractExecutionRegistrarTest {

    @AfterEach
    void clearRegistries() {
        ContractExecutionExtensionRegistry.clear();
        TransactionDataValidatorRegistry.clear();
    }

    @Test
    void registersContractExtensionAndMempoolValidator() {
        new ContractExecutionRegistrar().register();

        assertTrue(ContractExecutionExtensionRegistry.get().isPresent());
        assertTrue(TransactionDataValidatorRegistry.validators().stream()
                .anyMatch(validator -> validator instanceof ContractTransactionValidator));
    }

    @Test
    void orderNodeComponentScanDoesNotExcludeSharedContractPackages() {
        String registrar = ContractExecutionRegistrar.class.getName();
        String confirmation = L1ContractExecutionConfirmation.class.getName();
        String validation = ContractTransactionValidator.class.getName();

        ComponentScan scan = OrderMatchL1ServerStart.class.getAnnotation(ComponentScan.class);
        for (ComponentScan.Filter filter : scan.excludeFilters()) {
            for (String regex : filter.pattern()) {
                Pattern pattern = Pattern.compile(regex);
                assertFalse(pattern.matcher(registrar).matches(), "excluded by " + regex);
                assertFalse(pattern.matcher(confirmation).matches(), "excluded by " + regex);
                assertFalse(pattern.matcher(validation).matches(), "excluded by " + regex);
            }
        }
    }
}
