package net.bigtai.kafka;

import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;

/** Kafka vote-dedupe keys must stay bounded and still distinguish forged copies. */
class AttestationVoteKeyTest {

    private static AttestationData vote(byte[] signature) {
        AttestationData att = new AttestationData();
        att.setSlot(1L);
        att.setEpoch(0L);
        att.setSourceEpoch(0L);
        att.setTargetEpoch(0L);
        att.setBeaconBlockHash(Sha256Hash.of("head".getBytes()));
        att.setSourceCheckpoint(Sha256Hash.ZERO_HASH);
        att.setTargetCheckpoint(Sha256Hash.ZERO_HASH);
        att.setValidatorPubkey(new byte[] { 1, 2, 3 });
        att.setRandaoCommitment(new byte[32]);
        att.setRandaoReveal(new byte[32]);
        att.setSignature(signature);
        return att;
    }

    @Test
    void aLargeSignatureDoesNotProduceAnUnboundedKey() {
        byte[] bigA = new byte[4_000];
        byte[] bigB = new byte[4_000];
        bigB[0] = 1;
        String keyA = AttestationStreamHandler.voteKey(vote(bigA));
        String keyB = AttestationStreamHandler.voteKey(vote(bigB));
        assertNotNull(keyA);
        assertTrue(keyA.length() < 200, "the key must be fixed-size, not signature-sized");
        assertNotEquals(keyA, keyB, "different signatures must not share a dedupe key");
    }

    @Test
    void anOversizedAttestationHasNoDedupeKey() {
        AttestationData att = vote(new byte[AttestationData.MAX_SERIALIZED_BYTES + 1]);
        assertNull(AttestationStreamHandler.voteKey(att),
                "an oversized vote must be rejected before adding a dedupe key");
    }
}
