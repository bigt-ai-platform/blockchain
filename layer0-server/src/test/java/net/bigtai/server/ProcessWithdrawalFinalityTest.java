package net.bigtai.server;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Field;

import org.junit.jupiter.api.Test;

import com.google.common.base.Stopwatch;

import jakarta.servlet.http.HttpServletResponse;
import net.bigtai.core.Block;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.UtilGeneseBlock;
import net.bigtai.params.NetworkParameters;
import net.bigtai.params.ReqCmd;
import net.bigtai.params.TestParams;
import net.bigtai.response.AbstractResponse;
import net.bigtai.server.service.CasperService;
import net.bigtai.server.service.StakeService;
import net.bigtai.store.BlockStoreInterface;

/**
 * STK-N3 (2026-12-11 review): the admin {@code processWithdrawal} endpoint used
 * to release at the UNFINALIZED tip, writing authoritative {@code rel_<epoch>}
 * rows that a reorg could not undo. It must run the finalized-bounded path under
 * the shared chain-state lock, never {@code processWithdrawals(tipEpoch)}.
 */
class ProcessWithdrawalFinalityTest {

    @Test
    void releasesOnlyThroughTheFinalizedEpoch() throws Exception {
        NetworkParameters params = TestParams.get();
        Block genesis = UtilGeneseBlock.createGenesis(params);
        CasperService casper = mock(CasperService.class);
        StakeService stake = mock(StakeService.class);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        CasperService.Checkpoint finalized = mock(CasperService.Checkpoint.class);
        when(finalized.getBlockHash()).thenReturn(genesis.getHash());
        when(finalized.getEpoch()).thenReturn(5L);
        when(casper.getLastFinalizedCheckpoint(store)).thenReturn(finalized);
        when(store.get(genesis.getHash())).thenReturn(genesis);

        DispatcherController controller = controller(casper, stake, params);
        controller.handleLayerSpecific(ReqCmd.processWithdrawal, new byte[0],
                mock(HttpServletResponse.class), Stopwatch.createStarted(), store, "processWithdrawal");

        verify(stake).processWithdrawalsThrough(eq(5L), same(casper), same(genesis), same(store));
        verify(stake, never()).processWithdrawals(anyLong(), any());
    }

    @Test
    void releasesNothingWithoutAFinalizedCheckpoint() throws Exception {
        NetworkParameters params = TestParams.get();
        CasperService casper = mock(CasperService.class);
        StakeService stake = mock(StakeService.class);
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(casper.getLastFinalizedCheckpoint(store)).thenReturn(null);

        DispatcherController controller = controller(casper, stake, params);
        controller.handleLayerSpecific(ReqCmd.processWithdrawal, new byte[0],
                mock(HttpServletResponse.class), Stopwatch.createStarted(), store, "processWithdrawal");

        verify(stake, never()).processWithdrawals(anyLong(), any());
        verify(stake, never()).processWithdrawalsThrough(anyLong(), any(), any(), any());
    }

    private static DispatcherController controller(CasperService casper, StakeService stake,
            NetworkParameters params) throws Exception {
        DispatcherController controller = new DispatcherController() {
            @Override
            public void outPrintJSONString(HttpServletResponse response, AbstractResponse body, Stopwatch watch,
                    String reqCmd) {
                // no servlet in this unit test
            }
        };
        controller.networkParameters = params;
        set(controller, "casperService", casper);
        set(controller, "stakeService", stake);
        return controller;
    }

    private static void set(Object target, String name, Object value) throws Exception {
        Field f = DispatcherController.class.getDeclaredField(name);
        f.setAccessible(true);
        f.set(target, value);
    }
}
