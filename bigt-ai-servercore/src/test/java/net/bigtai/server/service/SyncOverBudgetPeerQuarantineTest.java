package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.Test;

import net.bigtai.core.Block;
import net.bigtai.core.BlockType;
import net.bigtai.core.RewardInfo;
import net.bigtai.core.Sha256Hash;
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * C3 (2026-12-21 review): a paged response was marked successful before the
 * caller checked the cumulative budget, so an over-budget peer reset its
 * failure score every cycle and never reached quarantine.
 */
class SyncOverBudgetPeerQuarantineTest {

    private final TestParams params = new TestParams();
    private final Sha256Hash localPrev = Sha256Hash.of("local-tip-9".getBytes());

    @Test
    void anOverBudgetPeerIsQuarantinedAndTheHonestPeerServesTheRange() throws Exception {
        BlockStoreInterface store = localStore();
        Block b10 = beacon(localPrev, 10L, 10L);
        Block b11 = beacon(b10.getHash(), 11L, 11L);
        // Out-of-window extra block: the page stays valid for 10..11 (the
        // in-window beacons are a linked run) but its byte/block total is
        // larger than the configured cumulative budget.
        Block extra = beacon(b11.getHash(), 12L, 12L);
        List<String> asked = new ArrayList<>();
        SyncBlockService service = new SyncBlockService() {
            @Override
            List<Block> fetchChainRangePage(long start, long end, String peer, long afterHeight,
                    String afterHash, int limit) {
                asked.add(peer + "@" + afterHeight);
                if ("hostile".equals(peer)) {
                    return List.of(b10, b11, extra);
                }
                if (afterHeight < 10L) {
                    return List.of(b10);
                }
                if (afterHeight < 11L) {
                    return List.of(b11);
                }
                return List.of();
            }

            @Override
            int syncPageLimit() {
                return 10;
            }

            @Override
            int maxDenseBlocks() {
                return 2;
            }
        };
        service.requesterSeedDiscovery = requesters("hostile", "honest");

        for (int cycle = 0; cycle < 4; cycle++) {
            asked.clear();
            List<Block> page = service.fetchChainRangePaged(10L, 11L, "hostile", store);
            assertEquals(2, page.size(), "the honest peer serves the complete range in cycle " + cycle);
            boolean hostileAsked = asked.stream().anyMatch(s -> s.startsWith("hostile"));
            if (cycle < 3) {
                assertTrue(hostileAsked, "the hostile peer is retried before the threshold");
            } else {
                assertFalse(hostileAsked,
                        "the over-budget peer must be quarantined after three failures");
            }
        }
    }

    private BlockStoreInterface localStore() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        TXReward row9 = new TXReward(localPrev, true, false, null, null, 9L);
        TXReward row10 = new TXReward(Sha256Hash.of("b10-placeholder".getBytes()), true, false,
                null, null, 10L);
        when(store.getRewardConfirmedAtHeight(anyLong())).thenReturn(null);
        when(store.getRewardConfirmedAtHeight(9L)).thenReturn(row9);
        when(store.getRewardConfirmedAtHeight(10L)).thenReturn(row10);
        when(store.get(org.mockito.ArgumentMatchers.any(Sha256Hash.class))).thenReturn(null);
        return store;
    }

    private RequesterSeedDiscovery requesters(String... peers) {
        RequesterSeedDiscovery discovery = mock(RequesterSeedDiscovery.class);
        when(discovery.getRequesters()).thenReturn(List.of(peers));
        return discovery;
    }

    private Block beacon(Sha256Hash prevReward, long chainlength, long height) {
        Block block = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_BEACON.name(), 0, 0);
        block.setHeight(height);
        Transaction tx = new Transaction(params);
        tx.setData(new RewardInfo(prevReward, new HashSet<>(), chainlength).toByteArray());
        block.addTransaction(tx);
        return block;
    }
}
