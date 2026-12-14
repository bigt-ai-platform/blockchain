package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;

/**
 * 2026-12-20 review item 14: {@code OkHttp3Util.postString} reports a non-2xx
 * reply or a server ERROR ENVELOPE as a {@link RuntimeException}. The fallback
 * caught only {@code IOException}/{@code ProtocolException}, so one error reply
 * from the preferred peer aborted the whole fallback and skipped quarantine.
 *
 * <p>A dense-page error must still reach the caller: halving the step depends on
 * seeing it.
 */
class SyncPeerRuntimeErrorFallbackTest {

    private final TestParams params = new TestParams();

    @Test
    void anErrorReplyFromThePreferredPeerFallsBackToTheNext() throws Exception {
        List<String> asked = new ArrayList<>();
        SyncBlockService service = service(asked, List.of("bad", "good"));
        List<Block> page = service.fetchChainRangeWithFallback(10L, 10L, "bad");
        assertEquals(1, page.size(), "the honest peer's page is used");
        assertEquals(List.of("bad", "good"), asked);
    }

    @Test
    void repeatedErrorRepliesQuarantineThePeer() throws Exception {
        List<String> asked = new ArrayList<>();
        SyncBlockService service = service(asked, List.of("bad", "good"));
        for (int i = 0; i < 3; i++) {
            service.fetchChainRangeWithFallback(10L, 10L, "bad");
        }
        asked.clear();
        service.fetchChainRangeWithFallback(10L, 10L, "bad");
        assertEquals(List.of("good"), asked, "the failing peer is quarantined after the threshold");
    }

    @Test
    void aDensePageErrorIsSurfacedSoTheCallerCanHalveTheStep() {
        SyncBlockService service = new SyncBlockService() {
            @Override
            List<Block> fetchChainRange(long start, long end, String peer) {
                throw new net.bigtai.exception.ServerErrorException(
                        net.bigtai.response.ErrorResponse.DENSE_PAGE, peer,
                        "chainlength window has too many blocks");
            }
        };
        RequesterSeedDiscovery discovery = mock(RequesterSeedDiscovery.class);
        when(discovery.getRequesters()).thenReturn(List.of("bad", "good"));
        service.requesterSeedDiscovery = discovery;

        RuntimeException error = assertThrows(RuntimeException.class,
                () -> service.fetchChainRangeWithFallback(10L, 10L, "bad"));
        assertEquals(true, SyncBlockService.isDensePageFailure(error));
    }

    private SyncBlockService service(List<String> asked, List<String> requesters) {
        SyncBlockService service = new SyncBlockService() {
            @Override
            List<Block> fetchChainRange(long start, long end, String peer) throws IOException {
                asked.add(peer);
                if ("bad".equals(peer)) {
                    throw new RuntimeException("Server:" + peer + " Server Error: 500");
                }
                return List.of(beacon(10L));
            }
        };
        RequesterSeedDiscovery discovery = mock(RequesterSeedDiscovery.class);
        when(discovery.getRequesters()).thenReturn(requesters);
        service.requesterSeedDiscovery = discovery;
        return service;
    }

    private Block beacon(long chainlength) {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(Sha256Hash.ZERO_HASH, new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        return block;
    }
}
