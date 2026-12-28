package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import net.bigtai.p2p.node.SnapshotTransport;
import net.bigtai.p2p.wire.NetAddress;
import net.bigtai.p2p.wire.P2PCommands;
import net.bigtai.p2p.wire.P2PMessage;
import net.bigtai.state.SnapshotWireCodec;
import net.bigtai.state.SnapshotWireCodec.Command;
import net.bigtai.state.SnapshotWireCodec.Frame;

/** P2PNode-backed snapshot sync transport correlation/timeout/rotation tests. */
class SnapshotP2PSyncTransportTest {

    private static final NetAddress PEER_A = NetAddress.fromHost("127.0.0.1", 42001);
    private static final NetAddress PEER_B = NetAddress.fromHost("127.0.0.1", 42002);
    private static final NetAddress PEER_C = NetAddress.fromHost("127.0.0.1", 42003);
    private static final NetAddress PEER_UNKNOWN = NetAddress.fromHost("127.0.0.1", 42099);

    private static byte[] filled(int value, int length) {
        byte[] out = new byte[length];
        Arrays.fill(out, (byte) value);
        return out;
    }

    private static String key(NetAddress peer) {
        return peer.hostString() + ":" + peer.port();
    }

    private static Frame requestFrame(long requestId) {
        return new Frame(Command.SNAPREQ, SnapshotWireCodec.FRAME_REQUEST, requestId,
                new byte[32], filled(0x10, 8));
    }

    private static byte[] responseFrame(Frame request, Command responseCommand, byte[] payload) {
        return new Frame(responseCommand, SnapshotWireCodec.FRAME_RESPONSE,
                request.requestId(), filled(0x20, 32), payload).encode();
    }

    private static byte[] rejectFrame(Frame request, int code, String detail) {
        return new Frame(Command.SNAPREJ, SnapshotWireCodec.FRAME_REJECT,
                request.requestId(), filled(0x20, 32),
                new SnapshotWireCodec.SnapRej(code, detail).encode()).encode();
    }

    @FunctionalInterface
    private interface Behavior {
        boolean send(NetAddress peer, String command, byte[] payload, SnapshotP2PSyncTransport transport);
    }

    private static final class FakeSender implements SnapshotP2PSyncTransport.Sender {
        final List<String> sentPeers = new ArrayList<>();
        final Map<String, Behavior> behaviorByPeer = new HashMap<>();
        SnapshotP2PSyncTransport transport;

        @Override
        public boolean sendSnapshotMessage(NetAddress peer, String command, byte[] payload) {
            sentPeers.add(key(peer));
            Behavior behavior = behaviorByPeer.get(key(peer));
            if (behavior == null) {
                return true;
            }
            return behavior.send(peer, command, payload, transport);
        }
    }

    private static FakeSender sender() {
        return new FakeSender();
    }

    @Test
    void correlatedResponseIsDeliveredByRequestId() throws Exception {
        FakeSender sender = sender();
        SnapshotP2PSyncTransport transport = new SnapshotP2PSyncTransport(sender,
                () -> List.of(PEER_A), null, 200, 1);
        sender.transport = transport;
        final byte[][] delivered = new byte[1][];
        sender.behaviorByPeer.put(key(PEER_A), (peer, command, payload, t) -> {
            Frame request = Frame.decode(payload);
            delivered[0] = responseFrame(request, Command.SNAPOFF, new byte[] { 1, 2, 3 });
            t.handleSnapshot(new SnapshotTransport.Request("snapoff", peer,
                    request.requestId(), delivered[0]));
            return true;
        });

        SnapshotSyncService.TransportReply reply =
                transport.send(Command.SNAPREQ, requestFrame(42L).encode());

        assertEquals(Command.SNAPOFF, reply.command());
        assertArrayEquals(delivered[0], reply.frameBytes());
        assertEquals(List.of(key(PEER_A)), sender.sentPeers);
        assertEquals(0, transport.pendingRequests());
    }

    @Test
    @Timeout(5)
    void timeoutRetriesAndRotatesPeersUpToTheAttemptBound() throws Exception {
        FakeSender sender = sender();
        SnapshotP2PSyncTransport transport = new SnapshotP2PSyncTransport(sender,
                () -> List.of(PEER_A, PEER_B, PEER_C), null, 25, 3);
        sender.transport = transport;
        sender.behaviorByPeer.put(key(PEER_A), (peer, command, payload, t) -> true);
        sender.behaviorByPeer.put(key(PEER_B), (peer, command, payload, t) -> true);
        sender.behaviorByPeer.put(key(PEER_C), (peer, command, payload, t) -> {
            Frame request = Frame.decode(payload);
            byte[] response = responseFrame(request, Command.SNAPOFF, new byte[] { 9 });
            t.handleSnapshot(new SnapshotTransport.Request("snapoff", peer,
                    request.requestId(), response));
            return true;
        });

        SnapshotSyncService.TransportReply reply =
                transport.send(Command.SNAPREQ, requestFrame(100L).encode());

        assertEquals(Command.SNAPOFF, reply.command());
        assertEquals(List.of(key(PEER_A), key(PEER_B), key(PEER_C)), sender.sentPeers);

        // The next call starts at the next rotated peer (B) and succeeds there.
        sender.sentPeers.clear();
        sender.behaviorByPeer.put(key(PEER_B), (peer, command, payload, t) -> {
            Frame request = Frame.decode(payload);
            byte[] response = responseFrame(request, Command.SNAPOFF, new byte[] { 7 });
            t.handleSnapshot(new SnapshotTransport.Request("snapoff", peer,
                    request.requestId(), response));
            return true;
        });
        SnapshotSyncService.TransportReply second =
                transport.send(Command.SNAPREQ, requestFrame(101L).encode());
        assertEquals(Command.SNAPOFF, second.command());
        assertEquals(List.of(key(PEER_B)), sender.sentPeers);
    }

    @Test
    @Timeout(5)
    void allAttemptsTimingOutIsADeterministicTimeoutException() {
        FakeSender sender = sender();
        SnapshotP2PSyncTransport transport = new SnapshotP2PSyncTransport(sender,
                () -> List.of(PEER_A, PEER_B), null, 10, 2);
        sender.transport = transport;

        SnapshotP2PSyncTransport.SnapshotTimeoutException ex = assertThrows(
                SnapshotP2PSyncTransport.SnapshotTimeoutException.class,
                () -> transport.send(Command.SNAPREQ, requestFrame(200L).encode()));

        assertTrue(ex.getMessage().contains("snapreq"), ex.getMessage());
        assertTrue(ex.getMessage().contains("timed out"), ex.getMessage());
        assertTrue(ex.getMessage().contains("after 2 attempt(s)"), ex.getMessage());
        assertEquals(List.of(key(PEER_A), key(PEER_B)), sender.sentPeers);
        assertEquals(0, transport.pendingRequests());
    }

    @Test
    void noPeersDisconnectedPeerAndSendFailureAreDeterministicRefusals() {
        FakeSender noPeersSender = sender();
        SnapshotP2PSyncTransport noPeers = new SnapshotP2PSyncTransport(noPeersSender,
                List::of, null, 10, 2);
        SnapshotP2PSyncTransport.SnapshotTransportException empty = assertThrows(
                SnapshotP2PSyncTransport.SnapshotTransportException.class,
                () -> noPeers.send(Command.SNAPREQ, requestFrame(300L).encode()));
        assertTrue(empty.getMessage().contains("no connected peer"), empty.getMessage());
        assertEquals(0, noPeers.pendingRequests());

        FakeSender disconnected = sender();
        disconnected.behaviorByPeer.put(key(PEER_A), (peer, command, payload, t) -> false);
        SnapshotP2PSyncTransport disc = new SnapshotP2PSyncTransport(disconnected,
                () -> List.of(PEER_A), null, 10, 1);
        SnapshotP2PSyncTransport.SnapshotTransportException notConnected = assertThrows(
                SnapshotP2PSyncTransport.SnapshotTransportException.class,
                () -> disc.send(Command.SNAPREQ, requestFrame(301L).encode()));
        assertTrue(notConnected.getMessage().contains("not connected"),
                notConnected.getMessage());

        FakeSender throwsSender = sender();
        throwsSender.behaviorByPeer.put(key(PEER_A), (peer, command, payload, t) -> {
            throw new IllegalStateException("socket closed");
        });
        SnapshotP2PSyncTransport throwing = new SnapshotP2PSyncTransport(throwsSender,
                () -> List.of(PEER_A), null, 10, 1);
        SnapshotP2PSyncTransport.SnapshotTransportException failed = assertThrows(
                SnapshotP2PSyncTransport.SnapshotTransportException.class,
                () -> throwing.send(Command.SNAPREQ, requestFrame(302L).encode()));
        assertTrue(failed.getMessage().contains("socket closed"), failed.getMessage());

        SnapshotP2PSyncTransport missingHeader = new SnapshotP2PSyncTransport(sender(),
                () -> List.of(PEER_A), null, 10, 1);
        SnapshotP2PSyncTransport.SnapshotTransportException noId = assertThrows(
                SnapshotP2PSyncTransport.SnapshotTransportException.class,
                () -> missingHeader.send(Command.SNAPREQ, new byte[0]));
        assertTrue(noId.getMessage().contains("requestId"), noId.getMessage());
    }

    @Test
    void snapRejectReplyIsReturnedAsARefusalOutcome() throws Exception {
        FakeSender sender = sender();
        SnapshotP2PSyncTransport transport = new SnapshotP2PSyncTransport(sender,
                () -> List.of(PEER_A), null, 200, 1);
        sender.transport = transport;
        sender.behaviorByPeer.put(key(PEER_A), (peer, command, payload, t) -> {
            Frame request = Frame.decode(payload);
            byte[] reject = rejectFrame(request, SnapshotWireCodec.CODE_UNAVAILABLE,
                    "serving unavailable");
            t.handleSnapshot(new SnapshotTransport.Request("snaprej", peer,
                    request.requestId(), reject));
            return true;
        });

        SnapshotSyncService.TransportReply reply =
                transport.send(Command.SNAPREQ, requestFrame(400L).encode());

        assertEquals(Command.SNAPREJ, reply.command());
        Frame frame = Frame.decode(reply.frameBytes());
        SnapshotWireCodec.SnapRej rej = SnapshotWireCodec.SnapRej.decode(frame.payload());
        assertEquals(SnapshotWireCodec.CODE_UNAVAILABLE, rej.code());
        assertEquals(0, transport.pendingRequests());
    }

    @Test
    @Timeout(5)
    void mismatchedCorrelationWrongCommandAndUntriedPeerAreIgnored() {
        FakeSender sender = sender();
        SnapshotP2PSyncTransport transport = new SnapshotP2PSyncTransport(sender,
                () -> List.of(PEER_A), null, 15, 1);
        sender.transport = transport;
        sender.behaviorByPeer.put(key(PEER_A), (peer, command, payload, t) -> {
            Frame request = Frame.decode(payload);
            // Wrong requestId.
            byte[] wrongId = new Frame(Command.SNAPOFF, SnapshotWireCodec.FRAME_RESPONSE,
                    request.requestId() + 1, filled(0x20, 32), new byte[] { 1 }).encode();
            t.handleSnapshot(new SnapshotTransport.Request("snapoff", peer,
                    request.requestId() + 1, wrongId));
            // Right requestId but the wrong response command.
            byte[] wrongCommand = responseFrame(request, Command.SNAPQC, new byte[] { 2 });
            t.handleSnapshot(new SnapshotTransport.Request("snapqc", peer,
                    request.requestId(), wrongCommand));
            // Right requestId but from a peer never tried for this request.
            byte[] wrongPeer = responseFrame(request, Command.SNAPOFF, new byte[] { 3 });
            t.handleSnapshot(new SnapshotTransport.Request("snapoff", PEER_UNKNOWN,
                    request.requestId(), wrongPeer));
            return true;
        });

        assertThrows(SnapshotP2PSyncTransport.SnapshotTimeoutException.class,
                () -> transport.send(Command.SNAPREQ, requestFrame(500L).encode()));
        assertEquals(0, transport.pendingRequests());
    }

    @Test
    void inboundRequestsAreDelegatedToTheServingHandlerOrRejectedUnavailable() {
        Frame request = requestFrame(600L);
        SnapshotTransport delegate = new SnapshotTransport() {
            @Override
            public P2PMessage handleSnapshot(Request req) {
                return new P2PMessage(P2PCommands.SNAPREQ, new byte[] { 1 });
            }

            @Override
            public boolean servingSnapshot() {
                return true;
            }
        };
        SnapshotP2PSyncTransport withDelegate = new SnapshotP2PSyncTransport(
                (peer, command, payload) -> true, () -> List.of(PEER_A), delegate, 50, 1);
        assertTrue(withDelegate.servingSnapshot());
        P2PMessage delegated = withDelegate.handleSnapshot(new SnapshotTransport.Request(
                "snapreq", PEER_A, 600L, request.encode()));
        assertEquals(P2PCommands.SNAPREQ, delegated.command());

        SnapshotP2PSyncTransport withoutDelegate = new SnapshotP2PSyncTransport(
                (peer, command, payload) -> true, () -> List.of(PEER_A), null, 50, 1);
        assertTrue(!withoutDelegate.servingSnapshot());
        P2PMessage rejected = withoutDelegate.handleSnapshot(new SnapshotTransport.Request(
                "snapreq", PEER_A, 600L, request.encode()));
        assertEquals(P2PCommands.SNAPREJ, rejected.command());
        Frame rejFrame = Frame.decode(rejected.payload());
        SnapshotWireCodec.SnapRej rej = SnapshotWireCodec.SnapRej.decode(rejFrame.payload());
        assertEquals(SnapshotWireCodec.CODE_UNAVAILABLE, rej.code());
        assertArrayEquals(new byte[32], rejFrame.snapshotId());
    }
}
