package net.bigtai.server.remote;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.SlotData;
import net.bigtai.core.SlotDataCodec;
import net.bigtai.core.TXReward;
import net.bigtai.response.GetTXRewardListResponse;

/**
 * Finds confirmed epoch-start beacons in the L1 reward chain after a given
 * confirmed reward-chain position.
 *
 * <p>The node exposes the confirmed reward chain through
 * {@code getAllConfirmedReward}, ordered by {@code (chainlength, blockhash)}
 * and paged by offset. The drill uses a binary search to skip to the first row
 * after the baseline chainlength, then batch-fetches only the new beacon
 * blocks and checks their {@code SlotData} for the epoch-start slot
 * ({@code slot % slotsPerEpoch == 0}).</p>
 */
final class L1EpochStartScan {

    static final int PAGE_LIMIT = 200;
    static final int BLOCK_BATCH_LIMIT = 200;
    private static final long MAX_SCAN_ROWS = 10_000L;

    interface RewardPageFetcher {
        GetTXRewardListResponse fetch(int offset, int count) throws Exception;
    }

    interface BlockBatchFetcher {
        List<Block> fetch(List<String> blockHashes) throws Exception;
    }

    private L1EpochStartScan() {
    }

    /**
     * Returns the highest confirmed epoch-start beacon chainlength in
     * {@code (afterChainLength, upToChainLength]}, or -1 when none is found.
     */
    static long latestConfirmedEpochStartAfter(long afterChainLength,
            long upToChainLength, long slotsPerEpoch, RewardPageFetcher rewards,
            BlockBatchFetcher blocks) throws Exception {
        if (slotsPerEpoch <= 0) {
            throw new IllegalArgumentException("slotsPerEpoch must be positive: " + slotsPerEpoch);
        }
        if (upToChainLength <= afterChainLength) {
            return -1L;
        }
        int startOffset = lowerBoundAfter(rewards, afterChainLength, upToChainLength);
        Map<String, Long> candidateChainLengths = new HashMap<>();
        List<String> candidateHashes = new ArrayList<>();
        int offset = startOffset;
        while (true) {
            GetTXRewardListResponse page = rewards.fetch(offset, PAGE_LIMIT);
            List<TXReward> rows = page == null ? null : page.getTxReward();
            if (rows == null || rows.isEmpty()) {
                break;
            }
            boolean passedCeiling = false;
            for (TXReward row : rows) {
                if (row == null || row.getBlockHash() == null) {
                    continue;
                }
                long chainLength = row.getChainLength();
                if (chainLength <= afterChainLength) {
                    continue;
                }
                if (chainLength > upToChainLength) {
                    passedCeiling = true;
                    break;
                }
                String hash = row.getBlockHash().toString();
                if (candidateChainLengths.putIfAbsent(hash, chainLength) == null) {
                    candidateHashes.add(hash);
                    if (candidateHashes.size() > MAX_SCAN_ROWS) {
                        throw new IllegalStateException("L1 epoch-start scan exceeded "
                                + MAX_SCAN_ROWS + " confirmed reward rows after chainlength "
                                + afterChainLength);
                    }
                }
            }
            if (passedCeiling) {
                break;
            }
            int nextOffset = nextOffset(page, offset, rows.size());
            if (nextOffset <= offset) {
                break;
            }
            offset = nextOffset;
        }

        long latestEpochStart = -1L;
        for (int from = 0; from < candidateHashes.size(); from += BLOCK_BATCH_LIMIT) {
            List<String> batch = candidateHashes.subList(from,
                    Math.min(candidateHashes.size(), from + BLOCK_BATCH_LIMIT));
            List<Block> fetched = blocks.fetch(new ArrayList<>(batch));
            if (fetched == null) {
                continue;
            }
            for (Block block : fetched) {
                if (block == null || block.getBlockType() != BlockType.BLOCKTYPE_BEACON) {
                    continue;
                }
                Long chainLength = candidateChainLengths.get(block.getHash().toString());
                if (chainLength == null) {
                    continue;
                }
                SlotData slotData = SlotDataCodec.of(block);
                if (slotData != null && slotData.getSlot() >= 0
                        && slotData.getSlot() % slotsPerEpoch == 0) {
                    latestEpochStart = Math.max(latestEpochStart, chainLength);
                }
            }
        }
        return latestEpochStart;
    }

    /**
     * First reward-chain row with {@code chainlength > afterChainLength}.
     * Confirmed reward rows have one unique ascending chainlength, so the
     * predicate is monotonic; a missing row answers "past the target".
     */
    private static int lowerBoundAfter(RewardPageFetcher rewards, long afterChainLength,
            long upToChainLength) throws Exception {
        long lo = 0L;
        long hi = Math.min((long) Integer.MAX_VALUE - 1L,
                Math.max(1L, upToChainLength + 2L));
        while (lo < hi) {
            long mid = lo + (hi - lo) / 2L;
            TXReward row = firstRow(rewards.fetch((int) mid, 1));
            if (row != null && row.getChainLength() <= afterChainLength) {
                lo = mid + 1L;
            } else {
                hi = mid;
            }
        }
        return (int) lo;
    }

    private static TXReward firstRow(GetTXRewardListResponse page) {
        if (page == null || page.getTxReward() == null || page.getTxReward().isEmpty()) {
            return null;
        }
        return page.getTxReward().get(0);
    }

    private static int nextOffset(GetTXRewardListResponse page, int offset, int rowsReturned) {
        Long next = page.getNextOffset();
        if (next != null && next > offset) {
            return next.intValue();
        }
        if (Boolean.TRUE.equals(page.getHasMore()) && rowsReturned > 0) {
            return offset + rowsReturned;
        }
        return -1;
    }
}
