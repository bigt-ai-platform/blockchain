package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;

/**
 * 2026-12-20 review item 18: the P2P relay deduped on raw JSON/frame bytes, so
 * every byte variant of one vote was a new object and a vote {@code processVote}
 * rejected (garbage signature) was still cached and relayed. Dedup on the signed
 * content instead: message hash + signature.
 */
class P2PRelayVoteKeyTest {

    @Test
    void byteVariantsOfOneVoteShareAKey() throws Exception {
        AttestationData first = vote();
        AttestationData reparsed = net.bigtai.utils.Json.jsonmapper().readValue(
                net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(first), AttestationData.class);
        assertEquals(P2PRelayService.signedVoteKey(first), P2PRelayService.signedVoteKey(reparsed),
                "a re-serialised copy is the same signed vote");
    }

    @Test
    void aForgedCopyDoesNotShareTheRealVotesKey() throws Exception {
        PQKey key = PQKey.createNew();
        AttestationData real = vote();
        real.setValidatorPubkey(key.getPubKey());
        net.bigtai.server.service.CasperService.useAttestationPolicy(new TestParams());
        real.setSignature(key.sign(real.signingHash(new TestParams())).serialize());

        AttestationData forged = net.bigtai.utils.Json.jsonmapper().readValue(
                net.bigtai.utils.Json.jsonmapper().writeValueAsBytes(real), AttestationData.class);
        forged.setSignature(new byte[] { 9, 9, 9 });

        assertEquals(real.getMessageHash(), forged.getMessageHash(),
                "the message hash does not commit the signature");
        assertNotEquals(P2PRelayService.signedVoteKey(real), P2PRelayService.signedVoteKey(forged),
                "a forged signature must not replace the real vote in the dedupe set");
        assertTrue(P2PRelayService.signedVoteKey(real).length() < 200,
                "the relay dedupe key is a fixed-size digest, not signature-sized");
    }

    @Test
    void anOversizedVoteHasNoRelayDedupeKey() {
        AttestationData oversized = vote();
        oversized.setSignature(new byte[AttestationData.MAX_SERIALIZED_BYTES + 1]);
        assertNull(P2PRelayService.signedVoteKey(oversized),
                "a vote outside the consensus byte bounds must be rejected before dedupe");
    }

    private AttestationData vote() {
        AttestationData att = new AttestationData();
        att.setSlot(1L);
        att.setEpoch(0L);
        att.setSourceEpoch(0L);
        att.setTargetEpoch(1L);
        att.setBeaconBlockHash(Sha256Hash.of("beacon".getBytes()));
        att.setSourceCheckpoint(Sha256Hash.of("source".getBytes()));
        att.setTargetCheckpoint(Sha256Hash.of("target".getBytes()));
        att.setValidatorPubkey(new byte[] { 1, 2, 3 });
        return att;
    }
}
