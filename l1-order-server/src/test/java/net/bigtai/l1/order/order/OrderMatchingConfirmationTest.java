package net.bigtai.l1.order.order;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.BlockType;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.layer1.params.OrderMatchL1TestParams;
import net.bigtai.params.NetworkParameters;
import net.bigtai.server.core.BlockWrap;
import net.bigtai.server.data.OrderMatchingResult;
import net.bigtai.server.service.base.ServiceBaseOrder;
import net.bigtai.l1.order.store.OrderBlockStore;
import net.bigtai.store.BlockStoreInterface;

/**
 * Unconfirmation must undo the beacon's persisted settlement before it
 * regenerates the match. Otherwise rows this same beacon marked spent look
 * like an earlier beacon's settlement and the matcher skips them.
 */
class OrderMatchingConfirmationTest {

    private final NetworkParameters params = new OrderMatchL1TestParams();

    private static class TestService extends ServiceBaseOrder {
        TestService(NetworkParameters params) {
            super(null, params, null, null);
        }

        @Override
        protected void connectTypeSpecificUTXOs(Block block, BlockStoreInterface store) {
        }

        @Override
        protected void connectUTXOs(Block block, BlockStoreInterface store) {
        }

        @Override
        protected void connectUTXOs(Block block, List<Transaction> transactions, BlockStoreInterface store) {
        }

        @Override
        public void calculateBlockOrderMatchingResult(Block block, BlockStoreInterface store) {
        }
    }

    @Test
    void rollbackDependencyAfterClearingSpendsIsRetryableL1() throws Exception {
        Block beacon = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        BlockWrap wrap = new BlockWrap(beacon, BlockEvaluation.build(beacon.getHash(), 1, 1, 0, 0, 2, true), params);
        OrderBlockStore store = mock(OrderBlockStore.class);

        TestService service = new TestService(params) {
            @Override
            public OrderMatchingResult generateOrderMatching(Block block, BlockStoreInterface s) {
                throw new net.bigtai.exception.VerificationException.MissingDependencyException("missing cancel target");
            }
        };

        assertThrows(net.bigtai.exception.VerificationException.L1RollbackDependencyException.class,
                () -> new OrderMatchingConfirmation().confirmOrderMatching(service, wrap, false, store),
                "the unwind must abort retryably after clearing spend records");
        verify(store).clearOrderSettlementBySpender(beacon.getHash());
    }

    @Test
    void unconfirmationClearsTheBeaconsSpendBeforeRegeneratingTheMatch() throws Exception {
        Block beacon = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        BlockWrap wrap = new BlockWrap(beacon, BlockEvaluation.build(beacon.getHash(), 1, 1, 0, 0, 2, true), params);
        OrderBlockStore store = mock(OrderBlockStore.class);
        AtomicBoolean cleared = new AtomicBoolean();
        when(store.clearOrderSettlementBySpender(beacon.getHash())).thenAnswer(invocation -> {
            cleared.set(true);
            return 1;
        });

        OrderMatchingResult result = new OrderMatchingResult(Set.of(), new Transaction(params), List.of(),
                java.util.Map.of());
        TestService service = new TestService(params) {
            @Override
            public OrderMatchingResult generateOrderMatching(Block block, BlockStoreInterface s) {
                assertTrue(cleared.get(), "the beacon's spend is cleared before the match is regenerated");
                return result;
            }
        };

        new OrderMatchingConfirmation().confirmOrderMatching(service, wrap, false, store);

        verify(store).clearOrderSettlementBySpender(beacon.getHash());
    }
}
