package net.bigtangle.p2p.wire;

import java.io.IOException;

/** Malformed or protocol-violating P2P frame/payload. */
public class P2PProtocolException extends IOException {

    private static final long serialVersionUID = 1L;

    public P2PProtocolException(String message) {
        super(message);
    }

    public P2PProtocolException(String message, Throwable cause) {
        super(message, cause);
    }
}
