package net.bigtangle.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.apache.kafka.common.errors.DisconnectException;
import org.apache.kafka.common.errors.RebalanceInProgressException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.streams.errors.StreamsUncaughtExceptionHandler;
import org.apache.kafka.streams.errors.TaskMigratedException;
import org.junit.jupiter.api.Test;

/**
 * A dead Kafka stream thread used to be logged and never replaced, so a node
 * that hit one task timeout (a catch-up batch of multi-MB PQ blocks outliving
 * the poll interval) silently consumed nothing on that topic for the life of
 * the JVM. These are the classes that must be replaced rather than shut down.
 */
class StreamFailureResponseTest {

    @Test
    void recoverableFailuresReplaceTheStreamThread() {
        assertEquals(StreamsUncaughtExceptionHandler.StreamThreadExceptionResponse.REPLACE_THREAD,
                AbstractStreamHandler.streamFailureResponse(new TaskMigratedException("task timeout")));
        assertEquals(StreamsUncaughtExceptionHandler.StreamThreadExceptionResponse.REPLACE_THREAD,
                AbstractStreamHandler.streamFailureResponse(new TimeoutException("commit timed out")));
        assertEquals(StreamsUncaughtExceptionHandler.StreamThreadExceptionResponse.REPLACE_THREAD,
                AbstractStreamHandler.streamFailureResponse(new RebalanceInProgressException()));
        assertEquals(StreamsUncaughtExceptionHandler.StreamThreadExceptionResponse.REPLACE_THREAD,
                AbstractStreamHandler.streamFailureResponse(new DisconnectException("broker went away")));
        // Kafka wraps them: the cause chain decides.
        assertEquals(StreamsUncaughtExceptionHandler.StreamThreadExceptionResponse.REPLACE_THREAD,
                AbstractStreamHandler.streamFailureResponse(
                        new IllegalStateException("processing failed", new TaskMigratedException("wrapped"))));
    }

    @Test
    void fatalFailuresShutTheClientDown() {
        assertEquals(StreamsUncaughtExceptionHandler.StreamThreadExceptionResponse.SHUTDOWN_CLIENT,
                AbstractStreamHandler.streamFailureResponse(new IllegalArgumentException("bad topology")));
        assertEquals(StreamsUncaughtExceptionHandler.StreamThreadExceptionResponse.SHUTDOWN_CLIENT,
                AbstractStreamHandler.streamFailureResponse(
                        new IllegalStateException("topology", new IllegalArgumentException("serde"))));
    }
}
