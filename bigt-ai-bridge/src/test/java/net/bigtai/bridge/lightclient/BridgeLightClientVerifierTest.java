package net.bigtai.bridge.lightclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Utils;

public class BridgeLightClientVerifierTest {

    private static final Sha256Hash ROOT = Sha256Hash.of("confirmed-root".getBytes());

    private static ValidatorSetSnapshot.Validator entry(PQKey key, long weight) {
        return new ValidatorSetSnapshot.Validator(key.getPubKey(),
                BigInteger.valueOf(weight));
    }

    private static BridgeCheckpointCertificate.Signature sign(PQKey key, Sha256Hash digest) {
        return new BridgeCheckpointCertificate.Signature(key.getPubKey(),
                key.sign(digest).serialize());
    }

    private static BridgeCheckpointCertificate certificate(String chainId, long prevEpoch,
            Sha256Hash prevHash, long epoch, Sha256Hash blockHash,
            ValidatorSetSnapshot nextSet, List<PQKey> signers) {
        Sha256Hash nextHash = nextSet.getHash();
        List<BridgeCheckpointCertificate.Signature> signatures = new ArrayList<>();
        // Digest is independent of signatures; build with a placeholder then replace.
        BridgeCheckpointCertificate unsigned = new BridgeCheckpointCertificate(chainId, prevEpoch,
                prevHash, epoch, blockHash, nextHash, ROOT, nextSet,
                List.of(new BridgeCheckpointCertificate.Signature(
                        new byte[] { 1 }, new byte[] { 1 })));
        Sha256Hash digest = unsigned.signingDigest();
        for (PQKey signer : signers) {
            signatures.add(sign(signer, digest));
        }
        return new BridgeCheckpointCertificate(chainId, prevEpoch, prevHash, epoch, blockHash,
                nextHash, ROOT, nextSet, signatures);
    }

    private static ValidatorSetSnapshot snapshot(PQKey... keys) {
        List<ValidatorSetSnapshot.Validator> entries = new ArrayList<>();
        for (PQKey key : keys) {
            entries.add(entry(key, 10));
        }
        return ValidatorSetSnapshot.of(entries);
    }

    @Test
    public void validatorSnapshotIsCanonicalAndWeighted() {
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        ValidatorSetSnapshot first = ValidatorSetSnapshot.of(List.of(entry(a, 10), entry(b, 20)));
        ValidatorSetSnapshot second = ValidatorSetSnapshot.of(List.of(entry(b, 20), entry(a, 10)));
        assertEquals(first, second);
        assertEquals(first.getHash(), second.getHash());
        assertEquals(BigInteger.valueOf(30), first.getTotalWeight());
        assertTrue(first.hasSupermajority(BigInteger.valueOf(21)));
        assertFalse(first.hasSupermajority(BigInteger.valueOf(20)));
        assertThrows(IllegalArgumentException.class,
                () -> ValidatorSetSnapshot.of(List.of(entry(a, 1), entry(a, 2))));
        assertThrows(IllegalArgumentException.class,
                () -> new ValidatorSetSnapshot.Validator(a.getPubKey(), BigInteger.ZERO));
    }

    @Test
    public void snapshotSerializationRoundTripsAndRejectsTampering() throws Exception {
        ValidatorSetSnapshot set = snapshot(PQKey.createNew(), PQKey.createNew());
        byte[] encoded = set.toByteArray();
        ValidatorSetSnapshot parsed = ValidatorSetSnapshot.parse(encoded);
        assertEquals(set, parsed);
        assertEquals(set.getHash(), parsed.getHash());
        byte[] tampered = encoded.clone();
        tampered[0] ^= 1;
        assertThrows(Exception.class, () -> ValidatorSetSnapshot.parse(tampered));
    }

    @Test
    public void validCertificateAdvancesEpochAndRotatesSet() throws Exception {
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        PQKey c = PQKey.createNew();
        PQKey d = PQKey.createNew();
        ValidatorSetSnapshot set0 = snapshot(a, b, c, d);
        BridgeLightClientState state0 = new BridgeLightClientState("L1",
                0, Sha256Hash.of("genesis".getBytes()), set0);

        ValidatorSetSnapshot set1 = snapshot(b, c, d);
        BridgeCheckpointCertificate cert1 = certificate("L1", 0, state0.getCheckpointHash(),
                1, Sha256Hash.of("block-1".getBytes()), set1, List.of(a, b, c));
        BridgeLightClientState state1 = BridgeCheckpointVerifier.advance(state0, cert1);
        assertEquals(1, state1.getEpoch());
        assertEquals(Sha256Hash.of("block-1".getBytes()), state1.getCheckpointHash());
        assertEquals(set1, state1.getValidatorSet());

        BridgeCheckpointCertificate cert2 = certificate("L1", 1, state1.getCheckpointHash(),
                2, Sha256Hash.of("block-2".getBytes()), set1, List.of(b, c, d));
        BridgeLightClientState state2 = BridgeCheckpointVerifier.advance(state1, cert2);
        assertEquals(2, state2.getEpoch());
    }

    @Test
    public void insufficientOrUnauthorizedOrDuplicateSignersAreRejected() throws Exception {
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        PQKey c = PQKey.createNew();
        PQKey d = PQKey.createNew();
        PQKey outsider = PQKey.createNew();
        ValidatorSetSnapshot set = snapshot(a, b, c, d);
        BridgeLightClientState state = new BridgeLightClientState("L1",
                0, Sha256Hash.of("genesis".getBytes()), set);

        BridgeCheckpointCertificate onlyTwo = certificate("L1", 0, state.getCheckpointHash(),
                1, Sha256Hash.of("b".getBytes()), set, List.of(a, b));
        BridgeLightClientException noQuorum = assertThrows(BridgeLightClientException.class,
                () -> BridgeCheckpointVerifier.advance(state, onlyTwo));
        assertTrue(noQuorum.getMessage().contains("supermajority"));

        BridgeCheckpointCertificate unknown = certificate("L1", 0, state.getCheckpointHash(),
                1, Sha256Hash.of("b".getBytes()), set, List.of(a, b, c, outsider));
        assertThrows(BridgeLightClientException.class,
                () -> BridgeCheckpointVerifier.advance(state, unknown));

        BridgeCheckpointCertificate duplicate = certificate("L1", 0, state.getCheckpointHash(),
                1, Sha256Hash.of("b".getBytes()), set, List.of(a, a, b, c));
        assertThrows(BridgeLightClientException.class,
                () -> BridgeCheckpointVerifier.advance(state, duplicate));
    }

    @Test
    public void invalidSignatureAndWrongBindingAreRejected() throws Exception {
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(List.of(entry(a, 10), entry(b, 10)));
        BridgeLightClientState state = new BridgeLightClientState("L1",
                0, Sha256Hash.of("genesis".getBytes()), set);
        BridgeCheckpointCertificate valid = certificate("L1", 0, state.getCheckpointHash(),
                1, Sha256Hash.of("b".getBytes()), set, List.of(a, b));

        // Same signatures bound to another chain must fail verification.
        BridgeCheckpointCertificate otherChain = new BridgeCheckpointCertificate("OTHER", 0,
                valid.getPreviousCheckpointHash(), 1, valid.getBlockHash(),
                valid.getNextValidatorSetHash(), ROOT, valid.getNextValidatorSet(),
                valid.getSignatures());
        assertThrows(BridgeLightClientException.class,
                () -> BridgeCheckpointVerifier.advance(state, otherChain));

        BridgeCheckpointCertificate wrongPrevious = new BridgeCheckpointCertificate("L1", 0,
                Sha256Hash.of("other-genesis".getBytes()), 1, valid.getBlockHash(),
                valid.getNextValidatorSetHash(), ROOT, valid.getNextValidatorSet(),
                valid.getSignatures());
        assertThrows(BridgeLightClientException.class,
                () -> BridgeCheckpointVerifier.advance(state, wrongPrevious));

        BridgeCheckpointCertificate skipped = certificate("L1", 1, state.getCheckpointHash(),
                2, Sha256Hash.of("b".getBytes()), set, List.of(a, b));
        assertThrows(BridgeLightClientException.class,
                () -> BridgeCheckpointVerifier.advance(state, skipped));

        List<BridgeCheckpointCertificate.Signature> forged = new ArrayList<>(valid.getSignatures());
        forged.set(0, new BridgeCheckpointCertificate.Signature(a.getPubKey(), new byte[] { 1 }));
        BridgeCheckpointCertificate badSig = new BridgeCheckpointCertificate("L1", 0,
                valid.getPreviousCheckpointHash(), 1, valid.getBlockHash(),
                valid.getNextValidatorSetHash(), ROOT, valid.getNextValidatorSet(), forged);
        assertThrows(BridgeLightClientException.class,
                () -> BridgeCheckpointVerifier.advance(state, badSig));
    }

    @Test
    public void replayAndForkedSecondTargetAreRejectedAfterAdvance() throws Exception {
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        PQKey c = PQKey.createNew();
        ValidatorSetSnapshot set = snapshot(a, b, c);
        BridgeLightClientState state0 = new BridgeLightClientState("L1",
                0, Sha256Hash.of("genesis".getBytes()), set);
        BridgeCheckpointCertificate cert1 = certificate("L1", 0, state0.getCheckpointHash(),
                1, Sha256Hash.of("block-1".getBytes()), set, List.of(a, b, c));
        BridgeLightClientState state1 = BridgeCheckpointVerifier.advance(state0, cert1);

        // Replay against the advanced state fails.
        assertThrows(BridgeLightClientException.class,
                () -> BridgeCheckpointVerifier.advance(state1, cert1));

        // A competing target for epoch 1 must be presented against state1 as a
        // forward step, not as a replacement of the already-advanced epoch.
        BridgeCheckpointCertificate alt = certificate("L1", 0, state0.getCheckpointHash(),
                1, Sha256Hash.of("block-alt".getBytes()), set, List.of(a, b, c));
        assertThrows(BridgeLightClientException.class,
                () -> BridgeCheckpointVerifier.advance(state1, alt));
    }

    @Test
    public void certificateRoundTrips() throws Exception {
        PQKey a = PQKey.createNew();
        PQKey b = PQKey.createNew();
        ValidatorSetSnapshot set = snapshot(a, b);
        BridgeLightClientState state = new BridgeLightClientState("L1",
                0, Sha256Hash.of("genesis".getBytes()), set);
        BridgeCheckpointCertificate cert = certificate("L1", 0, state.getCheckpointHash(),
                1, Sha256Hash.of("b".getBytes()), set, List.of(a, b));
        byte[] encoded = cert.toByteArray();
        BridgeCheckpointCertificate parsed = BridgeCheckpointCertificate.parse(encoded);
        assertEquals(cert.getChainId(), parsed.getChainId());
        assertEquals(cert.getEpoch(), parsed.getEpoch());
        assertEquals(cert.getBlockHash(), parsed.getBlockHash());
        assertEquals(cert.getNextValidatorSetHash(), parsed.getNextValidatorSetHash());
        assertEquals(cert.getNextValidatorSet(), parsed.getNextValidatorSet());
        assertEquals(cert.signingDigest(), parsed.signingDigest());
        assertEquals(cert.getSignatures().size(), parsed.getSignatures().size());
        assertTrue(java.util.Arrays.equals(cert.toByteArray(), parsed.toByteArray()));
        assertThrows(BridgeLightClientException.class,
                () -> BridgeCheckpointVerifier.advance(state, null));
    }
}
