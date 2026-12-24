package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BridgeValidatorSetCommitment;
import net.bigtai.core.GenesisValidators;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.params.TestParams;

public class BridgeBootstrapSupportTest {

    @Test
    public void specMatchesRawGenesisValidatorWeights() throws Exception {
        String previous = System.getProperty(GenesisValidators.PROPERTY);
        String pubA = "0200000000000000000000000000000000000000000000000000000000000000a1";
        String pubB = "0200000000000000000000000000000000000000000000000000000000000000b2";
        BigInteger huge = new BigInteger("123456789012345678901234567890");
        try {
            System.setProperty(GenesisValidators.PROPERTY, pubA + ":" + huge + "," + pubB + ":7");
            TestParams params = new TestParams();
            String spec = BridgeBootstrapSupport.currentChainSpec(params);
            String[] parts = spec.split(":", 3);
            assertEquals(3, parts.length);
            assertEquals("0", parts[0]);
            assertEquals(UtilGeneseBlock.createGenesis(params).getHash().toString(), parts[1]);
            List<BridgeValidatorSetCommitment.Entry> entries = List.of(
                    new BridgeValidatorSetCommitment.Entry(Utils.HEX.decode(pubA),
                            StakeService.effectiveBalance(huge)),
                    new BridgeValidatorSetCommitment.Entry(Utils.HEX.decode(pubB), BigInteger.valueOf(7)));
            assertArrayEquals(BridgeValidatorSetCommitment.encode(entries),
                    Utils.HEX.decode(parts[2]));
        } finally {
            if (previous == null) {
                System.clearProperty(GenesisValidators.PROPERTY);
            } else {
                System.setProperty(GenesisValidators.PROPERTY, previous);
            }
        }
    }
}
