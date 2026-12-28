package net.bigtai.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Optional;

import org.junit.jupiter.api.Test;

import net.bigtai.params.NetworkParameters;
import net.bigtai.server.service.BlockService;
import net.bigtai.store.KafkaFloorOffsetMarker;
import net.bigtai.store.KafkaFloorOffsetTracker;

/** R9 binding from BlockStreamHandler ingest and retry buffer to the floor resolver. */
class BlockStreamHandlerFloorOffsetTest {

    @Test
    void ingestAndRetryPreservePartitionOffsetAndFeedTheResolver() {
        KafkaFloorOffsetTracker tracker = new KafkaFloorOffsetTracker();
        BlockService blockService = mock(BlockService.class);
        when(blockService.addConnectedFromKafka(any(), any(), anyInt(), anyLong()))
                .thenReturn(Optional.empty());

        NetworkParameters params = mock(NetworkParameters.class);
        when(params.getChainId()).thenReturn("test-chain");

        BlockStreamHandler handler = new BlockStreamHandler(1024L * 1024L);
        handler.blockService = blockService;
        handler.networkParameters = params;
        handler.setFloorOffsetTracker(tracker);
        handler.chainlengthObserverParser = bytes -> 500L;

        byte[] bytes = new byte[] { 1, 2, 3, 4 };
        handler.handleRecord("test-chain:payload-key", bytes, 3, 777L);

        // The failed ingest went to the retry buffer WITH its source partition/offset.
        assertEquals(1, handler.retryQueueSize());
        BlockStreamHandler.RetryPosition pos = handler.retryPositions().get(0);
        assertEquals(3, pos.partition());
        assertEquals(777L, pos.offset());
        verify(blockService).addConnectedFromKafka(any(byte[].class),
                eq(bytes), eq(3), eq(777L));

        // The same position was observed against its block chainlength.
        KafkaFloorOffsetMarker.OffsetBindings bindings = tracker.resolveForChainlength(500L);
        assertEquals(1, bindings.offsets().size());
        assertEquals(777L, bindings.offsetFor(3));
        assertTrue(tracker.resolveForChainlength(499L).isEmpty(),
                "no observation below the floor chainlength -> unbound fallback");

        // A second partition merges into the resolved floor mapping.
        handler.chainlengthObserverParser = b -> 450L;
        handler.handleRecord("test-chain:payload-key-2", bytes, 0, 12L);
        KafkaFloorOffsetMarker.OffsetBindings merged = tracker.resolveForChainlength(500L);
        assertEquals(2, merged.offsets().size());
        assertEquals(12L, merged.offsetFor(0));
        assertEquals(777L, merged.offsetFor(3));
    }
}
