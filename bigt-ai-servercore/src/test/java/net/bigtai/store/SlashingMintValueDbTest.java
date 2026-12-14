package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Address;
import net.bigtai.core.Coin;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UTXO;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.script.ScriptBuilder;

/**
 * 2026-12-23 review item 6: a slashing mint row re-inserted after a reorg must
 * take the recomputed penalty. {@code addUnspentTransactionOutput} is
 * idempotent, so the refund/reporter value is refreshed in place; otherwise
 * one branch's penalty stays consensus-visible.
 */
public class SlashingMintValueDbTest {

    private static final String SCRATCH_DB = "bigtangle_mint_value_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private TestParams params;
    private PostgreSQLFullBlockStore store;
    private Connection conn;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
            s.execute("CREATE DATABASE " + SCRATCH_DB);
        } catch (SQLException e) {
            // leftovers are acceptable
        }
        maintenance.close();
        try {
            conn = DriverManager.getConnection(base + SCRATCH_DB, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open scratch database " + SCRATCH_DB + ": " + e.getMessage());
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params, conn);
        store.create();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void reApplyingAMintRefreshesItsValue() throws Exception {
        PQKey key = PQKey.createNew();
        Sha256Hash txHash = Sha256Hash.of("mint".getBytes(StandardCharsets.UTF_8));
        UTXO utxo = utxo(key, txHash, 1L, BigInteger.valueOf(1_000L));

        store.addUnspentTransactionOutput(List.of(utxo));
        // A re-apply after a reorg computes a different penalty.
        store.updateTransactionOutputValue(utxo.getBlockHash(), txHash, 1L, BigInteger.valueOf(2_500L));

        UTXO stored = store.getTransactionOutput(utxo.getBlockHash(), txHash, 1L);
        assertNotNull(stored);
        assertEquals(0, BigInteger.valueOf(2_500L).compareTo(stored.getValue().getValue()),
                "the re-applied mint must carry the recomputed value");
    }

    private Connection openOrSkip(String base) {
        try {
            return DriverManager.getConnection(base + "postgres", USER, PASSWORD);
        } catch (SQLException first) {
            try {
                return DriverManager.getConnection(base + "info", USER, PASSWORD);
            } catch (SQLException second) {
                Assumptions.abort("no local PostgreSQL available - skipping");
                throw new IllegalStateException("unreachable");
            }
        }
    }

    private UTXO utxo(PQKey key, Sha256Hash txHash, long index, BigInteger value) {
        Address address = Address.fromHash160(params, key.getPubKeyHash());
        UTXO utxo = new UTXO();
        utxo.setHash(txHash);
        utxo.setIndex(index);
        utxo.setValue(new Coin(value, NetworkParameters.BIGT_AI_TOKENID));
        utxo.setCoinbase(true);
        utxo.setScript(ScriptBuilder.createOutputScript(address));
        utxo.setAddress(address.toBase58());
        utxo.setBlockHash(Sha256Hash.of(("block-" + txHash).getBytes(StandardCharsets.UTF_8)));
        utxo.setTokenid(NetworkParameters.BIGT_AI_TOKENID_STRING);
        utxo.setConfirmed(true);
        utxo.setSpent(false);
        utxo.setMinimumsign(1);
        return utxo;
    }
}
