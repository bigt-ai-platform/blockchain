package net.bigtai.bridge.lightclient;

/** Deterministic rejection of a bridge light-client transition certificate. */
public class BridgeLightClientException extends Exception {
    public BridgeLightClientException(String message) {
        super(message);
    }

    public BridgeLightClientException(String message, Throwable cause) {
        super(message, cause);
    }
}
