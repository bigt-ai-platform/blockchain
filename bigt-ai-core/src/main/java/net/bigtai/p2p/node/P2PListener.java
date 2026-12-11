package net.bigtai.p2p.node;

import java.util.List;

import net.bigtai.p2p.wire.AddrMessage;
import net.bigtai.p2p.wire.HeadersMessage;
import net.bigtai.p2p.wire.NetAddress;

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

    /**
     * @return true when the transaction was accepted. A rejected object is not
     *         relayed to other peers.
     */
    default boolean onTransaction(byte[] hash, byte[] bytes) throws Exception {
        return true;
    }

    /**
     * @return true when the attestation was accepted. A rejected object is not
     *         relayed to other peers.
     */
    default boolean onAttestation(byte[] hash, byte[] bytes) throws Exception {
        return true;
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
