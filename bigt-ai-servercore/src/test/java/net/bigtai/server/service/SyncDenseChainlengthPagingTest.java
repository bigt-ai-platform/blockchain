package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.TestParams;

/**
 * 2026-12-20 review item 17: when a single chainlength window exceeds the
 * server page cap, the client walks it with the composite cursor instead of
 * failing forever (the step cannot be halved below one).
 */
class SyncDenseChainlengthPagingTest {

    private final TestParams params = new TestParams();

    @Test
    void aShortPageDoesNotEndTheWalk() throws Exception {
        List<Block> ordered = new ArrayList<>();
        for (long height = 1; height <= 6; height++) {
            Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                    BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
            net.bigtai.core.Transaction rtx = new net.bigtai.core.Transaction(params);
            rtx.setData(new net.bigtai.core.RewardInfo(Sha256Hash.ZERO_HASH,
                    new java.util.HashSet<>(), 10L).toByteArray());
            block.addTransaction(rtx);
            block.setHeight(height);
            ordered.add(block);
        }
        SyncBlockService service = new SyncBlockService() {
            @Override
            List<Block> fetchChainRangePage(long start, long end, String peer, long afterHeight,
                    String afterHash, int limit) {
                List<Block> chunk = new ArrayList<>();
                for (Block block : ordered) {
                    boolean after = block.getHeight() > afterHeight
                            || (block.getHeight() == afterHeight && afterHash != null
                                    && block.getHash().toString().compareTo(afterHash) > 0)
                            || afterHash == null;
                    if (after) {
                        chunk.add(block); // ONE row per page, regardless of limit
                        break;
                    }
                }
                return chunk;
            }

            @Override
            int syncPageLimit() {
                return 2;
            }
        };

        List<Block> page = service.fetchChainRangePaged(10L, 10L, "peer");
        assertEquals(6, page.size(),
                "a byte-capped short page must not be mistaken for the end of the window");
    }

    @Test
    void aDenseChainlengthIsReadPageByPage() throws Exception {
        Map<String, Block> stored = new HashMap<>();
        for (long height = 1; height <= 6; height++) {
            Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                    BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
            net.bigtai.core.Transaction rtx = new net.bigtai.core.Transaction(params);
            rtx.setData(new net.bigtai.core.RewardInfo(Sha256Hash.ZERO_HASH,
                    new java.util.HashSet<>(), 10L).toByteArray());
            block.addTransaction(rtx);
            block.setHeight(height);
            stored.put(block.getHash().toString(), block);
        }
        List<Block> ordered = new ArrayList<>(stored.values());
        ordered.sort((a, b) -> Long.compare(a.getHeight(), b.getHeight()));

        List<String> cursors = new ArrayList<>();
        SyncBlockService service = new SyncBlockService() {
            @Override
            List<Block> fetchChainRangePage(long start, long end, String peer, long afterHeight,
                    String afterHash, int limit) {
                cursors.add(afterHeight + (afterHash == null ? "" : ":" + afterHash));
                List<Block> chunk = new ArrayList<>();
                for (Block block : ordered) {
                    boolean after = block.getHeight() > afterHeight
                            || (block.getHeight() == afterHeight && afterHash != null
                                    && block.getHash().toString().compareTo(afterHash) > 0)
                            || afterHash == null;
                    if (after && chunk.size() < limit) {
                        chunk.add(block);
                    }
                }
                return chunk;
            }

            @Override
            int syncPageLimit() {
                return 2;
            }
        };

        List<Block> page = service.fetchChainRangePaged(10L, 10L, "peer");

        assertEquals(6, page.size(), "all rows of the dense chainlength are returned");
        assertEquals(4, cursors.size(), "3 data pages plus the empty terminator");
    }
}
