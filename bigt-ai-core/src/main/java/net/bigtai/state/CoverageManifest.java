package net.bigtai.state;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Canonical A.13 coverage manifest, {@code schemaVersion} composition and
 * {@code stateCoverageDigest}.
 *
 * <p>The bytes are exactly the layout in R22/A.13 and the digest is
 * {@code SHA256("BIGT-COVERAGE-V1" || coverageManifestBytes)}. Unknown kinds,
 * classes, window policies, missing namespace/domain tags, duplicate entries
 * and inconsistent prefix/column lists fail closed.</p>
 */
public final class CoverageManifest {

    public static final int VERSION = 1;
    public static final int SNAPSHOT_SCHEMA_FORMAT_VERSION = 1;
    public static final int CORE_SCHEMA_VERSION = 1;
    public static final int SETTINGS_VERSION_CODE = 8;
    public static final int MODULE_SCHEMA_SET_VERSION = 1;
    /** Baseline {@code (1 << 16) | 1}. */
    public static final int SCHEMA_VERSION =
            (SNAPSHOT_SCHEMA_FORMAT_VERSION << 16) | MODULE_SCHEMA_SET_VERSION;

    /** A.4 windowed Include tables and the exact window policy their A.8 row must carry. */
    private static final Map<String, Integer> A4_WINDOW_POLICY = Map.of(
            "blocks", CoverageEntry.WINDOW_R15,
            "txreward", CoverageEntry.WINDOW_R15,
            "spend_index", CoverageEntry.WINDOW_R15,
            "orders", CoverageEntry.WINDOW_PARTIAL,
            "outputs", CoverageEntry.WINDOW_PARTIAL);

    private static final Set<String> A4_WINDOWED_SERVICES = Set.of(
            "brfact", "posvalidators", "slotmap");

    /** ROW_HASH tables: keyColumns == includedColumns (A.13 derivation). */
    private static final Set<String> ROW_HASH_TABLES = Set.of(
            "matching", "multisignaddress", "paymultisignaddress", "userdata");

    private final int schemaVersion;
    private final int snapshotSchemaFormatVersion;
    private final int coreSchemaVersion;
    private final int settingsVersionCode;
    private final int moduleSetVersion;
    private final TreeMap<String, Integer> moduleVersions;
    private final List<CoverageEntry> entries;

    private CoverageManifest(int schemaVersion, int snapshotSchemaFormatVersion,
            int coreSchemaVersion, int settingsVersionCode, int moduleSetVersion,
            Map<String, Integer> moduleVersions, List<CoverageEntry> entries) {
        this.schemaVersion = schemaVersion;
        this.snapshotSchemaFormatVersion = snapshotSchemaFormatVersion;
        this.coreSchemaVersion = coreSchemaVersion;
        this.settingsVersionCode = settingsVersionCode;
        this.moduleSetVersion = moduleSetVersion;
        this.moduleVersions = new TreeMap<>(moduleVersions);
        List<CoverageEntry> sorted = new ArrayList<>(entries);
        sorted.sort(CoverageEntry.ORDER);
        this.entries = List.copyOf(sorted);
        validate();
    }

    /** Builds a manifest with the baseline version fields. */
    public static CoverageManifest of(Map<String, Integer> moduleVersions,
            List<CoverageEntry> entries) {
        return new CoverageManifest(SCHEMA_VERSION, SNAPSHOT_SCHEMA_FORMAT_VERSION,
                CORE_SCHEMA_VERSION, SETTINGS_VERSION_CODE, MODULE_SCHEMA_SET_VERSION,
                moduleVersions, entries);
    }

    /** Builds a manifest with explicit version fields (fixture use). */
    public static CoverageManifest of(int schemaVersion, Map<String, Integer> moduleVersions,
            List<CoverageEntry> entries) {
        int format = schemaVersion >>> 16;
        int setVersion = schemaVersion & 0xFFFF;
        if (format != SNAPSHOT_SCHEMA_FORMAT_VERSION || setVersion != MODULE_SCHEMA_SET_VERSION) {
            throw new StateCodec.MalformedEncodingException(
                    "unsupported schemaVersion 0x" + Integer.toHexString(schemaVersion));
        }
        return new CoverageManifest(schemaVersion, format, CORE_SCHEMA_VERSION,
                SETTINGS_VERSION_CODE, setVersion, moduleVersions, entries);
    }

    /**
     * Baseline full-chain manifest: every A.8/A.13 entry (tables, services,
     * synthetics and derived kind-4 prefixes) with the compiled module version
     * map supplied by the caller.
     */
    public static CoverageManifest baseline(Map<String, Integer> moduleVersions) {
        return of(moduleVersions, CoverageEntries.allEntries());
    }

    public int schemaVersion() {
        return schemaVersion;
    }

    public int moduleSetVersion() {
        return moduleSetVersion;
    }

    public Map<String, Integer> moduleVersions() {
        return Collections.unmodifiableMap(moduleVersions);
    }

    public List<CoverageEntry> entries() {
        return entries;
    }

    /** Exact canonical {@code coverageManifestBytes} (A.13). */
    public byte[] canonicalBytes() {
        StateCodec.Writer w = new StateCodec.Writer();
        w.u16(VERSION);
        w.u32(schemaVersion);
        w.u16(snapshotSchemaFormatVersion);
        w.u16(coreSchemaVersion);
        w.u16(settingsVersionCode);
        w.u32(moduleSetVersion);
        w.u32(moduleVersions.size());
        for (Map.Entry<String, Integer> m : moduleVersions.entrySet()) {
            w.str(m.getKey());
            w.u32(m.getValue());
        }
        w.u32(entries.size());
        for (CoverageEntry e : entries) {
            w.u8(e.kind());
            w.str(e.name());
            w.u8(e.classCode());
            w.str(e.namespace());
            w.str(e.module());
            w.str(e.domainTag());
            w.u8(e.windowPolicy());
            w.str(e.keyEncoding());
            w.str(e.valueEncoding());
            w.str(e.atCPredicate());
            w.strList(e.keyColumns());
            w.strList(e.includedColumns());
            w.strList(e.excludedColumns());
            w.strList(e.prefixes());
        }
        return w.toBytes();
    }

    public byte[] stateCoverageDigest() {
        return StateCodec.domainHash("BIGT-COVERAGE-V1", canonicalBytes());
    }

    public String stateCoverageDigestHex() {
        return java.util.HexFormat.of().formatHex(stateCoverageDigest());
    }

    /** Parses and validates canonical manifest bytes. */
    public static CoverageManifest decode(byte[] bytes) {
        StateCodec.Reader r = new StateCodec.Reader(bytes);
        int version = r.u16();
        if (version != VERSION) {
            throw new StateCodec.MalformedEncodingException("unsupported coverage version " + version);
        }
        int schemaVersion = (int) r.u32();
        int format = r.u16();
        int core = r.u16();
        int settings = r.u16();
        int moduleSet = (int) r.u32();
        int moduleCount = checkCount(r.u32());
        Map<String, Integer> modules = new TreeMap<>();
        for (int i = 0; i < moduleCount; i++) {
            String name = r.str();
            int ver = (int) r.u32();
            if (modules.put(name, ver) != null) {
                throw new StateCodec.MalformedEncodingException("duplicate module " + name);
            }
        }
        int entryCount = checkCount(r.u32());
        List<CoverageEntry> entries = new ArrayList<>(entryCount);
        for (int i = 0; i < entryCount; i++) {
            entries.add(new CoverageEntry(r.u8(), r.str(), r.u8(), r.str(), r.str(), r.str(), r.u8(),
                    r.str(), r.str(), r.str(), r.strList(), r.strList(), r.strList(), r.strList()));
        }
        r.requireFinished();
        if (schemaVersion != ((format << 16) | moduleSet)) {
            throw new StateCodec.MalformedEncodingException("schemaVersion composition mismatch");
        }
        if (core != CORE_SCHEMA_VERSION || settings != SETTINGS_VERSION_CODE
                || format != SNAPSHOT_SCHEMA_FORMAT_VERSION) {
            throw new StateCodec.MalformedEncodingException("unsupported local format version");
        }
        return new CoverageManifest(schemaVersion, format, core, settings, moduleSet, modules, entries);
    }

    /** All structural, map, prefix and window/column consistency rules (A.13). */
    private void validate() {
        if (snapshotSchemaFormatVersion != SNAPSHOT_SCHEMA_FORMAT_VERSION
                || coreSchemaVersion != CORE_SCHEMA_VERSION
                || settingsVersionCode != SETTINGS_VERSION_CODE) {
            throw new StateCodec.MalformedEncodingException("unsupported manifest format version");
        }
        if (schemaVersion != ((snapshotSchemaFormatVersion << 16) | moduleSetVersion)) {
            throw new StateCodec.MalformedEncodingException("schemaVersion composition mismatch");
        }
        for (Map.Entry<String, Integer> m : moduleVersions.entrySet()) {
            if (m.getKey() == null || m.getKey().isEmpty()) {
                throw new StateCodec.MalformedEncodingException("empty module name");
            }
            if (m.getValue() == null || m.getValue() < 1) {
                throw new StateCodec.MalformedEncodingException("unknown module version for " + m.getKey());
            }
        }
        Map<String, CoverageEntry> byKey = new java.util.HashMap<>();
        Map<String, CoverageEntry> services = new java.util.HashMap<>();
        Map<String, CoverageEntry> prefixesByParent = new java.util.HashMap<>();
        Set<String> domainsByKind = new HashSet<>();
        for (CoverageEntry e : entries) {
            if (e.kind() < CoverageEntry.KIND_TABLE || e.kind() > CoverageEntry.KIND_PREFIX) {
                throw new StateCodec.MalformedEncodingException("unknown entry kind " + e.kind());
            }
            if (e.name() == null || e.name().isEmpty()) {
                throw new StateCodec.MalformedEncodingException("empty entry name");
            }
            if (e.classCode() < 1 || e.classCode() > 5) {
                throw new StateCodec.MalformedEncodingException("unknown class " + e.classCode());
            }
            if (e.windowPolicy() < 0 || e.windowPolicy() > 5) {
                throw new StateCodec.MalformedEncodingException("unknown window policy "
                        + e.windowPolicy());
            }
            if (e.namespace() == null || e.namespace().isEmpty()
                    || e.module() == null || e.module().isEmpty()
                    || e.domainTag() == null || e.domainTag().isEmpty()
                    || e.keyEncoding() == null || e.keyEncoding().isEmpty()
                    || e.valueEncoding() == null || e.valueEncoding().isEmpty()
                    || e.atCPredicate() == null || e.atCPredicate().isEmpty()) {
                throw new StateCodec.MalformedEncodingException("entry missing namespace/module/domain/label: "
                        + e.name());
            }
            if (byKey.put(e.kind() + ":" + e.name(), e) != null) {
                throw new StateCodec.MalformedEncodingException("duplicate entry "
                        + e.kind() + ":" + e.name());
            }
            if (e.kind() == CoverageEntry.KIND_PREFIX) {
                if (e.classCode() == CoverageEntry.CLASS_MIXED
                        || e.windowPolicy() == CoverageEntry.WINDOW_MIXED) {
                    throw new StateCodec.MalformedEncodingException("prefix entry must be concrete: "
                            + e.name());
                }
                if (!e.keyColumns().isEmpty() || !e.includedColumns().isEmpty()
                        || !e.excludedColumns().isEmpty() || !e.prefixes().isEmpty()) {
                    throw new StateCodec.MalformedEncodingException("prefix entry has column lists: "
                            + e.name());
                }
            }
            if (e.kind() == CoverageEntry.KIND_SYNTHETIC
                    && (!e.keyColumns().isEmpty() || !e.includedColumns().isEmpty()
                            || !e.excludedColumns().isEmpty() || !e.prefixes().isEmpty())) {
                throw new StateCodec.MalformedEncodingException("synthetic entry has column lists: "
                        + e.name());
            }
            if (e.kind() == CoverageEntry.KIND_SERVICE) {
                if (!List.of("key").equals(e.keyColumns())
                        || !e.includedColumns().isEmpty() || !e.excludedColumns().isEmpty()) {
                    throw new StateCodec.MalformedEncodingException("service keyColumns must be [key]: "
                            + e.name());
                }
                services.put(e.name(), e);
                if (!e.prefixes().equals(sortedCopy(e.prefixes()))) {
                    throw new StateCodec.MalformedEncodingException("service prefixes not sorted: "
                            + e.name());
                }
            }
            validateTableColumns(e);
            validateWindowPolicy(e);
            if (e.kind() == CoverageEntry.KIND_SERVICE && e.classCode() == CoverageEntry.CLASS_MIXED
                    && e.windowPolicy() != CoverageEntry.WINDOW_MIXED) {
                throw new StateCodec.MalformedEncodingException("Mixed service must be mixed window: "
                        + e.name());
            }
            if (e.kind() != CoverageEntry.KIND_PREFIX && !businessDomainUnique(domainsByKind, e)) {
                throw new StateCodec.MalformedEncodingException("duplicate domain tag "
                        + e.domainTag());
            }
            if (e.kind() == CoverageEntry.KIND_PREFIX) {
                int slash = e.name().indexOf('/');
                if (slash <= 0 || slash == e.name().length() - 1) {
                    throw new StateCodec.MalformedEncodingException("malformed prefix name " + e.name());
                }
                String parent = e.name().substring(0, slash);
                String suffix = e.name().substring(slash + 1);
                CoverageEntry svc = services.get(parent);
                if (svc == null) {
                    throw new StateCodec.MalformedEncodingException("prefix without parent " + e.name());
                }
                if (!svc.prefixes().contains(suffix)) {
                    throw new StateCodec.MalformedEncodingException("prefix not declared by service "
                            + e.name());
                }
                if (!svc.namespace().equals(e.namespace()) || !svc.module().equals(e.module())
                        || !svc.domainTag().equals(e.domainTag())
                        || !svc.keyEncoding().equals(e.keyEncoding())
                        || !svc.valueEncoding().equals(e.valueEncoding())
                        || !svc.atCPredicate().equals(e.atCPredicate())) {
                    throw new StateCodec.MalformedEncodingException("prefix does not inherit parent fields "
                            + e.name());
                }
                if (prefixesByParent.put(e.name(), e) != null) {
                    throw new StateCodec.MalformedEncodingException("duplicate prefix " + e.name());
                }
            }
        }
        // Every service prefix must have exactly one kind-4 child and its
        // sorted suffix list must equal the service's prefixes list.
        for (CoverageEntry svc : services.values()) {
            List<String> children = new ArrayList<>();
            for (CoverageEntry e : entries) {
                if (e.kind() == CoverageEntry.KIND_PREFIX && e.name().startsWith(svc.name() + "/")) {
                    children.add(e.name().substring(svc.name().length() + 1));
                }
            }
            Collections.sort(children);
            if (!children.equals(svc.prefixes())) {
                throw new StateCodec.MalformedEncodingException("service prefixes/children mismatch: "
                        + svc.name());
            }
        }
    }

    private static void validateTableColumns(CoverageEntry e) {
        if (e.kind() != CoverageEntry.KIND_TABLE) {
            return;
        }
        if (e.classCode() != CoverageEntry.CLASS_INCLUDE) {
            return;
        }
        if (!e.prefixes().isEmpty()) {
            throw new StateCodec.MalformedEncodingException("table entry has prefixes: " + e.name());
        }
        boolean rowHash = ROW_HASH_TABLES.contains(e.name());
        if (rowHash && !e.keyColumns().equals(e.includedColumns())) {
            throw new StateCodec.MalformedEncodingException("ROW_HASH keyColumns must equal includedColumns: "
                    + e.name());
        }
        Set<String> seen = new HashSet<>();
        for (String c : e.keyColumns()) {
            if (!seen.add(c)) {
                throw new StateCodec.MalformedEncodingException("duplicate column " + c + " in " + e.name());
            }
        }
        if (!rowHash) {
            for (String c : e.includedColumns()) {
                if (!seen.add(c)) {
                    throw new StateCodec.MalformedEncodingException("column " + c + " is classified twice in "
                            + e.name());
                }
            }
        }
        for (String c : e.excludedColumns()) {
            if (!seen.add(c)) {
                throw new StateCodec.MalformedEncodingException("column " + c + " classified twice in "
                        + e.name());
            }
        }
        if (e.name().equals("pos_state")) {
            if (!e.keyColumns().equals(List.of("service", "key"))
                    || !e.includedColumns().equals(List.of("value"))
                    || !e.excludedColumns().equals(List.of("id", "service_key_md5"))) {
                throw new StateCodec.MalformedEncodingException("pos_state container classification drift");
            }
        }
        if (e.name().equals("matching") && e.includedColumns().size() != 8) {
            throw new StateCodec.MalformedEncodingException("matching included columns drifted");
        }
        if (e.name().equals("blocks") && !List.of("slot").equals(
                e.includedColumns().subList(e.includedColumns().size() - 1, e.includedColumns().size()))) {
            throw new StateCodec.MalformedEncodingException("blocks must carry the retained slot column");
        }
    }

    private static boolean businessDomainUnique(Set<String> seen, CoverageEntry e) {
        // Domain tags are unique per kind. Tables, synthetics and synthetic
        // lookback entries use distinct tags; services use pos_state:<service>.
        return seen.add(e.kind() + ":" + e.domainTag());
    }

    private static void validateWindowPolicy(CoverageEntry e) {
        if (e.kind() == CoverageEntry.KIND_TABLE) {
            Integer expected = A4_WINDOW_POLICY.get(e.name());
            if (expected != null && e.windowPolicy() != expected) {
                throw new StateCodec.MalformedEncodingException("window policy mismatch for " + e.name()
                        + ": expected " + expected + " got " + e.windowPolicy());
            }
            if (e.name().equals("pos_state")) {
                if (e.classCode() != CoverageEntry.CLASS_INCLUDE
                        || e.windowPolicy() != CoverageEntry.WINDOW_MIXED) {
                    throw new StateCodec.MalformedEncodingException(
                            "pos_state container must be Include/mixed");
                }
            }
        }
        if (e.kind() == CoverageEntry.KIND_SERVICE && A4_WINDOWED_SERVICES.contains(e.name())
                && e.windowPolicy() != CoverageEntry.WINDOW_R15) {
            throw new StateCodec.MalformedEncodingException("window policy mismatch for service "
                    + e.name());
        }
        if (e.windowPolicy() == CoverageEntry.WINDOW_ARTIFACT_METADATA
                && e.kind() != CoverageEntry.KIND_SYNTHETIC) {
            throw new StateCodec.MalformedEncodingException("artifact-metadata only for manifest entry");
        }
        if (e.windowPolicy() == CoverageEntry.WINDOW_MIXED
                && e.classCode() != CoverageEntry.CLASS_MIXED
                && !(e.kind() == CoverageEntry.KIND_TABLE && e.name().equals("pos_state"))) {
            throw new StateCodec.MalformedEncodingException("mixed window without mixed class: "
                    + e.name());
        }
        if (e.windowPolicy() == CoverageEntry.WINDOW_NOT_IN_ROOT
                && e.classCode() == CoverageEntry.CLASS_INCLUDE) {
            throw new StateCodec.MalformedEncodingException("Include entry cannot be not-in-root: "
                    + e.name());
        }
        if (e.windowPolicy() == CoverageEntry.WINDOW_FULL_STATE
                && e.classCode() != CoverageEntry.CLASS_INCLUDE) {
            throw new StateCodec.MalformedEncodingException("full-state must be Include: " + e.name());
        }
    }

    private static List<String> sortedCopy(List<String> in) {
        List<String> copy = new ArrayList<>(in);
        copy.sort((a, b) -> StateCodec.compareUnsigned(a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)));
        return copy;
    }

    private static int checkCount(long count) {
        if (count < 0 || count > 100_000) {
            throw new StateCodec.MalformedEncodingException("manifest count out of range " + count);
        }
        return (int) count;
    }
}
