package net.bigtai.server.service.base;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.TestParams;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.service.base.handler.BlockTypeHandler;
import net.bigtai.store.BlockStoreInterface;

/**
 * The production pre-confirm veto branch must amend the persisted settlement
 * set itself. A unit test calling settlementReferenceVetoed directly would not
 * protect the wiring.
 */
class SettlementVetoConfirmationTest {

    private static final class Params extends TestParams {
        @Override
        public boolean orderSettlementChain() {
            return true;
        }
    }

    private static final class VetoHandler implements BlockTypeHandler {
        @Override
        public boolean checkPreConfirm(net.bigtai.server.service.base.handler.SolidityContext ctx) {
            return false;
        }
    }

    private ServiceBaseConfirmation unconfirmService(NetworkParameters params, RuntimeException failure) {
        return new ServiceBaseConfirmation(null, params, null, null) {
            @Override
            protected void confirm(BlockWrap blockWrap, HashSet<Sha256Hash> traversedBlockHashes, long chainlength,
                    boolean confirmation, BlockStoreInterface store) {
                throw failure;
            }

            @Override
            protected void connectTypeSpecificUTXOs(Block block, BlockStoreInterface blockStore) {
            }

            @Override
            protected void connectUTXOs(Block block, BlockStoreInterface blockStore) {
            }

            @Override
            protected void connectUTXOs(Block block, java.util.List<Transaction> transactions,
                    BlockStoreInterface blockStore) {
            }

            @Override
            public void calculateBlockOrderMatchingResult(Block block, BlockStoreInterface blockStore) {
            }
        };
    }

    @Test
    void unconfirmPropagatesAnL1RollbackDependency() throws Exception {
        // An L1 prediction rollback that cannot read one of its dependencies
        // must keep the block queued: it was abandoned halfway.
        ServiceBaseConfirmation service = unconfirmService(new Params(),
                new net.bigtai.exception.VerificationException.L1RollbackDependencyException("not readable yet"));
        org.junit.jupiter.api.Assertions.assertThrows(
                net.bigtai.exception.VerificationException.L1RollbackDependencyException.class,
                () -> service.unconfirm(mock(BlockWrap.class), new HashSet<>(), -1, mock(BlockStoreInterface.class)));
    }

    @Test
    void unconfirmKeepsTheHistoricalL0ToleranceForPlainMissingDependencies() throws Exception {
        // L0 unwinds have always tolerated a plain missing dependency (the
        // block may simply be out of order in this pass); the L1-specific
        // failure must not change that.
        ServiceBaseConfirmation service = unconfirmService(new Params(),
                new net.bigtai.exception.VerificationException.MissingDependencyException("out of order"));
        service.unconfirm(mock(BlockWrap.class), new HashSet<>(), -1, mock(BlockStoreInterface.class));
    }

    @Test
    void aPreConfirmVetoRemovesTheBlockFromThePersistedSet() throws Exception {
        NetworkParameters params = new Params();
        ServiceVerifyReward service = new ServiceVerifyReward(null, params, null, null) {
            @Override
            public void evictTransactionsAndBlockEva(Block block, BlockStoreInterface store) {
            }
        };
        service.handlerRegistry().register(BlockType.BLOCKTYPE_USERDATA, new VetoHandler());

        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_USERDATA.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setData("vetoed".getBytes(StandardCharsets.UTF_8));
        block.addTransaction(tx);
        Sha256Hash vetoed = block.getHash();
        Sha256Hash keep = Sha256Hash.of("keep".getBytes(StandardCharsets.UTF_8));
        Sha256Hash beacon = Sha256Hash.of("beacon".getBytes(StandardCharsets.UTF_8));

        Map<String, byte[]> pos = new HashMap<>();
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        doAnswer(invocation -> {
            pos.put(invocation.getArgument(0) + "/" + invocation.getArgument(1), invocation.getArgument(2));
            return null;
        }).when(store).savePosState(any(), any(), any());
        when(store.getPosState(any(), any()))
                .thenAnswer(invocation -> pos.get(invocation.getArgument(0) + "/" + invocation.getArgument(1)));

        service.recordSettlementReferences(beacon, Set.of(vetoed, keep), store);
        service.beginSettlement(beacon);
        BlockWrap wrap = new BlockWrap(block,
                BlockEvaluation.build(vetoed, 0, -1, 0, 0, 0, false), params);
        service.confirmBlocksSorted(store, 10, Set.of(wrap), new HashSet<>());
        service.endSettlement();
        service.clearSettlementReferences(beacon);

        assertNull(service.settlementReferences(beacon), "in-memory context is gone");
        assertEquals(Set.of(keep), service.settlementReferences(beacon, store),
                "the production veto branch removed the block from the persisted set");
    }
}
