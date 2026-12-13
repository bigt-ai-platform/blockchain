package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.base.ServiceBaseCheck;

/**
 * 2026-12-21 review item 39: a DOMAIN token's (name, domain predecessor) is
 * unique on the confirmed chain. The old DOMAINISSUANCE arm was dead.
 */
public class DomainIssuanceReplayDbTest {

    private static final String DB = "bigtangle_domain_replay_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private PostgreSQLFullBlockStore store;
    private NetworkParameters params;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        try (Connection maintenance = DriverManager.getConnection(base + "postgres", USER, PASSWORD)) {
            try (Statement s = maintenance.createStatement()) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + DB + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS " + DB);
                s.execute("CREATE DATABASE " + DB);
            }
        } catch (SQLException e) {
            Assumptions.assumeTrue(false, "PostgreSQL not reachable: " + e.getMessage());
            return;
        }
        params = TestParams.get();
        store = new PostgreSQLFullBlockStore(params,
                DriverManager.getConnection(base + DB, USER, PASSWORD));
        store.create();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void aConfirmedDomainIdentityCannotBeIssuedFromAnotherBlock() throws Exception {
        Block first = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TOKEN_CREATION.name(), 0, 0);
        store.put(first);
        store.insertToken(first.getHash(), true, "dom-token", 0L, BigInteger.TEN,
                "example", null, "example", 1, 0, false, first.getHash(), null, false,
                null, null, 0, "domain-pred");

        assertFalse(ServiceBaseCheck.domainIssuanceReplay(store, "example", "domain-pred", 0L,
                first.getHash()), "re-validating the issuing block stays idempotent");
        assertTrue(ServiceBaseCheck.domainIssuanceReplay(store, "example", "domain-pred", 0L,
                Sha256Hash.of("replay".getBytes())), "another block cannot reuse the domain identity");
    }
}
