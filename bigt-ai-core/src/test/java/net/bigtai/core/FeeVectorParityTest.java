package net.bigtai.core;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.InputStream;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.params.TestParams;
import net.bigtai.utils.Json;

/**
 * Shared golden-vector contract for Java and external clients
 * (plan/fee-market.md §8.1). Raw canonical bytes and every policy field are
 * compared against the same pure Java policy used by consensus.
 */
class FeeVectorParityTest {

    @Test
    @SuppressWarnings("unchecked")
    void javaPolicyMatchesSharedGoldenVectors() throws Exception {
        try (InputStream in = getClass().getResourceAsStream(
                "/fee-market-v1-vectors.json")) {
            assertNotNull(in, "shared fee vector resource must be on the classpath");
            Map<String, Object> doc = Json.jsonmapper().readValue(in, Map.class);
            assertEquals(1, ((Number) doc.get("policyVersion")).intValue());
            assertEquals(500_000L, ((Number) doc.get("baseFee")).longValue());
            assertEquals(10_000L, ((Number) doc.get("feeRatePerKb")).longValue());
            List<Map<String, Object>> vectors = (List<Map<String, Object>>) doc.get("vectors");
            assertEquals(4, vectors.size());
            TestParams params = new TestParams();
            FeeSchedule schedule = FeeSchedule.v1();
            for (Map<String, Object> vector : vectors) {
                String name = String.valueOf(vector.get("name"));
                byte[] raw = Utils.HEX.decode(String.valueOf(vector.get("rawTxHex")));
                Transaction tx = params.getDefaultSerializer().makeTransaction(raw);
                assertEquals(String.valueOf(vector.get("rawTxHex")),
                        Utils.HEX.encode(tx.bitcoinSerialize()), name + " canonical bytes");
                TransactionFeePolicy.Breakdown b = TransactionFeePolicy.analyze(tx, schedule);
                assertEquals(num(vector, "canonicalTxBytes"), b.canonicalTxBytes(), name);
                assertEquals(num(vector, "outputCount"), b.outputCount(), name);
                assertEquals(num(vector, "extraOutputs"), b.extraOutputs(), name);
                assertEquals(num(vector, "sigOps"), b.sigOps(), name);
                assertEquals(num(vector, "persistentPayloadBytes"), b.persistentPayloadBytes(), name);
                assertEquals(num(vector, "weight"), b.weight(), name);
                assertEquals(num(vector, "includedWeight"), b.includedWeight(), name);
                assertEquals(num(vector, "chargeableWeight"), b.chargeableWeight(), name);
                assertEquals(num(vector, "extraOutputWeight"), b.extraOutputWeight(), name);
                assertEquals(num(vector, "billableWeight"), b.billableWeight(), name);
                assertEquals(new BigInteger(String.valueOf(vector.get("weightFee"))), b.weightFee(), name);
                assertEquals(new BigInteger(String.valueOf(vector.get("requiredFee"))),
                        b.requiredFee(), name);
            }
        }
    }

    private static long num(Map<String, Object> map, String key) {
        return ((Number) map.get(key)).longValue();
    }
}
