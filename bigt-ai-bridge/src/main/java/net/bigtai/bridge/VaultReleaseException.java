package net.bigtai.bridge;

/**
 * C4 (2026-12-25 review): error raised while building, signing, combining or
 * validating a decentralized vault release request. A caller must treat this
 * as "do not sign / do not broadcast", never as a transient transport error.
 */
public class VaultReleaseException extends Exception {
    private static final long serialVersionUID = 1L;

    public VaultReleaseException(String message) {
        super(message);
    }

    public VaultReleaseException(String message, Throwable cause) {
        super(message, cause);
    }
}
