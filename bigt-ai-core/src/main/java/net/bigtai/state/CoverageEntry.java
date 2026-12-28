package net.bigtai.state;

import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;

/**
 * One canonical entry of the A.13 state-coverage manifest.
 *
 * @param kind 1 table, 2 service, 3 synthetic, 4 prefix
 * @param classCode 1 Include, 2 Derived-recompute, 3 Node-local, 4 Drop, 5 Mixed
 * @param windowPolicy 0 full-state, 1 R15-windowed, 2 not-in-root,
 *        3 mixed (A.4/A.7), 4 artifact-metadata, 5 partial-window
 */
public record CoverageEntry(int kind, String name, int classCode, String namespace, String module,
        String domainTag, int windowPolicy, String keyEncoding, String valueEncoding,
        String atCPredicate, List<String> keyColumns, List<String> includedColumns,
        List<String> excludedColumns, List<String> prefixes) {

    public static final int KIND_TABLE = 1;
    public static final int KIND_SERVICE = 2;
    public static final int KIND_SYNTHETIC = 3;
    public static final int KIND_PREFIX = 4;

    public static final int CLASS_INCLUDE = 1;
    public static final int CLASS_DERIVED = 2;
    public static final int CLASS_NODE_LOCAL = 3;
    public static final int CLASS_DROP = 4;
    public static final int CLASS_MIXED = 5;

    public static final int WINDOW_FULL_STATE = 0;
    public static final int WINDOW_R15 = 1;
    public static final int WINDOW_NOT_IN_ROOT = 2;
    public static final int WINDOW_MIXED = 3;
    public static final int WINDOW_ARTIFACT_METADATA = 4;
    public static final int WINDOW_PARTIAL = 5;

    /** A.13 order: (u8 kind, UTF-8 name bytes unsigned). */
    public static final Comparator<CoverageEntry> ORDER = (a, b) -> {
        int k = Integer.compare(a.kind, b.kind);
        if (k != 0) {
            return k;
        }
        return StateCodec.compareUnsigned(a.name.getBytes(StandardCharsets.UTF_8),
                b.name.getBytes(StandardCharsets.UTF_8));
    };

    public CoverageEntry {
        keyColumns = List.copyOf(keyColumns);
        includedColumns = List.copyOf(includedColumns);
        excludedColumns = List.copyOf(excludedColumns);
        prefixes = List.copyOf(prefixes);
    }
}
