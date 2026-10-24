package net.bigtangle.p2p.wire;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.Arrays;

/**
 * Bitcoin-style {@code version} payload, plus our PoS start height, relay flag
 * and the genesis hash. The genesis hash is the authoritative chain identity:
 * a node from a previous/reset genesis or another test net that happens to share
 * the chain id is rejected during the handshake even if the magic matches.
 */
public record VersionMessage(int version, long services, long timestamp,
        NetAddress addrRecv, NetAddress addrFrom, long nonce, String userAgent,
        int startHeight, boolean relay, byte[] genesisHash) {

    public static final int MAX_USER_AGENT = 256;
    public static final int GENESIS_HASH_SIZE = 32;

    public VersionMessage {
        if (version < 0) {
            throw new IllegalArgumentException("negative protocol version");
        }
        if (addrRecv == null || addrFrom == null) {
            throw new IllegalArgumentException("addrRecv/addrFrom are required");
        }
        if (userAgent == null) {
            userAgent = "";
        }
        if (userAgent.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_USER_AGENT) {
            throw new IllegalArgumentException("user agent exceeds " + MAX_USER_AGENT + " bytes");
        }
        if (genesisHash == null) {
            genesisHash = new byte[GENESIS_HASH_SIZE];
        }
        if (genesisHash.length != GENESIS_HASH_SIZE) {
            throw new IllegalArgumentException("genesis hash must be " + GENESIS_HASH_SIZE + " bytes");
        }
        genesisHash = genesisHash.clone();
    }

    /** Backwards-compatible constructor used by unit tests that do not pin a genesis. */
    public VersionMessage(int version, long services, long timestamp,
            NetAddress addrRecv, NetAddress addrFrom, long nonce, String userAgent,
            int startHeight, boolean relay) {
        this(version, services, timestamp, addrRecv, addrFrom, nonce, userAgent,
                startHeight, relay, new byte[GENESIS_HASH_SIZE]);
    }

    @Override
    public byte[] genesisHash() {
        return genesisHash.clone();
    }

    public boolean hasGenesisHash() {
        for (byte b : genesisHash) {
            if (b != 0) {
                return true;
            }
        }
        return false;
    }

    public static VersionMessage defaults(int startHeight, long nonce, String userAgent) {
        return defaults(startHeight, nonce, userAgent, new byte[GENESIS_HASH_SIZE]);
    }

    public static VersionMessage defaults(int startHeight, long nonce, String userAgent,
            byte[] genesisHash) {
        return new VersionMessage(P2PHandshake.PROTOCOL_VERSION, 0,
                System.currentTimeMillis() / 1000,
                NetAddress.unspecified(), NetAddress.unspecified(),
                nonce, userAgent, startHeight, true, genesisHash);
    }

    public byte[] serialize() {
        try {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            DataOutputStream out = new DataOutputStream(bytes);
            P2PWire.writeUint32LE(out, version);
            P2PWire.writeInt64LE(out, services);
            P2PWire.writeInt64LE(out, timestamp);
            addrRecv.write(out);
            addrFrom.write(out);
            P2PWire.writeInt64LE(out, nonce);
            P2PWire.writeVarStr(out, userAgent, MAX_USER_AGENT);
            P2PWire.writeUint32LE(out, startHeight);
            out.writeByte(relay ? 1 : 0);
            out.write(genesisHash);
            out.flush();
            return bytes.toByteArray();
        } catch (IOException e) {
            throw new IllegalStateException("in-memory serialization failed", e);
        }
    }

    public static VersionMessage parse(byte[] payload) throws P2PProtocolException {
        if (payload == null || payload.length < 4 + 8 + 8 + NetAddress.LENGTH * 2 + 8) {
            throw new P2PProtocolException("version payload too short");
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(payload))) {
            int version = (int) P2PWire.readUint32LE(in);
            long services = P2PWire.readInt64LE(in);
            long timestamp = P2PWire.readInt64LE(in);
            NetAddress addrRecv = NetAddress.read(in);
            NetAddress addrFrom = NetAddress.read(in);
            long nonce = P2PWire.readInt64LE(in);
            String userAgent = in.available() > 0 ? P2PWire.readVarStr(in, MAX_USER_AGENT) : "";
            int startHeight = in.available() >= 4 ? (int) P2PWire.readUint32LE(in) : 0;
            boolean relay = in.available() <= 0 || in.readUnsignedByte() != 0;
            // Legacy (pre-reset) payloads end here: leave the genesis empty so
            // the handshake rejects them when we expect a specific genesis.
            byte[] genesis = in.available() >= GENESIS_HASH_SIZE
                    ? P2PWire.readFully(in, GENESIS_HASH_SIZE)
                    : new byte[GENESIS_HASH_SIZE];
            return new VersionMessage(version, services, timestamp, addrRecv, addrFrom,
                    nonce, userAgent, startHeight, relay, genesis);
        } catch (EOFException e) {
            throw new P2PProtocolException("truncated version payload", e);
        } catch (IOException e) {
            throw new P2PProtocolException("malformed version payload", e);
        }
    }

    public static boolean isZero(byte[] hash) {
        if (hash == null) {
            return true;
        }
        for (byte b : hash) {
            if (b != 0) {
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean equals(Object other) {
        return other instanceof VersionMessage m
                && version == m.version
                && services == m.services
                && timestamp == m.timestamp
                && addrRecv.equals(m.addrRecv)
                && addrFrom.equals(m.addrFrom)
                && nonce == m.nonce
                && userAgent.equals(m.userAgent)
                && startHeight == m.startHeight
                && relay == m.relay
                && Arrays.equals(genesisHash, m.genesisHash);
    }

    @Override
    public int hashCode() {
        return 31 * Integer.hashCode(version) + Long.hashCode(nonce)
                + Arrays.hashCode(genesisHash) + userAgent.hashCode();
    }
}
