package net.bigtai.p2p.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import net.bigtai.p2p.wire.AddrMessage;
import net.bigtai.p2p.wire.ChainMagic;
import net.bigtai.p2p.wire.HeadersMessage;
import net.bigtai.p2p.wire.NetAddress;
import net.bigtai.p2p.wire.P2PCodec;
import net.bigtai.p2p.wire.P2PCommands;
import net.bigtai.p2p.wire.P2PHandshake;
import net.bigtai.p2p.wire.P2PMessage;
import net.bigtai.p2p.wire.P2PServices;
import net.bigtai.p2p.wire.VersionMessage;
import net.bigtai.state.SnapshotWireCodec;
import net.bigtai.state.SnapshotWireCodec.Command;

class P2PNodeSnapshotTransportTest {

    private static final byte[] MAGIC = ChainMagic.forChainId("prediction");
    private static final byte[] GENESIS = new byte[32];
    private static final byte[] CONSENSUS_DIGEST = new byte[32];

    static {
        GENESIS[0] = 0x31;
        CONSENSUS_DIGEST[0] = 0x42;
    }

    private static final class NoopListener implements P2PListener {
        @Override
        public byte[] blockByHash(byte[] hash) {
            return null;
        }

        @Override
        public List<AddrMessage.AddrEntry> addresses() {
            return List.of();
        }

        @Override
        public List<HeadersMessage.HeaderEntry> beaconHeadersAfter(byte[] locator,
                byte[] stop, int max) {
            return List.of();
        }
    }

    private static final class RecordingTransport implements SnapshotTransport {
        final List<Request> requests = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger calls = new AtomicInteger();
        volatile boolean serving;

        @Override
        public P2PMessage handleSnapshot(Request request) {
            calls.incrementAndGet();
            requests.add(request);
            return null;
        }

        @Override
        public boolean servingSnapshot() {
            return serving;
        }
    }

    private static final class SnapReqResponder implements SnapshotTransport {
        final List<Request> requests = Collections.synchronizedList(new ArrayList<>());

        @Override
        public P2PMessage handleSnapshot(Request request) {
            requests.add(request);
            if (!P2PCommands.SNAPREQ.equals(request.command())) {
                return null;
            }
            SnapshotWireCodec.Frame decoded = SnapshotWireCodec.Frame.decode(request.payload());
            byte[] snapshotBodyHash = filled(0x10, 32);
            SnapshotWireCodec.SnapOff offer = new SnapshotWireCodec.SnapOff(
                    snapshotBodyHash, filled(0x11, 32), filled(0x12, 32), 10L, 20L, 2L,
                    1, 2, 128, 1, 3L, 1L,
                    SnapshotWireCodec.SnapOff.FLAG_QC_AVAILABLE
                            | SnapshotWireCodec.SnapOff.FLAG_MANIFEST_INDEXED);
            SnapshotWireCodec.Frame response = new SnapshotWireCodec.Frame(Command.SNAPOFF,
                    SnapshotWireCodec.FRAME_RESPONSE, decoded.requestId(),
                    filled(0x20, 32), offer.encode());
            return new P2PMessage(P2PCommands.SNAPOFF, response.encode());
        }

        @Override
        public boolean servingSnapshot() {
            return true;
        }
    }

    private static byte[] filled(int value, int length) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private static P2PNodeConfig config(long pingMs) {
        return new P2PNodeConfig(0, MAGIC, List.of(), "bigtangle:test", 0, 8,
                1 << 20, pingMs, 60_000, GENESIS, CONSENSUS_DIGEST, Map.of());
    }

    private static void await(BooleanSupplier condition, long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted", e);
            }
        }
        fail("condition not met within " + timeoutMs + " ms");
    }

    @Test
    @Timeout(30)
    void snapshotRequestResponseRoundTripsOverP2P() throws Exception {
        SnapReqResponder responder = new SnapReqResponder();
        RecordingTransport client = new RecordingTransport();
        P2PNode server = new P2PNode(config(60_000), new NoopListener(), responder);
        P2PNode requester = new P2PNode(config(60_000), new NoopListener(), client);
        server.start();
        requester.start();
        try {
            requester.connect(server.localAddress());
            await(() -> server.peerCount() == 1 && requester.peerCount() == 1, 5_000);

            SnapshotWireCodec.SnapReq snapReq = new SnapshotWireCodec.SnapReq(
                    "chain-a", 3L, filled(0x01, 32), filled(0x02, 32), 10L, 2L, 1, 2, 0);
            SnapshotWireCodec.Frame request = new SnapshotWireCodec.Frame(Command.SNAPREQ,
                    SnapshotWireCodec.FRAME_REQUEST, 42L, new byte[32], snapReq.encode());
            byte[] requestBytes = request.encode();

            assertTrue(requester.sendSnapshotMessage(server.localAddress(),
                    P2PCommands.SNAPREQ, requestBytes));
            await(() -> client.calls.get() == 1, 5_000);
            await(() -> responder.requests.size() == 1, 5_000);

            SnapshotTransport.Request received = responder.requests.get(0);
            assertEquals(P2PCommands.SNAPREQ, received.command());
            assertEquals(42L, received.requestId());
            assertArrayEquals(requestBytes, received.payload());
            assertTrue(received.peer() != null);

            SnapshotTransport.Request reply = client.requests.get(0);
            assertEquals(P2PCommands.SNAPOFF, reply.command());
            SnapshotWireCodec.Frame response = SnapshotWireCodec.Frame.decode(reply.payload());
            assertEquals(Command.SNAPOFF, Command.fromWireName(reply.command()));
            assertEquals(SnapshotWireCodec.FRAME_RESPONSE, response.frameKind());
            assertEquals(42L, response.requestId());
            assertArrayEquals(filled(0x20, 32), response.snapshotId());
            SnapshotWireCodec.SnapOff offer = SnapshotWireCodec.SnapOff.decode(response.payload());
            assertEquals(128, offer.bodyLen());
            assertEquals(1, offer.moduleCount());
            assertEquals(SnapshotWireCodec.SnapOff.FLAG_QC_AVAILABLE
                    | SnapshotWireCodec.SnapOff.FLAG_MANIFEST_INDEXED, offer.flags());
        } finally {
            server.stop();
            requester.stop();
        }
    }

    @Test
    @Timeout(30)
    void unknownCommandIsIgnoredAndSnapshotWithoutHandlerRejectsUnavailable() throws Exception {
        P2PNode server = new P2PNode(config(60_000), new NoopListener());
        server.start();
        try (Socket socket = new Socket(InetAddress.getLoopbackAddress(), server.port())) {
            socket.setSoTimeout(5_000);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            P2PCodec codec = new P2PCodec(MAGIC, 1 << 20);
            long nonce = ThreadLocalRandom.current().nextLong();
            if (nonce == 0) {
                nonce = 7L;
            }
            VersionMessage ours = VersionMessage.defaults(0, nonce, "raw-test", GENESIS)
                    .withConsensusParameters(CONSENSUS_DIGEST, Map.of());
            P2PHandshake.perform(codec, in, out, ours, GENESIS);

            codec.write(out, new P2PMessage("unknowncmd", new byte[] {1, 2, 3}));
            codec.write(out, P2PMessage.ping(99L));
            boolean pong = false;
            for (int i = 0; i < 32 && !pong; i++) {
                P2PMessage message = codec.read(in);
                if (P2PCommands.PONG.equals(message.command())) {
                    pong = true;
                }
            }
            assertTrue(pong, "connection must stay healthy after an unknown command");
            assertTrue(server.isRunning());

            SnapshotWireCodec.SnapReq snapReq = new SnapshotWireCodec.SnapReq(
                    "chain-a", 3L, filled(0x01, 32), filled(0x02, 32), 10L, 2L, 1, 2, 0);
            SnapshotWireCodec.Frame request = new SnapshotWireCodec.Frame(Command.SNAPREQ,
                    SnapshotWireCodec.FRAME_REQUEST, 77L, new byte[32], snapReq.encode());
            codec.write(out, new P2PMessage(P2PCommands.SNAPREQ, request.encode()));

            SnapshotWireCodec.SnapRej reject = null;
            for (int i = 0; i < 32 && reject == null; i++) {
                P2PMessage message = codec.read(in);
                if (P2PCommands.SNAPREJ.equals(message.command())) {
                    SnapshotWireCodec.Frame frame =
                            SnapshotWireCodec.Frame.decode(message.payload());
                    assertEquals(SnapshotWireCodec.FRAME_REJECT, frame.frameKind());
                    assertEquals(77L, frame.requestId());
                    reject = SnapshotWireCodec.SnapRej.decode(frame.payload());
                }
            }
            assertTrue(reject != null, "a snapshot request to a non-serving node must be rejected");
            assertEquals(SnapshotWireCodec.CODE_UNAVAILABLE, reject.code());
        } finally {
            server.stop();
        }
    }

    @Test
    @Timeout(30)
    void nodeSnapshotServiceBitIsAdvertisedOnlyWhileServing() throws Exception {
        RecordingTransport transport = new RecordingTransport();
        P2PNode server = new P2PNode(config(60_000), new NoopListener(),
                P2PHashCodec.sha256d(),
                // Even a caller-supplied NODE_SNAPSHOT bit is not trusted at construction.
                P2PServices.NODE_NETWORK | P2PServices.NODE_SNAPSHOT, 0, transport);
        P2PNode peer = new P2PNode(config(60_000), new NoopListener());
        assertFalse(P2PServices.isSnapshotServer(server.services()));
        server.start();
        peer.start();
        try {
            peer.connect(server.localAddress());
            await(() -> server.peerCount() == 1 && peer.peerCount() == 1, 5_000);
            assertTrue(peer.peerStatuses().stream()
                    .noneMatch(status -> P2PServices.isSnapshotServer(status.services())));

            // Not indexed yet: requesting serving must keep the bit clear.
            server.setSnapshotServing(true);
            assertFalse(server.isSnapshotServing());
            assertFalse(P2PServices.isSnapshotServer(server.services()));

            transport.serving = true;
            server.setSnapshotServing(true);
            assertTrue(server.isSnapshotServing());
            assertTrue(P2PServices.isSnapshotServer(server.services()));
            await(() -> peer.peerStatuses().stream()
                    .anyMatch(status -> P2PServices.isSnapshotServer(status.services())), 5_000);

            transport.serving = false;
            server.setSnapshotServing(false);
            assertFalse(server.isSnapshotServing());
            assertFalse(P2PServices.isSnapshotServer(server.services()));
            await(() -> !peer.peerStatuses().isEmpty() && peer.peerStatuses().stream()
                    .noneMatch(status -> P2PServices.isSnapshotServer(status.services())), 5_000);
        } finally {
            server.stop();
            peer.stop();
        }
    }
}
