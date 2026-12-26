package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.BridgeSigningRecord;
import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.PQKey;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * F5 (2026-12-25 review): bridge sidecar conflicts and finalized-checkpoint
 * contradictions are verifiable slashing evidence; identical re-signatures,
 * different chains and malformed signatures are not.
 */
class BridgeSidecarSlashingTest {

    private final NetworkParameters params = lightClientParams();

    /** F5: bridge sidecar slashing only applies on a light-client chain. */
    private static NetworkParameters lightClientParams() {
        TestParams params = new TestParams();
        params.setBridgeLightClientEnabled(true);
        return params;
    }

    private BridgeSigningRecord record(PQKey key, String chainId, long previousEpoch,
            Sha256Hash previousCheckpoint, long epoch, Sha256Hash checkpoint,
            Sha256Hash validatorSetHash, Sha256Hash root) {
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest(chainId, previousEpoch,
                previousCheckpoint, epoch, checkpoint, validatorSetHash, root);
        BridgeSigningRecord r = new BridgeSigningRecord();
        r.setChainId(chainId);
        r.setPreviousEpoch(previousEpoch);
        r.setPreviousCheckpoint(previousCheckpoint.toString());
        r.setEpoch(epoch);
        r.setCheckpoint(checkpoint.toString());
        r.setValidatorSetHash(validatorSetHash.toString());
        r.setConfirmedBlocksRoot(root.toString());
        r.setSignerPubkey(Utils.HEX.encode(key.getPubKey()));
        r.setSignature(Utils.HEX.encode(key.sign(digest).serialize()));
        return r;
    }

    @Test
    void conflictingBridgeDigestsByTheSameSignerAreSlashable() {
        PQKey key = PQKey.createNew();
        Sha256Hash prev = Sha256Hash.of("prev".getBytes());
        Sha256Hash set = Sha256Hash.of("set".getBytes());
        Sha256Hash root = Sha256Hash.of("root".getBytes());
        BridgeSigningRecord a = record(key, params.getChainId(), 0, prev, 1,
                Sha256Hash.of("cp-a".getBytes()), set, root);
        BridgeSigningRecord b = record(key, params.getChainId(), 0, prev, 1,
                Sha256Hash.of("cp-b".getBytes()), set, root);
        assertTrue(SlashingService.isSlashableBridgeSidecar(a, b, null, params));
        assertTrue(SlashingService.isSlashableBridgeSidecar(b, a, null, params));
    }

    @Test
    void sourceOnlyDifferenceWithIdenticalTargetCommitmentIsNotSlashable() {
        // F3 (2026-12-26 review): an honest source-checkpoint regression after a
        // reorg re-signs the same target commitment. A validator restored from a
        // snapshot (no local duty guard row) may produce such a pair; it must
        // never be slashed.
        PQKey key = PQKey.createNew();
        Sha256Hash set = Sha256Hash.of("set".getBytes());
        Sha256Hash root = Sha256Hash.of("root".getBytes());
        Sha256Hash cp = Sha256Hash.of("cp".getBytes());
        BridgeSigningRecord a = record(key, params.getChainId(), 0,
                Sha256Hash.of("source-a".getBytes()), 2, cp, set, root);
        BridgeSigningRecord b = record(key, params.getChainId(), 1,
                Sha256Hash.of("source-b".getBytes()), 2, cp, set, root);
        assertTrue(a.structurallyValid() && b.structurallyValid());
        assertFalse(java.util.Arrays.equals(a.getSignature().getBytes(), b.getSignature().getBytes()));
        assertFalse(SlashingService.isSlashableBridgeSidecar(a, b, null, params),
                "a source-only regression with the same target commitment is not slashable");
    }

    @Test
    void anyTargetCommitmentDifferenceAtTheSameEpochIsSlashable() {
        PQKey key = PQKey.createNew();
        Sha256Hash prev = Sha256Hash.of("prev".getBytes());
        Sha256Hash set = Sha256Hash.of("set".getBytes());
        Sha256Hash root = Sha256Hash.of("root".getBytes());
        Sha256Hash cp = Sha256Hash.of("cp".getBytes());
        BridgeSigningRecord base = record(key, params.getChainId(), 1, prev, 2, cp, set, root);
        assertTrue(SlashingService.isSlashableBridgeSidecar(base,
                record(key, params.getChainId(), 1, prev, 2,
                        Sha256Hash.of("other-cp".getBytes()), set, root), null, params),
                "a differing target checkpoint must be slashable");
        assertTrue(SlashingService.isSlashableBridgeSidecar(base,
                record(key, params.getChainId(), 1, prev, 2,
                        cp, Sha256Hash.of("other-set".getBytes()), root), null, params),
                "a differing validator-set hash must be slashable");
        assertTrue(SlashingService.isSlashableBridgeSidecar(base,
                record(key, params.getChainId(), 1, prev, 2,
                        cp, set, Sha256Hash.of("other-root".getBytes())), null, params),
                "a differing confirmed-blocks root must be slashable");
    }

    @Test
    void nonAdvancingEpochRecordIsStructurallyInvalidAndNeverEvidence() {
        PQKey key = PQKey.createNew();
        Sha256Hash prev = Sha256Hash.of("prev".getBytes());
        Sha256Hash set = Sha256Hash.of("set".getBytes());
        Sha256Hash root = Sha256Hash.of("root".getBytes());
        BridgeSigningRecord same = record(key, params.getChainId(), 2, prev, 2,
                Sha256Hash.of("cp-a".getBytes()), set, root);
        BridgeSigningRecord backwards = record(key, params.getChainId(), 3, prev, 2,
                Sha256Hash.of("cp-b".getBytes()), set, root);
        assertFalse(same.structurallyValid(), "previousEpoch == epoch is invalid");
        assertFalse(backwards.structurallyValid(), "previousEpoch > epoch is invalid");
        assertFalse(SlashingService.isSlashableBridgeSidecar(same, backwards, null, params));
        assertFalse(SlashingService.contradictsFinalizedCheckpoint(same, null, null, params));
    }

    @Test
    void nonLightClientChainBridgeEvidenceIsDeterministicallyNotApplicable() {
        // F5 (2026-12-26 review): a disabled chain may legitimately carry no
        // validator-set commitment at a boundary; bridge evidence there is a
        // deterministic negative verdict, never a transient deferral.
        TestParams disabled = new TestParams();
        PQKey key = PQKey.createNew();
        Sha256Hash prev = Sha256Hash.of("prev".getBytes());
        Sha256Hash set = Sha256Hash.of("set".getBytes());
        Sha256Hash root = Sha256Hash.of("root".getBytes());
        BridgeSigningRecord a = record(key, disabled.getChainId(), 0, prev, 1,
                Sha256Hash.of("cp-a".getBytes()), set, root);
        BridgeSigningRecord b = record(key, disabled.getChainId(), 0, prev, 1,
                Sha256Hash.of("cp-b".getBytes()), set, root);
        assertFalse(SlashingService.isSlashableBridgeSidecar(a, b, null, disabled),
                "a non-light-client chain has no bridge-sidecar slashing rule");
        CasperService.ChainFinalityAnchor fin =
                new CasperService.ChainFinalityAnchor(1L, a.checkpointHash(), 1L);
        assertFalse(SlashingService.contradictsFinalizedCheckpoint(a, fin, null, disabled),
                "a non-light-client chain is deterministically not applicable");
    }

    @Test
    void identicalOrReSignedDigestIsNotSlashable() {
        PQKey key = PQKey.createNew();
        Sha256Hash prev = Sha256Hash.of("prev".getBytes());
        Sha256Hash set = Sha256Hash.of("set".getBytes());
        Sha256Hash root = Sha256Hash.of("root".getBytes());
        Sha256Hash cp = Sha256Hash.of("cp".getBytes());
        BridgeSigningRecord a = record(key, params.getChainId(), 0, prev, 1, cp, set, root);
        BridgeSigningRecord b = record(key, params.getChainId(), 0, prev, 1, cp, set, root);
        assertFalse(SlashingService.isSlashableBridgeSidecar(a, b, null, params));
        assertNotNull(a.getSignature());
    }

    @Test
    void differentChainIdsAreNeverAConflict() {
        PQKey key = PQKey.createNew();
        Sha256Hash prev = Sha256Hash.of("prev".getBytes());
        Sha256Hash set = Sha256Hash.of("set".getBytes());
        Sha256Hash root = Sha256Hash.of("root".getBytes());
        BridgeSigningRecord a = record(key, "L0", 0, prev, 1,
                Sha256Hash.of("cp-a".getBytes()), set, root);
        BridgeSigningRecord b = record(key, "ORDER", 0, prev, 1,
                Sha256Hash.of("cp-b".getBytes()), set, root);
        assertFalse(SlashingService.isSlashableBridgeSidecar(a, b, null, params));
    }

    private static byte[] cumulativeSnapshot(List<Sha256Hash> hashes) throws Exception {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeInt(1);
        out.writeInt(hashes == null ? 0 : hashes.size());
        if (hashes != null) {
            for (Sha256Hash hash : hashes) {
                out.write(hash.getBytes());
            }
        }
        out.flush();
        return bytes.toByteArray();
    }

    @Test
    void branchFinalizedPredicateSlashesWrongRootAtCanonicalCheckpointButNotALosingForkVote()
            throws Exception {
        PQKey key = PQKey.createNew();
        Sha256Hash prev = Sha256Hash.of("prev".getBytes());
        Sha256Hash set = Sha256Hash.of("set".getBytes());
        Sha256Hash root = Sha256Hash.of("root".getBytes());
        long slots = params.getSlotsPerEpoch();
        Block canonicalBlock = Block.setBlock7(params, Sha256Hash.ZERO_HASH,
                Sha256Hash.ZERO_HASH, BlockType.BLOCKTYPE_CROSSTANGLE.name(), 0, 0);
        Transaction rewardTx = new Transaction(params);
        rewardTx.setDataClassName("RewardInfo");
        RewardInfo rewardInfo = new RewardInfo(Sha256Hash.ZERO_HASH,
                new java.util.HashSet<>(), 1L * slots);
        rewardInfo.setValidatorSetHash(set);
        rewardTx.setData(rewardInfo.toByteArray());
        canonicalBlock.addTransaction(rewardTx);
        canonicalBlock.invalidateTransactionHashes();
        Sha256Hash canonical = canonicalBlock.getHash();
        Map<String, byte[]> pos = new HashMap<>();
        pos.put("bridge_confirm\u0000cs2|" + Utils.HEX.encode(canonical.getBytes()),
                cumulativeSnapshot(List.of()));
        BlockStoreInterface store = (BlockStoreInterface) Proxy.newProxyInstance(
                getClass().getClassLoader(), new Class<?>[] { BlockStoreInterface.class },
                (proxy, method, args) -> {
                    String name = method.getName();
                    if ("get".equals(name)) {
                        return canonical.equals(args[0]) ? canonicalBlock : null;
                    }
                    if ("getPosState".equals(name)) {
                        return pos.get(args[0] + "\u0000" + args[1]);
                    }
                    if ("getPosStateByServicePrefix".equals(name)) {
                        return new HashMap<String, byte[]>();
                    }
                    if ("getPosStateKeysByServicePrefix".equals(name)) {
                        return new java.util.HashSet<String>();
                    }
                    if ("getMaxConfirmedReward".equals(name)) {
                        TXReward reward = new TXReward();
                        reward.setBlockHash(canonical);
                        reward.setChainLength(1L * slots);
                        return reward;
                    }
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
                });

        Sha256Hash canonicalRoot = net.bigtai.core.MerkleProof.computeRoot(
                java.util.List.of(canonical));
        net.bigtai.server.service.CasperService.ChainFinalityAnchor fin =
                new net.bigtai.server.service.CasperService.ChainFinalityAnchor(1L, canonical,
                        1L * slots);
        BridgeSigningRecord matching = record(key, params.getChainId(), 0, prev, 1,
                canonical, set, canonicalRoot);
        BridgeSigningRecord wrongRoot = record(key, params.getChainId(), 0, prev, 1,
                canonical, set, root);
        BridgeSigningRecord losingForkVote = record(key, params.getChainId(), 0, prev, 1,
                Sha256Hash.of("conflict".getBytes()), set, root);

        assertTrue(SlashingService.contradictsFinalizedCheckpoint(wrongRoot, fin, store, params),
                "a record naming the canonical boundary with a false root is self-contradictory");
        assertFalse(SlashingService.contradictsFinalizedCheckpoint(matching, fin, store, params),
                "the exact canonical boundary and root is not slashable");
        assertFalse(SlashingService.contradictsFinalizedCheckpoint(losingForkVote, fin, store,
                params),
                "a lone honest vote for a losing fork is not slashable without a second signature");
    }

    @Test
    void evidenceClaimedFinalizedEpochCannotExceedTheBranchFinalizedEpoch() {
        PQKey key = PQKey.createNew();
        Sha256Hash prev = Sha256Hash.of("prev".getBytes());
        Sha256Hash set = Sha256Hash.of("set".getBytes());
        Sha256Hash root = Sha256Hash.of("root".getBytes());
        Sha256Hash canonical = Sha256Hash.of("canonical".getBytes());
        long slots = params.getSlotsPerEpoch();
        net.bigtai.server.service.CasperService.ChainFinalityAnchor fin =
                new net.bigtai.server.service.CasperService.ChainFinalityAnchor(1L, canonical,
                        slots);
        BridgeSigningRecord future = record(key, params.getChainId(), 1, prev, 2,
                Sha256Hash.of("future-fork".getBytes()), set, root);
        assertFalse(SlashingService.contradictsFinalizedCheckpoint(future, fin, null, params),
                "a record above the branch finalized epoch is not judged against that branch");
    }

    @Test
    void oldMatchingRecordTestCompatibility() {
        // Kept as a direct record-integrity check: malformed or unverifiable
        // records are never evidence, regardless of the branch anchor.
        PQKey key = PQKey.createNew();
        Sha256Hash prev = Sha256Hash.of("prev".getBytes());
        Sha256Hash set = Sha256Hash.of("set".getBytes());
        Sha256Hash root = Sha256Hash.of("root".getBytes());
        Sha256Hash canonical = Sha256Hash.of("canonical".getBytes());
        long slots = params.getSlotsPerEpoch();
        net.bigtai.server.service.CasperService.ChainFinalityAnchor fin =
                new net.bigtai.server.service.CasperService.ChainFinalityAnchor(1L, canonical,
                        slots);
        BridgeSigningRecord matching = record(key, params.getChainId(), 0, prev, 1,
                canonical, set, root);
        matching.setSignature(Utils.HEX.encode(new byte[] { 1, 2, 3 }));
        assertFalse(SlashingService.contradictsFinalizedCheckpoint(matching, fin, null, params));
    }

    @Test
    void malformedOrWrongSignatureIsNeverEvidence() {
        PQKey key = PQKey.createNew();
        Sha256Hash prev = Sha256Hash.of("prev".getBytes());
        Sha256Hash set = Sha256Hash.of("set".getBytes());
        Sha256Hash root = Sha256Hash.of("root".getBytes());
        BridgeSigningRecord a = record(key, params.getChainId(), 0, prev, 1,
                Sha256Hash.of("cp-a".getBytes()), set, root);
        BridgeSigningRecord b = record(key, params.getChainId(), 0, prev, 1,
                Sha256Hash.of("cp-b".getBytes()), set, root);
        b.setSignature(Utils.HEX.encode(new byte[] { 1, 2, 3, 4 }));
        assertFalse(SlashingService.isSlashableBridgeSidecar(a, b, null, params));

        Map<String, Object> map = new HashMap<>();
        map.put("bridgeSigning1", "not-a-record");
        assertFalse(SlashingService.isSlashableBridgeSidecar(map, map, null, params));
    }

    @Test
    void claimedFinalizedEpochIsNotPartOfTheEvidenceIdentity() {
        PQKey key = PQKey.createNew();
        Sha256Hash prev = Sha256Hash.of("prev".getBytes());
        Sha256Hash set = Sha256Hash.of("set".getBytes());
        Sha256Hash root = Sha256Hash.of("root".getBytes());
        Sha256Hash canonical = Sha256Hash.of("canonical".getBytes());
        BridgeSigningRecord record = record(key, params.getChainId(), 0, prev, 1,
                canonical, set, root);
        Map<String, Object> claimedLow = new HashMap<>();
        claimedLow.put("bridgeSigning1", record);
        claimedLow.put("finalizedEpoch", 1L);
        Map<String, Object> claimedHigh = new HashMap<>();
        claimedHigh.put("bridgeSigning1", record);
        claimedHigh.put("finalizedEpoch", 999L);
        Sha256Hash low = StakeService.evidenceHashOf(claimedLow, params);
        Sha256Hash high = StakeService.evidenceHashOf(claimedHigh, params);
        assertTrue(low != null, "the bridge evidence must have an identity");
        assertEquals(low, high,
                "R5: untrusted finalizedEpoch must not create a second identity for the same record");
    }

    @Test
    void proofKeyClaimIsConsumedOnceAndReleasedWhenSubmissionFails() {
        SlashingService service = new SlashingService();
        assertTrue(service.claimProofKey("bridge-proof-key"));
        assertFalse(service.claimProofKey("bridge-proof-key"),
                "a duplicate submission must not run verification or propose twice");
        service.releaseProofKey("bridge-proof-key");
        assertTrue(service.claimProofKey("bridge-proof-key"),
                "a failed submission may retry the same proof key");
    }
}
