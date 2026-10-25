package net.bigtangle.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtangle.core.UtilGeneseBlock.GenesisOutput;
import net.bigtangle.params.MainNetParams;
import net.bigtangle.params.NetworkParameters;
import net.bigtangle.params.TestParams;

public class GenesisDistributionTest {

    @Test
    public void testPerAddressDistribution() {
        NetworkParameters params = MainNetParams.get();
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();

        List<GenesisOutput> distribution = new ArrayList<>();
        distribution.add(GenesisOutput.toPubkey(BigInteger.valueOf(1_000), Utils.HEX.encode(a.getPubKey())));
        distribution.add(GenesisOutput.toPubkey(BigInteger.valueOf(2_000), Utils.HEX.encode(b.getPubKey())));

        Block genesis = UtilGeneseBlock.createGenesis(params, distribution);
        Transaction coinbase = genesis.getTransactions().get(0);

        assertEquals(2, coinbase.getOutputs().size());
        assertEquals(BigInteger.valueOf(1_000), coinbase.getOutput(0).getValue().getValue());
        assertEquals(BigInteger.valueOf(2_000), coinbase.getOutput(1).getValue().getValue());
    }

    @Test
    public void testDistributionSumMatchesTotalSupply() {
        NetworkParameters params = MainNetParams.get();
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();

        BigInteger total = NetworkParameters.BigtangleCoinTotal;
        List<GenesisOutput> distribution = new ArrayList<>();
        distribution.add(GenesisOutput.toPubkey(total.divide(BigInteger.TWO), Utils.HEX.encode(a.getPubKey())));
        distribution.add(GenesisOutput.toPubkey(total.subtract(total.divide(BigInteger.TWO)), Utils.HEX.encode(b.getPubKey())));

        Block genesis = UtilGeneseBlock.createGenesis(params, distribution);
        BigInteger sum = BigInteger.ZERO;
        for (TransactionOutput out : genesis.getTransactions().get(0).getOutputs())
            sum = sum.add(out.getValue().getValue());
        assertEquals(total, sum);
    }

    @Test
    public void testEmptyDistributionFallsBackToGenesisPub() {
        NetworkParameters params = MainNetParams.get();
        Block withList = UtilGeneseBlock.createGenesis(params, new ArrayList<>());
        Block legacy = UtilGeneseBlock.createGenesis(params);
        assertEquals(legacy.getHash(), withList.getHash());
        assertTrue(legacy.getTransactions().get(0).getOutputs().size() >= 1);
    }

    @Test
    public void testL1BootstrapMintsConfiguredValidators() {
        NetworkParameters l1 = new TestParams() {
            @Override
            public boolean genesisMintsBIG() { return false; }
            @Override
            public String getChainId() { return "testl1"; }
        };
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        System.setProperty(UtilGeneseBlock.L1_BOOTSTRAP_PUB_PROPERTY,
                Utils.HEX.encode(a.getPubKey()) + "," + Utils.HEX.encode(b.getPubKey()));
        System.setProperty(UtilGeneseBlock.L1_BOOTSTRAP_SAT_PROPERTY, "33000000000");
        try {
            Block genesis = UtilGeneseBlock.createGenesis(l1);
            Transaction coinbase = genesis.getTransactions().get(0);
            assertEquals(2, coinbase.getOutputs().size());
            assertEquals(BigInteger.valueOf(33_000_000_000L), coinbase.getOutput(0).getValue().getValue());
            assertEquals(BigInteger.valueOf(33_000_000_000L), coinbase.getOutput(1).getValue().getValue());
        } finally {
            System.clearProperty(UtilGeneseBlock.L1_BOOTSTRAP_PUB_PROPERTY);
            System.clearProperty(UtilGeneseBlock.L1_BOOTSTRAP_SAT_PROPERTY);
        }
    }

    @Test
    public void testL1WithoutBootstrapHasNoOutputs() {
        NetworkParameters l1 = new TestParams() {
            @Override
            public boolean genesisMintsBIG() { return false; }
            @Override
            public String getChainId() { return "testl1"; }
        };
        Block genesis = UtilGeneseBlock.createGenesis(l1);
        assertEquals(0, genesis.getTransactions().get(0).getOutputs().size());
    }

    @Test
    public void testLoadGenesisOutputsFromCsv() throws Exception {
        NetworkParameters params = MainNetParams.get();
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        String addrB = Address.fromHash160(params, b.getPubKeyHash()).toBase58();

        Path f = Files.createTempFile("genesis", ".csv");
        Files.write(f, Arrays.asList(
                "address,pubkey,value",
                "," + Utils.HEX.encode(a.getPubKey()) + ",111",
                addrB + ",,222"));

        List<GenesisOutput> list = UtilGeneseBlock.loadGenesisOutputsFromCsv(f.toString());
        assertEquals(2, list.size());
        assertNotNull(list.get(0).pubkeyHex);
        assertNull(list.get(0).address);
        assertEquals(BigInteger.valueOf(111), list.get(0).amount);
        assertNotNull(list.get(1).address);
        assertNull(list.get(1).pubkeyHex);
        assertEquals(BigInteger.valueOf(222), list.get(1).amount);
    }

    @Test
    public void testCreateGenesisUsesCsvProperty() throws Exception {
        NetworkParameters params = MainNetParams.get();
        PQKey a = PQKey.createNew();
        Path f = Files.createTempFile("genesis", ".csv");
        Files.write(f, Arrays.asList(
                "address,pubkey,value",
                "," + Utils.HEX.encode(a.getPubKey()) + ",5000"));

        System.setProperty(UtilGeneseBlock.GENESIS_CSV_PROPERTY, f.toString());
        try {
            Block genesis = UtilGeneseBlock.createGenesis(params);
            assertEquals(1, genesis.getTransactions().get(0).getOutputs().size());
            assertEquals(BigInteger.valueOf(5000),
                    genesis.getTransactions().get(0).getOutput(0).getValue().getValue());
        } finally {
            System.clearProperty(UtilGeneseBlock.GENESIS_CSV_PROPERTY);
        }
    }

    private static class NonMintingParams extends MainNetParams {
        NonMintingParams() {
            super();
            this.chainId = "L1TEST";
        }

        @Override
        public boolean genesisMintsBIG() {
            return false;
        }
    }

    @Test
    public void testNonMintingChainGenesisHasNoOutputs() {
        assertTrue(UtilGeneseBlock.createGenesis(new NonMintingParams())
                .getTransactions().get(0).getOutputs().isEmpty());
    }

    @Test
    public void testNonMintingChainRejectsDistribution() {
        List<GenesisOutput> distribution = List.of(GenesisOutput.toPubkey(BigInteger.valueOf(1_000),
                Utils.HEX.encode(PQKey.createNew().getPubKey())));
        assertThrows(IllegalStateException.class,
                () -> UtilGeneseBlock.createGenesis(new NonMintingParams(), distribution));
    }

    @Test
    public void testNonMintingChainRejectsCsvProperty() throws Exception {
        Path f = Files.createTempFile("genesis", ".csv");
        Files.write(f, Arrays.asList(
                "address,pubkey,value",
                "," + Utils.HEX.encode(PQKey.createNew().getPubKey()) + ",5000"));
        System.setProperty(UtilGeneseBlock.GENESIS_CSV_PROPERTY, f.toString());
        try {
            assertThrows(IllegalStateException.class,
                    () -> UtilGeneseBlock.createGenesis(new NonMintingParams()));
        } finally {
            System.clearProperty(UtilGeneseBlock.GENESIS_CSV_PROPERTY);
        }
    }
}
