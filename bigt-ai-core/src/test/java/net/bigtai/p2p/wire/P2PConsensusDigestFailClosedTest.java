package net.bigtai.p2p.wire;

import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import net.bigtai.p2p.node.P2PNodeConfig;

/**
 * F-3 (2026-12-23 review): consensus-parameter identity must fail closed.
 * A zero local digest (legacy constructor/default or zero VersionMessage) is
 * not permission to skip the handshake comparison.
 */
class P2PConsensusDigestFailClosedTest {

    private static final byte[] MAGIC = ChainMagic.forChainId("prediction");
    private static final byte[] GENESIS = new byte[32];
    private static final byte[] DIGEST_A = new byte[32];
    private static final byte[] DIGEST_B = new byte[32];

    static {
        GENESIS[0] = 0x31;
        DIGEST_A[0] = 0x11;
        DIGEST_B[0] = 0x22;
    }

    @Test
    @Timeout(20)
    void zeroLocalDigestIsRejectedInsteadOfSkippingTheComparison() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<VersionMessage> serverSide = pool.submit(() -> {
                    try (Socket socket = server.accept()) {
                        socket.setSoTimeout(5_000);
                        return P2PHandshake.perform(new P2PCodec(MAGIC),
                                socket.getInputStream(), socket.getOutputStream(),
                                VersionMessage.defaults(0, 2L, "server", GENESIS), GENESIS);
                    }
                });
                Future<VersionMessage> clientSide = pool.submit(() -> {
                    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(),
                            server.getLocalPort())) {
                        socket.setSoTimeout(5_000);
                        return P2PHandshake.perform(new P2PCodec(MAGIC),
                                socket.getInputStream(), socket.getOutputStream(),
                                VersionMessage.defaults(0, 1L, "client", GENESIS), GENESIS);
                    }
                });

                ExecutionException failure = assertThrows(ExecutionException.class,
                        () -> clientSide.get());
                assertInstanceOf(P2PProtocolException.class, failure.getCause());
                assertTrue(failure.getCause().getMessage().toLowerCase().contains("consensus"),
                        failure.getCause().getMessage());
                assertThrows(ExecutionException.class, () -> serverSide.get());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(20)
    void zeroPeerDigestIsRejectedWhenLocalDigestIsPinned() throws Exception {
        VersionMessage local = VersionMessage.defaults(0, 2L, "server", GENESIS)
                .withConsensusParameters(DIGEST_A, Map.of());
        VersionMessage zeroPeer = VersionMessage.defaults(0, 1L, "client", GENESIS);
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<VersionMessage> serverSide = pool.submit(() -> {
                    try (Socket socket = server.accept()) {
                        socket.setSoTimeout(5_000);
                        return P2PHandshake.perform(new P2PCodec(MAGIC),
                                socket.getInputStream(), socket.getOutputStream(), local, GENESIS);
                    }
                });
                Future<VersionMessage> clientSide = pool.submit(() -> {
                    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(),
                            server.getLocalPort())) {
                        socket.setSoTimeout(5_000);
                        P2PCodec codec = new P2PCodec(MAGIC);
                        // A legacy peer that still has a zero digest: send its
                        // version directly, then drain ours. The pinned side must
                        // reject the zero digest before any verack.
                        codec.write(socket.getOutputStream(), P2PMessage.version(zeroPeer));
                        return codec.read(socket.getInputStream()) instanceof P2PMessage message
                                && P2PCommands.VERSION.equals(message.command())
                                ? VersionMessage.parse(message.payload())
                                : null;
                    }
                });

                ExecutionException failure = assertThrows(ExecutionException.class,
                        () -> serverSide.get());
                assertInstanceOf(P2PProtocolException.class, failure.getCause());
                assertTrue(failure.getCause().getMessage().contains("consensus parameter mismatch")
                                || failure.getCause().getMessage().toLowerCase().contains("consensus digest"),
                        failure.getCause().getMessage());
                assertTrue(clientSide.get() != null,
                        "the pinned server still sends its version before rejecting");
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    @Timeout(20)
    void mismatchedNonZeroDigestsAreRejectedBeforeVerack() throws Exception {
        VersionMessage local = VersionMessage.defaults(0, 2L, "server", GENESIS)
                .withConsensusParameters(DIGEST_A, Map.of());
        VersionMessage remote = VersionMessage.defaults(0, 1L, "client", GENESIS)
                .withConsensusParameters(DIGEST_B, Map.of());
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<VersionMessage> serverSide = pool.submit(() -> {
                    try (Socket socket = server.accept()) {
                        socket.setSoTimeout(5_000);
                        return P2PHandshake.perform(new P2PCodec(MAGIC),
                                socket.getInputStream(), socket.getOutputStream(), local, GENESIS);
                    }
                });
                Future<VersionMessage> clientSide = pool.submit(() -> {
                    try (Socket socket = new Socket(InetAddress.getLoopbackAddress(),
                            server.getLocalPort())) {
                        socket.setSoTimeout(5_000);
                        return P2PHandshake.perform(new P2PCodec(MAGIC),
                                socket.getInputStream(), socket.getOutputStream(), remote, GENESIS);
                    }
                });

                ExecutionException failure = assertThrows(ExecutionException.class,
                        () -> clientSide.get());
                assertInstanceOf(P2PProtocolException.class, failure.getCause());
                assertTrue(failure.getCause().getMessage().contains("consensus parameter mismatch"),
                        failure.getCause().getMessage());
                assertThrows(ExecutionException.class, () -> serverSide.get());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void legacyZeroDigestNodeConfigIsRejected() {
        assertThrows(IllegalArgumentException.class,
                () -> new P2PNodeConfig(0, MAGIC, List.of(), "legacy", 0, 8,
                        1 << 20, 1_000L, 1_000L, GENESIS),
                "a legacy config must not silently construct a zero consensus digest");
        assertThrows(IllegalArgumentException.class,
                () -> P2PNodeConfig.defaults(0, MAGIC, List.of()),
                "the zero-digest defaults helper must fail closed");
    }
}
