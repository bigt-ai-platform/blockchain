package net.bigtai.p2p.wire;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * Phase 3: the handshake rejects peers whose consensus-critical parameter digest
 * differs, before any verack/header/block exchange, naming the parameter group.
 */
class P2PHandshakeConsensusTest {

    private static final byte[] MAGIC = ChainMagic.forChainId("prediction");
    private static final byte[] GENESIS = new byte[32];

    static {
        GENESIS[0] = 0x24;
    }

    private static VersionMessage version(NetworkParameters params, long nonce) {
        return VersionMessage.defaults(0, nonce, "consensus-test", GENESIS)
                .withConsensusParameters(params.consensusDigest(),
                        params.consensusParameterGroupDigests());
    }

    @Test
    @Timeout(20)
    void differingSlotsPerEpochIsRejectedNamingTheParameterGroup() throws Exception {
        NetworkParameters local = new TestParams() {
            {
                setSlotsPerEpoch(8L);
            }
        };
        NetworkParameters remote = new TestParams() {
            {
                setSlotsPerEpoch(16L);
            }
        };
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<VersionMessage> serverSide = pool.submit(() -> {
                    try (Socket socket = server.accept()) {
                        socket.setSoTimeout(5_000);
                        return P2PHandshake.perform(new P2PCodec(MAGIC),
                                socket.getInputStream(), socket.getOutputStream(),
                                version(local, 2L), GENESIS);
                    }
                });
                Future<VersionMessage> clientSide = pool.submit(() -> {
                    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(),
                            server.getLocalPort())) {
                        socket.setSoTimeout(5_000);
                        return P2PHandshake.perform(new P2PCodec(MAGIC),
                                socket.getInputStream(), socket.getOutputStream(),
                                version(remote, 1L), GENESIS);
                    }
                });

                ExecutionException failure = assertThrows(ExecutionException.class,
                        () -> clientSide.get());
                assertTrue(failure.getCause() instanceof P2PProtocolException,
                        failure.getCause().toString());
                String message = failure.getCause().getMessage();
                assertTrue(message.contains("consensus parameter mismatch"), message);
                assertTrue(message.contains("slot-schedule") && message.contains("slotsPerEpoch"),
                        "mismatch reason must name the parameter group: " + message);
                assertThrows(ExecutionException.class, () -> serverSide.get());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(20)
    void differingOrderPriceShiftIsRejectedNamingTheParameterGroup() throws Exception {
        NetworkParameters local = new TestParams();
        NetworkParameters remote = new TestParams() {
            @Override
            public Integer getOrderPriceShift(String orderBaseTokens) {
                return 7;
            }
        };
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<VersionMessage> serverSide = pool.submit(() -> {
                    try (Socket socket = server.accept()) {
                        socket.setSoTimeout(5_000);
                        return P2PHandshake.perform(new P2PCodec(MAGIC),
                                socket.getInputStream(), socket.getOutputStream(),
                                version(local, 2L), GENESIS);
                    }
                });
                Future<VersionMessage> clientSide = pool.submit(() -> {
                    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(),
                            server.getLocalPort())) {
                        socket.setSoTimeout(5_000);
                        return P2PHandshake.perform(new P2PCodec(MAGIC),
                                socket.getInputStream(), socket.getOutputStream(),
                                version(remote, 1L), GENESIS);
                    }
                });

                ExecutionException failure = assertThrows(ExecutionException.class,
                        () -> clientSide.get());
                assertTrue(failure.getCause() instanceof P2PProtocolException,
                        failure.getCause().toString());
                String message = failure.getCause().getMessage();
                assertTrue(message.contains("consensus parameter mismatch"), message);
                assertTrue(message.contains("rule-activation-and-block-rules")
                                && message.contains("orderPriceShift"),
                        "mismatch reason must name the rule-activation group: " + message);
                assertThrows(ExecutionException.class, () -> serverSide.get());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(20)
    void identicalConsensusParametersConnect() throws Exception {
        NetworkParameters a = new TestParams();
        NetworkParameters b = new TestParams();
        VersionMessage seen = handshake(a, b);
        assertEquals(2L, seen.nonce());
    }

    @Test
    @Timeout(20)
    void operationalOnlyDifferencesStillConnect() throws Exception {
        NetworkParameters local = new TestParams();
        NetworkParameters remote = new TestParams() {
            @Override
            public String[] serverSeeds() {
                return new String[] { "http://different-peer.example" };
            }

            @Override
            public String[] registrySeeds() {
                return new String[] { "http://different-registry.example" };
            }
        };
        VersionMessage seen = handshake(local, remote);
        assertEquals(2L, seen.nonce());
    }

    @Test
    void versionPayloadRoundTripsConsensusDigestAndGroups() throws Exception {
        NetworkParameters params = new TestParams();
        VersionMessage original = version(params, 9L);
        VersionMessage parsed = VersionMessage.parse(original.serialize());
        org.junit.jupiter.api.Assertions.assertArrayEquals(
                params.consensusDigest(), parsed.consensusDigest());
        assertEquals(params.consensusParameterGroupDigests().keySet(),
                parsed.consensusGroupDigests().keySet());
        for (String key : params.consensusParameterGroupDigests().keySet()) {
            org.junit.jupiter.api.Assertions.assertArrayEquals(
                    params.consensusParameterGroupDigests().get(key),
                    parsed.consensusGroupDigests().get(key), key);
        }
    }

    private VersionMessage handshake(NetworkParameters localParams,
            NetworkParameters remoteParams) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<VersionMessage> serverSide = pool.submit(() -> {
                    try (Socket socket = server.accept()) {
                        socket.setSoTimeout(5_000);
                        return P2PHandshake.perform(new P2PCodec(MAGIC),
                                socket.getInputStream(), socket.getOutputStream(),
                                version(localParams, 2L), GENESIS);
                    }
                });
                Future<VersionMessage> clientSide = pool.submit(() -> {
                    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(),
                            server.getLocalPort())) {
                        socket.setSoTimeout(5_000);
                        return P2PHandshake.perform(new P2PCodec(MAGIC),
                                socket.getInputStream(), socket.getOutputStream(),
                                version(remoteParams, 1L), GENESIS);
                    }
                });
                VersionMessage clientSeen = clientSide.get();
                VersionMessage serverSeen = serverSide.get();
                assertEquals(2L, clientSeen.nonce());
                assertEquals(1L, serverSeen.nonce());
                return clientSeen;
            } finally {
                pool.shutdownNow();
            }
        }
    }
}
