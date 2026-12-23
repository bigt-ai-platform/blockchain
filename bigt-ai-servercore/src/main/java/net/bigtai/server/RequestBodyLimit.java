package net.bigtai.server;

/**
 * Shared request-body bound for the HTTP dispatcher and its servlet filter.
 *
 * <p>The controller check is a second guard; the filter must reject an
 * oversized body before Spring reads it into memory.</p>
 */
public final class RequestBodyLimit {

    public static final int MAX_REQUEST_BODY_BYTES =
            Integer.getInteger("server.maxRequestBodyBytes", 4 * 1024 * 1024);

    private RequestBodyLimit() {
    }
}
