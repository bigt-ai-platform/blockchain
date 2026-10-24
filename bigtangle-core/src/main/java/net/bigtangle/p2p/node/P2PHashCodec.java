package net.bigtangle.p2p.node;

import net.bigtangle.core.Sha256Hash;

/**
 * Canonical inventory hashes. Blocks advertise their header hash, not a hash of
 * the serialized payload, so the wire layer must ask the chain codec. The
 * default (used by tests) is SHA256d over the payload for everything.
 */
public interface P2PHashCodec {

    byte[] blockHash(byte[] blockBytes);

    byte[] transactionHash(byte[] transactionBytes);

    default byte[] attestationHash(byte[] attestationBytes) {
        return Sha256Hash.hashTwice(attestationBytes);
    }

    static P2PHashCodec sha256d() {
        return new P2PHashCodec() {
            @Override
            public byte[] blockHash(byte[] blockBytes) {
                return Sha256Hash.hashTwice(blockBytes);
            }

            @Override
            public byte[] transactionHash(byte[] transactionBytes) {
                return Sha256Hash.hashTwice(transactionBytes);
            }
        };
    }
}
