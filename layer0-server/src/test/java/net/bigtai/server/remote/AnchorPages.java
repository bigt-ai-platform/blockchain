package net.bigtai.server.remote;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import net.bigtai.server.data.AnchorRecord;

/**
 * Pages every {@code getAnchors} row for a chain with the same deterministic
 * {@code (l1Height, blockHash)} cursor the L0 endpoint exposes. The endpoint
 * returns the oldest rows first and applies the page limit before the caller
 * can filter, so a single 100-row request misses new anchors (and the anchor
 * carrying a drill burn) on a long-running chain.
 */
final class AnchorPages {

    static final int PAGE_LIMIT = 100;
    /** Safety bound against a broken endpoint that never exhausts the cursor. */
    static final int MAX_PAGES = 100_000;

    interface PageFetcher {
        List<AnchorRecord> fetch(Map<String, Object> request) throws Exception;
    }

    private AnchorPages() {
    }

    static List<AnchorRecord> fetchAll(String chainId, PageFetcher fetcher) throws Exception {
        return fetchAll(chainId, PAGE_LIMIT, fetcher);
    }

    static List<AnchorRecord> fetchAll(String chainId, int pageLimit, PageFetcher fetcher)
            throws Exception {
        if (pageLimit <= 0) {
            throw new IllegalArgumentException("pageLimit must be positive: " + pageLimit);
        }
        List<AnchorRecord> all = new ArrayList<>();
        long sinceHeight = 0L;
        String sinceBlockHash = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            Map<String, Object> request = new HashMap<>();
            request.put("chainId", chainId);
            request.put("sinceHeight", sinceHeight);
            request.put("limit", pageLimit);
            if (sinceBlockHash != null) {
                request.put("sinceBlockHash", sinceBlockHash);
            }
            List<AnchorRecord> rows = fetcher.fetch(request);
            if (rows == null || rows.isEmpty()) {
                return all;
            }
            if (rows.size() > pageLimit) {
                throw new IllegalStateException("L0 getAnchors returned " + rows.size()
                        + " rows for page limit " + pageLimit);
            }
            AnchorRecord last = null;
            for (AnchorRecord row : rows) {
                if (row == null) {
                    continue;
                }
                all.add(row);
                last = row;
            }
            if (last == null) {
                throw new IllegalStateException("L0 getAnchors page had no usable rows");
            }
            if (rows.size() < pageLimit) {
                return all;
            }
            long nextHeight = last.getL1Height();
            String nextHash = last.getBlockHash() == null ? null
                    : last.getBlockHash().toString().toLowerCase(Locale.ROOT);
            if (nextHash == null) {
                // The endpoint's height-only query is inclusive (>=), so step
                // past the whole height when the row has no hash tie-breaker.
                nextHeight = last.getL1Height() + 1;
            }
            if (nextHeight == sinceHeight && Objects.equals(nextHash, sinceBlockHash)) {
                throw new IllegalStateException("L0 getAnchors paging cursor did not advance at "
                        + "height " + sinceHeight + " hash " + sinceBlockHash);
            }
            sinceHeight = nextHeight;
            sinceBlockHash = nextHash;
        }
        throw new IllegalStateException("L0 getAnchors paging exceeded " + MAX_PAGES + " pages");
    }
}
