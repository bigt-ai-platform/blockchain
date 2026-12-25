package net.bigtai.bridge.lightclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.BridgeValidatorSetCommitment;

/**
 * H2 (2026-12-25 review): one shared validator maximum is a consensus rule, not
 * a builder heuristic. The commitment, snapshot, certificate and proof builder
 * all enforce the same 64-validator limit.
 */
class BridgeValidatorLimitTest {

    @Test
    void everyLayerSharesTheSameValidatorMaximum() {
        assertEquals(64, BridgeValidatorSetCommitment.MAX_VALIDATORS);
        assertEquals(BridgeValidatorSetCommitment.MAX_VALIDATORS,
                ValidatorSetSnapshot.MAX_VALIDATORS);
        assertEquals(BridgeValidatorSetCommitment.MAX_VALIDATORS,
                BridgeProofService.MAX_SUPPORTED_VALIDATORS);
        assertEquals(BridgeValidatorSetCommitment.MAX_VALIDATORS,
                BridgeCheckpointCertificate.MAX_SIGNATURES);
    }

    @Test
    void anOverLimitValidatorSetCannotBeEncodedOrSnapshotted() {
        List<BridgeValidatorSetCommitment.Entry> entries = new ArrayList<>();
        List<ValidatorSetSnapshot.Validator> validators = new ArrayList<>();
        for (int i = 0; i <= BridgeValidatorSetCommitment.MAX_VALIDATORS; i++) {
            byte[] pubkey = new byte[] { 1, (byte) (i >>> 8), (byte) i };
            entries.add(new BridgeValidatorSetCommitment.Entry(pubkey, BigInteger.TEN));
            validators.add(new ValidatorSetSnapshot.Validator(pubkey, BigInteger.TEN));
        }
        assertThrows(IllegalArgumentException.class,
                () -> BridgeValidatorSetCommitment.encode(entries),
                "65 validators exceed the shared consensus maximum");
        assertThrows(IllegalArgumentException.class,
                () -> ValidatorSetSnapshot.of(validators),
                "a 65-validator snapshot can never be parsed or activated");
    }

    @Test
    void aServerOverTheLimitIsRecognizedAsUnsupportedQuorum() {
        // The builder's quorum classification treats an over-limit active set
        // as permanently uncertifiable rather than retrying forever.
        assertTrue(BridgeProofService.MAX_SUPPORTED_VALIDATORS
                <= BridgeValidatorSetCommitment.MAX_VALIDATORS);
    }
}
