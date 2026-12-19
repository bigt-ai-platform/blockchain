import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.Statement;

/**
 * Minimal PostgreSQL administration helper for the local production-parameter
 * mesh drill. The host used for the 2026-12-16 verification has PostgreSQL
 * reachable over TCP but no psql client, so the drill uses the PostgreSQL JDBC
 * driver already bundled in the layer0-server executable jar.
 *
 * Usage:
 *   java -cp pg.jar DbAdmin.java drop <db>
 *   java -cp pg.jar DbAdmin.java create <db>
 *   java -cp pg.jar DbAdmin.java reset <db> [<db>...]
 *   java -cp pg.jar DbAdmin.java copy <src> <dst> [<dst>...]
 *   java -cp pg.jar DbAdmin.java copy-keep-duty <src> <dst> [<dst>...]
 *   java -cp pg.jar DbAdmin.java query <db> <sql>
 */
public class DbAdmin {
    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 2) {
            throw new IllegalArgumentException("usage: DbAdmin <drop|create|reset|copy|query> ...");
        }
        String host = env("DB_HOSTNAME", "localhost");
        String port = env("DB_PORT", "5432");
        String user = env("DB_USERNAME", "root");
        String password = env("DB_PASSWORD", "test1234");
        String base = "jdbc:postgresql://" + host + ":" + port + "/";
        String action = args[0];
        if ("drop".equals(action)) {
            try (Connection c = DriverManager.getConnection(base + "postgres", user, password);
                    Statement s = c.createStatement()) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + args[1] + "' AND pid <> pg_backend_pid()");
                s.execute("DROP DATABASE IF EXISTS \"" + args[1] + "\"");
            }
            return;
        }
        if ("create".equals(action)) {
            try (Connection c = DriverManager.getConnection(base + "postgres", user, password);
                    Statement s = c.createStatement()) {
                s.execute("CREATE DATABASE \"" + args[1] + "\"");
            }
            return;
        }
        if ("reset".equals(action)) {
            try (Connection c = DriverManager.getConnection(base + "postgres", user, password);
                    Statement s = c.createStatement()) {
                for (int i = 1; i < args.length; i++) {
                    String db = args[i];
                    s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                            + " WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                    s.execute("DROP DATABASE IF EXISTS \"" + db + "\"");
                    s.execute("CREATE DATABASE \"" + db + "\"");
                }
            }
            return;
        }
        if (("copy".equals(action) || "copy-keep-duty".equals(action)) && args.length >= 3) {
            boolean keepDuty = "copy-keep-duty".equals(action);
            String src = args[1];
            try (Connection c = DriverManager.getConnection(base + "postgres", user, password);
                    Statement s = c.createStatement()) {
                s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                        + " WHERE datname = '" + src + "' AND pid <> pg_backend_pid()");
                for (int i = 2; i < args.length; i++) {
                    String dst = args[i];
                    if (dst.equals(src)) {
                        continue;
                    }
                    // The local validator duty guard records THIS key's own
                    // last signed vote. A stage-6 template copy from another
                    // validator's database must not overwrite that local
                    // safety record with the source validator's key, or the
                    // restored node would treat its own prior vote as missing
                    // and sign a conflicting same-target vote for the cloned
                    // branch. Preserve the destination's own duty rows.
                    java.util.List<Object[]> dutyRows = new java.util.ArrayList<>();
                    if (keepDuty) {
                        try (Connection d = DriverManager.getConnection(base + dst, user, password);
                                PreparedStatement ps = d.prepareStatement(
                                        "SELECT service, key, value, service_key_md5 FROM pos_state WHERE service = 'duty'");
                                ResultSet rs = ps.executeQuery()) {
                            while (rs.next()) {
                                dutyRows.add(new Object[] { rs.getString(1), rs.getString(2),
                                        rs.getBytes(3), rs.getString(4) });
                            }
                        }
                    }
                    s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity"
                            + " WHERE datname = '" + dst + "' AND pid <> pg_backend_pid()");
                    s.execute("DROP DATABASE IF EXISTS \"" + dst + "\"");
                    s.execute("CREATE DATABASE \"" + dst + "\" WITH TEMPLATE \"" + src + "\"");
                    if (keepDuty) {
                        try (Connection d = DriverManager.getConnection(base + dst, user, password);
                                Statement ds = d.createStatement()) {
                            // Always clear the template's duty rows first. If the
                            // destination had no duty rows of its own (for
                            // example a validator that had not signed yet), the
                            // source's legacy `attested` row would otherwise be
                            // left behind under this key's database and the
                            // fail-closed legacy-migration guard would refuse
                            // every signature.
                            ds.execute("DELETE FROM pos_state WHERE service = 'duty'");
                            if (!dutyRows.isEmpty()) {
                                try (PreparedStatement ins = d.prepareStatement(
                                        "INSERT INTO pos_state (service, key, value, service_key_md5) VALUES (?, ?, ?, ?)")) {
                                    for (Object[] row : dutyRows) {
                                        ins.setString(1, (String) row[0]);
                                        ins.setString(2, (String) row[1]);
                                        if (row[2] == null) {
                                            ins.setNull(3, java.sql.Types.VARBINARY);
                                        } else {
                                            ins.setBytes(3, (byte[]) row[2]);
                                        }
                                        ins.setObject(4, java.util.UUID.fromString((String) row[3]));
                                        ins.addBatch();
                                    }
                                    ins.executeBatch();
                                }
                            }
                        }
                    }
                }
            }
            return;
        }
        if ("query".equals(action) && args.length >= 3) {
            try (Connection c = DriverManager.getConnection(base + args[1], user, password);
                    Statement s = c.createStatement();
                    ResultSet rs = s.executeQuery(args[2])) {
                ResultSetMetaData md = rs.getMetaData();
                int cols = md.getColumnCount();
                for (int i = 1; i <= cols; i++) {
                    if (i > 1) {
                        System.out.print("\t");
                    }
                    System.out.print(md.getColumnLabel(i));
                }
                System.out.println();
                while (rs.next()) {
                    for (int i = 1; i <= cols; i++) {
                        if (i > 1) {
                            System.out.print("\t");
                        }
                        System.out.print(rs.getString(i));
                    }
                    System.out.println();
                }
            }
            return;
        }
        throw new IllegalArgumentException("unknown DbAdmin action: " + String.join(" ", args));
    }
}
