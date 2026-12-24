package net.bigtai.bridge.lightclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.bridge.lightclient.BridgeCheckpointCertificate.Signature;
import net.bigtai.core.BridgeCheckpointDigest;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;

/**
 * C3 (latest review): certificate size must stay inside the 1 MiB transaction
 * cap at the agreed 3-validator set. Signers are index-encoded and an unchanged
 * validator set is omitted, so a long update chain is bounded.
 */
class BridgeCertificateCompactnessTest {

    @Test
    void indexSignersAndOmittedUnchangedSetKeepEvidenceCompact() throws Exception {
        List<PQKey> keys = new ArrayList<>();
        List<ValidatorSetSnapshot.Validator> entries = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            PQKey key = PQKey.createNew();
            keys.add(key);
            entries.add(new ValidatorSetSnapshot.Validator(key.getPubKey(),
                    BigInteger.valueOf(10)));
        }
        ValidatorSetSnapshot set = ValidatorSetSnapshot.of(entries);
        BridgeLightClientState state0 = new BridgeLightClientState("L0", 0,
                Sha256Hash.of("compact-genesis".getBytes()), set);
        Sha256Hash target = Sha256Hash.of("compact-target".getBytes());
        Sha256Hash root = Sha256Hash.of("compact-root".getBytes());
        Sha256Hash digest = BridgeCheckpointDigest.signingDigest("L0", 0,
                state0.getCheckpointHash(), 1, target, set.getHash(), root);
        List<Signature> compact = new ArrayList<>();
        List<Signature> explicit = new ArrayList<>();
        java.util.Map<String, PQKey> byPub = new java.util.HashMap<>();
        for (PQKey key : keys) {
            byPub.put(net.bigtai.core.Utils.HEX.encode(key.getPubKey()), key);
        }
        // Signer index refers to the SNAPSHOT's canonical (pubkey-sorted) order.
        List<ValidatorSetSnapshot.Validator> ordered = set.getValidators();
        for (int i = 0; i < ordered.size(); i++) {
            PQKey key = byPub.get(ordered.get(i).getPubkeyHex());
            byte[] sig = key.sign(digest).serialize();
            compact.add(new Signature(i, sig));
            explicit.add(new Signature(key.getPubKey(), sig));
        }
        BridgeCheckpointCertificate compactCert = new BridgeCheckpointCertificate("L0", 0,
                state0.getCheckpointHash(), 1, target, set.getHash(), root, null, compact);
        BridgeCheckpointCertificate explicitCert = new BridgeCheckpointCertificate("L0", 0,
                state0.getCheckpointHash(), 1, target, set.getHash(), root, set, explicit);

        byte[] compactBytes = compactCert.toByteArray();
        byte[] explicitBytes = explicitCert.toByteArray();
        assertTrue(compactBytes.length < explicitBytes.length,
                "index signers + omitted unchanged set must be smaller");
        assertTrue(compactBytes.length < 16 * 1024,
                "one 3-validator link must stay far below the 1 MiB tx cap: "
                        + compactBytes.length);

        // An omitted snapshot is accepted when the trusted set hash matches.
        BridgeCheckpointCertificate parsed = BridgeCheckpointCertificate.parse(compactBytes);
        BridgeLightClientState state1 = BridgeCheckpointVerifier.advance(state0, parsed);
        assertEquals(1, state1.getEpoch());
        assertEquals(set, state1.getValidatorSet());

        // 20-epoch gap hex-encoded in a transaction stays under 1 MiB.
        long total = (long) compactBytes.length * 20 * 2;
        assertTrue(total < 1024L * 1024L,
                "20-epoch chain hex size must fit the transaction cap: " + total);
        assertTrue(BridgeProofService.MAX_CERTIFICATE_CHAIN_BYTES * 2L < 1024L * 1024L,
                "the certificate-chain budget must leave room for hex+JSON in a 1 MiB tx");
    }
}
