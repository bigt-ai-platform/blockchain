package net.bigtai.server.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import com.sun.net.httpserver.HttpServer;

import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.params.ReqCmd;
import net.bigtai.response.ErrorResponse;
import net.bigtai.response.GetTXRewardResponse;
import net.bigtai.utils.Json;

/**
 * The bridge drill runs against L1 nodes whose shared dispatcher serves
 * {@code getChainNumber} but rejects the L0-only {@code getOptimisticFinality}
 * command with error code 100. These tests use a stub that behaves the same.
 */
class BridgeDrillChainInfoTest {

    @Test
    void readsFinalityFromGetChainNumberWhenOtherCommandsAreRejected() throws Exception {
        AtomicInteger chainNumberCalls = new AtomicInteger();
        AtomicInteger unsupportedCalls = new AtomicInteger();
        byte[] response = chainNumberResponse(42L, 199L);
        HttpServer server = stub(response, chainNumberCalls, unsupportedCalls);
        try {
            BridgeDrillChainInfo.Snapshot snapshot =
                    BridgeDrillChainInfo.fetch("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            assertEquals(42L, snapshot.finalizedEpoch());
            assertEquals(199L, snapshot.confirmedChainLength());
            assertEquals(1, chainNumberCalls.get(), "the drill must read the shared getChainNumber command");
            assertEquals(0, unsupportedCalls.get(),
                    "the drill must not send getOptimisticFinality to L1");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void failsClearlyWhenFinalizedEpochIsMissing() throws Exception {
        AtomicInteger chainNumberCalls = new AtomicInteger();
        AtomicInteger unsupportedCalls = new AtomicInteger();
        HttpServer server = stub(chainNumberResponse(null, 199L), chainNumberCalls, unsupportedCalls);
        try {
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> BridgeDrillChainInfo.fetch(
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/"));
            assertTrue(error.getMessage().contains("finalizedEpoch"),
                    "missing finality must name the field: " + error.getMessage());
            assertTrue(error.getMessage().contains("refusing to treat"),
                    "missing finality must not be treated as epoch 0: " + error.getMessage());
            assertEquals(1, chainNumberCalls.get());
            assertEquals(0, unsupportedCalls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void acceptsAFinalizedGenesisEpochOfZero() throws Exception {
        AtomicInteger chainNumberCalls = new AtomicInteger();
        AtomicInteger unsupportedCalls = new AtomicInteger();
        HttpServer server = stub(chainNumberResponse(0L, 0L), chainNumberCalls, unsupportedCalls);
        try {
            BridgeDrillChainInfo.Snapshot snapshot =
                    BridgeDrillChainInfo.fetch("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            assertEquals(0L, snapshot.finalizedEpoch());
            assertEquals(0L, snapshot.confirmedChainLength());
            assertEquals(0, unsupportedCalls.get());
        } finally {
            server.stop(0);
        }
    }

    private static byte[] chainNumberResponse(Long finalizedEpoch, long chainLength)
            throws Exception {
        TXReward reward = new TXReward(Sha256Hash.of(("head-" + chainLength).getBytes()),
                true, false, Sha256Hash.of("prev".getBytes()), null, chainLength);
        GetTXRewardResponse response = GetTXRewardResponse.create(reward);
        response.setFinalizedEpoch(finalizedEpoch);
        response.setFinalizedChainLength(chainLength);
        return Json.jsonmapper().writeValueAsBytes(response);
    }

    /**
     * Emulates the shared dispatcher's unknown-command reply (error code 100)
     * for every command except getChainNumber.
     */
    private static HttpServer stub(byte[] chainNumberResponse, AtomicInteger chainNumberCalls,
            AtomicInteger unsupportedCalls) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        byte[] rejected = Json.jsonmapper().writeValueAsBytes(ErrorResponse.create(100));
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            String path = exchange.getRequestURI().getPath();
            byte[] body;
            if (path.endsWith("/" + ReqCmd.getChainNumber.name())) {
                chainNumberCalls.incrementAndGet();
                body = chainNumberResponse;
            } else {
                unsupportedCalls.incrementAndGet();
                body = rejected;
            }
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        return server;
    }
}
