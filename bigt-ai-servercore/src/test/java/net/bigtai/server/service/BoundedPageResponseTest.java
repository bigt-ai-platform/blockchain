package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.TXReward;
import net.bigtai.core.UTXO;
import net.bigtai.layer0.service.OutputService;
import net.bigtai.response.GetOutputsResponse;
import net.bigtai.response.GetTXRewardListResponse;
import net.bigtai.store.BlockStoreInterface;

/** Public getter responses must be bounded and expose paging metadata. */
public class BoundedPageResponseTest {

    @Test
    public void outputsOfTokenidHonorsCountAndReportsMore() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        List<UTXO> fetched = new ArrayList<>();
        for (int i = 0; i < 501; i++) {
            fetched.add(mock(UTXO.class));
        }
        when(store.getOpenAllOutputs(eq("tok"), eq(0), eq(501))).thenReturn(fetched);

        OutputService service = new OutputService();
        GetOutputsResponse response = service.getOpenAllOutputsResponse("tok", 0, 500, store);

        assertEquals(500, response.getOutputs().size());
        assertEquals(Boolean.TRUE, response.getHasMore());
        assertEquals(Long.valueOf(500), response.getNextOffset());
    }

    @Test
    public void outputsOfTokenidCapsExcessiveCountAndAllowsLastPage() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getOpenAllOutputs(anyString(), anyInt(), anyInt()))
                .thenReturn(new ArrayList<UTXO>());

        OutputService service = new OutputService();
        GetOutputsResponse response = service.getOpenAllOutputsResponse("tok", -5, 1_000_000, store);

        verify(store).getOpenAllOutputs("tok", 0, OutputService.OUTPUT_PAGE_MAX + 1);
        assertEquals(0, response.getOutputs().size());
        assertEquals(Boolean.FALSE, response.getHasMore());
        assertEquals(Long.valueOf(0), response.getNextOffset());
    }

    @Test
    public void getAllConfirmedRewardPagesAndCapsCount() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        List<TXReward> fetched = new ArrayList<>();
        for (int i = 0; i < 202; i++) {
            fetched.add(mock(TXReward.class));
        }
        when(store.getAllConfirmedReward(eq(10), eq(201))).thenReturn(fetched);

        BlockService service = new BlockService();
        GetTXRewardListResponse response = service.getAllConfirmedReward(store, 10, 200);

        assertEquals(200, response.getTxReward().size());
        assertEquals(Boolean.TRUE, response.getHasMore());
        assertEquals(Long.valueOf(210), response.getNextOffset());
    }

    @Test
    public void getAllConfirmedRewardCapsExcessiveCount() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        when(store.getAllConfirmedReward(anyInt(), anyInt())).thenReturn(new ArrayList<TXReward>());

        BlockService service = new BlockService();
        GetTXRewardListResponse response = service.getAllConfirmedReward(store, 0, 1_000_000);

        verify(store).getAllConfirmedReward(0, BlockService.REWARD_PAGE_MAX + 1);
        assertEquals(0, response.getTxReward().size());
        assertFalse(response.getHasMore());
        assertEquals(Long.valueOf(0), response.getNextOffset());
    }
}
