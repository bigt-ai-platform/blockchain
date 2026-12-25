package net.bigtai.bridge;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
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
 * <p>Each endpoint is queried and paged independently. Rows are merged by
 * anchor block hash while keeping conflicting copies (for example the same
 * block hash reported both confirmed and unconfirmed), and the result is
 * ordered deterministically so endpoint order cannot change a verdict. Every
 * caller still verifies a row before trusting its claim.</p>
 */
public final class L0AnchorFetcher {

    private static final Logger logger = LoggerFactory.getLogger(L0AnchorFetcher.class);

    private static final int PAGE_LIMIT = 100;
    private static final int MAX_PAGES = 20;
    /** Review fix: total rows accepted from one endpoint per fetch. */
    private static final int MAX_ROWS_PER_ENDPOINT = PAGE_LIMIT * MAX_PAGES;
    /** Review fix: overall wall-clock budget for one endpoint's page scan. */
    private static final long FETCH_BUDGET_MILLIS =
            Long.getLong("bridge.anchorFetchBudgetMs", 5_000L);
    private static final long REQUEST_TIMEOUT_MILLIS =
            Long.getLong("bridge.anchorFetchRequestTimeoutMs", 2_000L);

    private L0AnchorFetcher() {
    }

    /**
     * Fetches every page from every configured endpoint, starting at
     * {@code sinceHeight}, and returns the merged rows.
     */
    public static List<AnchorRecord> fetchAllPages(List<String> l0Urls, String chainId,
            long sinceHeight, ObjectMapper mapper) {
        return fetchAllPages(l0Urls, chainId, sinceHeight, mapper,
                System.nanoTime() + FETCH_BUDGET_MILLIS * 1_000_000L);
    }

    /**
     * Review fix: bounded variant. Each endpoint gets its own share of the
     * budget; an oversized/lying reply cannot make one endpoint consume
     * unbounded rows or time.
     */
    public static List<AnchorRecord> fetchAllPages(List<String> l0Urls, String chainId,
            long sinceHeight, ObjectMapper mapper, long deadlineNanos) {
        List<AnchorRecord> rows = new ArrayList<>();
        if (l0Urls == null || l0Urls.isEmpty()) {
            return rows;
        }
        for (String base : l0Urls) {
            String normalized = normalize(base);
            if (normalized == null) {
                continue;
            }
            if (System.nanoTime() >= deadlineNanos) {
                logger.debug("L0 anchor fetch budget exhausted before endpoint {}", normalized);
                break;
            }
            rows.addAll(fetchEndpointPages(normalized, chainId, sinceHeight, mapper,
                    deadlineNanos));
        }
        return mergeRows(rows);
    }

    private static List<AnchorRecord> fetchEndpointPages(String base, String chainId,
            long sinceHeight, ObjectMapper mapper, long deadlineNanos) {
        List<AnchorRecord> out = new ArrayList<>();
        long fromHeight = sinceHeight;
        String fromBlockHash = null;
        for (int page = 0; page < MAX_PAGES; page++) {
            if (System.nanoTime() >= deadlineNanos) {
                logger.debug("L0 anchor page fetch budget exhausted from {}", base);
                break;
            }
            long requestedHeight = fromHeight;
            String requestedBlockHash = fromBlockHash;
            Map<String, Object> params = new HashMap<>();
            params.put("chainId", chainId);
            params.put("sinceHeight", fromHeight);
            params.put("limit", PAGE_LIMIT);
            if (fromBlockHash != null && !fromBlockHash.isBlank()) {
                params.put("sinceBlockHash", fromBlockHash);
            }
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
                break;
            }
            if (rows == null || rows.isEmpty()) {
                break;
            }
            if (rows.size() > PAGE_LIMIT) {
                // A reply larger than the requested page is an untrusted bulk
                // flood, not a valid page: keep earlier pages and stop.
                logger.warn("L0 anchor endpoint {} returned {} rows for page limit {}; ignoring page",
                        base, rows.size(), PAGE_LIMIT);
                break;
            }
            if (out.size() + rows.size() > MAX_ROWS_PER_ENDPOINT) {
                int room = Math.max(0, MAX_ROWS_PER_ENDPOINT - out.size());
                rows = new ArrayList<>(rows.subList(0, Math.min(room, rows.size())));
                if (rows.isEmpty()) {
                    break;
                }
            }
            long maxHeight = fromHeight;
            boolean capped = out.size() + rows.size() >= MAX_ROWS_PER_ENDPOINT;
            for (AnchorRecord row : rows) {
                if (row == null) {
                    continue;
                }
                if (row.getL1Height() > maxHeight) {
                    maxHeight = row.getL1Height();
                }
                out.add(row);
            }
            if (capped || rows.size() < PAGE_LIMIT) {
                break;
            }
            AnchorRecord last = rows.get(rows.size() - 1);
            if (last == null) {
                break;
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
                break;
            }
        }
        return out;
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

    private static String rowValueKey(AnchorRecord row) {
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
