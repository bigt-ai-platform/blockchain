package net.bigtangle.notify;

/** Bad notification request; carries the HTTP status the controller should return. */
public class NotificationException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final int status;

    public NotificationException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int getStatus() {
        return status;
    }
}
