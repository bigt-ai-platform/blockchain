package net.bigtai.p2p.wire;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;

/**
 * Bitcoin-style handshake over one connection:
 *
 * <pre>
 * both  -> version
 * both  <- version   (validate version, chain magic already checked, nonce)
 * both  -> verack
 * both  <- verack
 * </pre>
 *
 * Both sides call {@link #perform} concurrently (the caller's socket timeout
 * bounds the whole exchange). Ping/unknown messages received mid-handshake are
 * answered/ignored; anything else is a protocol error after a bounded number of
 * frames.
 */
public final class P2PHandshake {

    /** Bitcoin Core 0.21-era protocol version; ours starts here. */
    public static final int PROTOCOL_VERSION = 70016;
    public static final int MIN_PEER_VERSION = 70015;
    private static final int MAX_HANDSHAKE_FRAMES = 128;

    private P2PHandshake() {
    }

    /**
     * @param expectedGenesisHash the chain's genesis hash. It is REQUIRED and
     *        enforced against the peer's version, so an old-genesis or
     *        same-chain-id test net is rejected before any block is downloaded.
     *        There is no default overload that silently skips this check.
     */
    public static VersionMessage perform(P2PCodec codec, InputStream in, OutputStream out,
            VersionMessage ours, byte[] expectedGenesisHash) throws IOException {
        if (VersionMessage.isZero(expectedGenesisHash)) {
            throw new P2PProtocolException("expected genesis hash is required");
        }
        if (VersionMessage.isZero(ours.consensusDigest())) {
            // F-3 (2026-12-23 review): a zero local consensus digest used to
            // skip the parameter comparison entirely. Production configs must
            // pin the chain's consensus digest; fail closed instead.
            throw new P2PProtocolException("local consensus parameter digest is required");
        }
        codec.write(out, P2PMessage.version(ours));

        VersionMessage peer = awaitVersion(codec, in, out);
        if (peer.version() < MIN_PEER_VERSION) {
            throw new P2PProtocolException(
                    "peer protocol version " + peer.version() + " < " + MIN_PEER_VERSION);
        }
        if (peer.nonce() == ours.nonce()) {
            throw new P2PProtocolException("self-connection (same nonce)");
        }
        if (!java.util.Arrays.equals(expectedGenesisHash, peer.genesisHash())) {
            throw new P2PProtocolException("genesis hash mismatch");
        }
        enforceConsensusParameters(ours, peer);

        codec.write(out, P2PMessage.verack());
        for (int i = 0; i < MAX_HANDSHAKE_FRAMES; i++) {
            P2PMessage message = codec.read(in);
            switch (message.command()) {
                case P2PCommands.VERACK -> {
                    return peer;
                }
                case P2PCommands.PING ->
                        codec.write(out, P2PMessage.pong(NonceMessage.parse(message.payload())));
                case P2PCommands.VERSION -> awaitAckVersion(peer, message);
                default -> {
                    // Ignore unrelated traffic; bounded by MAX_HANDSHAKE_FRAMES.
                }
            }
        }
        throw new P2PProtocolException("no verack after " + MAX_HANDSHAKE_FRAMES + " frames");
    }

    /**
     * Reject a peer whose consensus-critical parameter digest differs before
     * any verack/header/block exchange. Legacy peers with an absent (all-zero)
     * local expectation are left to the existing protocol/genesis checks.
     */
    private static void enforceConsensusParameters(VersionMessage ours, VersionMessage peer)
            throws P2PProtocolException {
        byte[] expected = ours.consensusDigest();
        if (VersionMessage.isZero(expected)) {
            throw new P2PProtocolException("local consensus parameter digest is required");
        }
        byte[] actual = peer.consensusDigest();
        if (!java.security.MessageDigest.isEqual(expected, actual)) {
            String groups = differingGroupNames(ours.consensusGroupDigests(),
                    peer.consensusGroupDigests());
            throw new P2PProtocolException("consensus parameter mismatch (group="
                    + (groups.isEmpty() ? "consensus-parameters" : groups) + ")");
        }
        // Belt-and-braces: if both sides publish group digests, a mismatch in
        // a group is also rejected with that group's name.
        java.util.Map<String, byte[]> ourGroups = ours.consensusGroupDigests();
        java.util.Map<String, byte[]> peerGroups = peer.consensusGroupDigests();
        if (!ourGroups.isEmpty() && !peerGroups.isEmpty()) {
            String groups = differingGroupNames(ourGroups, peerGroups);
            if (!groups.isEmpty()) {
                throw new P2PProtocolException(
                        "consensus parameter mismatch (group=" + groups + ")");
            }
        }
    }

    private static String differingGroupNames(java.util.Map<String, byte[]> expected,
            java.util.Map<String, byte[]> actual) {
        if (expected == null || expected.isEmpty() || actual == null || actual.isEmpty()) {
            return "";
        }
        java.util.TreeSet<String> names = new java.util.TreeSet<>();
        for (java.util.Map.Entry<String, byte[]> entry : expected.entrySet()) {
            byte[] other = actual.get(entry.getKey());
            if (other == null
                    || !java.security.MessageDigest.isEqual(entry.getValue(), other)) {
                names.add(entry.getKey());
            }
        }
        if (names.size() < 8) {
            for (String key : actual.keySet()) {
                if (!expected.containsKey(key)) {
                    names.add(key);
                }
            }
        }
        if (names.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        int shown = 0;
        for (String name : names) {
            if (shown++ > 0) {
                out.append("; ");
            }
            if (shown > 4) {
                out.append("+").append(names.size() - 4).append(" more");
                break;
            }
            out.append(name);
        }
        return out.toString();
    }

    private static VersionMessage awaitVersion(P2PCodec codec, InputStream in, OutputStream out)
            throws IOException {
        for (int i = 0; i < MAX_HANDSHAKE_FRAMES; i++) {
            P2PMessage message = codec.read(in);
            switch (message.command()) {
                case P2PCommands.VERSION -> {
                    return VersionMessage.parse(message.payload());
                }
                case P2PCommands.PING ->
                        codec.write(out, P2PMessage.pong(NonceMessage.parse(message.payload())));
                default -> {
                    // Ignore; bounded by MAX_HANDSHAKE_FRAMES.
                }
            }
        }
        throw new P2PProtocolException("no version after " + MAX_HANDSHAKE_FRAMES + " frames");
    }

    private static void awaitAckVersion(VersionMessage peer, P2PMessage message)
            throws P2PProtocolException {
        VersionMessage duplicate = VersionMessage.parse(message.payload());
        if (duplicate.nonce() != peer.nonce()) {
            throw new P2PProtocolException("peer changed nonce mid-handshake");
        }
    }
}
