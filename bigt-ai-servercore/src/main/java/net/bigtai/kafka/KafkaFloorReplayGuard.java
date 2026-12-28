package net.bigtai.kafka;

import net.bigtai.core.Block;
import net.bigtai.exception.BlockStoreException;
import net.bigtai.server.service.schedule.BlockPruneService;
import net.bigtai.store.BlockStoreInterface;

/**
 * R9 Kafka/DB-floor alignment: deterministic pre-floor Kafka replay
 * suppression.
 *
 * <p>Kafka is a bounded transport, not an archive. After a node prunes block
 * bodies (or snapshot-imports above a floor), records still present in Kafka
 * below the persisted prune floor must be skipped by the consumer instead of
 * being replayed into a pruned store, where the missing predecessor/body would
 * either fail repeatedly or make the partition stall. The persisted floor is
 * read from the same {@code pos_state} record that advertises
 * {@code p2p.prunedBelow}; the suppression never deletes Kafka data and never
 * advances the DB floor on its own.</p>
 */
public final class KafkaFloorReplayGuard {

    private KafkaFloorReplayGuard() {
    }

    /**
     * True when {@code block} is strictly below the persisted prune floor and
     * must be treated as an already-superseded replay (the caller commits the
     * Kafka offset without storing or retrying the block).
     *
     * <p>{@code prunedChainLength <= 1} means no prune floor has been persisted
     * and nothing is suppressed. A block without a reward chainlength
     * ({@code < 0}) is never suppressed by a floor guess; it follows the
     * normal ingest path.</p>
     */
    public static boolean shouldSkip(Block block, long prunedChainLength) {
        if (block == null || prunedChainLength <= 1L) {
            return false;
        }
        long chainlength = block.getLastMiningRewardBlock();
        if (chainlength < 0L) {
            return false;
        }
        return chainlength < prunedChainLength;
    }

    /** Persisted prune floor chainlength (1 when no prune floor is stored). */
    public static long persistedFloor(BlockStoreInterface store) throws BlockStoreException {
        return BlockPruneService.prunedChainLength(store);
    }

    /**
     * Convenience for the Kafka ingest path: returns true when the store has a
     * persisted floor above the block's chainlength. Store errors are reported
     * as {@code false} so a transient DB failure never silently swallows a
     * block; the normal ingest/retry path then handles it.
     */
    public static boolean shouldSkipAgainstStore(Block block, BlockStoreInterface store) {
        if (block == null || store == null) {
            return false;
        }
        try {
            return shouldSkip(block, persistedFloor(store));
        } catch (Exception e) {
            return false;
        }
    }
}
