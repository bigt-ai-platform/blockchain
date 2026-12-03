package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.crypto.pq.PQScriptUtils;

/**
 * H6 (2026-12-03 review): a STAKE must prove possession of the validator key
 * over its withdrawal credentials and funding outpoint, or a staker could bind
 * a victim's pubkey to attacker-controlled creds and receive its leak mints and
 * slash refunds.
 */
class StakeProofOfPossessionTest {

    @Test
    void aProofOverTheCredentialsAndOutpointVerifiesOnlyUnderTheValidatorKey() throws Exception {
        PQKey validator = PQKey.createNew();
        PQKey attacker = PQKey.createNew();
        byte[] creds = validator.getPubKeyHash();
        Sha256Hash fundingBlock = Sha256Hash.of("funding-block".getBytes());
        Sha256Hash fundingTx = Sha256Hash.of("funding-tx".getBytes());

        Sha256Hash message = StakeService.stakeProofHash(creds, fundingBlock, fundingTx, 3);
        byte[] proof = validator.sign(message).serialize();

        assertTrue(PQScriptUtils.verifyPQ(validator.getPublicKeyBytes(), proof, message),
                "the validator's own proof must verify");
        assertFalse(PQScriptUtils.verifyPQ(attacker.getPublicKeyBytes(), proof, message),
                "another key's proof must not verify for this pubkey");

        Sha256Hash otherCreds = StakeService.stakeProofHash(attacker.getPubKeyHash(), fundingBlock,
                fundingTx, 3);
        assertFalse(PQScriptUtils.verifyPQ(validator.getPublicKeyBytes(), proof, otherCreds),
                "the proof is bound to the withdrawal credentials");
        Sha256Hash otherOutpoint = StakeService.stakeProofHash(creds, fundingBlock, fundingTx, 4);
        assertFalse(PQScriptUtils.verifyPQ(validator.getPublicKeyBytes(), proof, otherOutpoint),
                "the proof is bound to the funding outpoint");
    }

    @Test
    void thePayloadRoundTripsTheProof() throws Exception {
        PQKey validator = PQKey.createNew();
        byte[] creds = validator.getPubKeyHash();
        byte[] proof = validator.sign(StakeService.stakeProofHash(creds,
                Sha256Hash.of("b".getBytes()), Sha256Hash.of("t".getBytes()), 0)).serialize();

        byte[][] parsed = StakeService.parseStakeDepositData(
                StakeService.buildStakeDepositData(validator.getPubKey(), creds, proof));
        assertArrayEquals(validator.getPubKey(), parsed[0]);
        assertArrayEquals(creds, parsed[1]);
        assertNotNull(parsed[2]);
        assertArrayEquals(proof, parsed[2]);
    }
}
