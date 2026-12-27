package net.bigtai.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.databind.JsonNode;

import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import net.bigtai.core.Coin;
import net.bigtai.core.FeeSchedule;
import net.bigtai.core.Transaction;
import net.bigtai.core.Utils;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;
import net.bigtai.utils.Json;

class FeeCalculateEndpointTest {

    private static final class TestController extends BaseDispatcherController {
        @Override
        protected String getChainName() {
            return "test";
        }

        @Override
        protected boolean handleLayerSpecific(net.bigtai.params.ReqCmd reqCmd, byte[] bodyByte,
                HttpServletResponse httpServletResponse, com.google.common.base.Stopwatch watch,
                BlockStoreInterface store, String reqCmdName) {
            return false;
        }

        void setParams(NetworkParameters params) {
            this.networkParameters = params;
        }
    }

    private static final class CapturingServletOutputStream extends ServletOutputStream {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();

        @Override
        public void write(int b) {
            out.write(b);
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setWriteListener(WriteListener writeListener) {
        }

        byte[] bytes() {
            return out.toByteArray();
        }
    }

    @Test
    void feeCalculateReturnsTheSamePurePolicyBreakdown() throws Exception {
        TestParams params = new TestParams();
        params.setFeeSchedule(FeeSchedule.v1());
        Transaction tx = new Transaction(params);
        tx.addOutput(Coin.valueOf(1_000_000L), new net.bigtai.script.Script(new byte[] { 0x51 }));
        byte[] raw = tx.bitcoinSerialize();
        TransactionFeeExpectation expected = new TransactionFeeExpectation(
                net.bigtai.core.TransactionFeePolicy.requiredFee(tx, params.getFeeSchedule()));
        assertEquals(BigInteger.valueOf(500_000L), expected.requiredFee());

        TestController controller = new TestController();
        controller.setParams(params);
        HttpServletResponse response = mock(HttpServletResponse.class);
        CapturingServletOutputStream out = new CapturingServletOutputStream();
        when(response.getOutputStream()).thenReturn(out);
        String body = "{\"rawTxHex\":\"" + Utils.HEX.encode(raw) + "\",\"policyVersion\":1}";
        controller.calculateFee(body.getBytes(StandardCharsets.UTF_8), response);

        JsonNode json = Json.jsonmapper().readTree(out.bytes());
        assertEquals(1, json.get("policyVersion").asInt());
        assertTrue(json.get("policyEnabled").asBoolean());
        assertEquals("500000", json.get("baseFee").asText());
        assertEquals(expected.requiredFee().toString(), json.get("requiredFee").asText());
        assertEquals(params.consensusDigestHex(), json.get("policyHash").asText());
        verify(response).setStatus(HttpServletResponse.SC_OK);
    }

    private record TransactionFeeExpectation(BigInteger requiredFee) {
    }
}
