package net.bigtai.server.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import net.bigtai.p2p.node.P2PNode;
import net.bigtai.p2p.node.SnapshotTransport;
import net.bigtai.p2p.wire.NetAddress;
import net.bigtai.p2p.wire.P2PCommands;
import net.bigtai.p2p.wire.P2PMessage;
import net.bigtai.state.SnapshotWireCodec;
import net.bigtai.state.SnapshotWireCodec.Command;

/**
 * P2PNode-backed {@link SnapshotSyncService.Transport} adapter for the A.11/R26
 * snapshot sync client (Phase 3c).
 *
 * <p>Each outgoing request frame is sent to one connected peer through the
 * P2P node's snapshot command path, correlated by the common-header
 * {@code requestId}, and awaited with a per-request timeout. On a timeout or a
 * send failure the adapter rotates to the next supplied peer, bounded by
 * {@code maxAttempts}. A correlated {@code snaprej} reply is returned as a
 * normal {@link SnapshotSyncService.TransportReply} so the sync service turns
 * it into a deterministic protocol refusal. Every failure throws a
 * deterministic exception message; the adapter never writes local state.</p>
 *
 * <p>The adapter also implements {@link SnapshotTransport} so it can be
 * installed on a {@code P2PNode}: response/reject frames are routed to the
 * pending request, while inbound request frames are delegated to the optional
 * serving handler. Only interfaces are referenced, so tests can drive fake
 * peers and frame delivery without a live node.</p>
 */
public final class SnapshotP2PSyncTransport
        implements SnapshotSyncService.Transport, SnapshotTransport {

    /** Minimal P2P send seam (satisfied by {@link P2PNode}). */
    @FunctionalInterface
    public interface Sender {
        boolean sendSnapshotMessage(NetAddress peer, String command, byte[] payload);
    }

    /** Deterministic refusal/timeout outcome of a snapshot transport send. */
    public static class SnapshotTransportException extends Exception {
        private static final long serialVersionUID = 1L;

        public SnapshotTransportException(String message) {
            super(message);
        }
    }

    /** Deterministic outcome when every bounded attempt timed out. */
    public static final class SnapshotTimeoutException extends SnapshotTransportException {
        private static final long serialVersionUID = 1L;

        public SnapshotTimeoutException(String message) {
            super(message);
        }
    }

    public static final long DEFAULT_REQUEST_TIMEOUT_MS = 10_000L;
    public static final int DEFAULT_MAX_ATTEMPTS = 3;

    private record Response(Command command, byte[] frameBytes) {
        Response {
            frameBytes = frameBytes == null ? null : frameBytes.clone();
        }

        @Override
        public byte[] frameBytes() {
            return frameBytes == null ? null : frameBytes.clone();
        }
    }

    private static final class Pending {
        final Command expectedResponseCommand;
        final Set<String> peersTried = ConcurrentHashMap.newKeySet();
        final LinkedBlockingQueue<Response> responses = new LinkedBlockingQueue<>();

        private Pending(Command expectedResponseCommand) {
            this.expectedResponseCommand = expectedResponseCommand;
        }
    }

    private final Sender sender;
    private final Supplier<List<NetAddress>> peers;
    private final SnapshotTransport inboundDelegate;
    private final long requestTimeoutMs;
    private final int maxAttempts;
    private final ConcurrentHashMap<Long, Pending> pending = new ConcurrentHashMap<>();
    private final AtomicInteger rotation = new AtomicInteger();

    /** P2PNode-backed adapter with an optional inbound serving delegate. */
    public SnapshotP2PSyncTransport(P2PNode node, Supplier<List<NetAddress>> peers,
            SnapshotTransport inboundDelegate) {
        this(node == null ? null : node::sendSnapshotMessage, peers, inboundDelegate,
                DEFAULT_REQUEST_TIMEOUT_MS, DEFAULT_MAX_ATTEMPTS);
    }

    public SnapshotP2PSyncTransport(Sender sender, Supplier<List<NetAddress>> peers) {
        this(sender, peers, null, DEFAULT_REQUEST_TIMEOUT_MS, DEFAULT_MAX_ATTEMPTS);
    }

    public SnapshotP2PSyncTransport(Sender sender, Supplier<List<NetAddress>> peers,
            SnapshotTransport inboundDelegate) {
        this(sender, peers, inboundDelegate, DEFAULT_REQUEST_TIMEOUT_MS, DEFAULT_MAX_ATTEMPTS);
    }

    public SnapshotP2PSyncTransport(Sender sender, Supplier<List<NetAddress>> peers,
            SnapshotTransport inboundDelegate, long requestTimeoutMs, int maxAttempts) {
        if (sender == null) {
            throw new IllegalArgumentException("snapshot P2P sender is required");
        }
        if (peers == null) {
            throw new IllegalArgumentException("snapshot peer supplier is required");
        }
        if (requestTimeoutMs <= 0) {
            throw new IllegalArgumentException("requestTimeoutMs must be positive");
        }
        if (maxAttempts <= 0) {
            throw new IllegalArgumentException("maxAttempts must be positive");
        }
        this.sender = sender;
        this.peers = peers;
        this.inboundDelegate = inboundDelegate;
        this.requestTimeoutMs = requestTimeoutMs;
        this.maxAttempts = maxAttempts;
    }

    /** Number of snapshot requests currently awaiting a correlated response. */
    public int pendingRequests() {
        return pending.size();
    }

    /**
     * Sends one framed snapshot request to a connected peer and returns the
     * correlated response frame. Peers rotate round-robin per call; each
     * attempt waits up to {@code requestTimeoutMs} and the number of attempts
     * is bounded by {@code maxAttempts}.
     */
    @Override
    public SnapshotSyncService.TransportReply send(Command requestCommand,
            byte[] encodedRequestFrame) throws Exception {
        if (requestCommand == null) {
            throw new SnapshotTransportException("snapshot request command is required");
        }
        if (encodedRequestFrame == null) {
            throw new SnapshotTransportException("snapshot request frame is required");
        }
        long requestId = SnapshotTransport.peekRequestId(encodedRequestFrame);
        if (requestId <= 0) {
            throw new SnapshotTransportException("snapshot request "
                    + requestCommand.wireName + " has no requestId correlation header");
        }
        Pending waiting = new Pending(expectedResponseCommand(requestCommand));
        if (pending.putIfAbsent(requestId, waiting) != null) {
            throw new SnapshotTransportException("snapshot requestId " + requestId
                    + " is already in flight");
        }
        try {
            List<NetAddress> candidates = peerList();
            if (candidates.isEmpty()) {
                throw new SnapshotTransportException("no connected peer for snapshot request "
                        + requestCommand.wireName);
            }
            int start = Math.floorMod(rotation.getAndIncrement(), candidates.size());
            boolean timedOut = true;
            String lastFailure = "no response";
            for (int attempt = 0; attempt < maxAttempts; attempt++) {
                NetAddress peer = candidates.get((start + attempt) % candidates.size());
                String label = peerKey(peer);
                waiting.peersTried.add(label);
                boolean sent;
                try {
                    sent = sender.sendSnapshotMessage(peer, requestCommand.wireName,
                            encodedRequestFrame);
                } catch (RuntimeException e) {
                    timedOut = false;
                    lastFailure = "send to " + label + " failed: " + e.getMessage();
                    continue;
                }
                if (!sent) {
                    timedOut = false;
                    lastFailure = "peer " + label + " is not connected";
                    continue;
                }
                Response response = waiting.responses.poll(requestTimeoutMs,
                        TimeUnit.MILLISECONDS);
                if (response != null) {
                    return new SnapshotSyncService.TransportReply(response.command(),
                            response.frameBytes());
                }
                timedOut = true;
                lastFailure = "timed out after " + requestTimeoutMs + " ms waiting for "
                        + requestCommand.wireName + " from " + label;
            }
            String detail = "snapshot request " + requestCommand.wireName + " refused: "
                    + lastFailure + " after " + maxAttempts + " attempt(s)";
            if (timedOut) {
                throw new SnapshotTimeoutException(detail);
            }
            throw new SnapshotTransportException(detail);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SnapshotTransportException("snapshot request "
                    + requestCommand.wireName + " interrupted");
        } finally {
            pending.remove(requestId, waiting);
        }
    }

    private List<NetAddress> peerList() {
        List<NetAddress> supplied = peers.get();
        if (supplied == null || supplied.isEmpty()) {
            return List.of();
        }
        List<NetAddress> out = new ArrayList<>(supplied.size());
        for (NetAddress address : supplied) {
            if (address != null) {
                out.add(address);
            }
        }
        return out;
    }

    @Override
    public P2PMessage handleSnapshot(Request request) {
        if (request == null) {
            return null;
        }
        byte[] payload = request.payload();
        int frameKind = SnapshotTransport.peekFrameKind(payload);
        if (frameKind == SnapshotWireCodec.FRAME_REQUEST) {
            return handleInboundRequest(request);
        }
        if (frameKind == SnapshotWireCodec.FRAME_RESPONSE
                || frameKind == SnapshotWireCodec.FRAME_REJECT) {
            deliverResponse(request, payload);
        }
        return null;
    }

    @Override
    public boolean servingSnapshot() {
        SnapshotTransport delegate = inboundDelegate;
        return delegate != null && delegate.servingSnapshot();
    }

    private P2PMessage handleInboundRequest(Request request) {
        SnapshotTransport delegate = inboundDelegate;
        if (delegate != null) {
            return delegate.handleSnapshot(request);
        }
        byte[] payload = request.payload();
        long requestId = SnapshotTransport.peekRequestId(payload);
        if (requestId == 0) {
            requestId = 1L;
        }
        byte[] snapshotId = SnapshotTransport.peekSnapshotId(payload);
        SnapshotWireCodec.Frame reject = SnapshotServingSource.rejectFrame(requestId,
                snapshotId, SnapshotWireCodec.CODE_UNAVAILABLE, "snapshot serving unavailable");
        try {
            return new P2PMessage(P2PCommands.SNAPREJ, reject.encode());
        } catch (SnapshotWireCodec.SnapshotWireException e) {
            return null;
        }
    }

    private void deliverResponse(Request request, byte[] payload) {
        long requestId = SnapshotTransport.peekRequestId(payload);
        if (requestId <= 0) {
            return;
        }
        Pending waiting = pending.get(requestId);
        if (waiting == null) {
            return;
        }
        Command command = Command.fromWireName(request.command());
        if (command == null) {
            return;
        }
        if (command != Command.SNAPREJ && command != waiting.expectedResponseCommand) {
            return;
        }
        NetAddress peer = request.peer();
        if (peer != null && !waiting.peersTried.isEmpty()
                && !waiting.peersTried.contains(peerKey(peer))) {
            return;
        }
        waiting.responses.offer(new Response(command, payload));
    }

    private static String peerKey(NetAddress peer) {
        if (peer == null) {
            return "unknown";
        }
        return peer.hostString() + ":" + peer.port();
    }

    /** The response command that correlates with one request command. */
    private static Command expectedResponseCommand(Command requestCommand) {
        if (requestCommand == Command.SNAPREQ) {
            return Command.SNAPOFF;
        }
        return requestCommand;
    }
}
