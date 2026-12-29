package net.bigtai.server.service;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.bouncycastle.crypto.params.MLDSAParameters;
import org.bouncycastle.crypto.params.MLDSAPrivateKeyParameters;

import net.bigtai.crypto.pq.BcPQSignatureProvider;
import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.crypto.pq.PQSignatureProvider;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.ModuleSelectionManifest;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotVoteCodec;
import net.bigtai.state.ValidatorModule;

/**
 * Operator-only tooling for the out-of-band signed serving credentials
 * ({@code ModuleSelectionManifest} and snapshot {@code QC}).
 *
 * <p>This utility is never invoked by node startup. It takes only
 * operator-supplied paths/fields, reads the module-set authority private key
 * exclusively from an explicit argument file, never logs or persists that key
 * and writes only canonical public credential bytes via an atomic rename.</p>
 *
 * <p>Commands (see {@code operator-handover.md} for a full example):</p>
 * <pre>
 * manifest --authority-key &lt;file&gt; [--authority-pubkey &lt;file&gt;]
 *          --chain-id &lt;id&gt; --era-id &lt;n&gt;
 *          --genesis-hash &lt;64-hex&gt; --parameters-digest &lt;64-hex&gt;
 *          (--coverage &lt;canonical-coverage-file&gt; |
 *           --module-set-version &lt;n&gt; --module &lt;name=version&gt;...)
 *          --out &lt;file&gt;
 *
 * qc --snapshot-commitment &lt;64-hex&gt; --checkpoint-hash &lt;64-hex&gt;
 *    --checkpoint-chainlength &lt;n&gt; --checkpoint-epoch &lt;n&gt;
 *    --validator &lt;pubkey-file&gt;:&lt;weight&gt;...
 *    (--vote &lt;canonical-vote-file&gt;... | --signer-key &lt;private-key-file&gt;...)
 *    --out &lt;file&gt;
 * </pre>
 *
 * <p>Private key files may contain a raw 32-byte ML-DSA-87 seed, a raw
 * 4896-byte expanded ML-DSA-87 private key, or their ASCII hex encoding. A
 * canonical vote file is the output of {@link SnapshotVoteCodec.Vote#encode()};
 * a validator pubkey file contains either the raw 2592-byte pubkey or its
 * ASCII hex encoding.</p>
 */
public final class SnapshotServingCredentialTool {

    private static final int MAX_PRIVATE_KEY_BYTES = 16_384;
    private static final int EXPANDED_PRIVATE_KEY_BYTES = 4_896;
    private static final int MAX_PUBLIC_KEY_BYTES = 4_096;
    private static final int MAX_COVERAGE_BYTES = 8 * 1024 * 1024;

    private SnapshotServingCredentialTool() {
    }

    /**
     * Produces canonical signed {@code ModuleSelectionManifest} bytes.
     *
     * @param provider signature provider (defaults to BouncyCastle when null)
     * @param authorityPrivateKey explicit authority private key bytes (seed or
     *        expanded ML-DSA-87 form); never logged or written
     * @param expectedAuthorityPubkey optional expected public key to verify the
     *        private key matches before signing; may be null
     * @param chainId chain identifier
     * @param eraId chain era id
     * @param genesisHash 32-byte genesis hash
     * @param moduleSetVersion module-set version
     * @param moduleVersions module name to version map
     * @param parametersDigest 32-byte consensus parameters digest
     * @return canonical signed manifest bytes
     */
    public static byte[] createSignedManifest(PQSignatureProvider provider,
            byte[] authorityPrivateKey, byte[] expectedAuthorityPubkey, String chainId,
            long eraId, byte[] genesisHash, int moduleSetVersion,
            Map<String, Integer> moduleVersions, byte[] parametersDigest) {
        if (authorityPrivateKey == null || authorityPrivateKey.length == 0) {
            throw new IllegalArgumentException("authority private key is required");
        }
        if (chainId == null || chainId.isBlank()) {
            throw new IllegalArgumentException("chainId is required");
        }
        if (eraId < 0) {
            throw new IllegalArgumentException("eraId must be non-negative");
        }
        requireBytes("genesisHash", genesisHash, 32);
        requireBytes("parametersDigest", parametersDigest, 32);
        if (moduleSetVersion < 0) {
            throw new IllegalArgumentException("moduleSetVersion must be non-negative");
        }
        if (moduleVersions == null || moduleVersions.isEmpty()) {
            throw new IllegalArgumentException("at least one module version is required");
        }
        Map<String, Integer> modules = new TreeMap<>();
        for (Map.Entry<String, Integer> entry : moduleVersions.entrySet()) {
            if (entry.getKey() == null || entry.getKey().isBlank()) {
                throw new IllegalArgumentException("module name must not be blank");
            }
            if (entry.getValue() == null || entry.getValue() < 0) {
                throw new IllegalArgumentException("module version must be non-negative for "
                        + entry.getKey());
            }
            modules.put(entry.getKey(), entry.getValue());
        }
        if (expectedAuthorityPubkey != null) {
            if (expectedAuthorityPubkey.length != PQConstants.ML_DSA_87_PUBKEY_BYTES) {
                throw new IllegalArgumentException("expected authority pubkey must be "
                        + PQConstants.ML_DSA_87_PUBKEY_BYTES + " bytes");
            }
        }

        byte[] key = authorityPrivateKey.clone();
        try {
            byte[] derivedPubkey = derivePublicKey(key);
            if (expectedAuthorityPubkey != null
                    && !Arrays.equals(derivedPubkey, expectedAuthorityPubkey)) {
                throw new IllegalArgumentException("authority private key does not match the"
                        + " expected authority pubkey");
            }
            PQSignatureProvider effective = provider == null
                    ? new BcPQSignatureProvider() : provider;
            ModuleSelectionManifest.Manifest signed = ModuleSelectionManifest.sign(effective, key,
                    chainId, eraId, genesisHash, moduleSetVersion, modules, parametersDigest);
            byte[] encoded = signed.encode();
            if (encoded.length > SnapshotConstants.MAX_MODULE_SELECTION_BYTES) {
                throw new IllegalArgumentException("signed module selection manifest exceeds cap "
                        + SnapshotConstants.MAX_MODULE_SELECTION_BYTES + " bytes");
            }
            ModuleSelectionManifest.Manifest decoded =
                    ModuleSelectionManifest.Manifest.decode(encoded);
            if (!Arrays.equals(decoded.encode(), encoded)) {
                throw new IllegalArgumentException("signed module selection manifest is not"
                        + " canonical");
            }
            ModuleSelectionManifest.verify(effective, decoded, derivedPubkey, chainId, eraId,
                    genesisHash, parametersDigest);
            return encoded;
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /**
     * Produces canonical snapshot QC bytes by verifying and assembling
     * collected validator votes over the supplied commitment/checkpoint. The
     * validator set is sorted and validated (positive weights, unique pubkeys,
     * 1..1024 entries) before assembly.
     */
    public static byte[] createQc(PQSignatureProvider provider, byte[] snapshotCommitment,
            byte[] checkpointHash, long checkpointChainlength, long checkpointEpoch,
            List<ValidatorModule.Entry> validatorSet, List<SnapshotVoteCodec.Vote> votes) {
        requireBytes("snapshotCommitment", snapshotCommitment, 32);
        requireBytes("checkpointHash", checkpointHash, 32);
        if (checkpointChainlength < 0) {
            throw new IllegalArgumentException("checkpointChainlength must be non-negative");
        }
        if (checkpointEpoch < 0) {
            throw new IllegalArgumentException("checkpointEpoch must be non-negative");
        }
        if (validatorSet == null || validatorSet.isEmpty()) {
            throw new IllegalArgumentException("at least one validator is required");
        }
        if (votes == null || votes.isEmpty()) {
            throw new IllegalArgumentException("at least one collected vote or signer key is"
                    + " required");
        }
        List<ValidatorModule.Entry> sorted = ValidatorModule.sortAndValidate(validatorSet);
        PQSignatureProvider effective = provider == null
                ? new BcPQSignatureProvider() : provider;
        SnapshotVoteCodec.Qc qc = SnapshotVoteCodec.assemble(effective, sorted, votes,
                snapshotCommitment, checkpointHash, checkpointChainlength, checkpointEpoch);
        byte[] encoded = qc.encode();
        if (encoded.length > SnapshotConstants.MAX_QC_BYTES) {
            throw new IllegalArgumentException("snapshot QC exceeds cap "
                    + SnapshotConstants.MAX_QC_BYTES + " bytes");
        }
        SnapshotVoteCodec.Qc decoded = SnapshotVoteCodec.Qc.decode(encoded);
        if (!Arrays.equals(decoded.encode(), encoded)) {
            throw new IllegalArgumentException("snapshot QC is not canonical");
        }
        if (!Arrays.equals(decoded.snapshotCommitment(), snapshotCommitment)
                || !Arrays.equals(decoded.checkpointHash(), checkpointHash)
                || decoded.checkpointChainlength() != checkpointChainlength
                || decoded.checkpointEpoch() != checkpointEpoch
                || !Arrays.equals(decoded.validatorSetRoot(), ValidatorModule.root(sorted))) {
            throw new IllegalArgumentException("assembled snapshot QC binding mismatch");
        }
        return encoded;
    }

    /** Signs one canonical validator vote using an explicit validator private key. */
    public static SnapshotVoteCodec.Vote signValidatorVote(PQSignatureProvider provider,
            byte[] validatorPrivateKey, byte[] snapshotCommitment, byte[] checkpointHash,
            long checkpointChainlength, long checkpointEpoch) {
        requireBytes("snapshotCommitment", snapshotCommitment, 32);
        requireBytes("checkpointHash", checkpointHash, 32);
        if (checkpointChainlength < 0 || checkpointEpoch < 0) {
            throw new IllegalArgumentException("checkpoint chainlength/epoch must be non-negative");
        }
        byte[] key = validatorPrivateKey == null ? null : validatorPrivateKey.clone();
        if (key == null || key.length == 0) {
            throw new IllegalArgumentException("validator private key is required");
        }
        try {
            byte[] pubkey = derivePublicKey(key);
            PQSignatureProvider effective = provider == null
                    ? new BcPQSignatureProvider() : provider;
            return SnapshotVoteCodec.sign(effective, key, snapshotCommitment, checkpointHash,
                    checkpointChainlength, checkpointEpoch, pubkey);
        } finally {
            if (key != null) {
                Arrays.fill(key, (byte) 0);
            }
        }
    }

    /**
     * Derives the raw 2592-byte ML-DSA-87 public key from a raw 32-byte seed or
     * 4896-byte expanded private key. Rejects other lengths/encodings.
     */
    public static byte[] derivePublicKey(byte[] privateKey) {
        if (privateKey == null || privateKey.length == 0) {
            throw new IllegalArgumentException("private key is required");
        }
        if (privateKey.length != PQConstants.ML_DSA_87_SEED_BYTES
                && privateKey.length != EXPANDED_PRIVATE_KEY_BYTES) {
            throw new IllegalArgumentException("private key must be a "
                    + PQConstants.ML_DSA_87_SEED_BYTES + "-byte ML-DSA-87 seed or "
                    + EXPANDED_PRIVATE_KEY_BYTES + "-byte expanded key");
        }
        MLDSAPrivateKeyParameters params;
        try {
            params = new MLDSAPrivateKeyParameters(MLDSAParameters.ml_dsa_87, privateKey);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("invalid ML-DSA-87 private key");
        }
        byte[] encoded = params.getEncoded();
        if (privateKey.length != PQConstants.ML_DSA_87_SEED_BYTES
                && !Arrays.equals(encoded, privateKey)) {
            throw new IllegalArgumentException("invalid ML-DSA-87 expanded private key encoding");
        }
        byte[] pubkey = params.getPublicKey();
        if (pubkey.length != PQConstants.ML_DSA_87_PUBKEY_BYTES) {
            throw new IllegalArgumentException("derived ML-DSA-87 public key has unexpected size "
                    + pubkey.length);
        }
        return pubkey;
    }

    /**
     * Writes canonical output bytes atomically (same-directory temp file plus
     * atomic rename). Fails closed if the parent directory is missing or the
     * filesystem does not support atomic moves.
     */
    public static void writeAtomic(Path target, byte[] bytes) throws IOException {
        if (target == null) {
            throw new IllegalArgumentException("output path is required");
        }
        if (bytes == null || bytes.length == 0) {
            throw new IllegalArgumentException("output bytes are required");
        }
        Path absolute = target.toAbsolutePath().normalize();
        Path parent = absolute.getParent();
        if (parent == null || !Files.isDirectory(parent)) {
            throw new IOException("output parent directory does not exist: " + parent);
        }
        if (Files.isDirectory(absolute)) {
            throw new IOException("output path is a directory: " + absolute);
        }
        Path temp = Files.createTempFile(parent, "." + absolute.getFileName() + ".", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(temp, StandardOpenOption.WRITE,
                    StandardOpenOption.TRUNCATE_EXISTING)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            try {
                Files.move(temp, absolute, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                throw new IOException("filesystem does not support atomic move for output: "
                        + absolute);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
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
            return switch (args[0]) {
                case "manifest" -> runManifest(args);
                case "qc" -> runQc(args);
                default -> {
                    usage();
                    yield 2;
                }
            };
        } catch (IllegalArgumentException | IOException e) {
            System.err.println("snapshot serving credential tool refused: " + e.getMessage());
            return 2;
        }
    }

    private static final Set<String> MANIFEST_OPTIONS = Set.of("--authority-key",
            "--authority-pubkey", "--chain-id", "--era-id", "--genesis-hash",
            "--parameters-digest", "--module-set-version", "--module", "--coverage", "--out");

    private static final Set<String> QC_OPTIONS = Set.of("--snapshot-commitment",
            "--checkpoint-hash", "--checkpoint-chainlength", "--checkpoint-epoch", "--validator",
            "--vote", "--signer-key", "--out");

    private static int runManifest(String[] args) throws IOException {
        Options options = Options.parse(args, 1, MANIFEST_OPTIONS);
        Path authorityKeyPath = Path.of(options.requireOne("--authority-key"));
        String chainId = options.requireOne("--chain-id");
        long eraId = parseLong("--era-id", options.requireOne("--era-id"));
        byte[] genesisHash = parseHex("genesisHash",
                options.requireOne("--genesis-hash"), 32);
        byte[] parametersDigest = parseHex("parametersDigest",
                options.requireOne("--parameters-digest"), 32);
        Path output = Path.of(options.requireOne("--out"));
        String authorityPubkeyPath = options.optionalOne("--authority-pubkey");
        byte[] expectedAuthorityPubkey = authorityPubkeyPath == null ? null
                : readPublicKeyFile(Path.of(authorityPubkeyPath));

        String coveragePath = options.optionalOne("--coverage");
        String moduleSetVersionValue = options.optionalOne("--module-set-version");
        List<String> moduleOptions = options.all("--module");
        int moduleSetVersion;
        Map<String, Integer> moduleVersions = new TreeMap<>();
        if (coveragePath != null) {
            if (moduleSetVersionValue != null || !moduleOptions.isEmpty()) {
                throw new IllegalArgumentException("provide either --coverage or"
                        + " --module-set-version/--module, not both");
            }
            byte[] coverageBytes = readBoundedFile(Path.of(coveragePath), MAX_COVERAGE_BYTES,
                    "coverage manifest");
            CoverageManifest coverage = CoverageManifest.decode(coverageBytes);
            if (!Arrays.equals(coverage.canonicalBytes(), coverageBytes)) {
                throw new IllegalArgumentException("coverage manifest file is not canonical");
            }
            moduleSetVersion = coverage.moduleSetVersion();
            if (coverage.schemaVersion()
                    != ModuleSelectionManifest.schemaVersion(moduleSetVersion)) {
                throw new IllegalArgumentException("coverage manifest schemaVersion disagrees with"
                        + " its moduleSetVersion");
            }
            moduleVersions.putAll(coverage.moduleVersions());
        } else {
            if (moduleSetVersionValue == null || moduleOptions.isEmpty()) {
                throw new IllegalArgumentException("either --coverage or both"
                        + " --module-set-version and --module are required");
            }
            moduleSetVersion = parseInt("--module-set-version", moduleSetVersionValue);
            for (String module : moduleOptions) {
                int separator = module.indexOf('=');
                if (separator <= 0 || separator == module.length() - 1) {
                    throw new IllegalArgumentException("--module must be name=version: " + module);
                }
                String name = module.substring(0, separator);
                int version = parseInt("module version for " + name,
                        module.substring(separator + 1));
                if (moduleVersions.put(name, version) != null) {
                    throw new IllegalArgumentException("duplicate module option: " + name);
                }
            }
        }

        byte[] authorityPrivateKey = readPrivateKeyFile(authorityKeyPath);
        byte[] manifestBytes;
        try {
            manifestBytes = createSignedManifest(new BcPQSignatureProvider(), authorityPrivateKey,
                    expectedAuthorityPubkey, chainId, eraId, genesisHash, moduleSetVersion,
                    moduleVersions, parametersDigest);
        } finally {
            Arrays.fill(authorityPrivateKey, (byte) 0);
        }
        writeAtomic(output, manifestBytes);
        System.out.println("wrote canonical signed ModuleSelectionManifest: " + output
                + " (bytes=" + manifestBytes.length + ", moduleSetVersion=" + moduleSetVersion
                + ", modules=" + moduleVersions.size() + ")");
        return 0;
    }

    private static int runQc(String[] args) throws IOException {
        Options options = Options.parse(args, 1, QC_OPTIONS);
        byte[] snapshotCommitment = parseHex("snapshotCommitment",
                options.requireOne("--snapshot-commitment"), 32);
        byte[] checkpointHash = parseHex("checkpointHash",
                options.requireOne("--checkpoint-hash"), 32);
        long checkpointChainlength = parseLong("--checkpoint-chainlength",
                options.requireOne("--checkpoint-chainlength"));
        long checkpointEpoch = parseLong("--checkpoint-epoch",
                options.requireOne("--checkpoint-epoch"));
        Path output = Path.of(options.requireOne("--out"));

        List<String> validatorOptions = options.all("--validator");
        if (validatorOptions.isEmpty()) {
            throw new IllegalArgumentException("at least one --validator pubkey-file:weight is"
                    + " required");
        }
        List<ValidatorModule.Entry> validatorSet = new ArrayList<>();
        for (String validator : validatorOptions) {
            int separator = validator.lastIndexOf(':');
            if (separator <= 0 || separator == validator.length() - 1) {
                throw new IllegalArgumentException("--validator must be pubkey-file:weight: "
                        + validator);
            }
            String pathText = validator.substring(0, separator);
            BigInteger weight = parseWeight(validator.substring(separator + 1));
            byte[] pubkey = readPublicKeyFile(Path.of(pathText));
            validatorSet.add(new ValidatorModule.Entry(pubkey, weight));
        }
        List<ValidatorModule.Entry> sorted = ValidatorModule.sortAndValidate(validatorSet);

        List<SnapshotVoteCodec.Vote> votes = new ArrayList<>();
        for (String votePath : options.all("--vote")) {
            byte[] voteBytes = readBoundedFile(Path.of(votePath),
                    SnapshotConstants.MAX_VOTE_BYTES, "snapshot vote");
            votes.add(SnapshotVoteCodec.Vote.decode(voteBytes));
        }
        for (String signerKeyPath : options.all("--signer-key")) {
            byte[] validatorPrivateKey = readPrivateKeyFile(Path.of(signerKeyPath));
            try {
                byte[] pubkey = derivePublicKey(validatorPrivateKey);
                if (!containsPubkey(sorted, pubkey)) {
                    throw new IllegalArgumentException("signer key is not in the configured"
                            + " validator set: " + signerKeyPath);
                }
                votes.add(signValidatorVote(new BcPQSignatureProvider(), validatorPrivateKey,
                        snapshotCommitment, checkpointHash, checkpointChainlength,
                        checkpointEpoch));
            } finally {
                Arrays.fill(validatorPrivateKey, (byte) 0);
            }
        }
        if (votes.isEmpty()) {
            throw new IllegalArgumentException("at least one --vote or --signer-key is required");
        }
        byte[] qcBytes = createQc(new BcPQSignatureProvider(), snapshotCommitment, checkpointHash,
                checkpointChainlength, checkpointEpoch, sorted, votes);
        writeAtomic(output, qcBytes);
        SnapshotVoteCodec.Qc qc = SnapshotVoteCodec.Qc.decode(qcBytes);
        System.out.println("wrote canonical snapshot QC: " + output + " (bytes="
                + qcBytes.length + ", signatures=" + qc.signatureCount()
                + ", checkpointChainlength=" + checkpointChainlength
                + ", checkpointEpoch=" + checkpointEpoch + ")");
        return 0;
    }

    private static boolean containsPubkey(List<ValidatorModule.Entry> sorted, byte[] pubkey) {
        for (ValidatorModule.Entry entry : sorted) {
            if (Arrays.equals(entry.pubkey(), pubkey)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] readPrivateKeyFile(Path path) throws IOException {
        byte[] raw = readBoundedFile(path, MAX_PRIVATE_KEY_BYTES, "private key");
        byte[] decoded = decodeHexTextIfKey(raw);
        byte[] key = decoded != null ? decoded : raw;
        if (key.length != PQConstants.ML_DSA_87_SEED_BYTES
                && key.length != EXPANDED_PRIVATE_KEY_BYTES) {
            throw new IllegalArgumentException("private key file must contain a "
                    + PQConstants.ML_DSA_87_SEED_BYTES + "-byte ML-DSA-87 seed or "
                    + EXPANDED_PRIVATE_KEY_BYTES + "-byte expanded key: " + path);
        }
        return key;
    }

    private static byte[] readPublicKeyFile(Path path) throws IOException {
        byte[] raw = readBoundedFile(path, MAX_PUBLIC_KEY_BYTES, "public key");
        if (raw.length == PQConstants.ML_DSA_87_PUBKEY_BYTES) {
            return raw;
        }
        String text = new String(raw, StandardCharsets.US_ASCII).trim();
        if (text.length() == PQConstants.ML_DSA_87_PUBKEY_BYTES * 2 && isHex(text)) {
            return HexFormat.of().parseHex(text);
        }
        throw new IllegalArgumentException("public key file must contain a raw "
                + PQConstants.ML_DSA_87_PUBKEY_BYTES + "-byte ML-DSA-87 pubkey or its hex"
                + " encoding: " + path);
    }

    private static byte[] decodeHexTextIfKey(byte[] raw) {
        String text = new String(raw, StandardCharsets.US_ASCII).trim();
        if ((text.length() == PQConstants.ML_DSA_87_SEED_BYTES * 2
                || text.length() == EXPANDED_PRIVATE_KEY_BYTES * 2) && isHex(text)) {
            return HexFormat.of().parseHex(text);
        }
        return null;
    }

    private static boolean isHex(String text) {
        if (text.isEmpty() || (text.length() & 1) != 0) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            boolean hex = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
                    || (c >= 'A' && c <= 'F');
            if (!hex) {
                return false;
            }
        }
        return true;
    }

    private static byte[] readBoundedFile(Path path, int cap, String what) throws IOException {
        try {
            if (!Files.isRegularFile(path)) {
                throw new IOException(what + " file is missing or not a regular file: " + path);
            }
            long size = Files.size(path);
            if (size <= 0) {
                throw new IOException(what + " file is empty: " + path);
            }
            if (size > cap) {
                throw new IOException(what + " file exceeds cap " + cap + " bytes: " + path);
            }
            return Files.readAllBytes(path);
        } catch (InvalidPathException e) {
            throw new IllegalArgumentException(what + " path is invalid: " + path);
        }
    }

    private static byte[] parseHex(String label, String value, int expectedBytes) {
        if (value == null) {
            throw new IllegalArgumentException(label + " is required");
        }
        String trimmed = value.trim();
        if (trimmed.length() != expectedBytes * 2 || !isHex(trimmed)) {
            throw new IllegalArgumentException(label + " must be " + (expectedBytes * 2)
                    + " hex characters");
        }
        return HexFormat.of().parseHex(trimmed);
    }

    private static long parseLong(String label, String value) {
        try {
            long parsed = Long.parseLong(value.trim());
            if (parsed < 0) {
                throw new IllegalArgumentException(label + " must be non-negative");
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(label + " must be a non-negative integer");
        }
    }

    private static int parseInt(String label, String value) {
        try {
            int parsed = Integer.parseInt(value.trim());
            if (parsed < 0) {
                throw new IllegalArgumentException(label + " must be non-negative");
            }
            return parsed;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(label + " must be a non-negative integer");
        }
    }

    private static BigInteger parseWeight(String value) {
        try {
            BigInteger weight = new BigInteger(value.trim());
            if (weight.signum() <= 0) {
                throw new IllegalArgumentException("validator weight must be positive");
            }
            return weight;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("validator weight must be a positive integer");
        }
    }

    private static void requireBytes(String label, byte[] value, int length) {
        if (value == null || value.length != length) {
            throw new IllegalArgumentException(label + " must be " + length + " bytes");
        }
    }

    private static void usage() {
        System.err.println("usage: SnapshotServingCredentialTool manifest --authority-key <file>"
                + " [--authority-pubkey <file>] --chain-id <id> --era-id <n>"
                + " --genesis-hash <64-hex> --parameters-digest <64-hex>"
                + " (--coverage <file> | --module-set-version <n> --module <name=version>...)"
                + " --out <file>");
        System.err.println("       SnapshotServingCredentialTool qc --snapshot-commitment <64-hex>"
                + " --checkpoint-hash <64-hex> --checkpoint-chainlength <n>"
                + " --checkpoint-epoch <n> --validator <pubkey-file>:<weight>..."
                + " [--vote <vote-file>...] [--signer-key <key-file>...] --out <file>");
    }

    private static final class Options {
        private final Map<String, List<String>> values = new LinkedHashMap<>();

        static Options parse(String[] args, int start, Set<String> allowed) {
            Options options = new Options();
            for (int i = start; i < args.length; i++) {
                String flag = args[i];
                if (!allowed.contains(flag)) {
                    throw new IllegalArgumentException("unknown option: " + flag);
                }
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("missing value for option " + flag);
                }
                options.values.computeIfAbsent(flag, k -> new ArrayList<>())
                        .add(args[++i]);
            }
            return options;
        }

        String optionalOne(String flag) {
            List<String> entries = values.get(flag);
            if (entries == null || entries.isEmpty()) {
                return null;
            }
            if (entries.size() > 1) {
                throw new IllegalArgumentException("option may only be given once: " + flag);
            }
            return entries.get(0);
        }

        String requireOne(String flag) {
            String value = optionalOne(flag);
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException("missing required option " + flag);
            }
            return value;
        }

        List<String> all(String flag) {
            List<String> entries = values.get(flag);
            return entries == null ? List.of() : List.copyOf(entries);
        }
    }
}
