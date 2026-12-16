package net.bigtai.server;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.lang.reflect.Field;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import com.google.common.base.Stopwatch;

import jakarta.servlet.http.HttpServletResponse;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.ReqCmd;
import net.bigtai.params.TestParams;
import net.bigtai.response.AbstractResponse;
import net.bigtai.response.ErrorResponse;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.StakeService;
import net.bigtai.store.BlockStoreInterface;

/**
 * STK-N6 (2026-12-15 review, user-approved): the admin
 * {@code processWithdrawal} route is removed. Bond release runs only on the
 * consensus confirm path, driven by the finalized epoch the chain agreed on,
 * never by this node's local checkpoint. The endpoint must refuse explicitly
 * instead of silently returning success.
 */
class ProcessWithdrawalFinalityTest {

    @Test
    void theRemovedEndpointDoesNotReleaseAnything() throws Exception {
        NetworkParameters params = TestParams.get();
        StakeService stake = mock(StakeService.class);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        AtomicReference<AbstractResponse> response = new AtomicReference<>();

        DispatcherController controller = controller(stake, params, response);
        controller.handleLayerSpecific(ReqCmd.processWithdrawal, new byte[0],
                mock(HttpServletResponse.class), Stopwatch.createStarted(), store, "processWithdrawal");

        verify(stake, never()).processWithdrawalsForConfirmingBeacon(anyLong(), any(), any());
        verify(stake, never()).processWithdrawalsThrough(anyLong(), any(), any(), any());
        assertEquals(410, ((ErrorResponse) response.get()).getErrorcode(),
                "a removed admin release must be answered with 410 Gone");
    }

    private static DispatcherController controller(StakeService stake, NetworkParameters params,
            AtomicReference<AbstractResponse> response) throws Exception {
        DispatcherController controller = new DispatcherController() {
            @Override
            public void outPrintJSONString(HttpServletResponse servletResponse, AbstractResponse body,
                    Stopwatch watch, String reqCmd) {
                response.set(body);
            }
        };
        controller.networkParameters = params;
        set(controller, "casperService", mock(CasperService.class));
        set(controller, "stakeService", stake);
        return controller;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = DispatcherController.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
