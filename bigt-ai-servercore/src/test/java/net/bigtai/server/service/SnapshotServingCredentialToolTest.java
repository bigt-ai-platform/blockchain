package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.bigtai.crypto.pq.BcPQSignatureProvider;
import net.bigtai.crypto.pq.PQSignatureProvider;
import net.bigtai.state.ModuleSelectionManifest;
import net.bigtai.state.StateCodec;
import net.bigtai.state.SnapshotVoteCodec;
import net.bigtai.state.ValidatorModule;

/** Fixture tests for operator-only signed manifest/QC generation tooling. */
class SnapshotServingCredentialToolTest {

    private static final BcPQSignatureProvider PROVIDER = new BcPQSignatureProvider();

    @TempDir
    Path tempDir;

    private static SnapshotRuntimeSettings inlineCredentials(byte[] manifestBytes, byte[] qcBytes) {
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.getServing().setManifestBase64(Base64.getEncoder().encodeToString(manifestBytes));
        settings.getServing().setQcBase64(Base64.getEncoder().encodeToString(qcBytes));
        return settings;
    }

    private static SnapshotServingCredentials credentials(
            SnapshotServingCredentialsTest.Fixture fx, SnapshotRuntimeSettings settings) {
        SnapshotServingCredentials credentials = new SnapshotServingCredentials();
        credentials.configure(settings, fx.params);
        return credentials;
    }

    private static List<SnapshotVoteCodec.Vote> votes(
            SnapshotServingCredentialsTest.Fixture fx, byte[] commitment, byte[] checkpointHash,
            long chainlength, long epoch, int count) {
        List<SnapshotVoteCodec.Vote> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            PQSignatureProvider.KeyPair pair = fx.validatorPairs.get(i);
            out.add(SnapshotServingCredentialTool.signValidatorVote(PROVIDER, pair.privateKey(),
                    commitment, checkpointHash, chainlength, epoch));
        }
        return out;
    }

    @Test
    void manifestToolOutputValidatesAndWrongKeysOrFieldsFail() throws Exception {
        SnapshotServingCredentialsTest.Fixture fx = new SnapshotServingCredentialsTest.Fixture();
        assertArrayEquals(fx.authority.publicKey(),
                SnapshotServingCredentialTool.derivePublicKey(fx.authority.privateKey()));

        byte[] manifestBytes = SnapshotServingCredentialTool.createSignedManifest(PROVIDER,
                fx.authority.privateKey(), fx.authority.publicKey(), fx.chainId, fx.eraId,
                fx.genesis, 1, fx.moduleVersions, fx.params.consensusDigest());
        assertArrayEquals(fx.manifestBytes, manifestBytes);

        SnapshotServingCredentials.Resolution valid = credentials(fx,
                inlineCredentials(manifestBytes, fx.qcBytes)).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.VALID, valid.status(), valid.reason());

        // A 32-byte ML-DSA-87 seed is accepted as well (FIPS seed form, not the
        // provider's deterministic RNG seed). The returned manifest is canonical
        // and self-verifies against the derived public key.
        byte[] fipsSeed = filled(0x7A, 32);
        byte[] fipsPubkey = SnapshotServingCredentialTool.derivePublicKey(fipsSeed);
        byte[] fromSeed = SnapshotServingCredentialTool.createSignedManifest(PROVIDER, fipsSeed,
                fipsPubkey, fx.chainId, fx.eraId, fx.genesis, 1,
                fx.moduleVersions, fx.params.consensusDigest());
        assertEquals(fx.chainId, ModuleSelectionManifest.Manifest.decode(fromSeed).chainId());
        ModuleSelectionManifest.verify(PROVIDER,
                ModuleSelectionManifest.Manifest.decode(fromSeed), fipsPubkey, fx.chainId,
                fx.eraId, fx.genesis, fx.params.consensusDigest());

        // Wrong key with an expected pubkey is refused by the tool before signing.
        IllegalArgumentException wrongKey = assertThrows(IllegalArgumentException.class,
                () -> SnapshotServingCredentialTool.createSignedManifest(PROVIDER,
                        fx.otherAuthority.privateKey(), fx.authority.publicKey(), fx.chainId,
                        fx.eraId, fx.genesis, 1, fx.moduleVersions,
                        fx.params.consensusDigest()));
        assertTrue(wrongKey.getMessage().contains("does not match"), wrongKey.getMessage());

        // A manifest signed by a different key fails closed in node validation.
        byte[] otherKeyManifest = SnapshotServingCredentialTool.createSignedManifest(PROVIDER,
                fx.otherAuthority.privateKey(), null, fx.chainId, fx.eraId, fx.genesis, 1,
                fx.moduleVersions, fx.params.consensusDigest());
        assertEquals(SnapshotServingCredentials.Status.REFUSED, credentials(fx,
                inlineCredentials(otherKeyManifest, fx.qcBytes)).resolve(fx.result).status());

        // Wrong manifest fields also fail closed in node validation.
        byte[] wrongChain = SnapshotServingCredentialTool.createSignedManifest(PROVIDER,
                fx.authority.privateKey(), fx.authority.publicKey(), "other-chain", fx.eraId,
                fx.genesis, 1, fx.moduleVersions, fx.params.consensusDigest());
        TreeMap<String, Integer> otherModules = new TreeMap<>(Map.of("core", 1, "validator", 2));
        byte[] wrongModules = SnapshotServingCredentialTool.createSignedManifest(PROVIDER,
                fx.authority.privateKey(), fx.authority.publicKey(), fx.chainId, fx.eraId,
                fx.genesis, 1, otherModules, fx.params.consensusDigest());
        byte[] wrongParams = SnapshotServingCredentialTool.createSignedManifest(PROVIDER,
                fx.authority.privateKey(), fx.authority.publicKey(), fx.chainId, fx.eraId,
                fx.genesis, 1, fx.moduleVersions, new byte[32]);
        for (byte[] wrong : List.of(wrongChain, wrongModules, wrongParams)) {
            assertEquals(SnapshotServingCredentials.Status.REFUSED,
                    credentials(fx, inlineCredentials(wrong, fx.qcBytes)).resolve(fx.result)
                            .status());
        }

        // Tool refuses invalid/truncated key material and field lengths.
        assertThrows(IllegalArgumentException.class,
                () -> SnapshotServingCredentialTool.createSignedManifest(PROVIDER,
                        new byte[10], null, fx.chainId, fx.eraId, fx.genesis, 1,
                        fx.moduleVersions, fx.params.consensusDigest()));
        assertThrows(IllegalArgumentException.class,
                () -> SnapshotServingCredentialTool.createSignedManifest(PROVIDER,
                        fx.authority.privateKey(), fx.authority.publicKey(), fx.chainId,
                        fx.eraId, new byte[31], 1, fx.moduleVersions,
                        fx.params.consensusDigest()));
        assertThrows(IllegalArgumentException.class,
                () -> SnapshotServingCredentialTool.createSignedManifest(PROVIDER,
                        fx.authority.privateKey(), fx.authority.publicKey(), "", fx.eraId,
                        fx.genesis, 1, fx.moduleVersions, fx.params.consensusDigest()));
    }

    @Test
    void qcToolOutputValidatesAndWrongInputsFail() throws Exception {
        SnapshotServingCredentialsTest.Fixture fx = new SnapshotServingCredentialsTest.Fixture();
        byte[] commitment = fx.built.body().snapshotCommitment();
        List<SnapshotVoteCodec.Vote> signedVotes = votes(fx, commitment, fx.checkpoint, CL, EPOCH,
                3);
        byte[] qcBytes = SnapshotServingCredentialTool.createQc(PROVIDER, commitment,
                fx.checkpoint, CL, EPOCH, fx.validators, signedVotes);
        assertArrayEquals(fx.qcBytes, qcBytes);

        SnapshotServingCredentials.Resolution valid = credentials(fx,
                inlineCredentials(fx.manifestBytes, qcBytes)).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.VALID, valid.status(), valid.reason());

        // Wrong commitment yields a canonical QC that does not bind the computed body.
        byte[] otherCommitment = SnapshotVoteCodec.snapshotCommitment(
                new byte[32]);
        byte[] otherCommitmentQc = SnapshotServingCredentialTool.createQc(PROVIDER,
                otherCommitment, fx.checkpoint, CL, EPOCH, fx.validators,
                votes(fx, otherCommitment, fx.checkpoint, CL, EPOCH, 3));
        assertEquals(SnapshotServingCredentials.Status.REFUSED, credentials(fx,
                inlineCredentials(fx.manifestBytes, otherCommitmentQc)).resolve(fx.result)
                .status());

        // Wrong checkpoint hash yields a QC refused by node validation.
        byte[] otherCheckpoint = new byte[32];
        Arrays.fill(otherCheckpoint, (byte) 0x77);
        byte[] wrongCheckpointQc = SnapshotServingCredentialTool.createQc(PROVIDER, commitment,
                otherCheckpoint, CL, EPOCH, fx.validators,
                votes(fx, commitment, otherCheckpoint, CL, EPOCH, 3));
        assertEquals(SnapshotServingCredentials.Status.REFUSED, credentials(fx,
                inlineCredentials(fx.manifestBytes, wrongCheckpointQc)).resolve(fx.result)
                .status());

        // Missing strict supermajority / duplicate signer / unknown signer are refused.
        List<SnapshotVoteCodec.Vote> oneVote = votes(fx, commitment, fx.checkpoint, CL, EPOCH,
                1);
        assertThrows(RuntimeException.class, () -> SnapshotServingCredentialTool.createQc(
                PROVIDER, commitment, fx.checkpoint, CL, EPOCH, fx.validators, oneVote));
        List<SnapshotVoteCodec.Vote> duplicate = new ArrayList<>(signedVotes);
        duplicate.add(signedVotes.get(0));
        assertThrows(RuntimeException.class, () -> SnapshotServingCredentialTool.createQc(
                PROVIDER, commitment, fx.checkpoint, CL, EPOCH, fx.validators, duplicate));

        PQSignatureProvider.KeyPair outsider = PROVIDER.generateKeyPair(
                net.bigtai.crypto.pq.PQConstants.ALG_ML_DSA_87, filled(0x55, 32));
        SnapshotVoteCodec.Vote outsiderVote = SnapshotServingCredentialTool.signValidatorVote(
                PROVIDER, outsider.privateKey(), commitment, fx.checkpoint, CL, EPOCH);
        List<SnapshotVoteCodec.Vote> withOutsider = new ArrayList<>(signedVotes);
        withOutsider.add(outsiderVote);
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> SnapshotServingCredentialTool.createQc(PROVIDER, commitment, fx.checkpoint,
                        CL, EPOCH, fx.validators, withOutsider));

        // Wrong validator set (signers not in set) is refused.
        List<ValidatorModule.Entry> otherSet = ValidatorModule.sortAndValidate(List.of(
                new ValidatorModule.Entry(outsider.publicKey(), BigInteger.ONE)));
        assertThrows(RuntimeException.class, () -> SnapshotServingCredentialTool.createQc(
                PROVIDER, commitment, fx.checkpoint, CL, EPOCH, otherSet, signedVotes));

        // Invalid field sizes/weights are refused.
        assertThrows(IllegalArgumentException.class, () -> SnapshotServingCredentialTool.createQc(
                PROVIDER, new byte[31], fx.checkpoint, CL, EPOCH, fx.validators, signedVotes));
        assertThrows(IllegalArgumentException.class, () -> SnapshotServingCredentialTool.createQc(
                PROVIDER, commitment, fx.checkpoint, -1, EPOCH, fx.validators, signedVotes));
        assertThrows(RuntimeException.class, () -> SnapshotServingCredentialTool.createQc(
                PROVIDER, commitment, fx.checkpoint, CL, EPOCH,
                List.of(new ValidatorModule.Entry(outsider.publicKey(), BigInteger.ZERO)),
                signedVotes));
    }

    @Test
    void cliWritesCanonicalFilesAtomicallyAndRefusesInvalidInputs() throws Exception {
        SnapshotServingCredentialsTest.Fixture fx = new SnapshotServingCredentialsTest.Fixture();
        Path keyFile = tempDir.resolve("authority.key");
        Files.write(keyFile, fx.authority.privateKey());
        Path pubFile = tempDir.resolve("authority.pub");
        Files.write(pubFile, fx.authority.publicKey());
        Path manifestOut = tempDir.resolve("manifest.bin");

        int manifestExit = SnapshotServingCredentialTool.run(new String[] {
                "manifest",
                "--authority-key", keyFile.toString(),
                "--authority-pubkey", pubFile.toString(),
                "--chain-id", fx.chainId,
                "--era-id", Long.toString(fx.eraId),
                "--genesis-hash", HexFormat.of().formatHex(fx.genesis),
                "--parameters-digest", HexFormat.of().formatHex(fx.params.consensusDigest()),
                "--module-set-version", "1",
                "--module", "core=1",
                "--module", "lookback=1",
                "--module", "validator=1",
                "--out", manifestOut.toString() });
        assertEquals(0, manifestExit);
        assertArrayEquals(fx.manifestBytes, Files.readAllBytes(manifestOut));

        // Coverage-file input path produces the same canonical manifest.
        Path coverageFile = tempDir.resolve("coverage.bin");
        Files.write(coverageFile, fx.coverage.canonicalBytes());
        Path manifestViaCoverage = tempDir.resolve("manifest-coverage.bin");
        assertEquals(0, SnapshotServingCredentialTool.run(new String[] {
                "manifest",
                "--authority-key", keyFile.toString(),
                "--chain-id", fx.chainId,
                "--era-id", Long.toString(fx.eraId),
                "--genesis-hash", HexFormat.of().formatHex(fx.genesis),
                "--parameters-digest", HexFormat.of().formatHex(fx.params.consensusDigest()),
                "--coverage", coverageFile.toString(),
                "--out", manifestViaCoverage.toString() }));
        assertArrayEquals(fx.manifestBytes, Files.readAllBytes(manifestViaCoverage));

        // Hex seed key files are also accepted; compare against the same tool call.
        byte[] fipsSeed = filled(0x7A, 32);
        byte[] fipsPubkey = SnapshotServingCredentialTool.derivePublicKey(fipsSeed);
        byte[] expectedSeedManifest = SnapshotServingCredentialTool.createSignedManifest(
                PROVIDER, fipsSeed, fipsPubkey, fx.chainId, fx.eraId, fx.genesis, 1,
                fx.moduleVersions, fx.params.consensusDigest());
        Path seedKey = tempDir.resolve("authority-seed.hex");
        Files.writeString(seedKey, HexFormat.of().formatHex(fipsSeed) + "\n",
                StandardCharsets.US_ASCII);
        Path manifestViaSeed = tempDir.resolve("manifest-seed.bin");
        assertEquals(0, SnapshotServingCredentialTool.run(new String[] {
                "manifest",
                "--authority-key", seedKey.toString(),
                "--chain-id", fx.chainId,
                "--era-id", Long.toString(fx.eraId),
                "--genesis-hash", HexFormat.of().formatHex(fx.genesis),
                "--parameters-digest", HexFormat.of().formatHex(fx.params.consensusDigest()),
                "--module-set-version", "1",
                "--module", "core=1",
                "--module", "lookback=1",
                "--module", "validator=1",
                "--out", manifestViaSeed.toString() }));
        assertArrayEquals(expectedSeedManifest, Files.readAllBytes(manifestViaSeed));

        // Build validator pubkey/signer-key files and a canonical vote file.
        List<String> qcArgs = new ArrayList<>(List.of(
                "qc",
                "--snapshot-commitment", HexFormat.of().formatHex(
                        fx.built.body().snapshotCommitment()),
                "--checkpoint-hash", HexFormat.of().formatHex(fx.checkpoint),
                "--checkpoint-chainlength", Long.toString(CL),
                "--checkpoint-epoch", Long.toString(EPOCH)));
        for (int i = 0; i < fx.validatorPairs.size(); i++) {
            Path validatorPub = tempDir.resolve("validator-" + i + ".pub");
            Files.write(validatorPub, fx.validatorPairs.get(i).publicKey());
            qcArgs.add("--validator");
            qcArgs.add(validatorPub + ":1");
        }
        for (int i = 0; i < 3; i++) {
            Path signerKey = tempDir.resolve("validator-" + i + ".key");
            Files.write(signerKey, fx.validatorPairs.get(i).privateKey());
            qcArgs.add("--signer-key");
            qcArgs.add(signerKey.toString());
        }
        Path qcOut = tempDir.resolve("qc.bin");
        qcArgs.add("--out");
        qcArgs.add(qcOut.toString());
        assertEquals(0, SnapshotServingCredentialTool.run(qcArgs.toArray(String[]::new)));
        assertArrayEquals(fx.qcBytes, Files.readAllBytes(qcOut));

        // Also accept pre-signed canonical vote files.
        Path voteFile = tempDir.resolve("vote-0.bin");
        List<SnapshotVoteCodec.Vote> fixtureVotes = votes(fx,
                fx.built.body().snapshotCommitment(), fx.checkpoint, CL, EPOCH, 3);
        Files.write(voteFile, fixtureVotes.get(0).encode());
        List<String> voteQcArgs = new ArrayList<>(List.of(
                "qc",
                "--snapshot-commitment", HexFormat.of().formatHex(
                        fx.built.body().snapshotCommitment()),
                "--checkpoint-hash", HexFormat.of().formatHex(fx.checkpoint),
                "--checkpoint-chainlength", Long.toString(CL),
                "--checkpoint-epoch", Long.toString(EPOCH)));
        for (int i = 0; i < fx.validatorPairs.size(); i++) {
            voteQcArgs.add("--validator");
            voteQcArgs.add(tempDir.resolve("validator-" + i + ".pub") + ":1");
        }
        // Add the three canonical votes.
        for (int i = 0; i < 3; i++) {
            Path vote = tempDir.resolve("vote-" + i + ".bin");
            Files.write(vote, fixtureVotes.get(i).encode());
            voteQcArgs.add("--vote");
            voteQcArgs.add(vote.toString());
        }
        Path voteQcOut = tempDir.resolve("qc-from-votes.bin");
        voteQcArgs.add("--out");
        voteQcArgs.add(voteQcOut.toString());
        assertEquals(0, SnapshotServingCredentialTool.run(voteQcArgs.toArray(String[]::new)));
        assertArrayEquals(fx.qcBytes, Files.readAllBytes(voteQcOut));

        // Node validation accepts the CLI-written files (with a trust anchor too).
        Path anchorFile = tempDir.resolve("anchor.bin");
        Files.write(anchorFile, validAnchor(fx).encode());
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.getServing().setManifestPath(manifestOut.toString());
        settings.getServing().setQcPath(qcOut.toString());
        settings.getServing().setTrustAnchorPath(anchorFile.toString());
        SnapshotServingCredentials.Resolution resolved =
                credentials(fx, settings).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.VALID, resolved.status(),
                resolved.reason());

        // Atomic writes replace existing content and leave no temp files behind.
        byte[] replacement = "replacement".getBytes(StandardCharsets.US_ASCII);
        SnapshotServingCredentialTool.writeAtomic(manifestOut, replacement);
        assertArrayEquals(replacement, Files.readAllBytes(manifestOut));
        try (var stream = Files.list(tempDir)) {
            assertFalse(stream.anyMatch(p -> p.getFileName().toString().endsWith(".tmp")),
                    "atomic temp file was left behind");
        }
        assertThrows(IOException.class, () -> SnapshotServingCredentialTool.writeAtomic(
                tempDir.resolve("missing-dir/out.bin"), replacement));

        // Refuses missing fields, wrong expected key, and bad validator weights.
        Path badOut = tempDir.resolve("should-not-exist.bin");
        assertEquals(2, SnapshotServingCredentialTool.run(new String[] {
                "manifest", "--authority-key", keyFile.toString(), "--out", badOut.toString() }));
        assertFalse(Files.exists(badOut));

        Path wrongPub = tempDir.resolve("wrong.pub");
        Files.write(wrongPub, fx.otherAuthority.publicKey());
        int wrongKeyExit = SnapshotServingCredentialTool.run(new String[] {
                "manifest",
                "--authority-key", keyFile.toString(),
                "--authority-pubkey", wrongPub.toString(),
                "--chain-id", fx.chainId,
                "--era-id", Long.toString(fx.eraId),
                "--genesis-hash", HexFormat.of().formatHex(fx.genesis),
                "--parameters-digest", HexFormat.of().formatHex(fx.params.consensusDigest()),
                "--module-set-version", "1",
                "--module", "core=1",
                "--module", "validator=1",
                "--out", badOut.toString() });
        assertEquals(2, wrongKeyExit);
        assertFalse(Files.exists(badOut));

        int badWeightExit = SnapshotServingCredentialTool.run(new String[] {
                "qc",
                "--snapshot-commitment", HexFormat.of().formatHex(
                        fx.built.body().snapshotCommitment()),
                "--checkpoint-hash", HexFormat.of().formatHex(fx.checkpoint),
                "--checkpoint-chainlength", Long.toString(CL),
                "--checkpoint-epoch", Long.toString(EPOCH),
                "--validator", tempDir.resolve("validator-0.pub") + ":0",
                "--vote", voteFile.toString(),
                "--out", badOut.toString() });
        assertEquals(2, badWeightExit);
        assertFalse(Files.exists(badOut));

        // Signer key outside the configured validator set is refused by the CLI.
        Path outsiderKey = tempDir.resolve("outsider.key");
        Files.write(outsiderKey,
                PROVIDER.generateKeyPair(net.bigtai.crypto.pq.PQConstants.ALG_ML_DSA_87,
                        filled(0x66, 32)).privateKey());
        int outsiderExit = SnapshotServingCredentialTool.run(new String[] {
                "qc",
                "--snapshot-commitment", HexFormat.of().formatHex(
                        fx.built.body().snapshotCommitment()),
                "--checkpoint-hash", HexFormat.of().formatHex(fx.checkpoint),
                "--checkpoint-chainlength", Long.toString(CL),
                "--checkpoint-epoch", Long.toString(EPOCH),
                "--validator", tempDir.resolve("validator-0.pub") + ":1",
                "--signer-key", outsiderKey.toString(),
                "--out", badOut.toString() });
        assertEquals(2, outsiderExit);
        assertFalse(Files.exists(badOut));
    }

    private static final long CL = 5000L;
    private static final long EPOCH = 625L;

    private static byte[] filled(int value, int length) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private static net.bigtai.state.TrustAnchorCodec.TrustAnchor validAnchor(
            SnapshotServingCredentialsTest.Fixture fx) {
        List<net.bigtai.state.TrustAnchorCodec.Validator> validators = new ArrayList<>();
        for (int i = 0; i < fx.validators.size(); i++) {
            ValidatorModule.Entry entry = fx.validators.get(i);
            validators.add(new net.bigtai.state.TrustAnchorCodec.Validator(entry.pubkey(),
                    entry.weight(), i));
        }
        return new net.bigtai.state.TrustAnchorCodec.TrustAnchor(
                net.bigtai.state.TrustAnchorCodec.VERSION, fx.built.body().schemaVersion(),
                fx.built.body().ruleVersion(), fx.chainId, fx.eraId, fx.genesis,
                fx.params.consensusDigest(), fx.checkpoint, CL, 40_000L, EPOCH,
                ValidatorModule.root(fx.validators), validators);
    }
}
