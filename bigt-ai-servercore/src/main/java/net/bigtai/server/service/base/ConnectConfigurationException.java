package net.bigtai.server.service.base;

/**
 * A local node configuration error during block connect, not a verdict on the
 * block. The classic case is a stateful block type whose handler is missing or
 * does not implement {@code connect}: no amount of retrying can fix it, and
 * deferring the queue row forever hides a broken deployment.
 */
public class ConnectConfigurationException extends IllegalStateException {

    private static final long serialVersionUID = 1L;

    public ConnectConfigurationException(String message) {
        super(message);
    }

    public ConnectConfigurationException(String message, Throwable cause) {
        super(message, cause);
    }
}
