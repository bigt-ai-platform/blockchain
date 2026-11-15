package net.bigtangle.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtangle.core.TokenInfo;
import net.bigtangle.core.Transaction;
import net.bigtangle.exception.BlockStoreException;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.server.data.SolidityState;
import net.bigtangle.server.service.base.handler.TokenCreationPolicy;
import net.bigtangle.server.service.base.handler.TokenCreationPolicyRegistry;
import net.bigtangle.store.BlockStoreInterface;

/** A second Spring context must replace, not duplicate, module registrations. */
class RegistryDeduplicationTest {

    @AfterEach
    void clear() {
        TransactionDataValidatorRegistry.clear();
        TokenCreationPolicyRegistry.clear();
    }

    @Test
    void transactionValidatorRegistrationIsIdempotentPerClass() {
        TransactionDataValidator first = new DummyValidator();
        TransactionDataValidator second = new DummyValidator();
        TransactionDataValidatorRegistry.register(first);
        TransactionDataValidatorRegistry.register(second);

        assertEquals(1, TransactionDataValidatorRegistry.validators().size());
        assertEquals(second, TransactionDataValidatorRegistry.validators().get(0));
    }

    @Test
    void tokenPolicyRegistrationIsIdempotentPerClass() {
        TokenCreationPolicy first = new DummyPolicy();
        TokenCreationPolicy second = new DummyPolicy();
        TokenCreationPolicyRegistry.register(first);
        TokenCreationPolicyRegistry.register(second);

        assertEquals(1, TokenCreationPolicyRegistry.policies().size());
        assertEquals(second, TokenCreationPolicyRegistry.policies().get(0));
    }

    private static final class DummyValidator implements TransactionDataValidator {
        @Override
        public boolean supports(String dataClassName) {
            return false;
        }

        @Override
        public void validate(Transaction tx) {
        }
    }

    private static final class DummyPolicy implements TokenCreationPolicy {
        @Override
        public SolidityState validate(TokenInfo token, NetworkParameters networkParameters,
                BlockStoreInterface store, boolean throwExceptions) throws BlockStoreException {
            return SolidityState.getSuccessState();
        }
    }
}
