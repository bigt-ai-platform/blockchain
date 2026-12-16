import java.sql.*;
public class DbTool {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) throw new IllegalArgumentException("usage: DbTool <reset|exec|query> ...");
        String host = System.getenv().getOrDefault("DB_HOSTNAME", "localhost");
        String port = System.getenv().getOrDefault("DB_PORT", "5432");
        String user = System.getenv().getOrDefault("DB_USERNAME", "root");
        String password = System.getenv().getOrDefault("DB_PASSWORD", "test1234");
        String base = "jdbc:postgresql://" + host + ":" + port + "/";
        if (args[0].equals("reset")) {
            try (Connection c = DriverManager.getConnection(base + "postgres", user, password);
                 Statement s = c.createStatement()) {
                for (int i = 1; i < args.length; i++) {
                    String db = args[i];
                    s.execute("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '" + db + "' AND pid <> pg_backend_pid()");
                    s.execute("DROP DATABASE IF EXISTS \"" + db + "\"");
                    s.execute("CREATE DATABASE \"" + db + "\"");
                }
            }
            return;
        }
        if (args[0].equals("exec")) {
            String db = args[1];
            String sql = args[2];
            try (Connection c = DriverManager.getConnection(base + db, user, password);
                 Statement s = c.createStatement()) {
                s.execute(sql);
            }
            return;
        }
        if (args[0].equals("query")) {
            String db = args[1];
            String sql = args[2];
            try (Connection c = DriverManager.getConnection(base + db, user, password);
                 Statement s = c.createStatement();
                 ResultSet rs = s.executeQuery(sql)) {
                ResultSetMetaData md = rs.getMetaData();
                int cols = md.getColumnCount();
                for (int i = 1; i <= cols; i++) {
                    if (i > 1) System.out.print("\t");
                    System.out.print(md.getColumnLabel(i));
                }
                System.out.println();
                while (rs.next()) {
                    for (int i = 1; i <= cols; i++) {
                        if (i > 1) System.out.print("\t");
                        String v = rs.getString(i);
                        System.out.print(v == null ? "" : v);
                    }
                    System.out.println();
                }
            }
            return;
        }
        throw new IllegalArgumentException("unknown action " + args[0]);
    }
}
