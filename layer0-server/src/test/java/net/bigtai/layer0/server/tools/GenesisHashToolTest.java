package net.bigtai.layer0.server.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.GenesisValidators;
import net.bigtai.core.PQKey;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.core.Utils;
import net.bigtai.layer0.params.Layer0Params;

/** The offline reset predictor must derive the node's exact L0 genesis hash. */
public class GenesisHashToolTest {
    private String previousProperty;
    private String previousLegacyProperty;

    @BeforeEach
    public void capture() {
        previousProperty = System.getProperty(GenesisValidators.PROPERTY);
        previousLegacyProperty = System.getProperty(GenesisValidators.LEGACY_PROPERTY);
        System.clearProperty(GenesisValidators.PROPERTY);
        System.clearProperty(GenesisValidators.LEGACY_PROPERTY);
    }

    @AfterEach
    public void restore() {
        restoreProperty(GenesisValidators.PROPERTY, previousProperty);
        restoreProperty(GenesisValidators.LEGACY_PROPERTY, previousLegacyProperty);
    }

    private static void restoreProperty(String name, String value) {
        if (value == null) {
            System.clearProperty(name);
        } else {
            System.setProperty(name, value);
        }
    }

    @Test
    public void predictsTheNodeGenesisFromLayer0Params() {
        System.setProperty(GenesisValidators.PROPERTY, "aa".repeat(32) + ":32000000000");
        Block expected = UtilGeneseBlock.createGenesis(new Layer0Params());
        assertEquals(expected.getHash(), GenesisHashTool.genesis().getHash());
    }

    @Test
    public void sameValidatorListIsDeterministicAndAmountChangesTheHash() {
        System.setProperty(GenesisValidators.PROPERTY, "aa".repeat(32) + ":32000000000");
        String first = GenesisHashTool.genesis().getHashAsString();
        String second = GenesisHashTool.genesis().getHashAsString();
        assertEquals(first, second);

        System.setProperty(GenesisValidators.PROPERTY, "aa".repeat(32) + ":32000000001");
        assertNotEquals(first, GenesisHashTool.genesis().getHashAsString());
    }

    @Test
    public void mainPrintsTheExpectedGenesisLine() {
        System.setProperty(GenesisValidators.PROPERTY, "bb".repeat(32) + ":33000000000");
        String expected = GenesisHashTool.genesis().getHashAsString();
        PrintStream original = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        try {
            System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
            GenesisHashTool.main(new String[0]);
        } finally {
            System.setOut(original);
        }
        String output = captured.toString(StandardCharsets.UTF_8);
        assertTrue(output.contains("EXPECTED_GENESIS=" + expected), output);
        assertTrue(output.contains("GENESIS_OUTPUTS=1"), output);
        assertTrue(output.contains("GENESIS_VALUE_SAT=100000000000000000"), output);
    }

    @Test
    public void genesisCsvIsDeterministicAndDiffersFromTheCodeDefault() throws Exception {
        System.setProperty(GenesisValidators.PROPERTY, "cc".repeat(32) + ":32000000000");
        String codeDefault = GenesisHashTool.genesis().getHashAsString();
        Path csv = Files.createTempFile("genesis-hash-tool", ".csv");
        String previousCsvProperty = System.getProperty(UtilGeneseBlock.GENESIS_CSV_PROPERTY);
        try {
            PQKey payee = PQKey.fromPrivateKeyHex("11".repeat(32));
            Files.write(csv, List.of(
                    "address,pubkey,value",
                    "," + Utils.HEX.encode(payee.getPubKey()) + ",5000"));
            System.setProperty(UtilGeneseBlock.GENESIS_CSV_PROPERTY, csv.toString());

            String first = GenesisHashTool.genesis().getHashAsString();
            String second = GenesisHashTool.genesis().getHashAsString();
            assertEquals(first, second, "the CSV genesis prediction must be deterministic");
            assertNotEquals(codeDefault, first,
                    "a CSV genesis must not reproduce the code-default genesis hash");

            PrintStream original = System.out;
            ByteArrayOutputStream captured = new ByteArrayOutputStream();
            try {
                System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
                GenesisHashTool.main(new String[0]);
            } finally {
                System.setOut(original);
            }
            String output = captured.toString(StandardCharsets.UTF_8);
            assertTrue(output.contains("EXPECTED_GENESIS=" + first), output);
            assertTrue(output.contains("GENESIS_OUTPUTS=1"), output);
            assertTrue(output.contains("GENESIS_VALUE_SAT=5000"), output);
        } finally {
            if (previousCsvProperty == null) {
                System.clearProperty(UtilGeneseBlock.GENESIS_CSV_PROPERTY);
            } else {
                System.setProperty(UtilGeneseBlock.GENESIS_CSV_PROPERTY, previousCsvProperty);
            }
            Files.deleteIfExists(csv);
        }
    }
}
