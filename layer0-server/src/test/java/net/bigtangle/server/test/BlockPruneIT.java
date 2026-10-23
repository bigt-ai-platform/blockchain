package net.bigtangle.server.test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.bigtangle.core.Block;
import net.bigtangle.core.BlockType;
import net.bigtangle.core.UtilGeneseBlock;
import net.bigtangle.response.GetTXRewardResponse;
import net.bigtangle.server.service.schedule.BlockPruneService;
import net.bigtangle.store.BlockStoreInterface;

/** fullpruned mode: old finalized TRANSFER/BEACON bytes are blanked, metadata stays. */
public class BlockPruneIT extends AbstractIntegrationTest {

    private BlockStoreInterface store;
    private String savedMode;
    private long time = System.currentTimeMillis() / 1000;

    @Override
    @BeforeEach
    public void setUp() throws Exception {
        super.setUp();
        store = storeService.getStore();
        savedMode = serverConfiguration.getServermode();
    }

    @AfterEach
    public void restoreMode() throws Exception {
        serverConfiguration.setServermode(savedMode);
        store.close();
    }

    private Block stored(BlockType type, long chainlength, boolean confirmed) throws Exception {
        Block genesis = UtilGeneseBlock.createGenesis(networkParameters);
        Block b = Block.createBlock(networkParameters, genesis, genesis);
        b.setBlockType(type);
        b.setTime(++time);
        store.put(b);
        store.updateBlockEvaluationChainlength(b.getHash(), chainlength);
        store.updateBlockEvaluationConfirmed(b.getHash(), confirmed);
        return b;
    }

    @Test
    public void prunesOnlyOldConfirmedTransferAndBeaconBytes() throws Exception {
        Block transfer = stored(BlockType.BLOCKTYPE_TRANSFER, 5, true);
        Block beacon = stored(BlockType.BLOCKTYPE_BEACON, 6, true);
        Block stake = stored(BlockType.BLOCKTYPE_STAKE, 5, true);
        Block unconfirmed = stored(BlockType.BLOCKTYPE_TRANSFER, 5, false);
        Block recent = stored(BlockType.BLOCKTYPE_TRANSFER, 50, true);

        assertEquals(40, BlockPruneService.pruneStep(store, 60, 20));
        assertEquals(40, BlockPruneService.prunedChainLength(store));

        for (Block b : List.of(transfer, beacon)) {
            assertTrue(store.isBlockPruned(b.getHash()));
            assertNull(store.get(b.getHash()));
            assertNull(store.getByte(b.getHash()));
            assertNull(store.getBlockWrap(b.getHash()));
            assertTrue(store.getBlockEvaluationsByhashs(b.getHash()).isConfirmed(), "metadata must survive");
        }
        for (Block b : List.of(stake, unconfirmed, recent)) {
            assertFalse(store.isBlockPruned(b.getHash()));
            assertNotNull(store.get(b.getHash()));
        }
        for (byte[] raw : store.blocksFromChainLength(1, 60)) {
            assertTrue(raw.length > 0, "pruned rows must not be served");
        }

        assertEquals(40, BlockPruneService.pruneStep(store, 60, 20), "no progress until finality advances");
    }

    @Test
    public void advertisesPrunedChainLengthAndIgnoresReceivedPrunedBlock() throws Exception {
        assertNull(blockService.getMaxConfirmedReward(store).getPrunedChainLength(), "full history by default");

        Block transfer = stored(BlockType.BLOCKTYPE_TRANSFER, 5, true);
        BlockPruneService.pruneStep(store, 60, 20);
        GetTXRewardResponse advertised = blockService.getMaxConfirmedReward(store);
        assertEquals(40L, advertised.getPrunedChainLength());

        serverConfiguration.setServermode("Fullpruned");
        assertFalse(blockGraph.addNonChain(transfer, true, store));
        assertTrue(store.isBlockPruned(transfer.getHash()), "re-received block must not be reconnected");
    }
}
