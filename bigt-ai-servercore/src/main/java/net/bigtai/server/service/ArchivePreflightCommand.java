package net.bigtai.server.service;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;

import net.bigtai.params.MainNetParams;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.PostgreSQLFullBlockStore;

/**
 * Operator command path for the R10 archive preflight artifact.
 *
 * <p>Usage:
 * <pre>
 *   write &lt;output-path&gt; &lt;floor-chainlength|node&gt;
 *   downgrade &lt;approval-reference&gt; &lt;output-path&gt;
 *   read &lt;input-path&gt;
 * </pre>
 * The database connection comes from {@code DB_HOSTNAME}, {@code DB_PORT},
 * {@code DB_USERNAME}, {@code DB_PASSWORD}, {@code DB_NAME}; network
 * parameters are selected with {@code BIGT_NETWORK=test|mainnet} (mainnet by
 * default). Writes are intended for a full/archive node; a pruned node uses
 * {@code downgrade} with an explicit operator approval reference.</p>
 */
public final class ArchivePreflightCommand {

    private ArchivePreflightCommand() {
    }

    public static void main(String[] args) {
        int exit = run(args);
        if (exit != 0) {
            System.exit(exit);
        }
    }

    static int run(String[] args) {
        if (args == null || args.length == 0) {
            usage();
            return 2;
        }
        try {
            switch (args[0]) {
                case "read": {
                    if (args.length != 2) {
                        usage();
                        return 2;
                    }
                    ArchivePreflightReport report =
                            ConsensusHistoryPreflightPolicy.readArchiveReport(Path.of(args[1]));
                    System.out.println(report.encode());
                    return 0;
                }
                case "write": {
                    if (args.length != 3) {
                        usage();
                        return 2;
                    }
                    Path output = Path.of(args[1]);
                    ArchivePreflightReport report;
                    Connection connection = connect();
                    PostgreSQLFullBlockStore store =
                            new PostgreSQLFullBlockStore(parameters(), connection);
                    try {
                        if ("node".equalsIgnoreCase(args[2])) {
                            report = ConsensusHistoryPreflightPolicy.writeArchiveReport(
                                    store, parameters(), output);
                        } else {
                            report = ConsensusHistoryPreflightPolicy.writeArchiveReport(
                                    store, parameters(), Long.parseLong(args[2]), output);
                        }
                    } finally {
                        try {
                            store.close();
                        } finally {
                            connection.close();
                        }
                    }
                    System.out.println("wrote archive preflight report " + output
                            + " (" + report.coveredBlockCount() + " blocks below floor "
                            + report.floorChainlength() + ")");
                    return 0;
                }
                case "downgrade": {
                    if (args.length != 3) {
                        usage();
                        return 2;
                    }
                    Path output = Path.of(args[2]);
                    ArchivePreflightReport report;
                    Connection connection = connect();
                    PostgreSQLFullBlockStore store =
                            new PostgreSQLFullBlockStore(parameters(), connection);
                    try {
                        report = ConsensusHistoryPreflightPolicy.writeDowngradeArtifact(
                                store, parameters(), args[1], output);
                    } finally {
                        try {
                            store.close();
                        } finally {
                            connection.close();
                        }
                    }
                    System.out.println("wrote operator downgrade artifact " + output
                            + " (approval=" + report.approvalReference() + ", floor="
                            + report.floorChainlength() + ")");
                    return 0;
                }
                default:
                    usage();
                    return 2;
            }
        } catch (Exception e) {
            System.err.println("archive preflight command failed: " + e.getMessage());
            return 2;
        }
    }

    private static NetworkParameters parameters() {
        return "test".equalsIgnoreCase(System.getenv("BIGT_NETWORK"))
                ? TestParams.get() : MainNetParams.get();
    }

    private static Connection connect() throws Exception {
        String host = env("DB_HOSTNAME", "localhost");
        String port = env("DB_PORT", "5432");
        String database = env("DB_NAME", "bigtangle");
        String user = env("DB_USERNAME", "root");
        String password = env("DB_PASSWORD", "test1234");
        return DriverManager.getConnection(
                "jdbc:postgresql://" + host + ":" + port + "/" + database, user, password);
    }

    private static String env(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static void usage() {
        System.err.println("usage: ArchivePreflightCommand "
                + "write <output-path> <floor-chainlength|node> | "
                + "downgrade <approval-reference> <output-path> | "
                + "read <input-path>");
    }
}
