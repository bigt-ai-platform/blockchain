package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * 2026-12-26 review: consensus verdicts must derive from chain facts. This
 * call-site audit keeps the per-process finalized-checkpoint map accessor and
 * the mutable per-hash confirmed flag out of the service packages, allowing the
 * map accessor only inside CasperService's startup/display internals.
 */
class ConsensusFinalitySourceAuditTest {

    private static final Pattern NO_ARG_FINALIZED =
            Pattern.compile("getLastFinalizedCheckpoint\\s*\\(\\s*\\)");

    @Test
    void consensusPackagesDoNotReadTheInMemoryFinalizedMapOrConfirmedFlag() throws IOException {
        Path root = Path.of(System.getProperty("user.dir"), "src", "main", "java",
                "net", "bigtai", "server");
        assertTrue(Files.isDirectory(root), "service source root must exist: " + root);
        List<String> mapViolations = new ArrayList<>();
        List<String> confirmedViolations = new ArrayList<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                String source = Files.readString(file, StandardCharsets.UTF_8);
                String name = file.getFileName().toString();
                if (!"CasperService.java".equals(name)) {
                    Matcher m = NO_ARG_FINALIZED.matcher(source);
                    while (m.find()) {
                        mapViolations.add(name + ": no-arg getLastFinalizedCheckpoint()");
                    }
                }
                if (source.contains(".getRewardConfirmed(")) {
                    confirmedViolations.add(name + ": getRewardConfirmed(");
                }
            }
        }
        assertTrue(mapViolations.isEmpty(),
                "consensus packages must not read the in-memory finalized map: " + mapViolations);
        assertTrue(confirmedViolations.isEmpty(),
                "consensus packages must not read the mutable per-hash confirmed flag: "
                        + confirmedViolations);
    }
}
