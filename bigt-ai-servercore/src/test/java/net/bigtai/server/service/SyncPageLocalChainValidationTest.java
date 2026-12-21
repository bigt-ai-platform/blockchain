package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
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
import net.bigtai.core.TXReward;
import net.bigtai.core.Transaction;
import net.bigtai.params.TestParams;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-23 review item 13: a paged/invalid response must be validated and
 * recorded as a peer failure before success, and must link to the local
 * confirmed reward chain. A single isolated in-window beacon used to pass and
 * earn the sender success/progress.
 */
class SyncPageLocalChainValidationTest {

    private final TestParams params = new TestParams();
    private final Sha256Hash localPrev = Sha256Hash.of("local-tip-9".getBytes());

    @Test
    void anIsolatedInWindowBeaconMustLinkToTheLocalChain() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        TXReward row9 = new TXReward(localPrev, true, false, null, null, 9L);
        when(store.getRewardConfirmedAtHeight(anyLong())).thenReturn(null);
        when(store.getRewardConfirmedAtHeight(9L)).thenReturn(row9);

        Block unlinked = beacon(Sha256Hash.of("some-random-parent".getBytes()), 10L, 10L);
        Block linked = beacon(localPrev, 10L, 10L);

        assertFalse(SyncBlockService.isValidRangePage(List.of(unlinked), 10L, 10L, store),
                "an in-window beacon not linked to the local chain is not progress");
        assertTrue(SyncBlockService.isValidRangePage(List.of(linked), 10L, 10L, store),
                "a beacon extending the local confirmed parent links the page");
    }

    @Test
    void anUnlinkedPagedResponseFailsOverAndQuarantinesThePeer() throws Exception {
        BlockStoreInterface store = localStore();
        List<String> asked = new ArrayList<>();
        Block unlinked = beacon(Sha256Hash.of("junk-parent".getBytes()), 10L, 10L);
        Block linked = beacon(localPrev, 10L, 10L);
        SyncBlockService service = new SyncBlockService() {
            @Override
            List<Block> fetchChainRangePage(long start, long end, String peer, long afterHeight,
                    String afterHash, int limit) {
                if (afterHeight >= 10L) {
                    return List.of();
                }
                asked.add(peer);
                return "bad".equals(peer) ? List.of(unlinked) : List.of(linked);
            }

            @Override
            int syncPageLimit() {
                return 2;
            }
        };
        service.requesterSeedDiscovery = requesters("bad", "good");

        List<Block> page = service.fetchChainRangePaged(10L, 10L, "bad", store);
        assertEquals(1, page.size(), "the honest peer's linked page is used");
        assertEquals(List.of("bad", "good"), asked,
                "the invalid page was rejected before success and the next peer tried");

        for (int i = 0; i < 2; i++) {
            service.fetchChainRangePaged(10L, 10L, "bad", store);
        }
        asked.clear();
        service.fetchChainRangePaged(10L, 10L, "bad", store);
        assertEquals(List.of("good"), asked, "repeated invalid pages quarantine the peer");
    }

    @Test
    void laterCursorPagesLinkThroughAcceptedPagesOfTheSameWalk() throws Exception {
        BlockStoreInterface store = localStore();
        Block first = beacon(localPrev, 10L, 10L);
        Block second = beacon(first.getHash(), 11L, 11L);
        List<String> pages = new ArrayList<>();
        SyncBlockService service = new SyncBlockService() {
            @Override
            List<Block> fetchChainRangePage(long start, long end, String peer, long afterHeight,
                    String afterHash, int limit) {
                if (afterHeight < 0) {
                    pages.add("page1");
                    return List.of(first);
                }
                if (afterHeight == 10L) {
                    pages.add("page2");
                    return List.of(second);
                }
                return List.of();
            }

            @Override
            int syncPageLimit() {
                return 1;
            }
        };
        service.requesterSeedDiscovery = requesters("peer");

        List<Block> page = service.fetchChainRangePaged(10L, 11L, "peer", store);
        assertEquals(2, page.size(),
                "a later cursor page linked through page 1 must not be rejected as unlinked");
        assertEquals(List.of("page1", "page2"), pages);
    }

    @Test
    void aDenseErrorFromOnePeerFallsBackToTheNextAndQuarantines() throws Exception {
        BlockStoreInterface store = localStore();
        List<String> asked = new ArrayList<>();
        Block linked = beacon(localPrev, 10L, 10L);
        SyncBlockService service = new SyncBlockService() {
            @Override
            List<Block> fetchChainRange(long start, long end, String peer)
                    throws IOException {
                asked.add(peer);
                if ("bad".equals(peer)) {
                    throw new net.bigtai.exception.ServerErrorException(
                            net.bigtai.response.ErrorResponse.DENSE_PAGE, peer,
                            "chainlength window has too many blocks");
                }
                return List.of(linked);
            }
        };
        service.requesterSeedDiscovery = requesters("bad", "good");

        List<Block> page = service.fetchChainRangeWithFallback(10L, 10L, "bad", store);
        assertEquals(1, page.size(), "a lying dense error must not abort the fallback");
        assertEquals(List.of("bad", "good"), asked);

        for (int i = 0; i < 2; i++) {
            service.fetchChainRangeWithFallback(10L, 10L, "bad", store);
        }
        asked.clear();
        service.fetchChainRangeWithFallback(10L, 10L, "bad", store);
        assertEquals(List.of("good"), asked, "the dense-error peer is quarantined after 3 failures");
    }

    @Test
    void anEmptyPreferredPageDoesNotHideAnHonestDenseFailure() throws Exception {
        BlockStoreInterface store = localStore();
        List<String> asked = new ArrayList<>();
        SyncBlockService service = new SyncBlockService() {
            @Override
            List<Block> fetchChainRangePage(long start, long end, String peer, long afterHeight,
                    String afterHash, int limit) {
                asked.add(peer);
                if ("empty".equals(peer)) {
                    return List.of();
                }
                throw new net.bigtai.exception.ServerErrorException(
                        net.bigtai.response.ErrorResponse.DENSE_PAGE, peer,
                        "chainlength window has too many blocks");
            }

            @Override
            int syncPageLimit() {
                return 2;
            }
        };
        service.requesterSeedDiscovery = requesters("empty", "honest");

        RuntimeException failure = assertThrows(RuntimeException.class,
                () -> service.fetchChainRangePaged(10L, 10L, "empty", store),
                "a lying preferred empty page must not hide the honest peer's dense error");
        assertTrue(SyncBlockService.isDensePageFailure(failure),
                "the dense-page signal must reach the caller so it shrinks the step/page");
        assertEquals(List.of("empty", "honest"), asked);
    }

    @Test
    void anEmptyPreferredPageDoesNotHideAnHonestTransportFailure() throws Exception {
        BlockStoreInterface store = localStore();
        List<String> asked = new ArrayList<>();
        SyncBlockService service = new SyncBlockService() {
            @Override
            List<Block> fetchChainRangePage(long start, long end, String peer, long afterHeight,
                    String afterHash, int limit) throws IOException {
                asked.add(peer);
                if ("empty".equals(peer)) {
                    return List.of();
                }
                throw new IOException("honest transport failure");
            }

            @Override
            int syncPageLimit() {
                return 2;
            }
        };
        service.requesterSeedDiscovery = requesters("empty", "honest");

        IOException failure = assertThrows(IOException.class,
                () -> service.fetchChainRangePaged(10L, 10L, "empty", store),
                "a lying preferred empty page must not hide the honest peer's transport failure");
        assertTrue(failure.getMessage().contains("honest transport failure"));
        assertEquals(List.of("empty", "honest"), asked);
    }

    @Test
    void anEmptyPreferredPageFallsBackToAnHonestPeerInsteadOfEndingTheWalk() throws Exception {
        BlockStoreInterface store = localStore();
        List<String> asked = new ArrayList<>();
        Block linked = beacon(localPrev, 10L, 10L);
        SyncBlockService service = new SyncBlockService() {
            @Override
            List<Block> fetchChainRangePage(long start, long end, String peer, long afterHeight,
                    String afterHash, int limit) {
                if (afterHeight >= 10L) {
                    return List.of();
                }
                asked.add(peer);
                return "empty".equals(peer) ? List.of() : List.of(linked);
            }

            @Override
            int syncPageLimit() {
                return 2;
            }
        };
        service.requesterSeedDiscovery = requesters("empty", "honest");

        List<Block> page = service.fetchChainRangePaged(10L, 10L, "empty", store);

        assertEquals(1, page.size(), "the honest peer's page must be used when the preferred peer lies empty");
        assertEquals(List.of("empty", "honest"), asked);
    }

    private BlockStoreInterface localStore() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        TXReward row9 = new TXReward(localPrev, true, false, null, null, 9L);
        when(store.getRewardConfirmedAtHeight(anyLong())).thenReturn(null);
        when(store.getRewardConfirmedAtHeight(9L)).thenReturn(row9);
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

    @Test
    void aLocalSiblingDoesNotValidateAnUnrelatedSelfSignedCoveringRun() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Block local = beacon(localPrev, 10L, 10L);
        TXReward row9 = new TXReward(localPrev, true, false, null, null, 9L);
        TXReward row10 = new TXReward(local.getHash(), true, false, null, null, 10L);
        when(store.getRewardConfirmedAtHeight(anyLong())).thenReturn(null);
        when(store.getRewardConfirmedAtHeight(9L)).thenReturn(row9);
        when(store.getRewardConfirmedAtHeight(10L)).thenReturn(row10);
        when(store.get(anyHash())).thenReturn(null);

        Sha256Hash forgedBase = Sha256Hash.of("forged-self-signed-base".getBytes());
        Block forged10 = beacon(forgedBase, 10L, 10L);
        Block forged11 = beacon(forged10.getHash(), 11L, 11L);
        Block forged12 = beacon(forged11.getHash(), 12L, 12L);

        assertFalse(SyncBlockService.isValidRangePage(
                List.of(local, forged10, forged11, forged12), 10L, 12L, store),
                "a genuine local sibling must not validate an unrelated covering run whose "
                        + "first parent does not anchor to local/accepted state");
    }

    @Test
    void genesisAnchorsOnlyAChainlengthOneRunAgainstTheConfirmedGenesisParent() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Block genesis = Block.setBlock7(params, Sha256Hash.ZERO_HASH, Sha256Hash.ZERO_HASH,
                BlockType.BLOCKTYPE_INITIAL.name(), 0, 0);
        TXReward row0 = new TXReward(genesis.getHash(), true, false, null, null, 0L);
        when(store.getRewardConfirmedAtHeight(anyLong())).thenReturn(null);
        when(store.getRewardConfirmedAtHeight(0L)).thenReturn(row0);
        when(store.get(anyHash())).thenReturn(null);
        when(store.get(genesis.getHash())).thenReturn(genesis);

        // The public genesis hash must not anchor an arbitrary in-window
        // chainlength when this node has no confirmed parent at length-1.
        Block forged10 = beacon(genesis.getHash(), 10L, 10L);
        Block forged11 = beacon(forged10.getHash(), 11L, 11L);
        assertFalse(SyncBlockService.isValidRangePage(
                List.of(forged10, forged11), 10L, 11L, store),
                "genesis at chainlength > 1 must not anchor a forged run");

        // At chainlength 1, the confirmed genesis parent at position 0 is a
        // legitimate anchor.
        Block first = beacon(genesis.getHash(), 1L, 1L);
        assertTrue(SyncBlockService.isValidRangePage(List.of(first), 1L, 1L, store),
                "a chainlength-1 run anchored to the confirmed genesis parent is valid");
    }

    @Test
    void anExtraneousForgedBeaconFromAnAcceptedPageCannotAnchorTheNextPage() throws Exception {
        BlockStoreInterface store = localStore();
        Block honest10 = beacon(localPrev, 10L, 10L);
        Block honest11 = beacon(honest10.getHash(), 11L, 11L);
        Block forgedExtra11 = beacon(Sha256Hash.of("forged-extra-parent".getBytes()), 11L, 11L);
        Block forged12 = beacon(forgedExtra11.getHash(), 12L, 12L);
        List<String> pages = new ArrayList<>();
        SyncBlockService service = new SyncBlockService() {
            @Override
            List<Block> fetchChainRangePage(long start, long end, String peer, long afterHeight,
                    String afterHash, int limit) {
                if (afterHeight < 0) {
                    pages.add("page1");
                    return List.of(honest10, honest11, forgedExtra11);
                }
                if (afterHeight < 12L) {
                    pages.add("page2");
                    return List.of(forged12);
                }
                return List.of();
            }

            @Override
            int syncPageLimit() {
                return 10;
            }
        };
        service.requesterSeedDiscovery = requesters("peer");

        assertThrows(IOException.class,
                () -> service.fetchChainRangePaged(10L, 12L, "peer", store),
                "an extraneous in-window beacon from page 1 must not anchor page 2's forged run");
    }

    @Test
    void aStaleBranchSyncPageAnchorsToALocallyStoredSiblingParent() throws Exception {
        BlockStoreInterface store = mock(BlockStoreInterface.class);
        Sha256Hash common10 = Sha256Hash.of("common-10".getBytes());
        Block oldTip = beacon(Sha256Hash.of("old-tip-11".getBytes()), 11L, 11L);
        Block siblingParent = beacon(common10, 11L, 11L);
        TXReward oldRow11 = new TXReward(oldTip.getHash(), true, false, null, null, 11L);
        TXReward commonRow10 = new TXReward(common10, true, false, null, null, 10L);
        when(store.getRewardConfirmedAtHeight(anyLong())).thenReturn(null);
        when(store.getRewardConfirmedAtHeight(11L)).thenReturn(oldRow11);
        when(store.getRewardConfirmedAtHeight(10L)).thenReturn(commonRow10);
        when(store.getRewardPrevBlockHash(siblingParent.getHash())).thenReturn(common10);

        Block canonical12 = beacon(siblingParent.getHash(), 12L, 12L);
        Block canonical13 = beacon(canonical12.getHash(), 13L, 13L);
        assertTrue(SyncBlockService.isValidRangePage(
                List.of(canonical12, canonical13), 12L, 13L, store),
                "a peer's canonical run whose ancestry reaches the local confirmed chain "
                        + "at the common ancestor must be accepted so a stale branch can switch forks");

        Block wrongLengthParent = beacon(localPrev, 9L, 9L);
        when(store.getRewardPrevBlockHash(wrongLengthParent.getHash()))
                .thenReturn(Sha256Hash.of("not-a-confirmed-ancestor".getBytes()));
        Block forged12 = beacon(wrongLengthParent.getHash(), 12L, 12L);
        assertFalse(SyncBlockService.isValidRangePage(List.of(forged12), 12L, 12L, store),
                "a parent chain that does not reach local confirmed state must not anchor the run");

        Block unstoredParent = beacon(Sha256Hash.of("unstored-parent".getBytes()), 11L, 11L);
        Block unanchored12 = beacon(unstoredParent.getHash(), 12L, 12L);
        assertFalse(SyncBlockService.isValidRangePage(List.of(unanchored12), 12L, 12L, store),
                "an unknown parent hash must not anchor the run");
    }

    @Test
    void aDivergentFrontierSyncStartsAtTheLocalFinalizedAnchor() {
        assertEquals(10L, SyncBlockService.rangeSyncStart(10L, 20L, 10L),
                "a finalized anchor equal to the local head is the normal start");
        assertEquals(10L, SyncBlockService.rangeSyncStart(10L, 20L, -1L),
                "an underivable finalized anchor must not move the start");
        assertEquals(10L, SyncBlockService.rangeSyncStart(20L, 15L, 10L),
                "a shorter preferred remote is still walked from the shared finalized anchor");
    }

    /**
     * C1 (2026-12-23 seed-outage): a remote that is merely LONGER than the
     * local head is the ordinary forward-sync case. Re-fetching and re-queueing
     * the whole chain from the local finalized checkpoint every sync tick made
     * a rejoined validator crawl (page 32 of 212 for 27s) and miss the epoch's
     * attestation slot, so finality could not resume. The finalized anchor is
     * only needed when the remote cannot be an extension of the local chain
     * (equal-length fork or shorter preferred branch) or as a retry when the
     * head-anchored page is rejected.
     */
    @Test
    void aForwardSyncAboveTheFinalizedAnchorStartsAtTheLocalHead() {
        assertEquals(210L, SyncBlockService.rangeSyncStart(210L, 213L, 32L),
                "a longer remote must forward-sync from the local head, not refetch from finalized");
        assertEquals(0L, SyncBlockService.rangeSyncStart(12L, 12L, 0L),
                "an equal-length fork still needs the finalized anchor");
    }

    private static Sha256Hash anyHash() {
        return org.mockito.ArgumentMatchers.any(Sha256Hash.class);
    }
}
