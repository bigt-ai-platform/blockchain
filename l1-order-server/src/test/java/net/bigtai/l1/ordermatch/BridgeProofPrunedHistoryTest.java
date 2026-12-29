package net.bigtai.l1.ordermatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import com.google.common.base.Stopwatch;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import net.bigtai.core.BlockEvaluation;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.params.ReqCmd;
import net.bigtai.params.TestParams;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.ErrorResponse;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.StoreService;
import net.bigtai.store.BlockStoreInterface;

/**
 * R10/R15/R20, Phase 3a: the L1-order bridge-proof read route returns the
 * deterministic PRUNED_HISTORY / HISTORY_DEFERRED errors for below-floor
 * epoch or lock-block selectors instead of collapsing them into a 404.
 */
class BridgeProofPrunedHistoryTest {

    private static final Sha256Hash FLOOR_HASH = Sha256Hash.of("bridge-floor".getBytes());

    private static final class TestController extends OrderMatchDispatcherController {
        final AbstractResponse[] captured = new AbstractResponse[1];

        void wire(BlockStoreInterface store) throws Exception {
            ServerConfiguration configuration = new ServerConfiguration();
            configuration.setPermissioned(false);
            configuration.setServiceReady(true);
            StoreService storeService = mock(StoreService.class);
            when(storeService.getStore()).thenReturn(store);
            this.networkParameters = TestParams.get();
            this.serverConfiguration = configuration;
            this.storeService = storeService;
        }

        AbstractResponse dispatch(String body, BlockStoreInterface store) throws Exception {
            HttpServletRequest request = mock(HttpServletRequest.class);
            when(request.getRemoteAddr()).thenReturn("127.0.0.1");
            HttpServletResponse response = mock(HttpServletResponse.class);
            processDo(ReqCmd.getBridgeProof.name(),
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
    }

    @Test
    void belowFloorLockBlockIsPrunedNot404() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        stubFloor(store);
        Sha256Hash oldLock = Sha256Hash.of("old-lock".getBytes());
        when(store.getBlockEvaluationsByhashs(oldLock)).thenReturn(
                BlockEvaluation.build(oldLock, 50L, 50L, 0L, 0L, 2L, true));
        TestController controller = new TestController();
        controller.wire(store);
        AbstractResponse response = controller.dispatch(
                "{\"fromEpoch\":0,\"targetEpoch\":0,\"lockBlockHash\":\"" + oldLock + "\"}",
                store);
        assertEquals(ErrorResponse.PRUNED_HISTORY, response.getErrorcode());
        assertEquals("pruned history: block " + oldLock + " is below retained floor 100",
                response.getMessage());
        assertNotEquals(404, response.getErrorcode());
    }

    @Test
    void belowFloorTargetEpochIsPruned() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        stubFloor(store);
        Sha256Hash atFloorLock = Sha256Hash.of("floor-lock".getBytes());
        when(store.getBlockEvaluationsByhashs(atFloorLock)).thenReturn(
                BlockEvaluation.build(atFloorLock, 100L, 100L, 0L, 0L, 2L, true));
        long slots = TestParams.get().getSlotsPerEpoch();
        long epoch = Math.max(1L, (100L - 1L) / slots);
        TestController controller = new TestController();
        controller.wire(store);
        AbstractResponse response = controller.dispatch(
                "{\"fromEpoch\":0,\"targetEpoch\":" + epoch + ",\"lockBlockHash\":\""
                        + atFloorLock + "\"}",
                store);
        assertEquals(ErrorResponse.PRUNED_HISTORY, response.getErrorcode());
        assertEquals("pruned history: bridge epoch " + epoch
                + " is below retained floor 100", response.getMessage());
    }

    @Test
    void atFloorLockBlockWithUnavailableProofStaysNormal404() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        stubFloor(store);
        Sha256Hash atFloorLock = Sha256Hash.of("floor-lock-2".getBytes());
        when(store.getBlockEvaluationsByhashs(atFloorLock)).thenReturn(
                BlockEvaluation.build(atFloorLock, 100L, 100L, 0L, 0L, 2L, true));
        long slots = TestParams.get().getSlotsPerEpoch();
        long epoch = 100L / slots + (100L % slots == 0 ? 0L : 1L);
        TestController controller = new TestController();
        controller.wire(store);
        AbstractResponse response = controller.dispatch(
                "{\"fromEpoch\":0,\"targetEpoch\":" + epoch + ",\"lockBlockHash\":\""
                        + atFloorLock + "\"}",
                store);
        assertEquals(404, response.getErrorcode());
        assertNotEquals(ErrorResponse.PRUNED_HISTORY, response.getErrorcode());
        assertNotEquals(ErrorResponse.HISTORY_DEFERRED, response.getErrorcode());
    }

    @Test
    void unreadableFloorDefersBridgeProof() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getPosState(anyString(), anyString()))
                .thenThrow(new TransientCheckException("floor metadata unavailable"));
        Sha256Hash lock = Sha256Hash.of("defer-lock".getBytes());
        TestController controller = new TestController();
        controller.wire(store);
        AbstractResponse response = controller.dispatch(
                "{\"fromEpoch\":0,\"targetEpoch\":0,\"lockBlockHash\":\"" + lock + "\"}",
                store);
        assertEquals(ErrorResponse.HISTORY_DEFERRED, response.getErrorcode());
        assertEquals("history deferred: floor metadata unavailable", response.getMessage());
    }
}
