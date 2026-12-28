package net.bigtai.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicInteger;

import org.apache.kafka.streams.kstream.ForeachAction;
import org.apache.kafka.streams.kstream.KStream;
import org.apache.kafka.streams.processor.api.Processor;
import org.apache.kafka.streams.processor.api.ProcessorContext;
import org.apache.kafka.streams.processor.api.ProcessorSupplier;
import org.apache.kafka.streams.processor.api.Record;
import org.junit.jupiter.api.Test;

import net.bigtai.params.MainNetParams;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;

/**
 * Perimeter hardening (2026-12-22 consensus review): one oversized Kafka record
 * must be dropped by the handler before any parse/allocation work, and the
 * block retry buffer must stay inside both its entry-count and byte budgets.
 */
public class KafkaRecordBoundTest {

    @Test
    void recordBoundRejectsEmptyAndOversizedPayloads() {
        assertFalse(AbstractStreamHandler.recordWithinBound(null));
        assertFalse(AbstractStreamHandler.recordWithinBound(new byte[0]));
        assertTrue(AbstractStreamHandler.recordWithinBound(new byte[] { 1 }));
        assertTrue(AbstractStreamHandler.recordWithinBound(
                new byte[AbstractStreamHandler.MAX_KAFKA_RECORD_BYTES]));
        assertFalse(AbstractStreamHandler.recordWithinBound(
                new byte[AbstractStreamHandler.MAX_KAFKA_RECORD_BYTES + 1]));
    }

    @Test
    void everyChainTopicHandlerDropsAnOversizedRecordBeforeParsing() throws Exception {
        NetworkParameters params = TestParams.get();
        String key = params.getChainId() + ":oversized";
        byte[] oversized = new byte[AbstractStreamHandler.MAX_KAFKA_RECORD_BYTES + 1];

        BlockStreamHandler blocks = new BlockStreamHandler();
        blocks.networkParameters = params;
        feed(blocks, key, oversized);
        assertEquals(0, blocks.retryQueueSize(), "oversized block must not enter the retry buffer");

        TransactionStreamHandler txs = new TransactionStreamHandler();
        ((AbstractStreamHandler) txs).networkParameters = params;
        feed(txs, key, oversized);

        AttestationStreamHandler atts = new AttestationStreamHandler();
        atts.networkParameters = params;
        feed(atts, key, oversized);
    }

    @Test
    void retryQueueDropsOldestWithinTheByteBudget() throws Exception {
        BlockStreamHandler handler = new BlockStreamHandler(1_000L);
        handler.networkParameters = TestParams.get();
        Method enqueue = BlockStreamHandler.class.getDeclaredMethod(
                "enqueueRetry", String.class, byte[].class);
        enqueue.setAccessible(true);

        enqueue.invoke(handler, paramsKey(1), new byte[400]);
        enqueue.invoke(handler, paramsKey(2), new byte[400]);
        assertEquals(2, handler.retryQueueSize());
        assertEquals(800L, handler.retryQueueBytes());

        enqueue.invoke(handler, paramsKey(3), new byte[400]);
        assertEquals(2, handler.retryQueueSize(), "oldest entry is evicted to hold the byte budget");
        assertTrue(handler.retryQueueBytes() <= 1_000L,
                "retry queue bytes must never exceed the configured budget");

        enqueue.invoke(handler, paramsKey(4), new byte[1_001]);
        assertEquals(2, handler.retryQueueSize(), "single record above the budget is refused");
    }

    private static String paramsKey(int n) {
        return "key-" + n;
    }

    @SuppressWarnings("unchecked")
    private static void feed(AbstractStreamHandler handler, String key, byte[] payload) {
        KStream<String, byte[]> stream = mock(KStream.class);
        doAnswer(invocation -> {
            ForeachAction<String, byte[]> action = invocation.getArgument(0);
            action.apply(key, payload);
            return null;
        }).when(stream).foreach(any(ForeachAction.class));
        doAnswer(invocation -> {
            ProcessorSupplier<String, byte[], Void, Void> supplier = invocation.getArgument(0);
            Processor<String, byte[], Void, Void> processor = supplier.get();
            ProcessorContext<Void, Void> context = mock(ProcessorContext.class);
            org.mockito.Mockito.when(context.recordMetadata())
                    .thenReturn(java.util.Optional.empty());
            processor.init(context);
            processor.process(new Record<>(key, payload, 0L));
            return null;
        }).when(stream).process(any(ProcessorSupplier.class), any(String[].class));
        handler.process(stream);
    }
}
