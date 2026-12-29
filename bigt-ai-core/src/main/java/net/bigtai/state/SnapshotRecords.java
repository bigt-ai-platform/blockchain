package net.bigtai.state;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import net.bigtai.state.StateCodec.MalformedEncodingException;
import net.bigtai.state.StateCodec.Reader;
import net.bigtai.state.StateCodec.Writer;

/**
 * Canonical byte codecs and line formats for the A.10 snapshot-floor records,
 * the R17 V|2 floor terminator, staging hashes and the state root. Fixed
 * 32-byte hashes are written raw (no length prefix); strings and byte strings
 * are u32 length-prefixed; every parser rejects trailing bytes.
 */
public final class SnapshotRecords {

    private SnapshotRecords() {
    }

    /** The all-zero 32-byte hash. */
    public static final byte[] ZERO_HASH = new byte[32];

    private static final int VALUE_VERSION = 1;

    // ------------------------------------------------------------------
    // Shared hashing helpers (§4.2)
    // ------------------------------------------------------------------

    /** {@code namespaceHash = SHA256(0x01 || namespace UTF-8)}. */
    public static byte[] namespaceHash(String namespace) {
        if (namespace == null) {
            throw new MalformedEncodingException("namespace is required");
        }
        return StateCodec.sha256(new byte[] { 0x01 },
                namespace.getBytes(StandardCharsets.UTF_8));
    }

    /** {@code keyHash = SHA256(0x02 || namespaceHash || keyMaterial)}. */
    public static byte[] floorKeyHash(String namespace, byte[] keyMaterial) {
        if (keyMaterial == null) {
            throw new MalformedEncodingException("keyMaterial is required");
        }
        return StateCodec.sha256(new byte[] { 0x02 }, namespaceHash(namespace), keyMaterial);
    }

    /** Validates R19 key material {@code u16(len(domainTag)) || domainTag || keyBytes}. */
    public static void validateKeyMaterial(byte[] keyMaterial) {
        if (keyMaterial == null) {
            throw new MalformedEncodingException("keyMaterial is required");
        }
        if (keyMaterial.length > SnapshotConstants.MAX_KEY_MATERIAL_BYTES) {
            throw new MalformedEncodingException("keyMaterial too large: " + keyMaterial.length);
        }
        if (keyMaterial.length < 2) {
            throw new MalformedEncodingException("keyMaterial truncated");
        }
        int tagLen = ((keyMaterial[0] & 0xFF) << 8) | (keyMaterial[1] & 0xFF);
        if (tagLen == 0) {
            throw new MalformedEncodingException("empty domain tag");
        }
        if (2 + tagLen > keyMaterial.length) {
            throw new MalformedEncodingException(
                    "domain tag length " + tagLen + " exceeds keyMaterial " + keyMaterial.length);
        }
    }

    /**
     * {@code stateRoot = SHA256("BIGT-STATE-V1" || canonical ordered
     * (str(moduleName) || 32 root))} over module names sorted by UTF-8 bytes.
     */
    public static byte[] stateRoot(List<SnapshotFloor.ModuleEntry> modules) {
        if (modules == null) {
            throw new MalformedEncodingException("modules are required");
        }
        List<SnapshotFloor.ModuleEntry> sorted = new ArrayList<>(modules);
        sorted.sort((a, b) -> compareUtf8(a.name, b.name));
        for (int i = 0; i < sorted.size(); i++) {
            SnapshotFloor.ModuleEntry entry = sorted.get(i);
            if (entry == null) {
                throw new MalformedEncodingException("null module entry");
            }
            if (i > 0 && compareUtf8(sorted.get(i - 1).name, entry.name) == 0) {
                throw new MalformedEncodingException("duplicate module name " + entry.name);
            }
            requireFixed32(entry.root, "module root");
        }
        Writer w = new Writer().u32(sorted.size());
        for (SnapshotFloor.ModuleEntry entry : sorted) {
            w.str(entry.name).raw(entry.root);
        }
        return StateCodec.domainHash(SnapshotConstants.STATE_ROOT_DOMAIN, w.toBytes());
    }

    /** Map-based convenience overload of {@link #stateRoot(List)}. */
    public static byte[] stateRoot(Map<String, byte[]> moduleRoots) {
        if (moduleRoots == null) {
            throw new MalformedEncodingException("module roots are required");
        }
        List<SnapshotFloor.ModuleEntry> entries = new ArrayList<>(moduleRoots.size());
        for (Map.Entry<String, byte[]> e : moduleRoots.entrySet()) {
            entries.add(new SnapshotFloor.ModuleEntry(e.getKey(), 0L, e.getValue(), ZERO_HASH, 0L, 0L));
        }
        return stateRoot(entries);
    }

    /** {@code keySetDigest = SHA256("BIGT-FLOORMEM-V1" || str(moduleName) || u64(leafCount) || keyHash_0 ...)}. */
    public static byte[] keySetDigest(String moduleName, long leafCount, List<byte[]> keyHashes) {
        if (moduleName == null) {
            throw new MalformedEncodingException("moduleName is required");
        }
        if (leafCount < 0) {
            throw new MalformedEncodingException("negative leafCount " + leafCount);
        }
        if (keyHashes == null || keyHashes.size() != leafCount) {
            throw new MalformedEncodingException("keySetDigest leafCount mismatch");
        }
        Writer w = new Writer().str(moduleName).u64(leafCount);
        byte[] previous = null;
        for (byte[] keyHash : keyHashes) {
            requireFixed32(keyHash, "keyHash");
            if (previous != null && StateCodec.compareUnsigned(previous, keyHash) >= 0) {
                throw new MalformedEncodingException(
                        "keySetDigest keys must be strictly ascending unique");
            }
            w.raw(keyHash);
            previous = keyHash;
        }
        return StateCodec.domainHash(SnapshotConstants.FLOOR_MEMBERSHIP_DOMAIN, w.toBytes());
    }

    /** One staged row hash: {@code SHA256("BIGT-STAGE-ROW-V1" || str(domain) || u32(len(key)) || key || u32(len(value)) || value)}. */
    public static byte[] stageRowHash(String domain, byte[] leafKey, byte[] leafValue) {
        requireNonNull(domain, "domain");
        requireNonNull(leafKey, "leafKey");
        requireNonNull(leafValue, "leafValue");
        byte[] body = new Writer().str(domain).bytes(leafKey).bytes(leafValue).toBytes();
        return StateCodec.domainHash(SnapshotConstants.STAGE_ROW_DOMAIN, body);
    }

    /**
     * {@code stagedHash = SHA256("BIGT-STAGE-V1" || concat(staged rows sorted by
     * (domain UTF-8, leaf_key unsigned)))}, each row serialized as
     * {@code str(domain) || u32(len(leaf_key)) || leaf_key || 32 row_hash}.
     */
    public static byte[] stagedHash(List<StagedRow> rows) {
        if (rows == null) {
            throw new MalformedEncodingException("staged rows are required");
        }
        List<StagedRow> sorted = new ArrayList<>(rows);
        sorted.sort(SnapshotRecords::compareStagedRows);
        Writer w = new Writer();
        for (int i = 0; i < sorted.size(); i++) {
            StagedRow row = sorted.get(i);
            if (row == null) {
                throw new MalformedEncodingException("null staged row");
            }
            if (i > 0 && compareStagedRows(sorted.get(i - 1), row) == 0) {
                throw new MalformedEncodingException(
                        "duplicate staged row " + row.domain + "/" + hex(row.leafKey));
            }
            requireNonNull(row.domain, "domain");
            requireNonNull(row.leafKey, "leafKey");
            requireFixed32(row.rowHash, "rowHash");
            w.str(row.domain).bytes(row.leafKey).raw(row.rowHash);
        }
        return StateCodec.domainHash(SnapshotConstants.STAGE_DOMAIN, w.toBytes());
    }

    private static int compareStagedRows(StagedRow a, StagedRow b) {
        int d = compareUtf8(a.domain, b.domain);
        if (d != 0) {
            return d;
        }
        return StateCodec.compareUnsigned(a.leafKey, b.leafKey);
    }

    /** One staged snapshot row (Node-local {@code snapshot_staging} identity). */
    public static final class StagedRow {
        public final String domain;
        public final byte[] leafKey;
        public final byte[] leafValue;
        public final byte[] rowHash;

        public StagedRow(String domain, byte[] leafKey, byte[] leafValue) {
            this.domain = domain;
            this.leafKey = copy(leafKey);
            this.leafValue = copy(leafValue);
            this.rowHash = stageRowHash(domain, leafKey, leafValue);
        }

        public StagedRow(String domain, byte[] leafKey, byte[] leafValue, byte[] rowHash) {
            this.domain = domain;
            this.leafKey = copy(leafKey);
            this.leafValue = copy(leafValue);
            this.rowHash = copy(rowHash);
        }
    }

    // ------------------------------------------------------------------
    // SnapshotFloor
    // ------------------------------------------------------------------

    /** Canonical {@code snapfloor/floor} record (A.10). */
    public static final class SnapshotFloor {
        public static final int FLOOR_SOURCE_LOCAL = 0;
        public static final int FLOOR_SOURCE_SNAPSHOT = 1;
        public static final int FLAG_VERIFIED = 0x01;

        public final int version;
        public final long schemaVersion;
        public final long ruleVersion;
        public final byte[] parametersDigest;
        public final long eraId;
        public final String chainId;
        public final byte[] genesisHash;
        public final byte[] checkpointHash;
        public final long checkpointChainlength;
        public final long checkpointSlot;
        public final long checkpointEpoch;
        public final byte[] stateRoot;
        public final byte[] snapshotId;
        public final byte[] snapshotCommitment;
        public final byte[] stateCoverageDigest;
        public final List<ModuleEntry> modules;
        public final long headerAnchorChainlength;
        public final byte[] headerChainDigest;
        public final int floorSource;
        public final int flags;

        public SnapshotFloor(long schemaVersion, long ruleVersion, byte[] parametersDigest,
                long eraId, String chainId, byte[] genesisHash, byte[] checkpointHash,
                long checkpointChainlength, long checkpointSlot, long checkpointEpoch,
                byte[] stateRoot, byte[] snapshotId, byte[] snapshotCommitment,
                byte[] stateCoverageDigest, List<ModuleEntry> modules,
                long headerAnchorChainlength, byte[] headerChainDigest, int floorSource,
                int flags) {
            this.version = VALUE_VERSION;
            this.schemaVersion = schemaVersion;
            this.ruleVersion = ruleVersion;
            this.parametersDigest = copy(parametersDigest);
            this.eraId = eraId;
            this.chainId = chainId;
            this.genesisHash = copy(genesisHash);
            this.checkpointHash = copy(checkpointHash);
            this.checkpointChainlength = checkpointChainlength;
            this.checkpointSlot = checkpointSlot;
            this.checkpointEpoch = checkpointEpoch;
            this.stateRoot = copy(stateRoot);
            this.snapshotId = copy(snapshotId);
            this.snapshotCommitment = copy(snapshotCommitment);
            this.stateCoverageDigest = copy(stateCoverageDigest);
            this.modules = modules == null ? List.of() : List.copyOf(modules);
            this.headerAnchorChainlength = headerAnchorChainlength;
            this.headerChainDigest = copy(headerChainDigest);
            this.floorSource = floorSource;
            this.flags = flags;
        }

        public byte[] encode() {
            validate();
            Writer w = new Writer()
                    .u16(version)
                    .u32(schemaVersion)
                    .u32(ruleVersion)
                    .raw(parametersDigest)
                    .u64(eraId)
                    .str(chainId)
                    .raw(genesisHash)
                    .raw(checkpointHash)
                    .i64(checkpointChainlength)
                    .i64(checkpointSlot)
                    .i64(checkpointEpoch)
                    .raw(stateRoot)
                    .raw(snapshotId)
                    .raw(snapshotCommitment)
                    .raw(stateCoverageDigest);
            List<ModuleEntry> sorted = sortedModules();
            w.u32(sorted.size());
            for (ModuleEntry m : sorted) {
                w.str(m.name)
                        .u32(m.version)
                        .raw(m.root)
                        .raw(m.chunkManifestRoot)
                        .u64(m.leafCount)
                        .u64(m.chunkCount);
            }
            w.i64(headerAnchorChainlength).raw(headerChainDigest).u8(floorSource).u8(flags);
            return w.toBytes();
        }

        public static SnapshotFloor decode(byte[] bytes) {
            Reader r = new Reader(bytes);
            int version = r.u16();
            if (version != VALUE_VERSION) {
                throw new MalformedEncodingException("unsupported SnapshotFloor version " + version);
            }
            long schemaVersion = r.u32();
            long ruleVersion = r.u32();
            byte[] parametersDigest = r.raw(32);
            long eraId = r.u64();
            String chainId = r.str();
            byte[] genesisHash = r.raw(32);
            byte[] checkpointHash = r.raw(32);
            long checkpointChainlength = r.i64();
            long checkpointSlot = r.i64();
            long checkpointEpoch = r.i64();
            byte[] stateRoot = r.raw(32);
            byte[] snapshotId = r.raw(32);
            byte[] snapshotCommitment = r.raw(32);
            byte[] stateCoverageDigest = r.raw(32);
            long moduleCount = r.u32();
            if (moduleCount > r.remaining() || moduleCount > Integer.MAX_VALUE) {
                throw new MalformedEncodingException("invalid moduleCount " + moduleCount);
            }
            List<ModuleEntry> modules = new ArrayList<>((int) moduleCount);
            for (long i = 0; i < moduleCount; i++) {
                String name = r.str();
                long mVersion = r.u32();
                byte[] root = r.raw(32);
                byte[] chunkManifestRoot = r.raw(32);
                long leafCount = r.u64();
                long chunkCount = r.u64();
                modules.add(new ModuleEntry(name, mVersion, root, chunkManifestRoot,
                        leafCount, chunkCount));
            }
            long headerAnchorChainlength = r.i64();
            byte[] headerChainDigest = r.raw(32);
            int floorSource = r.u8();
            int flags = r.u8();
            r.requireFinished();
            SnapshotFloor floor = new SnapshotFloor(schemaVersion, ruleVersion, parametersDigest,
                    eraId, chainId, genesisHash, checkpointHash, checkpointChainlength,
                    checkpointSlot, checkpointEpoch, stateRoot, snapshotId, snapshotCommitment,
                    stateCoverageDigest, modules, headerAnchorChainlength, headerChainDigest,
                    floorSource, flags);
            floor.validate();
            return floor;
        }

        private void validate() {
            if (schemaVersion < 0 || schemaVersion > 0xFFFFFFFFL) {
                throw new MalformedEncodingException("schemaVersion out of u32 range");
            }
            if (ruleVersion < 0 || ruleVersion > 0xFFFFFFFFL) {
                throw new MalformedEncodingException("ruleVersion out of u32 range");
            }
            requireNonNull(chainId, "chainId");
            requireFixed32(parametersDigest, "parametersDigest");
            requireFixed32(genesisHash, "genesisHash");
            requireFixed32(checkpointHash, "checkpointHash");
            requireFixed32(stateRoot, "stateRoot");
            requireFixed32(snapshotId, "snapshotId");
            requireFixed32(snapshotCommitment, "snapshotCommitment");
            requireFixed32(stateCoverageDigest, "stateCoverageDigest");
            requireFixed32(headerChainDigest, "headerChainDigest");
            if (checkpointChainlength < 0) {
                throw new MalformedEncodingException(
                        "negative checkpointChainlength " + checkpointChainlength);
            }
            if ((flags & ~FLAG_VERIFIED) != 0) {
                throw new MalformedEncodingException("reserved SnapshotFloor flags " + flags);
            }
            if ((flags & FLAG_VERIFIED) == 0) {
                throw new MalformedEncodingException(
                        "SnapshotFloor verified/complete flag bit 0 is clear");
            }
            if (floorSource != FLOOR_SOURCE_LOCAL && floorSource != FLOOR_SOURCE_SNAPSHOT) {
                throw new MalformedEncodingException("invalid floorSource " + floorSource);
            }
            // The exact pre-window header anchor depends on the chain's
            // slotsPerEpoch, which is not part of this structural record;
            // SnapshotFloorVerifier enforces it against the verified chain
            // identity.
            if (headerAnchorChainlength < -1L
                    || headerAnchorChainlength > checkpointChainlength) {
                throw new MalformedEncodingException("headerAnchorChainlength "
                        + headerAnchorChainlength + " out of range for checkpointChainlength "
                        + checkpointChainlength);
            }
            List<ModuleEntry> sorted = sortedModules();
            for (ModuleEntry m : sorted) {
                m.validate();
            }
            boolean zeroSnapshot = isZeroHash(snapshotId) && isZeroHash(snapshotCommitment);
            if (floorSource == FLOOR_SOURCE_LOCAL) {
                if (!zeroSnapshot) {
                    throw new MalformedEncodingException(
                            "floorSource=0 requires ZERO snapshotId and snapshotCommitment");
                }
                for (ModuleEntry m : sorted) {
                    if (!isZeroHash(m.chunkManifestRoot)) {
                        throw new MalformedEncodingException(
                                "floorSource=0 requires ZERO chunkManifestRoot for " + m.name);
                    }
                    if (m.chunkCount != 0) {
                        throw new MalformedEncodingException(
                                "floorSource=0 requires chunkCount=0 for " + m.name);
                    }
                }
            } else {
                if (isZeroHash(snapshotId) || isZeroHash(snapshotCommitment)) {
                    throw new MalformedEncodingException(
                            "floorSource=1 requires non-zero snapshotId and snapshotCommitment");
                }
                for (ModuleEntry m : sorted) {
                    if (isZeroHash(m.chunkManifestRoot)) {
                        throw new MalformedEncodingException(
                                "floorSource=1 requires non-zero chunkManifestRoot for " + m.name);
                    }
                    if (m.chunkCount == 0 && m.leafCount != 0) {
                        throw new MalformedEncodingException(
                                "floorSource=1 allows chunkCount=0 only for an empty module: "
                                        + m.name);
                    }
                    if (m.leafCount == 0 && m.chunkCount != 0) {
                        throw new MalformedEncodingException(
                                "floorSource=1 module " + m.name
                                        + " has chunks but zero leaves");
                    }
                }
            }
        }

        private List<ModuleEntry> sortedModules() {
            List<ModuleEntry> sorted = new ArrayList<>(modules);
            sorted.sort((a, b) -> compareUtf8(a.name, b.name));
            for (int i = 0; i < sorted.size(); i++) {
                ModuleEntry m = sorted.get(i);
                if (m == null) {
                    throw new MalformedEncodingException("null module entry");
                }
                if (i > 0 && compareUtf8(sorted.get(i - 1).name, m.name) == 0) {
                    throw new MalformedEncodingException("duplicate module name " + m.name);
                }
            }
            return sorted;
        }

        /** One module entry of the floor's sorted module map. */
        public static final class ModuleEntry {
            public final String name;
            public final long version;
            public final byte[] root;
            public final byte[] chunkManifestRoot;
            public final long leafCount;
            public final long chunkCount;

            public ModuleEntry(String name, long version, byte[] root, byte[] chunkManifestRoot,
                    long leafCount, long chunkCount) {
                this.name = name;
                this.version = version;
                this.root = copy(root);
                this.chunkManifestRoot = copy(chunkManifestRoot);
                this.leafCount = leafCount;
                this.chunkCount = chunkCount;
            }

            void validate() {
                requireNonNull(name, "module name");
                if (name.isEmpty()) {
                    throw new MalformedEncodingException("empty module name");
                }
                if (version < 0 || version > 0xFFFFFFFFL) {
                    throw new MalformedEncodingException("module version out of u32 range");
                }
                requireFixed32(root, "module root");
                requireFixed32(chunkManifestRoot, "chunkManifestRoot");
                if (leafCount < 0 || chunkCount < 0) {
                    throw new MalformedEncodingException("negative module counts");
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // FloorMembership
    // ------------------------------------------------------------------

    /** Canonical {@code snapfloor/membership} header record (A.10). */
    public static final class FloorMembership {
        public final int version;
        public final byte[] floorStateRoot;
        public final byte[] floorCoverageDigest;
        public final long floorChainlength;
        public final List<MembershipModule> modules;

        public FloorMembership(byte[] floorStateRoot, byte[] floorCoverageDigest,
                long floorChainlength, List<MembershipModule> modules) {
            this.version = VALUE_VERSION;
            this.floorStateRoot = copy(floorStateRoot);
            this.floorCoverageDigest = copy(floorCoverageDigest);
            this.floorChainlength = floorChainlength;
            this.modules = modules == null ? List.of() : List.copyOf(modules);
        }

        public byte[] encode() {
            validate();
            List<MembershipModule> sorted = sortedModules();
            Writer w = new Writer()
                    .u16(version)
                    .raw(floorStateRoot)
                    .raw(floorCoverageDigest)
                    .i64(floorChainlength)
                    .u32(sorted.size());
            for (MembershipModule m : sorted) {
                w.str(m.moduleName)
                        .raw(m.moduleRoot)
                        .u64(m.leafCount)
                        .u64(m.imageBytes)
                        .raw(m.keySetDigest);
            }
            return w.toBytes();
        }

        public static FloorMembership decode(byte[] bytes) {
            Reader r = new Reader(bytes);
            int version = r.u16();
            if (version != VALUE_VERSION) {
                throw new MalformedEncodingException(
                        "unsupported FloorMembership version " + version);
            }
            byte[] floorStateRoot = r.raw(32);
            byte[] floorCoverageDigest = r.raw(32);
            long floorChainlength = r.i64();
            long moduleCount = r.u32();
            if (moduleCount > r.remaining() || moduleCount > Integer.MAX_VALUE) {
                throw new MalformedEncodingException("invalid moduleCount " + moduleCount);
            }
            List<MembershipModule> modules = new ArrayList<>((int) moduleCount);
            for (long i = 0; i < moduleCount; i++) {
                modules.add(new MembershipModule(r.str(), r.raw(32), r.u64(), r.u64(), r.raw(32)));
            }
            r.requireFinished();
            FloorMembership membership = new FloorMembership(floorStateRoot, floorCoverageDigest,
                    floorChainlength, modules);
            membership.validate();
            return membership;
        }

        private void validate() {
            requireFixed32(floorStateRoot, "floorStateRoot");
            requireFixed32(floorCoverageDigest, "floorCoverageDigest");
            List<MembershipModule> sorted = sortedModules();
            for (MembershipModule m : sorted) {
                requireNonNull(m.moduleName, "moduleName");
                if (m.moduleName.isEmpty()) {
                    throw new MalformedEncodingException("empty module name");
                }
                requireFixed32(m.moduleRoot, "moduleRoot");
                requireFixed32(m.keySetDigest, "keySetDigest");
                if (m.leafCount < 0 || m.imageBytes < 0) {
                    throw new MalformedEncodingException("negative floor membership counts");
                }
            }
        }

        private List<MembershipModule> sortedModules() {
            List<MembershipModule> sorted = new ArrayList<>(modules);
            sorted.sort((a, b) -> compareUtf8(a.moduleName, b.moduleName));
            for (int i = 0; i < sorted.size(); i++) {
                MembershipModule m = sorted.get(i);
                if (m == null) {
                    throw new MalformedEncodingException("null membership module");
                }
                if (i > 0 && compareUtf8(sorted.get(i - 1).moduleName, m.moduleName) == 0) {
                    throw new MalformedEncodingException(
                            "duplicate membership module " + m.moduleName);
                }
            }
            return sorted;
        }

        /** One per-module entry of {@code snapfloor/membership}. */
        public static final class MembershipModule {
            public final String moduleName;
            public final byte[] moduleRoot;
            public final long leafCount;
            public final long imageBytes;
            public final byte[] keySetDigest;

            public MembershipModule(String moduleName, byte[] moduleRoot, long leafCount,
                    long imageBytes, byte[] keySetDigest) {
                this.moduleName = moduleName;
                this.moduleRoot = copy(moduleRoot);
                this.leafCount = leafCount;
                this.imageBytes = imageBytes;
                this.keySetDigest = copy(keySetDigest);
            }
        }
    }

    // ------------------------------------------------------------------
    // FloorMembershipImage
    // ------------------------------------------------------------------

    /**
     * Compact leaf-only per-module floor membership image,
     * {@code snapfloor/mtree_<moduleName>} (A.10).
     */
    public static final class FloorMembershipImage {
        public final int version;
        public final byte[] moduleRoot;
        public final long leafCount;
        public final List<ImageLeaf> leaves;

        public FloorMembershipImage(byte[] moduleRoot, long leafCount, List<ImageLeaf> leaves) {
            this.version = VALUE_VERSION;
            this.moduleRoot = copy(moduleRoot);
            this.leafCount = leafCount;
            this.leaves = leaves == null ? List.of() : List.copyOf(leaves);
        }

        public FloorMembershipImage(byte[] moduleRoot, List<ImageLeaf> leaves) {
            this(moduleRoot, leaves == null ? 0 : leaves.size(), leaves);
        }

        /** Exact linear encoded size formula {@code 42 + sum(36 + keyMaterialLen)}. */
        public static long encodedSize(List<ImageLeaf> leaves) {
            if (leaves == null) {
                throw new MalformedEncodingException("leaves are required");
            }
            long size = 42L;
            for (ImageLeaf leaf : leaves) {
                if (leaf == null || leaf.keyMaterial == null) {
                    throw new MalformedEncodingException("invalid leaf");
                }
                size += 36L + leaf.keyMaterial.length;
            }
            return size;
        }

        /** Structural canonical encoding without a namespace ordering check. */
        public byte[] encode() {
            return encodeInternal(leaves);
        }

        /**
         * Canonical encoding that sorts leaves by {@code keyHash} computed under
         * {@code namespace} and rejects duplicate keys.
         */
        public byte[] encode(String namespace) {
            validateStructure();
            List<ImageLeaf> sorted = new ArrayList<>(leaves);
            sorted.sort(Comparator.comparing(
                    leaf -> floorKeyHash(namespace, leaf.keyMaterial),
                    StateCodec::compareUnsigned));
            for (int i = 1; i < sorted.size(); i++) {
                if (StateCodec.compareUnsigned(
                        floorKeyHash(namespace, sorted.get(i - 1).keyMaterial),
                        floorKeyHash(namespace, sorted.get(i).keyMaterial)) == 0) {
                    throw new MalformedEncodingException("duplicate keyHash in floor image");
                }
            }
            return encodeInternal(sorted);
        }

        private byte[] encodeInternal(List<ImageLeaf> ordered) {
            validateStructure();
            long size = encodedSize(ordered);
            if (size > SnapshotConstants.MAX_FLOOR_IMAGE_BYTES) {
                throw new MalformedEncodingException(
                        "floor image exceeds cap: " + size + " bytes");
            }
            Writer w = new Writer().u16(version).raw(moduleRoot).u64(leafCount);
            for (ImageLeaf leaf : ordered) {
                w.u32(leaf.keyMaterial.length).raw(leaf.keyMaterial).raw(leaf.valueHash);
            }
            return w.toBytes();
        }

        /** Structural parser; use {@link #decode(byte[], String)} to also check keyHash order. */
        public static FloorMembershipImage decode(byte[] bytes) {
            if (bytes == null) {
                throw new MalformedEncodingException("missing floor image bytes");
            }
            if (bytes.length > SnapshotConstants.MAX_FLOOR_IMAGE_BYTES) {
                throw new MalformedEncodingException(
                        "floor image exceeds cap: " + bytes.length + " bytes");
            }
            Reader r = new Reader(bytes);
            int version = r.u16();
            if (version != VALUE_VERSION) {
                throw new MalformedEncodingException(
                        "unsupported FloorMembershipImage version " + version);
            }
            byte[] moduleRoot = r.raw(32);
            long leafCount = r.u64();
            if (leafCount < 0 || leafCount > SnapshotConstants.MAX_FLOOR_IMAGE_LEAVES) {
                throw new MalformedEncodingException(
                        "invalid floor image leafCount " + leafCount);
            }
            List<ImageLeaf> leaves = new ArrayList<>((int) Math.min(leafCount, 4096));
            long formula = 42L;
            for (long i = 0; i < leafCount; i++) {
                long keyMaterialLen = r.u32();
                if (keyMaterialLen > SnapshotConstants.MAX_KEY_MATERIAL_BYTES) {
                    throw new MalformedEncodingException(
                            "keyMaterialLen exceeds cap: " + keyMaterialLen);
                }
                if (keyMaterialLen > r.remaining()) {
                    throw new MalformedEncodingException("truncated floor image leaf");
                }
                byte[] keyMaterial = r.raw((int) keyMaterialLen);
                validateKeyMaterial(keyMaterial);
                byte[] valueHash = r.raw(32);
                formula += 36L + keyMaterialLen;
                if (formula > SnapshotConstants.MAX_FLOOR_IMAGE_BYTES) {
                    throw new MalformedEncodingException("floor image exceeds cap");
                }
                leaves.add(new ImageLeaf(keyMaterial, valueHash));
            }
            r.requireFinished();
            if (formula != bytes.length) {
                throw new MalformedEncodingException(
                        "floor image size " + bytes.length + " != formula " + formula);
            }
            FloorMembershipImage image =
                    new FloorMembershipImage(moduleRoot, leafCount, leaves);
            image.validateStructure();
            return image;
        }

        /**
         * Strict parser that additionally recomputes every leaf {@code keyHash}
         * under {@code namespace} and requires strictly ascending unique hashes.
         */
        public static FloorMembershipImage decode(byte[] bytes, String namespace) {
            FloorMembershipImage image = decode(bytes);
            image.validateOrdering(namespace);
            return image;
        }

        /** Require leaves to be sorted strictly ascending by {@code keyHash}. */
        public void validateOrdering(String namespace) {
            validateStructure();
            byte[] previous = null;
            for (ImageLeaf leaf : leaves) {
                byte[] keyHash = floorKeyHash(namespace, leaf.keyMaterial);
                if (previous != null && StateCodec.compareUnsigned(previous, keyHash) >= 0) {
                    throw new MalformedEncodingException(
                            "floor image leaves must be strictly ascending unique keyHash");
                }
                previous = keyHash;
            }
        }

        private void validateStructure() {
            requireFixed32(moduleRoot, "moduleRoot");
            if (leafCount < 0 || leafCount > SnapshotConstants.MAX_FLOOR_IMAGE_LEAVES) {
                throw new MalformedEncodingException(
                        "invalid floor image leafCount " + leafCount);
            }
            if (leaves.size() != leafCount) {
                throw new MalformedEncodingException("floor image leafCount " + leafCount
                        + " != actual " + leaves.size());
            }
            long size = 42L;
            for (ImageLeaf leaf : leaves) {
                if (leaf == null) {
                    throw new MalformedEncodingException("null floor image leaf");
                }
                validateKeyMaterial(leaf.keyMaterial);
                requireFixed32(leaf.valueHash, "valueHash");
                size += 36L + leaf.keyMaterial.length;
            }
            if (size > SnapshotConstants.MAX_FLOOR_IMAGE_BYTES) {
                throw new MalformedEncodingException(
                        "floor image exceeds cap: " + size + " bytes");
            }
        }

        /** One compact leaf record: key material plus {@code valueHash}. */
        public static final class ImageLeaf {
            public final byte[] keyMaterial;
            public final byte[] valueHash;

            public ImageLeaf(byte[] keyMaterial, byte[] valueHash) {
                this.keyMaterial = copy(keyMaterial);
                this.valueHash = copy(valueHash);
            }
        }
    }

    // ------------------------------------------------------------------
    // HeaderChainAnchor
    // ------------------------------------------------------------------

    /** Durable {@code snapfloor/hdranchain_<anchorChainlength>} record (A.10). */
    public static final class HeaderChainAnchor {
        public final int version;
        public final long checkpointChainlength;
        public final byte[] checkpointHash;
        public final long anchorChainlength;
        public final byte[] headerChainDigest;

        public HeaderChainAnchor(long checkpointChainlength, byte[] checkpointHash,
                long anchorChainlength, byte[] headerChainDigest) {
            this.version = VALUE_VERSION;
            this.checkpointChainlength = checkpointChainlength;
            this.checkpointHash = copy(checkpointHash);
            this.anchorChainlength = anchorChainlength;
            this.headerChainDigest = copy(headerChainDigest);
        }

        /** Key suffix decimal form of {@code anchorChainlength}. */
        public String keySuffix() {
            return Long.toString(anchorChainlength);
        }

        /** State key {@code hdranchain_<anchorChainlength>}. */
        public static String stateKey(long anchorChainlength) {
            return "hdranchain_" + anchorChainlength;
        }

        public byte[] encode() {
            validate();
            return new Writer()
                    .u16(version)
                    .i64(checkpointChainlength)
                    .raw(checkpointHash)
                    .i64(anchorChainlength)
                    .raw(headerChainDigest)
                    .toBytes();
        }

        public static HeaderChainAnchor decode(byte[] bytes) {
            Reader r = new Reader(bytes);
            int version = r.u16();
            if (version != VALUE_VERSION) {
                throw new MalformedEncodingException(
                        "unsupported HeaderChainAnchor version " + version);
            }
            long checkpointChainlength = r.i64();
            byte[] checkpointHash = r.raw(32);
            long anchorChainlength = r.i64();
            byte[] headerChainDigest = r.raw(32);
            r.requireFinished();
            HeaderChainAnchor anchor = new HeaderChainAnchor(checkpointChainlength, checkpointHash,
                    anchorChainlength, headerChainDigest);
            anchor.validate();
            return anchor;
        }

        /** Decode and require the key suffix to equal {@code anchorChainlength}. */
        public static HeaderChainAnchor decode(byte[] bytes, String keySuffix) {
            HeaderChainAnchor anchor = decode(bytes);
            if (keySuffix == null || !keySuffix.equals(anchor.keySuffix())) {
                throw new MalformedEncodingException("HeaderChainAnchor key suffix " + keySuffix
                        + " != anchorChainlength " + anchor.anchorChainlength);
            }
            return anchor;
        }

        private void validate() {
            requireFixed32(checkpointHash, "checkpointHash");
            requireFixed32(headerChainDigest, "headerChainDigest");
            if (checkpointChainlength < 0) {
                throw new MalformedEncodingException(
                        "negative checkpointChainlength " + checkpointChainlength);
            }
            // Chain-dependent anchor derivation is enforced by
            // SnapshotFloorVerifier using the verified slotsPerEpoch identity.
            if (anchorChainlength < -1L || anchorChainlength > checkpointChainlength) {
                throw new MalformedEncodingException("anchorChainlength " + anchorChainlength
                        + " out of range for checkpointChainlength " + checkpointChainlength);
            }
        }
    }

    // ------------------------------------------------------------------
    // ImportJournal
    // ------------------------------------------------------------------

    /** Canonical {@code snapfloor/journal} record (A.10). */
    public static final class ImportJournal {
        public static final int PHASE_PREPARED = 1;
        public static final int PHASE_COMMITTED = 2;
        public static final int PHASE_ACTIVE = 3;

        public final int version;
        public final int phase;
        public final byte[] snapshotId;
        public final byte[] snapshotCommitment;
        public final long checkpointChainlength;
        public final long checkpointSlot;
        public final long checkpointEpoch;
        public final byte[] stateRoot;
        public final byte[] stateCoverageDigest;
        public final List<StoreEntry> stores;

        public ImportJournal(int phase, byte[] snapshotId, byte[] snapshotCommitment,
                long checkpointChainlength, long checkpointSlot, long checkpointEpoch,
                byte[] stateRoot, byte[] stateCoverageDigest, List<StoreEntry> stores) {
            this.version = VALUE_VERSION;
            this.phase = phase;
            this.snapshotId = copy(snapshotId);
            this.snapshotCommitment = copy(snapshotCommitment);
            this.checkpointChainlength = checkpointChainlength;
            this.checkpointSlot = checkpointSlot;
            this.checkpointEpoch = checkpointEpoch;
            this.stateRoot = copy(stateRoot);
            this.stateCoverageDigest = copy(stateCoverageDigest);
            this.stores = stores == null ? List.of() : List.copyOf(stores);
        }

        public byte[] encode() {
            validate();
            List<StoreEntry> sorted = sortedStores();
            Writer w = new Writer()
                    .u16(version)
                    .u8(phase)
                    .raw(snapshotId)
                    .raw(snapshotCommitment)
                    .i64(checkpointChainlength)
                    .i64(checkpointSlot)
                    .i64(checkpointEpoch)
                    .raw(stateRoot)
                    .raw(stateCoverageDigest)
                    .u32(sorted.size());
            for (StoreEntry s : sorted) {
                w.str(s.storeName).u64(s.stagedRowCount).raw(s.stagedHash);
            }
            return w.toBytes();
        }

        public static ImportJournal decode(byte[] bytes) {
            Reader r = new Reader(bytes);
            int version = r.u16();
            if (version != VALUE_VERSION) {
                throw new MalformedEncodingException(
                        "unsupported ImportJournal version " + version);
            }
            int phase = r.u8();
            byte[] snapshotId = r.raw(32);
            byte[] snapshotCommitment = r.raw(32);
            long checkpointChainlength = r.i64();
            long checkpointSlot = r.i64();
            long checkpointEpoch = r.i64();
            byte[] stateRoot = r.raw(32);
            byte[] stateCoverageDigest = r.raw(32);
            long storeCount = r.u32();
            if (storeCount > r.remaining() || storeCount > Integer.MAX_VALUE) {
                throw new MalformedEncodingException("invalid storeCount " + storeCount);
            }
            List<StoreEntry> stores = new ArrayList<>((int) storeCount);
            for (long i = 0; i < storeCount; i++) {
                stores.add(new StoreEntry(r.str(), r.u64(), r.raw(32)));
            }
            r.requireFinished();
            ImportJournal journal = new ImportJournal(phase, snapshotId, snapshotCommitment,
                    checkpointChainlength, checkpointSlot, checkpointEpoch, stateRoot,
                    stateCoverageDigest, stores);
            journal.validate();
            return journal;
        }

        private void validate() {
            if (phase != PHASE_PREPARED && phase != PHASE_COMMITTED && phase != PHASE_ACTIVE) {
                throw new MalformedEncodingException("invalid ImportJournal phase " + phase);
            }
            requireFixed32(snapshotId, "snapshotId");
            requireFixed32(snapshotCommitment, "snapshotCommitment");
            requireFixed32(stateRoot, "stateRoot");
            requireFixed32(stateCoverageDigest, "stateCoverageDigest");
            List<StoreEntry> sorted = sortedStores();
            for (StoreEntry s : sorted) {
                requireNonNull(s.storeName, "storeName");
                if (s.storeName.isEmpty()) {
                    throw new MalformedEncodingException("empty storeName");
                }
                if (s.stagedRowCount < 0) {
                    throw new MalformedEncodingException("negative stagedRowCount");
                }
                requireFixed32(s.stagedHash, "stagedHash");
            }
        }

        private List<StoreEntry> sortedStores() {
            List<StoreEntry> sorted = new ArrayList<>(stores);
            sorted.sort((a, b) -> compareUtf8(a.storeName, b.storeName));
            for (int i = 0; i < sorted.size(); i++) {
                StoreEntry s = sorted.get(i);
                if (s == null) {
                    throw new MalformedEncodingException("null store entry");
                }
                if (i > 0 && compareUtf8(sorted.get(i - 1).storeName, s.storeName) == 0) {
                    throw new MalformedEncodingException("duplicate store " + s.storeName);
                }
            }
            return sorted;
        }

        /** One store entry of the import journal. */
        public static final class StoreEntry {
            public final String storeName;
            public final long stagedRowCount;
            public final byte[] stagedHash;

            public StoreEntry(String storeName, long stagedRowCount, byte[] stagedHash) {
                this.storeName = storeName;
                this.stagedRowCount = stagedRowCount;
                this.stagedHash = copy(stagedHash);
            }
        }
    }

    // ------------------------------------------------------------------
    // FloorTerminator (V|2 line format, R17 / §5.2)
    // ------------------------------------------------------------------

    /** The R17 V|2 {@code ancckpt/floor_<checkpointHashHex>} terminator record. */
    public static final class FloorTerminator {
        public static final String VERSION_LINE = "V|2";

        /** Canonical B| row order: chainlength then unsigned beaconHash. */
        public static final Comparator<BeaconRow> BEACON_ORDER = Comparator
                .comparingLong((BeaconRow r) -> r.chainlength)
                .thenComparing(r -> r.beaconHash, StateCodec::compareUnsigned);

        /** Canonical C| row order: confirming chainlength, blockHash, then beacon. */
        public static final Comparator<ConfirmedRow> CONFIRMED_ORDER = Comparator
                .comparingLong((ConfirmedRow r) -> r.confirmingChainlength)
                .thenComparing(r -> r.blockHash, StateCodec::compareUnsigned)
                .thenComparing(r -> r.confirmingBeacon,
                        FloorTerminator::compareNullableUnsigned);

        /** Canonical E| row order matching the deterministic window derivation. */
        public static final Comparator<EventRow> EVENT_ORDER = Comparator
                .comparingLong((EventRow r) -> r.position)
                .thenComparing(r -> r.blockHash, StateCodec::compareUnsigned)
                .thenComparingInt(r -> r.kind)
                .thenComparing(r -> r.pubkey, FloorTerminator::compareNullableUnsigned)
                .thenComparing(r -> r.amount,
                        Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(r -> r.withdrawalCredentials,
                        FloorTerminator::compareNullableUnsigned)
                .thenComparing(r -> r.txHash, FloorTerminator::compareNullableUnsigned)
                .thenComparingLong(r -> r.activation)
                .thenComparingLong(r -> r.evaluationEpoch)
                .thenComparing(r -> r.confirmingBeacon,
                        FloorTerminator::compareNullableUnsigned)
                .thenComparingLong(r -> r.bondOutputIndex)
                .thenComparing(r -> r.applied);

        private static int compareNullableUnsigned(byte[] a, byte[] b) {
            if (a == null) {
                return b == null ? 0 : -1;
            }
            if (b == null) {
                return 1;
            }
            return StateCodec.compareUnsigned(a, b);
        }

        public final Header header;
        public final List<BeaconRow> beacons;
        public final List<ConfirmedRow> confirmed;
        public final List<EventRow> events;
        public final DigestRow digest;

        public FloorTerminator(Header header, List<BeaconRow> beacons,
                List<ConfirmedRow> confirmed, List<EventRow> events, DigestRow digest) {
            this.header = header;
            this.beacons = beacons == null ? List.of() : List.copyOf(beacons);
            this.confirmed = confirmed == null ? List.of() : List.copyOf(confirmed);
            this.events = events == null ? List.of() : List.copyOf(events);
            this.digest = digest;
        }

        /** {@code floor_<checkpointHashHex>} (lowercase hex). */
        public static String floorKey(byte[] checkpointHash) {
            requireFixed32(checkpointHash, "checkpointHash");
            return "floor_" + hex(checkpointHash);
        }

        public String floorKey() {
            return floorKey(header.checkpointHash);
        }

        public String toLine() {
            validateForFormat();
            StringBuilder sb = new StringBuilder();
            sb.append(VERSION_LINE).append('\n');
            sb.append("H|").append(hex(header.checkpointHash))
                    .append('|').append(header.chainlength)
                    .append('|').append(header.epoch)
                    .append('|').append(header.slot)
                    .append('|').append(header.highestFinalizedEpoch)
                    .append('|').append(header.finalityComplete ? '1' : '0')
                    .append('\n');
            for (BeaconRow b : beacons) {
                sb.append("B|").append(hex(b.beaconHash))
                        .append('|').append(b.chainlength)
                        .append('|').append(b.epoch)
                        .append('|').append(b.epochStart ? '1' : '0')
                        .append('\n');
            }
            for (ConfirmedRow c : confirmed) {
                sb.append("C|").append(hex(c.blockHash))
                        .append('|').append(c.confirmingChainlength)
                        .append('|').append(hex(c.confirmingBeacon))
                        .append('\n');
            }
            for (EventRow e : events) {
                sb.append("E|").append(e.position)
                        .append('|').append(hex(e.blockHash))
                        .append('|').append(e.kind)
                        .append('|').append(hex(e.pubkey))
                        .append('|').append(e.amount == null ? "0" : e.amount.toString())
                        .append('|').append(hex(e.withdrawalCredentials))
                        .append('|').append(hex(e.txHash))
                        .append('|').append(e.activation)
                        .append('|').append(e.evaluationEpoch)
                        .append('|').append(hex(e.confirmingBeacon))
                        .append('|').append(e.bondOutputIndex)
                        .append('|').append(e.applied ? '1' : '0')
                        .append('\n');
            }
            sb.append("D|").append(hex(digest.stateRoot))
                    .append('|').append(hex(digest.snapshotId))
                    .append('|').append(hex(digest.snapshotCommitment))
                    .append('|').append(hex(digest.coverageDigest))
                    .append('\n');
            return sb.toString();
        }

        public byte[] toBytes() {
            return toLine().getBytes(StandardCharsets.UTF_8);
        }

        public static FloorTerminator fromLine(String text) {
            if (text == null) {
                throw new MalformedEncodingException("missing floor terminator");
            }
            String body = text;
            if (body.endsWith("\n")) {
                body = body.substring(0, body.length() - 1);
            }
            String[] lines = body.split("\n", -1);
            if (lines.length < 3) {
                throw new MalformedEncodingException("floor terminator too short");
            }
            if (!VERSION_LINE.equals(lines[0])) {
                throw new MalformedEncodingException(
                        "unsupported floor terminator version line " + lines[0]);
            }
            if (!lines[1].startsWith("H|")) {
                throw new MalformedEncodingException("floor terminator missing H| line");
            }
            Header header = parseHeader(lines[1]);
            int last = lines.length - 1;
            if (!lines[last].startsWith("D|")) {
                throw new MalformedEncodingException("floor terminator missing D| line");
            }
            DigestRow digest = parseDigest(lines[last]);
            List<BeaconRow> beacons = new ArrayList<>();
            List<ConfirmedRow> confirmed = new ArrayList<>();
            List<EventRow> events = new ArrayList<>();
            for (int i = 2; i < last; i++) {
                String line = lines[i];
                if (line.isEmpty()) {
                    throw new MalformedEncodingException("blank line in floor terminator");
                }
                String[] p = line.split("\\|", -1);
                switch (p[0]) {
                    case "B" -> beacons.add(parseBeacon(p));
                    case "C" -> confirmed.add(parseConfirmed(p));
                    case "E" -> events.add(parseEvent(p));
                    default -> throw new MalformedEncodingException(
                            "unknown floor terminator line " + p[0]);
                }
            }
            return new FloorTerminator(header, beacons, confirmed, events, digest);
        }

        public static FloorTerminator fromBytes(byte[] bytes) {
            if (bytes == null) {
                throw new MalformedEncodingException("missing floor terminator bytes");
            }
            return fromLine(new String(bytes, StandardCharsets.UTF_8));
        }

        private void validateForFormat() {
            if (header == null || digest == null) {
                throw new MalformedEncodingException("floor terminator header/digest required");
            }
            requireFixed32(header.checkpointHash, "checkpointHash");
            if (!header.finalityComplete) {
                throw new MalformedEncodingException(
                        "floor terminator H| finality flag must be 1");
            }
            for (BeaconRow b : beacons) {
                if (b == null) {
                    throw new MalformedEncodingException("null B| row");
                }
                requireFixed32(b.beaconHash, "beaconHash");
            }
            for (ConfirmedRow c : confirmed) {
                if (c == null) {
                    throw new MalformedEncodingException("null C| row");
                }
                requireFixed32(c.blockHash, "blockHash");
                validateNullableHash(c.confirmingBeacon, "confirmingBeacon");
            }
            for (EventRow e : events) {
                if (e == null) {
                    throw new MalformedEncodingException("null E| row");
                }
                requireFixed32(e.blockHash, "blockHash");
                if (e.kind == '|' || e.kind == '\n' || e.kind == '\r') {
                    throw new MalformedEncodingException("invalid E| kind " + e.kind);
                }
                validateNullableHash(e.txHash, "txHash");
                validateNullableHash(e.confirmingBeacon, "confirmingBeacon");
            }
            requireFixed32(digest.stateRoot, "stateRoot");
            requireFixed32(digest.snapshotId, "snapshotId");
            requireFixed32(digest.snapshotCommitment, "snapshotCommitment");
            requireFixed32(digest.coverageDigest, "coverageDigest");
        }

        private static Header parseHeader(String line) {
            String[] p = line.split("\\|", -1);
            if (p.length != 7) {
                throw new MalformedEncodingException("malformed H| line");
            }
            byte[] checkpointHash = parseFixed32(p[1], "checkpointHash", false);
            long cl = parseLong(p[2], "chainlength");
            long epoch = parseLong(p[3], "epoch");
            long slot = parseLong(p[4], "slot");
            long highestFinalized = parseLong(p[5], "highestFinalizedEpoch");
            boolean complete = parseBool(p[6], "finality");
            if (!complete) {
                throw new MalformedEncodingException(
                        "floor terminator H| finality flag must be 1");
            }
            return new Header(checkpointHash, cl, epoch, slot, highestFinalized, true);
        }

        private static DigestRow parseDigest(String line) {
            String[] p = line.split("\\|", -1);
            if (p.length != 5) {
                throw new MalformedEncodingException("malformed D| line");
            }
            return new DigestRow(
                    parseFixed32(p[1], "stateRoot", false),
                    parseFixed32(p[2], "snapshotId", false),
                    parseFixed32(p[3], "snapshotCommitment", false),
                    parseFixed32(p[4], "coverageDigest", false));
        }

        private static BeaconRow parseBeacon(String[] p) {
            if (p.length != 5) {
                throw new MalformedEncodingException("malformed B| line");
            }
            return new BeaconRow(
                    parseFixed32(p[1], "beaconHash", false),
                    parseLong(p[2], "chainlength"),
                    parseLong(p[3], "epoch"),
                    parseBool(p[4], "epochStart"));
        }

        private static ConfirmedRow parseConfirmed(String[] p) {
            if (p.length != 4) {
                throw new MalformedEncodingException("malformed C| line");
            }
            return new ConfirmedRow(
                    parseFixed32(p[1], "blockHash", false),
                    parseLong(p[2], "confirmingChainlength"),
                    parseFixed32(p[3], "confirmingBeacon", true));
        }

        private static EventRow parseEvent(String[] p) {
            if (p.length != 13) {
                throw new MalformedEncodingException("malformed E| line");
            }
            if (p[3].length() != 1) {
                throw new MalformedEncodingException("malformed E| kind " + p[3]);
            }
            return new EventRow(
                    parseLong(p[1], "position"),
                    parseFixed32(p[2], "blockHash", false),
                    p[3].charAt(0),
                    parseOptionalBytes(p[4]),
                    parseAmount(p[5]),
                    parseOptionalBytes(p[6]),
                    parseFixed32(p[7], "txHash", true),
                    parseLong(p[8], "activation"),
                    parseLong(p[9], "evaluationEpoch"),
                    parseFixed32(p[10], "confirmingBeacon", true),
                    parseLong(p[11], "bondOutputIndex"),
                    parseBool(p[12], "applied"));
        }

        /** H| checkpoint header. */
        public static final class Header {
            public final byte[] checkpointHash;
            public final long chainlength;
            public final long epoch;
            public final long slot;
            public final long highestFinalizedEpoch;
            public final boolean finalityComplete;

            public Header(byte[] checkpointHash, long chainlength, long epoch, long slot,
                    long highestFinalizedEpoch, boolean finalityComplete) {
                this.checkpointHash = copy(checkpointHash);
                this.chainlength = chainlength;
                this.epoch = epoch;
                this.slot = slot;
                this.highestFinalizedEpoch = highestFinalizedEpoch;
                this.finalityComplete = finalityComplete;
            }
        }

        /** B| windowed beacon row. */
        public static final class BeaconRow {
            public final byte[] beaconHash;
            public final long chainlength;
            public final long epoch;
            public final boolean epochStart;

            public BeaconRow(byte[] beaconHash, long chainlength, long epoch, boolean epochStart) {
                this.beaconHash = copy(beaconHash);
                this.chainlength = chainlength;
                this.epoch = epoch;
                this.epochStart = epochStart;
            }
        }

        /** C| windowed confirmed-block row. */
        public static final class ConfirmedRow {
            public final byte[] blockHash;
            public final long confirmingChainlength;
            public final byte[] confirmingBeacon;

            public ConfirmedRow(byte[] blockHash, long confirmingChainlength,
                    byte[] confirmingBeacon) {
                this.blockHash = copy(blockHash);
                this.confirmingChainlength = confirmingChainlength;
                this.confirmingBeacon = copy(confirmingBeacon);
            }
        }

        /** E| windowed lifecycle/event row. */
        public static final class EventRow {
            public final long position;
            public final byte[] blockHash;
            public final char kind;
            public final byte[] pubkey;
            public final BigInteger amount;
            public final byte[] withdrawalCredentials;
            public final byte[] txHash;
            public final long activation;
            public final long evaluationEpoch;
            public final byte[] confirmingBeacon;
            public final long bondOutputIndex;
            public final boolean applied;

            public EventRow(long position, byte[] blockHash, char kind, byte[] pubkey,
                    BigInteger amount, byte[] withdrawalCredentials, byte[] txHash,
                    long activation, long evaluationEpoch, byte[] confirmingBeacon,
                    long bondOutputIndex, boolean applied) {
                this.position = position;
                this.blockHash = copy(blockHash);
                this.kind = kind;
                this.pubkey = copy(pubkey);
                // The V|2 line format has no null amount; canonicalize null to
                // zero here so in-memory rows, the floorterm leaf and the
                // persisted terminator agree on one representation.
                this.amount = amount == null ? BigInteger.ZERO : amount;
                this.withdrawalCredentials = copy(withdrawalCredentials);
                this.txHash = copy(txHash);
                this.activation = activation;
                this.evaluationEpoch = evaluationEpoch;
                this.confirmingBeacon = copy(confirmingBeacon);
                this.bondOutputIndex = bondOutputIndex;
                this.applied = applied;
            }
        }

        /** D| FSS binding row. */
        public static final class DigestRow {
            public final byte[] stateRoot;
            public final byte[] snapshotId;
            public final byte[] snapshotCommitment;
            public final byte[] coverageDigest;

            public DigestRow(byte[] stateRoot, byte[] snapshotId, byte[] snapshotCommitment,
                    byte[] coverageDigest) {
                this.stateRoot = copy(stateRoot);
                this.snapshotId = copy(snapshotId);
                this.snapshotCommitment = copy(snapshotCommitment);
                this.coverageDigest = copy(coverageDigest);
            }
        }
    }

    // ------------------------------------------------------------------
    // Small helpers
    // ------------------------------------------------------------------

    private static int compareUtf8(String a, String b) {
        if (a == null || b == null) {
            throw new MalformedEncodingException("cannot order null name");
        }
        return StateCodec.compareUnsigned(
                a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static void requireNonNull(Object value, String field) {
        if (value == null) {
            throw new MalformedEncodingException(field + " is required");
        }
    }

    private static void requireFixed32(byte[] value, String field) {
        if (value == null) {
            throw new MalformedEncodingException("missing " + field);
        }
        if (value.length != 32) {
            throw new MalformedEncodingException(
                    field + " must be 32 bytes, got " + value.length);
        }
    }

    private static void validateNullableHash(byte[] value, String field) {
        if (value != null && value.length != 32) {
            throw new MalformedEncodingException(
                    field + " must be 32 bytes, got " + value.length);
        }
    }

    private static byte[] copy(byte[] value) {
        return value == null ? null : value.clone();
    }

    public static boolean isZeroHash(byte[] value) {
        if (value == null || value.length != 32) {
            return false;
        }
        for (byte b : value) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    private static String hex(byte[] bytes) {
        if (bytes == null) {
            return "-";
        }
        char[] out = new char[bytes.length * 2];
        final char[] digits = "0123456789abcdef".toCharArray();
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = digits[v >>> 4];
            out[i * 2 + 1] = digits[v & 0x0F];
        }
        return new String(out);
    }

    private static byte[] parseOptionalBytes(String value) {
        if (value == null || value.isEmpty() || "-".equals(value)) {
            return null;
        }
        return decodeHex(value);
    }

    private static byte[] parseFixed32(String value, String field, boolean nullable) {
        if (value == null || value.isEmpty() || "-".equals(value)) {
            if (nullable) {
                return null;
            }
            throw new MalformedEncodingException("missing " + field);
        }
        byte[] bytes = decodeHex(value);
        if (bytes.length != 32) {
            throw new MalformedEncodingException(
                    field + " must be 32 bytes, got " + bytes.length);
        }
        return bytes;
    }

    private static byte[] decodeHex(String value) {
        if ((value.length() & 1) != 0) {
            throw new MalformedEncodingException("odd-length hex field");
        }
        byte[] out = new byte[value.length() / 2];
        for (int i = 0; i < out.length; i++) {
            int hi = hexDigit(value.charAt(i * 2));
            int lo = hexDigit(value.charAt(i * 2 + 1));
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    private static int hexDigit(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        throw new MalformedEncodingException("invalid hex character '" + c + "'");
    }

    private static long parseLong(String value, String field) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new MalformedEncodingException("malformed " + field + ": " + value);
        }
    }

    private static boolean parseBool(String value, String field) {
        if ("1".equals(value)) {
            return true;
        }
        if ("0".equals(value)) {
            return false;
        }
        throw new MalformedEncodingException("malformed " + field + " flag: " + value);
    }

    private static BigInteger parseAmount(String value) {
        if (value == null || !value.matches("-?(0|[1-9][0-9]*)")) {
            throw new MalformedEncodingException("malformed E| amount: " + value);
        }
        return new BigInteger(value);
    }
}
