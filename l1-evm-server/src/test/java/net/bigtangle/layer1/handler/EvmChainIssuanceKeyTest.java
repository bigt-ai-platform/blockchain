package net.bigtangle.layer1.handler;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtangle.bridge.ChainIssuanceKey;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.layer1.params.ContractL1Params;
import net.bigtangle.layer1.params.EVML1Params;
import net.bigtangle.params.NetworkParameters;

public class EvmChainIssuanceKeyTest {

    private final NetworkParameters params = new EVML1Params();

    @Test
    public void usesEvmKeyNotContractKey() throws Exception {
        String evm = ChainIssuanceKey.read(ChainIssuanceKey.resourceFor(params));
        assertEquals(5196, evm.length());
        assertNotEquals(ChainIssuanceKey.read(ChainIssuanceKey.resourceFor(new ContractL1Params())), evm);
    }

    @Test
    public void genesisMintsNothing() {
        assertTrue(UtilGeneseBlock.createGenesis(params).getTransactions().get(0).getOutputs().isEmpty());
    }
}
