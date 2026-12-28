package net.bigtai.exception;

/**
 * A read targeted history below the node's retained floor or a record whose
 * block bytes were pruned/blanked.
 *
 * <p>The message shape is deliberately canonical and contains no wall-clock
 * data: {@code pruned history: <kind> <target> is below retained floor <floor>}.
 * API/RPC layers translate this to a deterministic error code
 * ({@link net.bigtai.response.ErrorResponse#PRUNED_HISTORY}) instead of a
 * silent empty result. A transient inability to read the floor is a different
 * condition (defer) and must not be reported as pruned.</p>
 */
public class PrunedHistoryException extends Exception {

    private static final long serialVersionUID = 1L;

    public static final String MESSAGE_PREFIX = "pruned history: ";

    private final String kind;
    private final String target;
    private final long floorChainlength;

    public PrunedHistoryException(String kind, String target, long floorChainlength) {
        super(message(kind, target, floorChainlength));
        this.kind = kind;
        this.target = target;
        this.floorChainlength = floorChainlength;
    }

    public static String message(String kind, String target, long floorChainlength) {
        return MESSAGE_PREFIX + kind + " " + target + " is below retained floor "
                + floorChainlength;
    }

    public String kind() {
        return kind;
    }

    public String target() {
        return target;
    }

    public long floorChainlength() {
        return floorChainlength;
    }
}
