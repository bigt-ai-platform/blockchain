package net.bigtai.state;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.crypto.pq.BcPQSignatureProvider;
import net.bigtai.crypto.pq.PQSignatureProvider;

/** R14/R16 snapshot vote, QC and validator-module encoding tests. */
public class SnapshotVoteCodecTest {

    private static final BcPQSignatureProvider PROVIDER = new BcPQSignatureProvider();

    private static PQSignatureProvider.KeyPair key(int seedByte) {
        byte[] seed = new byte[32];
        Arrays.fill(seed, (byte) seedByte);
        return PROVIDER.generateKeyPair(net.bigtai.crypto.pq.PQConstants.ALG_ML_DSA_87, seed);
    }

    @Test
    public void validatorValueGoldenVector() {
        byte[] value = ValidatorModule.encodeValue(BigInteger.valueOf(1000), 7);
        assertEquals("0000000203e80000000000000007", HexFormat.of().formatHex(value));
    }

    @Test
    public void validatorSetRootEmptyAndOrderingRules() {
        assertEquals("1dbb21b7874475c45b1dc25b6e1fc31b3450160a8ff156dade8cd849dd4cfcfa",
                HexFormat.of().formatHex(StateTree.EMPTY_ROOT));
        assertEquals(32, ValidatorModule.root(List.of()).length);

        List<ValidatorModule.Entry> set = List.of(
                new ValidatorModule.Entry(new byte[2592], BigInteger.ONE));
        byte[] root = ValidatorModule.root(set);
        assertEquals(32, root.length);

        // Unsorted (descending) set must fail closed.
        byte[] a = new byte[2592];
        byte[] b = new byte[2592];
        a[0] = 2;
        b[0] = 1;
        List<ValidatorModule.Entry> unsorted = List.of(
                new ValidatorModule.Entry(a, BigInteger.ONE),
                new ValidatorModule.Entry(b, BigInteger.ONE));
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> ValidatorModule.root(unsorted));

        // Duplicate pubkey fails closed.
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> ValidatorModule.requireSorted(List.of(
                        new ValidatorModule.Entry(a, BigInteger.ONE),
                        new ValidatorModule.Entry(a, BigInteger.ONE))));

        // Non-positive weight fails closed.
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> ValidatorModule.encodeValue(BigInteger.ZERO, 0));
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> ValidatorModule.encodeValue(BigInteger.valueOf(-5), 0));

        // Wrong pubkey length fails closed.
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> ValidatorModule.keyMaterial(new byte[10]));

        // More than 1024 entries fails closed.
        List<ValidatorModule.Entry> tooMany = new ArrayList<>();
        for (int i = 0; i < 1025; i++) {
            byte[] pub = new byte[2592];
            pub[0] = (byte) (i >> 8);
            pub[1] = (byte) i;
            tooMany.add(new ValidatorModule.Entry(pub, BigInteger.ONE));
        }
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> ValidatorModule.sortAndValidate(tooMany));
    }

    @Test
    public void voteAndQcSignVerifyAndRejectTampering() {
        List<PQSignatureProvider.KeyPair> pairs = List.of(key(11), key(12), key(13), key(14));
        List<ValidatorModule.Entry> set = new ArrayList<>();
        for (PQSignatureProvider.KeyPair p : pairs) {
            set.add(new ValidatorModule.Entry(p.publicKey(), BigInteger.ONE));
        }
        List<ValidatorModule.Entry> sortedSet = ValidatorModule.sortAndValidate(set);

        byte[] body = "canonical-fss-body-bytes".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] bodyHash = SnapshotVoteCodec.snapshotBodyHash(body);
        byte[] commitment = SnapshotVoteCodec.snapshotCommitment(bodyHash);
        byte[] checkpointHash = new byte[32];
        Arrays.fill(checkpointHash, (byte) 9);

        // Three of four validators sign.
        List<SnapshotVoteCodec.Vote> votes = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            PQSignatureProvider.KeyPair pair = pairs.get(i);
            SnapshotVoteCodec.Vote vote = SnapshotVoteCodec.sign(PROVIDER, pair.privateKey(),
                    commitment, checkpointHash, 100, 3, pair.publicKey());
            byte[] encoded = vote.encode();
            assertEquals(7305, encoded.length);
            SnapshotVoteCodec.Vote decoded = SnapshotVoteCodec.Vote.decode(encoded);
            assertEquals(100, decoded.checkpointChainlength());
            assertTrue(SnapshotVoteCodec.verifyVoteSignature(PROVIDER, decoded));
            votes.add(vote);
        }

        SnapshotVoteCodec.Qc qc = SnapshotVoteCodec.assemble(PROVIDER, sortedSet, votes, commitment,
                checkpointHash, 100, 3);
        assertTrue(SnapshotVoteCodec.verify(PROVIDER, qc, bodyHash, sortedSet, checkpointHash, 100, 3));
        SnapshotVoteCodec.Qc decodedQc = SnapshotVoteCodec.Qc.decode(qc.encode());
        assertArrayEquals(qc.encode(), decodedQc.encode());
        decodedQc.requireCanonicalEncoding();
        decodedQc.requireCanonicalEncoding(sortedSet.size());
        // Non-canonical alternate bitmap (extra trailing zero byte) is rejected
        // once the validator count is known, and verify fails closed.
        byte[] paddedBitmap = new byte[qc.signerBitmap().length + 1];
        System.arraycopy(qc.signerBitmap(), 0, paddedBitmap, 0, qc.signerBitmap().length);
        SnapshotVoteCodec.Qc paddedQc = new SnapshotVoteCodec.Qc(qc.version(),
                qc.snapshotCommitment(), qc.checkpointHash(), qc.checkpointChainlength(),
                qc.checkpointEpoch(), qc.validatorSetRoot(), qc.signatureCount(), paddedBitmap,
                qc.signatures());
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> paddedQc.requireCanonicalEncoding(sortedSet.size()));
        assertFalse(SnapshotVoteCodec.verify(PROVIDER, paddedQc, bodyHash, sortedSet,
                checkpointHash, 100, 3));
        // Non-zero padding bits above N are also non-canonical.
        byte[] dirtyPadding = qc.signerBitmap().clone();
        dirtyPadding[dirtyPadding.length - 1] |= (byte) 0x80;
        SnapshotVoteCodec.Qc dirtyQc = new SnapshotVoteCodec.Qc(qc.version(),
                qc.snapshotCommitment(), qc.checkpointHash(), qc.checkpointChainlength(),
                qc.checkpointEpoch(), qc.validatorSetRoot(), qc.signatureCount(), dirtyPadding,
                qc.signatures());
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> dirtyQc.requireCanonicalEncoding(sortedSet.size()));
        assertTrue(SnapshotVoteCodec.verify(PROVIDER, decodedQc, bodyHash, sortedSet, checkpointHash,
                100, 3));

        // Wrong checkpoint epoch fails.
        assertFalse(SnapshotVoteCodec.verify(PROVIDER, qc, bodyHash, sortedSet, checkpointHash, 100, 4));
        // Wrong commitment (body) fails.
        assertFalse(SnapshotVoteCodec.verify(PROVIDER, qc,
                "other-body".getBytes(java.nio.charset.StandardCharsets.UTF_8), sortedSet,
                checkpointHash, 100, 3));
        // A tampered signature fails.
        List<byte[]> sigs = new ArrayList<>(qc.signatures());
        byte[] badSig = sigs.get(0).clone();
        badSig[0] ^= 0x01;
        sigs.set(0, badSig);
        SnapshotVoteCodec.Qc badQc = new SnapshotVoteCodec.Qc(qc.version(), qc.snapshotCommitment(),
                qc.checkpointHash(), qc.checkpointChainlength(), qc.checkpointEpoch(),
                qc.validatorSetRoot(), qc.signatureCount(), qc.signerBitmap(), sigs);
        assertFalse(SnapshotVoteCodec.verify(PROVIDER, badQc, bodyHash, sortedSet, checkpointHash, 100, 3));

        // Only two of four votes is not a strict supermajority.
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> SnapshotVoteCodec.assemble(PROVIDER, sortedSet, votes.subList(0, 2), commitment,
                        checkpointHash, 100, 3));
    }

    @Test
    public void qcRejectsConflictingVotersAndDuplicateSigners() {
        List<PQSignatureProvider.KeyPair> pairs = List.of(key(21), key(22), key(23));
        List<ValidatorModule.Entry> set = new ArrayList<>();
        for (PQSignatureProvider.KeyPair p : pairs) {
            set.add(new ValidatorModule.Entry(p.publicKey(), BigInteger.ONE));
        }
        List<ValidatorModule.Entry> sortedSet = ValidatorModule.sortAndValidate(set);
        byte[] bodyHash = SnapshotVoteCodec.snapshotBodyHash("body".getBytes());
        byte[] commitment = SnapshotVoteCodec.snapshotCommitment(bodyHash);
        byte[] otherCommitment = SnapshotVoteCodec.snapshotCommitment(
                SnapshotVoteCodec.snapshotBodyHash("other".getBytes()));
        byte[] cp = new byte[32];
        SnapshotVoteCodec.Vote v1 = SnapshotVoteCodec.sign(PROVIDER, pairs.get(0).privateKey(),
                commitment, cp, 10, 1, pairs.get(0).publicKey());
        SnapshotVoteCodec.Vote v2 = SnapshotVoteCodec.sign(PROVIDER, pairs.get(1).privateKey(),
                commitment, cp, 10, 1, pairs.get(1).publicKey());
        SnapshotVoteCodec.Vote v3 = SnapshotVoteCodec.sign(PROVIDER, pairs.get(2).privateKey(),
                commitment, cp, 10, 1, pairs.get(2).publicKey());
        // Duplicate signer.
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> SnapshotVoteCodec.assemble(PROVIDER, sortedSet, List.of(v1, v2, v3, v1),
                        commitment, cp, 10, 1));
        // Conflicting commitment vote from a fourth signer fails.
        SnapshotVoteCodec.Vote conflicting = SnapshotVoteCodec.sign(PROVIDER,
                pairs.get(0).privateKey(), otherCommitment, cp, 10, 1, pairs.get(0).publicKey());
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> SnapshotVoteCodec.assemble(PROVIDER, sortedSet, List.of(v1, v2, v3, conflicting),
                        commitment, cp, 10, 1));
        // Unknown signer fails.
        PQSignatureProvider.KeyPair outsider = key(99);
        SnapshotVoteCodec.Vote unknown = SnapshotVoteCodec.sign(PROVIDER, outsider.privateKey(),
                commitment, cp, 10, 1, outsider.publicKey());
        assertThrows(StateCodec.MalformedEncodingException.class,
                () -> SnapshotVoteCodec.assemble(PROVIDER, sortedSet, List.of(v1, v2, v3, unknown),
                        commitment, cp, 10, 1));
    }

    @Test
    public void qcWorstCaseIs4738294Bytes() {
        int n = 1024;
        byte[] bitmap = new byte[n / 8];
        Arrays.fill(bitmap, (byte) 0xFF);
        List<byte[]> signatures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            byte[] s = new byte[SnapshotVoteCodec.SIGNATURE_BYTES];
            signatures.add(s);
        }
        SnapshotVoteCodec.Qc qc = new SnapshotVoteCodec.Qc(1, new byte[32], new byte[32], 100, 3,
                new byte[32], n, bitmap, signatures);
        byte[] encoded = qc.encode();
        assertEquals(4_738_294, encoded.length);
        assertTrue(encoded.length <= SnapshotConstants.MAX_QC_BYTES);
        SnapshotVoteCodec.Qc decoded = SnapshotVoteCodec.Qc.decode(encoded);
        assertEquals(n, decoded.signatureCount());
        assertEquals(encoded.length, decoded.encode().length);
    }

    @Test
    public void artifactIdentitiesAreDomainSeparated() {
        byte[] bodyHash = SnapshotVoteCodec.snapshotBodyHash(new byte[] {1, 2, 3});
        byte[] commitment = SnapshotVoteCodec.snapshotCommitment(bodyHash);
        byte[] id = SnapshotVoteCodec.snapshotId(bodyHash);
        byte[] digest = SnapshotVoteCodec.snapshotVoteDigest(commitment);
        assertFalse(Arrays.equals(bodyHash, commitment));
        assertFalse(Arrays.equals(bodyHash, id));
        assertFalse(Arrays.equals(commitment, id));
        assertFalse(Arrays.equals(id, digest));
    }
}
