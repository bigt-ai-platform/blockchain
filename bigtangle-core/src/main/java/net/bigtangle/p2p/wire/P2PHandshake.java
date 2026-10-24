package net.bigtangle.p2p.wire;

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

    public static VersionMessage perform(P2PCodec codec, InputStream in, OutputStream out,
            VersionMessage ours) throws IOException {
        return perform(codec, in, out, ours, new byte[VersionMessage.GENESIS_HASH_SIZE]);
    }

    /**
     * @param expectedGenesisHash the chain's genesis hash; a non-zero value is
     *        enforced against the peer's version, so an old-genesis or
     *        same-chain-id test net is rejected before any block is downloaded.
     */
    public static VersionMessage perform(P2PCodec codec, InputStream in, OutputStream out,
            VersionMessage ours, byte[] expectedGenesisHash) throws IOException {
        codec.write(out, P2PMessage.version(ours));

        VersionMessage peer = awaitVersion(codec, in, out);
        if (peer.version() < MIN_PEER_VERSION) {
            throw new P2PProtocolException(
                    "peer protocol version " + peer.version() + " < " + MIN_PEER_VERSION);
        }
        if (peer.nonce() == ours.nonce()) {
            throw new P2PProtocolException("self-connection (same nonce)");
        }
        if (!VersionMessage.isZero(expectedGenesisHash)
                && !java.util.Arrays.equals(expectedGenesisHash, peer.genesisHash())) {
            throw new P2PProtocolException("genesis hash mismatch");
        }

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
