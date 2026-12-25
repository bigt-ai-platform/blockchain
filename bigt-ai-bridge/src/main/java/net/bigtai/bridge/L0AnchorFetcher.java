package net.bigtai.bridge;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import net.bigtai.params.ReqCmd;
import net.bigtai.server.data.AnchorRecord;
import net.bigtai.utils.OkHttp3Util;

/**
 * R2 (2026-12-25 review): L0 endpoints are untrusted availability relays. The
 * {@code getAnchors} query used to fail over only on HTTP errors, so a lying
 * first endpoint answering {@code []} (or an unconfirmed row) hid settled burns
 * and confirmed anchors from every later endpoint.
 *
 * <p>Each endpoint is queried and paged independently with its own time budget
 * (a slow first endpoint cannot starve an honest later one). Rows are merged by
 * anchor block hash while keeping conflicting copies (for example the same
 * block hash reported both confirmed and unconfirmed), and the result is
 * ordered deterministically so endpoint order cannot change a verdict. Every
 * caller still verifies a row before trusting its claim, and the result
 * reports whether each endpoint's scan actually finished so a truncated or
 * failed scan is not mistaken for a complete absence.</p>
 */
public final class L0AnchorFetcher {

    private static final Logger logger = LoggerFactory.getLogger(L0AnchorFetcher.class);

    private static final int PAGE_LIMIT = 100;
    private static final int MAX_PAGES = 20;
    /** Review fix: total rows accepted from one endpoint per fetch. */
    private static final int MAX_ROWS_PER_ENDPOINT = PAGE_LIMIT * MAX_PAGES;
    /** Review fix: per-endpoint wall-clock budget for one endpoint's page scan. */
    private static final long FETCH_BUDGET_MILLIS =
            Long.getLong("bridge.anchorFetchBudgetMs", 5_000L);
    private static final long REQUEST_TIMEOUT_MILLIS =
            Long.getLong("bridge.anchorFetchRequestTimeoutMs", 2_000L);

    private L0AnchorFetcher() {
    }

    /** Result of one round of endpoint scans. */
    public static final class FetchResult {
        private final List<AnchorRecord> rows;
        private final Map<String, Boolean> endpointComplete;

        FetchResult(List<AnchorRecord> rows, Map<String, Boolean> endpointComplete) {
            this.rows = Collections.unmodifiableList(new ArrayList<>(rows));
            this.endpointComplete = Collections.unmodifiableMap(
                    new LinkedHashMap<>(endpointComplete));
        }

        public List<AnchorRecord> getRows() {
            return rows;
        }

        /** Normalized endpoint base -> true when its page scan reached the end. */
        public Map<String, Boolean> getEndpointComplete() {
            return endpointComplete;
        }

        /** True only when every configured endpoint scan finished. */
        public boolean isComplete() {
            if (endpointComplete.isEmpty()) {
                return false;
            }
            for (Boolean finished : endpointComplete.values()) {
                if (!Boolean.TRUE.equals(finished)) {
                    return false;
                }
            }
            return true;
        }

        public boolean anyEndpointCompleted() {
            for (Boolean finished : endpointComplete.values()) {
                if (Boolean.TRUE.equals(finished)) {
                    return true;
                }
            }
            return false;
        }
    }

    private static final class EndpointScan {
        final List<AnchorRecord> rows;
        final boolean finished;

        EndpointScan(List<AnchorRecord> rows, boolean finished) {
            this.rows = rows;
            this.finished = finished;
        }
    }

    /**
     * Fetches every page from every configured endpoint, starting at
     * {@code sinceHeight}. Each endpoint gets its own fresh budget.
     */
    public static List<AnchorRecord> fetchAllPages(List<String> l0Urls, String chainId,
            long sinceHeight, ObjectMapper mapper) {
        return fetchAllPagesWithStatus(l0Urls, chainId, sinceHeight, mapper, 0L).getRows();
    }

    /**
     * Bounded variant kept for compatibility. The supplied absolute deadline is
     * shared fairly across the remaining endpoints (each gets at least its
     * proportional share, never the first endpoint consuming everything).
     */
    public static List<AnchorRecord> fetchAllPages(List<String> l0Urls, String chainId,
            long sinceHeight, ObjectMapper mapper, long deadlineNanos) {
        return fetchAllPagesWithStatus(l0Urls, chainId, sinceHeight, mapper, deadlineNanos)
                .getRows();
    }

    /**
     * Fetches every page from every configured endpoint with per-endpoint time
     * budgets and reports whether each endpoint's scan finished. A
     * {@code overallDeadlineNanos <= 0} gives each endpoint a fresh full budget;
     * a positive deadline is divided across the endpoints still to scan so a
     * slow first endpoint cannot starve an honest later one.
     */
    public static FetchResult fetchAllPagesWithStatus(List<String> l0Urls, String chainId,
            long sinceHeight, ObjectMapper mapper) {
        return fetchAllPagesWithStatus(l0Urls, chainId, sinceHeight, mapper, 0L);
    }

    public static FetchResult fetchAllPagesWithStatus(List<String> l0Urls, String chainId,
            long sinceHeight, ObjectMapper mapper, long overallDeadlineNanos) {
        List<AnchorRecord> rows = new ArrayList<>();
        Map<String, Boolean> completion = new LinkedHashMap<>();
        List<String> bases = new ArrayList<>();
        if (l0Urls != null) {
            for (String base : l0Urls) {
                String normalized = normalize(base);
                if (normalized != null && !bases.contains(normalized)) {
                    bases.add(normalized);
                }
            }
        }
        if (bases.isEmpty()) {
            return new FetchResult(rows, completion);
        }
        for (int i = 0; i < bases.size(); i++) {
            String base = bases.get(i);
            long now = System.nanoTime();
            long endpointDeadline;
            if (overallDeadlineNanos > 0) {
                long remaining = overallDeadlineNanos - now;
                if (remaining <= 0) {
                    completion.put(base, false);
                    continue;
                }
                int endpointsLeft = bases.size() - i;
                long share = Math.max(1_000_000L, remaining / Math.max(1, endpointsLeft));
                endpointDeadline = now + share;
            } else {
                endpointDeadline = now + FETCH_BUDGET_MILLIS * 1_000_000L;
            }
            EndpointScan scan = fetchEndpointPages(base, chainId, sinceHeight, mapper,
                    endpointDeadline);
            completion.put(base, scan.finished);
            if (!scan.finished) {
                logger.debug("L0 anchor scan from {} did not finish within its budget", base);
            }
            rows.addAll(scan.rows);
        }
        return new FetchResult(mergeRows(rows), completion);
    }

    private static EndpointScan fetchEndpointPages(String base, String chainId,
            long sinceHeight, ObjectMapper mapper, long deadlineNanos) {
        List<AnchorRecord> out = new ArrayList<>();
        long fromHeight = sinceHeight;
        String fromBlockHash = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            if (System.nanoTime() >= deadlineNanos) {
                logger.debug("L0 anchor page fetch budget exhausted from {}", base);
                return new EndpointScan(out, false);
            }
            long requestedHeight = fromHeight;
            String requestedBlockHash = fromBlockHash;
            Map<String, Object> params = new HashMapBuilder()
                    .put("chainId", chainId)
                    .put("sinceHeight", fromHeight)
                    .put("limit", PAGE_LIMIT)
                    .putIfPresent("sinceBlockHash", fromBlockHash)
                    .build();
            List<AnchorRecord> rows;
            try {
                String url = base + "/" + ReqCmd.getAnchors.name();
                long remainingMs = Math.max(1L, (deadlineNanos - System.nanoTime()) / 1_000_000L);
                byte[] resp = OkHttp3Util.post(url,
                        mapper.writeValueAsString(params).getBytes(StandardCharsets.UTF_8),
                        Math.min(REQUEST_TIMEOUT_MILLIS, remainingMs));
                rows = mapper.readValue(resp, new TypeReference<List<AnchorRecord>>() { });
            } catch (Exception e) {
                logger.debug("L0 anchor page fetch failed from {}: {}", base, e.getMessage());
                return new EndpointScan(out, false);
            }
            if (rows == null || rows.isEmpty()) {
                return new EndpointScan(out, true);
            }
            if (rows.size() > PAGE_LIMIT) {
                // A reply larger than the requested page is an untrusted bulk
                // flood, not a valid page: keep earlier pages and stop.
                logger.warn("L0 anchor endpoint {} returned {} rows for page limit {}; ignoring page",
                        base, rows.size(), PAGE_LIMIT);
                return new EndpointScan(out, false);
            }
            boolean truncated = false;
            if (out.size() + rows.size() > MAX_ROWS_PER_ENDPOINT) {
                int room = Math.max(0, MAX_ROWS_PER_ENDPOINT - out.size());
                rows = new ArrayList<>(rows.subList(0, Math.min(room, rows.size())));
                truncated = true;
                if (rows.isEmpty()) {
                    return new EndpointScan(out, false);
                }
            }
            long maxHeight = fromHeight;
            for (AnchorRecord row : rows) {
                if (row == null) {
                    continue;
                }
                if (row.getL1Height() > maxHeight) {
                    maxHeight = row.getL1Height();
                }
                out.add(row);
            }
            if (truncated) {
                return new EndpointScan(out, false);
            }
            if (rows.size() < PAGE_LIMIT) {
                return new EndpointScan(out, true);
            }
            AnchorRecord last = rows.get(rows.size() - 1);
            if (last == null) {
                return new EndpointScan(out, false);
            }
            if (last.getBlockHash() != null) {
                fromHeight = last.getL1Height();
                fromBlockHash = last.getBlockHash().toString();
            } else {
                fromHeight = maxHeight + 1;
                fromBlockHash = null;
            }
            if (fromHeight == requestedHeight
                    && java.util.Objects.equals(fromBlockHash, requestedBlockHash)) {
                return new EndpointScan(out, false);
            }
        }
        return new EndpointScan(out, false);
    }

    /** Small deterministic map builder so the request shape stays stable. */
    private static final class HashMapBuilder {
        private final Map<String, Object> values = new LinkedHashMap<>();

        HashMapBuilder put(String key, Object value) {
            values.put(key, value);
            return this;
        }

        HashMapBuilder putIfPresent(String key, String value) {
            if (value != null && !value.isBlank()) {
                values.put(key, value);
            }
            return this;
        }

        Map<String, Object> build() {
            return values;
        }
    }

    /**
     * Merges rows by anchor block hash. Exact duplicates collapse; conflicting
     * rows with the same block hash are all retained. Rows without a block
     * hash keep their own deterministic identity.
     */
    public static List<AnchorRecord> mergeRows(List<AnchorRecord> rows) {
        if (rows == null || rows.isEmpty()) {
            return new ArrayList<>();
        }
        Map<String, List<AnchorRecord>> byBlock = new LinkedHashMap<>();
        Set<String> seen = new LinkedHashSet<>();
        for (AnchorRecord row : rows) {
            if (row == null) {
                continue;
            }
            String key = row.getBlockHash() != null
                    ? row.getBlockHash().toString()
                    : row.getChainId() + ":" + row.getL1Height() + ":"
                            + row.getL1RewardHeadHash() + ":" + row.isConfirmed();
            if (!seen.add(rowValueKey(row))) {
                continue;
            }
            byBlock.computeIfAbsent(key, k -> new ArrayList<>()).add(row);
        }
        List<AnchorRecord> merged = new ArrayList<>();
        for (List<AnchorRecord> group : byBlock.values()) {
            group.sort(Comparator
                    .comparing((AnchorRecord r) -> r.getChainId() == null ? "" : r.getChainId())
                    .thenComparingLong(AnchorRecord::getL1Height)
                    .thenComparing(r -> r.isConfirmed() ? 0 : 1)
                    .thenComparing(r -> r.getL1RewardHeadHash() == null ? ""
                            : r.getL1RewardHeadHash().toString())
                    .thenComparing(r -> r.getConfirmedRoot() == null ? ""
                            : r.getConfirmedRoot().toString())
                    .thenComparing(r -> r.getSpvProofHex() == null ? "" : r.getSpvProofHex())
                    .thenComparing(r -> r.getBurnJson() == null ? "" : r.getBurnJson()));
            merged.addAll(group);
        }
        merged.sort(Comparator
                .comparingLong(AnchorRecord::getL1Height)
                .thenComparing(r -> r.getBlockHash() == null ? ""
                        : r.getBlockHash().toString())
                .thenComparing(r -> r.isConfirmed() ? 0 : 1));
        return merged;
    }

    static String rowValueKey(AnchorRecord row) {
        return String.join("|",
                String.valueOf(row.getChainId()),
                String.valueOf(row.getBlockHash()),
                String.valueOf(row.getL1Height()),
                String.valueOf(row.getL1RewardHeadHash()),
                String.valueOf(row.getConfirmedRoot()),
                String.valueOf(row.getSignatureHex()),
                String.valueOf(row.getSignatureHexList()),
                String.valueOf(row.getSpvProofHex()),
                String.valueOf(row.getBurnJson()),
                String.valueOf(row.isConfirmed()),
                String.valueOf(row.getEventId()));
    }

    private static String normalize(String base) {
        if (base == null) {
            return null;
        }
        String normalized = base.trim().replaceAll("/+$", "");
        return normalized.isEmpty() ? null : normalized;
    }
}
