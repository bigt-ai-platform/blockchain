package net.bigtai.utils;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import net.bigtai.exception.ServerErrorException;

/**
 * Anchor paging returns a top-level JSON array; the shared response check must
 * not require every response to be a JSON object. Error envelopes still fail.
 */
class OkHttp3UtilResponseTest {

    @Test
    void jsonArrayResponsesAreAccepted() {
        assertDoesNotThrow(() -> OkHttp3Util.checkResponse(
                "[{\"chainId\":\"L1\"}]".getBytes(StandardCharsets.UTF_8), "http://l0/getAnchors"));
    }

    @Test
    void errorEnvelopeStillCarriesTheServerCode() {
        ServerErrorException error = assertThrows(ServerErrorException.class,
                () -> OkHttp3Util.checkResponse(
                        "{\"errorcode\":503,\"message\":\"busy\"}".getBytes(StandardCharsets.UTF_8),
                        "http://l0/getAnchors"));
        assertEquals(503, error.getCode());
    }
}
