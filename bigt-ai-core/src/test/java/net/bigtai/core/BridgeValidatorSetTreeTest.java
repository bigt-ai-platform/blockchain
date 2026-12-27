package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class BridgeValidatorSetTreeTest {

    private static BridgeValidatorSetCommitment.Entry entry(int marker, long weight) {
        byte[] pubkey = new byte[32];
        pubkey[0] = (byte) (marker >>> 24);
        pubkey[1] = (byte) (marker >>> 16);
        pubkey[2] = (byte) (marker >>> 8);
        pubkey[3] = (byte) marker;
        for (int i = 4; i < pubkey.length; i++) {
            pubkey[i] = (byte) (marker * 13 + i);
        }
        return new BridgeValidatorSetCommitment.Entry(pubkey,
                BigInteger.valueOf(weight).multiply(BigInteger.valueOf(1_000_000L)));
    }

    @Test
    void leafProofsYieldPrefixIntervalsAndRejectTampering() {
        List<BridgeValidatorSetCommitment.Entry> entries = List.of(
                entry(3, 11), entry(1, 5), entry(2, 7), entry(4, 13));
        BridgeValidatorSetTree tree = BridgeValidatorSetTree.of(entries);
        assertEquals(4, tree.getLeafCount());
        assertEquals(new BigInteger("36000000"), tree.getTotalWeight());

        List<BridgeValidatorSetTree.LeafProof> proofs = new ArrayList<>();
        BigInteger expectedPrefix = BigInteger.ZERO;
        for (BridgeValidatorSetCommitment.Entry leaf : tree.getLeaves()) {
            BridgeValidatorSetTree.LeafProof proof = tree.proof(leaf.getPubkey());
            BridgeValidatorSetTree.LeafInterval interval = BridgeValidatorSetTree.verifyProof(
                    tree.getRoot(), tree.getTotalWeight(), proof);
            assertNotNull(interval);
            assertEquals(expectedPrefix, interval.prefix());
            assertEquals(leaf.getWeight(), interval.weight());
            assertEquals(proof.leafIndex(), interval.leafIndex());
            expectedPrefix = expectedPrefix.add(leaf.getWeight());
            proofs.add(proof);
        }
        assertEquals(tree.getTotalWeight(), expectedPrefix);

        BridgeValidatorSetTree.LeafProof valid = proofs.get(1);
        assertNull(BridgeValidatorSetTree.verifyProof(tree.getRoot(), tree.getTotalWeight(),
                new BridgeValidatorSetTree.LeafProof(valid.leafIndex(),
                        valid.pubkey(), valid.weight().add(BigInteger.ONE), valid.siblings())),
                "tampered weight must fail");
        List<BridgeValidatorSetTree.ProofNode> badSiblings = new ArrayList<>(valid.siblings());
        BridgeValidatorSetTree.ProofNode first = badSiblings.get(0);
        badSiblings.set(0, new BridgeValidatorSetTree.ProofNode(
                Sha256Hash.of("tampered".getBytes()).getBytes(), first.sum()));
        assertNull(BridgeValidatorSetTree.verifyProof(tree.getRoot(), tree.getTotalWeight(),
                new BridgeValidatorSetTree.LeafProof(valid.leafIndex(),
                        valid.pubkey(), valid.weight(), badSiblings)),
                "tampered path must fail");
        assertNull(BridgeValidatorSetTree.verifyProof(
                Sha256Hash.of("other-root".getBytes()), tree.getTotalWeight(), valid));
        assertNull(tree.proof(new byte[] { 1, 2, 3 }));
    }

    @Test
    void pointSortitionIsDeterministicAndWeightProportional() {
        List<BridgeValidatorSetCommitment.Entry> entries = new ArrayList<>();
        for (int i = 0; i < 16; i++) {
            entries.add(entry(i + 1, 1_000_000L));
        }
        // One validator with 4x the weight receives ~4x the points.
        entries.set(0, entry(1, 4_000_000L));
        BridgeValidatorSetTree tree = BridgeValidatorSetTree.of(entries);
        byte[] seed = Sha256Hash.of("bridge-epoch-seed".getBytes(StandardCharsets.UTF_8)).getBytes();
        int k = 128;
        Map<Integer, List<Integer>> coverage = tree.pointCoverage(seed, k);
        int totalPoints = coverage.values().stream().mapToInt(List::size).sum();
        assertEquals(k, totalPoints);
        assertTrue(coverage.get(0).size() > coverage.get(1).size(),
                "heavier validator should cover more sample points");
        assertEquals(coverage, tree.pointCoverage(seed, k));
        assertFalse(coverage.equals(tree.pointCoverage(
                Sha256Hash.of("another-seed".getBytes(StandardCharsets.UTF_8)).getBytes(), k)));

        // Every selected point falls inside the selected leaf's verified interval.
        List<BigInteger> prefixes = new ArrayList<>();
        BigInteger acc = BigInteger.ZERO;
        for (BridgeValidatorSetCommitment.Entry leaf : tree.getLeaves()) {
            prefixes.add(acc);
            acc = acc.add(leaf.getWeight());
        }
        for (Map.Entry<Integer, List<Integer>> e : coverage.entrySet()) {
            BridgeValidatorSetCommitment.Entry leaf = tree.getLeaves().get(e.getKey());
            BigInteger start = prefixes.get(e.getKey());
            BigInteger end = start.add(leaf.getWeight());
            for (int pointIndex : e.getValue()) {
                BigInteger point = BridgeValidatorSetTree.sortitionPoint(seed, pointIndex,
                        tree.getTotalWeight());
                assertTrue(point.compareTo(start) >= 0 && point.compareTo(end) < 0);
                assertEquals(e.getKey(), tree.locatePoint(point));
            }
        }
    }

    @Test
    void full1024SetTreeIsBoundedAndSortitionQuorumWorks() {
        List<BridgeValidatorSetCommitment.Entry> entries = new ArrayList<>();
        for (int i = 0; i < 1024; i++) {
            entries.add(entry(i + 1, 1_000_000L));
        }
        BridgeValidatorSetTree tree = BridgeValidatorSetTree.of(entries);
        assertEquals(1024, tree.getTreeSize());
        assertEquals(10, tree.proof(entries.get(511).getPubkey()).siblings().size());
        byte[] seed = Sha256Hash.of("seed-1024".getBytes(StandardCharsets.UTF_8)).getBytes();
        Map<Integer, List<Integer>> coverage = tree.pointCoverage(seed, 128);
        assertEquals(86, BridgeValidatorSetTree.quorum(128));
        assertEquals(129, BridgeValidatorSetTree.quorum(192));
        assertEquals(43, BridgeValidatorSetTree.quorum(64));
        assertTrue(coverage.size() <= 128);
        for (int index : coverage.keySet()) {
            assertTrue(tree.proof(entries.get(index).getPubkey()) != null);
        }
    }
}
