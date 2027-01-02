package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.base.handler.BlockConfirmationExtension;
import net.bigtai.server.service.base.handler.BlockConfirmationExtensionRegistry;
import net.bigtai.store.BlockStoreInterface;

/**
 * Wiring test for {@link BlockConfirmationExtensionRegistry}: an extension must
 * see every confirmed block regardless of its block type (that is the whole
 * point of the seam - a module whose state rides in the transaction data of an
 * ordinary TRANSFER block has no arm in the confirmation switch), must be able
 * to veto a block, and must be unwound through the same seam.
 */
class BlockConfirmationExtensionDispatchTest {

    private static final Sha256Hash BEACON =
            Sha256Hash.of("confirm-extension-beacon".getBytes());

    /** Records the calls it receives and optionally vetoes everything. */
    private static final class Recorder implements BlockConfirmationExtension {
        final List<String> calls = new ArrayList<>();
        final boolean veto;

        Recorder(boolean veto) {
            this.veto = veto;
        }

        @Override
        public boolean checkPreConfirm(ServiceBaseConfirmation base, BlockWrap block,
                long chainlength, BlockStoreInterface store) {
            calls.add("check:" + block.getBlockHash() + ":" + chainlength);
            return !veto;
        }

        @Override
        public void confirmBlock(ServiceBaseConfirmation base, BlockWrap block, boolean confirmation,
                long chainlength, BlockStoreInterface store) {
            calls.add("confirm:" + block.getBlockHash() + ":" + chainlength + ":" + confirmation);
        }
    }

    @AfterEach
    void tearDown() {
        BlockConfirmationExtensionRegistry.clear();
    }

    private ServiceVerifyReward service(NetworkParameters params) {
        return new ServiceVerifyReward(null, params, null, null) {
            @Override
            public void evictTransactionsAndBlockEva(Block block, BlockStoreInterface store) {
            }
        };
    }

    private BlockWrap transferBlock(NetworkParameters params, String tag) {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_TRANSFER.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setData(tag.getBytes());
        block.addTransaction(tx);
        return new BlockWrap(block,
                BlockEvaluation.build(block.getHash(), 0, -1, 0, 0, 0, false), params);
    }

    @Test
    void anExtensionSeesEveryConfirmedBlockType() throws Exception {
        NetworkParameters params = new TestParams();
        Recorder recorder = new Recorder(false);
        BlockConfirmationExtensionRegistry.register(recorder);
        // Idempotent registration: a second Spring context must not double it.
        BlockConfirmationExtensionRegistry.register(recorder);
        assertEquals(1, BlockConfirmationExtensionRegistry.extensions().size(),
                "registration is idempotent per implementation class");

        ServiceVerifyReward service = service(params);
        BlockWrap block = transferBlock(params, "social-record");
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        service.confirmBlocksSorted(store, 10, BEACON, Set.of(block), new HashSet<>());

        assertTrue(recorder.calls.contains("check:" + block.getBlockHash() + ":10"),
                "the pre-confirm check must see the block: " + recorder.calls);
        assertTrue(recorder.calls.contains("confirm:" + block.getBlockHash() + ":10:true"),
                "the extension must apply the block: " + recorder.calls);
    }

    @Test
    void aVetoRefusesTheBlockAndAppliesNothing() throws Exception {
        NetworkParameters params = new TestParams();
        Recorder recorder = new Recorder(true);
        BlockConfirmationExtensionRegistry.register(recorder);

        ServiceVerifyReward service = service(params);
        BlockWrap block = transferBlock(params, "vetoed-record");
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        service.confirmBlocksSorted(store, 10, BEACON, Set.of(block), new HashSet<>());

        assertFalse(recorder.calls.stream().anyMatch(c -> c.startsWith("confirm:")),
                "a vetoed block must not be applied: " + recorder.calls);
        verify(store).updateBlockEvaluationSolid(block.getBlockHash(), -1);
    }

    @Test
    void theSameExtensionIsCalledForTheUnwind() throws Exception {
        NetworkParameters params = new TestParams();
        Recorder recorder = new Recorder(false);
        BlockConfirmationExtensionRegistry.register(recorder);

        ServiceVerifyReward service = service(params);
        BlockWrap block = transferBlock(params, "unwound-record");
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        service.unconfirmBlocksSorted(store, Set.of(block), new HashSet<>());

        assertTrue(recorder.calls.contains("confirm:" + block.getBlockHash() + ":-1:false"),
                "the unwind must reach the extension: " + recorder.calls);
        verify(store, never()).updateBlockEvaluationSolid(block.getBlockHash(), -1);
    }
}
