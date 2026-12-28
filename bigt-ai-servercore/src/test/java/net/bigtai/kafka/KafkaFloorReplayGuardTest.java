package net.bigtai.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.ByteBuffer;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.store.BlockStoreInterface;

/** R9 pre-floor Kafka replay suppression tests. */
public class KafkaFloorReplayGuardTest {

    private static Block block(long chainlength) {
        Block b = mock(Block.class);
        when(b.getLastMiningRewardBlock()).thenReturn(chainlength);
        return b;
    }

    @Test
    void blocksBelowPersistedFloorAreSkipped() {
        assertTrue(KafkaFloorReplayGuard.shouldSkip(block(10), 11));
        assertTrue(KafkaFloorReplayGuard.shouldSkip(block(0), 2));
        assertFalse(KafkaFloorReplayGuard.shouldSkip(block(11), 11));
        assertFalse(KafkaFloorReplayGuard.shouldSkip(block(12), 11));
        // No floor persisted (1) or empty store: nothing suppressed.
        assertFalse(KafkaFloorReplayGuard.shouldSkip(block(0), 1));
        assertFalse(KafkaFloorReplayGuard.shouldSkip(block(0), 0));
        // Unknown block chainlength is never suppressed by a guess.
        assertFalse(KafkaFloorReplayGuard.shouldSkip(block(-1), 100));
        assertFalse(KafkaFloorReplayGuard.shouldSkip(null, 100));
    }

    @Test
    void persistedFloorIsReadFromPruneState() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState("prune", "blocks"))
                .thenReturn(ByteBuffer.allocate(8).putLong(500L).array());
        assertEquals(500L, KafkaFloorReplayGuard.persistedFloor(store));
        assertTrue(KafkaFloorReplayGuard.shouldSkipAgainstStore(block(499), store));
        assertFalse(KafkaFloorReplayGuard.shouldSkipAgainstStore(block(500), store));
    }

    @Test
    void absentPruneStateMeansNoSuppression() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(anyString(), anyString())).thenReturn(null);
        assertEquals(1L, KafkaFloorReplayGuard.persistedFloor(store));
        assertFalse(KafkaFloorReplayGuard.shouldSkipAgainstStore(block(0), store));
    }

    @Test
    void transientStoreFailureNeverSuppressesABlock() {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        try {
            when(store.getPosState(anyString(), anyString()))
                    .thenThrow(new RuntimeException("db down"));
        } catch (Exception ignored) {
            // mock setup only
        }
        assertFalse(KafkaFloorReplayGuard.shouldSkipAgainstStore(block(5), store));
        assertFalse(KafkaFloorReplayGuard.shouldSkipAgainstStore(block(5), null));
    }
}
