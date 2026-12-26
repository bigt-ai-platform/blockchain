package net.bigtai.server.remote;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.fasterxml.jackson.core.type.TypeReference;

import net.bigtai.core.Sha256Hash;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.utils.Json;

/**
 * The drill's anchor queries must page the L0 {@code getAnchors} endpoint
 * instead of reading only the oldest 100-row window. These tests emulate the
 * endpoint's SQL ordering ({@code l1Height ASC, blockHash ASC}) and cursor
 * predicate.
 */
class AnchorPagesTest {

    private static final Comparator<AnchorRecord> ORDER = Comparator
            .comparingLong(AnchorRecord::getL1Height)
            .thenComparing(r -> r.getBlockHash().toString());

    private static AnchorRecord row(long height, String tag) {
        Sha256Hash hash = Sha256Hash.of(("anchor-" + height + "-" + tag).getBytes());
        return new AnchorRecord("L1", Sha256Hash.of(("head-" + height).getBytes()), height,
                Sha256Hash.of(("root-" + height).getBytes()), "sig", hash, true);
    }

    /** Server query semantics from DatabaseFullBlockStore.getAnchorsByChainId. */
    private static List<AnchorRecord> query(List<AnchorRecord> all, Map<String, Object> request) {
        long sinceHeight = ((Number) request.get("sinceHeight")).longValue();
        String sinceBlockHash = (String) request.get("sinceBlockHash");
        int limit = ((Number) request.get("limit")).intValue();
        List<AnchorRecord> page = new ArrayList<>();
        for (AnchorRecord anchor : all) {
            boolean after;
            if (sinceBlockHash == null) {
                after = anchor.getL1Height() >= sinceHeight;
            } else {
                after = anchor.getL1Height() > sinceHeight
                        || (anchor.getL1Height() == sinceHeight
                                && anchor.getBlockHash().toString().compareTo(sinceBlockHash) > 0);
            }
            if (after) {
                page.add(anchor);
                if (page.size() == limit) {
                    break;
                }
            }
        }
        return page;
    }

    @Test
    void pagesPastTheFirstHundredRowsToFindANewAnchor() throws Exception {
        List<AnchorRecord> all = new ArrayList<>();
        for (long height = 1; height <= 235; height++) {
            all.add(row(height, "a"));
        }
        all.sort(ORDER);
        AnchorRecord target = all.get(all.size() - 1);
        List<Map<String, Object>> requests = new ArrayList<>();

        List<AnchorRecord> fetched = AnchorPages.fetchAll("L1", request -> {
            assertEquals("L1", request.get("chainId"));
            requests.add(request);
            return query(all, request);
        });

        assertEquals(all.size(), fetched.size());
        assertEquals(target.getBlockHash(), fetched.get(fetched.size() - 1).getBlockHash(),
                "an anchor beyond the first 100 rows must be returned");
        assertTrue(requests.size() >= 3, "235 rows require at least three pages");
        Map<String, Object> first = requests.get(0);
        assertNull(first.get("sinceBlockHash"), "first page starts from height 0 without a hash cursor");
        assertEquals(0L, ((Number) first.get("sinceHeight")).longValue());
        Map<String, Object> second = requests.get(1);
        assertEquals(all.get(99).getL1Height(),
                ((Number) second.get("sinceHeight")).longValue());
        assertEquals(all.get(99).getBlockHash().toString(), second.get("sinceBlockHash"));
    }

    @Test
    void sameHeightRowsAcrossAPageBoundaryUseSinceBlockHash() throws Exception {
        List<AnchorRecord> all = new ArrayList<>();
        all.add(row(1, "a"));
        all.add(row(1, "b"));
        all.add(row(2, "a"));
        all.add(row(2, "b"));
        all.add(row(2, "c"));
        all.add(row(2, "d"));
        all.add(row(3, "a"));
        all.add(row(3, "b"));
        all.sort(ORDER);
        List<Map<String, Object>> requests = new ArrayList<>();

        List<AnchorRecord> fetched = AnchorPages.fetchAll("L1", 3, request -> {
            requests.add(request);
            return query(all, request);
        });

        assertEquals(8, fetched.size(), "no same-height row may be skipped at a page boundary");
        assertEquals(all, fetched);
        assertTrue(requests.size() >= 3);
        @SuppressWarnings("unchecked")
        Map<String, Object> third = requests.get(2);
        assertEquals(2L, ((Number) third.get("sinceHeight")).longValue());
        assertTrue(third.get("sinceBlockHash") instanceof String,
                "a boundary inside one height must continue with the hash cursor");
    }

    @Test
    void anchorJsonRoundTripsThroughTheDrillDecoder() throws Exception {
        AnchorRecord anchor = row(7, "x");
        byte[] json = Json.jsonmapper().writeValueAsBytes(List.of(anchor));
        List<AnchorRecord> decoded = Json.jsonmapper().readValue(json,
                new TypeReference<List<AnchorRecord>>() { });

        assertEquals(1, decoded.size());
        assertEquals(anchor.getL1Height(), decoded.get(0).getL1Height());
        assertEquals(anchor.getBlockHash(), decoded.get(0).getBlockHash(),
                "the Sha256Hash bytes object must decode to the same block hash used as the cursor");
        assertTrue(decoded.get(0).isConfirmed());
    }
}
