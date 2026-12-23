package net.bigtai.p2p.wire;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Bitcoin-style {@code version} payload, plus our PoS fields: start height,
 * relay flag, genesis hash, pruned-below height and finalized checkpoint.
 *
 * <p>The genesis hash is the authoritative chain identity: a node from a
 * previous/reset genesis or another test net that happens to share the chain id
 * is rejected during the handshake even if the magic matches. The finalized
 * checkpoint lets a peer on a conflicting branch be skipped before any download;
 * the service bits + pruned floor pick peers that can actually serve a range.</p>
 */
public record VersionMessage(int version, long services, long timestamp,
        NetAddress addrRecv, NetAddress addrFrom, long nonce, String userAgent,
        int startHeight, boolean relay, byte[] genesisHash, int prunedBelow,
        long finalizedEpoch, byte[] finalizedHash, byte[] consensusDigest,
        Map<String, byte[]> consensusGroupDigests) {

    public static final int MAX_USER_AGENT = 256;
    public static final int GENESIS_HASH_SIZE = 32;
    public static final int CONSENSUS_DIGEST_SIZE = 32;
    public static final int MAX_CONSENSUS_GROUPS = 16;
    public static final int MAX_GROUP_LABEL = 256;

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
        if (prunedBelow < 0) {
            throw new IllegalArgumentException("prunedBelow must be >= 0");
        }
        if (finalizedHash == null) {
            finalizedHash = new byte[GENESIS_HASH_SIZE];
        }
        if (finalizedHash.length != GENESIS_HASH_SIZE) {
            throw new IllegalArgumentException("finalized hash must be " + GENESIS_HASH_SIZE + " bytes");
        }
        finalizedHash = finalizedHash.clone();
        if (consensusDigest == null) {
            consensusDigest = new byte[CONSENSUS_DIGEST_SIZE];
        }
        if (consensusDigest.length != CONSENSUS_DIGEST_SIZE) {
            throw new IllegalArgumentException(
                    "consensus digest must be " + CONSENSUS_DIGEST_SIZE + " bytes");
        }
        consensusDigest = consensusDigest.clone();
        if (consensusGroupDigests == null) {
            consensusGroupDigests = Collections.emptyMap();
        }
        if (consensusGroupDigests.size() > MAX_CONSENSUS_GROUPS) {
            throw new IllegalArgumentException(
                    "consensus group count " + consensusGroupDigests.size()
                            + " exceeds " + MAX_CONSENSUS_GROUPS);
        }
        TreeMap<String, byte[]> sortedGroups = new TreeMap<>();
        for (Map.Entry<String, byte[]> entry : consensusGroupDigests.entrySet()) {
            String label = entry.getKey();
            byte[] value = entry.getValue();
            if (label == null || label.isEmpty()
                    || label.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > MAX_GROUP_LABEL) {
                throw new IllegalArgumentException("invalid consensus parameter group label");
            }
            if (value == null || value.length != CONSENSUS_DIGEST_SIZE) {
                throw new IllegalArgumentException(
                        "consensus group digest must be " + CONSENSUS_DIGEST_SIZE + " bytes");
            }
            sortedGroups.put(label, value.clone());
        }
        consensusGroupDigests = Collections.unmodifiableMap(new LinkedHashMap<>(sortedGroups));
    }

    /** Legacy constructor without consensus-parameter identity. */
    public VersionMessage(int version, long services, long timestamp,
            NetAddress addrRecv, NetAddress addrFrom, long nonce, String userAgent,
            int startHeight, boolean relay, byte[] genesisHash, int prunedBelow,
            long finalizedEpoch, byte[] finalizedHash) {
        this(version, services, timestamp, addrRecv, addrFrom, nonce, userAgent,
                startHeight, relay, genesisHash, prunedBelow, finalizedEpoch, finalizedHash,
                new byte[CONSENSUS_DIGEST_SIZE], Collections.emptyMap());
    }

    /** Constructor without a pinned genesis (unit tests / legacy callers). */
    public VersionMessage(int version, long services, long timestamp,
            NetAddress addrRecv, NetAddress addrFrom, long nonce, String userAgent,
            int startHeight, boolean relay) {
        this(version, services, timestamp, addrRecv, addrFrom, nonce, userAgent,
                startHeight, relay, new byte[GENESIS_HASH_SIZE], 0, 0,
                new byte[GENESIS_HASH_SIZE]);
    }

    /** Constructor with genesis but no pruning/finality metadata. */
    public VersionMessage(int version, long services, long timestamp,
            NetAddress addrRecv, NetAddress addrFrom, long nonce, String userAgent,
            int startHeight, boolean relay, byte[] genesisHash) {
        this(version, services, timestamp, addrRecv, addrFrom, nonce, userAgent,
                startHeight, relay, genesisHash, 0, 0, new byte[GENESIS_HASH_SIZE]);
    }

    @Override
    public byte[] genesisHash() {
        return genesisHash.clone();
    }

    @Override
    public byte[] finalizedHash() {
        return finalizedHash.clone();
    }

    @Override
    public byte[] consensusDigest() {
        return consensusDigest.clone();
    }

    @Override
    public Map<String, byte[]> consensusGroupDigests() {
        LinkedHashMap<String, byte[]> copy = new LinkedHashMap<>();
        for (Map.Entry<String, byte[]> entry : consensusGroupDigests.entrySet()) {
            copy.put(entry.getKey(), entry.getValue().clone());
        }
        return Collections.unmodifiableMap(copy);
    }

    public boolean hasConsensusDigest() {
        return !isZero(consensusDigest);
    }

    public boolean hasGenesisHash() {
        return !isZero(genesisHash);
    }

    public static VersionMessage defaults(int startHeight, long nonce, String userAgent) {
        return defaults(startHeight, nonce, userAgent, new byte[GENESIS_HASH_SIZE]);
    }

    public static VersionMessage defaults(int startHeight, long nonce, String userAgent,
            byte[] genesisHash) {
        return defaults(startHeight, nonce, userAgent, genesisHash,
                NetAddress.unspecified(), NetAddress.unspecified());
    }

    /**
     * @param addrRecv the address of the node receiving this message (our peer's
     *        address as we dialed it, or unspecified when it dialed us)
     * @param addrFrom our own listen address; the peer substitutes the TCP
     *        source IP, which is how it learns our real listening port
     */
    public static VersionMessage defaults(int startHeight, long nonce, String userAgent,
            byte[] genesisHash, NetAddress addrRecv, NetAddress addrFrom) {
        return new VersionMessage(P2PHandshake.PROTOCOL_VERSION, P2PServices.NODE_NETWORK, 0,
                addrRecv == null ? NetAddress.unspecified() : addrRecv,
                addrFrom == null ? NetAddress.unspecified() : addrFrom,
                nonce, userAgent, startHeight, true, genesisHash);
    }

    public VersionMessage withServices(long newServices) {
        return new VersionMessage(version, newServices, timestamp, addrRecv, addrFrom,
                nonce, userAgent, startHeight, relay, genesisHash, prunedBelow,
                finalizedEpoch, finalizedHash, consensusDigest, consensusGroupDigests);
    }

    /** Rebuilds this version with the mutable chain-state fields refreshed. */
    public VersionMessage withChainState(int newStartHeight, int newPrunedBelow,
            long newFinalizedEpoch, byte[] newFinalizedHash) {
        return new VersionMessage(version, services, System.currentTimeMillis() / 1000,
                addrRecv, addrFrom, nonce, userAgent, newStartHeight, relay,
                genesisHash, newPrunedBelow, newFinalizedEpoch, newFinalizedHash,
                consensusDigest, consensusGroupDigests);
    }

    /** Rebuilds this version with the consensus-parameter identity attached. */
    public VersionMessage withConsensusParameters(byte[] digest,
            Map<String, byte[]> groupDigests) {
        return new VersionMessage(version, services, timestamp, addrRecv, addrFrom,
                nonce, userAgent, startHeight, relay, genesisHash, prunedBelow,
                finalizedEpoch, finalizedHash, digest, groupDigests);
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
            P2PWire.writeUint32LE(out, prunedBelow);
            P2PWire.writeInt64LE(out, finalizedEpoch);
            out.write(finalizedHash);
            // Consensus-parameter identity: one canonical digest plus sorted
            // per-group digests so a mismatch can name the parameter group.
            out.write(consensusDigest);
            P2PWire.writeVarInt(out, consensusGroupDigests.size());
            for (Map.Entry<String, byte[]> entry : consensusGroupDigests.entrySet()) {
                P2PWire.writeVarStr(out, entry.getKey(), MAX_GROUP_LABEL);
                P2PWire.writeVarBytes(out, entry.getValue());
            }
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
            // Optional fields must be complete: a payload that stops in the
            // middle of a trailing field is malformed, never a shorter legacy
            // message. Every legacy boundary is one of the explicit field ends
            // below (userAgent, relay, genesis, prunedBelow, finalized, digest).
            if (in.available() <= 0) {
                throw new P2PProtocolException("truncated version payload: missing user agent");
            }
            String userAgent = P2PWire.readVarStr(in, MAX_USER_AGENT);
            if (in.available() < 4) {
                throw new P2PProtocolException("truncated version payload: missing start height");
            }
            int startHeight = (int) P2PWire.readUint32LE(in);
            if (in.available() < 1) {
                throw new P2PProtocolException("truncated version payload: missing relay flag");
            }
            boolean relay = in.readUnsignedByte() != 0;
            byte[] genesis = new byte[GENESIS_HASH_SIZE];
            int prunedBelow = 0;
            long finalizedEpoch = 0;
            byte[] finalized = new byte[GENESIS_HASH_SIZE];
            byte[] consensusDigest = new byte[CONSENSUS_DIGEST_SIZE];
            Map<String, byte[]> consensusGroups = Collections.emptyMap();
            if (in.available() == 0) {
                // Legacy pre-genesis payload ends after relay.
                return new VersionMessage(version, services, timestamp, addrRecv, addrFrom,
                        nonce, userAgent, startHeight, relay, genesis, prunedBelow,
                        finalizedEpoch, finalized, consensusDigest, consensusGroups);
            }
            if (in.available() < GENESIS_HASH_SIZE) {
                throw new P2PProtocolException("truncated version payload: missing genesis hash");
            }
            genesis = P2PWire.readFully(in, GENESIS_HASH_SIZE);
            if (in.available() == 0) {
                return new VersionMessage(version, services, timestamp, addrRecv, addrFrom,
                        nonce, userAgent, startHeight, relay, genesis, prunedBelow,
                        finalizedEpoch, finalized, consensusDigest, consensusGroups);
            }
            if (in.available() < 4) {
                throw new P2PProtocolException("truncated version payload: missing pruned floor");
            }
            prunedBelow = (int) P2PWire.readUint32LE(in);
            if (in.available() == 0) {
                return new VersionMessage(version, services, timestamp, addrRecv, addrFrom,
                        nonce, userAgent, startHeight, relay, genesis, prunedBelow,
                        finalizedEpoch, finalized, consensusDigest, consensusGroups);
            }
            if (in.available() < 8) {
                throw new P2PProtocolException("truncated version payload: missing finalized epoch");
            }
            finalizedEpoch = P2PWire.readInt64LE(in);
            if (in.available() == 0) {
                return new VersionMessage(version, services, timestamp, addrRecv, addrFrom,
                        nonce, userAgent, startHeight, relay, genesis, prunedBelow,
                        finalizedEpoch, finalized, consensusDigest, consensusGroups);
            }
            if (in.available() < GENESIS_HASH_SIZE) {
                throw new P2PProtocolException("truncated version payload: missing finalized hash");
            }
            finalized = P2PWire.readFully(in, GENESIS_HASH_SIZE);
            if (in.available() == 0) {
                return new VersionMessage(version, services, timestamp, addrRecv, addrFrom,
                        nonce, userAgent, startHeight, relay, genesis, prunedBelow,
                        finalizedEpoch, finalized, consensusDigest, consensusGroups);
            }
            if (in.available() < CONSENSUS_DIGEST_SIZE) {
                throw new P2PProtocolException(
                        "truncated version payload: missing consensus digest");
            }
            consensusDigest = P2PWire.readFully(in, CONSENSUS_DIGEST_SIZE);
            if (in.available() > 0) {
                int groupCount = P2PWire.readCount(in, MAX_CONSENSUS_GROUPS,
                        "consensus parameter group");
                TreeMap<String, byte[]> groups = new TreeMap<>();
                for (int i = 0; i < groupCount; i++) {
                    String label = P2PWire.readVarStr(in, MAX_GROUP_LABEL);
                    byte[] value = P2PWire.readVarBytes(in, CONSENSUS_DIGEST_SIZE);
                    if (value.length != CONSENSUS_DIGEST_SIZE) {
                        throw new P2PProtocolException(
                                "consensus group digest has wrong length: " + value.length);
                    }
                    groups.put(label, value);
                }
                consensusGroups = groups;
            }
            if (in.available() > 0) {
                throw new P2PProtocolException(
                        "trailing bytes in version payload: " + in.available());
            }
            return new VersionMessage(version, services, timestamp, addrRecv, addrFrom,
                    nonce, userAgent, startHeight, relay, genesis, prunedBelow,
                    finalizedEpoch, finalized, consensusDigest, consensusGroups);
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
                && prunedBelow == m.prunedBelow
                && finalizedEpoch == m.finalizedEpoch
                && Arrays.equals(genesisHash, m.genesisHash)
                && Arrays.equals(finalizedHash, m.finalizedHash)
                && Arrays.equals(consensusDigest, m.consensusDigest)
                && sameConsensusGroups(consensusGroupDigests, m.consensusGroupDigests);
    }

    private static boolean sameConsensusGroups(Map<String, byte[]> left,
            Map<String, byte[]> right) {
        if (left == null || right == null || left.size() != right.size()) {
            return false;
        }
        for (Map.Entry<String, byte[]> entry : left.entrySet()) {
            byte[] other = right.get(entry.getKey());
            if (other == null || !Arrays.equals(entry.getValue(), other)) {
                return false;
            }
        }
        return true;
    }

    @Override
    public int hashCode() {
        int groupsHash = 0;
        for (Map.Entry<String, byte[]> entry : consensusGroupDigests.entrySet()) {
            groupsHash = 31 * groupsHash + entry.getKey().hashCode()
                    + Arrays.hashCode(entry.getValue());
        }
        return 31 * Integer.hashCode(version) + Long.hashCode(nonce)
                + Arrays.hashCode(genesisHash) + userAgent.hashCode()
                + Arrays.hashCode(consensusDigest) + groupsHash;
    }
}
