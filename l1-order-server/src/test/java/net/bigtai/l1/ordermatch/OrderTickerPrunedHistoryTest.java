package net.bigtai.l1.ordermatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.google.common.base.Stopwatch;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import net.bigtai.core.Block;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.layer1.service.OrderTickerService;
import net.bigtai.params.ReqCmd;
import net.bigtai.params.TestParams;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.ErrorResponse;
import net.bigtai.response.OrderTickerResponse;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.StoreService;
import net.bigtai.store.BlockStoreInterface;

/**
 * R10/R15/R20, Phase 3a: the order ticker time-series route reports
 * PRUNED_HISTORY for a time range below the floor (instead of silently
 * returning a shorter/empty series), while the latest ticker and retained
 * ranges keep their normal response and an unreadable floor defers.
 */
class OrderTickerPrunedHistoryTest {

    private static final Sha256Hash FLOOR_HASH = Sha256Hash.of("ticker-floor".getBytes());

    private static final class TestController extends OrderMatchDispatcherController {
        final AbstractResponse[] captured = new AbstractResponse[1];

        void wire(BlockStoreInterface store, OrderTickerService tickerService) throws Exception {
            ServerConfiguration configuration = new ServerConfiguration();
            configuration.setPermissioned(false);
            configuration.setServiceReady(true);
            StoreService storeService = mock(StoreService.class);
            when(storeService.getStore()).thenReturn(store);
            this.networkParameters = TestParams.get();
            this.serverConfiguration = configuration;
            this.storeService = storeService;
            Field field = OrderMatchDispatcherController.class
                    .getDeclaredField("orderTickerService");
            field.setAccessible(true);
            field.set(this, tickerService);
        }

        AbstractResponse dispatch(String body, BlockStoreInterface store) throws Exception {
            HttpServletRequest request = mock(HttpServletRequest.class);
            when(request.getRemoteAddr()).thenReturn("127.0.0.1");
            HttpServletResponse response = mock(HttpServletResponse.class);
            processDo(ReqCmd.getOrdersTicker.name(),
                    body.getBytes(StandardCharsets.UTF_8), response, request);
            assertNotNull(captured[0], "a response must be written");
            return captured[0];
        }

        @Override
        public void outPrintJSONString(HttpServletResponse response, AbstractResponse body,
                Stopwatch watch, String reqCmd) {
            captured[0] = body;
        }
    }

    private static byte[] floorBytes(long floor) {
        return ByteBuffer.allocate(8).putLong(floor).array();
    }

    private static void stubFloor(BlockStoreInterface store) throws Exception {
        when(store.getPosState(anyString(), anyString())).thenAnswer(inv -> {
            String service = inv.getArgument(0);
            String key = inv.getArgument(1);
            if ("prune".equals(service) && "blocks".equals(key)) {
                return floorBytes(100L);
            }
            return null;
        });
        TXReward reward = new TXReward(FLOOR_HASH, true, false, Sha256Hash.ZERO_HASH,
                null, 100L);
        when(store.getRewardConfirmedAtHeight(100L)).thenReturn(reward);
        when(store.getBlockEvaluationsByhashs(FLOOR_HASH)).thenReturn(
                BlockEvaluation.build(FLOOR_HASH, 1000L, 100L, 0L, 0L, 2L, true));
        Block block = new Block(TestParams.get());
        block.setTime(6_000_000_000L);
        when(store.get(FLOOR_HASH)).thenReturn(block);
    }

    @Test
    void belowFloorTickerTimeRangeIsPruned() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        stubFloor(store);
        TestController controller = new TestController();
        controller.wire(store, mock(OrderTickerService.class));
        AbstractResponse response = controller.dispatch(
                "{\"tokenids\":[\"t1\"],\"basetoken\":\"base\","
                        + "\"startDate\":5000000000000,\"endDate\":7000000000000}",
                store);
        assertEquals(ErrorResponse.PRUNED_HISTORY, response.getErrorcode());
        assertEquals("pruned history: order time range 5000000000..7000000000 "
                + "is below retained floor 100", response.getMessage());
        assertNotEquals(404, response.getErrorcode());
    }

    @Test
    void retainedTickerTimeRangeAndLatestTickerReturnNormal() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        stubFloor(store);
        OrderTickerService ticker = mock(OrderTickerService.class);
        OrderTickerResponse empty = OrderTickerResponse.createOrderRecordResponse(
                List.of(), Map.of());
        when(ticker.getTimeBetweenMatchingEvents(any(), any(), any(), any(), any()))
                .thenReturn(empty);
        when(ticker.getLastMatchingEvents(any(), any(), any())).thenReturn(empty);
        TestController controller = new TestController();
        controller.wire(store, ticker);

        AbstractResponse atFloor = controller.dispatch(
                "{\"tokenids\":[\"t1\"],\"basetoken\":\"base\","
                        + "\"startDate\":6000000000000,\"endDate\":7000000000000}",
                store);
        assertNotEquals(ErrorResponse.PRUNED_HISTORY, atFloor.getErrorcode());
        assertNotEquals(ErrorResponse.HISTORY_DEFERRED, atFloor.getErrorcode());

        AbstractResponse latest = controller.dispatch(
                "{\"tokenids\":[\"t1\"],\"basetoken\":\"base\",\"count\":1}", store);
        assertNotEquals(ErrorResponse.PRUNED_HISTORY, latest.getErrorcode());
        assertNotEquals(ErrorResponse.HISTORY_DEFERRED, latest.getErrorcode());
    }

    @Test
    void unreadableFloorDefersTickerRead() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(anyString(), anyString()))
                .thenThrow(new TransientCheckException("floor metadata unavailable"));
        TestController controller = new TestController();
        controller.wire(store, mock(OrderTickerService.class));
        AbstractResponse response = controller.dispatch(
                "{\"tokenids\":[\"t1\"],\"basetoken\":\"base\","
                        + "\"startDate\":6000000000000,\"endDate\":7000000000000}",
                store);
        assertEquals(ErrorResponse.HISTORY_DEFERRED, response.getErrorcode());
        assertEquals("history deferred: floor metadata unavailable", response.getMessage());
        assertNotEquals(ErrorResponse.PRUNED_HISTORY, response.getErrorcode());
    }
}
