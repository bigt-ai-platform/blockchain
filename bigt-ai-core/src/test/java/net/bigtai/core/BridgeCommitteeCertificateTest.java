package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class BridgeCommitteeCertificateTest {

    private static final int K = 4;

    @Test
    void quorumCertificateVerifiesAndDuplicateOrMissingPointsFail() {
        Fixture f = fixture();
        BridgeCommitteeCertificate.Certificate quorum = certificate(f, 0, 1, 2);
        assertTrue(BridgeCommitteeCertificate.verify(quorum));

        BridgeCommitteeCertificate.Certificate belowQuorum = certificate(f, 0, 1);
        assertFalse(BridgeCommitteeCertificate.verify(belowQuorum),
                "fewer than quorum distinct points must fail");

        List<BridgeCommitteeCertificate.Entry> duplicate = new ArrayList<>(quorum.entries());
        duplicate.add(duplicate.get(0));
        assertFalse(BridgeCommitteeCertificate.verify(
                new BridgeCommitteeCertificate.Certificate(quorum.header(), duplicate)),
                "one signer cannot be counted twice");
    }

    @Test
    void wrongPointTamperedProofAndBadSignatureFailClosed() {
        Fixture f = fixture();
        BridgeCommitteeCertificate.Certificate good = certificate(f, 0, 1, 2);
        BridgeCommitteeCertificate.Entry first = good.entries().get(0);

        int wrongPoint = preferredPointOutside(first, f);
        BridgeCommitteeCertificate.Entry misclaimed = sign(f, first.proof().leafIndex(),
                new int[] { wrongPoint });
        List<BridgeCommitteeCertificate.Entry> wrongEntries = new ArrayList<>(good.entries());
        wrongEntries.set(0, misclaimed);
        assertFalse(BridgeCommitteeCertificate.verify(
                new BridgeCommitteeCertificate.Certificate(good.header(), wrongEntries)),
                "an entry claiming a point outside its interval must fail");

        BridgeValidatorSetTree.LeafProof p = first.proof();
        List<BridgeValidatorSetTree.ProofNode> siblings = new ArrayList<>(p.siblings());
        BridgeValidatorSetTree.ProofNode node = siblings.get(0);
        siblings.set(0, new BridgeValidatorSetTree.ProofNode(
                Sha256Hash.of("tampered".getBytes(StandardCharsets.UTF_8)).getBytes(), node.sum()));
        BridgeCommitteeCertificate.Entry tampered = new BridgeCommitteeCertificate.Entry(
                first.pubkey(), new BridgeValidatorSetTree.LeafProof(p.leafIndex(), p.pubkey(),
                        p.weight(), siblings), first.pointIndices(), first.signature());
        List<BridgeCommitteeCertificate.Entry> tamperedEntries = new ArrayList<>(good.entries());
        tamperedEntries.set(0, tampered);
        assertFalse(BridgeCommitteeCertificate.verify(
                new BridgeCommitteeCertificate.Certificate(good.header(), tamperedEntries)),
                "a tampered Merkle proof must fail");

        byte[] badSig = first.signature();
        badSig[badSig.length - 1] ^= 0x01;
        BridgeCommitteeCertificate.Entry forged = new BridgeCommitteeCertificate.Entry(
                first.pubkey(), first.proof(), first.pointIndices(), badSig);
        List<BridgeCommitteeCertificate.Entry> forgedEntries = new ArrayList<>(good.entries());
        forgedEntries.set(0, forged);
        assertFalse(BridgeCommitteeCertificate.verify(
                new BridgeCommitteeCertificate.Certificate(good.header(), forgedEntries)),
                "a bad ML-DSA signature must fail");
    }

    private static int preferredPointOutside(BridgeCommitteeCertificate.Entry entry, Fixture f) {
        assertTrue(entry.pointIndices().length > 0);
        BridgeValidatorSetTree.LeafInterval interval = BridgeValidatorSetTree.verifyProof(
                f.header.validatorSetRoot(), f.header.totalEffectiveStake(), entry.proof());
        for (int j = 0; j < K; j++) {
            if (!interval.contains(BridgeValidatorSetTree.sortitionPoint(
                    f.header.sortitionSeed(), j, f.header.totalEffectiveStake()))) {
                return j;
            }
        }
        throw new AssertionError("no point outside the interval");
    }

    private static BridgeCommitteeCertificate.Certificate certificate(Fixture f, int... points) {
        Map<Integer, List<Integer>> byLeaf = new HashMap<>();
        for (int point : points) {
            BigInteger p = BridgeValidatorSetTree.sortitionPoint(f.header.sortitionSeed(), point,
                    f.header.totalEffectiveStake());
            int leaf = f.tree.locatePoint(p);
            byLeaf.computeIfAbsent(leaf, ignored -> new ArrayList<>()).add(point);
        }
        List<BridgeCommitteeCertificate.Entry> entries = new ArrayList<>();
        for (Map.Entry<Integer, List<Integer>> e : byLeaf.entrySet()) {
            int[] idx = e.getValue().stream().mapToInt(Integer::intValue).toArray();
            entries.add(sign(f, e.getKey(), idx));
        }
        return new BridgeCommitteeCertificate.Certificate(f.header, entries);
    }

    private static BridgeCommitteeCertificate.Entry sign(Fixture f, int leafIndex, int[] points) {
        BridgeValidatorSetCommitment.Entry leaf = f.tree.getLeaves().get(leafIndex);
        PQKey key = f.keys.get(leaf.getPubkeyHex());
        BridgeValidatorSetTree.LeafProof proof = f.tree.proof(leaf.getPubkey());
        byte[] signature = key.sign(BridgeCommitteeCertificate.entrySigningDigest(
                f.header, points)).serialize();
        return new BridgeCommitteeCertificate.Entry(leaf.getPubkey(), proof, points, signature);
    }

    private static Fixture fixture() {
        List<BridgeValidatorSetCommitment.Entry> entries = new ArrayList<>();
        Map<String, PQKey> keys = new HashMap<>();
        for (int i = 0; i < 4; i++) {
            PQKey key = PQKey.createNewMLDSA();
            entries.add(new BridgeValidatorSetCommitment.Entry(key.getPubKey(),
                    BigInteger.valueOf(1_000_000L + i * 1_000L)));
            keys.put(Utils.HEX.encode(key.getPubKey()), key);
        }
        BridgeValidatorSetTree tree = BridgeValidatorSetTree.of(entries);
        BridgeCommitteeCertificate.Header header = new BridgeCommitteeCertificate.Header(
                "L0", 4L, hash("prev"), 5L, hash("checkpoint"), tree.getRoot(),
                hash("blocks"), tree.getTotalWeight(),
                Sha256Hash.of("committee-seed".getBytes(StandardCharsets.UTF_8)).getBytes(), K);
        assertEquals(BridgeValidatorSetTree.quorum(K), 3);
        return new Fixture(tree, header, keys);
    }

    private static Sha256Hash hash(String label) {
        return Sha256Hash.of(label.getBytes(StandardCharsets.UTF_8));
    }

    private record Fixture(BridgeValidatorSetTree tree,
            BridgeCommitteeCertificate.Header header, Map<String, PQKey> keys) {
    }
}
