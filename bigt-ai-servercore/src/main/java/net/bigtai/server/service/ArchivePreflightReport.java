package net.bigtai.server.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import net.bigtai.core.Sha256Hash;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.ConsensusHistoryPreflight.OffendingBlock;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.store.BlockStoreInterface;

/**
 * Deterministic, serializable archive preflight artifact (R10, Phase 0.5/3c).
 *
 * <p>The report commits to the exact set of blocks below a node floor by a
 * sorted hash digest and count, binds the floor chainlength (and snapshot
 * floor hash when present), and records the replay-audit verdict for those
 * blocks. The canonical line format has no timestamp or host fields, so an
 * archive node generates the same bytes for the same chain/floor. A pruned
 * node verifies the artifact against its persisted floor and retained row
 * set; an operator-approved downgrade artifact is the explicit alternative
 * when a full audit cannot be produced.</p>
 */
public final class ArchivePreflightReport {

    public static final String MAGIC = "BIGT-ARCHIVE-PREFLIGHT-V1";
    public static final String KIND_ARCHIVE = "ARCHIVE";
    public static final String KIND_OPERATOR_DOWNGRADE = "OPERATOR_DOWNGRADE";
    private static final String DIGEST_DOMAIN = "BIGT-ARCHIVE-PREFLIGHT-BLOCKS-V1\n";

    private final String kind;
    private final String chainId;
    private final long floorChainlength;
    private final String floorHash;
    private final long coveredBlockCount;
    private final String coveredBlockDigest;
    private final long unreadableBodyCount;
    private final List<OffendingBlock> offendingBlocks;
    private final String approvalReference;

    public ArchivePreflightReport(String kind, String chainId, long floorChainlength,
            String floorHash, long coveredBlockCount, String coveredBlockDigest,
            long unreadableBodyCount, List<OffendingBlock> offendingBlocks,
            String approvalReference) {
        this.kind = kind == null ? "" : kind;
        this.chainId = chainId == null ? "" : chainId;
        this.floorChainlength = floorChainlength;
        this.floorHash = floorHash == null ? "" : floorHash;
        this.coveredBlockCount = coveredBlockCount;
        this.coveredBlockDigest = coveredBlockDigest == null ? "" : coveredBlockDigest;
        this.unreadableBodyCount = unreadableBodyCount;
        List<OffendingBlock> sorted = offendingBlocks == null
                ? List.of() : new ArrayList<>(offendingBlocks);
        sorted.sort(Comparator.comparing(o -> o.hash().toString()));
        this.offendingBlocks = List.copyOf(sorted);
        this.approvalReference = approvalReference == null ? "" : approvalReference;
        validateShape();
    }

    public String kind() {
        return kind;
    }

    public String chainId() {
        return chainId;
    }

    public long floorChainlength() {
        return floorChainlength;
    }

    public String floorHash() {
        return floorHash;
    }

    public long coveredBlockCount() {
        return coveredBlockCount;
    }

    public String coveredBlockDigest() {
        return coveredBlockDigest;
    }

    public long unreadableBodyCount() {
        return unreadableBodyCount;
    }

    public List<OffendingBlock> offendingBlocks() {
        return offendingBlocks;
    }

    public String approvalReference() {
        return approvalReference;
    }

    /**
     * Generates an archive report from the current store floor. A store with
     * pruned bodies below the floor cannot produce a complete archive report
     * and fails closed; generate on an archive/full node targeting the
     * snapshot/pruned node's floor instead.
     */
    public static ArchivePreflightReport generate(BlockStoreInterface store,
            NetworkParameters params) throws BlockStoreException {
        long floor = PrunedHistoryContract.floorChainlength(store);
        String floorHash = PrunedHistoryContract.snapshotFloorHashHex(store);
        return generate(store, params, floor, floorHash);
    }

    /** Generates an archive report for an explicit floor (archive-node tool path). */
    public static ArchivePreflightReport generate(BlockStoreInterface store,
            NetworkParameters params, long floorChainlength) throws BlockStoreException {
        String floorHash = floorChainlength == PrunedHistoryContract.floorChainlength(store)
                ? PrunedHistoryContract.snapshotFloorHashHex(store) : "";
        return generate(store, params, floorChainlength, floorHash);
    }

    private static ArchivePreflightReport generate(BlockStoreInterface store,
            NetworkParameters params, long floorChainlength, String floorHash)
            throws BlockStoreException {
        NetworkParameters effective = effectiveParams(store, params);
        List<Sha256Hash> hashes = coveredBelowFloorHashes(store, floorChainlength);
        List<OffendingBlock> offending = new ArrayList<>();
        long unreadable = 0L;
        for (Sha256Hash hash : hashes) {
            byte[] raw = store.getByte(hash);
            if (raw == null || raw.length == 0) {
                unreadable++;
                continue;
            }
            offending.addAll(ConsensusHistoryPreflight.auditBlockBytes(hash, raw, effective));
        }
        if (unreadable > 0) {
            throw new BlockStoreException("cannot generate archive preflight report: "
                    + unreadable + " block body(ies) below floor " + floorChainlength
                    + " are pruned/blanked; run this on an archive/full node");
        }
        List<String> hexes = sortedHexes(hashes);
        return new ArchivePreflightReport(KIND_ARCHIVE, chainIdOf(effective),
                floorChainlength, floorHash, hexes.size(), digest(hexes), unreadable,
                offending, "");
    }

    /**
     * Produces the explicit operator-approved downgrade artifact for a pruned
     * node. The approval reference is mandatory and recorded in the artifact.
     */
    public static ArchivePreflightReport generateDowngrade(BlockStoreInterface store,
            NetworkParameters params, String approvalReference) throws BlockStoreException {
        if (approvalReference == null || approvalReference.isBlank()) {
            throw new IllegalArgumentException("operator approval reference is required");
        }
        NetworkParameters effective = effectiveParams(store, params);
        long floor = PrunedHistoryContract.floorChainlength(store);
        String floorHash = PrunedHistoryContract.snapshotFloorHashHex(store);
        List<Sha256Hash> hashes = coveredBelowFloorHashes(store, floor);
        List<OffendingBlock> offending = new ArrayList<>();
        long unreadable = 0L;
        for (Sha256Hash hash : hashes) {
            byte[] raw = store.getByte(hash);
            if (raw == null || raw.length == 0) {
                unreadable++;
                continue;
            }
            offending.addAll(ConsensusHistoryPreflight.auditBlockBytes(hash, raw, effective));
        }
        List<String> hexes = sortedHexes(hashes);
        return new ArchivePreflightReport(KIND_OPERATOR_DOWNGRADE, chainIdOf(effective),
                floor, floorHash, hexes.size(), digest(hexes), unreadable, offending,
                approvalReference.trim());
    }

    /** Canonical UTF-8 line encoding. Same inputs always produce the same bytes. */
    public String encode() {
        validateShape();
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("kind", kind);
        fields.put("chainId", chainId);
        fields.put("floorChainlength", Long.toString(floorChainlength));
        fields.put("floorHash", floorHash);
        fields.put("coveredBlockCount", Long.toString(coveredBlockCount));
        fields.put("coveredBlockDigest", coveredBlockDigest);
        fields.put("unreadableBodyCount", Long.toString(unreadableBodyCount));
        fields.put("approvalReference", approvalReference);
        StringBuilder out = new StringBuilder(MAGIC).append('\n');
        for (Map.Entry<String, String> field : fields.entrySet()) {
            out.append(field.getKey()).append('=').append(escape(field.getValue())).append('\n');
        }
        for (OffendingBlock block : offendingBlocks) {
            out.append("offending.").append(block.hash()).append('=')
                    .append(escape(block.reason())).append('\n');
        }
        return out.toString();
    }

    /** Decodes the canonical line format; malformed input is rejected. */
    public static ArchivePreflightReport decode(String text) {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("empty archive preflight report");
        }
        String normalized = text.replace("\r\n", "\n");
        String[] lines = normalized.split("\n", -1);
        if (lines.length == 0 || !MAGIC.equals(lines[0])) {
            throw new IllegalArgumentException("missing " + MAGIC + " header");
        }
        Map<String, String> fields = new LinkedHashMap<>();
        List<OffendingBlock> offending = new ArrayList<>();
        for (int i = 1; i < lines.length; i++) {
            String line = lines[i];
            if (line.isEmpty()) {
                continue;
            }
            int eq = line.indexOf('=');
            if (eq <= 0) {
                throw new IllegalArgumentException("malformed report line " + i);
            }
            String key = line.substring(0, eq);
            String value = unescape(line.substring(eq + 1));
            if (key.startsWith("offending.")) {
                String hash = key.substring("offending.".length());
                offending.add(new OffendingBlock(Sha256Hash.wrap(hash), value));
            } else {
                if (fields.put(key, value) != null) {
                    throw new IllegalArgumentException("duplicate report key " + key);
                }
            }
        }
        return new ArchivePreflightReport(require(fields, "kind"),
                require(fields, "chainId"),
                parseLong(fields, "floorChainlength"),
                require(fields, "floorHash"),
                parseLong(fields, "coveredBlockCount"),
                require(fields, "coveredBlockDigest"),
                parseLong(fields, "unreadableBodyCount"),
                offending,
                require(fields, "approvalReference"));
    }

    /** Reads and decodes an artifact from disk; absent/empty/malformed fails closed. */
    public static ArchivePreflightReport read(Path path) throws BlockStoreException {
        try {
            if (path == null || !Files.isRegularFile(path) || Files.size(path) == 0) {
                throw new BlockStoreException("consensus replay preflight archive report "
                        + path + " is missing, not a regular file or empty");
            }
            return decode(Files.readString(path, StandardCharsets.UTF_8));
        } catch (BlockStoreException e) {
            throw e;
        } catch (IOException e) {
            throw new BlockStoreException("consensus replay preflight cannot read archive "
                    + "report " + path, e);
        } catch (RuntimeException e) {
            throw new BlockStoreException("consensus replay preflight archive report "
                    + path + " is malformed: " + e.getMessage(), e);
        }
    }

    /** Writes the canonical encoding to {@code path}. */
    public void write(Path path) throws BlockStoreException {
        if (path == null) {
            throw new BlockStoreException("archive preflight report path is required");
        }
        try {
            Path parent = path.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(path, encode(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new BlockStoreException("cannot write archive preflight report " + path, e);
        }
    }

    /**
     * Validates this artifact against the store's persisted floor and retained
     * below-floor rows. An ARCHIVE report must have zero unreadable bodies and
     * zero offending blocks; an OPERATOR_DOWNGRADE artifact must carry a
     * nonblank approval reference and still have zero known offending blocks.
     */
    public void verifyForStartup(BlockStoreInterface store) throws BlockStoreException {
        validateShape();
        long nodeFloor = PrunedHistoryContract.floorChainlength(store);
        if (floorChainlength != nodeFloor) {
            throw new BlockStoreException("archive report floor " + floorChainlength
                    + " does not match node floor " + nodeFloor);
        }
        NetworkParameters params = store.getParams();
        if (params != null && params.getChainId() != null
                && !params.getChainId().isEmpty() && !chainId.isEmpty()
                && !chainId.equals(params.getChainId())) {
            throw new BlockStoreException("archive report chainId " + chainId
                    + " does not match node chainId " + params.getChainId());
        }
        SnapshotFloor sf = PrunedHistoryContract.snapshotFloor(store);
        String nodeFloorHash = sf == null ? ""
                : net.bigtai.core.Utils.HEX.encode(sf.checkpointHash);
        if (!floorHash.isEmpty() && !nodeFloorHash.isEmpty()
                && !floorHash.equals(nodeFloorHash)) {
            throw new BlockStoreException("archive report floorHash " + floorHash
                    + " does not match snapshot floor hash " + nodeFloorHash);
        }
        List<String> retained = sortedHexes(coveredBelowFloorHashes(store, nodeFloor));
        if (!retained.isEmpty()) {
            if (retained.size() != coveredBlockCount
                    || !digest(retained).equals(coveredBlockDigest)) {
                throw new BlockStoreException("archive report does not cover this node's "
                        + "below-floor blocks: expected count=" + retained.size()
                        + " digest=" + digest(retained));
            }
        } else if (coveredBlockCount > 0) {
            if (nodeFloorHash.isEmpty() || !nodeFloorHash.equals(floorHash)) {
                throw new BlockStoreException("archive report covers " + coveredBlockCount
                        + " block(s) below floor " + nodeFloor + " but this store retains none "
                        + "and has no matching snapshot floor hash to bind the report");
            }
        }
        if (!offendingBlocks.isEmpty()) {
            throw new BlockStoreException("archive report records "
                    + offendingBlocks.size() + " offending below-floor block(s)");
        }
        if (KIND_ARCHIVE.equals(kind)) {
            if (unreadableBodyCount != 0) {
                throw new BlockStoreException("archive report records "
                        + unreadableBodyCount + " unreadable/pruned block body(ies) below the floor");
            }
        } else if (KIND_OPERATOR_DOWNGRADE.equals(kind)) {
            if (approvalReference.isBlank()) {
                throw new BlockStoreException("downgrade artifact requires an operator approval reference");
            }
        } else {
            throw new BlockStoreException("unknown archive report kind " + kind);
        }
    }

    private void validateShape() {
        if (floorChainlength < 0) {
            throw new IllegalArgumentException("floorChainlength must be >= 0");
        }
        if (coveredBlockCount < 0) {
            throw new IllegalArgumentException("coveredBlockCount must be >= 0");
        }
        if (unreadableBodyCount < 0) {
            throw new IllegalArgumentException("unreadableBodyCount must be >= 0");
        }
        if (coveredBlockDigest.length() != 64 || !isLowerHex(coveredBlockDigest)) {
            throw new IllegalArgumentException("coveredBlockDigest must be 64 lowercase hex characters");
        }
        if (!floorHash.isEmpty() && (floorHash.length() != 64 || !isLowerHex(floorHash))) {
            throw new IllegalArgumentException("floorHash must be empty or 64 lowercase hex characters");
        }
    }

    static List<Sha256Hash> coveredBelowFloorHashes(BlockStoreInterface store,
            long floorChainlength) throws BlockStoreException {
        if (store == null || floorChainlength <= PrunedHistoryContract.NO_FLOOR) {
            return List.of();
        }
        List<Sha256Hash> hashes = store.getBlocksInChainlengthInterval(0L, floorChainlength - 1L);
        if (hashes == null || hashes.isEmpty()) {
            return List.of();
        }
        List<Sha256Hash> out = new ArrayList<>();
        for (Sha256Hash hash : hashes) {
            if (hash != null) {
                out.add(hash);
            }
        }
        return out;
    }

    private static List<String> sortedHexes(List<Sha256Hash> hashes) {
        List<String> hexes = new ArrayList<>(hashes.size());
        for (Sha256Hash hash : hashes) {
            hexes.add(hash.toString());
        }
        hexes.sort(String::compareTo);
        return hexes;
    }

    private static String digest(List<String> sortedHexes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(DIGEST_DOMAIN.getBytes(StandardCharsets.UTF_8));
            for (String hex : sortedHexes) {
                md.update(hex.getBytes(StandardCharsets.UTF_8));
                md.update((byte) '\n');
            }
            return net.bigtai.core.Utils.HEX.encode(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    private static NetworkParameters effectiveParams(BlockStoreInterface store,
            NetworkParameters params) throws BlockStoreException {
        if (params != null) {
            return params;
        }
        if (store != null) {
            NetworkParameters fromStore = store.getParams();
            if (fromStore != null) {
                return fromStore;
            }
        }
        throw new BlockStoreException("archive preflight report requires network parameters");
    }

    private static String chainIdOf(NetworkParameters params) {
        String chainId = params == null ? null : params.getChainId();
        return chainId == null ? "" : chainId;
    }

    private static String require(Map<String, String> fields, String key) {
        String value = fields.get(key);
        if (value == null) {
            throw new IllegalArgumentException("missing report field " + key);
        }
        return value;
    }

    private static long parseLong(Map<String, String> fields, String key) {
        try {
            return Long.parseLong(require(fields, key));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("report field " + key + " is not an integer");
        }
    }

    private static boolean isLowerHex(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                default -> out.append(c);
            }
        }
        return out.toString();
    }

    private static String unescape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c != '\\' || i + 1 >= value.length()) {
                out.append(c);
                continue;
            }
            char next = value.charAt(++i);
            switch (next) {
                case 'n' -> out.append('\n');
                case 'r' -> out.append('\r');
                case '\\' -> out.append('\\');
                default -> out.append('\\').append(next);
            }
        }
        return out.toString();
    }
}
