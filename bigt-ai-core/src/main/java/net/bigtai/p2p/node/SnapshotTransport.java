package net.bigtai.p2p.node;

import net.bigtai.p2p.wire.NetAddress;
import net.bigtai.p2p.wire.P2PMessage;
import net.bigtai.state.SnapshotWireCodec;

/**
 * Optional A.11/R26 snapshot transport seam used by {@link P2PNode}.
 *
 * <p>Snapshot commands ride the existing Bitcoin-style P2P framing (the command
 * name is an ordinary 1..12 lowercase ASCII command), so the relay needs only
 * this additive dispatch hook and no wire-protocol change. The handler owns
 * snapshot framing, caps, rate limiting and serving; P2PNode only correlates
 * the inbound command with the peer and sends the returned frame back.</p>
 */
public interface SnapshotTransport {

    /**
     * Handles one inbound snapshot P2P message.
     *
     * @param request command name, peer, peeked requestId and raw snapshot frame
     *        payload (common A.11 frame header included)
     * @return the response P2P message to send back, or {@code null} to send
     *         nothing
     */
    P2PMessage handleSnapshot(Request request);

    /**
     * True only while a verified snapshot is indexed and servable. P2PNode
     * advertises {@code P2PServices.NODE_SNAPSHOT} only when this is true.
     */
    default boolean servingSnapshot() {
        return false;
    }

    /** One inbound snapshot request after P2P framing has been removed. */
    record Request(String command, NetAddress peer, long requestId, byte[] payload) {
        public Request {
            if (command == null) {
                throw new IllegalArgumentException("command is required");
            }
            payload = payload == null ? new byte[0] : payload.clone();
        }

        @Override
        public byte[] payload() {
            return payload.clone();
        }
    }

    /**
     * Maximum wire frame (common header + payload) for a snapshot command and
     * frameKind, derived from {@link SnapshotWireCodec} caps. This is the
     * relay/serving cap: snapchnk responses are bounded by
     * {@code MAX_CHUNK_MESSAGE_BYTES} (24 MiB + 4 KiB envelope) and single-leaf
     * snapprf responses by {@code MAX_SINGLE_LEAF_PROOF_BYTES} (24 MiB + 16 KiB).
     */
    static int maxFrameBytes(String command, int frameKind) {
        SnapshotWireCodec.Command c = SnapshotWireCodec.Command.fromWireName(command);
        if (c == null) {
            return SnapshotWireCodec.HEADER_BYTES;
        }
        return SnapshotWireCodec.maxPayloadBytes(c, frameKind)
                + SnapshotWireCodec.HEADER_BYTES;
    }

    /**
     * Peeks the common-header requestId without throwing on malformed input.
     * Returns 0 when the header/version is absent or unsupported.
     */
    static long peekRequestId(byte[] payload) {
        if (!hasVersionOneHeader(payload, 7)) {
            return 0L;
        }
        return ((payload[3] & 0xFFL) << 24)
                | ((payload[4] & 0xFFL) << 16)
                | ((payload[5] & 0xFFL) << 8)
                | (payload[6] & 0xFFL);
    }

    /** Peeks the common-header frameKind, or -1 when unavailable. */
    static int peekFrameKind(byte[] payload) {
        if (!hasVersionOneHeader(payload, 3)) {
            return -1;
        }
        return payload[2] & 0xFF;
    }

    /**
     * Peeks the common-header snapshotId (32 bytes), returning ZERO when the
     * complete version-one header is absent.
     */
    static byte[] peekSnapshotId(byte[] payload) {
        byte[] zero = new byte[32];
        if (!hasVersionOneHeader(payload, SnapshotWireCodec.HEADER_BYTES)) {
            return zero;
        }
        byte[] out = new byte[32];
        System.arraycopy(payload, 7, out, 0, 32);
        return out;
    }

    private static boolean hasVersionOneHeader(byte[] payload, int needed) {
        if (payload == null || payload.length < needed) {
            return false;
        }
        int version = ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF);
        return version == SnapshotWireCodec.VERSION;
    }
}
