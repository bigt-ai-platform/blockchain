package net.bigtai.server.service.base;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import net.bigtai.core.BlockType;

/**
 * Readiness signal for a local connect configuration problem (a stateful block
 * type without a working connect handler). Unlike a consensus/retryable block
 * failure, this state cannot resolve by retrying: the node must be redeployed
 * with the missing layer/handler. {@code /readiness} reports it as NOTOK so
 * the deployment is visible instead of the queue silently deferring forever.
 */
public final class ConnectConfigurationHealth {

    private static final Map<BlockType, String> FAILURES = new ConcurrentHashMap<>();

    private ConnectConfigurationHealth() {
    }

    /** Record that {@code type} cannot be connected on this node. */
    public static void report(BlockType type, String detail) {
        if (type == null) {
            return;
        }
        FAILURES.put(type, detail == null ? "missing connect handler" : detail);
    }

    /** Clear a previously reported failure after that type connects successfully. */
    public static void clear(BlockType type) {
        if (type != null) {
            FAILURES.remove(type);
        }
    }

    /** True while any block type has an unresolved connect configuration failure. */
    public static boolean hasFailures() {
        return !FAILURES.isEmpty();
    }

    /** Human-readable failure summary for logs and readiness details. */
    public static String summary() {
        if (FAILURES.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<BlockType, String> entry : FAILURES.entrySet()) {
            if (sb.length() > 0) {
                sb.append("; ");
            }
            sb.append(entry.getKey()).append(": ").append(entry.getValue());
        }
        return sb.toString();
    }

    /** Test hook: reset the process-wide signal. */
    public static void clearAllForTests() {
        FAILURES.clear();
    }
}
