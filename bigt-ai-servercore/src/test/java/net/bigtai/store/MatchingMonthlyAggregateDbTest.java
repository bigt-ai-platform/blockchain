package net.bigtai.store;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtai.ordermatch.MatchLastdayResult;
import net.bigtai.params.TestParams;

/**
 * Regression for the wallet chart's "1m" (30 day) window: the store used to
 * aggregate {@code matchingdaily} with MySQL-only date functions
 * ({@code datediff(curdate(), str_to_date(...))}) so the endpoint returned
 * "org.postgresql.util.PSQLException: ERROR: function curdate() does not
 * exist" (error code 101). The PostgreSQL override now aggregates the raw
 * {@code matching} rows per UTC day for the trailing 30 days.
 *
 * Runs against a scratch database and is skipped when no local PostgreSQL is
 * reachable.
 */
public class MatchingMonthlyAggregateDbTest {

    private static final String SCRATCH_DB = "bigtangle_matching_it";
    private static final String HOST = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
    private static final String PORT = System.getenv().getOrDefault("DB_PORT", "5432");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "root");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "test1234");

    private static final String TOKEN = "testtoken-monthly";
    private static final String OTHER_TOKEN = "testtoken-other";

    private Connection conn;
    private PostgreSQLFullBlockStore store;

    @BeforeEach
    public void setUp() throws Exception {
        String base = "jdbc:postgresql://" + HOST + ":" + PORT + "/";
        Connection maintenance = openOrSkip(base);
        try (Statement s = maintenance.createStatement()) {
            s.execute("DROP DATABASE IF EXISTS " + SCRATCH_DB);
            s.execute("CREATE DATABASE " + SCRATCH_DB);
        } catch (SQLException e) {
            // leftover scratch database is fine as long as we can use it
        }
        try {
            maintenance.close();
        } catch (SQLException e) {
            // best effort
        }
        try {
            conn = DriverManager.getConnection(base + SCRATCH_DB, USER, PASSWORD);
        } catch (SQLException e) {
            Assumptions.abort("cannot open scratch database " + SCRATCH_DB + ": " + e.getMessage());
        }
        store = new PostgreSQLFullBlockStore(TestParams.get(), conn);
        store.create();
    }

    @AfterEach
    public void tearDown() throws Exception {
        if (store != null) {
            store.close();
        }
    }

    @Test
    public void monthlySeriesAggregatesRawMatchesPerDay() throws Exception {
        long now = System.currentTimeMillis() / 1000;
        long day1 = (now - 86400) / 86400 * 86400;
        long day2 = day1 - 86400;
        long ancient = day2 - 40 * 86400;

        insertMatch(TOKEN, 100, 10, day1 + 3600);
        insertMatch(TOKEN, 200, 20, day1 + 7200);
        insertMatch(TOKEN, 300, 5, day2 + 1800);
        insertMatch(OTHER_TOKEN, 999, 999, day1 + 60);
        insertMatch(TOKEN, 999, 999, ancient);

        List<MatchLastdayResult> list = store.getTimeAVGBetweenMatchingEvents(TOKEN, "bc", null, null, 500);

        assertEquals(2, list.size(), "one point per UTC day, last 30 days, this token only: " + list);
        MatchLastdayResult latest = list.get(0);
        assertEquals(day1, latest.getInserttime(), "newest day first");
        assertEquals(150, latest.getPrice().intValueExact(), "average of 100 and 200");
        assertEquals(30, latest.getExecutedQuantity().intValueExact(), "sum of both trades");
        MatchLastdayResult previous = list.get(1);
        assertEquals(day2, previous.getInserttime());
        assertEquals(300, previous.getPrice().intValueExact());
        assertEquals(5, previous.getExecutedQuantity().intValueExact());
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

    private void insertMatch(String tokenid, long price, long quantity, long inserttime) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO matching (txhash, tokenid, basetokenid, price, executedquantity, inserttime)"
                        + " VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, "tx-" + tokenid + "-" + inserttime);
            ps.setString(2, tokenid);
            ps.setString(3, "bc");
            ps.setLong(4, price);
            ps.setLong(5, quantity);
            ps.setLong(6, inserttime);
            ps.executeUpdate();
        }
    }
}
