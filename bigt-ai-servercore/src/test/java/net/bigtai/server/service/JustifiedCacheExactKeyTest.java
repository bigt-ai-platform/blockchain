package net.bigtai.server.service;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.mockito.Mockito.mock;

import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import net.bigtai.core.AttestationData;
import net.bigtai.core.Sha256Hash;
import net.bigtai.store.BlockStoreInterface;

/**
 * 2026-12-09 review: the ancestry-justified memo held a SINGLE (tip, inclusion
 * view). Callers alternating between two views of the same tip evicted each
 * other, so the cache effectively never hit. It is now an exact-key bounded map.
 */
class JustifiedCacheExactKeyTest {

    @Test
    void twoInclusionViewsForTheSameTipBothStayCached() {
        CasperService.clearJustifiedOnAncestryCache();
        Sha256Hash tip = Sha256Hash.of("tip".getBytes());
        BlockStoreInterface store = mock(BlockStoreInterface.class);

        CasperService.IncludedVotes viewA = new CasperService.IncludedVotes();
        viewA.record(vote(1L), 1L);
        CasperService.IncludedVotes viewB = new CasperService.IncludedVotes();
        viewB.record(vote(2L), 1L);

        Set<Long> first = CasperService.justifiedOnAncestry(tip, 0L, viewA, tip, 32L, store);
        CasperService.justifiedOnAncestry(tip, 0L, viewB, tip, 32L, store);
        Set<Long> again = CasperService.justifiedOnAncestry(tip, 0L, viewA, tip, 32L, store);

        assertSame(first, again,
                "the first inclusion view must still be cached after a second view was computed");
    }

    private static AttestationData vote(long targetEpoch) {
        AttestationData a = new AttestationData();
        a.setTargetEpoch(targetEpoch);
        a.setEpoch(targetEpoch);
        a.setSourceEpoch(Math.max(0L, targetEpoch - 1L));
        a.setTargetCheckpoint(Sha256Hash.of(("target-" + targetEpoch).getBytes()));
        a.setSourceCheckpoint(Sha256Hash.of(("source-" + targetEpoch).getBytes()));
        a.setBeaconBlockHash(Sha256Hash.of("beacon".getBytes()));
        return a;
    }
}
