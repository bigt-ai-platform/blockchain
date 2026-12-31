package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.crypto.pq.BcPQSignatureProvider;
import net.bigtai.crypto.pq.PQConstants;
import net.bigtai.crypto.pq.PQSignatureProvider;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.state.CoverageManifest;
import net.bigtai.state.LookbackCodec;
import net.bigtai.state.ModuleSelectionManifest;
import net.bigtai.state.SnapshotConstants;
import net.bigtai.state.SnapshotRecords.SnapshotFloor;
import net.bigtai.state.SnapshotVoteCodec;
import net.bigtai.state.StateCodec;
import net.bigtai.state.StateSnapshotBuilder;
import net.bigtai.state.StateTree;
import net.bigtai.state.TrustAnchorCodec;
import net.bigtai.state.ValidatorModule;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.store.SnapshotComputation;
import net.bigtai.store.SnapshotFloorAssembler;
import net.bigtai.store.SnapshotStateRowSource;
import net.bigtai.store.VerifiedFloorFixture;

/** Tests for operator-signed serving credentials (manifest + QC) and wiring. */
class SnapshotServingCredentialsTest {

    private static final BcPQSignatureProvider PROVIDER = new BcPQSignatureProvider();
    private static final long CL = 5000L;
    private static final long SLOT = 40_000L;
    private static final long EPOCH = 625L;

    private static byte[] filled(int value, int length) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private static PQSignatureProvider.KeyPair key(int seedByte) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) seedByte);
        return PROVIDER.generateKeyPair(PQConstants.ALG_ML_DSA_87, seed);
    }

    static final class Fixture {
        final PQSignatureProvider.KeyPair authority = key(1);
        final PQSignatureProvider.KeyPair otherAuthority = key(2);
        final List<PQSignatureProvider.KeyPair> validatorPairs;
        final List<ValidatorModule.Entry> validators;
        final NetworkParameters params;
        final String chainId;
        final long eraId = 0L;
        final byte[] genesis = filled(3, 32);
        final byte[] checkpoint = filled(4, 32);
        final TreeMap<String, Integer> moduleVersions = new TreeMap<>(
                Map.of("core", 1, "lookback", 1, "validator", 1));
        final CoverageManifest coverage = CoverageManifest.baseline(moduleVersions);
        final ValidatorModuleBuilder.Result validatorResult;
        final StateSnapshotBuilder.Result built;
        final Map<String, List<StateTree.Leaf>> moduleLeaves;
        final SnapshotFloorAssembler.Bundle floorBundle;
        final SnapshotComputation.Result result;
        final byte[] manifestBytes;
        final byte[] qcBytes;
        final SnapshotVoteCodec.Qc qc;

        Fixture() throws Exception {
            params = new TestParams();
            params.setSlotsPerEpoch(SnapshotConstants.SLOTS_PER_EPOCH);
            params.setModuleSetAuthorityPubkey(authority.publicKey());
            chainId = params.getChainId();
            List<PQSignatureProvider.KeyPair> pairs = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                pairs.add(key(10 + i));
            }
            pairs.sort(Comparator.comparing(PQSignatureProvider.KeyPair::publicKey,
                    StateCodec::compareUnsigned));
            validatorPairs = List.copyOf(pairs);
            List<ValidatorModule.Entry> entries = new ArrayList<>();
            for (PQSignatureProvider.KeyPair pair : validatorPairs) {
                entries.add(new ValidatorModule.Entry(pair.publicKey(), java.math.BigInteger.ONE));
            }
            validators = List.copyOf(entries);
            validatorResult = ValidatorModuleBuilder.fromEntries(validators);

            Map<String, List<StateTree.Leaf>> leaves = new LinkedHashMap<>();
            leaves.put("core", List.of(new StateTree.Leaf(
                    StateTree.keyMaterial("outputs", new StateCodec.Writer().u64(0).toBytes()),
                    "serving-value".getBytes(StandardCharsets.UTF_8))));
            // Authenticated lookback evidence: the finality singleton, the
            // checkpoint-epoch ckpt binding and the (empty) floorterm rows.
            long ckptBoundaryChainlength = Math.min(CL,
                    EPOCH * SnapshotConstants.SLOTS_PER_EPOCH);
            byte[] ckptBoundaryHash = ckptBoundaryChainlength == CL
                    ? checkpoint
                    : filled(13, 32);
            leaves.put("lookback", List.of(
                    new LookbackCodec.FinalityEntry(EPOCH - 1L, filled(12, 32), true).toLeaf(),
                    new LookbackCodec.HdrchainEntry(
                            SnapshotConstants.expectedHeaderAnchorChainlength(CL,
                                    SnapshotConstants.SLOTS_PER_EPOCH),
                            filled(10, 32)).toLeaf(),
                    new LookbackCodec.CkptEntry(EPOCH, ckptBoundaryHash, ckptBoundaryChainlength,
                            true, false).toLeaf(),
                    new LookbackCodec.CkptEntry(EPOCH - 1L, filled(12, 32),
                            Math.min(CL, (EPOCH - 1L) * SnapshotConstants.SLOTS_PER_EPOCH),
                            true, true).toLeaf(),
                    new LookbackCodec.JustEntry(EPOCH, EPOCH - 1L, filled(12, 32), EPOCH,
                            ckptBoundaryHash, true).toLeaf(),
                    new LookbackCodec.JustEntry(EPOCH - 1L, EPOCH - 2L, filled(14, 32),
                            EPOCH - 1L, filled(12, 32), true).toLeaf(),
                    new LookbackCodec.FloorTermEntry(List.of(), List.of(), List.of()).toLeaf()));
            leaves.put("validator", validatorResult.validatorLeaves());
            moduleLeaves = Map.copyOf(leaves);

            byte[] parametersDigest = params.consensusDigest();
            StateSnapshotBuilder builder = new StateSnapshotBuilder(chainId, eraId, genesis,
                    checkpoint, CL, SLOT, EPOCH, parametersDigest,
                    params.getSnapshotRuleVersion(), coverage);
            builder.addModule("core", 1, leaves.get("core"));
            builder.addModule("lookback", 1, leaves.get("lookback"));
            builder.addModule("validator", 1, leaves.get("validator"));
            built = builder.build();

            byte[] headerChainDigest = filled(10, 32);
            SnapshotFloorAssembler.Inputs inputs = new SnapshotFloorAssembler.Inputs(
                    coverage.schemaVersion(), params.getSnapshotRuleVersion(), parametersDigest,
                    eraId, chainId, genesis, checkpoint, CL, SLOT, EPOCH,
                    SnapshotConstants.SLOTS_PER_EPOCH, SnapshotFloor.FLOOR_SOURCE_LOCAL,
                    headerChainDigest, moduleLeaves, built, EPOCH - 1L, true,
                    List.of(), List.of(), List.of());
            floorBundle = SnapshotFloorAssembler.assemble(inputs);
            result = new SnapshotComputation.Result(null, null, validatorResult, moduleLeaves,
                    built, coverage, floorBundle, headerChainDigest, EPOCH - 1L, true);

            manifestBytes = ModuleSelectionManifest.sign(PROVIDER, authority.privateKey(),
                    chainId, eraId, genesis, 1, moduleVersions, parametersDigest).encode();
            byte[] commitment = built.body().snapshotCommitment();
            List<SnapshotVoteCodec.Vote> votes = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                PQSignatureProvider.KeyPair pair = validatorPairs.get(i);
                votes.add(SnapshotVoteCodec.sign(PROVIDER, pair.privateKey(), commitment,
                        checkpoint, CL, EPOCH, pair.publicKey()));
            }
            qc = SnapshotVoteCodec.assemble(PROVIDER, validators, votes, commitment, checkpoint,
                    CL, EPOCH);
            qcBytes = qc.encode();
        }

        SnapshotRuntimeSettings fileSettings(Path dir) throws Exception {
            Path manifest = dir.resolve("manifest.bin");
            Path qcFile = dir.resolve("qc.bin");
            Files.write(manifest, manifestBytes);
            Files.write(qcFile, qcBytes);
            SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
            settings.getServing().setManifestPath(manifest.toString());
            settings.getServing().setQcPath(qcFile.toString());
            return settings;
        }

        SnapshotRuntimeSettings inlineSettings() {
            SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
            settings.getServing().setManifestBase64(
                    Base64.getEncoder().encodeToString(manifestBytes));
            settings.getServing().setQcBase64(Base64.getEncoder().encodeToString(qcBytes));
            return settings;
        }

        SnapshotServingCredentials credentials(SnapshotRuntimeSettings settings) {
            SnapshotServingCredentials credentials = new SnapshotServingCredentials();
            credentials.configure(settings, params);
            return credentials;
        }

        byte[] manifestSignedBy(PQSignatureProvider.KeyPair signer, String chain,
                long era, byte[] gen, Map<String, Integer> modules, byte[] parametersDigest) {
            return ModuleSelectionManifest.sign(PROVIDER, signer.privateKey(), chain, era, gen, 1,
                    modules, parametersDigest).encode();
        }

        byte[] manifestSignedWithSetVersion(int moduleSetVersion) {
            return ModuleSelectionManifest.sign(PROVIDER, authority.privateKey(), chainId, eraId,
                    genesis, moduleSetVersion, moduleVersions, params.consensusDigest()).encode();
        }
    }

    private static SnapshotRuntimeSettings settingsWith(String manifestBase64, String qcBase64) {
        SnapshotRuntimeSettings settings = new SnapshotRuntimeSettings();
        settings.getServing().setManifestBase64(manifestBase64);
        settings.getServing().setQcBase64(qcBase64);
        return settings;
    }

    @Test
    void validFileAndInlineCredentialsAreLoadedAndRejectedWithoutPrivateKey() throws Exception {
        Fixture fx = new Fixture();
        Path dir = Files.createTempDirectory("serving-creds");
        try {
            SnapshotServingCredentials.Resolution file = fx.credentials(fx.fileSettings(dir))
                    .resolve(fx.result);
            assertEquals(SnapshotServingCredentials.Status.VALID, file.status(),
                    file.reason());
            assertArrayEquals(fx.manifestBytes, file.manifestBytes());
            assertArrayEquals(fx.qcBytes, file.qcBytes());

            SnapshotServingCredentials.Resolution inline =
                    fx.credentials(fx.inlineSettings()).resolve(fx.result);
            assertEquals(SnapshotServingCredentials.Status.VALID, inline.status(),
                    inline.reason());
            assertArrayEquals(fx.manifestBytes, inline.manifestBytes());
            assertArrayEquals(fx.qcBytes, inline.qcBytes());
        } finally {
            deleteTree(dir);
        }

        // Absent configuration preserves existing behaviour and never refuses.
        SnapshotRuntimeSettings defaults = new SnapshotRuntimeSettings();
        SnapshotServingCredentials.Resolution absent =
                fx.credentials(defaults).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.ABSENT, absent.status());
        assertNull(absent.manifestBytes());
        assertNull(absent.qcBytes());

        // Node config exposes only operator paths/base64, never an authority private key.
        for (Field field : SnapshotRuntimeSettings.Serving.class.getDeclaredFields()) {
            String name = field.getName().toLowerCase();
            assertFalse(name.contains("private"), "unexpected private-key config: " + name);
            assertFalse(name.contains("secret"), "unexpected secret config: " + name);
            assertFalse(name.endsWith("key"), "unexpected key config: " + name);
        }
    }

    @TempDir
    Path tempDir;

    @Test
    void missingCorruptOversizedOrAmbiguousCredentialSourcesAreRefused() throws Exception {
        Fixture fx = new Fixture();
        String manifestB64 = Base64.getEncoder().encodeToString(fx.manifestBytes);
        String qcB64 = Base64.getEncoder().encodeToString(fx.qcBytes);

        // Missing files.
        SnapshotRuntimeSettings missing = new SnapshotRuntimeSettings();
        missing.getServing().setManifestPath(tempDir.resolve("nope-manifest").toString());
        missing.getServing().setQcPath(tempDir.resolve("nope-qc").toString());
        SnapshotServingCredentials.Resolution r = fx.credentials(missing).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, r.status());
        assertTrue(r.reason().contains("missing"), r.reason());

        // Empty file.
        Path empty = tempDir.resolve("empty-qc");
        Files.write(empty, new byte[0]);
        Path manifestFile = tempDir.resolve("manifest-ok");
        Files.write(manifestFile, fx.manifestBytes);
        SnapshotRuntimeSettings emptySettings = new SnapshotRuntimeSettings();
        emptySettings.getServing().setManifestPath(manifestFile.toString());
        emptySettings.getServing().setQcPath(empty.toString());
        assertEquals(SnapshotServingCredentials.Status.REFUSED,
                fx.credentials(emptySettings).resolve(fx.result).status());

        // Oversized manifest file.
        Path oversized = tempDir.resolve("manifest-big");
        Files.write(oversized, new byte[SnapshotConstants.MAX_MODULE_SELECTION_BYTES + 1]);
        SnapshotRuntimeSettings big = new SnapshotRuntimeSettings();
        big.getServing().setManifestPath(oversized.toString());
        big.getServing().setQcPath(manifestFile.toString());
        SnapshotServingCredentials.Resolution bigR = fx.credentials(big).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, bigR.status());
        assertTrue(bigR.reason().contains("exceeds cap"), bigR.reason());

        // Only one half configured.
        SnapshotRuntimeSettings half = settingsWith(manifestB64, null);
        SnapshotServingCredentials.Resolution halfR = fx.credentials(half).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, halfR.status());
        assertTrue(halfR.reason().contains("not configured"), halfR.reason());

        // Corrupt base64.
        SnapshotRuntimeSettings corrupt = settingsWith("!!!not-base64!!!", qcB64);
        assertEquals(SnapshotServingCredentials.Status.REFUSED,
                fx.credentials(corrupt).resolve(fx.result).status());

        // Ambiguous inline + file for the same credential.
        SnapshotRuntimeSettings ambiguous = new SnapshotRuntimeSettings();
        ambiguous.getServing().setManifestPath(manifestFile.toString());
        ambiguous.getServing().setManifestBase64(manifestB64);
        ambiguous.getServing().setQcBase64(qcB64);
        SnapshotServingCredentials.Resolution ambR =
                fx.credentials(ambiguous).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, ambR.status());
        assertTrue(ambR.reason().contains("both"), ambR.reason());
    }

    @Test
    void manifestAuthorityFieldModuleAndCanonicalMismatchesAreRefused() throws Exception {
        Fixture fx = new Fixture();
        String qcB64 = Base64.getEncoder().encodeToString(fx.qcBytes);

        // Wrong authority signer.
        byte[] wrongSigner = fx.manifestSignedBy(fx.otherAuthority, fx.chainId, fx.eraId,
                fx.genesis, fx.moduleVersions, fx.params.consensusDigest());
        SnapshotServingCredentials.Resolution wrongSig = fx.credentials(settingsWith(
                Base64.getEncoder().encodeToString(wrongSigner), qcB64)).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, wrongSig.status());

        // Different chain id signed by the real authority.
        byte[] wrongChain = fx.manifestSignedBy(fx.authority, "other-chain", fx.eraId,
                fx.genesis, fx.moduleVersions, fx.params.consensusDigest());
        assertEquals(SnapshotServingCredentials.Status.REFUSED, fx.credentials(settingsWith(
                Base64.getEncoder().encodeToString(wrongChain), qcB64)).resolve(fx.result)
                .status());

        // Different module selection signed by the real authority.
        TreeMap<String, Integer> otherModules = new TreeMap<>(Map.of("core", 1, "validator", 2));
        byte[] wrongModules = fx.manifestSignedBy(fx.authority, fx.chainId, fx.eraId,
                fx.genesis, otherModules, fx.params.consensusDigest());
        assertEquals(SnapshotServingCredentials.Status.REFUSED, fx.credentials(settingsWith(
                Base64.getEncoder().encodeToString(wrongModules), qcB64)).resolve(fx.result)
                .status());

        // Different parameters digest.
        byte[] wrongParams = fx.manifestSignedBy(fx.authority, fx.chainId, fx.eraId,
                fx.genesis, fx.moduleVersions, filled(9, 32));
        assertEquals(SnapshotServingCredentials.Status.REFUSED, fx.credentials(settingsWith(
                Base64.getEncoder().encodeToString(wrongParams), qcB64)).resolve(fx.result)
                .status());

        // Non-canonical manifest encoding (module entries reversed).
        byte[] nonCanonical = reverseManifestModuleOrder(fx.manifestBytes);
        SnapshotServingCredentials.Resolution nonCanon = fx.credentials(settingsWith(
                Base64.getEncoder().encodeToString(nonCanonical), qcB64)).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, nonCanon.status());
        assertTrue(nonCanon.reason().contains("canonical"), nonCanon.reason());

        // Installed coverage module set disagrees with the computed body/signed manifest.
        CoverageManifest smaller = CoverageManifest.baseline(Map.of("core", 1));
        SnapshotComputation.Result badCoverage = new SnapshotComputation.Result(
                fx.result.collected(), fx.result.lookback(), fx.result.validator(),
                fx.result.moduleLeaves(), fx.result.body(), smaller, fx.result.floorBundle(),
                fx.result.headerChainDigest(), fx.result.highestFinalizedEpoch(),
                fx.result.finalityComplete());
        SnapshotServingCredentials.Resolution coverageR =
                fx.credentials(fx.inlineSettings()).resolve(badCoverage);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, coverageR.status());
        assertTrue(coverageR.reason().contains("installed"), coverageR.reason());

        // Manifest moduleSetVersion/schemaVersion disagrees with the computed body.
        byte[] wrongSchema = fx.manifestSignedWithSetVersion(2);
        SnapshotServingCredentials.Resolution schemaR = fx.credentials(settingsWith(
                Base64.getEncoder().encodeToString(wrongSchema), qcB64)).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, schemaR.status());
        assertTrue(schemaR.reason().contains("schemaVersion"), schemaR.reason());

        // Computed body ruleVersion disagrees with NetworkParameters.
        StateSnapshotBuilder wrongRuleBuilder = new StateSnapshotBuilder(fx.chainId, fx.eraId,
                fx.genesis, fx.checkpoint, CL, SLOT, EPOCH, fx.params.consensusDigest(),
                fx.params.getSnapshotRuleVersion() + 1, fx.coverage);
        wrongRuleBuilder.addModule("core", 1, fx.moduleLeaves.get("core"));
        wrongRuleBuilder.addModule("validator", 1, fx.moduleLeaves.get("validator"));
        StateSnapshotBuilder.Result wrongRuleBuilt = wrongRuleBuilder.build();
        SnapshotComputation.Result wrongRule = new SnapshotComputation.Result(
                fx.result.collected(), fx.result.lookback(), fx.result.validator(),
                fx.moduleLeaves, wrongRuleBuilt, fx.coverage, null, fx.result.headerChainDigest(),
                fx.result.highestFinalizedEpoch(), fx.result.finalityComplete());
        SnapshotServingCredentials.Resolution ruleR =
                fx.credentials(fx.inlineSettings()).resolve(wrongRule);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, ruleR.status());
        assertTrue(ruleR.reason().contains("ruleVersion"), ruleR.reason());
    }

    private static byte[] reverseManifestModuleOrder(byte[] canonical) {
        ModuleSelectionManifest.Manifest m = ModuleSelectionManifest.Manifest.decode(canonical);
        StateCodec.Writer w = new StateCodec.Writer();
        w.u16(m.version()).str(m.chainId()).u64(m.eraId()).raw(m.genesisHash())
                .u32(m.moduleSetVersion()).u32(m.moduleVersions().size());
        List<Map.Entry<String, Integer>> entries =
                new ArrayList<>(m.moduleVersions().entrySet());
        Collections.reverse(entries);
        for (Map.Entry<String, Integer> e : entries) {
            w.str(e.getKey()).u32(e.getValue());
        }
        w.raw(m.parametersDigest()).u8(m.signatureAlgorithm())
                .u16(m.signature().length).raw(m.signature());
        return w.toBytes();
    }

    @Test
    void qcWrongCommitmentForgedSignatureAndInsufficientWeightAreRefused() throws Exception {
        Fixture fx = new Fixture();
        String manifestB64 = Base64.getEncoder().encodeToString(fx.manifestBytes);
        byte[] commitment = fx.built.body().snapshotCommitment();

        // Wrong commitment (votes/QC over a different body hash).
        byte[] otherCommitment = SnapshotVoteCodec.snapshotCommitment(filled(0x55, 32));
        List<SnapshotVoteCodec.Vote> otherVotes = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            PQSignatureProvider.KeyPair pair = fx.validatorPairs.get(i);
            otherVotes.add(SnapshotVoteCodec.sign(PROVIDER, pair.privateKey(), otherCommitment,
                    fx.checkpoint, CL, EPOCH, pair.publicKey()));
        }
        SnapshotVoteCodec.Qc wrongCommitmentQc = SnapshotVoteCodec.assemble(PROVIDER,
                fx.validators, otherVotes, otherCommitment, fx.checkpoint, CL, EPOCH);
        SnapshotServingCredentials.Resolution wrongCommit = fx.credentials(settingsWith(
                manifestB64, Base64.getEncoder().encodeToString(wrongCommitmentQc.encode())))
                .resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, wrongCommit.status());

        // Forged signature on an otherwise well-formed QC.
        List<byte[]> forgedSignatures = new ArrayList<>(fx.qc.signatures());
        byte[] forged = forgedSignatures.get(0).clone();
        forged[0] ^= (byte) 0xFF;
        forgedSignatures.set(0, forged);
        SnapshotVoteCodec.Qc forgedQc = new SnapshotVoteCodec.Qc(fx.qc.version(),
                fx.qc.snapshotCommitment(), fx.qc.checkpointHash(),
                fx.qc.checkpointChainlength(), fx.qc.checkpointEpoch(),
                fx.qc.validatorSetRoot(), fx.qc.signatureCount(), fx.qc.signerBitmap(),
                forgedSignatures);
        SnapshotServingCredentials.Resolution forgedR = fx.credentials(settingsWith(
                manifestB64, Base64.getEncoder().encodeToString(forgedQc.encode())))
                .resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, forgedR.status());

        // Insufficient weight: one valid signature out of four equal-weight validators.
        PQSignatureProvider.KeyPair signer = fx.validatorPairs.get(0);
        SnapshotVoteCodec.Vote singleVote = SnapshotVoteCodec.sign(PROVIDER, signer.privateKey(),
                commitment, fx.checkpoint, CL, EPOCH, signer.publicKey());
        byte[] bitmap = new byte[(fx.validators.size() + 7) / 8];
        bitmap[0] = 0x01;
        SnapshotVoteCodec.Qc thinQc = new SnapshotVoteCodec.Qc(SnapshotVoteCodec.QC_VERSION,
                commitment, fx.checkpoint, CL, EPOCH, ValidatorModule.root(fx.validators), 1,
                bitmap, List.of(singleVote.signature()));
        SnapshotServingCredentials.Resolution thinR = fx.credentials(settingsWith(
                manifestB64, Base64.getEncoder().encodeToString(thinQc.encode())))
                .resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, thinR.status());

        // Malformed QC bytes.
        assertEquals(SnapshotServingCredentials.Status.REFUSED, fx.credentials(settingsWith(
                manifestB64, Base64.getEncoder().encodeToString(new byte[] { 1, 2, 3 })))
                .resolve(fx.result).status());

        // Explicit anchor validator set seam: a mismatched override fails the QC.
        SnapshotServingCredentials overrideCreds = fx.credentials(fx.inlineSettings());
        List<ValidatorModule.Entry> otherSet = ValidatorModuleBuilder.fromEntries(List.of(
                new ValidatorModule.Entry(key(40).publicKey(), java.math.BigInteger.ONE),
                new ValidatorModule.Entry(key(41).publicKey(), java.math.BigInteger.ONE)))
                .entries();
        overrideCreds.configureValidatorSet(otherSet);
        assertEquals(SnapshotServingCredentials.Status.REFUSED,
                overrideCreds.resolve(fx.result).status());

        // Valid anchor override succeeds.
        SnapshotServingCredentials matchingOverride = fx.credentials(fx.inlineSettings());
        matchingOverride.configureValidatorSet(fx.validators);
        assertEquals(SnapshotServingCredentials.Status.VALID,
                matchingOverride.resolve(fx.result).status());
    }

    @Test
    void validatorSetUnavailableOrBodyMismatchRefused() throws Exception {
        Fixture fx = new Fixture();
        SnapshotComputation.Result noValidator = new SnapshotComputation.Result(
                null, null, null, fx.moduleLeaves, fx.built, fx.coverage, fx.floorBundle,
                fx.result.headerChainDigest(), fx.result.highestFinalizedEpoch(),
                fx.result.finalityComplete());
        SnapshotServingCredentials.Resolution r =
                fx.credentials(fx.inlineSettings()).resolve(noValidator);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, r.status());
        assertTrue(r.reason().contains("validator set"), r.reason());
    }

    @Test
    void localFloorHookAttachesValidCredentialsAndRefusesInvalidOnes() throws Exception {
        Fixture fx = new Fixture();
        SnapshotFloor floor = fx.floorBundle.floor();

        // Valid credentials: published source carries manifest and QC.
        SnapshotRuntimeSettings validSettings = fx.inlineSettings();
        validSettings.setLocalFloorAdvanceEnabled(true);
        validSettings.setEnabled(true);
        AtomicReference<SnapshotServingSource> published = new AtomicReference<>();
        LocalFloorAdvanceHook hook = new LocalFloorAdvanceHook();
        hook.configure(validSettings, fx.params, null,
                (store, epoch, cp) -> new LocalFloorAdvanceHook.AdvanceResult(floor, fx.result),
                (source, votes) -> {
                    published.set(source);
                    return true;
                },
                fx.credentials(validSettings));
        LocalFloorAdvanceHook.Result result = hook.onFinalizedCheckpoint(5L,
                Sha256Hash.wrap(fx.checkpoint), mock(BlockStoreInterface.class));
        assertEquals(LocalFloorAdvanceHook.Outcome.ADVANCED, result.outcome());
        assertTrue(result.servingRegistered());
        assertNotNull(published.get());
        assertArrayEquals(fx.manifestBytes,
                published.get().bodyResponse().moduleSelectionManifest());
        assertArrayEquals(fx.qcBytes, published.get().qcResponse().qcBytes());

        // Refused credentials: source is not registered.
        SnapshotRuntimeSettings badSettings = settingsWith(
                Base64.getEncoder().encodeToString(fx.manifestBytes),
                Base64.getEncoder().encodeToString(new byte[0]));
        badSettings.setLocalFloorAdvanceEnabled(true);
        badSettings.setEnabled(true);
        AtomicInteger registerCalls = new AtomicInteger();
        LocalFloorAdvanceHook badHook = new LocalFloorAdvanceHook();
        badHook.configure(badSettings, fx.params, null,
                (store, epoch, cp) -> new LocalFloorAdvanceHook.AdvanceResult(floor, fx.result),
                (source, votes) -> {
                    registerCalls.incrementAndGet();
                    return true;
                },
                fx.credentials(badSettings));
        LocalFloorAdvanceHook.Result badResult = badHook.onFinalizedCheckpoint(5L,
                Sha256Hash.wrap(fx.checkpoint), mock(BlockStoreInterface.class));
        assertEquals(LocalFloorAdvanceHook.Outcome.ADVANCED, badResult.outcome());
        assertFalse(badResult.servingRegistered());
        assertEquals(0, registerCalls.get(), "refused credentials must not be registered");
        assertTrue(badResult.reason().contains("credentials refused"), badResult.reason());

        // Absent credentials: existing opt-in behaviour (published without manifest/QC).
        SnapshotRuntimeSettings absentSettings = new SnapshotRuntimeSettings();
        absentSettings.setLocalFloorAdvanceEnabled(true);
        absentSettings.setEnabled(true);
        AtomicReference<SnapshotServingSource> absentSource = new AtomicReference<>();
        LocalFloorAdvanceHook absentHook = new LocalFloorAdvanceHook();
        absentHook.configure(absentSettings, fx.params, null,
                (store, epoch, cp) -> new LocalFloorAdvanceHook.AdvanceResult(floor, fx.result),
                (source, votes) -> {
                    absentSource.set(source);
                    return true;
                },
                fx.credentials(absentSettings));
        LocalFloorAdvanceHook.Result absentResult = absentHook.onFinalizedCheckpoint(5L,
                Sha256Hash.wrap(fx.checkpoint), mock(BlockStoreInterface.class));
        assertTrue(absentResult.advanced());
        assertTrue(absentResult.servingRegistered());
        assertNotNull(absentSource.get());
        assertEquals(0, absentSource.get().bodyResponse().moduleSelectionManifest().length);
        SnapshotRuntimeSettings unconfigured = new SnapshotRuntimeSettings();
        assertTrue(fx.credentials(unconfigured).resolve(fx.result).status()
                != SnapshotServingCredentials.Status.VALID);
    }

    @Test
    void rebuilderAttachesValidCredentialsAndFailsClosedOnRefusal() throws Exception {
        Fixture fx = new Fixture();
        BlockStoreInterface store = verifiedStore(fx);
        SnapshotStateRowSource rows = new SnapshotStateRowSource() {
            @Override
            public TableSnapshot readTable(String tableName, RowFilter filter) {
                throw new UnsupportedOperationException();
            }

            @Override
            public void close() {
            }
        };

        SnapshotServingSourceRebuilder valid = new SnapshotServingSourceRebuilder();
        valid.configure(fx.params, store1 -> rows,
                (s, r, p, c, e, g, fs) -> fx.result, fx.credentials(fx.inlineSettings()));
        SnapshotServingSource source = valid.rebuild(store, fx.floorBundle.floor());
        assertNotNull(source);
        assertArrayEquals(fx.manifestBytes, source.bodyResponse().moduleSelectionManifest());
        assertArrayEquals(fx.qcBytes, source.qcResponse().qcBytes());

        SnapshotRuntimeSettings badSettings = settingsWith(
                Base64.getEncoder().encodeToString(fx.manifestBytes),
                Base64.getEncoder().encodeToString(new byte[] { 1, 2, 3 }));
        SnapshotServingSourceRebuilder refused = new SnapshotServingSourceRebuilder();
        refused.configure(fx.params, store1 -> rows,
                (s, r, p, c, e, g, fs) -> fx.result, fx.credentials(badSettings));
        BlockStoreException ex = assertThrows(BlockStoreException.class,
                () -> refused.rebuild(store, fx.floorBundle.floor()));
        assertTrue(ex.getMessage().contains("credentials rejected"), ex.getMessage());
        verify(store, never()).savePosState(anyString(), anyString(), any(byte[].class));
        verify(store, never()).deletePosState(anyString(), anyString());
    }

    private static BlockStoreInterface verifiedStore(Fixture fx) throws Exception {
        Map<String, byte[]> pos = VerifiedFloorFixture.posRecordsFor(fx.floorBundle);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getParams()).thenReturn(fx.params);
        when(store.getPosState(anyString(), anyString())).thenAnswer(inv -> {
            byte[] value = pos.get(inv.getArgument(0) + "/" + inv.getArgument(1));
            return value == null ? null : value.clone();
        });
        when(store.getPosStateByServicePrefix(anyString(), anyString())).thenAnswer(inv -> {
            String servicePrefix = inv.getArgument(0) + "/";
            String fullPrefix = servicePrefix + inv.getArgument(1);
            Map<String, byte[]> out = new LinkedHashMap<>();
            for (Map.Entry<String, byte[]> e : pos.entrySet()) {
                if (e.getKey().startsWith(fullPrefix)) {
                    out.put(e.getKey().substring(servicePrefix.length()),
                            e.getValue().clone());
                }
            }
            return out;
        });
        when(store.getPosStateKeysByServicePrefix(anyString(), anyString())).thenAnswer(inv -> {
            String servicePrefix = inv.getArgument(0) + "/";
            String fullPrefix = servicePrefix + inv.getArgument(1);
            java.util.Set<String> keys = new java.util.LinkedHashSet<>();
            for (String key : pos.keySet()) {
                if (key.startsWith(fullPrefix)) {
                    keys.add(key.substring(servicePrefix.length()));
                }
            }
            return keys;
        });
        when(store.getRewardConfirmedAtHeight(0L)).thenReturn(
                new TXReward(Sha256Hash.wrap(fx.genesis), true, false, null, null, 0L));
        return store;
    }

    private static List<TrustAnchorCodec.Validator> anchorValidators(
            List<ValidatorModule.Entry> entries) {
        List<TrustAnchorCodec.Validator> out = new ArrayList<>(entries.size());
        for (int i = 0; i < entries.size(); i++) {
            ValidatorModule.Entry entry = entries.get(i);
            out.add(new TrustAnchorCodec.Validator(entry.pubkey(), entry.weight(), i));
        }
        return out;
    }

    private static TrustAnchorCodec.TrustAnchor trustAnchor(Fixture fx, int schemaVersion,
            int ruleVersion, byte[] checkpointHash, long checkpointChainlength,
            long checkpointSlot, long checkpointEpoch, byte[] validatorSetRoot,
            List<TrustAnchorCodec.Validator> validatorSet) {
        return new TrustAnchorCodec.TrustAnchor(TrustAnchorCodec.VERSION, schemaVersion,
                ruleVersion, fx.chainId, fx.eraId, fx.genesis, fx.params.consensusDigest(),
                checkpointHash, checkpointChainlength, checkpointSlot, checkpointEpoch,
                validatorSetRoot, validatorSet);
    }

    private static TrustAnchorCodec.TrustAnchor validAnchor(Fixture fx) {
        return trustAnchor(fx, fx.built.body().schemaVersion(), fx.built.body().ruleVersion(),
                fx.checkpoint, CL, SLOT, EPOCH, ValidatorModule.root(fx.validators),
                anchorValidators(fx.validators));
    }

    @Test
    void trustAnchorPinnedValidatorSetValidatesQcAndFailsClosedOnMismatch() throws Exception {
        Fixture fx = new Fixture();
        TrustAnchorCodec.TrustAnchor good = validAnchor(fx);
        byte[] goodBytes = good.encode();
        assertEquals(goodBytes.length, TrustAnchorCodec.TrustAnchor.decode(goodBytes).encode().length);

        // Persisted trust-anchor file: QC is verified against the pinned validator set.
        Path anchorFile = tempDir.resolve("trust-anchor.bin");
        Files.write(anchorFile, goodBytes);
        SnapshotRuntimeSettings fileSettings = fx.fileSettings(tempDir);
        fileSettings.getServing().setTrustAnchorPath(anchorFile.toString());
        SnapshotServingCredentials.Resolution valid =
                fx.credentials(fileSettings).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.VALID, valid.status(), valid.reason());
        assertTrue(valid.reason().contains("trust anchor"), valid.reason());

        // Inline trust-anchor bytes are supported for explicit wiring.
        String anchorB64 = Base64.getEncoder().encodeToString(goodBytes);
        SnapshotRuntimeSettings inlineAnchor = fx.inlineSettings();
        inlineAnchor.getServing().setTrustAnchorBase64(anchorB64);
        SnapshotServingCredentials.Resolution inlineR =
                fx.credentials(inlineAnchor).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.VALID, inlineR.status(), inlineR.reason());
        assertTrue(inlineR.reason().contains("trust anchor"), inlineR.reason());

        // No anchor configured preserves computed-validator-set behaviour and says so.
        SnapshotServingCredentials.Resolution computed =
                fx.credentials(fx.inlineSettings()).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.VALID, computed.status(), computed.reason());
        assertTrue(computed.reason().contains("computed validator set"), computed.reason());

        // Wrong checkpoint hash / chainlength / epoch / slot bindings fail closed.
        List<byte[]> wrongCheckpoints = List.of(
                trustAnchor(fx, fx.built.body().schemaVersion(), fx.built.body().ruleVersion(),
                        filled(0x55, 32), CL, SLOT, EPOCH, ValidatorModule.root(fx.validators),
                        anchorValidators(fx.validators)).encode(),
                trustAnchor(fx, fx.built.body().schemaVersion(), fx.built.body().ruleVersion(),
                        fx.checkpoint, CL + 1, SLOT, EPOCH, ValidatorModule.root(fx.validators),
                        anchorValidators(fx.validators)).encode(),
                trustAnchor(fx, fx.built.body().schemaVersion(), fx.built.body().ruleVersion(),
                        fx.checkpoint, CL, SLOT, EPOCH + 1, ValidatorModule.root(fx.validators),
                        anchorValidators(fx.validators)).encode(),
                trustAnchor(fx, fx.built.body().schemaVersion(), fx.built.body().ruleVersion(),
                        fx.checkpoint, CL, SLOT + 1, EPOCH, ValidatorModule.root(fx.validators),
                        anchorValidators(fx.validators)).encode());
        for (byte[] wrong : wrongCheckpoints) {
            SnapshotRuntimeSettings settings = fx.inlineSettings();
            settings.getServing().setTrustAnchorBase64(
                    Base64.getEncoder().encodeToString(wrong));
            SnapshotServingCredentials.Resolution r =
                    fx.credentials(settings).resolve(fx.result);
            assertEquals(SnapshotServingCredentials.Status.REFUSED, r.status(), r.reason());
            assertTrue(r.reason().contains("trust anchor"), r.reason());
        }

        // Wrong schema/rule versions fail closed.
        for (byte[] wrongVersion : List.of(
                trustAnchor(fx, fx.built.body().schemaVersion() + 1,
                        fx.built.body().ruleVersion(), fx.checkpoint, CL, SLOT, EPOCH,
                        ValidatorModule.root(fx.validators),
                        anchorValidators(fx.validators)).encode(),
                trustAnchor(fx, fx.built.body().schemaVersion(),
                        fx.built.body().ruleVersion() + 1, fx.checkpoint, CL, SLOT, EPOCH,
                        ValidatorModule.root(fx.validators),
                        anchorValidators(fx.validators)).encode())) {
            SnapshotRuntimeSettings settings = fx.inlineSettings();
            settings.getServing().setTrustAnchorBase64(
                    Base64.getEncoder().encodeToString(wrongVersion));
            assertEquals(SnapshotServingCredentials.Status.REFUSED,
                    fx.credentials(settings).resolve(fx.result).status());
        }

        // Anchor validator set that differs from the computed body's validator module fails.
        List<ValidatorModule.Entry> otherEntries = List.of(
                new ValidatorModule.Entry(key(40).publicKey(), java.math.BigInteger.ONE),
                new ValidatorModule.Entry(key(41).publicKey(), java.math.BigInteger.ONE));
        List<ValidatorModule.Entry> otherSorted = ValidatorModule.sortAndValidate(otherEntries);
        byte[] otherAnchor = trustAnchor(fx, fx.built.body().schemaVersion(),
                fx.built.body().ruleVersion(), fx.checkpoint, CL, SLOT, EPOCH,
                ValidatorModule.root(otherSorted), anchorValidators(otherSorted)).encode();
        SnapshotRuntimeSettings wrongSet = fx.inlineSettings();
        wrongSet.getServing().setTrustAnchorBase64(
                Base64.getEncoder().encodeToString(otherAnchor));
        SnapshotServingCredentials.Resolution wrongSetR =
                fx.credentials(wrongSet).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, wrongSetR.status(),
                wrongSetR.reason());
        assertTrue(wrongSetR.reason().contains("trust anchor"), wrongSetR.reason());

        // Anchor validatorSetRoot that does not match its own validator set fails.
        byte[] badRoot = filled(0x77, 32);
        byte[] badRootAnchor = trustAnchor(fx, fx.built.body().schemaVersion(),
                fx.built.body().ruleVersion(), fx.checkpoint, CL, SLOT, EPOCH, badRoot,
                anchorValidators(fx.validators)).encode();
        SnapshotRuntimeSettings badRootSettings = fx.inlineSettings();
        badRootSettings.getServing().setTrustAnchorBase64(
                Base64.getEncoder().encodeToString(badRootAnchor));
        SnapshotServingCredentials.Resolution badRootR =
                fx.credentials(badRootSettings).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, badRootR.status(),
                badRootR.reason());
        assertTrue(badRootR.reason().contains("validatorSetRoot")
                || badRootR.reason().contains("validator set"), badRootR.reason());

        // Unsorted anchor validator entries fail closed (R3/R16 ordering).
        List<ValidatorModule.Entry> reversed = new ArrayList<>(fx.validators);
        Collections.reverse(reversed);
        byte[] unsortedAnchor = trustAnchor(fx, fx.built.body().schemaVersion(),
                fx.built.body().ruleVersion(), fx.checkpoint, CL, SLOT, EPOCH,
                ValidatorModule.root(fx.validators), anchorValidators(reversed)).encode();
        SnapshotRuntimeSettings unsortedSettings = fx.inlineSettings();
        unsortedSettings.getServing().setTrustAnchorBase64(
                Base64.getEncoder().encodeToString(unsortedAnchor));
        assertEquals(SnapshotServingCredentials.Status.REFUSED,
                fx.credentials(unsortedSettings).resolve(fx.result).status());

        // Non-canonical anchor bytes and missing anchor file fail closed.
        byte[] nonCanonical = Arrays.copyOf(goodBytes, goodBytes.length + 1);
        SnapshotRuntimeSettings nonCanonicalSettings = fx.inlineSettings();
        nonCanonicalSettings.getServing().setTrustAnchorBase64(
                Base64.getEncoder().encodeToString(nonCanonical));
        assertEquals(SnapshotServingCredentials.Status.REFUSED,
                fx.credentials(nonCanonicalSettings).resolve(fx.result).status());

        SnapshotRuntimeSettings missingAnchor = fx.inlineSettings();
        missingAnchor.getServing().setTrustAnchorPath(
                tempDir.resolve("missing-anchor.bin").toString());
        SnapshotServingCredentials.Resolution missingR =
                fx.credentials(missingAnchor).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, missingR.status());
        assertTrue(missingR.reason().contains("missing"), missingR.reason());

        // Configuring only a trust anchor without manifest/QC fails closed.
        SnapshotRuntimeSettings anchorOnly = new SnapshotRuntimeSettings();
        anchorOnly.getServing().setTrustAnchorPath(anchorFile.toString());
        SnapshotServingCredentials.Resolution anchorOnlyR =
                fx.credentials(anchorOnly).resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, anchorOnlyR.status(),
                anchorOnlyR.reason());

        // Explicit override must agree with a configured trust anchor.
        SnapshotServingCredentials conflicting = fx.credentials(inlineAnchor);
        conflicting.configureValidatorSet(otherSorted);
        SnapshotServingCredentials.Resolution conflictR =
                conflicting.resolve(fx.result);
        assertEquals(SnapshotServingCredentials.Status.REFUSED, conflictR.status());
        assertTrue(conflictR.reason().contains("disagrees"), conflictR.reason());

        SnapshotServingCredentials agreeing = fx.credentials(inlineAnchor);
        agreeing.configureValidatorSet(fx.validators);
        assertEquals(SnapshotServingCredentials.Status.VALID,
                agreeing.resolve(fx.result).status());
    }

    private static void deleteTree(Path root) throws Exception {
        if (root == null || !Files.exists(root)) {
            return;
        }
        try (var stream = Files.walk(root)) {
            stream.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (Exception ignore) {
                    // best effort
                }
            });
        }
    }
}
