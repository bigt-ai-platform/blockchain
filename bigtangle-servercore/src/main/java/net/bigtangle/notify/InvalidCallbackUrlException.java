package net.bigtangle.notify;

/** A callback URL failed the SSRF / transport policy. Treated as permanent. */
public class InvalidCallbackUrlException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    public InvalidCallbackUrlException(String message) {
        super(message);
    }
}
