package net.bigtangle.l1.contract.executor;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class ContractExecutorRegistryTest {

    @AfterEach
    void clear() {
        ContractExecutorRegistry.clear();
    }

    @Test
    void exactLookupDoesNotFallBackToTheDefaultExecutor() {
        ContractExecutor fallback = mock(ContractExecutor.class);
        ContractExecutor special = mock(ContractExecutor.class);
        ContractExecutorRegistry.register(fallback);
        ContractExecutorRegistry.register("special", special);

        assertSame(special, ContractExecutorRegistry.getExact("special").orElseThrow());
        assertTrue(ContractExecutorRegistry.getExact("other").isEmpty(),
                "module paths must not run the generic default engine");
        assertSame(fallback, ContractExecutorRegistry.get("other").orElseThrow());
    }
}
