package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;

import org.junit.jupiter.api.Test;

import net.bigtai.utils.Json;

/** Money and price leave the API as decimal strings so a JS BigInt client is exact. */
class OrderRecordJsonTest {

    @Test
    void amountsAndPriceAreSerializedAsStrings() throws Exception {
        BigInteger huge = BigInteger.ONE.shiftLeft(100);
        OrderRecord record = new OrderRecord(Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH, huge, "offer", true, false,
                null, huge.add(BigInteger.ONE), "target", new byte[] { 1 }, 0L, 0L, Side.BUY.name(), "addr", "base",
                BigInteger.valueOf(9_007_199_254_740_993L), 6);

        String json = Json.jsonmapper().writeValueAsString(record);
        assertTrue(json.contains("\"offerValue\" : \"" + huge + "\""), json);
        assertTrue(json.contains("\"targetValue\" : \"" + huge.add(BigInteger.ONE) + "\""), json);
        assertTrue(json.contains("\"price\" : \"9007199254740993\""), json);
    }
}
