package net.bigtai.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

import org.junit.jupiter.api.Test;

import com.google.common.base.Stopwatch;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import net.bigtai.core.Sha256Hash;
import net.bigtai.params.ReqCmd;
import net.bigtai.params.TestParams;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.ErrorResponse;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.BlockService;
import net.bigtai.server.service.StoreService;
import net.bigtai.store.BlockStoreInterface;

/**
 * R10/Phase 3a: representative REST routes return the deterministic
 * PRUNED_HISTORY error (never an empty/404 result) for below-floor reads,
 * while defer and ordinary not-found remain distinct.
 */
class PrunedHistoryControllerErrorTest {

    private static byte[] floorBytes(long floor) {
        return ByteBuffer.allocate(8).putLong(floor).array();
    }

    private static byte[] json(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }

    private static final class Harness {
        final BlockStoreInterface store = mock(BlockStoreInterface.class);
        final BlockService blockService = mock(BlockService.class);
        final AbstractResponse[] captured = new AbstractResponse[1];
        final BaseDispatcherController controller;
        final HttpServletResponse response = mock(HttpServletResponse.class);
        final HttpServletRequest request = mock(HttpServletRequest.class);

        Harness() throws Exception {
            ServerConfiguration configuration = new ServerConfiguration();
            configuration.setPermissioned(false);
            configuration.setServiceReady(true);
            StoreService storeService = mock(StoreService.class);
            when(storeService.getStore()).thenReturn(store);
            when(request.getRemoteAddr()).thenReturn("127.0.0.1");

            controller = new BaseDispatcherController() {
                @Override
                protected String getChainName() {
                    return "test";
                }

                @Override
                protected boolean handleLayerSpecific(ReqCmd reqCmd, byte[] bodyByte,
                        HttpServletResponse httpServletResponse, Stopwatch watch,
                        BlockStoreInterface blockStore, String reqCmdName) {
                    return false;
                }

                @Override
                public void outPrintJSONString(HttpServletResponse response, AbstractResponse body,
                        Stopwatch watch, String reqCmd) {
                    captured[0] = body;
                }
            };
            controller.networkParameters = TestParams.get();
            controller.serverConfiguration = configuration;
            controller.storeService = storeService;
            controller.blockService = blockService;
        }

        AbstractResponse dispatch(ReqCmd command, String body) throws Exception {
            controller.processDo(command.name(), json(body), response, request);
            assertNotNull(captured[0], "a response must be written");
            return captured[0];
        }
    }

    private static Harness withFloor(long floor) throws Exception {
        Harness harness = new Harness();
        when(harness.store.getPosState(anyString(), anyString())).thenAnswer(inv -> {
            String service = inv.getArgument(0);
            String key = inv.getArgument(1);
            if ("prune".equals(service) && "blocks".equals(key)) {
                return floorBytes(floor);
            }
            return null;
        });
        return harness;
    }

    @Test
    void getBlockByHashOnPrunedRecordReturnsDeterministicError() throws Exception {
        Harness harness = withFloor(100L);
        Sha256Hash hash = Sha256Hash.of("pruned-block".getBytes());
        when(harness.store.isBlockPruned(hash)).thenReturn(true);

        AbstractResponse response = harness.dispatch(ReqCmd.getBlockByHash,
                "{\"hashHex\":\"" + hash + "\"}");
        assertEquals(ErrorResponse.PRUNED_HISTORY, response.getErrorcode());
        assertEquals("pruned history: block " + hash + " is below retained floor 100",
                response.getMessage());
        assertNotEquals(404, response.getErrorcode());
    }

    @Test
    void blocksFromChainLengthBelowFloorReturnsDeterministicError() throws Exception {
        Harness harness = withFloor(100L);
        AbstractResponse response = harness.dispatch(ReqCmd.blocksFromChainLength,
                "{\"start\":\"0\",\"end\":\"50\"}");
        assertEquals(ErrorResponse.PRUNED_HISTORY, response.getErrorcode());
        assertEquals("pruned history: blocks range 0..50 is below retained floor 100",
                response.getMessage());
    }

    @Test
    void getBlocksByHashListWithPrunedHashDoesNotSilentlySkip() throws Exception {
        Harness harness = withFloor(100L);
        Sha256Hash hash = Sha256Hash.of("pruned-list".getBytes());
        when(harness.store.isBlockPruned(hash)).thenReturn(true);
        AbstractResponse response = harness.dispatch(ReqCmd.getBlocksByHashList,
                "{\"hashHexs\":[\"" + hash + "\"]}");
        assertEquals(ErrorResponse.PRUNED_HISTORY, response.getErrorcode());
        assertEquals("pruned history: block " + hash + " is below retained floor 100",
                response.getMessage());
    }

    @Test
    void getOutputDetailOnPrunedBlockReturnsDeterministicError() throws Exception {
        Harness harness = withFloor(100L);
        Sha256Hash hash = Sha256Hash.of("pruned-output".getBytes());
        when(harness.store.getOutputsWithHexStr(any(byte[].class), anyLong())).thenReturn(null);
        when(harness.store.isBlockPruned(hash)).thenReturn(true);
        AbstractResponse response = harness.dispatch(ReqCmd.getOutputDetail,
                "{\"hex\":\"" + hash + ":0\"}");
        assertEquals(ErrorResponse.PRUNED_HISTORY, response.getErrorcode());
        assertEquals("pruned history: output " + hash + " is below retained floor 100",
                response.getMessage());
    }

    @Test
    void deferredHistoryReadIsDistinctFromPrunedAndNormalErrors() throws Exception {
        Harness harness = new Harness();
        when(harness.store.getPosState(anyString(), anyString()))
                .thenThrow(new TransientCheckException("floor metadata unavailable"));
        AbstractResponse response = harness.dispatch(ReqCmd.getBlockByHash,
                "{\"hashHex\":\"" + Sha256Hash.of("defer".getBytes()) + "\"}");
        assertEquals(ErrorResponse.HISTORY_DEFERRED, response.getErrorcode());
        assertEquals("history deferred: floor metadata unavailable", response.getMessage());
        assertNotEquals(ErrorResponse.PRUNED_HISTORY, response.getErrorcode());
        assertNotEquals(404, response.getErrorcode());
    }

    @Test
    void unknownBlockOnUnprunedNodeStaysNormalNotFound() throws Exception {
        Harness harness = withFloor(1L);
        Sha256Hash hash = Sha256Hash.of("unknown".getBytes());
        when(harness.blockService.getBlock(any(), any())).thenReturn(null);
        AbstractResponse response = harness.dispatch(ReqCmd.getBlockByHash,
                "{\"hashHex\":\"" + hash + "\"}");
        assertEquals(404, response.getErrorcode());
        assertNotEquals(ErrorResponse.PRUNED_HISTORY, response.getErrorcode());
    }
}
