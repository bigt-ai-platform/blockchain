package net.bigtangle.p2p.node;

import java.util.List;

import net.bigtangle.p2p.wire.AddrMessage;
import net.bigtangle.p2p.wire.HeadersMessage;
import net.bigtangle.p2p.wire.NetAddress;

/**
 * Server-side hooks for the P2P node. Implementations adapt the chain services
 * (block store, mempool, Casper) without the wire layer depending on them.
 *
 * <p>All callbacks are invoked on a connection reader thread. Implementations
 * should hand long work off to their own executor and must not block on other
 * peers.</p>
 */
public interface P2PListener {

    /** Full serialized block for {@code hash}, or {@code null} if unknown. */
    byte[] blockByHash(byte[] hash) throws Exception;

    /** Full serialized transaction, or {@code null} if not retained. */
    default byte[] transactionByHash(byte[] hash) throws Exception {
        return null;
    }

    /** Serialized attestation, or {@code null} if not retained. */
    default byte[] attestationByHash(byte[] hash) throws Exception {
        return null;
    }

    /** @return true when the block was stored; false keeps it in the orphan pool. */
    default boolean onBlock(byte[] hash, byte[] bytes) throws Exception {
        return true;
    }

    default void onTransaction(byte[] hash, byte[] bytes) throws Exception {
    }

    default void onAttestation(byte[] hash, byte[] bytes) throws Exception {
    }

    /** Beacon-index entries after {@code locator} (exclusive), up to {@code max}. */
    default List<HeadersMessage.HeaderEntry> beaconHeadersAfter(byte[] locator, byte[] stop,
            int max) {
        return List.of();
    }

    /** Inbound {@code headers} response (beacon-first DAG sync). */
    default void onHeaders(List<HeadersMessage.HeaderEntry> headers) {
    }

    /** Extra addresses this node advertises in {@code getaddr} responses. */
    default List<AddrMessage.AddrEntry> addresses() {
        return List.of();
    }

    /** Called once a peer completed the handshake (for bookkeeping/metrics). */
    default void onPeerConnected(NetAddress address, boolean inbound) {
    }
}
