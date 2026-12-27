package net.bigtai.bridge.lightclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.BridgeValidatorSetCommitment;
import net.bigtai.core.MerkleProof;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.StakeRecord;
import net.bigtai.core.StakeWeights;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.service.SlotService;
import net.bigtai.server.service.base.handler.BridgeVoteRetentionHookRegistry;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

/**
 * F5 and F3a: certificates at the supported validator maximum fit the 380 KiB
 * chain budget (minimal quorum and with a full rotated validator set), larger
 * sets fail clearly, and votes for an uncaptured supermajority link are
 * retained across pruning until capture can resume.
 */
class BridgeCertificateBudgetAndRetentionTest {

    private static final BigInteger STAKE = StakeWeights.MIN_STAKE;

    private static final class Fixture {
        final TestParams params;
        final String chainId = "L0";
        final Sha256Hash cp0;
        final Sha256Hash cp1;
        final Sha256Hash root;
        final List<PQKey> sourceKeys = new ArrayList<>();
        final List<StakeRecord> sourceRecords = new ArrayList<>();
        final List<StakeRecord> targetRecords = new ArrayList<>();
        final ValidatorSetSnapshot sourceSet;
        final ValidatorSetSnapshot targetSet;
        final Block boundaryBlock;
        final Map<String, byte[]> pos = new LinkedHashMap<>();
        boolean targetAvailable = true;
        Sha256Hash targetRewardOverride;

        Fixture(String tag, int sourceCount, int targetCount, int signedCount, boolean rotate)
                throws Exception {
            params = new TestParams();
            params.setBridgeLightClientEnabled(true);
            cp0 = Sha256Hash.of((tag + "-cp0").getBytes());
            cp1 = Sha256Hash.of((tag + "-cp1").getBytes());
            root = MerkleProof.computeRoot(List.of(cp1));
            for (int i = 0; i < sourceCount; i++) {
                if (i < signedCount) {
                    PQKey key = PQKey.createNew();
                    sourceKeys.add(key);
                    sourceRecords.add(new StakeRecord(key.getPubKey(), STAKE, new byte[32]));
                } else if (sourceCount <= 64) {
                    PQKey key = PQKey.createNew();
                    sourceKeys.add(key);
                    sourceRecords.add(new StakeRecord(key.getPubKey(), STAKE, new byte[32]));
                } else {
                    byte[] fake = new byte[8];
                    fake[0] = (byte) (i >>> 24);
                    fake[1] = (byte) (i >>> 16);
                    fake[2] = (byte) (i >>> 8);
                    fake[3] = (byte) i;
                    fake[7] = 0x5a;
                    sourceRecords.add(new StakeRecord(fake, STAKE, new byte[32]));
                }
            }
            if (!rotate && targetCount == sourceCount) {
                targetRecords.addAll(sourceRecords);
            } else {
                for (int i = 0; i < targetCount; i++) {
                    if (targetCount <= 64) {
                        PQKey key = PQKey.createNew();
                        targetRecords.add(new StakeRecord(key.getPubKey(), STAKE, new byte[32]));
                    } else {
                        byte[] fake = new byte[8];
                        fake[0] = (byte) (i >>> 24);
                        fake[1] = (byte) (i >>> 16);
                        fake[2] = (byte) (i >>> 8);
                        fake[3] = (byte) i;
                        fake[7] = 0x6b;
                        targetRecords.add(new StakeRecord(fake, STAKE, new byte[32]));
                    }
                }
            }
            ValidatorSetSnapshot builtSource = null;
            ValidatorSetSnapshot builtTarget = null;
            try {
                builtSource = ValidatorSetSnapshot.fromStakeRecords(sourceRecords);
                builtTarget = ValidatorSetSnapshot.fromStakeRecords(targetRecords);
            } catch (IllegalArgumentException tooMany) {
                // H2: a >64 validator set is now rejected at the consensus
                // boundary; fixtures that exercise the permanent-failure path
                // keep the records but use a synthetic commitment hash.
                if (sourceCount <= BridgeValidatorSetCommitment.MAX_VALIDATORS
                        && targetCount <= BridgeValidatorSetCommitment.MAX_VALIDATORS) {
                    throw tooMany;
                }
            }
            sourceSet = builtSource;
            targetSet = builtTarget;
            Sha256Hash targetSetHash = targetSet != null ? targetSet.getHash()
                    : Sha256Hash.of((tag + "-over-limit").getBytes());
            boundaryBlock = boundary(cp0, targetSetHash.toString(), targetRecords.size(),
                    params.getSlotsPerEpoch());
            // F4 delta row so fieldsForBoundary derives a confirmed root without
            // needing a live reward chain.
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(baos);
            out.writeInt(1);
            out.write(new byte[Sha256Hash.LENGTH]);
            out.writeInt(0);
            out.flush();
            pos.put("bridge_confirm\u0000c|" + Utils.HEX.encode(cp1.getBytes()),
                    baos.toByteArray());
            Sha256Hash digest = BridgeCheckpointDigest.signingDigest(chainId, 0, cp0, 1, cp1,
                    targetSetHash, root);
            for (int i = 0; i < Math.min(signedCount, sourceKeys.size()); i++) {
                PQKey key = sourceKeys.get(i);
                AttestationData att = new AttestationData();
                att.setSlot(10 + i);
                att.setEpoch(1);
                att.setSourceEpoch(0);
                att.setTargetEpoch(1);
                att.setSourceCheckpoint(cp0);
                att.setTargetCheckpoint(cp1);
                att.setValidatorPubkey(key.getPubKey());
                att.setBridgeCheckpointSignature(key.sign(digest).serialize());
                pos.put("attestation\u0000att_" + String.format("%020d", 10 + i) + "_"
                                + Utils.HEX.encode(key.getPubKey()),
                        Json.jsonmapper().writeValueAsBytes(att));
            }
        }

        private static Block boundary(Sha256Hash prev, String validatorSetHash, int count,
                long chainlength) throws Exception {
            Block block = Block.setBlock7(new TestParams(), Sha256Hash.of("prev".getBytes()),
                    Sha256Hash.of("branch".getBytes()), BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
            RewardInfo ri = new RewardInfo(prev, new HashSet<>(), chainlength);
            ri.setValidatorSetHash(Sha256Hash.wrap(validatorSetHash));
            Transaction tx = new Transaction(new TestParams());
            tx.setData(ri.toByteArray());
            block.addTransaction(tx);
            return block;
        }

        BlockStoreInterface proxy() {
            return (BlockStoreInterface) Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "getParams":
                                return params;
                            case "get": {
                                Sha256Hash hash = (Sha256Hash) args[0];
                                return cp1.equals(hash) ? boundaryBlock : null;
                            }
                            case "getRewardConfirmedAtHeight": {
                                long height = (Long) args[0];
                                if (height == 0L) {
                                    return new TXReward(cp0, true, false, Sha256Hash.ZERO_HASH,
                                            Sha256Hash.ZERO_HASH, 0L);
                                }
                                if (height == params.getSlotsPerEpoch()
                                        && targetRewardOverride != null) {
                                    return new TXReward(targetRewardOverride, true, false, cp0,
                                            Sha256Hash.ZERO_HASH, height);
                                }
                                if (height == params.getSlotsPerEpoch() && targetAvailable) {
                                    return new TXReward(cp1, true, false, cp0,
                                            Sha256Hash.ZERO_HASH, height);
                                }
                                return null;
                            }
                            case "getActiveStakeDepositsOnAncestryAtPosition": {
                                long epoch = (Long) args[0];
                                return epoch <= 0 ? sourceRecords : targetRecords;
                            }
                            case "getPosState":
                                return pos.get(args[0] + "\u0000" + args[1]);
                            case "savePosState": {
                                byte[] value = (byte[]) args[2];
                                pos.put(args[0] + "\u0000" + args[1],
                                        value == null ? null
                                                : java.util.Arrays.copyOf(value, value.length));
                                return null;
                            }
                            case "deletePosState":
                                pos.remove(args[0] + "\u0000" + args[1]);
                                return null;
                            case "getPosStateByServicePrefix": {
                                String prefix = args[0] + "\u0000" + args[1];
                                Map<String, byte[]> out = new LinkedHashMap<>();
                                for (Map.Entry<String, byte[]> entry : pos.entrySet()) {
                                    if (entry.getKey().startsWith(prefix)) {
                                        out.put(entry.getKey().substring(prefix.length()),
                                                entry.getValue());
                                    }
                                }
                                return out;
                            }
                            case "deletePosStateByServiceKeyRange": {
                                String servicePrefix = args[0] + "\u0000";
                                String prefix = args[1] + "";
                                String before = args[2] + "";
                                pos.entrySet().removeIf(entry -> {
                                    if (!entry.getKey().startsWith(servicePrefix)) {
                                        return false;
                                    }
                                    String key = entry.getKey().substring(servicePrefix.length());
                                    return key.startsWith(prefix) && key.compareTo(before) < 0;
                                });
                                return null;
                            }
                            default:
                                if (method.getReturnType() == boolean.class) {
                                    return false;
                                }
                                if (method.getReturnType() == long.class) {
                                    return -1L;
                                }
                                if (method.getReturnType() == int.class) {
                                    return 0;
                                }
                                return null;
                        }
                    });
        }
    }

    @Test
    void maxValidatorsWithoutRotationFitsTheBudgetWithOnlyAQuorum() throws Exception {
        Fixture f = new Fixture("f5-no-rotation", 64, 64, 64, false);
        BridgeCheckpointCertificate cert = BridgeProofService.buildLinkCertificate("L0", 0,
                f.cp0, 1, f.cp1, f.params, f.proxy(), false);
        assertNotNull(cert);
        assertEquals(43, cert.getSignatures().size(),
                "F5a: only the minimum 43 of 64 equal-weight signers are included");
        assertNull(cert.getNextValidatorSet(), "an unchanged validator set is omitted");
        int size = cert.toByteArray().length;
        assertTrue(size <= BridgeProofService.MAX_CERTIFICATE_CHAIN_BYTES,
                "certificate at 64 validators must fit the budget: " + size);
    }

    @Test
    void maxValidatorsWithRotationFitsTheBudgetAndLargerSetsFailClearly() throws Exception {
        Fixture rotated = new Fixture("f5-rotation", 64, 64, 64, true);
        BridgeCheckpointCertificate cert = BridgeProofService.buildLinkCertificate("L0", 0,
                rotated.cp0, 1, rotated.cp1, rotated.params, rotated.proxy(), false);
        assertNotNull(cert);
        assertEquals(43, cert.getSignatures().size());
        assertNotNull(cert.getNextValidatorSet(), "rotation carries the full next set");
        assertEquals(64, cert.getNextValidatorSet().getValidators().size());
        int size = cert.toByteArray().length;
        assertTrue(size <= BridgeProofService.MAX_CERTIFICATE_CHAIN_BYTES,
                "rotating certificate at 64 validators must fit the budget: " + size);

        Fixture tooMany = new Fixture("f5-too-many",
                BridgeValidatorSetCommitment.MAX_VALIDATORS + 1,
                BridgeValidatorSetCommitment.MAX_VALIDATORS + 1, 0, false);
        BridgeLightClientException error = assertThrows(BridgeLightClientException.class,
                () -> BridgeProofService.buildLinkCertificate("L0", 0, tooMany.cp0, 1,
                        tooMany.cp1, tooMany.params, tooMany.proxy(), false));
        assertTrue(error.getMessage().contains("unavailable")
                        || error.getMessage().contains("supported light-client maximum")
                        || error.getMessage().contains("too many validators"),
                error.getMessage());
    }

    @Test
    void uncapturedSupermajorityVotesAreRetainedAcrossPruneUntilCaptureResumes()
            throws Exception {
        Fixture f = new Fixture("f3a-retention", 4, 4, 3, false);
        // Phase A: the target checkpoint is not readable yet, so the link has a
        // supermajority of signed sidecars but cannot be turned into a
        // certificate. The pre-prune hook must retain those votes past the
        // normal 10-epoch lookback.
        f.targetAvailable = false;
        SlotService slotService = new SlotService();
        Field np = SlotService.class.getDeclaredField("networkParameters");
        np.setAccessible(true);
        np.set(slotService, f.params);
        long currentSlot = slotService.getCurrentSlot();
        long lookback = 10L * f.params.getSlotsPerEpoch();
        long oldSlot = Math.max(1L, currentSlot - lookback - 100L);
        // Re-key the fixture votes at the old slot so the default floor prunes them.
        rekeyOldVotes(f, oldSlot);
        Method prune = SlotService.class.getDeclaredMethod("pruneAttestationKeys",
                BlockStoreInterface.class);
        prune.setAccessible(true);
        BridgeVoteRetentionHookRegistry.clear();
        BridgeVoteRetentionHookRegistry.register(new net.bigtai.bridge.BridgeVoteRetentionRecorder());
        try {
            BlockStoreInterface store = f.proxy();
            prune.invoke(slotService, store);
            assertTrue(hasVoteAt(f, oldSlot),
                    "F3a: votes for an uncaptured supermajority link must survive pruning");
            // Phase B: the target becomes readable. Capture succeeds, saves the
            // certificate and the next prune drops the now-safe old votes.
            f.targetAvailable = true;
            prune.invoke(slotService, store);
            assertFalse(hasVoteAt(f, oldSlot),
                    "once the certificate is captured, old votes may be pruned");
            Map<String, byte[]> certs = f.proxy().getPosStateByServicePrefix(
                    BridgeProofService.CERTIFICATE_SERVICE, "link_L0:");
            assertFalse(certs == null || certs.isEmpty(),
                    "F3a: the bridge resumed by capturing the retained link certificate");
        } finally {
            BridgeVoteRetentionHookRegistry.clear();
        }
    }

    @Test
    void votesWithoutBridgeSidecarSupermajorityAreNotRetainedForever() throws Exception {
        Fixture f = new Fixture("h1-no-sidecar", 4, 4, 3, false);
        stripBridgeSignatures(f);
        // Consensus may finalize this link, but no bridge certificate can ever
        // be built from votes that carry no bridge checkpoint sidecar.
        assertNull(BridgeProofService.buildLinkCertificate("L0", 0, f.cp0, 1, f.cp1,
                f.params, f.proxy(), false));

        SlotService slotService = new SlotService();
        Field np = SlotService.class.getDeclaredField("networkParameters");
        np.setAccessible(true);
        np.set(slotService, f.params);
        long currentSlot = slotService.getCurrentSlot();
        long lookback = 10L * f.params.getSlotsPerEpoch();
        long oldSlot = Math.max(1L, currentSlot - lookback - 100L);
        rekeyOldVotes(f, oldSlot);
        Method prune = SlotService.class.getDeclaredMethod("pruneAttestationKeys",
                BlockStoreInterface.class);
        prune.setAccessible(true);
        BridgeVoteRetentionHookRegistry.clear();
        BridgeVoteRetentionHookRegistry.register(new net.bigtai.bridge.BridgeVoteRetentionRecorder());
        try {
            prune.invoke(slotService, f.proxy());
            assertFalse(hasVoteAt(f, oldSlot),
                    "H1: votes with no certifiable bridge sidecar supermajority must be "
                            + "alerted and allowed to prune instead of being retained forever");
        } finally {
            BridgeVoteRetentionHookRegistry.clear();
        }
    }

    @Test
    void unsupportedValidatorSetVotesArePrunedInsteadOfRetainedForever() throws Exception {
        Fixture f = new Fixture("h1-unsupported-set",
                BridgeValidatorSetCommitment.MAX_VALIDATORS + 1,
                BridgeValidatorSetCommitment.MAX_VALIDATORS + 1, 45, false);
        // The properly signed link has a voting and bridge-sidecar quorum,
        // but its MAX+1 validator set can never produce a certificate.
        assertThrows(BridgeLightClientException.class,
                () -> BridgeProofService.buildLinkCertificate("L0", 0, f.cp0, 1, f.cp1,
                        f.params, f.proxy(), false));
        SlotService slotService = new SlotService();
        Field np = SlotService.class.getDeclaredField("networkParameters");
        np.setAccessible(true);
        np.set(slotService, f.params);
        long currentSlot = slotService.getCurrentSlot();
        long lookback = 10L * f.params.getSlotsPerEpoch();
        long oldSlot = Math.max(1L, currentSlot - lookback - 100L);
        rekeyOldVotes(f, oldSlot);
        Method prune = SlotService.class.getDeclaredMethod("pruneAttestationKeys",
                BlockStoreInterface.class);
        prune.setAccessible(true);
        BridgeVoteRetentionHookRegistry.clear();
        BridgeVoteRetentionHookRegistry.register(new net.bigtai.bridge.BridgeVoteRetentionRecorder());
        try {
            prune.invoke(slotService, f.proxy());
            assertFalse(hasVoteAt(f, oldSlot),
                    "H1: votes for an unsupported validator set must not be retained forever");
        } finally {
            BridgeVoteRetentionHookRegistry.clear();
        }
    }

    @Test
    void orphanedNonCanonicalTargetVotesArePruned() throws Exception {
        Fixture f = new Fixture("h1-noncanonical-target", 4, 4, 3, false);
        // A reorg left a different canonical reward at the target height.
        f.targetRewardOverride = Sha256Hash.of("reorged-target".getBytes());
        SlotService slotService = new SlotService();
        Field np = SlotService.class.getDeclaredField("networkParameters");
        np.setAccessible(true);
        np.set(slotService, f.params);
        long currentSlot = slotService.getCurrentSlot();
        long lookback = 10L * f.params.getSlotsPerEpoch();
        long oldSlot = Math.max(1L, currentSlot - lookback - 100L);
        rekeyOldVotes(f, oldSlot);
        Method prune = SlotService.class.getDeclaredMethod("pruneAttestationKeys",
                BlockStoreInterface.class);
        prune.setAccessible(true);
        BridgeVoteRetentionHookRegistry.clear();
        BridgeVoteRetentionHookRegistry.register(new net.bigtai.bridge.BridgeVoteRetentionRecorder());
        try {
            prune.invoke(slotService, f.proxy());
            assertFalse(hasVoteAt(f, oldSlot),
                    "H1: votes for a provably non-canonical reorged target must prune");
        } finally {
            BridgeVoteRetentionHookRegistry.clear();
        }
    }

    @Test
    void invalidSignatureRowDoesNotHideLaterValidRowInBuildLinkCertificate() throws Exception {
        Fixture f = new Fixture("h1-invalid-then-valid-cert", 4, 4, 2, false);
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(f.chainId, 0, f.cp0, 1, f.cp1,
                f.targetSet.getHash(), f.root);
        PQKey key = f.sourceKeys.get(2);
        AttestationData invalid = vote(f, key, 5, digest, false);
        AttestationData valid = vote(f, key, 30, digest, true);
        f.pos.put(attestationKey(5, key), Json.jsonmapper().writeValueAsBytes(invalid));
        f.pos.put(attestationKey(30, key), Json.jsonmapper().writeValueAsBytes(valid));

        BridgeCheckpointCertificate cert = BridgeProofService.buildLinkCertificate("L0", 0,
                f.cp0, 1, f.cp1, f.params, f.proxy(), false);
        assertNotNull(cert,
                "H1: an invalid row must not prevent a later valid row from certifying the link");
        assertEquals(3, cert.getSignatures().size());
    }

    @Test
    void bridgeSidecarQuorumIgnoresInvalidOrMissingRowsBeforeValidRow() throws Exception {
        Fixture f = new Fixture("h1-invalid-then-valid-quorum", 4, 4, 0, false);
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(f.chainId, 0, f.cp0, 1, f.cp1,
                f.targetSet.getHash(), f.root);
        PQKey key0 = f.sourceKeys.get(0);
        PQKey key1 = f.sourceKeys.get(1);
        PQKey key2 = f.sourceKeys.get(2);
        Method quorum = BridgeProofService.class.getDeclaredMethod("bridgeSidecarQuorum",
                String.class, long.class, Sha256Hash.class, long.class, Sha256Hash.class,
                List.class, NetworkParameters.class, BlockStoreInterface.class);
        quorum.setAccessible(true);

        List<AttestationData> invalidFirst = new ArrayList<>();
        invalidFirst.add(vote(f, key0, 1, digest, true));
        invalidFirst.add(vote(f, key1, 2, digest, true));
        invalidFirst.add(vote(f, key2, 3, digest, false));
        invalidFirst.add(vote(f, key2, 4, digest, true));
        assertEquals("YES", quorum.invoke(null, f.chainId, 0L, f.cp0, 1L, f.cp1,
                invalidFirst, f.params, f.proxy()).toString(),
                "H1: an invalid signature row must not mark the validator as seen");

        List<AttestationData> missingFirst = new ArrayList<>();
        missingFirst.add(vote(f, key0, 1, digest, true));
        missingFirst.add(vote(f, key1, 2, digest, true));
        AttestationData missing = vote(f, key2, 3, digest, true);
        missing.setBridgeCheckpointSignature(null);
        missingFirst.add(missing);
        missingFirst.add(vote(f, key2, 4, digest, true));
        assertEquals("YES", quorum.invoke(null, f.chainId, 0L, f.cp0, 1L, f.cp1,
                missingFirst, f.params, f.proxy()).toString(),
                "H1: a missing signature row must not mark the validator as seen");
    }

    private static AttestationData vote(Fixture f, PQKey key, long slot, Sha256Hash digest,
            boolean validSignature) {
        AttestationData att = new AttestationData();
        att.setSlot(slot);
        att.setEpoch(1);
        att.setSourceEpoch(0);
        att.setTargetEpoch(1);
        att.setSourceCheckpoint(f.cp0);
        att.setTargetCheckpoint(f.cp1);
        att.setValidatorPubkey(key.getPubKey());
        att.setBridgeCheckpointSignature(validSignature
                ? key.sign(digest).serialize() : new byte[] { 1, 2, 3 });
        return att;
    }

    private static String attestationKey(long slot, PQKey key) {
        return "attestation\u0000att_" + String.format("%020d", slot) + "_"
                + Utils.HEX.encode(key.getPubKey());
    }

    private static void stripBridgeSignatures(Fixture f) throws Exception {
        List<String> voteKeys = new ArrayList<>();
        for (String key : f.pos.keySet()) {
            if (key.startsWith("attestation\u0000att_")) {
                voteKeys.add(key);
            }
        }
        for (String key : voteKeys) {
            AttestationData att = Json.jsonmapper().readValue(f.pos.get(key),
                    AttestationData.class);
            att.setBridgeCheckpointSignature(null);
            f.pos.put(key, Json.jsonmapper().writeValueAsBytes(att));
        }
    }

    private static void rekeyOldVotes(Fixture f, long oldSlot) throws Exception {
        List<String> voteKeys = new ArrayList<>();
        for (String key : f.pos.keySet()) {
            if (key.startsWith("attestation\u0000att_")) {
                voteKeys.add(key);
            }
        }
        List<byte[]> values = new ArrayList<>();
        for (String key : voteKeys) {
            values.add(f.pos.remove(key));
        }
        for (int i = 0; i < voteKeys.size(); i++) {
            AttestationData att = Json.jsonmapper().readValue(values.get(i), AttestationData.class);
            att.setSlot(oldSlot + i);
            String pub = Utils.HEX.encode(att.getValidatorPubkey());
            f.pos.put("attestation\u0000att_" + String.format("%020d", oldSlot + i) + "_" + pub,
                    Json.jsonmapper().writeValueAsBytes(att));
        }
    }

    private static boolean hasVoteAt(Fixture f, long oldSlot) {
        String prefix = "attestation\u0000att_" + String.format("%020d", oldSlot) + "_";
        for (String key : f.pos.keySet()) {
            if (key.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }
}
