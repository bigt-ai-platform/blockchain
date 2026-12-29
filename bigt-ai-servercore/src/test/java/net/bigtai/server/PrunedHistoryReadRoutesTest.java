package net.bigtai.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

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
import net.bigtai.core.UTXO;
import net.bigtai.layer0.service.OutputService;
import net.bigtai.params.ReqCmd;
import net.bigtai.params.TestParams;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.ErrorResponse;
import net.bigtai.response.GetBlockEvaluationsResponse;
import net.bigtai.response.GetBlockListResponse;
import net.bigtai.response.GetOutputsResponse;
import net.bigtai.response.GetTransactionStatusResponse;
import net.bigtai.response.GetTXRewardListResponse;
import net.bigtai.response.UserDataResponse;
import net.bigtai.server.config.ServerConfiguration;
import net.bigtai.server.data.TransactionStatus;
import net.bigtai.server.data.TransactionStatusRecord;
import net.bigtai.server.data.TransientCheckException;
import net.bigtai.server.service.BlockService;
import net.bigtai.server.service.StoreService;
import net.bigtai.server.service.UserDataService;
import net.bigtai.store.BlockStoreInterface;

/**
 * R10/R15/R20, Phase 3a: height/time/status/output/order/reward read routes
 * that can silently drop below-floor history return the deterministic
 * PRUNED_HISTORY error, while retained/unknown reads and deferred floor reads
 * keep their normal / deferred behaviour.
 */
class PrunedHistoryReadRoutesTest {

    private static final Sha256Hash FLOOR_HASH = Sha256Hash.of("floor-block".getBytes());

    private static byte[] floorBytes(long floor) {
        return ByteBuffer.allocate(8).putLong(floor).array();
    }

    private static byte[] json(String body) {
        return body.getBytes(StandardCharsets.UTF_8);
    }

    private static final class Harness {
        final BlockStoreInterface store = mock(BlockStoreInterface.class);
        final BlockService blockService = mock(BlockService.class);
        final OutputService walletService = mock(OutputService.class);
        final UserDataService userDataService = mock(UserDataService.class);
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
            when(userDataService.ipCheck(anyString(), any(), any())).thenReturn(true);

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
            controller.walletService = walletService;
            controller.userDataService = userDataService;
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

    private static Harness withFloorMetadata(long floor, long floorHeight, long floorTime)
            throws Exception {
        Harness harness = withFloor(floor);
        TXReward reward = new TXReward(FLOOR_HASH, true, false,
                Sha256Hash.ZERO_HASH, null, floor);
        when(harness.store.getRewardConfirmedAtHeight(floor)).thenReturn(reward);
        when(harness.store.getBlockEvaluationsByhashs(FLOOR_HASH)).thenReturn(
                BlockEvaluation.build(FLOOR_HASH, floorHeight, floor, 0L, 0L, 2L, true));
        Block floorBlock = new Block(TestParams.get());
        floorBlock.setTime(floorTime);
        when(harness.store.get(FLOOR_HASH)).thenReturn(floorBlock);
        return harness;
    }

    private static Harness withUnreadableFloor() throws Exception {
        Harness harness = new Harness();
        when(harness.store.getPosState(anyString(), anyString()))
                .thenThrow(new TransientCheckException("floor metadata unavailable"));
        return harness;
    }

    private static void assertPruned(AbstractResponse response, String expectedMessage) {
        assertEquals(ErrorResponse.PRUNED_HISTORY, response.getErrorcode());
        assertEquals(expectedMessage, response.getMessage());
        assertNotEquals(404, response.getErrorcode());
    }

    private static void assertNormal(AbstractResponse response) {
        assertNotEquals(ErrorResponse.PRUNED_HISTORY, response.getErrorcode());
        assertNotEquals(ErrorResponse.HISTORY_DEFERRED, response.getErrorcode());
    }

    private static void assertDeferred(AbstractResponse response) {
        assertEquals(ErrorResponse.HISTORY_DEFERRED, response.getErrorcode());
        assertEquals("history deferred: floor metadata unavailable", response.getMessage());
        assertNotEquals(ErrorResponse.PRUNED_HISTORY, response.getErrorcode());
    }

    // ------------------------------------------------------------------
    // blocksFromNonChainHeight (height range)
    // ------------------------------------------------------------------

    @Test
    void blocksFromNonChainHeightBelownFloorHeightIsPruned() throws Exception {
        Harness harness = withFloorMetadata(100L, 1000L, 5000L);
        AbstractResponse response = harness.dispatch(ReqCmd.blocksFromNonChainHeight,
                "{\"cutoffHeight\":\"50\",\"maxHeight\":\"60\"}");
        assertPruned(response,
                "pruned history: blocks height range 50..60 is below retained floor 100");
    }

    @Test
    void blocksFromNonChainHeightAtFloorHeightReturnsNormalPage() throws Exception {
        Harness harness = withFloorMetadata(100L, 1000L, 5000L);
        when(harness.blockService.blocksFromNonChainHeigth(anyLong(), anyLong(), anyInt(), any()))
                .thenReturn(GetBlockListResponse.create(List.of()));
        AbstractResponse response = harness.dispatch(ReqCmd.blocksFromNonChainHeight,
                "{\"cutoffHeight\":\"1000\",\"maxHeight\":\"2000\"}");
        assertNormal(response);
        assertNull(response.getMessage());
    }

    @Test
    void blocksFromNonChainHeightUnreadableFloorIsDeferred() throws Exception {
        Harness harness = withUnreadableFloor();
        AbstractResponse response = harness.dispatch(ReqCmd.blocksFromNonChainHeight,
                "{\"cutoffHeight\":\"0\",\"maxHeight\":\"10\"}");
        assertDeferred(response);
    }

    // ------------------------------------------------------------------
    // searchBlockByBlockHashs (header by hash list)
    // ------------------------------------------------------------------

    @Test
    void searchBlockByBlockHashsWithBelowFloorHeaderIsPruned() throws Exception {
        Harness harness = withFloor(100L);
        Sha256Hash hash = Sha256Hash.of("old-header".getBytes());
        when(harness.store.getBlockEvaluationsByhashs(hash))
                .thenReturn(BlockEvaluation.build(hash, 10L, 50L, 0L, 0L, 2L, true));
        AbstractResponse response = harness.dispatch(ReqCmd.searchBlockByBlockHashs,
                "{\"blockhashs\":[\"" + hash + "\"]}");
        assertPruned(response,
                "pruned history: header " + hash + " is below retained floor 100");
    }

    @Test
    void searchBlockByBlockHashsAtFloorOrUnknownReturnsNormal() throws Exception {
        Harness harness = withFloor(100L);
        Sha256Hash atFloor = Sha256Hash.of("at-floor-header".getBytes());
        Sha256Hash unknown = Sha256Hash.of("unknown-header".getBytes());
        when(harness.store.getBlockEvaluationsByhashs(atFloor))
                .thenReturn(BlockEvaluation.build(atFloor, 100L, 100L, 0L, 0L, 2L, true));
        when(harness.blockService.searchBlockByBlockHashs(any(), any()))
                .thenReturn(GetBlockEvaluationsResponse.create(List.of()));
        AbstractResponse response = harness.dispatch(ReqCmd.searchBlockByBlockHashs,
                "{\"blockhashs\":[\"" + atFloor + "\",\"" + unknown + "\"]}");
        assertNormal(response);
    }

    @Test
    void searchBlockByBlockHashsUnreadableFloorIsDeferred() throws Exception {
        Harness harness = withUnreadableFloor();
        Sha256Hash hash = Sha256Hash.of("defer-header".getBytes());
        AbstractResponse response = harness.dispatch(ReqCmd.searchBlockByBlockHashs,
                "{\"blockhashs\":[\"" + hash + "\"]}");
        assertDeferred(response);
    }

    // ------------------------------------------------------------------
    // findBlockEvaluation / findRetryBlocks (height selector)
    // ------------------------------------------------------------------

    @Test
    void findBlockEvaluationExplicitBelowFloorHeightIsPruned() throws Exception {
        Harness harness = withFloorMetadata(100L, 1000L, 5000L);
        AbstractResponse response = harness.dispatch(ReqCmd.findBlockEvaluation,
                "{\"height\":\"500\",\"address\":[\"addr\"]}");
        assertPruned(response,
                "pruned history: header height 500 is below retained floor 100");
    }

    @Test
    void findBlockEvaluationAtFloorHeightAndLatestSelectorReturnNormal() throws Exception {
        Harness harness = withFloorMetadata(100L, 1000L, 5000L);
        when(harness.blockService.searchBlock(any(), any()))
                .thenReturn(GetBlockEvaluationsResponse.create(List.of()));
        AbstractResponse atFloor = harness.dispatch(ReqCmd.findBlockEvaluation,
                "{\"height\":\"1000\",\"address\":[\"addr\"]}");
        assertNormal(atFloor);
        AbstractResponse latest = harness.dispatch(ReqCmd.findBlockEvaluation,
                "{\"height\":\"500\",\"lastestAmount\":\"10\"}");
        assertNormal(latest);
    }

    @Test
    void findRetryBlocksBelowFloorHeightIsPrunedAndUnreadableFloorDefers() throws Exception {
        Harness below = withFloorMetadata(100L, 1000L, 5000L);
        assertPruned(below.dispatch(ReqCmd.findRetryBlocks,
                        "{\"height\":\"999\",\"address\":[\"addr\"]}"),
                "pruned history: header height 999 is below retained floor 100");

        Harness deferred = withUnreadableFloor();
        assertDeferred(deferred.dispatch(ReqCmd.findRetryBlocks,
                "{\"height\":\"1000\",\"address\":[\"addr\"]}"));
    }

    @Test
    void findBlockEvaluationAndRetryDefaultHeightRangeIsPrunedOnPrunedNode()
            throws Exception {
        Harness harness = withFloorMetadata(100L, 1000L, 5000L);
        assertPruned(harness.dispatch(ReqCmd.findBlockEvaluation,
                        "{\"address\":[\"addr\"]}"),
                "pruned history: header height 0 is below retained floor 100");
        assertPruned(harness.dispatch(ReqCmd.findRetryBlocks,
                        "{\"address\":[\"addr\"]}"),
                "pruned history: header height 0 is below retained floor 100");

        Harness deferred = withUnreadableFloor();
        assertDeferred(deferred.dispatch(ReqCmd.findBlockEvaluation,
                "{\"address\":[\"addr\"]}"));
    }

    // ------------------------------------------------------------------
    // getBridgeBootstrapState (epoch checkpoint selector)
    // ------------------------------------------------------------------

    @Test
    void getBridgeBootstrapStateBelowFloorEpochIsPruned() throws Exception {
        Harness harness = withFloor(100L);
        long slots = TestParams.get().getSlotsPerEpoch();
        long epoch = Math.max(1L, (100L - 1L) / slots);
        AbstractResponse response = harness.dispatch(ReqCmd.getBridgeBootstrapState,
                "{\"epoch\":" + epoch + "}");
        assertPruned(response,
                "pruned history: bridge epoch " + epoch + " is below retained floor 100");
    }

    @Test
    void getBridgeBootstrapStateAtFloorEpochIsAllowedAndUnreadableFloorDefers()
            throws Exception {
        long slots = TestParams.get().getSlotsPerEpoch();
        long epoch = 3L;
        long floor = epoch * slots;
        Harness atFloor = withFloor(floor);
        AbstractResponse allowed = atFloor.dispatch(ReqCmd.getBridgeBootstrapState,
                "{\"epoch\":" + epoch + "}");
        assertNormal(allowed);

        Harness deferred = withUnreadableFloor();
        assertDeferred(deferred.dispatch(ReqCmd.getBridgeBootstrapState,
                "{\"epoch\":" + epoch + "}"));
    }

    @Test
    void getBridgeBootstrapStateGenesisEpochNeedsNoFloorMetadata() throws Exception {
        Harness harness = withUnreadableFloor();
        AbstractResponse response = harness.dispatch(ReqCmd.getBridgeBootstrapState,
                "{\"epoch\":0}");
        // Genesis identity is not pruned history: the call may fail on missing
        // genesis configuration in the mock, but never as PRUNED/DEFERRED.
        assertNormal(response);
    }

    // ------------------------------------------------------------------
    // full-state userdata query stays readable on a pruned node
    // ------------------------------------------------------------------

    @Test
    void userDataListRetainedAndMissingRowsStayNormalOnPrunedNode() throws Exception {
        Harness harness = withFloor(100L);
        when(harness.userDataService.getUserDataList(anyInt(), any(), any()))
                .thenReturn(UserDataResponse.createUserDataResponse(List.of("deadbeef")));
        assertNormal(harness.dispatch(ReqCmd.userDataList,
                "{\"blocktype\":1,\"pubKeyList\":[\"pub\"]}"));

        when(harness.userDataService.getUserDataList(anyInt(), any(), any()))
                .thenReturn(UserDataResponse.createUserDataResponse(List.of()));
        assertNormal(harness.dispatch(ReqCmd.userDataList,
                "{\"blocktype\":1,\"pubKeyList\":[\"missing\"]}"));
    }

    // ------------------------------------------------------------------
    // transaction status
    // ------------------------------------------------------------------

    @Test
    void getTransactionStatusBelowFloorIsPruned() throws Exception {
        Harness harness = withFloor(100L);
        Sha256Hash txHash = Sha256Hash.of("old-tx".getBytes());
        when(harness.store.getTransactionStatus(txHash)).thenReturn(new TransactionStatusRecord(
                txHash, TransactionStatus.CONFIRMED, Sha256Hash.of("b".getBytes()), 50L,
                "addr", 1L, 2L));
        AbstractResponse response = harness.dispatch(ReqCmd.getTransactionStatus,
                "{\"txHash\":\"" + txHash + "\"}");
        assertPruned(response,
                "pruned history: transaction " + txHash + " is below retained floor 100");
    }

    @Test
    void getTransactionStatusAtFloorOrUnknownReturnsNormal() throws Exception {
        Harness harness = withFloor(100L);
        Sha256Hash atFloor = Sha256Hash.of("floor-tx".getBytes());
        when(harness.store.getTransactionStatus(atFloor)).thenReturn(new TransactionStatusRecord(
                atFloor, TransactionStatus.CONFIRMED, Sha256Hash.of("b2".getBytes()), 100L,
                "addr", 1L, 2L));
        assertNormal(harness.dispatch(ReqCmd.getTransactionStatus,
                "{\"txHash\":\"" + atFloor + "\"}"));

        Sha256Hash unknown = Sha256Hash.of("unknown-tx".getBytes());
        AbstractResponse empty = harness.dispatch(ReqCmd.getTransactionStatus,
                "{\"txHash\":\"" + unknown + "\"}");
        assertNormal(empty);
        assertEquals("UNKNOWN", ((GetTransactionStatusResponse) empty).getStatus());
    }

    @Test
    void getTransactionStatusUnreadableFloorIsDeferred() throws Exception {
        Harness harness = withUnreadableFloor();
        AbstractResponse response = harness.dispatch(ReqCmd.getTransactionStatus,
                "{\"txHash\":\"" + Sha256Hash.of("defer-tx".getBytes()) + "\"}");
        assertDeferred(response);
    }

    @Test
    void getTransactionsStatusByAddressListFloorChecksEveryRecord() throws Exception {
        Harness harness = withFloor(100L);
        Sha256Hash old = Sha256Hash.of("old-addr-tx".getBytes());
        when(harness.store.getTransactionStatusesByAddress("addr")).thenReturn(List.of(
                new TransactionStatusRecord(old, TransactionStatus.CONFIRMED,
                        Sha256Hash.of("ob".getBytes()), 99L, "addr", 1L, 2L)));
        assertPruned(harness.dispatch(ReqCmd.getTransactionsStatusByAddress,
                        "{\"address\":\"addr\"}"),
                "pruned history: transaction " + old + " is below retained floor 100");
    }

    @Test
    void getTransactionsStatusByAddressRetainedAndEmptyReturnNormal() throws Exception {
        Harness harness = withFloor(100L);
        when(harness.store.getTransactionStatusesByAddress("retained")).thenReturn(List.of(
                new TransactionStatusRecord(Sha256Hash.of("r1".getBytes()),
                        TransactionStatus.CONFIRMED, Sha256Hash.of("rb".getBytes()), 100L,
                        "retained", 1L, 2L)));
        assertNormal(harness.dispatch(ReqCmd.getTransactionsStatusByAddress,
                "{\"address\":\"retained\"}"));

        when(harness.store.getTransactionStatusesByAddress("unknown")).thenReturn(List.of());
        assertNormal(harness.dispatch(ReqCmd.getTransactionsStatusByAddress,
                "{\"address\":\"unknown\"}"));
    }

    @Test
    void getTransactionsStatusByAddressUnreadableFloorIsDeferred() throws Exception {
        Harness harness = withUnreadableFloor();
        when(harness.store.getTransactionStatusesByAddress("addr")).thenReturn(List.of());
        assertDeferred(harness.dispatch(ReqCmd.getTransactionsStatusByAddress,
                "{\"address\":\"addr\"}"));
    }

    // ------------------------------------------------------------------
    // output history / output detail
    // ------------------------------------------------------------------

    @Test
    void getOutputsHistoryBelowFloorTimeRangeIsPruned() throws Exception {
        Harness harness = withFloorMetadata(100L, 1000L, 5000L);
        AbstractResponse response = harness.dispatch(ReqCmd.getOutputsHistory,
                "{\"toaddress\":\"addr\",\"starttime\":1000,\"endtime\":4000}");
        assertPruned(response,
                "pruned history: output time range 1000..4000 is below retained floor 100");
    }

    @Test
    void getOutputsHistoryAtFloorTimeRangeOrUnknownReturnsNormal() throws Exception {
        Harness harness = withFloorMetadata(100L, 1000L, 5000L);
        when(harness.walletService.getOutputsHistory(any(), any(), any(), any(), any()))
                .thenReturn(GetOutputsResponse.create(List.of(), Map.of()));
        assertNormal(harness.dispatch(ReqCmd.getOutputsHistory,
                "{\"toaddress\":\"addr\",\"starttime\":5000,\"endtime\":6000}"));
        assertNormal(harness.dispatch(ReqCmd.getOutputsHistory,
                "{\"toaddress\":\"unknown\"}"));
    }

    @Test
    void getOutputsHistoryWithBelowFloorSpentOutputIsPruned() throws Exception {
        Harness harness = withFloorMetadata(100L, 1000L, 5000L);
        Sha256Hash owner = Sha256Hash.of("output-owner".getBytes());
        Sha256Hash spender = Sha256Hash.of("output-spender".getBytes());
        UTXO output = new UTXO();
        output.setBlockHash(owner);
        output.setIndex(0L);
        output.setSpent(true);
        output.setSpenderBlockHash(spender);
        when(harness.store.getBlockEvaluationsByhashs(spender))
                .thenReturn(BlockEvaluation.build(spender, 10L, 50L, 0L, 0L, 2L, true));
        when(harness.walletService.getOutputsHistory(any(), any(), any(), any(), any()))
                .thenReturn(GetOutputsResponse.create(List.of(output), Map.of()));
        assertPruned(harness.dispatch(ReqCmd.getOutputsHistory,
                        "{\"toaddress\":\"addr\",\"starttime\":5000,\"endtime\":6000}"),
                "pruned history: output " + owner + ":0 is below retained floor 100");
    }

    @Test
    void getOutputsHistoryUnreadableFloorIsDeferred() throws Exception {
        Harness harness = withUnreadableFloor();
        assertDeferred(harness.dispatch(ReqCmd.getOutputsHistory, "{\"toaddress\":\"addr\"}"));
    }

    @Test
    void getOutputDetailSpentBelowFloorIsPrunedButUnspentOldIsRetained() throws Exception {
        Harness harness = withFloor(100L);
        Sha256Hash owner = Sha256Hash.of("detail-owner".getBytes());
        Sha256Hash spender = Sha256Hash.of("detail-spender".getBytes());
        UTXO spent = new UTXO();
        spent.setBlockHash(owner);
        spent.setIndex(0L);
        spent.setSpent(true);
        spent.setSpenderBlockHash(spender);
        when(harness.store.getOutputsWithHexStr(
                argThat(b -> java.util.Arrays.equals(b, owner.getBytes())), eq(0L))).thenReturn(spent);
        when(harness.store.getBlockEvaluationsByhashs(spender))
                .thenReturn(BlockEvaluation.build(spender, 10L, 50L, 0L, 0L, 2L, true));
        assertPruned(harness.dispatch(ReqCmd.getOutputDetail,
                        "{\"hex\":\"" + owner + ":0\"}"),
                "pruned history: output " + owner + " is below retained floor 100");

        Sha256Hash unspentOwner = Sha256Hash.of("unspent-owner".getBytes());
        UTXO unspent = new UTXO();
        unspent.setBlockHash(unspentOwner);
        unspent.setIndex(0L);
        unspent.setSpent(false);
        when(harness.store.getOutputsWithHexStr(
                argThat(b -> java.util.Arrays.equals(b, unspentOwner.getBytes())), eq(0L)))
                .thenReturn(unspent);
        when(harness.store.getBlockEvaluationsByhashs(unspentOwner))
                .thenReturn(BlockEvaluation.build(unspentOwner, 5L, 50L, 0L, 0L, 2L, true));
        assertNormal(harness.dispatch(ReqCmd.getOutputDetail,
                "{\"hex\":\"" + unspentOwner + ":0\"}"));
    }

    // ------------------------------------------------------------------
    // getAllConfirmedReward
    // ------------------------------------------------------------------

    @Test
    void getAllConfirmedRewardPageWithBelowFloorRowIsPruned() throws Exception {
        Harness harness = withFloor(100L);
        Sha256Hash rewardHash = Sha256Hash.of("old-reward".getBytes());
        when(harness.blockService.getAllConfirmedReward(any(), anyInt(), anyInt()))
                .thenReturn(GetTXRewardListResponse.create(List.of(new TXReward(rewardHash,
                        true, false, Sha256Hash.ZERO_HASH, null, 50L))));
        assertPruned(harness.dispatch(ReqCmd.getAllConfirmedReward, "{}"),
                "pruned history: reward " + rewardHash + " is below retained floor 100");
    }

    @Test
    void getAllConfirmedRewardRetainedOrEmptyPageReturnsNormal() throws Exception {
        Harness harness = withFloor(100L);
        Sha256Hash rewardHash = Sha256Hash.of("floor-reward".getBytes());
        when(harness.blockService.getAllConfirmedReward(any(), anyInt(), anyInt()))
                .thenReturn(GetTXRewardListResponse.create(List.of(new TXReward(rewardHash,
                        true, false, Sha256Hash.ZERO_HASH, null, 100L))));
        assertNormal(harness.dispatch(ReqCmd.getAllConfirmedReward, "{}"));

        when(harness.blockService.getAllConfirmedReward(any(), anyInt(), anyInt()))
                .thenReturn(GetTXRewardListResponse.create(List.of()));
        assertNormal(harness.dispatch(ReqCmd.getAllConfirmedReward, "{}"));
    }

    @Test
    void getAllConfirmedRewardUnreadableFloorIsDeferred() throws Exception {
        Harness harness = withUnreadableFloor();
        when(harness.blockService.getAllConfirmedReward(any(), anyInt(), anyInt()))
                .thenReturn(GetTXRewardListResponse.create(List.of()));
        assertDeferred(harness.dispatch(ReqCmd.getAllConfirmedReward, "{}"));
    }
}
