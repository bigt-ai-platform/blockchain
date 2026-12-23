package net.bigtai.p2p.wire;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

class P2PHandshakeTest {

    private static final byte[] MAGIC = ChainMagic.forChainId("prediction");
    private static final byte[] GENESIS = new byte[32];
    private static final byte[] CONSENSUS_DIGEST = new byte[32];

    static {
        GENESIS[0] = 0x42;
        CONSENSUS_DIGEST[0] = 0x5a;
    }

    private static VersionMessage version(long nonce, String agent, int height) {
        return VersionMessage.defaults(height, nonce, agent, GENESIS)
                .withConsensusParameters(CONSENSUS_DIGEST, java.util.Map.of());
    }

    @Test
    @Timeout(20)
    void twoSocketsCompleteTheHandshake() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<VersionMessage> serverSide = pool.submit(() -> {
                    try (Socket socket = server.accept()) {
                        socket.setSoTimeout(5_000);
                        return P2PHandshake.perform(new P2PCodec(MAGIC),
                                socket.getInputStream(), socket.getOutputStream(),
                                version(2L, "server", 10), GENESIS);
                    }
                });
                Future<VersionMessage> clientSide = pool.submit(() -> {
                    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(),
                            server.getLocalPort())) {
                        socket.setSoTimeout(5_000);
                        return P2PHandshake.perform(new P2PCodec(MAGIC),
                                socket.getInputStream(), socket.getOutputStream(),
                                version(1L, "client", 20), GENESIS);
                    }
                });

                VersionMessage seenByClient = clientSide.get();
                VersionMessage seenByServer = serverSide.get();
                assertEquals("server", seenByClient.userAgent());
                assertEquals(10, seenByClient.startHeight());
                assertEquals(2L, seenByClient.nonce());
                assertEquals("client", seenByServer.userAgent());
                assertEquals(20, seenByServer.startHeight());
                assertEquals(1L, seenByServer.nonce());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(20)
    void sameNonceIsRejectedAsSelfConnection() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<VersionMessage> serverSide = pool.submit(() -> {
                    try (Socket socket = server.accept()) {
                        socket.setSoTimeout(5_000);
                        return P2PHandshake.perform(new P2PCodec(MAGIC),
                                socket.getInputStream(), socket.getOutputStream(),
                                version(7L, "server", 0), GENESIS);
                    }
                });
                Future<VersionMessage> clientSide = pool.submit(() -> {
                    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(),
                            server.getLocalPort())) {
                        socket.setSoTimeout(5_000);
                        return P2PHandshake.perform(new P2PCodec(MAGIC),
                                socket.getInputStream(), socket.getOutputStream(),
                                version(7L, "client", 0), GENESIS);
                    }
                });

                assertSelfConnection(clientSide);
                assertSelfConnection(serverSide);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    private static void assertSelfConnection(Future<VersionMessage> future) {
        ExecutionException failure = assertThrows(ExecutionException.class, future::get);
        assertInstanceOf(P2PProtocolException.class, failure.getCause());
        assertTrue(failure.getCause().getMessage().contains("self-connection"),
                failure.getCause().getMessage());
    }

    @Test
    @Timeout(20)
    void oldProtocolVersionIsRejected() throws Exception {
        VersionMessage old = new VersionMessage(70014, 0, 0, NetAddress.unspecified(),
                NetAddress.unspecified(), 3L, "old", 0, true, GENESIS)
                .withConsensusParameters(CONSENSUS_DIGEST, java.util.Map.of());
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<VersionMessage> serverSide = pool.submit(() -> {
                    try (Socket socket = server.accept()) {
                        socket.setSoTimeout(5_000);
                        return P2PHandshake.perform(new P2PCodec(MAGIC),
                                socket.getInputStream(), socket.getOutputStream(), old, GENESIS);
                    }
                });
                Future<VersionMessage> clientSide = pool.submit(() -> {
                    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(),
                            server.getLocalPort())) {
                        socket.setSoTimeout(5_000);
                        return P2PHandshake.perform(new P2PCodec(MAGIC),
                                socket.getInputStream(), socket.getOutputStream(),
                                version(4L, "client", 0), GENESIS);
                    }
                });

                ExecutionException failure = assertThrows(ExecutionException.class, clientSide::get);
                assertInstanceOf(P2PProtocolException.class, failure.getCause());
                assertTrue(failure.getCause().getMessage().contains("protocol version"),
                        failure.getCause().getMessage());
                // The old side either times out waiting for verack or sees the close.
                assertThrows(ExecutionException.class, serverSide::get);
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void zeroExpectedGenesisHashIsRejectedBeforeAnyExchange() {
        P2PCodec codec = new P2PCodec(MAGIC);
        assertThrows(P2PProtocolException.class, () -> P2PHandshake.perform(codec,
                new java.io.ByteArrayInputStream(new byte[0]),
                new java.io.ByteArrayOutputStream(), version(5L, "client", 0), new byte[32]),
                "a zero expected genesis hash must fail closed, never skip the check");
        assertThrows(P2PProtocolException.class, () -> P2PHandshake.perform(codec,
                new java.io.ByteArrayInputStream(new byte[0]),
                new java.io.ByteArrayOutputStream(), version(5L, "client", 0), null));
    }

    @Test
    @Timeout(20)
    void missingVerackFailsTheHandshake() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread rawServer = new Thread(() -> {
                try (Socket socket = server.accept()) {
                    P2PCodec codec = new P2PCodec(MAGIC);
                    codec.write(socket.getOutputStream(), P2PMessage.version(version(9L, "raw", 0)));
                    // Deliberately never send verack.
                } catch (IOException ignored) {
                    // expected when the client aborts
                }
            });
            rawServer.start();
            try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.getLocalPort())) {
                socket.setSoTimeout(5_000);
                assertThrows(IOException.class, () -> P2PHandshake.perform(new P2PCodec(MAGIC),
                        socket.getInputStream(), socket.getOutputStream(), version(8L, "client", 0), GENESIS));
            } finally {
                rawServer.join(5_000);
            }
        }
    }
}
