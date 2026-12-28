package net.bigtai.server.service;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import net.bigtai.p2p.node.SnapshotTransport;
import net.bigtai.p2p.wire.NetAddress;
import net.bigtai.p2p.wire.P2PCommands;
import net.bigtai.p2p.wire.P2PMessage;
import net.bigtai.state.SnapshotWireCodec;
import net.bigtai.state.SnapshotWireCodec.Command;
import net.bigtai.state.SnapshotWireCodec.Frame;

/**
 * Server-side A.11/R26 snapshot P2P request dispatch for
 * {@link SnapshotServingSource} and {@link SnapshotVoteCollector}.
 *
 * <p>Every inbound frame is checked for its common-header version, frameKind,
 * requestId, snapshotId and per-command cap before it reaches the source or
 * vote collector. Rejections are returned as {@code snaprej} with the exact
 * A.11 code (1 version, 2 snapshotId, 3 over-cap, 4 malformed, 5 unavailable,
 * 6 rate-limited, 9 vote conflict, 10 unsupported frameKind). Errors never
 * call a write path; a rejected vote is refused before the collector records
 * anything.</p>
 */
public final class SnapshotP2PHandler implements SnapshotTransport {

    public static final int DEFAULT_RATE_LIMIT_PER_SECOND = 60;
    private static final int MAX_TRACKED_PEERS = 4096;
    private static final long RATE_WINDOW_MS = 1000L;

    private final int maxRequestsPerSecondPerPeer;
    private final LongSupplier clockMillis;
    private final Map<String, RateWindow> rateWindows = new ConcurrentHashMap<>();
    private volatile SnapshotServingSource source;
    private volatile SnapshotVoteCollector voteCollector;
    private volatile SnapshotLiveReadiness readiness;

    public SnapshotP2PHandler(SnapshotServingSource source,
            SnapshotVoteCollector voteCollector) {
        this(source, voteCollector, DEFAULT_RATE_LIMIT_PER_SECOND, System::currentTimeMillis);
    }

    SnapshotP2PHandler(SnapshotServingSource source, SnapshotVoteCollector voteCollector,
            int maxRequestsPerSecondPerPeer, LongSupplier clockMillis) {
        if (clockMillis == null) {
            throw new IllegalArgumentException("clock is required");
        }
        this.source = source;
        this.voteCollector = voteCollector;
        this.maxRequestsPerSecondPerPeer = maxRequestsPerSecondPerPeer;
        this.clockMillis = clockMillis;
    }

    public void setSource(SnapshotServingSource source) {
        this.source = source;
    }

    public SnapshotServingSource source() {
        return source;
    }

    public void setVoteCollector(SnapshotVoteCollector voteCollector) {
        this.voteCollector = voteCollector;
    }

    public SnapshotVoteCollector voteCollector() {
        return voteCollector;
    }

    /** Optional live readiness gate (journal PREPARED/COMMITTED or rebuild). */
    public void setReadiness(SnapshotLiveReadiness readiness) {
        this.readiness = readiness;
    }

    public SnapshotLiveReadiness readiness() {
        return readiness;
    }

    /** True only when a verified snapshot source is installed/indexed. */
    @Override
    public boolean servingSnapshot() {
        SnapshotLiveReadiness gate = this.readiness;
        return source != null && (gate == null
                || gate.isReady(SnapshotLiveReadiness.Operation.SERVING));
    }

    @Override
    public P2PMessage handleSnapshot(Request request) {
        if (request == null) {
            return rejectMessage(1L, new byte[32], SnapshotWireCodec.CODE_MALFORMED,
                    "missing snapshot request");
        }
        String commandName = request.command();
        byte[] payload = request.payload();
        Command command = Command.fromWireName(commandName);
        if (command == null) {
            return reject(payload, request.requestId(), SnapshotWireCodec.CODE_MALFORMED,
                    "unknown snapshot command " + commandName);
        }
        // Never answer a rejection with a rejection; avoids reject ping-pong.
        if (command == Command.SNAPREJ
                || SnapshotTransport.peekFrameKind(payload) == SnapshotWireCodec.FRAME_REJECT) {
            return null;
        }
        if (!allowPeer(request.peer())) {
            return reject(payload, request.requestId(), SnapshotWireCodec.CODE_RATE_LIMITED,
                    "snapshot request rate limit exceeded");
        }
        SnapshotLiveReadiness gate = this.readiness;
        if (gate != null) {
            SnapshotLiveReadiness.Operation operation = command == Command.SNAPVOTE
                    ? SnapshotLiveReadiness.Operation.READS
                    : SnapshotLiveReadiness.Operation.SERVING;
            String reason = gate.notReadyReason(operation);
            if (reason != null) {
                return reject(payload, request.requestId(), SnapshotWireCodec.CODE_UNAVAILABLE,
                        "snapshot serving not ready: " + reason);
            }
        }
        if (command == Command.SNAPOFF) {
            return reject(payload, request.requestId(),
                    SnapshotWireCodec.CODE_UNSUPPORTED_FRAME_KIND,
                    "snapoff is a server response, not a request");
        }

        // Enforce the request-frame cap before decoding a large payload.
        int requestCap = SnapshotTransport.maxFrameBytes(commandName,
                SnapshotWireCodec.FRAME_REQUEST);
        if (payload.length > requestCap) {
            return reject(payload, request.requestId(), SnapshotWireCodec.CODE_OVER_CAP,
                    commandName + " request exceeds cap " + requestCap);
        }

        Frame frame;
        try {
            frame = Frame.decode(payload);
        } catch (SnapshotWireCodec.SnapshotWireException e) {
            return reject(payload, request.requestId(), e.code(), e.getMessage());
        } catch (RuntimeException e) {
            return reject(payload, request.requestId(), SnapshotWireCodec.CODE_MALFORMED,
                    "malformed snapshot frame: " + e.getMessage());
        }
        if (request.requestId() != 0 && frame.requestId() != request.requestId()) {
            return reject(payload, request.requestId(), SnapshotWireCodec.CODE_MALFORMED,
                    "snapshot requestId does not match the correlation id");
        }
        if (frame.frameKind() != SnapshotWireCodec.FRAME_REQUEST) {
            return reject(payload, frame.requestId(),
                    SnapshotWireCodec.CODE_UNSUPPORTED_FRAME_KIND,
                    "snapshot server only accepts request frames");
        }

        try {
            Frame response = dispatch(command, frame);
            return encodeResponse(response);
        } catch (SnapshotVoteCollector.SnapshotVoteRejectedException e) {
            return reject(payload, frame.requestId(), e.code(), e.getMessage());
        } catch (SnapshotWireCodec.SnapshotWireException e) {
            return reject(payload, frame.requestId(), e.code(), e.getMessage());
        } catch (RuntimeException e) {
            return reject(payload, frame.requestId(), SnapshotWireCodec.CODE_MALFORMED,
                    "snapshot request failed: " + e.getMessage());
        }
    }

    private Frame dispatch(Command command, Frame request) {
        if (command == Command.SNAPVOTE) {
            SnapshotVoteCollector votes = this.voteCollector;
            if (votes == null) {
                throw rejectException(SnapshotWireCodec.CODE_UNAVAILABLE,
                        "snapshot vote collector is not available");
            }
            return votes.handleVoteFrame(command, request);
        }
        switch (command) {
            case SNAPREQ, SNAPBOD, SNAPMNF, SNAPCHNK, SNAPPRF, SNAPABS, SNAPQC -> {
                SnapshotServingSource serving = this.source;
                if (serving == null) {
                    throw rejectException(SnapshotWireCodec.CODE_UNAVAILABLE,
                            "snapshot serving is not available");
                }
                return serving.handle(command, request);
            }
            default -> throw rejectException(SnapshotWireCodec.CODE_UNSUPPORTED_FRAME_KIND,
                    "command " + command.wireName + " is not a snapshot request");
        }
    }

    private P2PMessage encodeResponse(Frame response) {
        if (response == null || response.command() == null) {
            throw rejectException(SnapshotWireCodec.CODE_UNAVAILABLE,
                    "snapshot handler returned no response");
        }
        byte[] encoded;
        try {
            encoded = response.encode();
        } catch (SnapshotWireCodec.SnapshotWireException e) {
            throw e;
        }
        int cap = SnapshotTransport.maxFrameBytes(response.command().wireName,
                response.frameKind());
        if (encoded.length > cap) {
            throw rejectException(SnapshotWireCodec.CODE_OVER_CAP,
                    response.command().wireName + " response exceeds cap " + cap);
        }
        return new P2PMessage(response.command().wireName, encoded);
    }

    private boolean allowPeer(NetAddress peer) {
        if (maxRequestsPerSecondPerPeer <= 0) {
            return true;
        }
        if (rateWindows.size() > MAX_TRACKED_PEERS) {
            long now = clockMillis.getAsLong();
            rateWindows.entrySet().removeIf(
                    e -> now - e.getValue().windowStart >= RATE_WINDOW_MS);
            if (rateWindows.size() > MAX_TRACKED_PEERS) {
                rateWindows.clear();
            }
        }
        String key = peer == null ? "unknown"
                : peer.hostString() + ":" + peer.port();
        long now = clockMillis.getAsLong();
        RateWindow window = rateWindows.computeIfAbsent(key, ignored -> new RateWindow(now));
        synchronized (window) {
            if (now - window.windowStart >= RATE_WINDOW_MS) {
                window.windowStart = now;
                window.count = 0;
            }
            window.count++;
            return window.count <= maxRequestsPerSecondPerPeer;
        }
    }

    private static P2PMessage reject(byte[] payload, long requestIdHint, int code,
            String detail) {
        long requestId = requestIdHint;
        if (requestId == 0) {
            requestId = SnapshotTransport.peekRequestId(payload);
        }
        if (requestId == 0) {
            requestId = 1L;
        }
        byte[] snapshotId = SnapshotTransport.peekSnapshotId(payload);
        return rejectMessage(requestId, snapshotId, code, detail);
    }

    private static P2PMessage rejectMessage(long requestId, byte[] snapshotId, int code,
            String detail) {
        Frame rejectFrame = SnapshotServingSource.rejectFrame(requestId, snapshotId, code,
                detail);
        return new P2PMessage(P2PCommands.SNAPREJ, rejectFrame.encode());
    }

    private static SnapshotWireCodec.SnapshotWireException rejectException(int code,
            String message) {
        return new SnapshotWireCodec.SnapshotWireException(code, message);
    }

    private static final class RateWindow {
        private long windowStart;
        private int count;

        private RateWindow(long windowStart) {
            this.windowStart = windowStart;
        }
    }
}
