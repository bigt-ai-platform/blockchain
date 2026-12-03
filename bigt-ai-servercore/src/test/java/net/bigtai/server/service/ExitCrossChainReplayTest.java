package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import net.bigtai.core.PQKey;
import net.bigtai.core.Sha256Hash;
import net.bigtai.crypto.pq.PQScriptUtils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * F4 (2026-12-04 review): the exit pre-image was {@code pubkey ‖ nonce} with no
 * domain tag or chain id, so a signed exit could be replayed between L0 and
 * ORDER (or any chain using the same validator key).
 *
 * <p>The pre-image is now {@code H("bigtai/exit/v1" ‖ chainId ‖ pubkey ‖
 * nonce)}.
 */
class ExitCrossChainReplayTest {

    @Test
    void anExitSignedForOneChainDoesNotVerifyOnAnother() throws Exception {
        PQKey key = PQKey.createNewMLDSA();
        long nonce = 7L;
        NetworkParameters l0 = TestParams.get();
        NetworkParameters order = new TestParams() {
            @Override
            public String getChainId() {
                return "ORDER";
            }
        };

        byte[] l0Message = StakeService.buildExitMessage(key.getPubKey(), nonce, l0);
        byte[] orderMessage = StakeService.buildExitMessage(key.getPubKey(), nonce, order);
        assertFalse(java.util.Arrays.equals(l0Message, orderMessage),
                "the chain id must be part of the signed pre-image");

        byte[] signature = key.sign(Sha256Hash.of(l0Message)).serialize();
        assertTrue(PQScriptUtils.verifyPQ(key.getPublicKeyBytes(), signature,
                Sha256Hash.of(l0Message)), "the same chain verifies");
        assertFalse(PQScriptUtils.verifyPQ(key.getPublicKeyBytes(), signature,
                Sha256Hash.of(orderMessage)), "a replay on another chain must fail");

        // The domain tag alone separates this from any other signed message.
        assertFalse(java.util.Arrays.equals(l0Message,
                java.nio.ByteBuffer.allocate(key.getPubKey().length + 8)
                        .put(key.getPubKey()).putLong(nonce).array()));
    }
}
